package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PostingRequest;
import com.datagami.rentaxis.core.service.ledger.PostingRequest.Dimensions;
import com.datagami.rentaxis.core.service.ledger.PostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Basis;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Buckets;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.AgeingOptions;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.AgeingView;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.ArFilter;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.AccountRole;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.JournalDocType;
import com.datagami.rentaxis.domain.entity.enums.JournalSourceType;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.XlsxText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.D;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.rows;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.total;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The client's outstanding and ageing definitions (meeting of 14 Dec 2026), on synthetic postings. One tenant, one
 * contract of 48,000 (1 Jan – 31 Dec 2027) in four post-dated cheques of 12,000 (1 Jan, 1 Apr, 1 Jul, 1 Oct). The
 * 1 Jan cheque is banked late, on 14 Feb, and returned on 15 Feb 2027; the other three are still held. A part payment
 * of 5,000 against the returned cheque on 15 Mar.
 * <ul>
 *   <li><b>Outstanding</b>: the bounce re-opens the receivable on its bounce day; the cheques still held are shown in
 *       their own column and never netted: outstanding 12,000, PDCs 36,000 (7,000 and 36,000 after the part
 *       payment).</li>
 *   <li><b>Ageing</b> (by invoice day, 0-30 / 31-60 / 61-90 / 90+): the bounce ages from its bounce day, and so does
 *       what a part payment leaves of it.</li>
 * </ul>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class ReceivablesBounceOutstandingIT extends AbstractPostgresIT {

    static final AgeingOptions INVOICE_NINETY = new AgeingOptions(Basis.INVOICE, Buckets.NINETY, AgeingView.TENANT);
    static final AgeingOptions DUE_NINETY = new AgeingOptions(Basis.DUE, Buckets.NINETY, AgeingView.TENANT);
    static final String TENANT = "Tenant Bounced";

    @Autowired ReceivablesReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired ChequeService cheques;
    @Autowired PostingService posting;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JdbcTemplate jdbc;

    LeaseTestFixtures fx;
    Dimensions dims;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService, accountService,
                propertyAccountService, chargeTypeService).bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        Renter renter = fx.createRenter(TENANT);
        Unit unit = fx.createUnit(fx.property(), "B101");
        UUID lease = fx.draftLease(unit, renter, D("2026-12-15"), D("2027-01-01"), D("2027-12-31"),
                List.of(line("RENT", "48000")));
        jdbc.update("update leases set grace_period_days = 0 where id = ?", lease);
        grid.saveRows(lease, List.of(pdc(1, "000801", "2027-01-01"), pdc(2, "000802", "2027-04-01"),
                pdc(3, "000803", "2027-07-01"), pdc(4, "000804", "2027-10-01")));
        leasePosting.post(lease);
        ChequeDTO first = grid.list(lease).get(0);
        cheques.deposit(first.id(), ChequeActionRequest.on(D("2027-02-14")));
        cheques.bounce(first.id(), new ChequeActionRequest(D("2027-02-15"), null, ChequeFailureReason.BOUNCE, null));
        dims = new Dimensions(fx.property().getId(), unit.getId(), lease, renter.getId(), null);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    /** The client's example: one bounce of 12,000 and three PDCs of 12,000 held: outstanding 12,000, PDCs 36,000. */
    @Test
    void aBounceIsOutstandingAndTheChequesStillHeldAreShownApart() {
        Map<String, String> before = tenantRow(service.tenantOutstanding(filter("2027-02-14"), "it"));
        // The day before the bounce the cheque is still in the bank: nothing is outstanding yet.
        assertThat(before).containsEntry("netDue", "0.00").containsEntry("pdcs", "48000.00");

        Map<String, String> after = tenantRow(service.tenantOutstanding(filter("2027-03-10"), "it"));
        assertThat(after).containsEntry("netDue", "12000.00").containsEntry("pdcs", "36000.00")
                .containsEntry("ledgerBalance", "48000.00").containsEntry("pastDue", "0.00");

        Map<String, String> unit = rows(json(service.unitReceivables(filter("2027-03-10"), "it"))).get(0);
        assertThat(unit).containsEntry("balance", "12000.00").containsEntry("pdcs", "36000.00");

        // The ageing ages the outstanding only; the cheques still held stay out of it.
        Map<String, String> aged = tenantRow(service.ageing(filter("2027-03-10"), INVOICE_NINETY, "it"));
        assertThat(nonZero(aged)).containsExactly(Map.entry("m0to30", "12000.00"), Map.entry("netDue", "12000.00"),
                Map.entry("total", "12000.00"));
    }

    /**
     * By invoice day the bounce ages from 15 Feb, its bounce day, not from 1 Jan, the cheque's date: 23 days on
     * 10 Mar (0-30), 33 on 20 Mar (31-60), 92 on 18 May (90+). By due day it keeps the cheque's date (68 days on
     * 10 Mar: 61-90).
     */
    @Test
    void aBounceAgesFromItsBounceDayInZeroToNinetyPlusBuckets() {
        ReportGridDTO g = json(service.ageing(filter("2027-03-10"), INVOICE_NINETY, "it"));
        assertThat(g.columns()).extracting(ReportGridDTO.Column::key)
                .containsExactly("tenant", "m0to30", "m31to60", "m61to90", "d90plus", "netDue", "pastDue", "total");
        assertThat(g.columns()).extracting(ReportGridDTO.Column::label)
                .contains("0-30 days", "31-60 days", "61-90 days", "Over 90 days");
        assertThat(nonZero(tenantRow(service.ageing(filter("2027-03-14"), INVOICE_NINETY, "it"))))
                .containsEntry("m0to30", "12000.00");

        assertThat(nonZero(tenantRow(service.ageing(filter("2027-03-10"), DUE_NINETY, "it"))))
                .containsEntry("m61to90", "12000.00").doesNotContainKey("m0to30");
    }

    /** A part payment of 5,000 against the bounce leaves 7,000 outstanding, still aged from the bounce day. */
    @Test
    void aPartPaymentLeavesTheRestOfTheBounceAgedFromItsBounceDay() {
        receipt("2027-03-15", "5000");

        Map<String, String> outstanding = tenantRow(service.tenantOutstanding(filter("2027-03-20"), "it"));
        assertThat(outstanding).containsEntry("netDue", "7000.00").containsEntry("pdcs", "36000.00");

        assertThat(nonZero(tenantRow(service.ageing(filter("2027-03-15"), INVOICE_NINETY, "it"))))
                .containsExactly(Map.entry("m0to30", "7000.00"), Map.entry("netDue", "7000.00"),
                        Map.entry("total", "7000.00"));
        assertThat(nonZero(tenantRow(service.ageing(filter("2027-03-20"), INVOICE_NINETY, "it"))))
                .containsExactly(Map.entry("m31to60", "7000.00"), Map.entry("netDue", "7000.00"),
                        Map.entry("total", "7000.00"));
        // 92 days after the bounce (the 1 Apr cheque is past its date by then, aged on its own from 1 Apr).
        Map<String, String> may = tenantRow(service.ageing(filter("2027-05-18"), INVOICE_NINETY, "it"));
        assertThat(may).containsEntry("d90plus", "7000.00").containsEntry("netDue", "7000.00");
        assertThat(new BigDecimal(may.get("m31to60")).add(new BigDecimal(may.get("m61to90"))))
                .isEqualByComparingTo(new BigDecimal(may.get("pastDue")));

        // The REPORT TOTAL ties to the outstanding, and the new bucket set exports in both languages.
        assertThat(total(json(service.ageing(filter("2027-03-20"), INVOICE_NINETY, "it"))))
                .containsEntry("netDue", "7000.00").containsEntry("total", "7000.00");
        ReportSheet sheet = service.ageing(filter("2027-03-20"), INVOICE_NINETY, "it");
        assertThat(new String(sheet.file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8))
                .contains("Over 90 days", "7000.00");
        assertThat(XlsxText.of(sheet.file(ExportFormat.XLSX, labels, 50_000, List.of())))
                .contains("0-30 / 31-60 / 61-90 / over 90 days", "Over 90 days");
        for (ExportFormat f : ExportFormat.values()) {
            assertThat(service.ageing(new ArFilter(D("2027-03-20"), null, true, "ar"), INVOICE_NINETY, "it")
                    .file(f, labels, 50_000, List.of())).as("ar %s", f).isNotEmpty();
        }
    }

    // ------------------------------------------------------------------ helpers

    private void receipt(String day, String amount) {
        posting.post(new PostingRequest(JournalDocType.RCP, D(day), "Part payment", dims, JournalSourceType.MANUAL, null,
                null, List.of(PostingRequest.dr(AccountRole.BANK, new BigDecimal(amount)),
                        PostingRequest.cr(AccountRole.RENT_RECEIVABLE, new BigDecimal(amount)))));
    }

    private Map<String, String> tenantRow(ReportSheet s) {
        return rows(json(s)).stream().filter(r -> TENANT.equals(r.get("tenant"))).findFirst().orElseThrow();
    }

    private static Map<String, String> nonZero(Map<String, String> row) {
        Map<String, String> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            if (v != null && v.matches("-?\\d+\\.\\d{2}") && new BigDecimal(v).signum() != 0) {
                out.put(k, v);
            }
        });
        return out;
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    private static ArFilter filter(String asOf) {
        return new ArFilter(D(asOf), null, false, "en");
    }

    private static ChequeRowInput pdc(int seq, String number, String chequeDate) {
        return new ChequeRowInput(null, seq, D("2026-12-15"), number, D(chequeDate), "Emirates NBD", null, null,
                new BigDecimal("12000"), "Rent " + seq, ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING,
                LeaseTestFixtures.ACCOUNT);
    }
}
