package com.datagami.rentaxis.core.service.report.payables;

import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** Every journal document type reads as words on the Supplier Ledger, in English and in Arabic — never a raw code. */
class SupplierLedgerDocTypeLabelsTest {

    @Test
    void everyJournalDocTypeHasAnEnglishAndAnArabicLabel() throws IOException {
        Properties en = load("messages/reports_en.properties");
        Properties ar = load("messages/reports_ar.properties");
        for (JournalDocType t : JournalDocType.values()) {
            String key = "supplierLedger.docType." + t.name();
            assertThat(en.getProperty(key)).as(key + " (en)").isNotBlank().isNotEqualTo(t.name())
                    .doesNotContainIgnoringCase("lease");
            assertThat(ar.getProperty(key)).as(key + " (ar)").isNotBlank().matches(".*[\\u0600-\\u06FF].*");
        }
    }

    private static Properties load(String path) throws IOException {
        Properties p = new Properties();
        try (Reader r = new InputStreamReader(Objects.requireNonNull(
                SupplierLedgerDocTypeLabelsTest.class.getClassLoader().getResourceAsStream(path)), StandardCharsets.UTF_8)) {
            p.load(r);
        }
        return p;
    }
}
