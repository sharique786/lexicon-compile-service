package com.db.macs3.ecomms.spectre.translator;

import com.db.macs3.ecomms.spectre.ResolvedPatternMatcher;
import com.db.macs3.ecomms.spectre.hyperscan.HyperscanCombinationHandler;
import com.db.macs3.ecomms.spectre.hyperscan.HyperscanCompiler;
import com.db.macs3.ecomms.spectre.model.CompilationStatus;
import com.db.macs3.ecomms.spectre.model.TermCompilationResult;
import com.gliwka.hyperscan.wrapper.Database;
import com.gliwka.hyperscan.wrapper.Expression;
import com.gliwka.hyperscan.wrapper.Match;
import com.gliwka.hyperscan.wrapper.Scanner;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regression for reported false hits: a term containing ANY non-ASCII word ("você", "Gespräch") used to
 * get no word boundaries at all, so its short alternatives matched inside longer words — "WA" in
 * "warst"/"was"/"wants", "msg" in "msg_type", "ver" in "leverage". Literals now carry {@code \b} on
 * ASCII word edges whatever else the term contains (compiled under UTF8 without UCP), and the
 * decomposed leaves in {@code regexPattern}/{@code resolvedPatterns} keep the trailing {@code \b} too;
 * only the {@code .hdb} COMBINATION sub-expressions drop it.
 */
@DisplayName("Whole-word matching for terms containing non-ASCII text")
class NonAsciiWholeWordTest {

    static final String PT_TERM = "((((ela) OR (ele) OR (eu) OR (eles) OR (você) OR (voce) OR (responder) OR (atenção) OR (atencao) OR (conversar) OR (verificar) OR (voltar) OR (você viu) OR (voce viu) OR (discutir) OR (não) OR (nao) OR (grupo) OR (bate papo em grupo) OR (informar) OR (olhar) OR (MENSAGEM) OR (msg) OR (fora) OR (pedir) OR (pedidos) OR (receber) OR (referir) OR (responder) OR (resposta) OR (reverter) OR (sala) OR (ver) OR (enviar) OR (falar) OR (texto) OR (txt) OR (negocia*) OR (atualiza*) OR (atraves da)))) FOLLOWEDBY{3} ((((WHATSAPP) OR (whtsp) OR (wasap) OR (watsap) OR (whatsap) OR (wasap) OR (watsap) OR (whatsap) OR (whatsa*) OR (WA) OR (zap) OR (zapzap))))";

    static final String DE_TERM = "((ihr OR ihm OR mir OR sie OR ihnen OR denen OR dir OR antworten OR antworte OR geantwortet OR achte auf OR chatten OR chatte OR gechattet OR Unterhaltung OR unterhalten OR unterhalt OR unterhalte OR Gespräch OR Gespraech OR checken OR checke OR check OR checkst OR gecheckt OR kontrollier* OR sehen OR sieh OR siehst OR gesehen OR diskutieren OR diskutier OR diskutiere OR diskutierst OR diskutiert OR nicht hier OR nich hier OR Gruppe OR Gruppenchat OR Chatgruppe OR informieren OR informier OR informierst OR informiert OR schauen OR schau OR schaust OR geschaut OR gucken OR gucke OR guck OR guckst OR geguckt OR ansehen OR sieh an OR angesehen OR Nachricht OR Nachrichten OR leit OR leite OR weiterleiteten OR weiterleitest OR weitergeleitet OR mitteilen OR mitteilst OR teil OR teilst OR mitgeteilt OR erhalten OR erhältst OR erhaeltst OR bekommen OR bekommst OR Antwort OR zurückkommen OR zurueckkommen OR zurückgekommen OR zurueckgekommen OR senden OR sende OR sendest OR gesendet OR schicken OR schicke OR schick OR schickst OR geschickt OR zuschicken OR zugeschickt OR rede OR redest OR geredet OR sprechen OR sprich OR sprichst OR gesprochen OR besprechen OR besprich OR besprichst OR besprochen OR quatschen OR quatsch OR quatsche OR quatscht OR quatschst OR gequatscht OR bequatschen OR bequatsch OR bequatsche OR bequatschst OR bequatscht OR *reden OR schreiben OR schreib OR schreibe OR schreibst OR geschrieben OR anschreiben OR anschreibst OR angeschrieben OR Handel OR handeln OR gehandelt OR updaten OR Neuigkeit OR Neuigkeiten OR über OR ueber OR per) NEAR{2} (WHATSAPP OR whatsapp' OR wasap OR watsap OR whatsap OR WA OR WHATS APP OR whatsa* OR wotsa* OR wsap OR wsapp OR whatapp OR wapp OR wsap OR wsapp OR whatapp OR wapp OR whatap OR watsapp OR w app OR ws app OR watapp OR Whasapp OR whatsup))";

    private static final String HTML_HEAD = "<html><head></head><body><table border='1' cellpadding='5' cellspacing='0'><thead><tr><th>room_name</th><th>event_trigg_from</th><th>company_name</th><th>evt_id</th><th>msg_type</th><th>event_time</th><th>email</th><th>message_text</th><th>event_type</th><th>srcSysAttId</th><th>att_filename</th><th>att_file_size</th><th>broadcast_id</th></tr></thead><tbody><tr><td class='room_name'></td><td class='event_trigg_from'></td><td class='company_name'>DEUTSCHE BANK SECURITIES INC</td><td class='evt_id'>7bd383c9-dc9a-300c-ab95-b029a192540c</td><td class='msg_type'></td><td class='event_time'>2026-07-07T11:27:46Z</td><td class='email'>someone@example.com</td><td class='message_text'>";
    private static final String HTML_TAIL = "</td><td class='event_type'>Message</td><td class='srcSysAttId'></td><td class='att_filename'></td><td class='att_file_size'></td><td class='broadcast_id'></td></tr></tbody></table></body></html>";

    static final List<String> REPORTED_MESSAGES = List.of(
            HTML_HEAD + "Yday was day-off. This has been prepared solely for informational purposes. It is not an offer, recommendation or solicitation to buy or sell, nor is it an official confirmation of terms. " + HTML_TAIL,
            HTML_HEAD + "du warst eben bei mir? [emoticon: Smile]🙂" + HTML_TAIL,
            HTML_HEAD + "sounds like Ritu wants to show SpinCo getting spun with 2.25x leverage now given we got feedback from the Company, any chance you would be able to run the SpinCo equity stake using the new 2.25x leverage\nalso Ritu wants to add a liquidity coverage analysis for the SpinCo, would you happen to have a 2028 OCF + capex number for NBCU?" + HTML_TAIL);

    private HyperscanCompiler compiler;
    private TermSyntaxTranslator translator;

    @BeforeEach
    void setUp() {
        compiler = new HyperscanCompiler();
        compiler.selfTest();
        translator = new TermSyntaxTranslator(compiler, false); // production default: inline-proximity off
    }

    private TranslationResult.Success translateOk(String term) {
        TranslationResult r = translator.translate(term);
        assertThat(r).as("translation of '%s': %s", term, r.isSuccess() ? "" : ((TranslationResult.Error) r).message())
                .isInstanceOf(TranslationResult.Success.class);
        return (TranslationResult.Success) r;
    }

    private static boolean downstreamMatches(TranslationResult.Success s, String text) {
        return ResolvedPatternMatcher.matches(ResolvedPatternMatcher.parse(s.resolvedPattern(), s.hsFlags()), text);
    }

    @Test
    @DisplayName("the reported terms no longer hit any of the three reported messages")
    void reportedMessages_noLongerHit() {
        for (String term : List.of(PT_TERM, DE_TERM)) {
            TranslationResult.Success s = translateOk(term);
            for (String message : REPORTED_MESSAGES) {
                assertThat(downstreamMatches(s, message))
                        .as("term %s should not hit: %s", s.resolvedPattern(), message)
                        .isFalse();
            }
        }
    }

    @Test
    @DisplayName("the reported terms still hit genuine mentions")
    void genuineMentions_stillHit() {
        TranslationResult.Success pt = translateOk(PT_TERM);
        assertThat(downstreamMatches(pt, "você viu no WhatsApp?")).isTrue();
        assertThat(downstreamMatches(pt, "manda msg pelo zap")).isTrue();
        assertThat(downstreamMatches(pt, "ATENÇÃO grupo do whatsapp")).isTrue();

        TranslationResult.Success de = translateOk(DE_TERM);
        assertThat(downstreamMatches(de, "schick mir das per WhatsApp")).isTrue();
        assertThat(downstreamMatches(de, "das Gespräch auf WA")).isTrue();
    }

    @Test
    @DisplayName("non-ASCII term: leaves and resolvedPatterns carry both boundaries; flags are UTF8 without UCP")
    void nonAsciiTerm_getsBoundaries() {
        TranslationResult.Success s = translateOk("(você OR msg) FOLLOWEDBY{3} (WA OR zap)");
        assertThat(s.hsPatterns()).containsExactly("(?:\\bvocê" + TRAIL + "|\\bmsg\\b)", "(?:\\bWA\\b|\\bzap\\b)");
        assertThat(s.resolvedPattern()).isEqualTo(
                "((?:\\bvocê" + TRAIL + "|\\bmsg\\b)) FOLLOWEDBY{3} ((?:\\bWA\\b|\\bzap\\b))");
        // the non-ASCII trailing form is COMBINATION-safe, so the .hdb copy keeps it; only \b is dropped
        assertThat(s.combinationLeaves()).containsExactly("(?:\\bvocê" + TRAIL + "|\\bmsg)", "(?:\\bWA|\\bzap)");
        assertThat(s.hsFlags() & 32).as("UTF8").isNotZero();
        assertThat(s.hsFlags() & 64).as("UCP").isZero();
    }

    // ── Non-ASCII (Latin-family) edges: explicit boundary instead of \b ─────────

    static final String NW = PatternCodeGenerator.NON_WORD;
    static final String LEAD = "(?:^|" + NW + ")";
    static final String TRAIL = "(?:" + NW + "|\\z)";

    /** Whether the term's single required pattern matches {@code text} in real Hyperscan, with its own flags. */
    private boolean hsMatches(String term, String text) throws Exception {
        TranslationResult.Success s = translateOk(term);
        assertThat(s.hsPatterns()).hasSize(1);
        Expression e = new Expression(s.hsPatterns().getFirst(), compiler.toExpressionFlags(s.hsFlags()));
        try (Database db = Database.compile(e); Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            return !scanner.scan(db, text).isEmpty();
        }
    }

    @Test
    @DisplayName("'über' (non-ASCII leading edge) is a whole word in Hyperscan: not inside drüber/darüber/überall")
    void ueber_wholeWord() throws Exception {
        assertThat(translateOk("(über)").hsPatterns()).containsExactly(LEAD + "über\\b");
        assertThat(hsMatches("(über)", "über")).isTrue();
        assertThat(hsMatches("(über)", "das über uns")).isTrue();
        assertThat(hsMatches("(über)", "das ÜBER!")).isTrue();
        assertThat(hsMatches("(über)", "(über)")).isTrue();
        assertThat(hsMatches("(über)", "x\nüber\ny")).isTrue();
        assertThat(hsMatches("(über)", "drüber")).isFalse();
        assertThat(hsMatches("(über)", "darüber hinaus")).isFalse();
        assertThat(hsMatches("(über)", "überall")).isFalse();
    }

    @Test
    @DisplayName("non-ASCII trailing edge: 'você' does not match inside 'vocês'")
    void voce_trailingEdge() throws Exception {
        assertThat(translateOk("(você)").hsPatterns()).containsExactly("\\bvocê" + TRAIL);
        assertThat(hsMatches("(você)", "e você?")).isTrue();
        assertThat(hsMatches("(você)", "você")).isTrue();
        assertThat(hsMatches("(você)", "vocês viram")).isFalse();
    }

    @Test
    @DisplayName("placeholders resolve by position: nothing next to a \\s gap, N next to an AND gap, anchors only at the ends")
    void boundaries_resolvedByPosition() throws Exception {
        TermSyntaxTranslator inline = new TermSyntaxTranslator(compiler, true);
        var near = (TranslationResult.Success) inline.translate("(você) FOLLOWEDBY{2} (über)");
        assertThat(near.hsPatterns()).containsExactly("\\bvocê(?:\\s+\\S+){0,2}\\s+über\\b");

        var and = translateOk("über AND preis");
        assertThat(and.hsPatterns().getFirst())
                .isEqualTo("(?:" + LEAD + "über\\b[\\s\\S]*\\bpreis\\b|\\bpreis\\b[\\s\\S]*" + NW + "über\\b)");
        assertThat(hsMatches("über AND preis", "der preis ist über alles")).isTrue();
        assertThat(hsMatches("über AND preis", "der preis ist darüber")).isFalse();

        assertThat(hsMatches("(café) OR (über)", "un café noir")).isTrue();
        assertThat(hsMatches("(café) OR (über)", "cafés")).isFalse();
    }

    @Test
    @DisplayName("a split term with non-ASCII edges builds a COMBINATION .hdb and the Java-side check is whole-word")
    void splitTerm_nonAsciiEdges_bundleAndJava() throws Exception {
        TranslationResult.Success s = translateOk("(über OR für) NEAR{2} (preis OR ação)");
        assertThat(s.hsPatterns()).hasSize(2);
        TermCompilationResult result = new TermCompilationResult(
                "r::1", "t", CompilationStatus.PASS, s.hsPatterns(), null, null, s.hsFlags(), false, null,
                s.resolvedPattern(), null, null, null, null, s.patternFormulaTemplate(), null, s.combinationLeaves());
        List<Expression> expressions = new ArrayList<>();
        new HyperscanCombinationHandler(compiler).addExpressions(
                result, 1, new HyperscanCombinationHandler.HyperscanIdAllocator(2), expressions);
        try (Database db = Database.compile(expressions); Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            assertThat(scanner.scan(db, "über den preis")).anyMatch(m -> m.getMatchedExpression().getId() == 1);
            assertThat(scanner.scan(db, "darüber den preis")).noneMatch(m -> m.getMatchedExpression().getId() == 1);
        }
        assertThat(downstreamMatches(s, "über den preis")).isTrue();
        assertThat(downstreamMatches(s, "für die ação")).isTrue();
        assertThat(downstreamMatches(s, "darüber den preis")).isFalse();
        assertThat(downstreamMatches(s, "für die ações")).isFalse();
    }

    @Test
    @DisplayName("accented edges end at CJK, NBSP, «» and CJK punctuation, not only at ASCII separators")
    void accentedEdge_nextToOtherScriptsAndUnicodePunctuation() throws Exception {
        assertThat(hsMatches("(café OR 咖啡)", "喝café了")).isTrue();
        assertThat(hsMatches("(café OR 咖啡)", "un café noir")).isTrue();
        assertThat(hsMatches("(café OR 咖啡)", "cafés")).isFalse();
        assertThat(hsMatches("(über OR 价格)", "说über了")).isTrue();
        assertThat(hsMatches("(über OR 价格)", "«über»")).isTrue();
        assertThat(hsMatches("(über OR 价格)", "über。")).isTrue();
        assertThat(hsMatches("(über OR 价格)", "drüber")).isFalse();
        assertThat(hsMatches("(привет OR hello)", "привет🙂")).isTrue();
        assertThat(hsMatches("(привет OR hello)", "приветствую")).isFalse();
        assertThat(hsMatches("(τιμή OR price)", "τιμήματα")).isFalse();
    }

    /** One row of the mixed-language matrix: term, message, whether the downstream services must report a hit. */
    private record MixedCase(String term, String text, boolean hit) {
    }

    @Test
    @DisplayName("mixed-language terms: the downstream Java check (platform word rule) agrees with what an analyst expects")
    void mixedLanguageMatrix_downstream() {
        List<MixedCase> cases = List.of(
                new MixedCase("(价格 OR price) NEAR{2} (操纵 OR manipulation)", "price manipulation", true),
                new MixedCase("(价格 OR price) NEAR{2} (操纵 OR manipulation)", "价格 操纵", true),
                new MixedCase("(价格 OR price) NEAR{2} (操纵 OR manipulation)", "priceless manipulation", false),
                new MixedCase("(WhatsApp OR 微信)", "用WhatsApp聊", true),
                new MixedCase("(WhatsApp OR 微信)", "用微信聊天", true),
                new MixedCase("(WhatsApp OR 微信)", "WhatsApps", false),
                new MixedCase("(über OR 价格)", "说über了", true),
                new MixedCase("(über OR 价格)", "drüber", false),
                new MixedCase("(A股)", "买A股票", true),
                new MixedCase("(A股)", "AA股", false),
                new MixedCase("(株価 OR stock)", "stockが上昇", true),
                new MixedCase("(株価 OR stock)", "stocks", false),
                new MixedCase("(주식 OR stock)", "stock을 샀다", true),
                new MixedCase("(주식 OR stock)", "주식을 샀다", true),
                new MixedCase("(سوق OR market)", "في السوق", true),
                new MixedCase("(سوق OR market)", "supermarket", false),
                new MixedCase("(बाज़ार OR market)", "बाज़ार में", true),
                new MixedCase("(ราคา OR price)", "ราคาหุ้น", true),
                new MixedCase("(café OR 咖啡)", "喝café了", true),
                new MixedCase("(café OR 咖啡)", "cafés", false),
                new MixedCase("(привет OR hello)", "helloпривет", false),
                new MixedCase("(ber)", "über", false),
                new MixedCase("(ber)", "中ber文", true),
                new MixedCase("(price) AND (操纵)", "price被操纵", true),
                new MixedCase("(🙂 OR smile)", "smile🙂", true),
                new MixedCase("(giá OR price)", "giáo viên", false),
                new MixedCase("(Gespräch) NEAR{2} (WA)", "das Gespräch auf WA", true),
                new MixedCase("(Gespräch) NEAR{2} (WA)", "das Gespräch auf WAs", false));
        for (MixedCase c : cases) {
            assertThat(downstreamMatches(translateOk(c.term()), c.text()))
                    .as("%s in '%s'", c.term(), c.text())
                    .isEqualTo(c.hit());
        }
    }

    @Test
    @DisplayName("pure Cyrillic term: explicit boundaries, still compiles and matches under UTF8+UCP")
    void cyrillic_keepsUcp_wholeWord() throws Exception {
        TranslationResult.Success s = translateOk("(привет)");
        assertThat(s.hsPatterns()).containsExactly(LEAD + "привет" + TRAIL);
        assertThat(s.hsFlags() & 64).as("UCP kept — no \\b emitted").isNotZero();
        assertThat(hsMatches("(привет)", "ну, привет!")).isTrue();
        assertThat(hsMatches("(привет)", "приветствую")).isFalse();
    }

    @Test
    @DisplayName("Hebrew keeps substring matching (attached prefixes): 'שוק' still matches inside 'בשוק'")
    void hebrew_unchanged() throws Exception {
        assertThat(translateOk("שוק").hsPatterns()).containsExactly("שוק");
        assertThat(hsMatches("שוק", "מניפולציה בשוק יכולה")).isTrue();
    }

    @Test
    @DisplayName("a private-use placeholder code point in the term itself is escaped, never treated as a boundary")
    void placeholderCodePoint_inTerm_isEscaped() {
        TranslationResult.Success s = translateOk("(ab)");
        assertThat(s.hsPatterns()).containsExactly("\\ba\\x{E000}b\\b");
    }

    @Test
    @DisplayName("a pure non-Latin term (no ASCII word edge) keeps UCP and gets no \\b")
    void pureCjk_keepsUcp() {
        TranslationResult.Success s = translateOk("(你好)");
        assertThat(s.hsPatterns()).containsExactly("你好");
        assertThat(s.hsFlags() & 64).as("UCP").isNotZero();
    }

    @Test
    @DisplayName("the .hdb build compiles (COMBINATION leaves have no trailing \\b) and reports a genuine hit")
    void bundleExpressions_compileAndMatch() throws Exception {
        TranslationResult.Success s = translateOk(DE_TERM);
        TermCompilationResult result = new TermCompilationResult(
                "lexicon_research_1::2", DE_TERM, CompilationStatus.PASS,
                s.hsPatterns(), null, null, s.hsFlags(), false, null, s.resolvedPattern(),
                null, null, null, null, s.patternFormulaTemplate(), null, s.combinationLeaves());
        List<Expression> expressions = new ArrayList<>();
        new HyperscanCombinationHandler(compiler).addExpressions(
                result, 2, new HyperscanCombinationHandler.HyperscanIdAllocator(5), expressions);

        try (Database db = Database.compile(expressions); Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            List<Match> hits = scanner.scan(db, "schick mir das per WhatsApp");
            assertThat(hits).anyMatch(m -> m.getMatchedExpression().getId() == 2);
        }
    }

    @Test
    @DisplayName("an emoji term with an ASCII word still compiles (UTF8 for \\x{...}, no UCP for \\b)")
    void emojiWithWord_compiles() throws Exception {
        TranslationResult.Success s = translateOk("(🙂 OR smile)");
        assertThat(s.hsFlags() & 64).isZero();
        Expression e = new Expression(s.hsPatterns().getFirst(), compiler.toExpressionFlags(s.hsFlags()));
        try (Database db = Database.compile(e); Scanner scanner = new Scanner()) {
            scanner.allocScratch(db);
            assertThat(scanner.scan(db, "ok 🙂")).isNotEmpty();
            assertThat(scanner.scan(db, "smiles")).isEmpty();
        }
    }
}
