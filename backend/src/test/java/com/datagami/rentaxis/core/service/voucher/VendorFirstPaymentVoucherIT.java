package com.datagami.rentaxis.core.service.voucher;

import com.datagami.rentaxis.api.dto.payables.AdvanceDTO;
import com.datagami.rentaxis.api.dto.payables.OpenItemDTO;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.payables.SupplierLedgerReportService;
import com.datagami.rentaxis.core.service.voucher.VoucherAllocationService.AllocationInput;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Account;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Vendor;
import com.datagami.rentaxis.domain.entity.Voucher;
import com.datagami.rentaxis.domain.entity.VoucherAllocation;
import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.VoucherPaymentMethod;
import com.datagami.rentaxis.domain.entity.enums.VoucherStatus;
import com.datagami.rentaxis.domain.entity.enums.VoucherType;
import com.datagami.rentaxis.domain.repository.JournalLineRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * The vendor-first payment voucher (16 Dec meeting) as the web form sends it: a BPV naming the vendor, one line on
 * the vendor's payable for the amount paid (no line the accountant typed), and allocations worked out from the
 * ticked invoices oldest first. Two invoices of 4,550 (Tower A) and 7,000 (Tower B) are ticked, 11,550 in all; the
 * cheque is 10,000, so the older is settled and 5,450 of the newer, leaving 1,550 open. A payment above the ticked
 * total leaves the rest as an advance. The header property (Tower A) does not keep Tower B's invoice from being paid.
 */
@SpringBootTest
class VendorFirstPaymentVoucherIT extends AbstractPostgresIT {

    static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    static final LocalDate SEP_10 = LocalDate.of(2026, 9, 10);

    @Autowired VoucherService vouchers;
    @Autowired VoucherAllocationService allocations;
    @Autowired PayablesService payables;
    @Autowired SupplierLedgerReportService supplierLedger;
    @Autowired ReportLabels labels;
    @Autowired AccountService accounts;
    @Autowired VendorService vendorService;
    @Autowired TenantFiscalSettingsService fiscal;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired PropertyRepository propertyRepo;
    @Autowired JournalLineRepository journalLines;
    @Autowired TransactionTemplate tx;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    Property towerA;
    Property towerB;
    Account bank;
    Vendor vendor;
    Voucher older;
    Voucher newer;

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("Test Tenant " + UUID.randomUUID().toString().substring(0, 6));
        TenantContextHolder.setTenantId(orgRepo.save(org).getId());
        accounts.seedDefaultAccounts();
        towerA = property("Tower A");
        towerB = property("Tower B");
        Account repairsA = accounts.createLeaf("Repairs - Tower A", accounts.getAccountByCode("D-01"), towerA.getId());
        Account repairsB = accounts.createLeaf("Repairs - Tower B", accounts.getAccountByCode("D-01"), towerB.getId());
        bank = accounts.createLeaf("Bank - Current Account", accounts.getAccountByCode("A-02-02"), null);
        Vendor v = new Vendor();
        v.setNameEn("Test Vendor");
        v.setPaymentTermsDays(30);
        vendor = vendorService.createVendor(v);
        fiscal.setBooksStartDate(AUG_1);

        older = pisr("INV-A1", LocalDate.of(2026, 8, 2), LocalDate.of(2026, 8, 3), repairsA, towerA, "4550.00");
        newer = pisr("INV-B1", LocalDate.of(2026, 8, 18), LocalDate.of(2026, 8, 20), repairsB, towerB, "7000.00");
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void aShortPaymentSettlesTheTickedInvoicesOldestFirstAndLeavesTheRestOpen() {
        Voucher paid = vouchers.post(vouchers.createDraft(vendorPayment("10000.00", towerA)).getId(), List.of(
                new AllocationInput(older.getId(), null, new BigDecimal("4550.00")),
                new AllocationInput(newer.getId(), null, new BigDecimal("5450.00"))));

        assertThat(paid.getStatus()).isEqualTo(VoucherStatus.POSTED);
        // The journal balances: the vendor's payable debited, the bank credited, 10,000 each.
        List<Object[]> lines = tx.execute(s -> journalLines.findByEntry_IdOrderByLineNoAsc(paid.getJournalId()).stream()
                .map(l -> new Object[] {l.getAccount().getId(), l.getDebit(), l.getCredit()}).toList());
        BigDecimal debit = lines.stream().map(l -> (BigDecimal) l[1]).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal credit = lines.stream().map(l -> (BigDecimal) l[2]).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(debit).isEqualByComparingTo("10000.00").isEqualByComparingTo(credit);
        assertThat(lines).anySatisfy(l -> {
            assertThat(l[0]).isEqualTo(vendor.getPayableAccount().getId());
            assertThat((BigDecimal) l[1]).isEqualByComparingTo("10000.00");
        });
        assertThat(lines).anySatisfy(l -> {
            assertThat(l[0]).isEqualTo(bank.getId());
            assertThat((BigDecimal) l[2]).isEqualByComparingTo("10000.00");
        });

        // Both allocations recorded, live, on this payment.
        List<VoucherAllocation> live = allocations.ofVoucher(paid.getId()).stream().filter(VoucherAllocation::isLive).toList();
        assertThat(live).extracting(VoucherAllocation::getInvoiceVoucherId, a -> a.getAmount().setScale(2))
                .containsExactlyInAnyOrder(tuple(older.getId(), new BigDecimal("4550.00")),
                        tuple(newer.getId(), new BigDecimal("5450.00")));

        // The older invoice is paid; the newer is part paid with 1,550 still open; nothing is left as an advance.
        List<OpenItemDTO> items = payables.vendorItems(vendor.getId());
        assertThat(item(items, "INV-A1").status()).isEqualTo("PAID");
        assertThat(item(items, "INV-B1").status()).isEqualTo("PART_PAID");
        assertThat(item(items, "INV-B1").open()).isEqualByComparingTo("1550.00");
        assertThat(payables.advancesNow(vendor.getId())).isEmpty();
    }

    @Test
    void aPaymentAboveTheTickedTotalLeavesTheRestAsAnAdvance() {
        Voucher paid = vouchers.post(vouchers.createDraft(vendorPayment("12000.00", null)).getId(), List.of(
                new AllocationInput(older.getId(), null, new BigDecimal("4550.00")),
                new AllocationInput(newer.getId(), null, new BigDecimal("7000.00"))));

        List<OpenItemDTO> items = payables.vendorItems(vendor.getId());
        assertThat(items).allSatisfy(i -> assertThat(i.status()).isEqualTo("PAID"));
        List<AdvanceDTO> advances = payables.advancesNow(vendor.getId());
        assertThat(advances).singleElement().satisfies(a -> {
            assertThat(a.paymentId()).isEqualTo(paid.getId());
            assertThat(a.unallocated()).isEqualByComparingTo("450.00");
        });
    }

    @Test
    void theVendorsOpenItemsListEveryPropertysInvoiceWithItsSupplierAndGlDates() {
        List<OpenItemDTO> items = payables.vendorItems(vendor.getId());
        assertThat(items).extracting(OpenItemDTO::invoiceNumber, OpenItemDTO::invoiceDate, OpenItemDTO::docDate,
                        OpenItemDTO::propertyId)
                .containsExactly(
                        tuple("INV-A1", LocalDate.of(2026, 8, 2), LocalDate.of(2026, 8, 3), towerA.getId()),
                        tuple("INV-B1", LocalDate.of(2026, 8, 18), LocalDate.of(2026, 8, 20), towerB.getId()));
    }

    /**
     * Review r1 item 3: the Due badge uses an invoice's own due date when it has one. A PISR stores one (the
     * supplier date plus the vendor's terms unless typed); one without (an older invoice) says so, rather than
     * passing its supplier date off as a due date.
     */
    @Test
    void anOpenItemSaysWhetherItsDueDateIsItsOwn() {
        assertThat(item(payables.vendorItems(vendor.getId()), "INV-A1"))
                .satisfies(i -> assertThat(i.dueDateSet()).isTrue())
                .satisfies(i -> assertThat(i.dueDate()).isEqualTo(LocalDate.of(2026, 9, 1)));
        jdbc.update("update vouchers set due_date = null where id = ?", older.getId());
        assertThat(item(payables.vendorItems(vendor.getId()), "INV-A1"))
                .satisfies(i -> assertThat(i.dueDateSet()).isFalse())
                .satisfies(i -> assertThat(i.dueDate()).isEqualTo(LocalDate.of(2026, 8, 2)));
    }

    @Test
    void theSupplierLedgerShowsTheSupplierInvoiceDateBesideTheGlDate() {
        vouchers.post(vouchers.createDraft(vendorPayment("10000.00", towerA)).getId(), List.of(
                new AllocationInput(older.getId(), null, new BigDecimal("4550.00"))));
        ReportGridDTO g = supplierLedger.ledger(vendor.getId(), AUG_1, LocalDate.of(2026, 9, 30), "en", "it")
                .json(labels, 0, 200);
        List<Map<String, String>> rows = g.items().stream().filter(i -> i.type().equals("row"))
                .map(ReportGridDTO.Item::cells).toList();
        assertThat(rows).hasSize(3);
        assertThat(rows.get(0)).containsEntry("docDate", "2026-08-03").containsEntry("supplierDate", "2026-08-02")
                .containsEntry("reference", "INV-A1");
        assertThat(rows.get(1)).containsEntry("docDate", "2026-08-20").containsEntry("supplierDate", "2026-08-18");
        // A payment has no supplier invoice date.
        assertThat(rows.get(2)).containsEntry("docDate", "2026-09-10").containsEntry("reference", "CHQ-1");
        assertThat(rows.get(2).get("supplierDate")).isNull();
    }

    // ------------------------------------------------------------------

    private Property property(String name) {
        Property p = new Property();
        p.setNameEn(name);
        p.setEmirate(Emirate.DUBAI);
        return propertyRepo.save(p);
    }

    private Voucher pisr(String number, LocalDate supplierDate, LocalDate glDate, Account expense, Property p,
                         String amount) {
        return vouchers.post(vouchers.createDraft(new VoucherService.VoucherInput(VoucherType.PISR, glDate,
                vendor.getId(), number, "Repairs " + number, null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(expense.getId(), "Repairs", new BigDecimal(amount),
                        BigDecimal.ZERO, p.getId(), null)),
                supplierDate, null, null, null)).getId());
    }

    /** What the vendor-first form sends: the vendor, the bank, and one line on the vendor's payable, no property. */
    private VoucherService.VoucherInput vendorPayment(String amount, Property header) {
        return new VoucherService.VoucherInput(VoucherType.BPV, SEP_10, vendor.getId(), null, "Payment to Test Vendor",
                header == null ? null : header.getId(), null, bank.getId(), "CHQ-1", SEP_10,
                List.of(new VoucherService.VoucherLineInput(vendor.getPayableAccount().getId(), null,
                        new BigDecimal(amount), BigDecimal.ZERO, null, null)),
                null, null, VoucherPaymentMethod.CHEQUE, null);
    }

    private static OpenItemDTO item(List<OpenItemDTO> items, String invoiceNumber) {
        return items.stream().filter(i -> invoiceNumber.equals(i.invoiceNumber())).findFirst().orElseThrow();
    }
}
