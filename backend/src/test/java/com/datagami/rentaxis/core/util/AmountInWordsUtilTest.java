package com.datagami.rentaxis.core.util;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AmountInWordsUtilTest {

    @Test
    void zero() {
        assertThat(AmountInWordsUtil.toEnglishWords(BigDecimal.ZERO, "AED"))
                .isEqualTo("AED Zero Only");
    }

    @Test
    void one() {
        assertThat(AmountInWordsUtil.toEnglishWords(BigDecimal.ONE, "AED"))
                .isEqualTo("AED One Only");
    }

    @Test
    void nineteen() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("19"), "AED"))
                .isEqualTo("AED Nineteen Only");
    }

    @Test
    void twenty() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("20"), "AED"))
                .isEqualTo("AED Twenty Only");
    }

    @Test
    void ninetyNine() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("99"), "AED"))
                .isEqualTo("AED Ninety Nine Only");
    }

    @Test
    void oneHundred() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("100"), "AED"))
                .isEqualTo("AED One Hundred Only");
    }

    @Test
    void nineHundredNinetyNine() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("999"), "AED"))
                .isEqualTo("AED Nine Hundred Ninety Nine Only");
    }

    @Test
    void oneThousand() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("1000"), "AED"))
                .isEqualTo("AED One Thousand Only");
    }

    @Test
    void contractSampleNumber() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("1751"), "AED"))
                .isEqualTo("AED One Thousand Seven Hundred Fifty One Only");
    }

    @Test
    void contractSampleTotal() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("60300"), "AED"))
                .isEqualTo("AED Sixty Thousand Three Hundred Only");
    }

    @Test
    void oneMillion() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("1000000"), "AED"))
                .isEqualTo("AED One Million Only");
    }

    @Test
    void largeNumber() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("999999999"), "AED"))
                .isEqualTo("AED Nine Hundred Ninety Nine Million Nine Hundred Ninety Nine Thousand Nine Hundred Ninety Nine Only");
    }

    @Test
    void withFilsSpellsTheFilsAndReadsAWholeAmountAsBefore() {
        assertThat(AmountInWordsUtil.toEnglishWordsWithFils(new BigDecimal("30500.50"), "AED"))
                .isEqualTo("AED Thirty Thousand Five Hundred and Fifty Fils Only");
        assertThat(AmountInWordsUtil.toEnglishWordsWithFils(new BigDecimal("0.05"), "AED"))
                .isEqualTo("AED Five Fils Only");
        assertThat(AmountInWordsUtil.toEnglishWordsWithFils(new BigDecimal("1751.999"), "AED"))
                .isEqualTo("AED One Thousand Seven Hundred Fifty Two Only");
        assertThat(AmountInWordsUtil.toEnglishWordsWithFils(new BigDecimal("51000.00"), "AED"))
                .isEqualTo(AmountInWordsUtil.toEnglishWords(new BigDecimal("51000.00"), "AED"));
        assertThatThrownBy(() -> AmountInWordsUtil.toEnglishWordsWithFils(new BigDecimal("-0.01"), "AED"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void roundsFractionalPartToWholeUnit() {
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("100.49"), "AED"))
                .isEqualTo("AED One Hundred Only");
        assertThat(AmountInWordsUtil.toEnglishWords(new BigDecimal("100.50"), "AED"))
                .isEqualTo("AED One Hundred One Only");
    }

    @Test
    void rejectsNegative() {
        assertThatThrownBy(() -> AmountInWordsUtil.toEnglishWords(new BigDecimal("-1"), "AED"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsNullAmount() {
        assertThatThrownBy(() -> AmountInWordsUtil.toEnglishWords(null, "AED"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ------------------------------------------------------------------ Arabic

    @org.junit.jupiter.params.ParameterizedTest(name = "{0} → {1}")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', textBlock = """
            0.50 | فقط خمسون فلساً لا غير
            1 | فقط درهم إماراتي واحد لا غير
            2 | فقط درهمان إماراتيان لا غير
            3 | فقط ثلاثة دراهم إماراتية لا غير
            10 | فقط عشرة دراهم إماراتية لا غير
            11 | فقط أحد عشر درهماً إماراتياً لا غير
            21 | فقط واحد وعشرون درهماً إماراتياً لا غير
            100 | فقط مائة درهم إماراتي لا غير
            101 | فقط مائة وواحد درهم إماراتي لا غير
            200 | فقط مئتا درهم إماراتي لا غير
            1000 | فقط ألف درهم إماراتي لا غير
            2000 | فقط ألفا درهم إماراتي لا غير
            3000 | فقط ثلاثة آلاف درهم إماراتي لا غير
            11000 | فقط أحد عشر ألف درهم إماراتي لا غير
            100000 | فقط مائة ألف درهم إماراتي لا غير
            1000000 | فقط مليون درهم إماراتي لا غير
            1234567.89 | فقط مليون ومئتان وأربعة وثلاثون ألفاً وخمسمائة وسبعة وستون درهماً إماراتياً وتسعة وثمانون فلساً لا غير
            0 | فقط صفر درهم إماراتي لا غير
            1.01 | فقط درهم إماراتي واحد وفلس واحد لا غير
            12000.05 | فقط اثنا عشر ألف درهم إماراتي وخمسة فلوس لا غير
            200000 | فقط مئتا ألف درهم إماراتي لا غير
            3500000 | فقط ثلاثة ملايين وخمسمائة ألف درهم إماراتي لا غير
            15250.02 | فقط خمسة عشر ألفاً ومئتان وخمسون درهماً إماراتياً وفلسان لا غير
            3200 | فقط ثلاثة آلاف ومئتا درهم إماراتي لا غير
            """)
    void arabicWordsWithFils(String amount, String expected) {
        assertThat(AmountInWordsUtil.toArabicWordsWithFils(new BigDecimal(amount))).isEqualTo(expected);
    }

    @Test
    void arabicWordsRefuseANegativeOrMissingAmount() {
        assertThatThrownBy(() -> AmountInWordsUtil.toArabicWordsWithFils(new BigDecimal("-1")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AmountInWordsUtil.toArabicWordsWithFils(null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
