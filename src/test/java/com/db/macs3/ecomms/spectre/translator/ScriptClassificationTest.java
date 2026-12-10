package com.db.macs3.ecomms.spectre.translator;

import com.db.macs3.ecomms.spectre.hyperscan.HyperscanCompiler;
import com.db.macs3.ecomms.spectre.model.ScriptType;
import com.db.macs3.ecomms.spectre.util.ScriptDetector;
import com.gliwka.hyperscan.wrapper.Database;
import com.gliwka.hyperscan.wrapper.Expression;
import com.gliwka.hyperscan.wrapper.Scanner;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Char-based vs word-based gap selection and ASCII / non-ASCII flag decisions:
 * <ul>
 *   <li>NEAR/FOLLOWEDBY operands are classified from the author's words, not from generated regex text
 *       whose escapes ({@code \S*}, {@code \b}) read as Latin letters;</li>
 *   <li>scripts the detector does not know are never reported as Latin, and space-free scripts such as
 *       Khmer get a character gap and no Latin word boundaries;</li>
 *   <li>Regex-type term flags follow the pattern's content: UTF8 for non-ASCII, UCP unless {@code \b}.</li>
 * </ul>
 */
@DisplayName("Script classification and ASCII/non-ASCII flags")
class ScriptClassificationTest {

    private static HyperscanCompiler compiler;
    private static TermSyntaxTranslator inlineTranslator;

    @BeforeAll
    static void setUp() {
        compiler = new HyperscanCompiler();
        compiler.selfTest();
        inlineTranslator = new TermSyntaxTranslator(compiler, true);
    }

    private static TranslationResult.Success translate(String term) {
        TranslationResult result = inlineTranslator.translate(term);
        assertThat(result).as(term).isInstanceOf(TranslationResult.Success.class);
        return (TranslationResult.Success) result;
    }

    private static int hits(String pattern, int flags, String text) {
        try (Database db = Database.compile(new Expression(pattern, compiler.toExpressionFlags(flags)));
             Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            return scanner.scan(db, text).size();
        } catch (Exception e) {
            throw new AssertionError("Hyperscan rejected " + pattern + ": " + e.getMessage(), e);
        }
    }

    @Nested
    @DisplayName("A — operands are classified from source words, not generated regex")
    class SourceTextClassification {

        @Test
        @DisplayName("Devanagari with a wildcard keeps the word gap and stays one pattern")
        void devanagariWildcard_wordGap() {
            TranslationResult.Success s = translate("(सोना*) NEAR{2} (बाज़ार)");
            assertThat(s.hsPatterns()).hasSize(1);
            assertThat(s.hsPatterns().getFirst()).contains("(?:\\s+\\S+){0,2}\\s+").doesNotContain("[\\s\\S]{0,");
        }

        @Test
        @DisplayName("Hangul with a wildcard keeps Hangul's own width (1×5+1), not MIXED_CJK's (1×4+1)")
        void hangulWildcard_keepsHangulWidth() {
            TranslationResult.Success s = translate("(주식*) NEAR{1} (조작)");
            assertThat(s.hsPatterns().getFirst()).contains("[\\s\\S]{0,6}");
        }

        @Test
        @DisplayName("Pure Arabic FOLLOWEDBY with a wildcard raises no mixed RTL/LTR warning")
        void arabicWildcard_noRtlWarning() {
            TranslationResult.Success s = translate("(سوق*) FOLLOWEDBY{2} (سعر)");
            assertThat(s.warnings()).noneMatch(w -> w.contains("RTL"));
        }

        @Test
        @DisplayName("Latin + Arabic FOLLOWEDBY still warns about mixed direction")
        void latinArabic_stillWarns() {
            TranslationResult.Success s = translate("(price) FOLLOWEDBY{2} (سعر)");
            assertThat(s.warnings()).anyMatch(w -> w.contains("RTL"));
        }
    }

    @Nested
    @DisplayName("B — unknown scripts are never Latin")
    class UnknownScripts {

        @Test
        @DisplayName("Khmer, Tai Tham and Javanese are space-free; Syriac is RTL; Ethiopic is MIXED")
        void detection() {
            assertThat(ScriptDetector.detect("តម្លៃ")).isEqualTo(ScriptType.THAI);
            assertThat(ScriptDetector.detect("ᨠᩣ᩠ᨶ")).isEqualTo(ScriptType.THAI);
            assertThat(ScriptDetector.detect("ꦲꦤ")).isEqualTo(ScriptType.THAI);
            assertThat(ScriptDetector.detect("ܫܠܡܐ")).isEqualTo(ScriptType.ARABIC);
            assertThat(ScriptDetector.detect("ሰላም")).isEqualTo(ScriptType.MIXED);
            assertThat(ScriptDetector.detectCombined("price", "ሰላም")).isEqualTo(ScriptType.MIXED);
            assertThat(ScriptDetector.detectCombined("سعر", "ሰላም")).isEqualTo(ScriptType.MIXED);
            assertThat(ScriptDetector.detect("🙂 123 !")).isEqualTo(ScriptType.LATIN);
        }

        @Test
        @DisplayName("isLatinFamily: Latin, Greek, Cyrillic letters and shared digits only")
        void latinFamily() {
            for (int cp : "aZé9жλԱა٣５".codePoints().toArray()) {
                boolean expected = cp != '٣'; // Arabic-Indic digit belongs to the Arabic script
                assertThat(ScriptDetector.isLatinFamily(cp)).as(new String(Character.toChars(cp))).isEqualTo(expected);
            }
            for (int cp : "តሰ用가שع-_ 🙂".codePoints().toArray()) {
                if (cp == '_') {
                    continue; // not a letter or digit; boundaries treat '_' via the ASCII path
                }
                assertThat(ScriptDetector.isLatinFamily(cp)).as(new String(Character.toChars(cp))).isFalse();
            }
        }

        @Test
        @DisplayName("Khmer NEAR gets a character gap, no Latin boundaries, and matches words written without spaces")
        void khmerNear_charGapNoBoundaries() {
            TranslationResult.Success s = translate("(តម្លៃ) NEAR{2} (ទីផ្សារ)");
            String pattern = s.hsPatterns().getFirst();
            assertThat(pattern).contains("[\\s\\S]{0,14}").doesNotContain("(?:^|");
            assertThat(hits(pattern, s.hsFlags(), "តម្លៃទីផ្សារ")).isPositive();
        }
    }

    @Nested
    @DisplayName("E — Regex-type flags follow the pattern's content")
    class RegexTermFlags {

        private static final int ASCII = 3;          // CASELESS | DOTALL
        private static final int UTF8 = 3 | 32;      // + UTF8, no UCP (pattern has \b)
        private static final int UNICODE = 3 | 32 | 64;

        @Test
        @DisplayName("flag decisions")
        void flags() {
            assertThat(HyperscanCompiler.regexTermFlags("price|rigging")).isEqualTo(ASCII);
            assertThat(HyperscanCompiler.regexTermFlags("\\bprice\\b")).isEqualTo(ASCII);
            assertThat(HyperscanCompiler.regexTermFlags("привет")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("über")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("\\x{439}")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("\\x{41}")).isEqualTo(ASCII);
            assertThat(HyperscanCompiler.regexTermFlags("\\p{Han}+")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("\\b价格\\b")).isEqualTo(UTF8);
            assertThat(HyperscanCompiler.regexTermFlags("\\Bcafé")).isEqualTo(UTF8);
            // not word-boundary assertions: backspace in a class, an escaped backslash, a \Q..\E literal
            assertThat(HyperscanCompiler.regexTermFlags("[\\b]привет")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("\\\\bпривет")).isEqualTo(UNICODE);
            assertThat(HyperscanCompiler.regexTermFlags("\\Q\\b\\Eпривет")).isEqualTo(UNICODE);
        }

        @Test
        @DisplayName("non-Latin-script regexes compile and match case-insensitively in real Hyperscan")
        void realHyperscan() {
            assertThat(hits("привет", HyperscanCompiler.regexTermFlags("привет"), "ПРИВЕТ всем")).isPositive();
            assertThat(hits("über", HyperscanCompiler.regexTermFlags("über"), "ÜBER alles")).isPositive();
            assertThat(hits("\\x{439}", HyperscanCompiler.regexTermFlags("\\x{439}"), "й")).isPositive();
            assertThat(hits("\\bprice\\b", HyperscanCompiler.regexTermFlags("\\bprice\\b"), "the price")).isPositive();
            assertThat(hits("\\bprice\\b", HyperscanCompiler.regexTermFlags("\\bprice\\b"), "prices")).isZero();
        }

        @Test
        @DisplayName("a \\b pattern with CJK compiles now (it used to fail under UCP), but \\b next to CJK never holds")
        void wordBoundaryNextToNonAscii_compilesButCannotMatch() {
            // Hyperscan's \b is ASCII-only without UCP, and UCP rejects \b: no flag set makes this match.
            assertThat(hits("\\b价格\\b", HyperscanCompiler.regexTermFlags("\\b价格\\b"), "x 价格 y")).isZero();
            assertThat(hits("\\bprice 价格", HyperscanCompiler.regexTermFlags("\\bprice 价格"), "the PRICE 价格")).isPositive();
        }
    }
}
