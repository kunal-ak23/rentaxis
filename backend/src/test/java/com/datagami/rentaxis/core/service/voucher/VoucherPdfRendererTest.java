package com.datagami.rentaxis.core.service.voucher;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** What the printed payment voucher says about allocations in each state, and which account names it prints. */
class VoucherPdfRendererTest {

    private final VoucherPdfRenderer renderer = new VoucherPdfRenderer();

    private static final VoucherPdfRenderer.Line LINE = new VoucherPdfRenderer.Line("L-01 — Supplier payable",
            "L-01 — ذمم المورد", "Settlement", new BigDecimal("500.00"), BigDecimal.ZERO, new BigDecimal("500.00"));

    private static VoucherPdfRenderer.Print print(String status, String payee, VoucherPdfRenderer.Allocations a) {
        return new VoucherPdfRenderer.Print("BPV", "BPV-0001", LocalDate.of(2026, 8, 20), status, null, payee, null,
                null, "B-01 — Bank", null, "CHEQUE", "CHQ-1", LocalDate.of(2026, 8, 20), null, null, List.of(LINE),
                new BigDecimal("500.00"), "AED Five Hundred Only", "فقط خمسمائة درهم إماراتي لا غير", a, Instant.parse("2026-08-20T08:00:00Z"), "it");
    }

    @Test
    void aPostedVoucherWithASupplierReconcilesItsAllocations() {
        var rows = List.of(new VoucherPdfRenderer.Allocation("PISR-1", "INV-1", LocalDate.of(2026, 8, 5),
                new BigDecimal("800.00"), new BigDecimal("300.00"), new BigDecimal("500.00")));
        String html = renderer.html(print("POSTED", "Coastline", new VoucherPdfRenderer.Allocations(rows,
                new BigDecimal("300.00"), new BigDecimal("500.00"), new BigDecimal("200.00"))), "en");
        assertThat(html).contains("Allocated invoices", "Allocated by this voucher", "Balance after this payment",
                "On account / advance", "Total allocated", "INV-1");
    }

    @Test
    void aDraftSaysInvoicesAreAllocatedOnPostingAndReconcilesNothing() {
        String html = renderer.html(print("DRAFT", "Coastline", null), "en");
        assertThat(html).contains("Invoices are allocated when the voucher is posted")
                .doesNotContain("On account").doesNotContain("Total allocated");
    }

    @Test
    void aVoidOrReversedVoucherSaysItsAllocationsWereReleased() {
        assertThat(renderer.html(print("VOID", "Coastline", null), "en"))
                .contains("released when it was voided").doesNotContain("On account");
        assertThat(renderer.html(print("REVERSED", "Coastline", null), "en"))
                .contains("released when it was reversed").doesNotContain("On account");
        assertThat(renderer.html(print("VOID", "Coastline", null), "ar")).contains("عند إلغائه");
    }

    @Test
    void aVoucherWithNoSupplierHasNoAllocationsSection() {
        String html = renderer.html(print("POSTED", null, null), "en");
        assertThat(html).doesNotContain("Allocated invoices").doesNotContain("On account")
                .doesNotContain("whole payment is on account");
    }

    @Test
    void theArabicPrintNamesLineAccountsInArabicAndTheEnglishOneInEnglish() {
        assertThat(renderer.html(print("POSTED", null, null), "ar")).contains("L-01 — ذمم المورد")
                .doesNotContain("Supplier payable");
        assertThat(renderer.html(print("POSTED", null, null), "en")).contains("L-01 — Supplier payable")
                .doesNotContain("ذمم المورد");
        VoucherPdfRenderer.Line noArabic = new VoucherPdfRenderer.Line("L-02 — Repairs", null, "x",
                BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE);
        var p = print("POSTED", null, null);
        var withPlain = new VoucherPdfRenderer.Print(p.docType(), p.voucherNumber(), p.docDate(), p.status(), null,
                null, null, null, p.account(), null, p.paymentMethod(), p.chequeNumber(), p.chequeDate(), null, null,
                List.of(noArabic), BigDecimal.ONE, "AED One Only", null, null, p.generatedAt(), "it");
        assertThat(renderer.html(withPlain, "ar")).contains("L-02 — Repairs");
    }

    @Test
    void theAmountInWordsIsArabicOnTheArabicPrintAndEnglishOnTheEnglishOne() {
        assertThat(renderer.html(print("POSTED", null, null), "ar")).contains("فقط خمسمائة درهم إماراتي لا غير")
                .doesNotContain("AED Five Hundred Only");
        assertThat(renderer.html(print("POSTED", null, null), "en")).contains("AED Five Hundred Only")
                .doesNotContain("خمسمائة");
    }

    @Test
    void thePrintedStampIsTheGivenInstantInDubai() {
        assertThat(renderer.html(print("POSTED", null, null), "en")).contains("20/08/2026 12:00");
    }

    // ------------------------------------------------------------------ Arabic bidi (production BPV-26/1)

    private static VoucherPdfRenderer.Print arabicBpv() {
        var rows = List.of(new VoucherPdfRenderer.Allocation("PISR-26/14", "DL-INV-0091", LocalDate.of(2026, 2, 20),
                new BigDecimal("15000.00"), new BigDecimal("12500.00"), new BigDecimal("2500.00")));
        return new VoucherPdfRenderer.Print("BPV", "BPV-26/1", LocalDate.of(2026, 3, 5), "POSTED", null,
                "Dune Light Facility Services", "خدمات ضوء الكثبان للمرافق", "100300400500003",
                "A-02-02-001 — Bank", "A-02-02-001 — البنك", "CHEQUE", "000123", LocalDate.of(2026, 3, 5),
                "TRF/2026/0305", "Payment (Feb)", List.of(LINE), new BigDecimal("12500.00"), "AED Twelve Thousand Five Hundred Only",
                "فقط اثنا عشر ألفاً وخمسمائة درهم إماراتي لا غير",
                new VoucherPdfRenderer.Allocations(rows, new BigDecimal("12500.00"), new BigDecimal("12500.00"), BigDecimal.ZERO),
                Instant.parse("2026-03-05T08:00:00Z"), "it");
    }

    /** Production fault 1: the date wrapped as "05/03" over "/2026" in a squeezed value column. */
    @Test
    void anArabicDateStaysOnOneLineInAFixedWidthColumn() {
        String html = renderer.html(arabicBpv(), "ar");
        assertThat(html).contains(".nw { white-space: nowrap; }")
                .contains("table.head td.v1 { width: 40%; } table.head td.v2 { width: 28%; }")
                .contains("<td class=\"v2\"><span class=\"nw\">05/03/2026</span></td>")
                .contains("<td><span class=\"nw\">20/02/2026</span></td>");
    }

    /** Production fault 2: the TRN printed with mirrored brackets, ")الرقم الضريبي 100300400500003(". */
    @Test
    void theArabicPayeeTrnIsInThePagesDirectionNotALeftToRightSpan() {
        String html = renderer.html(arabicBpv(), "ar");
        assertThat(html).contains("<td class=\"v1\"><b>خدمات ضوء الكثبان للمرافق</b>"
                        + "<div class=\"trn\">(الرقم الضريبي 100300400500003)</div></td>")
                .doesNotContain("<span class=\"ltr\">(");
    }

    @Test
    void latinValuesOnTheArabicPrintAreLeftToRightBlocksAndArabicOnesAreNot() {
        String html = renderer.html(arabicBpv(), "ar");
        assertThat(html).contains(".bidi-ltr { direction: ltr; }")
                .contains("<div class=\"bidi-ltr\"><b>BPV-26/1</b></div>")
                .contains("<div class=\"bidi-ltr\">000123</div>")
                .contains("<div class=\"bidi-ltr\">TRF/2026/0305</div>")
                .contains("<div class=\"bidi-ltr\">Payment (Feb)</div>")
                .contains("<div class=\"bidi-ltr\">PISR-26/14</div>")
                .contains("<div class=\"bidi-ltr\">DL-INV-0091</div>")
                .contains("<div class=\"bidi-ltr\">Settlement</div>")
                // A code before an Arabic name already reads right to left: no block.
                .contains("<td class=\"v1\">A-02-02-001 — البنك</td>")
                .contains("<td>L-01 — ذمم المورد</td>");
        // The English print is left to right throughout: no blocks.
        assertThat(renderer.html(arabicBpv(), "en")).doesNotContain("bidi-ltr\">")
                .contains("<b>Dune Light Facility Services</b><div class=\"trn\">(TRN 100300400500003)</div>");
    }
}
