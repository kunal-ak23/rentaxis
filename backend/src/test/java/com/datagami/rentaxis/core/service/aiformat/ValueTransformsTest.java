package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.core.service.aiformat.MappingPlan.DateOrder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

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
    })
    void amounts(String raw, String expected) {
        assertThat(ValueTransforms.amount(raw).value()).isEqualTo(expected);
        assertThat(ValueTransforms.amount(raw).ok()).isTrue();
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
