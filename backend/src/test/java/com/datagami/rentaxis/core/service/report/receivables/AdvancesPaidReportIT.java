package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.VendorService;
import com.datagami.rentaxis.core.service.ledger.TenantFiscalSettingsService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.voucher.VoucherAllocationService;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.bands;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.rows;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.total;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Advance Paid report on synthetic data: Vendor Alpha is paid 5,000 ahead and 2,000 of it is later applied to an
 * invoice; Vendor Beta is paid 1,000 ahead and sends a credit note of 250 not yet set against an invoice (a credit on
 * the vendor like an advance, as in the AP aging); Vendor Gamma's payment settles its invoice in full (no advance).
 */
@SpringBootTest
class AdvancesPaidReportIT extends AbstractPostgresIT {

    static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    static final LocalDate AUG_10 = LocalDate.of(2026, 8, 10);
    static final LocalDate AUG_15 = LocalDate.of(2026, 8, 15);
    static final LocalDate AUG_20 = LocalDate.of(2026, 8, 20);
    static final LocalDate AUG_31 = LocalDate.of(2026, 8, 31);

    @Autowired ReceivablesReportService service;
    @Autowired ReportLabels labels;
    @Autowired VoucherService vouchers;
    @Autowired VoucherAllocationService allocations;
    @Autowired AccountService accounts;
    @Autowired VendorService vendorService;
    @Autowired TenantFiscalSettingsService fiscal;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired PropertyRepository propertyRepo;

    Property tower;
    Account repairs;
    Account bank;
    Vendor alpha;
    Vendor beta;
    Vendor gamma;

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("ADV-" + UUID.randomUUID());
        TenantContextHolder.setTenantId(orgRepo.save(org).getId());
        accounts.seedDefaultAccounts();
        Property p = new Property();
        p.setNameEn("Harbour Tower");
        p.setEmirate(Emirate.DUBAI);
        tower = propertyRepo.save(p);
        repairs = accounts.createLeaf("Repairs - Harbour Tower", accounts.getAccountByCode("D-01"), tower.getId());
        bank = accounts.createLeaf("Bank - Harbour Tower", accounts.getAccountByCode("A-02-02"), null);
        alpha = vendor("Vendor Alpha");
        beta = vendor("Vendor Beta");
        gamma = vendor("Vendor Gamma");
        fiscal.setBooksStartDate(AUG_1);

        Voucher advance = bpv(alpha, AUG_10, "5000.00", "TRF-A1");
        Voucher invoice = pisr(alpha, "INV-A1", AUG_20, "2000.00");
        vouchers.post(vouchers.createDraft(bpvInput(beta, AUG_15, "1000.00", "TRF-B1")).getId());
        Voucher gammaInvoice = pisr(gamma, "INV-G1", AUG_10, "800.00");
        vouchers.post(vouchers.createDraft(bpvInput(gamma, AUG_15, "800.00", "TRF-G1")).getId(),
                List.of(new AllocationInput(gammaInvoice.getId(), null, new BigDecimal("800.00"))));
        allocations.allocate(advance.getId(), invoice.getId(), null, new BigDecimal("2000.00"), null);
        vouchers.post(vouchers.createDraft(new VoucherService.VoucherInput(VoucherType.PCN, AUG_20, beta.getId(),
                "CN-B1", "Credit note CN-B1", null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(repairs.getId(), repairs.getName(), new BigDecimal("250.00"),
                        BigDecimal.ZERO, tower.getId(), null)))).getId(), List.of());
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void listsEveryVendorsOpenAdvanceByVendorName() {
        ReportGridDTO g = service.advancesPaid(AUG_31, "en", "it").json(labels, 0, 200);
        assertThat(bands(g)).containsExactly("PARTY|Vendor : Vendor Alpha", "PARTY|Vendor : Vendor Beta");
        List<Map<String, String>> rows = rows(g);
        assertThat(rows.get(0)).containsEntry("paid", "5000.00").containsEntry("allocated", "2000.00")
                .containsEntry("open", "3000.00").containsEntry("reference", "TRF-A1").containsEntry("method", "Transfer")
                .containsEntry("type", "Payment");
        assertThat(rows.get(1)).containsEntry("open", "1000.00").containsEntry("type", "Payment");
        assertThat(rows.get(2)).containsEntry("open", "250.00").containsEntry("type", "Supplier credit note");
        assertThat(total(g)).containsEntry("open", "4250.00").containsEntry("paid", "6250.00");

        // Before the invoice took 2,000 of it, all 5,000 was open; before any payment, nothing.
        assertThat(rows(service.advancesPaid(AUG_15, "en", "it").json(labels, 0, 200)).get(0))
                .containsEntry("open", "5000.00");
        assertThat(rows(service.advancesPaid(LocalDate.of(2026, 8, 5), "en", "it").json(labels, 0, 200))).isEmpty();
        assertThat(service.advancesPaid(AUG_31, "ar", "it").file(ExportFormat.XLSX, labels, 50_000, List.of()))
                .isNotEmpty();
    }

    // ------------------------------------------------------------------

    private Vendor vendor(String name) {
        Vendor v = new Vendor();
        v.setNameEn(name);
        v.setPaymentTermsDays(30);
        return vendorService.createVendor(v);
    }

    private Voucher pisr(Vendor v, String invoiceNumber, LocalDate date, String amount) {
        VoucherService.VoucherInput in = new VoucherService.VoucherInput(VoucherType.PISR, date, v.getId(), invoiceNumber,
                invoiceNumber, null, null, null, null, null,
                List.of(new VoucherService.VoucherLineInput(repairs.getId(), repairs.getName(), new BigDecimal(amount),
                        BigDecimal.ZERO, tower.getId(), null)));
        return vouchers.post(vouchers.createDraft(in).getId());
    }

    private VoucherService.VoucherInput bpvInput(Vendor v, LocalDate date, String amount, String reference) {
        return new VoucherService.VoucherInput(VoucherType.BPV, date, v.getId(), null, "Payment " + reference,
                null, null, bank.getId(), null, null,
                List.of(new VoucherService.VoucherLineInput(v.getPayableAccount().getId(), "Settlement",
                        new BigDecimal(amount), BigDecimal.ZERO, null, null)),
                null, null, VoucherPaymentMethod.TRANSFER, reference);
    }

    private Voucher bpv(Vendor v, LocalDate date, String amount, String reference) {
        return vouchers.post(vouchers.createDraft(bpvInput(v, date, amount, reference)).getId(), List.of());
    }
}
