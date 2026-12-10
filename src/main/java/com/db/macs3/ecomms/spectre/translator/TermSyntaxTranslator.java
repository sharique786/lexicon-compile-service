package com.db.macs3.ecomms.spectre.translator;

import com.db.macs3.ecomms.spectre.hyperscan.HyperscanCompiler;
import com.ibm.icu.text.Normalizer2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates lexicon term descriptions (the operator language) into Hyperscan-validated PCRE patterns.
 *
 * <p><b>Pipeline</b>
 * <pre>
 * raw text → preprocess → Tokenizer → ExpressionParser → Ast (+ warnings)
 *          → per side (required; excluded, for AND NOT):
 *              PatternDecomposer.decompose()  → resolvedText (always) + independent leaf patterns (fallback)
 *              resolveSide()                  → the pattern(s) that become regexPattern:
 *                                               one gap-embedded pattern when safe, else the leaves
 *              HyperscanCompiler.validate()   → the real compiler has the final say
 * </pre>
 * Each stage is a separate, independently testable class. Every pattern in a returned
 * {@link TranslationResult.Success} has already been validated by real Hyperscan, so callers need
 * not validate it again. (The {@code Regex} term type never passes through here; it is validated
 * where it is compiled.)
 *
 * <p><b>Current default: leaves, not one pattern.</b> Unless {@code lexicon.compiler.inline-proximity=true},
 * {@link #resolveSide} never merges NEAR/FOLLOWEDBY into a gap-embedded pattern (database size — see
 * {@link #inlineProximity}); the paragraph below describes the opt-in behaviour. A NEAR/FOLLOWEDBY inside a
 * multi-operand {@code OR} is unaffected and still one gap-embedded pattern.
 *
 * <p><b>One pattern when safe, leaves as the fallback.</b> {@link PatternDecomposer#decompose} runs
 * for every side, and its {@code resolvedText} is always what {@code resolvedPatterns} reports.
 * {@link #resolveSide} then decides separately whether {@code regexPattern} is a single pattern with
 * the gap embedded (built by {@link PatternCodeGenerator}, letting Hyperscan enforce distance and
 * order natively — strictly more precise) or the decomposed leaves. The single pattern is tried
 * first, gated by {@link PatternComplexityAnalyzer#isOverBudget} as a cheap pre-check; whatever
 * that lets through is trial-validated by real Hyperscan, and a rejection for any reason falls back
 * to the leaves. A NEAR/FOLLOWEDBY inside a multi-operand {@code OR} has no leaf form and is always
 * one pattern.
 *
 * <p><b>Whole-word matching and flags.</b> Literals are wrapped in {@code \b} (see
 * {@link PatternCodeGenerator}) unless the term contains non-ASCII text, which needs UCP and so
 * cannot use {@code \b}; that case adds a warning. Leaves that will become native COMBINATION
 * sub-expressions (a fallback term without AND NOT) get only a leading {@code \b}, because Hyperscan
 * rejects a combination sub-expression that ends in an assertion; that adds a warning too.
 *
 * <p><b>Operator precedence</b> (tightest first): atoms (word, {@code "quoted phrase"}, wildcard,
 * parenthesised group) → {@code NEAR{n}}/{@code FOLLOWEDBY{n}} → {@code AND} → {@code AND NOT} →
 * {@code OR}. See {@link ExpressionParser}.
 *
 * <p><b>AND</b> compiles to one pattern (every ordering of the operands joined by
 * {@code [\s\S]*}); <b>AND NOT</b> returns two pattern lists — {@link TranslationResult.Success#hsPatterns()}
 * and {@link TranslationResult.Success#exclusionRegexs()} — and the term matches iff every required
 * entry is found and the exclusion is not.
 *
 * <p><b>Examples</b> (flags omitted; {@code \b} shown as it is emitted)
 * <pre>
 * (crap OR bad) NEAR{3} (bonus OR comp)      — merged into ONE pattern
 *   hsPatterns:      [(?:(?:\bcrap\b|\bbad\b)(?:\s+\S+){0,3}\s+(?:\bbonus\b|\bcomp\b)
 *                     |(?:\bbonus\b|\bcomp\b)(?:\s+\S+){0,3}\s+(?:\bcrap\b|\bbad\b))]
 *   resolvedPattern: "(?:\bcrap\b|\bbad\b) NEAR{3} (?:\bbonus\b|\bcomp\b)"
 *
 * (F) FOLLOWEDBY{1} (((me) OR (cking)))
 *   hsPatterns:      [\bF\b(?:\s+\S+){0,1}\s+(?:\bme\b|\bcking\b)]
 *
 * price AND rigging
 *   hsPatterns:      [(?:\bprice\b[\s\S]*\brigging\b|\brigging\b[\s\S]*\bprice\b)]
 *
 * ((fix) OR (rig)) FOLLOWEDBY{2} (the rate) AND NOT (fed rate move)
 *   hsPatterns:      [(?:\bfix\b|\brig\b)(?:\s+\S+){0,2}\s+\bthe rate\b]
 *   exclusionRegexs: [\bfed rate move\b]      (requiresExclusionCheck = true)
 *
 * ((he?d kill) OR (she?d kill))      — '?' is exactly one character
 *   hsPatterns:      [(?:\bhe\Sd kill\b|\bshe\Sd kill\b)]
 *
 * (check her out) OR (chimp*)        — a wildcard edge gets no \b
 *   hsPatterns:      [(?:\bcheck her out\b|\bchimp\S*)]
 *
 * 내부자 NEAR{3} 거래                 — Hangul: character gap, N = 3 × 5 + 3 = 18, UTF8+UCP, no \b
 *   hsPatterns:      [(?:내부자[\s\S]{0,18}거래|거래[\s\S]{0,18}내부자)]
 * </pre>
 */
@Component
public final class TermSyntaxTranslator {

    private static final Logger log = LoggerFactory.getLogger(TermSyntaxTranslator.class);

    private final HyperscanCompiler compiler;

    /**
     * Whether {@link #resolveSide} may merge NEAR/FOLLOWEDBY into one gap-embedded pattern. Off by default:
     * a bounded repeat such as {@code (?:\s+\S+){0,n}} is unrolled by Hyperscan into ~n copies of its states
     * (times the width of the adjacent OR groups), which inflated the combined {@code .hdb} until the Scan
     * Engine's executors crashed loading it. With it off, proximity always resolves to gap-less leaves and
     * the Scan Engine enforces distance/order from {@code resolvedPatterns}.
     */
    private final boolean inlineProximity;

    @Autowired
    public TermSyntaxTranslator(HyperscanCompiler compiler,
                                @Value("${lexicon.compiler.inline-proximity:false}") boolean inlineProximity) {
        this.compiler = compiler;
        this.inlineProximity = inlineProximity;
    }

    public TermSyntaxTranslator(HyperscanCompiler compiler) {
        this(compiler, false);
    }

    /**
     * Translates one term description into pattern(s), or explains why it cannot be.
     *
     * <p>Checks, in order: null/blank input; a U+FFFD replacement character (the term was mis-encoded
     * before it arrived, so it could never match real text); then tokenizing, parsing, nested-AND-NOT
     * rejection and per-side Hyperscan validation, each of which reports a specific message through
     * {@link TranslationResult.Error}. Whole-word matching is decided once here, up front, for the
     * whole term.
     *
     * @param rawExpression the "Term Description" from the request
     * @return {@link TranslationResult.Success}, or {@link TranslationResult.Error} with an actionable message
     */
    public TranslationResult translate(String rawExpression) {
        if (rawExpression == null || rawExpression.isBlank()) {
            return TranslationResult.error("Term description is null or blank");
        }
        if (rawExpression.indexOf('\uFFFD') >= 0) {
            // U+FFFD is what a UTF-8 decoder substitutes for bytes it could not decode — the term
            // was already corrupted before it reached this service (e.g. a client or CSV saved in
            // a legacy code page, so 'ü' arrived as '?'-like garbage). It would compile to PASS
            // but can never match real text, so fail loudly instead of silently missing words.
            return TranslationResult.error("Term contains the Unicode replacement character U+FFFD, "
                    + "meaning it was mis-encoded before reaching this service. Re-send the request as "
                    + "UTF-8 (JSON body with 'Content-Type: application/json; charset=UTF-8', CSV saved "
                    + "as UTF-8). Term: '" + rawExpression + "'");
        }
        try {
            String preprocessed = preprocess(rawExpression);
            log.debug("Translating: '{}'", preprocessed);

            List<Token> tokens = Tokenizer.tokenize(preprocessed);
            ExpressionParser.ParseResult parseResult = ExpressionParser.parse(tokens, preprocessed);
            Ast ast = parseResult.ast();
            List<String> warnings = new ArrayList<>(parseResult.warnings());

            // Whole-word matching (\b) applies to every term, non-ASCII ones included. Hyperscan
            // rejects \b under UCP, so a non-ASCII term that gets a \b compiles under UTF8 without
            // UCP (ParseContext#computeFlags). It used to skip \b entirely instead, which let
            // "WA" match inside "warst" and "msg" inside "msg_type" for any term that also
            // contained one accented word.
            boolean wordBoundaries = true;
            if (PatternCodeGenerator.containsNonAscii(ast) && PatternCodeGenerator.hasBoundaryCandidate(ast)) {
                warnings.add("This term contains non-ASCII characters, so the \\b on its ASCII word edges is "
                        + "evaluated by Hyperscan in ASCII mode: an accented letter right next to such an edge "
                        + "counts as a boundary (e.g. 'ber' would match inside 'über'). Edges that are "
                        + "non-ASCII letters use an explicit ASCII-separator check instead, so a non-ASCII "
                        + "punctuation mark or non-breaking space next to them does not count as a boundary.");
            }
            ParseContext ctx = new ParseContext(wordBoundaries);

            if (ast instanceof Ast.AndNot andNot) {
                // AND NOT is only handled at the ROOT of the term's AST — see
                // rejectNestedAndNot() Javadoc for why a SECOND, nested AND NOT within
                // either side (e.g. "A AND NOT (B AND NOT C)" or "(D AND NOT E) AND NOT F")
                // is rejected here rather than silently mishandled the same way a
                // non-root AND NOT elsewhere in the tree would be.
                rejectNestedAndNot(andNot.required(), preprocessed);
                for (Ast excludedOperand : andNot.excluded()) {
                    rejectNestedAndNot(excludedOperand, preprocessed);
                }

                // Multiple "AND NOT X AND NOT Y" excluded operands are combined via OR into
                // one Ast, exactly as PatternCodeGenerator.generateAndNot() already does inline
                // for the non-split case — see PatternDecomposer for how this Or is then seen
                // through when it has exactly one operand.
                Ast excludedCombined = new Ast.Or(andNot.excluded());

                // Decompose BOTH sides before validating EITHER — same flag-accuracy reason as
                // before: a side validated before the OTHER side has even been generated could
                // be checked against a flags value missing UTF8/UCP only the other side's
                // content would have required. resolvedPatterns is ALWAYS built from this
                // unconditional decomposition, regardless of which pattern(s) actually end up in
                // regexPattern/exclusionRegex — see resolveSide().
                PatternDecomposer.Result requiredResult = PatternDecomposer.decompose(andNot.required(), ctx);
                PatternDecomposer.Result excludedResult = PatternDecomposer.decompose(excludedCombined, ctx);
                int flags = ctx.computeFlags();
                rejectOversizedOrWithProximity(ast, preprocessed, wordBoundaries, flags);

                SideResult required
                        = resolveSide(andNot.required(), requiredResult, flags, wordBoundaries,
                        preprocessed, "required", warnings);
                SideResult excluded
                        = resolveSide(excludedCombined, excludedResult, flags, wordBoundaries,
                        preprocessed, "excluded (AND NOT)", warnings);
                warnings.addAll(ctx.getWarnings());

                // The excluded side is always bracketed; a compound required side (proximity,
                // OR group, AND) is bracketed too so the boundary between the two is explicit.
                boolean requiredIsCompound = !(andNot.required() instanceof Ast.Word
                        || andNot.required() instanceof Ast.Phrase
                        || andNot.required() instanceof Ast.QuotedPhrase);
                String requiredText = requiredIsCompound
                        ? "(" + requiredResult.resolvedText() + ")" : requiredResult.resolvedText();
                String resolvedPattern = requiredText
                        + " AND NOT (" + excludedResult.resolvedText() + ")";

                log.debug("Translated (AND NOT): '{}' -> required={} excluded={} flags={} warnings={}",
                        rawExpression, required, excluded, flags, warnings.size());

                return new TranslationResult.Success(
                        required.patterns(), flags, true, excluded.patterns(),
                        List.copyOf(warnings), resolvedPattern,
                        required.formulaTemplate(), excluded.formulaTemplate());
            }

            // The root is NOT AndNot — per rejectNestedAndNot() Javadoc, an AndNot node
            // ANYWHERE in this tree would otherwise be silently mishandled: PatternCodeGenerator
            // still has a case for it (so no exception is thrown by code generation itself), but
            // its only effect is a side-channel ctx.setexclusionRegex() call whose result is
            // then discarded entirely, since this branch always sets requiresExclusionCheck=false.
            rejectNestedAndNot(ast, preprocessed);

            // regexPattern leaves and resolvedPatterns keep BOTH boundaries: downstream consumers
            // (Lexicon Scan Engine / Scanner Service) re-evaluate them with java.util.regex, where a
            // trailing \b is fine, and that evaluation is the real hit decision.
            PatternDecomposer.Result fullResult = PatternDecomposer.decompose(ast, ctx);
            int flags = ctx.computeFlags();
            rejectOversizedOrWithProximity(ast, preprocessed, wordBoundaries, flags);
            SideResult required = resolveSide(ast, fullResult, flags, wordBoundaries, preprocessed, "term", warnings);
            warnings.addAll(ctx.getWarnings());

            List<String> combinationLeaves = null;
            if (required.isDecomposed()) {
                // The .hdb's native COMBINATION cannot take those leaves as they are: Hyperscan rejects
                // a combination sub-expression ending in \b ("Have unordered match in sub-expressions").
                // So the .hdb gets a start-of-word-only copy of the same leaves (same walk, same count and
                // order) — a looser pre-filter; the trailing boundary is enforced downstream from
                // regexPattern/resolvedPatterns.
                combinationLeaves = PatternDecomposer.decompose(ast, new ParseContext(true, false)).leaves();
                for (String leaf : combinationLeaves) {
                    HyperscanCompiler.ValidationResult v = compiler.validate(leaf, flags);
                    if (!v.isPass()) {
                        throw new TranslationException("One part of this term is too large or complex to compile: '"
                                + preprocessed + "'. Reduce the number of OR alternatives or wildcards (*) within"
                                + " each parenthesised group, or split this into multiple simpler lexicon terms.");
                    }
                }
            }

            log.debug("Translated: '{}' -> {} flags={} warnings={}",
                    rawExpression, required, flags, warnings.size());

            return new TranslationResult.Success(
                    required.patterns(), flags, false, null,
                    List.copyOf(warnings), fullResult.resolvedText(),
                    required.formulaTemplate(), null, combinationLeaves);

        } catch (TranslationException te) {
            log.warn("Translation failed for '{}': {}", rawExpression, te.getMessage());
            return TranslationResult.error(te.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error translating '{}': {}", rawExpression, e.getMessage(), e);
            return TranslationResult.error("Unexpected error: " + e.getMessage());
        }
    }

    /**
     * Rejects an {@code OR} that has NEAR/FOLLOWEDBY inside it when its estimated complexity is over
     * {@link PatternComplexityAnalyzer#COMPLEXITY_BUDGET}. Such an OR can never be decomposed into leaves
     * (that would change what OR means), so it always compiles as one gap-embedded pattern, which
     * Hyperscan rejects with "Pattern is too large" when the alternatives are wide. Failing here gives the
     * author an actionable message up front instead of a raw Hyperscan error.
     *
     * @throws TranslationException naming the offending OR and how to fix it
     */
    private void rejectOversizedOrWithProximity(Ast node, String originalTerm, boolean wordBoundaries, int flags) {
        switch (node) {
            case Ast.Or or -> {
                if (containsProximity(or) && PatternComplexityAnalyzer.isOverBudget(or)) {
                    // The budget is only a cheap pre-check. This OR has no leaf form, so its single
                    // gap-embedded pattern is what gets compiled whatever inline-proximity says; a trial
                    // compile of exactly that pattern is the truth, and an over-budget estimate that
                    // Hyperscan accepts is NOT rejected (the estimate is a heuristic and overshoots for
                    // small gaps such as FOLLOWEDBY{1}).
                    ParseContext trialCtx = new ParseContext(wordBoundaries);
                    String trialPattern = PatternCodeGenerator.generate(or, trialCtx);
                    HyperscanCompiler.ValidationResult trial = compiler.validate(trialPattern, flags);
                    if (trial.isPass()) {
                        or.operands().forEach(child -> rejectOversizedOrWithProximity(child, originalTerm, wordBoundaries, flags));
                        return;
                    }
                    String detail = "Hyperscan compile error: " + trial.errorMessage();
                    log.debug("Rejecting OR with proximity ({}) in term '{}'", detail, originalTerm);
                    throw new TranslationException(
                            "This term has multiple NEAR/FOLLOWEDBY proximity operators at the same level, combined"
                            + " with OR/AND operators, which is too complex to evaluate as written: '" + originalTerm
                            + "'. Use parentheses to group each proximity expression and its operands, and keep"
                            + " each OR alternative to one small proximity group — or split the alternatives"
                            + " into separate lexicon terms. For example, write '((A) NEAR{n} (B))' as its own"
                            + " term instead of 'X OR ((A) NEAR{n} (B) NEAR{m} (C))'.");
                }
                or.operands().forEach(child -> rejectOversizedOrWithProximity(child, originalTerm, wordBoundaries, flags));
            }
            case Ast.And and -> and.operands().forEach(child -> rejectOversizedOrWithProximity(child, originalTerm, wordBoundaries, flags));
            case Ast.AndNot andNot -> {
                rejectOversizedOrWithProximity(andNot.required(), originalTerm, wordBoundaries, flags);
                andNot.excluded().forEach(child -> rejectOversizedOrWithProximity(child, originalTerm, wordBoundaries, flags));
            }
            case Ast.Near near -> {
                rejectOversizedOrWithProximity(near.left(), originalTerm, wordBoundaries, flags);
                rejectOversizedOrWithProximity(near.right(), originalTerm, wordBoundaries, flags);
            }
            case Ast.FollowedBy fb -> {
                rejectOversizedOrWithProximity(fb.left(), originalTerm, wordBoundaries, flags);
                rejectOversizedOrWithProximity(fb.right(), originalTerm, wordBoundaries, flags);
            }
            default -> { /* leaf (or Not, never present after parsing): nothing to check */ }
        }
    }

    private static boolean containsProximity(Ast node) {
        return switch (node) {
            case Ast.Near ignored -> true;
            case Ast.FollowedBy ignored -> true;
            case Ast.Or or -> or.operands().stream().anyMatch(TermSyntaxTranslator::containsProximity);
            case Ast.And and -> and.operands().stream().anyMatch(TermSyntaxTranslator::containsProximity);
            case Ast.AndNot andNot -> containsProximity(andNot.required())
                    || andNot.excluded().stream().anyMatch(TermSyntaxTranslator::containsProximity);
            default -> false;
        };
    }

    /**
     * Rejects an {@code AND NOT} anywhere except the root of a term (and not inside another
     * top-level AND NOT's own sides). AND NOT is grammatically legal wherever a parenthesised group is
     * (for example {@code (A AND NOT (B)) NEAR{5} C}), but only a root AND NOT is evaluated: the exclusion
     * of a nested one would be silently discarded and the term would compile as if it were not there.
     *
     * <p>Rewriting the exclusion to the top level automatically was rejected, because it would change
     * what the term means (an exclusion scoped to one operand of a NEAR would become term-wide). The
     * error tells the author how to restructure, e.g. {@code (A NEAR{n} C) AND NOT (B)}. Chained
     * {@code A AND NOT (B) AND NOT (C)} is several excluded operands of ONE node and is unaffected.
     *
     * @throws TranslationException naming the unsupported nesting
     */
    private void rejectNestedAndNot(Ast node, String originalTerm) {
        if (node instanceof Ast.AndNot) {
            throw new TranslationException(
                    "AND NOT may only appear at the top level of a term, combined with the whole "
                    + "term via OR/AND at most — it cannot be nested inside NEAR, FOLLOWEDBY, AND, "
                    + "OR, or another AND NOT (including inside parentheses) in term: '" + originalTerm
                    + "'. Rewrite this term with AND NOT at the outermost level instead — e.g. "
                    + "replace '(A AND NOT B) NEAR{n} C' with the equivalent top-level form "
                    + "'(A NEAR{n} C) AND NOT B' if the exclusion is meant to apply to the whole term.");
        }
        switch (node) {
            case Ast.Or or -> or.operands().forEach(child -> rejectNestedAndNot(child, originalTerm));
            case Ast.And and -> and.operands().forEach(child -> rejectNestedAndNot(child, originalTerm));
            case Ast.Near near -> {
                rejectNestedAndNot(near.left(), originalTerm);
                rejectNestedAndNot(near.right(), originalTerm);
            }
            case Ast.FollowedBy fb -> {
                rejectNestedAndNot(fb.left(), originalTerm);
                rejectNestedAndNot(fb.right(), originalTerm);
            }
            case Ast.AndNot ignored -> throw new IllegalStateException("unreachable — handled above");
            case Ast.Not ignored -> throw new IllegalStateException(
                    "unreachable — every Ast.Not is folded into Ast.AndNot (or rejected) by "
                    + "ExpressionParser.parseAnd() before an Ast is ever returned; see Ast.Not Javadoc");
            case Ast.Word ignored -> { /* leaf: no children to check */ }
            case Ast.Phrase ignored -> { /* leaf: no children to check */ }
            case Ast.QuotedPhrase ignored -> { /* leaf: no children to check */ }
        }
    }

    // ── Per-side translation: decompose, try to re-merge, then validate ────────

    /**
     * One side's outcome: a list of pattern(s) — one entry for a side with no proximity or one merged
     * into a single pattern, several for decomposed leaves (see {@link TranslationResult}).
     *
     * @param formulaTemplate {@code "{0}"} for a single pattern, otherwise the decomposed leaves'
     *                        {@link PatternDecomposer.Result#formulaTemplate()}
     */
    private record SideResult(List<String> patterns, String formulaTemplate) {
        boolean isDecomposed() {
            return patterns.size() > 1;
        }

        @Override public String toString() {
            return isDecomposed() ? "decomposed(" + patterns.size() + " leaves)" : "'" + patterns.getFirst() + "'";
        }
    }

    /**
     * Decides, for one side, between one self-contained gap-embedded pattern (generated directly from
     * {@code sideAst}) and the gap-less leaves {@code decomposed} already computed. The single pattern
     * is preferred because Hyperscan then enforces distance and order itself instead of degrading to
     * "all parts appear somewhere".
     *
     * <p>It is attempted only when the side split into more than one leaf and
     * {@link PatternComplexityAnalyzer#isOverBudget} does not already predict it too large; the real
     * compiler then validates it, and a rejection (any reason) falls back to the leaves. A side with
     * one leaf has nothing to re-attempt.
     *
     * @param sideAst        this side's AST
     * @param decomposed     this side's decomposition: the fallback leaves and the resolved text
     * @param flags          the term's final Hyperscan flag bitmask
     * @param wordBoundaries whether literals get {@code \b} edges — must match what {@code decomposed}
     *                       was generated with
     * @param originalTerm   the term text, for messages
     * @param sideLabel      "term", "required" or "excluded (AND NOT)", for messages
     * @param warnings       mutable list this method appends to
     */
    private SideResult resolveSide(Ast sideAst, PatternDecomposer.Result decomposed, int flags,
                                    boolean wordBoundaries, String originalTerm, String sideLabel, List<String> warnings) {
        if (inlineProximity && decomposed.leaves().size() > 1 && !PatternComplexityAnalyzer.isOverBudget(sideAst)) {
            // Fresh, scratch context: this attempt's own flag/warning discoveries are
            // only real if this path is actually used — discarding them on rejection
            // avoids polluting the term's final flags/warnings with a candidate that
            // was never returned to the caller. The single pattern's operand text is
            // the same content decomposed's leaves already accounted for, so reusing
            // the already-computed `flags` for validation is correct either way.
            ParseContext trialCtx = new ParseContext(wordBoundaries);
            String singlePattern = PatternCodeGenerator.generate(sideAst, trialCtx);
            HyperscanCompiler.ValidationResult validation = compiler.validate(singlePattern, flags);
            if (validation.isPass()) {
                warnings.addAll(trialCtx.getWarnings());
                return new SideResult(List.of(singlePattern), "{0}");
            }
            log.debug("Single gap-embedded pattern for this term's {} expression was rejected by Hyperscan "
                    + "({}) — falling back to {} independent decomposed leaf(ves). Term: '{}'.",
                    sideLabel, validation.errorMessage(), decomposed.leaves().size(), originalTerm);
        }
        return new SideResult(
                validateLeaves(decomposed.leaves(), flags, originalTerm, sideLabel, warnings),
                decomposed.leaves().size() == 1 ? "{0}" : decomposed.formulaTemplate());
    }

    /**
     * Validates every leaf against real Hyperscan with the term's final flags. Used for a side with no
     * proximity (one leaf) and for the decomposed-leaves fallback; a leaf Hyperscan rejects for any
     * reason is a hard failure, since nothing further can be split. When there are several leaves an
     * explanatory warning is added: they match when all are present anywhere, and the proximity between
     * them lives only in {@code resolvedPatterns}.
     */
    private List<String> validateLeaves(List<String> leafPatterns, int flags, String originalTerm,
                                         String sideLabel, List<String> warnings) {
        if (leafPatterns.size() == 1) {
            String pattern = leafPatterns.getFirst();
            HyperscanCompiler.ValidationResult validation = compiler.validate(pattern, flags);
            if (!validation.isPass()) {
                log.debug("Hyperscan rejected {} expression of '{}': {}", sideLabel, originalTerm, validation.errorMessage());
                throw new TranslationException(
                        "The " + sideLabel + " expression of this term is too large or complex to compile: '"
                        + originalTerm + "'. Reduce the number of OR alternatives or wildcards (*) in it,"
                        + " or split it into multiple simpler lexicon terms.");
            }
            return List.of(pattern);
        }

        for (String leafPattern : leafPatterns) {
            HyperscanCompiler.ValidationResult leafValidation = compiler.validate(leafPattern, flags);
            if (!leafValidation.isPass()) {
                log.debug("Hyperscan rejected leaf '{}' of '{}': {}", leafPattern, originalTerm, leafValidation.errorMessage());
                throw new TranslationException(
                        "One part of the " + sideLabel + " expression is too large or complex to compile in"
                        + " term: '" + originalTerm + "'. Reduce the number of OR alternatives or wildcards (*)"
                        + " within each parenthesised group, or split this into multiple simpler lexicon terms.");
            }
        }

        warnings.add(
                "This term's " + sideLabel + " expression contains NEAR/FOLLOWEDBY structure; its single"
                + " gap-embedded pattern was not safe to compile (predicted over budget, or rejected by real"
                + " Hyperscan), so it was split into " + leafPatterns.size() + " independent parts instead"
                + " (each individually Hyperscan-validated)"
                + " — see" + ("excluded (AND NOT)".equals(sideLabel) ? " exclusionRegex" : " regexPattern")
                + " in the response. IMPORTANT — the parts are combined with a boolean AND (natively via"
                + " Hyperscan's logical combination for /compile/bundle, or by the caller for /compile and"
                + " /compile/csv) and match when ALL parts are found ANYWHERE in the message, independently"
                + " of each other. The NEAR/FOLLOWEDBY distance and order relationship between the parts is"
                + " NOT encoded in these patterns at all — it is conveyed separately, as literal operator"
                + " text, in resolvedPatterns; a caller that needs to enforce proximity precisely must read"
                + " resolvedPatterns and apply that logic itself (Hyperscan here only confirms every"
                + " individual part appears somewhere in the message)."
                + " Term: '" + originalTerm + "'.");

        return List.copyOf(leafPatterns);
    }

    // ── Pre-processing ────────────────────────────────────────────────────────

    /**
     * Normalises the raw expression before tokenizing:
     * <ol>
     *   <li>Trim whitespace</li>
     *   <li>Unescape CSV double-quote encoding: {@code ""} → {@code "}</li>
     *   <li>Unicode NFC normalisation (ICU4J) for consistent multi-language handling</li>
     * </ol>
     *
     * <p>Outer {@code "..."} wrapping is intentionally NOT stripped here —
     * {@link Tokenizer} recognises a quoted phrase as its own token type,
     * and {@link ExpressionParser}/{@link PatternCodeGenerator} handle its
     * content as always-literal. Stripping quotes at this stage would expose
     * their content to normal tokenization, silently losing the "always
     * literal" guarantee quotes are supposed to provide.
     */
    private String preprocess(String raw) {
        String normalizedText = raw.trim();
        normalizedText = normalizedText.replace("\"\"", "\"");
        try {
            normalizedText = Normalizer2.getNFCInstance().normalize(normalizedText);
        } catch (Exception e) {
            log.debug("ICU4J normalisation skipped: {}", e.getMessage());
        }
        return normalizedText;
    }
}
