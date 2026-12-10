package com.db.macs3.ecomms.spectre.translator;

import java.util.ArrayList;
import java.util.List;

/**
 * Mutable state carried through {@link PatternCodeGenerator} while it walks one term's {@link Ast}:
 * whether the term needs UTF8/UCP, the (at most one) AND NOT exclusion pattern, warnings, and how
 * literals are wrapped in word boundaries.
 *
 * <p><b>Flags.</b> {@link #computeFlags()} gives {@code CASELESS}, plus {@code UTF8} once any
 * non-ASCII character (including emoji) was encoded, plus {@code UCP} alongside it ONLY when no
 * {@code \b} word boundary was emitted ({@link #markBoundaryEmitted()}): Hyperscan rejects {@code \b}
 * under UCP, while UTF8 alone accepts it and still folds case for non-ASCII letters (verified against
 * real Hyperscan). Without UCP, {@code \b}/{@code \s}/{@code \w} are ASCII-only, so a non-ASCII letter
 * next to an ASCII edge counts as a boundary — far closer to whole-word than no boundary at all. {@code DOTALL} is not set because no generated
 * gap uses a bare {@code .}; every gap is built from {@code \s}, {@code \S} or {@code [\s\S]}.
 *
 * <p><b>Exclusion.</b> {@code AND NOT} cannot be one Hyperscan expression, so {@link #exclusionRegex}
 * carries the excluded side's own valid pattern for the caller to check separately
 * ({@link Ast.AndNot}).
 *
 * <p><b>Word boundaries</b> ({@link #isWordBoundaries()}, {@link #isTrailingBoundaries()}) are fixed
 * per term before generation; see those constructors and {@link PatternCodeGenerator}.
 */
class ParseContext {

    /**
     * HS_FLAG_CASELESS (1) — always applied.
     */
    static final int HS_FLAG_CASELESS = 1;
    /**
     * HS_FLAG_UTF8 (32) — treat pattern as UTF-8; needed for non-ASCII content.
     */
    static final int HS_FLAG_UTF8 = 32;
    /**
     * HS_FLAG_UCP (64) — use Unicode character properties; applied alongside UTF8.
     */
    static final int HS_FLAG_UCP = 64;

    /**
     * Maximum operands at one AND level. {@link PatternCodeGenerator#generateAnd} enumerates every
     * ordering of the operands (N! permutations), so 5 operands is already 120 alternatives of the
     * combined sub-patterns; beyond this Hyperscan reliably rejects the pattern as too large.
     * {@link ExpressionParser} enforces the limit at parse time.
     */
    static final int MAX_AND_OPERANDS = 5;

    private boolean needsUtf8 = false;
    private boolean boundaryEmitted = false;
    private String exclusionRegex = null;
    private final List<String> warnings = new ArrayList<>();
    private final boolean wordBoundaries;
    private final boolean trailingBoundaries;

    /**
     * Whole-word matching enabled on both edges (the default) — see {@link #isWordBoundaries()}.
     */
    ParseContext() {
        this(true, true);
    }

    ParseContext(boolean wordBoundaries) {
        this(wordBoundaries, true);
    }

    /**
     * @param wordBoundaries     whether {@link PatternCodeGenerator} wraps literal
     *                           words/phrases in {@code \b...\b}. {@link TermSyntaxTranslator}
     *                           always passes {@code true} for a real term, non-ASCII ones
     *                           included — UCP is then dropped (see {@link #computeFlags()}).
     * @param trailingBoundaries whether the END edge of a literal gets its {@code \b}. Must be
     *                           {@code false} for leaves that will be sub-expressions of a native
     *                           {@code HS_FLAG_COMBINATION} (a decomposition-fallback term with no
     *                           AND NOT): Hyperscan refuses a combination whose sub-expression ends
     *                           in an assertion ("Have unordered match in sub-expressions" —
     *                           verified for {@code \b}, {@code $} and {@code (?:\W|$)} alike),
     *                           while a LEADING {@code \b} is accepted.
     */
    ParseContext(boolean wordBoundaries, boolean trailingBoundaries) {
        this.wordBoundaries = wordBoundaries;
        this.trailingBoundaries = trailingBoundaries;
    }

    /**
     * @return true when the end edge of a literal may carry {@code \b} — see the constructor.
     */
    boolean isTrailingBoundaries() {
        return trailingBoundaries;
    }

    /**
     * @return true when literal words/phrases must match as whole words. The flag
     * is decided once per term up front (not discovered during generation, like
     * {@link #isNeedsUtf8()}) because a boundary already emitted into one leaf
     * cannot be taken back once a LATER leaf turns out to need UCP.
     */
    boolean isWordBoundaries() {
        return wordBoundaries;
    }

    /**
     * Records that a {@code \b} was emitted into this term's pattern text, so {@link #computeFlags()}
     * must not add UCP (Hyperscan rejects {@code \b} in UCP mode).
     */
    void markBoundaryEmitted() {
        this.boundaryEmitted = true;
    }

    /**
     * Mark that a non-ASCII character was encountered.
     */
    void setNeedsUtf8() {
        this.needsUtf8 = true;
    }

    /**
     * Records a non-fatal precision/behavior warning discovered while
     * generating this term's pattern(s) — e.g. a mixed RTL+LTR FOLLOWEDBY
     * direction warning, or a char-based NEAR/FOLLOWEDBY gap clamped to
     * {@link MultiLanguagePatternBuilder#MAX_CHAR_GAP}. Null/blank is
     * ignored so callers can pass a possibly-absent warning unconditionally.
     */
    void addWarning(String warning) {
        if (warning != null && !warning.isBlank()) {
            warnings.add(warning);
        }
    }

    /**
     * @return every warning recorded so far via {@link #addWarning}, in
     * recording order. Read by {@link TermSyntaxTranslator#translate} after
     * generating (and re-generating, if decomposition falls back) each side,
     * so the term's final {@code TranslationResult.Success.warnings()} always
     * includes anything discovered while building the pattern(s) — not just
     * the decomposition/AND-NOT warnings assembled directly there.
     */
    List<String> getWarnings() {
        return List.copyOf(warnings);
    }

    /**
     * Records the Hyperscan-valid pattern that must NOT match the same
     * message for an {@code AND NOT} term to be considered matched.
     * A term has at most one AND-NOT "level", so this is set at most once —
     * chained {@code AND NOT X AND NOT Y} combines X and Y's patterns into
     * ONE exclusion pattern (via OR) before this is called; see
     * {@link PatternCodeGenerator#generateAndNot}.
     */
    void setexclusionRegex(String pattern) {
        this.exclusionRegex = pattern;
    }

    boolean isNeedsUtf8() {
        return needsUtf8;
    }

    /**
     * @return the exclusion pattern, or {@code null} when this term has no AND NOT.
     */
    String getexclusionRegex() {
        return exclusionRegex;
    }

    /**
     * @return true when {@link #getexclusionRegex()} is non-null and must be checked by the caller.
     */
    boolean requiresExclusionCheck() {
        return exclusionRegex != null;
    }

    /**
     * Computes the Hyperscan flag bitmask from accumulated context.
     *
     * <ul>
     *   <li>CASELESS (1)  — always</li>
     *   <li>UTF8    (32)  — if non-ASCII present</li>
     *   <li>UCP     (64)  — alongside UTF8, unless a \\b was emitted ({@link #markBoundaryEmitted()};
     *       Hyperscan rejects \\b under UCP). A term with no ASCII word edge (e.g. pure CJK) keeps it.</li>
     * </ul>
     */
    int computeFlags() {
        int flags = HS_FLAG_CASELESS;
        if (needsUtf8) {
            flags |= HS_FLAG_UTF8;
            if (!boundaryEmitted) {
                flags |= HS_FLAG_UCP;
            }
        }
        return flags;
    }
}
