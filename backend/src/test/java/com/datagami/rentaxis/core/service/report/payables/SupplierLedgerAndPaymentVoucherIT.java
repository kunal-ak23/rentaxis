package com.datagami.rentaxis.core.service.report.payables;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.api.dto.payables.ApOpeningItemDTO;
import com.datagami.rentaxis.api.dto.payables.ApOpeningItemInputDTO;
import com.datagami.rentaxis.api.exception.ReportTooLargeException;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.payables.ApOpeningItemService;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.entity.enums.VoucherStatus;
import com.datagami.rentaxis.domain.repository.VendorRepository;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.voucher.PaymentVoucherPrintService;
import com.datagami.rentaxis.core.service.voucher.VoucherAllocationService.AllocationInput;
import com.datagami.rentaxis.core.service.voucher.VoucherService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.Voucher;
import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.VoucherPaymentMethod;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.PdfWords;
import com.datagami.rentaxis.testsupport.PdfWords.Word;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.PdfWords.x;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Supplier Ledger and the printed payment voucher, on one synthetic supplier: three posted purchase invoices
 * (2,000, 1,500 and 800) and one payment of 3,200 by cheque that settles the first invoice in full, 1,000 of the
 * second, and leaves 200 on account. The ledger must tie to the payable balance the AP aging uses; the printout
 * must list the two allocated invoices with what each still owes, reconciled to the amount paid.
 */
@SpringBootTest
class SupplierLedgerAndPaymentVoucherIT extends AbstractPostgresIT {

    static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    static final LocalDate AUG_5 = LocalDate.of(2026, 8, 5);
    static final LocalDate AUG_10 = LocalDate.of(2026, 8, 10);
    static final LocalDate AUG_11 = LocalDate.of(2026, 8, 11);
    static final LocalDate AUG_12 = LocalDate.of(2026, 8, 12);
    static final LocalDate AUG_20 = LocalDate.of(2026, 8, 20);
    static final LocalDate AUG_22 = LocalDate.of(2026, 8, 22);
    static final LocalDate AUG_25 = LocalDate.of(2026, 8, 25);
    static final LocalDate JUL_1 = LocalDate.of(2026, 7, 1);
    static final LocalDate JUL_31 = LocalDate.of(2026, 7, 31);
    static final LocalDate AUG_31 = LocalDate.of(2026, 8, 31);

    @Autowired SupplierLedgerReportService ledger;
    @Autowired PaymentVoucherPrintService print;
    @Autowired PayablesService payables;
    @Autowired com.datagami.rentaxis.core.service.voucher.VoucherAllocationService allocations;
    @Autowired ReportLabels labels;
    @Autowired VoucherService vouchers;
    @Autowired AccountService accounts;
    @Autowired VendorService vendorService;
    @Autowired TenantFiscalSettingsService fiscal;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired PropertyRepository propertyRepo;
    @Autowired PostingService posting;
    @Autowired ApOpeningItemService openingItems;
    @Autowired VendorRepository vendorRepo;
    @Autowired LedgerQueryService ledgerQuery;
    @Autowired TenantLedgerQueries tenantLedgerQueries;
    @Autowired NamedParameterJdbcTemplate jdbc;
    @Autowired Clock clock;

    UUID tenant;
    Property tower;
    Account repairs;
    Account bank;
    Vendor coast;
    Voucher inv1;
    Voucher inv2;
    Voucher inv3;
    Voucher payment;

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("Palm Grove Holdings " + UUID.randomUUID().toString().substring(0, 6));
        org.setTrn("100200300400003");
        tenant = orgRepo.save(org).getId();
        TenantContextHolder.setTenantId(tenant);
        accounts.seedDefaultAccounts();
        Property p = new Property();
        p.setNameEn("Harbour Tower");
        p.setEmirate(Emirate.DUBAI);
        tower = propertyRepo.save(p);
        repairs = accounts.createLeaf("Repairs - Harbour Tower", accounts.getAccountByCode("D-01"), tower.getId());
        bank = accounts.createLeaf("Bank - Current Account", accounts.getAccountByCode("A-02-02"), null);
        Vendor v = new Vendor();
        v.setNameEn("Coastline Maintenance LLC");
        v.setNameAr("الساحل للصيانة");
        v.setPaymentTermsDays(30);
        coast = vendorService.createVendor(v);
        fiscal.setBooksStartDate(AUG_1);

        inv1 = pisr("INV-1001", AUG_5, "2000.00");
        inv2 = pisr("INV-1002", AUG_10, "1500.00");
        inv3 = pisr("INV-1003", AUG_12, "800.00");
        payment = vouchers.post(vouchers.createDraft(bpvInput(AUG_20, "3200.00")).getId(), List.of(
                new AllocationInput(inv1.getId(), null, new BigDecimal("2000.00")),
                new AllocationInput(inv2.getId(), null, new BigDecimal("1000.00"))));
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    // ------------------------------------------------------------------ Supplier Ledger

    @Test
    void theWholePeriodListsEveryEntryWithItsReferenceAndClosesAtThePayableBalance() {
        ReportGridDTO g = ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it").json(labels, 0, 200);
        assertThat(g.items().stream().filter(i -> i.type().equals("band")).map(ReportGridDTO.Item::label))
                .containsExactly("Supplier : Coastline Maintenance LLC");
        List<Map<String, String>> rows = rows(g);
        assertThat(rows).hasSize(4);
        assertThat(rows.get(0)).containsEntry("docDate", "2026-08-05").containsEntry("docType", "Purchase invoice")
                .containsEntry("reference", "INV-1001").containsEntry("credit", "2000.00")
                .containsEntry("voucherNo", inv1.getVoucherNumber()).containsEntry("balance", "-2000.00");
        assertThat(rows.get(2)).containsEntry("reference", "INV-1003").containsEntry("balance", "-4300.00");
        assertThat(rows.get(3)).containsEntry("docType", "Payment voucher").containsEntry("reference", "CHQ-501")
                .containsEntry("debit", "3200.00").containsEntry("voucherNo", payment.getVoucherNumber())
                .containsEntry("balance", "-1100.00");
        // Every row drills down to its journal entry.
        assertThat(g.items().stream().filter(i -> i.type().equals("row")).allMatch(i -> i.refs().containsKey("entryId")))
                .isTrue();
        Map<String, String> total = total(g);
        assertThat(total).containsEntry("debit", "3200.00").containsEntry("credit", "4300.00")
                .containsEntry("balance", "-1100.00");
        // It ties to the payable balance the AP aging and the statement carry.
        assertThat(payables.ledgerBalance(coast.getId(), AUG_31)).isEqualByComparingTo("-1100.00");
    }

    @Test
    void aLaterPeriodOpensWithTheBalanceBroughtForward() {
        ReportGridDTO g = ledger.ledger(coast.getId(), AUG_11, AUG_31, "en", "it").json(labels, 0, 200);
        ReportGridDTO.Item opening = g.items().stream().filter(i -> i.type().equals("opening")).findFirst().orElseThrow();
        assertThat(opening.cells()).containsEntry("balance", "-3500.00");
        assertThat(rows(g)).extracting(r -> r.get("reference")).containsExactly("INV-1003", "CHQ-501");
        assertThat(total(g)).containsEntry("balance", "-1100.00").containsEntry("debit", "3200.00")
                .containsEntry("credit", "800.00");
    }

    @Test
    void aLedgerPagedInTwoCarriesTheBalanceForward() {
        ReportGridDTO second = ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it").json(labels, 1, 2);
        ReportGridDTO.Item carried = second.items().stream().filter(i -> i.type().equals("opening")).findFirst()
                .orElseThrow();
        assertThat(carried.carriedForward()).isTrue();
        assertThat(carried.cells()).containsEntry("balance", "-3500.00");
        assertThat(rows(second)).extracting(r -> r.get("balance")).containsExactly("-4300.00", "-1100.00");
    }

    @Test
    void itExportsInEnglishAndArabic() throws IOException {
        var sheet = ledger.ledger(coast.getId(), AUG_1, AUG_31, "ar", "it");
        assertThat(sheet.filename(ExportFormat.PDF)).isEqualTo("supplier-ledger-2026-08-01-2026-08-31-ar.pdf");
        assertThat(sheet.file(ExportFormat.XLSX, labels, 50_000, List.of())).isNotEmpty();
        List<Word> ar = PdfWords.on(sheet.file(ExportFormat.PDF, labels, 5_000, List.of()), 1);
        assertThat(ar).anyMatch(Word::arabic);
        assertThat(ar).extracting(Word::text).contains("INV-1001", "CHQ-501");
        String csv = new String(ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it")
                .file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8);
        assertThat(csv).contains("Supplier : Coastline Maintenance LLC", "INV-1002", "CHQ-501",
                "Balance brought forward");
        String arCsv = new String(sheet.file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8);
        assertThat(arCsv).contains("المورد : الساحل للصيانة", "فاتورة شراء", "الرصيد الختامي");
    }

    @Test
    void aPeriodWhoseOpeningComesFromAnOpeningBalanceEntryCarriesIt() {
        openingBalance("3000.00");
        ReportGridDTO july = ledger.ledger(coast.getId(), JUL_1, JUL_31, "en", "it").json(labels, 0, 200);
        assertThat(rows(july)).singleElement().satisfies(r -> assertThat(r)
                .containsEntry("docType", "Opening balance").containsEntry("credit", "3000.00")
                .containsEntry("balance", "-3000.00"));
        ReportGridDTO aug = ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it").json(labels, 0, 200);
        assertThat(aug.items().stream().filter(i -> i.type().equals("opening")).findFirst().orElseThrow().cells())
                .containsEntry("balance", "-3000.00");
        assertThat(total(aug)).containsEntry("balance", "-4100.00");
        assertThat(payables.ledgerBalance(coast.getId(), AUG_31)).isEqualByComparingTo("-4100.00");
    }

    @Test
    void aVoidPaymentStaysOnTheLedgerWithItsReversal() {
        vouchers.voidVoucher(payment.getId(), AUG_25, "entered twice");
        List<Map<String, String>> rows = rows(ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it").json(labels, 0, 200));
        assertThat(rows).hasSize(5);
        assertThat(rows.get(4)).containsEntry("docDate", "2026-08-25").containsEntry("credit", "3200.00")
                .containsEntry("reference", "CHQ-501").containsEntry("balance", "-4300.00");
    }

    /** Every format reads the ledger up to its own row cap: a long ledger refuses the PDF, not the screen or Excel. */
    @Test
    void eachFormatIsCappedAtItsOwnRowLimit() {
        SupplierLedgerReportService small = new SupplierLedgerReportService(vendorRepo, ledgerQuery, payables,
                tenantLedgerQueries, labels, jdbc, clock, new ReportCaps(10, 10, 2));
        assertThatThrownBy(() -> small.ledger(coast.getId(), AUG_1, AUG_31, "en", "it", ExportFormat.PDF))
                .isInstanceOf(ReportTooLargeException.class).hasMessageContaining("PDF")
                .satisfies(e -> assertThat(((ReportTooLargeException) e).getCode())
                        .isEqualTo(ReportTooLargeException.CODE_PDF));
        assertThat(small.ledger(coast.getId(), AUG_1, AUG_31, "en", "it", ExportFormat.XLSX).totalRows()).isEqualTo(4);
        assertThat(small.ledger(coast.getId(), AUG_1, AUG_31, "en", "it").json(labels, 0, 200).items()).isNotEmpty();
        SupplierLedgerReportService tiny = new SupplierLedgerReportService(vendorRepo, ledgerQuery, payables,
                tenantLedgerQueries, labels, jdbc, clock, new ReportCaps(3, 3, 2));
        assertThatThrownBy(() -> tiny.ledger(coast.getId(), AUG_1, AUG_31, "en", "it", ExportFormat.CSV))
                .isInstanceOf(ReportTooLargeException.class)
                .satisfies(e -> assertThat(((ReportTooLargeException) e).getCode())
                        .isEqualTo(ReportTooLargeException.CODE));
    }

    // ------------------------------------------------------------------ printed payment voucher

    @Test
    void thePrintListsTheAllocatedInvoicesReconciledToThePayment() throws IOException {
        byte[] pdf = print.pdf(payment.getId(), "en", "it").bytes();
        String text = text(pdf);
        assertThat(text).contains("Payment Voucher", payment.getVoucherNumber(), "Coastline Maintenance LLC",
                "CHQ-501", "Allocated invoices", "INV-1001", "INV-1002", inv1.getVoucherNumber(),
                inv2.getVoucherNumber(), "2,000.00", "1,500.00", "1,000.00", "500.00", "3,200.00",
                "On account / advance", "200.00", "AED Three Thousand Two Hundred Only",
                "Prepared by", "Checked by", "Approved by", "Received by");
        assertThat(text).doesNotContain("INV-1003").doesNotContain("DRAFT");
        // The partly paid invoice: 1,500 gross, 1,000 allocated now, 500 left, in that order on one line.
        List<Word> en = PdfWords.on(pdf, 1);
        List<Word> row = PdfWords.lineOf(en, "INV-1002");
        assertThat(x(row, "1,500.00")).isLessThan(x(row, "1,000.00"));
        assertThat(x(row, "1,000.00")).isLessThan(x(row, "500.00"));
    }

    @Test
    void theArabicPrintRunsRightToLeft() throws IOException {
        byte[] pdf = print.pdf(payment.getId(), "ar", "it").bytes();
        List<Word> ar = PdfWords.on(pdf, 1);
        assertThat(ar).anyMatch(Word::arabic);
        List<Word> row = PdfWords.lineOf(ar, "INV-1002");
        assertThat(x(row, inv2.getVoucherNumber())).isGreaterThan(x(row, "INV-1002"));
        assertThat(x(row, "INV-1002")).isGreaterThan(x(row, "1,500.00"));
        assertThat(x(row, "1,500.00")).isGreaterThan(x(row, "500.00"));
        assertThat(PdfWords.rightmost(PdfWords.lineOf(ar, "200.00")).arabic()).isTrue();
        assertThat(text(pdf)).contains("INV-1001", "3,200.00").doesNotContain("Thousand");
    }

    @Test
    void aReleasedAllocationIsNotPrinted() throws IOException {
        var live = allocations.ofVoucher(payment.getId()).stream()
                .filter(a -> inv2.getId().equals(a.getInvoiceVoucherId())).findFirst().orElseThrow();
        allocations.release(live.getId(), "Wrong invoice");
        String text = text(print.pdf(payment.getId(), "en", "it").bytes());
        assertThat(text).contains("INV-1001").doesNotContain("INV-1002").contains("1,200.00");
    }

    @Test
    void aDraftIsMarked() throws IOException {
        Voucher draft = vouchers.createDraft(bpvInput(AUG_31, "100.00"));
        String text = text(print.pdf(draft.getId(), "en", "it").bytes());
        assertThat(text).contains("DRAFT", "not posted", "Invoices are allocated when the voucher is posted")
                .doesNotContain("On account").doesNotContain("Total allocated");
    }

    /**
     * Review #1: "balance after this payment" is the invoice's balance once this payment was allocated. A credit
     * note and a second payment on the same invoice later do not change the first payment's reprint; the second
     * payment prints the step it took.
     */
    @Test
    void aLaterPaymentOrCreditNoteOnTheSameInvoiceDoesNotChangeAnEarlierPrint() throws IOException {
        assertThat(texts(rowOf(print.pdf(payment.getId(), "en", "it").bytes(), "INV-1002")))
                .contains("1,500.00", "1,000.00", "500.00");
        VoucherService.VoucherInput cn = new VoucherService.VoucherInput(VoucherType.PCN, AUG_22, coast.getId(),
                "CN-77", "Credit note CN-77", null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(repairs.getId(), "Rebate", new BigDecimal("100.00"),
                        BigDecimal.ZERO, tower.getId(), null)));
        vouchers.post(vouchers.createDraft(cn).getId(), List.of(new AllocationInput(inv2.getId(), null,
                new BigDecimal("100.00"))));
        Voucher second = vouchers.post(vouchers.createDraft(bpvInput(AUG_25, "400.00", "CHQ-502")).getId(),
                List.of(new AllocationInput(inv2.getId(), null, new BigDecimal("400.00"))));
        assertThat(allocations.liveOnInvoice(inv2.getId(), null)).isEqualByComparingTo("1500.00");

        byte[] reprint = print.pdf(payment.getId(), "en", "it").bytes();
        assertThat(text(reprint)).contains("Balance after this payment");
        assertThat(texts(rowOf(reprint, "INV-1002"))).contains("1,500.00", "1,000.00", "500.00");
        assertThat(texts(rowOf(print.pdf(second.getId(), "en", "it").bytes(), "INV-1002")))
                .contains("1,500.00", "400.00", "0.00").doesNotContain("500.00");
    }

    @Test
    void aVoidPaymentPrintsVoidWithoutItsReleasedAllocations() throws IOException {
        vouchers.voidVoucher(payment.getId(), AUG_25, "entered twice");
        String text = text(print.pdf(payment.getId(), "en", "it").bytes());
        assertThat(text).contains("VOID", "released when it was voided").doesNotContain("INV-1001")
                .doesNotContain("On account").doesNotContain("Total allocated");
    }

    @Test
    void aReversedPaymentPrintsReversedWithoutItsReleasedAllocations() throws IOException {
        Voucher reversed = vouchers.reversePayment(payment.getId(), AUG_25, "cheque stopped");
        assertThat(reversed.getStatus()).isEqualTo(VoucherStatus.REVERSED);
        String text = text(print.pdf(payment.getId(), "en", "it").bytes());
        assertThat(text).contains("REVERSED", "released when it was reversed").doesNotContain("INV-1002")
                .doesNotContain("On account");
        String ar = text(print.pdf(payment.getId(), "ar", "it").bytes());
        assertThat(ar).doesNotContain("INV-1002");
    }

    @Test
    void anAllocationToAnOpeningItemPrintsItsInvoiceNumber() throws IOException {
        openingBalance("3000.00");
        ApOpeningItemDTO old = openingItems.create(new ApOpeningItemInputDTO(coast.getId(), "OLD-7",
                LocalDate.of(2026, 6, 15), null, new BigDecimal("2000.00"), null));
        Voucher pay = vouchers.post(vouchers.createDraft(bpvInput(AUG_25, "1500.00", "CHQ-503")).getId(),
                List.of(new AllocationInput(null, old.id(), new BigDecimal("1500.00"))));
        byte[] pdf = print.pdf(pay.getId(), "en", "it").bytes();
        assertThat(texts(rowOf(pdf, "OLD-7"))).contains("15/06/2026", "2,000.00", "1,500.00", "500.00");
        assertThat(text(pdf)).contains("On account / advance");
    }

    @Test
    void onlyAPaymentVoucherPrints() {
        assertThatThrownBy(() -> print.pdf(inv1.getId(), "en", "it"))
                .isInstanceOf(BusinessRuleViolationException.class);
    }

    @Test
    void anotherOrganisationsSupplierOrVoucherIsNotFound() {
        LandlordOrg other = new LandlordOrg();
        other.setName("Other Org " + UUID.randomUUID());
        TenantContextHolder.setTenantId(orgRepo.save(other).getId());
        assertThatThrownBy(() -> ledger.ledger(coast.getId(), AUG_1, AUG_31, "en", "it"))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> print.pdf(payment.getId(), "en", "it")).isInstanceOf(NotFoundException.class);
    }

    // ------------------------------------------------------------------

    private static List<Map<String, String>> rows(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(ReportGridDTO.Item::cells).toList();
    }

    private static Map<String, String> total(ReportGridDTO g) {
        ReportGridDTO.Item last = g.items().get(g.items().size() - 1);
        assertThat(last.type()).isEqualTo("total");
        return last.cells();
    }

    private static String text(byte[] pdf) throws IOException {
        try (PDDocument d = Loader.loadPDF(pdf)) {
            return new PDFTextStripper().getText(d);
        }
    }

    private void openingBalance(String amount) {
        posting.post(new PostingRequest(JournalDocType.OB, JUL_31, "Opening balances",
                PostingRequest.Dimensions.none(), JournalSourceType.OPENING_BALANCE, null, null, List.of(
                        PostingRequest.dr(accounts.getAccountByCode("A-02-05-001").getId(), new BigDecimal(amount)),
                        PostingRequest.cr(coast.getPayableAccount().getId(), new BigDecimal(amount)))));
    }

    private static List<Word> rowOf(byte[] pdf, String text) throws IOException {
        return PdfWords.lineOf(PdfWords.on(pdf, 1), text);
    }

    private static List<String> texts(List<Word> words) {
        return words.stream().map(Word::text).toList();
    }

    private Voucher pisr(String invoiceNumber, LocalDate date, String amount) {
        VoucherService.VoucherInput in = new VoucherService.VoucherInput(VoucherType.PISR, date, coast.getId(),
                invoiceNumber, "AC repairs " + invoiceNumber, null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(repairs.getId(), repairs.getName(), new BigDecimal(amount),
                        BigDecimal.ZERO, tower.getId(), null)));
        return vouchers.post(vouchers.createDraft(in).getId());
    }

    private VoucherService.VoucherInput bpvInput(LocalDate date, String amount) {
        return bpvInput(date, amount, "CHQ-501");
    }

    private VoucherService.VoucherInput bpvInput(LocalDate date, String amount, String cheque) {
        return new VoucherService.VoucherInput(VoucherType.BPV, date, coast.getId(), null, "Payment to Coastline",
                null, null, bank.getId(), cheque, date,
                List.of(new VoucherService.VoucherLineInput(coast.getPayableAccount().getId(), "Settlement",
                        new BigDecimal(amount), BigDecimal.ZERO, null, null)),
                null, null, VoucherPaymentMethod.CHEQUE, null);
    }
}
