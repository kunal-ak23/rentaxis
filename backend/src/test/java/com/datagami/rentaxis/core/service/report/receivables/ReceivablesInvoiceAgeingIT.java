package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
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
import com.datagami.rentaxis.domain.entity.Property;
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
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.D;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.bands;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.rows;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.texts;
import static com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportServiceIT.total;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The AR Ageing by invoice day in 30-day buckets up to a year, and the Tenant Outstanding's total debit and credit
 * (client, 10 Dec 2026), on synthetic postings, as of 31 Dec 2027:
 * <ul>
 *   <li><b>Tenant Invoice</b> (unit IA1): a contract of 12,000 in four cheques of 3,000 (2 Oct, 2 Jan, 2 Apr, 2 Jul).
 *       The 2 Jan cheque was banked late and returned on 20 Mar 2027: by invoice day a bounce re-opens the
 *       receivable on its bounce day (client, 14 Dec 2026), 286 days; by due day it is due 2 Jan, 363 days. The
 *       other three cleared. Charges of 800 (15 Oct 2026, over a year), 1,000 (20 Nov 2027) and 500
 *       (15 Dec 2027); a part payment of 300 on 20 Dec 2027 settles the oldest open debit first, so 500 of the 800
 *       is still open. Net due 5,000.</li>
 *   <li><b>Tenant Credit</b> (unit IB1): a contract of 6,000 in two cheques of 3,000; the first cleared, the second
 *       (15 Sep 2027) never banked: an instalment past due, 107 days. A payment of 750 on 10 Dec 2027 with nothing
 *       to settle: a credit balance of 750.</li>
 * </ul>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class ReceivablesInvoiceAgeingIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = D("2026-09-16");
    static final LocalDate START = D("2026-10-02");
    static final LocalDate END = D("2027-10-01");
    static final LocalDate AS_OF = D("2027-12-31");

    static final AgeingOptions INVOICE_MONTHLY_TENANT = AgeingOptions.BY_INVOICE;
    static final AgeingOptions DUE_MONTHLY_TENANT = new AgeingOptions(Basis.DUE, Buckets.MONTHLY, AgeingView.TENANT);
    static final AgeingOptions INVOICE_STANDARD_CONTRACT = new AgeingOptions(Basis.INVOICE, Buckets.STANDARD,
            AgeingView.CONTRACT);
    static final AgeingOptions DUE_STANDARD_CONTRACT = AgeingOptions.BY_DUE_DATE;

    @Autowired ReceivablesReportService service;
    @Autowired ReceivablesQueries queries;
    @Autowired LedgerQueryService ledger;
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
    Renter invoiceTenant;

    @BeforeEach
    void setUp() {
        fx = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);

        Renter a = fx.createRenter("Tenant Invoice");
        invoiceTenant = a;
        Unit ua = fx.createUnit(fx.property(), "IA1");
        UUID leaseA = fx.draftLease(ua, a, CONTRACT, START, END, List.of(line("RENT", "12000")));
        grid.saveRows(leaseA, List.of(pdc(1, "000601", "2026-10-02"), pdc(2, "000602", "2027-01-02"),
                pdc(3, "000603", "2027-04-02"), pdc(4, "000604", "2027-07-02")));
        leasePosting.post(leaseA);
        List<ChequeDTO> rowsA = grid.list(leaseA);
        for (int i : new int[] {0, 2, 3}) {
            ChequeDTO c = rowsA.get(i);
            cheques.deposit(c.id(), ChequeActionRequest.on(c.chequeDate()));
            cheques.clear(c.id(), ChequeActionRequest.on(c.chequeDate()));
        }
        ChequeDTO late = rowsA.get(1);
        cheques.deposit(late.id(), ChequeActionRequest.on(D("2027-03-20")));
        cheques.bounce(late.id(), new ChequeActionRequest(D("2027-03-20"), null, ChequeFailureReason.BOUNCE, null));
        Dimensions dimsA = new Dimensions(fx.property().getId(), ua.getId(), leaseA, a.getId(), null);
        charge(dimsA, "2026-10-15", "800");
        charge(dimsA, "2027-11-20", "1000");
        charge(dimsA, "2027-12-15", "500");
        receipt(dimsA, "2027-12-20", "300");

        Renter b = fx.createRenter("Tenant Credit");
        Unit ub = fx.createUnit(fx.property(), "IB1");
        UUID leaseB = fx.draftLease(ub, b, CONTRACT, START, END, List.of(line("RENT", "6000")));
        jdbc.update("update leases set grace_period_days = 0 where id = ?", leaseB);
        grid.saveRows(leaseB, List.of(pdc(1, "000701", "2026-10-02"), pdc(2, "000702", "2027-09-15")));
        leasePosting.post(leaseB);
        ChequeDTO b1 = grid.list(leaseB).get(0);
        cheques.deposit(b1.id(), ChequeActionRequest.on(b1.chequeDate()));
        cheques.clear(b1.id(), ChequeActionRequest.on(b1.chequeDate()));
        receipt(new Dimensions(fx.property().getId(), ub.getId(), leaseB, b.getId(), null), "2027-12-10", "750");
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ bucket placement

    /** The client's default: by invoice day, 30-day buckets to a year, one row per tenant. */
    @Test
    void byInvoiceDayInMonthlyBucketsPerTenant() {
        ReportGridDTO g = json(service.ageing(filter(AS_OF), INVOICE_MONTHLY_TENANT, "it"));
        assertThat(bands(g)).isEmpty();
        assertThat(g.columns()).extracting(ReportGridDTO.Column::key).containsExactly("tenant", "m0to30", "m31to60",
                "m61to90", "m91to120", "m121to150", "m151to180", "m181to210", "m211to240", "m241to270", "m271to300",
                "m301to330", "m331to360", "m360plus", "netDue", "pastDue", "total");
        List<Map<String, String>> rows = rows(g);
        assertThat(rows).extracting(r -> r.get("tenant")).containsExactly("Tenant Credit", "Tenant Invoice");

        // 500 (16 days), 1,000 (41 days); the bounce re-opened on its bounce day, 20 Mar (286 days), and 500 of the
        // 800 of 15 Oct 2026 (442 days): over a year.
        assertThat(nonZero(rows.get(1))).containsExactly(Map.entry("m0to30", "500.00"), Map.entry("m31to60", "1000.00"),
                Map.entry("m271to300", "3000.00"), Map.entry("m360plus", "500.00"), Map.entry("netDue", "5000.00"),
                Map.entry("total", "5000.00"));
        // The credit balance sits in the first bucket, negative; the instalment past due from its own day (107 days).
        assertThat(nonZero(rows.get(0))).containsExactly(Map.entry("m0to30", "-750.00"),
                Map.entry("m91to120", "3000.00"), Map.entry("netDue", "-750.00"), Map.entry("pastDue", "3000.00"),
                Map.entry("total", "2250.00"));
        assertBucketsAddUp(g, Buckets.MONTHLY);
    }

    /** By due day the bounce ages from its cheque's date too (2 Jan: 363 days), over a year. */
    @Test
    void byDueDayTheLateBankedBounceAgesFromTheChequeDate() {
        Map<String, String> a = rows(json(service.ageing(filter(AS_OF), DUE_MONTHLY_TENANT, "it"))).get(1);
        assertThat(nonZero(a)).containsExactly(Map.entry("m0to30", "500.00"), Map.entry("m31to60", "1000.00"),
                Map.entry("m360plus", "3500.00"), Map.entry("netDue", "5000.00"), Map.entry("total", "5000.00"));

        // The standard buckets, by contract: by due day, the #508 report, unchanged.
        ReportGridDTO due = json(service.ageing(filter(AS_OF), DUE_STANDARD_CONTRACT, "it"));
        assertThat(bands(due)).containsExactly("PARTY|Tenant Name : Tenant Credit", "PARTY|Tenant Name : Tenant Invoice");
        assertThat(nonZero(rows(due).get(1))).containsEntry("d1to30", "500.00").containsEntry("d31to60", "1000.00")
                .containsEntry("d90plus", "3500.00").containsEntry("total", "5000.00").doesNotContainKey("current");
        assertThat(nonZero(rows(due).get(0))).containsEntry("current", "-750.00").containsEntry("d90plus", "3000.00");
        assertThat(rows(json(service.ageing(filter(AS_OF), "it")))).isEqualTo(rows(due));

        // The standard buckets by invoice day: everything late is over 90 days either way (the bounce from 20 Mar).
        // By invoice day the first bucket is what is invoiced today or later, not "Current" (not due yet).
        ReportGridDTO byInvoice = json(service.ageing(filter(AS_OF), INVOICE_STANDARD_CONTRACT, "it"));
        assertThat(byInvoice.columns()).filteredOn(c -> c.key().equals("current"))
                .extracting(ReportGridDTO.Column::label).containsExactly("Today or later");
        assertThat(due.columns()).filteredOn(c -> c.key().equals("current"))
                .extracting(ReportGridDTO.Column::label).containsExactly("Current");
        Map<String, String> inv = rows(byInvoice).get(1);
        assertThat(nonZero(inv)).containsEntry("d1to30", "500.00").containsEntry("d31to60", "1000.00")
                .containsEntry("d90plus", "3500.00");
        assertBucketsAddUp(due, Buckets.STANDARD);
    }

    /** Before the part payment, the 800 is open in full; the payment takes the oldest debit, never the newest. */
    @Test
    void aPartPaymentSettlesTheOldestOpenDebitFirst() {
        Map<String, String> before = rows(json(service.ageing(filter(D("2027-12-19")), INVOICE_MONTHLY_TENANT, "it"))).get(1);
        // On 19 Dec the 1,000 of 20 Nov is 29 days old: 0-30 holds it and the 500. The bounce of 20 Mar: 274 days.
        assertThat(before).containsEntry("m0to30", "1500.00").containsEntry("m271to300", "3000.00")
                .containsEntry("m360plus", "800.00").containsEntry("total", "5300.00");
        Map<String, String> after = rows(json(service.ageing(filter(D("2027-12-20")), INVOICE_MONTHLY_TENANT, "it"))).get(1);
        // The 300 paid on 20 Dec takes 300 of the 800 (the oldest); the newer debits keep their buckets.
        assertThat(after).containsEntry("m0to30", "1500.00").containsEntry("m271to300", "3000.00")
                .containsEntry("m360plus", "500.00").containsEntry("total", "5000.00");
    }

    /**
     * By invoice day a bounce re-opens the receivable on the day the cheque came back (client, 14 Dec 2026); by due
     * day it keeps its cheque's date. A one-cheque contract, the cheque dated 15 Nov 2027 and never banked: past due
     * 45 days on 30 Dec. Banked and returned on 31 Dec, it is a debit on the ledger: by invoice day 0 days old that
     * day and 1 on 1 Jan (0-30); by due day 46 and 47 days (31-60). (The report reads a cheque's status today, so the
     * day before is read before the bounce is posted.)
     */
    @Test
    void aBouncedChequeAgesFromItsBounceDayByInvoiceAndFromItsDateByDue() {
        Renter r = fx.createRenter("Tenant Bounce");
        Unit u = fx.createUnit(fx.property(), "IC1");
        UUID lease = fx.draftLease(u, r, D("2027-10-01"), D("2027-10-15"), D("2028-10-14"), List.of(line("RENT", "3000")));
        jdbc.update("update leases set grace_period_days = 0 where id = ?", lease);
        grid.saveRows(lease, List.of(new ChequeRowInput(null, 1, D("2027-10-01"), "000901", D("2027-11-15"),
                "Emirates NBD", null, null, new BigDecimal("3000"), "Rent 1", ChequeMode.PDC)
                .withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT)));
        leasePosting.post(lease);
        List<AgeingOptions> both = List.of(INVOICE_MONTHLY_TENANT, DUE_MONTHLY_TENANT);
        for (AgeingOptions o : both) {
            assertThat(nonZero(row(service.ageing(filter(D("2027-12-30")), o, "it"), "Tenant Bounce")))
                    .as("%s, past due", o).containsExactly(Map.entry("m31to60", "3000.00"),
                            Map.entry("pastDue", "3000.00"), Map.entry("total", "3000.00"));
        }

        ChequeDTO c = grid.list(lease).get(0);
        cheques.deposit(c.id(), ChequeActionRequest.on(D("2027-12-31")));
        cheques.bounce(c.id(), new ChequeActionRequest(D("2027-12-31"), null, ChequeFailureReason.BOUNCE, null));
        for (AgeingOptions o : both) {
            String bucket = o.basis() == Basis.INVOICE ? "m0to30" : "m31to60";
            for (String day : List.of("2027-12-31", "2028-01-01")) {
                assertThat(nonZero(row(service.ageing(filter(D(day)), o, "it"), "Tenant Bounce")))
                        .as("%s, bounced, on %s", o, day).containsExactly(Map.entry(bucket, "3000.00"),
                                Map.entry("netDue", "3000.00"), Map.entry("total", "3000.00"));
            }
        }
        assertThat(row(service.ageing(filter(D("2027-12-31")), INVOICE_STANDARD_CONTRACT, "it"), "Tenant Bounce"))
                .containsEntry("current", "3000.00").containsEntry("d31to60", "0.00");
        assertThat(row(service.ageing(filter(D("2028-01-01")), INVOICE_STANDARD_CONTRACT, "it"), "Tenant Bounce"))
                .containsEntry("d1to30", "3000.00").containsEntry("current", "0.00");
    }

    /** Every option gives the same net due, instalments past due and total; per tenant = Σ its contracts. */
    @Test
    void everyOptionHasTheSameTotalsAndTiesToTheTrialBalance() {
        for (String day : List.of("2026-10-15", "2027-03-20", "2027-06-30", "2027-12-19", "2027-12-31")) {
            LocalDate asOf = D(day);
            Map<String, String> outstanding = total(json(service.tenantOutstanding(filter(asOf), "it")));
            BigDecimal rent = trialBalance(asOf, "RENT_RECEIVABLE");
            assertThat(new BigDecimal(outstanding.get("netDue"))).as("net due on %s", day).isEqualByComparingTo(rent);
            for (Basis basis : Basis.values()) {
                for (Buckets set : Buckets.values()) {
                    for (AgeingView view : AgeingView.values()) {
                        AgeingOptions o = new AgeingOptions(basis, set, view);
                        ReportGridDTO g = json(service.ageing(filter(asOf), o, "it"));
                        Map<String, String> t = total(g);
                        assertThat(new BigDecimal(t.get("netDue"))).as("%s %s", o, day).isEqualByComparingTo(rent);
                        assertThat(t.get("pastDue")).as("%s %s", o, day).isEqualTo(outstanding.get("pastDue"));
                        assertThat(new BigDecimal(t.get("total"))).as("%s %s", o, day).isEqualByComparingTo(
                                rent.add(new BigDecimal(outstanding.get("pastDue"))));
                        assertBucketsAddUp(g, set);
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ Tenant Outstanding: debit and credit

    @Test
    void tenantOutstandingShowsTotalDebitAndCreditWhoseDifferenceIsTheLedgerBalance() {
        ReportGridDTO g = json(service.tenantOutstanding(filter(AS_OF), "it"));
        assertThat(g.columns()).extracting(ReportGridDTO.Column::key).containsSubsequence("totalDebit", "totalCredit",
                "ledgerBalance", "pdcs", "netDue");
        Map<String, String> credit = rows(g).get(0);
        Map<String, String> invoice = rows(g).get(1);
        // Billed: the contract and three charges. Paid: three cleared cheques and the part payment. The bounce and
        // every PDC registration only move money between the tenant's two receivable leaves.
        assertThat(invoice).containsEntry("totalDebit", "14300.00").containsEntry("totalCredit", "9300.00")
                .containsEntry("ledgerBalance", "5000.00").containsEntry("pdcs", "0.00").containsEntry("netDue", "5000.00");
        assertThat(credit).containsEntry("totalDebit", "6000.00").containsEntry("totalCredit", "3750.00")
                .containsEntry("ledgerBalance", "2250.00").containsEntry("pdcs", "3000.00")
                .containsEntry("netDue", "-750.00");
    }

    /** Σ (debit − credit) = Σ ledger balance = the trial balance of the two receivable roles, on every day. */
    @Test
    void debitLessCreditIsTheLedgerBalanceAndTheTrialBalanceOnEveryDay() {
        for (String day : List.of("2026-09-15", "2026-09-16", "2026-10-02", "2027-03-20", "2027-12-19", "2027-12-31")) {
            LocalDate asOf = D(day);
            ReportGridDTO g = json(service.tenantOutstanding(filter(asOf), "it"));
            for (Map<String, String> r : rows(g)) {
                assertThat(new BigDecimal(r.get("totalDebit")).subtract(new BigDecimal(r.get("totalCredit"))))
                        .as("%s on %s", r.get("tenant"), day).isEqualByComparingTo(new BigDecimal(r.get("ledgerBalance")));
            }
            Map<String, String> t = total(g);
            BigDecimal tb = trialBalance(asOf, "RENT_RECEIVABLE").add(trialBalance(asOf, "PDC_RECEIVABLE"));
            BigDecimal net = new BigDecimal(t.get("totalDebit")).subtract(new BigDecimal(t.get("totalCredit")));
            assertThat(net).as("debit − credit on %s", day).isEqualByComparingTo(new BigDecimal(t.get("ledgerBalance")));
            assertThat(net).as("trial balance on %s", day).isEqualByComparingTo(tb);
        }
        assertThat(trialBalance(AS_OF, "RENT_RECEIVABLE").add(trialBalance(AS_OF, "PDC_RECEIVABLE")))
                .isEqualByComparingTo("7250.00");
    }

    /**
     * Tenant Invoice also rents in a second building. Filtered to one building, the debit and credit are that
     * building's postings only, and debit − credit is that building's ledger balance; a building outside the
     * selection gives nothing.
     */
    @Test
    void filteredToOneBuildingTheDebitAndCreditAreThatBuildingsOnly() {
        Property two = fx.createProperty("TWO");
        Unit u2 = fx.createUnit(two, "T1");
        UUID lease2 = fx.draftLease(u2, invoiceTenant, CONTRACT, START, END, List.of(line("RENT", "4000")));
        grid.saveRows(lease2, List.of(new ChequeRowInput(null, 1, CONTRACT, "000801", D("2027-06-01"), "Emirates NBD",
                null, null, new BigDecimal("4000"), "Rent 1", ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING,
                LeaseTestFixtures.ACCOUNT)));
        leasePosting.post(lease2);
        ChequeDTO c = grid.list(lease2).get(0);
        cheques.deposit(c.id(), ChequeActionRequest.on(c.chequeDate()));
        cheques.clear(c.id(), ChequeActionRequest.on(c.chequeDate()));
        Dimensions dims2 = new Dimensions(two.getId(), u2.getId(), lease2, invoiceTenant.getId(), null);
        charge(dims2, "2027-11-01", "2000");
        receipt(dims2, "2027-12-01", "400");

        // Building one: the figures before the second building existed; Σ debit − credit is its trial balance.
        ReportGridDTO inOne = json(service.tenantOutstanding(new ArFilter(AS_OF, fx.property().getId(), false, "en"),
                "it"));
        assertThat(rows(inOne).get(1)).containsEntry("tenant", "Tenant Invoice").containsEntry("totalDebit", "14300.00")
                .containsEntry("totalCredit", "9300.00").containsEntry("ledgerBalance", "5000.00");
        assertThat(debitLessCredit(total(inOne))).isEqualByComparingTo(receivables(AS_OF, fx.property().getId()))
                .isEqualByComparingTo("7250.00");

        // Building two: billed 4,000 + 2,000; paid the cleared 4,000 and 400. Nothing of building one.
        List<Map<String, String>> inTwo = rows(json(service.tenantOutstanding(
                new ArFilter(AS_OF, two.getId(), false, "en"), "it")));
        assertThat(inTwo).extracting(r -> r.get("tenant")).containsExactly("Tenant Invoice");
        assertThat(inTwo.get(0)).containsEntry("totalDebit", "6000.00").containsEntry("totalCredit", "4400.00")
                .containsEntry("ledgerBalance", "1600.00");
        assertThat(debitLessCredit(inTwo.get(0))).isEqualByComparingTo(receivables(AS_OF, two.getId()))
                .isEqualByComparingTo("1600.00");

        // Both buildings: the sum.
        Map<String, String> all = rows(json(service.tenantOutstanding(filter(AS_OF), "it"))).get(1);
        assertThat(all).containsEntry("totalDebit", "20300.00").containsEntry("totalCredit", "13700.00")
                .containsEntry("ledgerBalance", "6600.00");

        // The read itself: one building listed, and an empty selection.
        assertThat(queries.debitCredit(fx.tenantId(), AS_OF, new PropertyScope.Selection(false, List.of(two.getId()),
                false))).containsOnlyKeys(invoiceTenant.getId());
        assertThat(queries.debitCredit(fx.tenantId(), AS_OF, new PropertyScope.Selection(false, List.of(), true)))
                .isEmpty();
    }

    // ------------------------------------------------------------------ isolation and files

    @Test
    void anotherOrganisationsTenantsAndPostingsNeverAppear() {
        UUID ours = fx.tenantId();
        Map<String, String> before = total(json(service.tenantOutstanding(filter(AS_OF), "it")));
        LeaseTestFixtures other = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        Renter stranger = other.createRenter("Other Org Debtor");
        UUID foreignLease = other.draftLease(other.unit(), stranger, CONTRACT, START, END, List.of(line("RENT", "9000")));
        other.generateGrid(foreignLease, 1, START);
        leasePosting.post(foreignLease);
        posting.post(new PostingRequest(JournalDocType.JV, D("2026-11-01"), "Old charge",
                new Dimensions(other.property().getId(), other.unit().getId(), foreignLease, stranger.getId(), null),
                JournalSourceType.MANUAL, null, null, List.of(PostingRequest.dr(AccountRole.RENT_RECEIVABLE,
                new BigDecimal("4321")), PostingRequest.cr(AccountRole.OTHER_INCOME, new BigDecimal("4321")))));

        TenantContextHolder.setTenantId(ours);
        assertThat(total(json(service.tenantOutstanding(filter(AS_OF), "it")))).isEqualTo(before);
        // The debit / credit read itself returns our tenants only, and theirs only to them.
        PropertyScope.Selection all = new PropertyScope.Selection(true, List.of(), false);
        assertThat(queries.debitCredit(ours, AS_OF, all)).doesNotContainKey(stranger.getId()).hasSize(2);
        assertThat(queries.debitCredit(other.tenantId(), AS_OF, all)).containsOnlyKeys(stranger.getId());
        for (AgeingView view : AgeingView.values()) {
            ReportGridDTO g = json(service.ageing(filter(AS_OF), new AgeingOptions(Basis.INVOICE, Buckets.MONTHLY, view), "it"));
            assertThat(texts(g)).noneMatch(s -> s.contains("Other Org") || s.contains("4321"));
            assertThat(total(g)).containsEntry("total", "7250.00");
        }

        TenantContextHolder.setTenantId(other.tenantId());
        List<Map<String, String>> theirs = rows(json(service.ageing(filter(AS_OF), INVOICE_MONTHLY_TENANT, "it")));
        assertThat(theirs).extracting(r -> r.get("tenant")).containsExactly("Other Org Debtor");
        // Their charge of 1 Nov 2026 and their cheque of 2 Oct 2026, never banked: both over a year old.
        assertThat(theirs.get(0)).containsEntry("netDue", "4321.00").containsEntry("pastDue", "9000.00")
                .containsEntry("m360plus", "13321.00");
        TenantContextHolder.setTenantId(ours);
    }

    @Test
    void theAgeingAndTheOutstandingExportInBothLanguages() throws IOException {
        for (String lang : List.of("en", "ar")) {
            for (AgeingOptions o : List.of(INVOICE_MONTHLY_TENANT, DUE_STANDARD_CONTRACT, INVOICE_STANDARD_CONTRACT)) {
                ReportSheet s = service.ageing(new ArFilter(AS_OF, null, true, lang), o, "it");
                for (ExportFormat f : ExportFormat.values()) {
                    assertThat(s.file(f, labels, 50_000, List.of())).as("%s %s %s", o, f, lang).isNotEmpty();
                }
            }
            ReportSheet t = service.tenantOutstanding(new ArFilter(AS_OF, null, false, lang), "it");
            for (ExportFormat f : ExportFormat.values()) {
                assertThat(t.file(f, labels, 50_000, List.of())).as("outstanding %s %s", f, lang).isNotEmpty();
            }
        }

        ReportSheet en = service.ageing(filter(AS_OF), INVOICE_MONTHLY_TENANT, "it");
        String csv = new String(en.file(ExportFormat.CSV, labels, 50_000, List.of("pastDue")), StandardCharsets.UTF_8);
        assertThat(csv).contains("0-30 days", "331-360 days", "Over 360 days", "Tenant Invoice")
                .doesNotContain("Instalments past due");
        List<String> enCells = xlsxHeaders(en);
        assertThat(enCells).containsSubsequence("Tenant", "0-30 days", "31-60 days", "Over 360 days", "Net due", "Total");
        assertThat(String.join("\n", enCells)).contains("Invoice date", "30-day buckets to 1 year", "By tenant");

        ReportSheet ar = service.ageing(new ArFilter(AS_OF, null, true, "ar"), INVOICE_MONTHLY_TENANT, "it");
        assertThat(xlsxHeaders(ar)).contains("0-30 يومًا", "أكثر من 360 يومًا");
        assertThat(String.join("\n", xlsxHeaders(ar))).contains("تاريخ الفاتورة", "حسب المستأجر");
        ReportSheet arStandard = service.ageing(new ArFilter(AS_OF, null, true, "ar"), INVOICE_STANDARD_CONTRACT, "it");
        assertThat(xlsxHeaders(arStandard)).contains("اليوم أو لاحقًا").doesNotContain("جاري");

        ReportSheet out = service.tenantOutstanding(filter(AS_OF), "it");
        String outCsv = new String(out.file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8);
        assertThat(outCsv).contains("Total debit", "Total credit", "14300.00", "9300.00");
        ReportSheet outAr = service.tenantOutstanding(new ArFilter(AS_OF, null, false, "ar"), "it");
        assertThat(xlsxHeaders(outAr)).contains("إجمالي المدين", "إجمالي الدائن");
    }

    // ------------------------------------------------------------------ helpers

    private void charge(Dimensions dims, String day, String amount) {
        posting.post(new PostingRequest(JournalDocType.JV, D(day), "Charge", dims, JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(AccountRole.RENT_RECEIVABLE, new BigDecimal(amount)),
                        PostingRequest.cr(AccountRole.OTHER_INCOME, new BigDecimal(amount)))));
    }

    private void receipt(Dimensions dims, String day, String amount) {
        posting.post(new PostingRequest(JournalDocType.RCP, D(day), "Payment", dims, JournalSourceType.MANUAL, null, null,
                List.of(PostingRequest.dr(AccountRole.BANK, new BigDecimal(amount)),
                        PostingRequest.cr(AccountRole.RENT_RECEIVABLE, new BigDecimal(amount)))));
    }

    /** A row's non-zero money cells, in column order. */
    private static Map<String, String> nonZero(Map<String, String> row) {
        Map<String, String> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            if (v != null && v.matches("-?\\d+\\.\\d{2}") && new BigDecimal(v).signum() != 0) {
                out.put(k, v);
            }
        });
        return out;
    }

    /** Every row's and the REPORT TOTAL's buckets add up to its total. */
    private static void assertBucketsAddUp(ReportGridDTO g, Buckets set) {
        List<Map<String, String>> lines = new ArrayList<>(rows(g));
        lines.add(total(g));
        for (Map<String, String> r : lines) {
            BigDecimal sum = BigDecimal.ZERO;
            for (String k : set.keys()) {
                sum = sum.add(new BigDecimal(r.get(k)));
            }
            assertThat(sum).as("buckets of %s", r).isEqualByComparingTo(new BigDecimal(r.get("total")));
        }
    }

    private List<String> xlsxHeaders(ReportSheet s) throws IOException {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(s.file(ExportFormat.XLSX, labels, 50_000, List.of())))) {
            List<String> out = new ArrayList<>();
            for (Row r : wb.getSheetAt(0)) {
                r.forEach(c -> {
                    if (c.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING) {
                        out.add(c.getStringCellValue());
                    }
                });
            }
            return out;
        }
    }

    /** A tenant's row; by contract, the row under the tenant's band. */
    private Map<String, String> row(ReportSheet s, String tenant) {
        ReportGridDTO g = json(s);
        if (g.columns().stream().anyMatch(c -> c.key().equals("tenant"))) {
            return rows(g).stream().filter(r -> tenant.equals(r.get("tenant"))).findFirst().orElseThrow();
        }
        boolean inBand = false;
        for (ReportGridDTO.Item i : g.items()) {
            if (i.type().equals("band")) {
                inBand = i.label().endsWith(": " + tenant);
            } else if (inBand && i.type().equals("row")) {
                return i.cells();
            }
        }
        throw new AssertionError("no row for " + tenant);
    }

    private static BigDecimal debitLessCredit(Map<String, String> row) {
        return new BigDecimal(row.get("totalDebit")).subtract(new BigDecimal(row.get("totalCredit")));
    }

    /** One building's trial balance of its two receivable roles. */
    private BigDecimal receivables(LocalDate asOf, UUID propertyId) {
        Set<UUID> accounts = new HashSet<>(jdbc.queryForList("""
                select account_id from property_account_mappings
                where tenant_id = ? and property_id = ? and role in ('RENT_RECEIVABLE', 'PDC_RECEIVABLE')""",
                UUID.class, fx.tenantId(), propertyId));
        assertThat(accounts).hasSize(2);
        return ledger.trialBalance(asOf, propertyId).stream().filter(r -> accounts.contains(r.accountId()))
                .map(TrialBalanceRowDTO::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal trialBalance(LocalDate asOf, String role) {
        Set<UUID> accounts = new HashSet<>(jdbc.queryForList("""
                select account_id from property_account_mappings where tenant_id = ? and role = ?
                union select account_id from tenant_default_account_mappings where tenant_id = ? and role = ?""",
                UUID.class, fx.tenantId(), role, fx.tenantId(), role));
        assertThat(accounts).as("accounts mapped to %s", role).isNotEmpty();
        return ledger.trialBalance(asOf, null).stream().filter(r -> accounts.contains(r.accountId()))
                .map(TrialBalanceRowDTO::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService);
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    private static ArFilter filter(LocalDate asOf) {
        return new ArFilter(asOf, null, false, "en");
    }

    private static ChequeRowInput pdc(int seq, String number, String chequeDate) {
        return new ChequeRowInput(null, seq, CONTRACT, number, D(chequeDate), "Emirates NBD", null, null,
                new BigDecimal("3000"), "Rent " + seq, ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING,
                LeaseTestFixtures.ACCOUNT);
    }
}
