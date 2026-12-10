package com.db.macs3.ecomms.spectre.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reference for the downstream services: how a Java-regex consumer must evaluate the {@code \b} this service emits.
 *
 * <p>The Compile Service puts {@code \b} on ASCII word edges. Java's {@code \b} (with or without
 * {@code UNICODE_CHARACTER_CLASS}) gets mixed-script text wrong: with it, {@code 用}/{@code が}/{@code 을} are
 * letters, so {@code \bWhatsApp\b} misses "用WhatsApp聊"; without it, {@code ü} is a separator, so {@code \bber\b}
 * hits "über". The rule used platform-wide instead: a word is a run of Latin-family letters (Latin, Greek,
 * Cyrillic, Armenian, Georgian, plus combining accents), digits and {@code _}; any other character — including
 * CJK, Kana, Hangul, Thai, Arabic, Hebrew, Indic and emoji — ends it. This mirrors
 * {@code PatternCodeGenerator.NON_WORD}, the explicit boundary used on non-ASCII Latin-family edges.
 *
 * <p>The Lexicon Scan Engine and Lexicon Scanner Service carry an identical copy of this class in the same
 * package — keep the three in step. In this service it is used by the reference matcher
 * ({@code ResolvedPatternMatcher}, test tree).
 */
public final class WordBoundaries {

    /** One character that belongs to a word under the platform rule. */
    public static final String WORD_CHAR = "[\\p{IsLatin}\\p{IsGreek}\\p{IsCyrillic}\\p{IsArmenian}\\p{IsGeorgian}"
            + "\\p{InCombiningDiacriticalMarks}\\p{Nd}_&&[^\\x{FF00}-\\x{FFEF}]]";

    /** {@code \b} under the platform rule: a word character on exactly one side. */
    public static final String BOUNDARY =
            "(?:(?<=" + WORD_CHAR + ")(?!" + WORD_CHAR + ")|(?<!" + WORD_CHAR + ")(?=" + WORD_CHAR + "))";

    private WordBoundaries() {
    }

    /**
     * Replaces every {@code \b} word-boundary assertion with {@link #BOUNDARY}. Leaves {@code \b} inside a
     * character class (backspace), an escaped backslash followed by {@code b}, and {@code \Q...\E} literals alone.
     */
    public static String forJava(String pattern) {
        if (pattern == null || !pattern.contains("\\b")) {
            return pattern;
        }
        return TOKEN.matcher(pattern).replaceAll(token ->
                Matcher.quoteReplacement(token.group().equals("\\b") ? BOUNDARY : token.group()));
    }

    /**
     * One token of a Java regex, so that only a top-level {@code \b} is ever seen on its own: a
     * {@code \Q...\E} literal (to the end if unclosed), a whole character class (a {@code ]} right after
     * {@code [} or {@code [^} is a member; to the end if unclosed), any other escape, or one character.
     */
    private static final Pattern TOKEN = Pattern.compile(
            "\\\\Q[\\s\\S]*?(?:\\\\E|\\z)"
                    + "|\\[\\^?]?(?:\\\\[\\s\\S]|[^\\]\\\\])*(?:]|\\z)"
                    + "|\\\\[\\s\\S]"
                    + "|[\\s\\S]");
}
