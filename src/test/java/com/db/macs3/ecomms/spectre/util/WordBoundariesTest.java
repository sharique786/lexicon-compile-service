package com.db.macs3.ecomms.spectre.util;

import org.junit.jupiter.api.Test;

import java.util.regex.Pattern;

import static com.db.macs3.ecomms.spectre.util.WordBoundaries.BOUNDARY;
import static org.assertj.core.api.Assertions.assertThat;

class WordBoundariesTest {

    @Test
    void rewritesOnlyTopLevelWordBoundaries() {
        assertThat(WordBoundaries.forJava(null)).isNull();
        assertThat(WordBoundaries.forJava("price")).isEqualTo("price");
        assertThat(WordBoundaries.forJava("\\bprice\\b")).isEqualTo(BOUNDARY + "price" + BOUNDARY);
        assertThat(WordBoundaries.forJava("(?:\\bwa\\b|x)\\s+\\Bq"))
                .isEqualTo("(?:" + BOUNDARY + "wa" + BOUNDARY + "|x)\\s+\\Bq");
        // backspace inside a class, including after a leading literal ']' or '^]'
        assertThat(WordBoundaries.forJava("[\\b]\\b")).isEqualTo("[\\b]" + BOUNDARY);
        assertThat(WordBoundaries.forJava("[]\\b]\\b")).isEqualTo("[]\\b]" + BOUNDARY);
        assertThat(WordBoundaries.forJava("[^]\\b]\\b")).isEqualTo("[^]\\b]" + BOUNDARY);
        // an escaped backslash followed by 'b', and a \Q...\E literal
        assertThat(WordBoundaries.forJava("\\\\b\\b")).isEqualTo("\\\\b" + BOUNDARY);
        assertThat(WordBoundaries.forJava("\\Q\\b\\E\\b")).isEqualTo("\\Q\\b\\E" + BOUNDARY);
        assertThat(WordBoundaries.forJava("\\b\\Q\\b")).isEqualTo(BOUNDARY + "\\Q\\b");
    }

    @Test
    void platformWordRule() {
        Pattern ber = Pattern.compile(WordBoundaries.forJava("\\bber\\b"), Pattern.CASE_INSENSITIVE);
        assertThat(ber.matcher("über").find()).isFalse();
        assertThat(ber.matcher("ber alles").find()).isTrue();
        Pattern whatsapp = Pattern.compile(WordBoundaries.forJava("\\bWhatsApp\\b"));
        assertThat(whatsapp.matcher("用WhatsApp聊").find()).isTrue();
        assertThat(whatsapp.matcher("WhatsApps").find()).isFalse();
    }
}
