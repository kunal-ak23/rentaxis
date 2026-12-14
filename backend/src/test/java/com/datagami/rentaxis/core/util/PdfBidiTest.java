package com.datagami.rentaxis.core.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PdfBidiTest {

    @Test
    void latinTextOnAnArabicPageIsALeftToRightBlock() {
        assertThat(PdfBidi.cell("Rent (Feb)", "Rent (Feb)", true)).isEqualTo("<div class=\"bidi-ltr\">Rent (Feb)</div>");
        assertThat(PdfBidi.cell("05/03/2026", "05/03/2026", true)).isEqualTo("<div class=\"bidi-ltr\">05/03/2026</div>");
    }

    @Test
    void arabicTextEnglishPagesAndBlanksAreLeftAlone() {
        assertThat(PdfBidi.cell("A-02 — البنك", "A-02 — البنك", true)).isEqualTo("A-02 — البنك");
        assertThat(PdfBidi.cell("Rent (Feb)", "Rent (Feb)", false)).isEqualTo("Rent (Feb)");
        assertThat(PdfBidi.cell("", "", true)).isEmpty();
        assertThat(PdfBidi.cell(null, null, true)).isEmpty();
    }

    @Test
    void rightToLeftLettersAreDetected() {
        assertThat(PdfBidi.hasRtl("خدمات")).isTrue();
        assertThat(PdfBidi.hasRtl("INV-1 (Feb)")).isFalse();
        assertThat(PdfBidi.nowrap("05/03/2026")).isEqualTo("<span class=\"nw\">05/03/2026</span>");
    }
}
