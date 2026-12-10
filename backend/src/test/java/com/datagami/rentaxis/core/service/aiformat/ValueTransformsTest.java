package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.MappingPlan.DateOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class ValueTransformsTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "01/03/25|DMY|2025-03-01",
            "1/3/2025|DMY|2025-03-01",
            "03/01/2025|MDY|2025-03-01",
            "2025/03/01|DMY|2025-03-01",
            "2025-03-01|MDY|2025-03-01",
            "01-03-2025|DMY|2025-03-01",
            "01.03.2025|DMY|2025-03-01",
            "1 Mar 2025|AUTO|2025-03-01",
            "Mar 1, 2025|AUTO|2025-03-01",
            "01-Mar-25|AUTO|2025-03-01",
            "31/12/2025|AUTO|2025-12-31",
            "12/31/2025|AUTO|2025-12-31",
            "45717|AUTO|2025-03-01",
            "٠١/٠٣/٢٠٢٥|DMY|2025-03-01",
            "2025-03-01T00:00|AUTO|2025-03-01",
    })
    void dates(String raw, DateOrder order, String iso) {
        ValueTransforms.Result r = ValueTransforms.date(raw, order);
        assertThat(r.value()).isEqualTo(iso);
        assertThat(r.ok()).isTrue();
    }

    @Test
    void anAmbiguousAutoDateIsDayFirstAndSaysSo() {
        ValueTransforms.Result r = ValueTransforms.date("03/04/2025", DateOrder.AUTO);
        assertThat(r.value()).isEqualTo("2025-04-03");
        assertThat(r.problem()).contains("day/month/year");
    }

    @Test
    void impossibleAndUnreadableDatesKeepTheOriginalAndSaySo() {
        assertThat(ValueTransforms.date("31/02/2025", DateOrder.DMY).problem()).contains("not a real date");
        assertThat(ValueTransforms.date("31/02/2025", DateOrder.DMY).value()).isEqualTo("31/02/2025");
        assertThat(ValueTransforms.date("soon", DateOrder.DMY).ok()).isFalse();
        assertThat(ValueTransforms.date("", DateOrder.DMY).value()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "AED 60,000|60000",
            "60,000.50|60000.5",
            "Dhs. 1 250|1250",
            "36500.00|36500",
            "٣٦٬٥٠٠|36500",
            "1.234,56|1234.56",
            "(500)|-500",
            "60000 درهم|60000",
            "1,500|1500",
            "12,500.50|12500.5",
            "1,234,567|1234567",
            "999999999999999|999999999999999",
            "0.05|0.05",
    })
    void amounts(String raw, String expected) {
        assertThat(ValueTransforms.amount(raw).value()).isEqualTo(expected);
        assertThat(ValueTransforms.amount(raw).ok()).isTrue();
    }

    /**
     * PR #525 review: {@code 1E999999999} printed plainly is a billion digits — one cell
     * would take the heap. Exponents are refused before anything is printed.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1E999999999", "1e5", "-1E-999999999", "2.5E+3", "AED 1E10"})
    void exponentNotationIsNeverAnAmountOrAWholeNumber(String raw) {
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            assertThat(ValueTransforms.amount(raw).ok()).isFalse();
            assertThat(ValueTransforms.amount(raw).value()).isEqualTo(raw);
            assertThat(ValueTransforms.integer(raw).ok()).isFalse();
        });
    }

    @Test
    void absurdlyLongOrPreciseNumbersAreRefusedBeforeTheyArePrinted() {
        assertThat(ValueTransforms.amount("1" + "0".repeat(15)).ok()).as("16 integer digits").isFalse();
        assertThat(ValueTransforms.amount("0." + "0".repeat(20) + "1").ok()).as("21 decimals").isFalse();
        assertThat(ValueTransforms.integer("9".repeat(1999)).ok()).isFalse();
    }

    /** "1,50" could be one and a half or a typo for 1,500: left for a person, never guessed as 150. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"1,50", "1,5", "AED 60,00", "12,34"})
    void aLoneCommaBeforeOneOrTwoDigitsIsAmbiguous(String raw) {
        ValueTransforms.Result r = ValueTransforms.amount(raw);
        assertThat(r.ok()).isFalse();
        assertThat(r.value()).isEqualTo(raw);
        assertThat(r.problem()).contains("ambiguous");
    }

    @Test
    void notAnAmount() {
        assertThat(ValueTransforms.amount("sixty thousand").ok()).isFalse();
        assertThat(ValueTransforms.integer("4.5").ok()).isFalse();
        assertThat(ValueTransforms.integer("4").value()).isEqualTo("4");
    }

    @Test
    void split() {
        assertThat(ValueTransforms.split("Tower A - G01", "-", 1).value()).isEqualTo("Tower A");
        assertThat(ValueTransforms.split("Tower A - G01", "-", 2).value()).isEqualTo("G01");
        assertThat(ValueTransforms.split("Tower A - G01", "-", -1).value()).isEqualTo("G01");
        assertThat(ValueTransforms.split("Tower A / G01", "/", 2).value()).isEqualTo("G01");
        assertThat(ValueTransforms.split("G01", "-", 2).ok()).isFalse();
        assertThat(ValueTransforms.split("G01", "", 0).value()).isEqualTo("G01");
    }

    @Test
    void emailsPhonesBooleans() {
        assertThat(ValueTransforms.email(" Omar@Example.COM ").value()).isEqualTo("omar@example.com");
        assertThat(ValueTransforms.email("mailto:a@b.co").value()).isEqualTo("a@b.co");
        assertThat(ValueTransforms.email("not-an-email").ok()).isFalse();
        assertThat(ValueTransforms.phone("+971 (50) 123-4567").value()).isEqualTo("+971501234567");
        assertThat(ValueTransforms.phone("00971501234567").value()).isEqualTo("+971501234567");
        assertThat(ValueTransforms.phone("12").ok()).isFalse();
        assertThat(ValueTransforms.bool("Yes").value()).isEqualTo("TRUE");
        assertThat(ValueTransforms.bool("نعم").value()).isEqualTo("TRUE");
        assertThat(ValueTransforms.bool("0").value()).isEqualTo("FALSE");
        assertThat(ValueTransforms.bool("maybe").ok()).isFalse();
    }

    @Test
    void canonicalAllowedValues() {
        List<String> methods = List.of("CHEQUE", "BANK_TRANSFER", "ONLINE", "CASH");
        assertThat(ValueTransforms.canonical("bank transfer", methods)).contains("BANK_TRANSFER");
        assertThat(ValueTransforms.canonical("Bank-Transfer", methods)).contains("BANK_TRANSFER");
        assertThat(ValueTransforms.canonical("cash", methods)).contains("CASH");
        assertThat(ValueTransforms.canonical("TT", methods)).isEmpty();
    }
}
