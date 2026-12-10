package com.db.macs3.ecomms.spectre.translator;

import com.db.macs3.ecomms.spectre.model.ScriptType;
import com.db.macs3.ecomms.spectre.util.ScriptDetector;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

/**
 * Walks an {@link Ast} and generates the Hyperscan PCRE text, recording flag needs and warnings in
 * a {@link ParseContext}. Hyperscan supports no lookaround or backreferences, so every construct
 * below is plain alternation and bounded/unbounded repetition.
 *
 * <p><b>Nodes</b>
 * <ul>
 *   <li><b>OR</b> → {@code (?:a|b|c)}.</li>
 *   <li><b>AND</b> → every ordering of the operands joined by {@code [\s\S]*}, alternated:
 *       {@code (?:A[\s\S]*B|B[\s\S]*A)}. Operand count is capped ({@link ParseContext#MAX_AND_OPERANDS}).</li>
 *   <li><b>AND NOT</b> → the required side's pattern is returned; the excluded side (its operands
 *       OR'd) is recorded through {@link ParseContext#setexclusionRegex}. The term matches iff the
 *       required pattern is found AND the exclusion pattern is not — see {@link Ast.AndNot}.</li>
 *   <li><b>NEAR / FOLLOWEDBY</b> → a gap-embedded pattern from {@link MultiLanguagePatternBuilder}.</li>
 *   <li><b>Word / Phrase / QuotedPhrase</b> → an escaped literal, described next.</li>
 * </ul>
 *
 * <p><b>Literals.</b> A bare word is scanned code point by code point ({@link #encodeWord}):
 * <ul>
 *   <li>{@code *} → {@code \S*} (zero or more non-whitespace characters);</li>
 *   <li>{@code ?} → {@code \S} (exactly one non-whitespace character), so {@code I?ll} matches
 *       "I'll" and {@code he?d} matches "held";</li>
 *   <li>an emoji code point → {@code \x{HEX}}; any other non-ASCII character is kept literally.
 *       Both set {@link ParseContext#setNeedsUtf8};</li>
 *   <li>PCRE metacharacters ({@code \ . ^ $ | + ( ) [ ] { } < >}) are escaped.</li>
 * </ul>
 * A bare multi-word phrase joins its words with one literal space (not a flexible gap). A
 * double-quoted phrase ({@link #encodeQuotedPhrase}) means "match exactly", so {@code *} and
 * {@code ?} in it are escaped literal characters, never wildcards.
 *
 * <p><b>Whole-word matching.</b> Each literal is wrapped in {@code \b} at an edge whose first/last
 * source character is an ASCII word character ({@code [A-Za-z0-9_]}), so {@code pd} matches the word
 * "pd" but not the "pd" inside "updates" ({@link #withWordBoundaries}):
 * <ul>
 *   <li>a wildcard edge or non-word edge ({@code $100}, {@code u.s.}) gets no {@code \b}, so
 *       {@code pd*} matches "pdf" and {@code *pd*} matches "updates" — the wildcard is the author's
 *       explicit substring opt-in;</li>
 *   <li>a term containing non-ASCII text gets boundaries too (on its ASCII word edges); emitting one
 *       makes the term compile under UTF8 WITHOUT UCP ({@link ParseContext#computeFlags()}), because
 *       Hyperscan rejects {@code \b} in UCP mode;</li>
 *   <li>the trailing {@code \b} is omitted when {@link ParseContext#isTrailingBoundaries()} is
 *       false — see {@link ParseContext}.</li>
 * </ul>
 */
final class PatternCodeGenerator {

    /**
     * PCRE metacharacters that always need escaping ({@code *} and {@code ?} are handled separately).
     */
    private static final String PCRE_META = "\\.^$|+()[]{}<>";

    /**
     * The unbounded gap AND joins its operands with: any character, any number of times. Built from
     * {@code [\s\S]} rather than {@code .*} so it matches newlines whatever the DOTALL flag says.
     */
    private static final String UNBOUNDED_GAP = "[\\s\\S]*";

    private PatternCodeGenerator() {
    }

    /**
     * Generates the Hyperscan pattern for {@code ast}, mutating {@code ctx} with discovered flag needs
     * and, for an AND NOT node, the exclusion pattern. The result is a complete, standalone pattern:
     * non-ASCII word-boundary placeholders are resolved against their final position
     * ({@link #resolveBoundaries}).
     */
    static String generate(Ast ast, ParseContext ctx) {
        return resolveBoundaries(generateRaw(ast, ctx));
    }

    /**
     * The recursive generator. Its output may still contain {@link #LEAD_BOUNDARY}/{@link #TRAIL_BOUNDARY}
     * placeholders, which only make sense once the whole pattern exists; callers outside this class use
     * {@link #generate}.
     */
    private static String generateRaw(Ast ast, ParseContext ctx) {
        return switch (ast) {
            case Ast.Or or -> generateOr(or, ctx);
            case Ast.And and -> generateAnd(and, ctx);
            case Ast.AndNot andNot -> generateAndNot(andNot, ctx);
            case Ast.Near near -> generateNear(near, ctx);
            case Ast.FollowedBy fb -> generateFollowedBy(fb, ctx);
            case Ast.Not ignored -> throw new IllegalStateException(
                    "unreachable — every Ast.Not is folded into Ast.AndNot (or rejected) by "
                    + "ExpressionParser.parseAnd() before an Ast is ever returned; see Ast.Not Javadoc");
            case Ast.Word w -> withWordBoundaries(encodeWord(w.text(), ctx), w.text(), ctx);
            case Ast.Phrase p -> withWordBoundaries(generatePhrase(p, ctx), String.join(" ", p.words()), ctx);
            case Ast.QuotedPhrase q -> withWordBoundaries(encodeQuotedPhrase(q.text(), ctx), q.text(), ctx);
        };
    }

    // ── Whole-word matching ──────────────────────────────────────────────────

    /**
     * Wraps a literal in {@code \b} on each edge whose first/last SOURCE character is an ASCII word
     * character. The decision is made on the raw, pre-encoding text:
     * <ul>
     *   <li>an edge that is a wildcard ({@code *}/{@code ?} in a bare word) or any non-word character
     *       ({@code $100}, {@code u.s.}, {@code #tag}) gets no boundary — {@code \b} between two non-word
     *       characters would demand a word character that is not there;</li>
     *   <li>nothing is added when {@link ParseContext#isWordBoundaries()} is false;</li>
     *   <li>the END edge's {@code \b} is skipped when {@link ParseContext#isTrailingBoundaries()} is
     *       false (Hyperscan rejects a trailing {@code \b} inside a COMBINATION);</li>
     *   <li>an edge that is a non-ASCII letter of a space-delimited script ({@code ü}, {@code ê},
     *       {@code ж}; not Hebrew/Arabic/Indic/CJK — see {@link #isSpaceDelimitedWordCodePoint}) gets a placeholder instead, resolved by {@link #resolveBoundaries} into an
     *       explicit {@link #NON_WORD} check — Hyperscan's {@code \b} is ASCII-only without UCP and
     *       unsupported with it. That form is COMBINATION-safe, so it is kept on the trailing edge even
     *       when {@code isTrailingBoundaries()} is false.</li>
     * </ul>
     */
    private static String withWordBoundaries(String encoded, String rawText, ParseContext ctx) {
        if (!ctx.isWordBoundaries() || rawText.isEmpty()) {
            return encoded;
        }
        String prefix = edgeBoundary(rawText.codePointAt(0), true, LEAD_BOUNDARY, ctx);
        String suffix = edgeBoundary(rawText.codePointBefore(rawText.length()),
                ctx.isTrailingBoundaries(), TRAIL_BOUNDARY, ctx);
        return prefix + encoded + suffix;
    }

    /**
     * The boundary for one edge of a literal: the placeholder for a non-ASCII Latin-family letter,
     * {@code \b} for an ASCII word character (when {@code asciiBoundaryAllowed}), otherwise nothing.
     * Emitting {@code \b} marks the context so the term's flags omit UCP.
     */
    private static String edgeBoundary(int codePoint, boolean asciiBoundaryAllowed, char placeholder,
                                       ParseContext ctx) {
        if (codePoint > 0x7F) {
            return isSpaceDelimitedWordCodePoint(codePoint) ? String.valueOf(placeholder) : "";
        }
        if (!asciiBoundaryAllowed || !isAsciiWordChar((char) codePoint)) {
            return "";
        }
        ctx.markBoundaryEmitted();
        return "\\b";
    }

    // ── Non-ASCII word boundaries ────────────────────────────────────────────

    /**
     * One character that ends a Latin-family word: ASCII non-word characters, Latin-1 punctuation and
     * symbols (NBSP, {@code «»}, {@code ¿}), general punctuation/symbols ({@code U+2000-2BFF}), and every
     * character of a script that is not part of the word — Hebrew/Arabic/Indic/Thai/Lao/Tibetan/Myanmar,
     * Hangul, CJK/Kana (incl. CJK punctuation and the ideographic space), fullwidth forms, emoji. So
     * {@code café} matches in "喝café了" and "café noir", but not inside "cafés": Latin, Greek,
     * Cyrillic, Armenian and Georgian letters (and digits, {@code _}) are never in this class. Written as
     * explicit ranges, not {@code \W}/{@code \p{L}}: {@code \W} would treat {@code ü} as a boundary, and
     * Unicode property classes make Hyperscan reject even a single word as "Pattern is too large"
     * (verified). Only ever emitted for a term with non-ASCII text, which always compiles under UTF8.
     */
    static final String NON_WORD = "[\\x00-\\x2F\\x3A-\\x40\\x5B-\\x5E\\x60\\x7B-\\x7F"
            + "\\x{80}-\\x{A9}\\x{AB}-\\x{B4}\\x{B6}-\\x{B9}\\x{BB}-\\x{BF}\\x{D7}\\x{F7}"
            + "\\x{590}-\\x{109F}\\x{1100}-\\x{11FF}\\x{2000}-\\x{2BFF}\\x{2E00}-\\x{A4CF}\\x{AC00}-\\x{D7FF}"
            + "\\x{F900}-\\x{FAFF}\\x{FE30}-\\x{FE4F}\\x{FF00}-\\x{FFEF}\\x{1F000}-\\x{1FAFF}\\x{20000}-\\x{3134F}]";

    /** Placeholder for a non-ASCII leading boundary; private-use, escaped if it appears in a term. */
    static final char LEAD_BOUNDARY = '';
    /** Placeholder for a non-ASCII trailing boundary; private-use, escaped if it appears in a term. */
    static final char TRAIL_BOUNDARY = '';

    /**
     * A letter or digit of the Latin family ({@link ScriptType#LATIN}: Latin, Greek, Cyrillic,
     * Armenian, Georgian) — the scripts whose words are reliably whole tokens between spaces. Excluded
     * on purpose: CJK/Kana/Hangul/Thai (written without spaces), Hebrew/Arabic (prefixes such as
     * ב/ו/ال attach to the word, so "שוק" must still match inside "בשוק"), Indic (suffixes attach),
     * and emoji/symbols (not word characters).
     */
    private static boolean isSpaceDelimitedWordCodePoint(int codePoint) {
        // Explicit Latin-family check: detect() of a lone letter from an unrecognised script used to
        // return LATIN, which put Latin boundaries on Khmer and other space-free words.
        return ScriptDetector.isLatinFamily(codePoint);
    }

    /** What lies next to a token: the pattern edge, whitespace ({@code \s…}), or anything else. */
    private enum Ctx { EDGE, SPACE, OTHER }

    /** The role a {@link #tokenize} token plays when tracking {@link Ctx} through groups. */
    private enum TokenKind { OPEN, CLOSE, ALTERNATION, PLACEHOLDER, SPACE, ATOM }

    /**
     * One token of generated pattern text: a {@code (?:}/{@code (} opener, {@code |}, or an atom with its
     * optional quantifier. Atoms are {@code \x{..}}, any other escape, a character class (a {@code ]}
     * right after {@code [} or {@code [^} is a member), or one code point — {@code )} included. Only the
     * constructs this class emits need to be understood.
     */
    private static final Pattern PATTERN_TOKEN = Pattern.compile(
            "\\(\\?:|\\(|\\|"
                    + "|(?:\\\\x\\{[^}]*}|\\\\[\\s\\S]|\\[\\^?]?(?:\\\\[\\s\\S]|[^\\]\\\\])*]|[\\s\\S])"
                    + "(?:[*+?]|\\{\\d+(?:,\\d*)?})?");

    /**
     * Replaces the boundary placeholders in a complete pattern with a form valid at that position.
     * Hyperscan rejects {@code ^} anywhere but the start ("Embedded start anchors not supported"), and a
     * consumed {@link #NON_WORD} right after a gap's {@code \s+} would demand a second separator:
     * <ul>
     *   <li>leading: {@code (?:^|N)} at the pattern start, nothing right after whitespace ({@code \s}),
     *       {@code N} anywhere else (e.g. after an AND {@code [\s\S]*} gap);</li>
     *   <li>trailing: {@code (?:N|\z)} at the pattern end, nothing right before whitespace,
     *       {@code N} anywhere else. {@code \z}, unlike {@code $}, is accepted inside a COMBINATION.</li>
     * </ul>
     * Position is tracked through groups and alternation: the start of any alternative has the
     * context of its group's start, the end of any alternative the context of its group's end.
     * Package-private so {@link MultiLanguagePatternBuilder} can trial-compile resolved text.
     */
    static String resolveBoundaries(String pattern) {
        if (pattern.indexOf(LEAD_BOUNDARY) < 0 && pattern.indexOf(TRAIL_BOUNDARY) < 0) {
            return pattern;
        }
        List<String> tokens = tokenize(pattern);
        Ctx[] before = neighbourContexts(tokens, true);
        Ctx[] after = neighbourContexts(tokens, false);

        StringBuilder out = new StringBuilder(pattern.length() + 32);
        for (int i = 0; i < tokens.size(); i++) {
            out.append(resolveToken(tokens.get(i), before[i], after[i]));
        }
        return out.toString();
    }

    /** A placeholder token's resolved form ({@link #resolveBoundaries}); any other token unchanged. */
    private static String resolveToken(String token, Ctx before, Ctx after) {
        return switch (token.charAt(0)) {
            case LEAD_BOUNDARY -> switch (before) {
                case EDGE -> "(?:^|" + NON_WORD + ")";
                case SPACE -> "";
                case OTHER -> NON_WORD;
            };
            case TRAIL_BOUNDARY -> switch (after) {
                case EDGE -> "(?:" + NON_WORD + "|\\z)";
                case SPACE -> "";
                case OTHER -> NON_WORD;
            };
            default -> token;
        };
    }

    /**
     * For each token, what lies immediately before it ({@code forward}) or after it (backward), tracked
     * through groups: an alternative starts (or ends) with the context of its enclosing group's start (or
     * end), and placeholders are transparent. Walking backward, {@code )} opens a group and {@code (}
     * closes it.
     */
    private static Ctx[] neighbourContexts(List<String> tokens, boolean forward) {
        int n = tokens.size();
        Ctx[] contexts = new Ctx[n];
        Deque<Ctx> groupStarts = new ArrayDeque<>();
        TokenKind entersGroup = forward ? TokenKind.OPEN : TokenKind.CLOSE;
        Ctx state = Ctx.EDGE;
        for (int k = 0; k < n; k++) {
            int i = forward ? k : n - 1 - k;
            contexts[i] = state;
            TokenKind kind = kindOf(tokens.get(i));
            if (kind == entersGroup) {
                groupStarts.push(state);
            } else {
                state = nextContext(kind, state, groupStarts);
            }
        }
        return contexts;
    }

    /** The context after passing a token that does not enter a group. */
    private static Ctx nextContext(TokenKind kind, Ctx state, Deque<Ctx> groupStarts) {
        return switch (kind) {
            case ALTERNATION -> Objects.requireNonNullElse(groupStarts.peek(), Ctx.EDGE);
            case OPEN, CLOSE -> {   // leaves a group: the context carries on from its last token
                groupStarts.poll();
                yield state;
            }
            case PLACEHOLDER -> state;
            case SPACE -> Ctx.SPACE;
            case ATOM -> Ctx.OTHER;
        };
    }

    private static TokenKind kindOf(String token) {
        return switch (token.charAt(0)) {
            case '(' -> TokenKind.OPEN;
            case ')' -> TokenKind.CLOSE;
            case '|' -> TokenKind.ALTERNATION;
            case LEAD_BOUNDARY, TRAIL_BOUNDARY -> TokenKind.PLACEHOLDER;
            default -> token.startsWith("\\s") ? TokenKind.SPACE : TokenKind.ATOM;
        };
    }

    /** Splits generated pattern text into {@link #PATTERN_TOKEN} tokens. */
    private static List<String> tokenize(String pattern) {
        return PATTERN_TOKEN.matcher(pattern).results().map(MatchResult::group).toList();
    }

    private static boolean isAsciiWordChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
    }

    /**
     * True when any literal in {@code ast} contains a non-ASCII character — the condition under which
     * {@link ParseContext#computeFlags()} adds UCP, and so under which {@code \b} cannot be used. It is
     * computed from the AST before generation so the decision is uniform across every leaf of the term.
     */
    static boolean containsNonAscii(Ast ast) {
        return leafTexts(ast).stream().anyMatch(text -> text.chars().anyMatch(c -> c > 0x7F));
    }

    /**
     * True when at least one literal in {@code ast} would receive a {@code \b} edge. Used to warn only
     * when skipping boundaries actually changes the term's behavior (a pure-CJK term would never have
     * had any).
     */
    static boolean hasBoundaryCandidate(Ast ast) {
        return leafTexts(ast).stream().anyMatch(text -> !text.isEmpty()
                && (isAsciiWordChar(text.charAt(0)) || isAsciiWordChar(text.charAt(text.length() - 1))));
    }

    /**
     * The raw source text of every literal (word, phrase, quoted phrase) in {@code ast}.
     */
    private static List<String> leafTexts(Ast ast) {
        List<String> texts = new ArrayList<>();
        collectLeafTexts(ast, texts);
        return texts;
    }

    private static void collectLeafTexts(Ast ast, List<String> out) {
        switch (ast) {
            case Ast.Or or -> or.operands().forEach(child -> collectLeafTexts(child, out));
            case Ast.And and -> and.operands().forEach(child -> collectLeafTexts(child, out));
            case Ast.AndNot andNot -> {
                collectLeafTexts(andNot.required(), out);
                andNot.excluded().forEach(child -> collectLeafTexts(child, out));
            }
            case Ast.Near near -> {
                collectLeafTexts(near.left(), out);
                collectLeafTexts(near.right(), out);
            }
            case Ast.FollowedBy fb -> {
                collectLeafTexts(fb.left(), out);
                collectLeafTexts(fb.right(), out);
            }
            case Ast.Not not -> collectLeafTexts(not.operand(), out);
            case Ast.Word w -> out.add(w.text());
            case Ast.Phrase p -> out.add(String.join(" ", p.words()));
            case Ast.QuotedPhrase q -> out.add(q.text());
        }
    }

    // ── Operator code generation ─────────────────────────────────────────────

    private static String generateOr(Ast.Or or, ParseContext ctx) {
        List<String> parts = new ArrayList<>(or.operands().size());
        for (Ast operand : or.operands()) {
            parts.add(generateRaw(operand, ctx));
        }
        return "(?:" + String.join("|", parts) + ")";
    }

    /**
     * AND → every ordering of the operands joined by an unbounded gap, alternated together, so
     * {@code "price AND rigging"} becomes {@code (?:price[\s\S]*rigging|rigging[\s\S]*price)}. It
     * matches "price change and market rigging is going on" but not "price change" alone. The operand
     * ceiling is enforced by {@link ExpressionParser}, not here.
     */
    private static String generateAnd(Ast.And and, ParseContext ctx) {
        List<String> operandPatterns = new ArrayList<>(and.operands().size());
        for (Ast operand : and.operands()) {
            operandPatterns.add(generateRaw(operand, ctx));
        }
        return buildUnboundedCoOccurrencePattern(operandPatterns);
    }

    /**
     * AND NOT → returns the required side's pattern and records the excluded side's pattern (every
     * excluded operand OR'd together) in {@link ParseContext#setexclusionRegex}; see {@link Ast.AndNot}
     * for why these cannot be one expression.
     */
    private static String generateAndNot(Ast.AndNot andNot, ParseContext ctx) {
        String requiredPattern = generateRaw(andNot.required(), ctx);

        List<String> excludedPatterns = new ArrayList<>(andNot.excluded().size());
        for (Ast excluded : andNot.excluded()) {
            excludedPatterns.add(generateRaw(excluded, ctx));
        }
        String combinedexclusionRegex = "(?:" + String.join("|", excludedPatterns) + ")";
        ctx.setexclusionRegex(resolveBoundaries(combinedexclusionRegex));

        return requiredPattern;
    }

    /**
     * Builds a gap-embedded NEAR pattern via {@link MultiLanguagePatternBuilder}. Reached from
     * {@code TermSyntaxTranslator#resolveSide}'s single-pattern attempt and from a NEAR nested inside
     * a multi-operand {@code OR}; {@link PatternDecomposer} handles every other NEAR/FOLLOWEDBY node
     * when a side falls back to leaves.
     */
    private static String generateNear(Ast.Near near, ParseContext ctx) {
        String leftPat = generateRaw(near.left(), ctx);
        String rightPat = generateRaw(near.right(), ctx);
        MultiLanguagePatternBuilder.BuildResult nearBuildResult = MultiLanguagePatternBuilder.buildNear(
                leftPat, rightPat, near.distance(),
                PatternComplexityAnalyzer.collectText(near.left()), PatternComplexityAnalyzer.collectText(near.right()));
        propagateProximityResult(nearBuildResult, ctx);
        return nearBuildResult.pattern();
    }

    /**
     * Builds a gap-embedded FOLLOWEDBY pattern; reachable from the same two places as {@link #generateNear}.
     */
    private static String generateFollowedBy(Ast.FollowedBy fb, ParseContext ctx) {
        String leftPat = generateRaw(fb.left(), ctx);
        String rightPat = generateRaw(fb.right(), ctx);
        MultiLanguagePatternBuilder.BuildResult followedByBuildResult = MultiLanguagePatternBuilder.buildFollowedBy(
                leftPat, rightPat, fb.distance(),
                PatternComplexityAnalyzer.collectText(fb.left()), PatternComplexityAnalyzer.collectText(fb.right()));
        propagateProximityResult(followedByBuildResult, ctx);
        return followedByBuildResult.pattern();
    }

    /**
     * Propagates a {@link MultiLanguagePatternBuilder.BuildResult}'s UTF8 need and warning (mixed
     * RTL/LTR FOLLOWEDBY, or a clamped/narrowed gap) into {@code ctx}; the translator reads
     * {@link ParseContext#getWarnings()} back once the term is done.
     */
    private static void propagateProximityResult(MultiLanguagePatternBuilder.BuildResult buildResult, ParseContext ctx) {
        if ((buildResult.recommendedHsFlags() & ParseContext.HS_FLAG_UTF8) != 0) {
            ctx.setNeedsUtf8();
        }
        ctx.addWarning(buildResult.warning());
    }

    // ── AND: unbounded co-occurrence pattern construction ───────────────────────

    /**
     * Builds one pattern for "every operand appears somewhere, in any order, at any distance":
     * {@code (?:seq1|seq2|...)} where each sequence is one permutation of {@code operandPatterns}
     * joined by {@link #UNBOUNDED_GAP}.
     */
    private static String buildUnboundedCoOccurrencePattern(List<String> operandPatterns) {
        List<List<String>> permutations = permutationsOf(operandPatterns);
        List<String> orderedSequences = new ArrayList<>(permutations.size());
        for (List<String> permutation : permutations) {
            orderedSequences.add(String.join(UNBOUNDED_GAP, permutation));
        }
        return "(?:" + String.join("|", orderedSequences) + ")";
    }

    /**
     * Standard backtracking permutation generator — N! permutations for N items.
     */
    private static List<List<String>> permutationsOf(List<String> items) {
        List<List<String>> result = new ArrayList<>();
        permute(new ArrayList<>(items), 0, result);
        return result;
    }

    private static void permute(List<String> items, int fixedPrefixLength, List<List<String>> result) {
        if (fixedPrefixLength == items.size() - 1) {
            result.add(new ArrayList<>(items));
            return;
        }
        for (int swapIndex = fixedPrefixLength; swapIndex < items.size(); swapIndex++) {
            java.util.Collections.swap(items, fixedPrefixLength, swapIndex);
            permute(items, fixedPrefixLength + 1, result);
            java.util.Collections.swap(items, fixedPrefixLength, swapIndex); // backtrack
        }
    }

    // ── Leaf code generation ──────────────────────────────────────────────────

    /**
     * A bare multi-word phrase such as {@code (bomb this place)}: each word is encoded by
     * {@link #encodeWord} (so wildcards and emoji work) and the words are joined by ONE literal space.
     * This is a phrase, deliberately not a flexible {@code \s+} gap.
     */
    private static String generatePhrase(Ast.Phrase phrase, ParseContext ctx) {
        List<String> encoded = new ArrayList<>(phrase.words().size());
        for (String word : phrase.words()) {
            encoded.add(encodeWord(word, ctx));
        }
        return String.join(" ", encoded);
    }

    /**
     * Encodes one bare word in a single code-point pass — wildcards, emoji, non-ASCII text and
     * metacharacter escaping are all handled here, so a word mixing a wildcard with a non-ASCII
     * character (German {@code verschwör*}) expands correctly. See the class Javadoc for the rules.
     */
    static String encodeWord(String word, ParseContext ctx) {
        StringBuilder patternBuilder = new StringBuilder(word.length() * 2);
        int charIndex = 0;
        while (charIndex < word.length()) {
            int codePoint = word.codePointAt(charIndex);
            int charCountForCodePoint = Character.charCount(codePoint);

            if (codePoint == '*') {
                patternBuilder.append("\\S*");
            } else if (codePoint == '?') {
                // Single-character wildcard — "exactly one non-whitespace character" —
                // never a literal question mark and never a live PCRE quantifier. See
                // class Javadoc for why this replaces the earlier always-literal escaping.
                patternBuilder.append("\\S");
            } else if (isEmojiCodePoint(codePoint) || codePoint == LEAD_BOUNDARY || codePoint == TRAIL_BOUNDARY) {
                patternBuilder.append(String.format("\\x{%X}", codePoint));
                ctx.setNeedsUtf8();
            } else if (codePoint > 0x7F) {
                patternBuilder.appendCodePoint(codePoint); // literal non-ASCII; UTF8 flag handles matching
                ctx.setNeedsUtf8();
            } else {
                char asciiChar = (char) codePoint;
                if (PCRE_META.indexOf(asciiChar) >= 0) {
                    patternBuilder.append('\\');
                }
                patternBuilder.append(asciiChar);
            }
            charIndex += charCountForCodePoint;
        }
        return patternBuilder.toString();
    }

    /**
     * Encodes a double-quoted phrase's inner text. Unlike {@link #encodeWord}, {@code *} and
     * {@code ?} are escaped as literal characters: quotes mean "match this exactly".
     */
    static String encodeQuotedPhrase(String text, ParseContext ctx) {
        StringBuilder patternBuilder = new StringBuilder(text.length() * 2);
        int charIndex = 0;
        while (charIndex < text.length()) {
            int codePoint = text.codePointAt(charIndex);
            int charCountForCodePoint = Character.charCount(codePoint);

            if (isEmojiCodePoint(codePoint) || codePoint == LEAD_BOUNDARY || codePoint == TRAIL_BOUNDARY) {
                patternBuilder.append(String.format("\\x{%X}", codePoint));
                ctx.setNeedsUtf8();
            } else if (codePoint > 0x7F) {
                patternBuilder.appendCodePoint(codePoint);
                ctx.setNeedsUtf8();
            } else {
                char asciiChar = (char) codePoint;
                if (PCRE_META.indexOf(asciiChar) >= 0 || asciiChar == '*' || asciiChar == '?') {
                    patternBuilder.append('\\');
                }
                patternBuilder.append(asciiChar);
            }
            charIndex += charCountForCodePoint;
        }
        return patternBuilder.toString();
    }

    /**
     * True for a code point in an emoji block (emoticons, symbols, transport, flags, supplemental
     * blocks, dingbats). Such code points are emitted as {@code \x{HEX}}.
     */
    static boolean isEmojiCodePoint(int codePoint) {
        return (codePoint >= 0x1F600 && codePoint <= 0x1F64F)
                || (codePoint >= 0x1F300 && codePoint <= 0x1F5FF)
                || (codePoint >= 0x1F680 && codePoint <= 0x1F6FF)
                || (codePoint >= 0x1F700 && codePoint <= 0x1F77F)
                || (codePoint >= 0x1F780 && codePoint <= 0x1F7FF)
                || (codePoint >= 0x1F800 && codePoint <= 0x1F8FF)
                || (codePoint >= 0x1F900 && codePoint <= 0x1F9FF)
                || (codePoint >= 0x1FA00 && codePoint <= 0x1FA6F)
                || (codePoint >= 0x1FA70 && codePoint <= 0x1FAFF)
                || (codePoint >= 0x2600 && codePoint <= 0x26FF)
                || (codePoint >= 0x2700 && codePoint <= 0x27BF)
                || (codePoint >= 0xFE00 && codePoint <= 0xFE0F)
                || (codePoint >= 0x1F1E0 && codePoint <= 0x1F1FF)
                || (codePoint >= 0x1F100 && codePoint <= 0x1F1FF);
    }
}
