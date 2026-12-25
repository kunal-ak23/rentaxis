package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.ArFilter;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.BounceFilter;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The receivables reports on synthetic data.
 *
 * <p>Tenant A (building GLA, unit 101): a contract of 15,600 (rent, parking, cooling) paid by five cheques of 3,120:
 * 000301 cleared 2 Oct, 000302 bounced 2 Dec and not replaced, 000303–000305 still held. Tenant B (building TWR, unit
 * 201): rent 6,000 in one cheque, bounced 2 Oct and replaced by 000499 (dated 20 Oct, still held). So on 15 Jan 2027
 * Tenant A owes 3,120 (44 days late) and holds 9,360 of PDCs; Tenant B owes nothing on the ledger and holds 6,000, but
 * 000499 is past its date and never banked: an instalment past due (87 days), as on the Due list.</p>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class ReceivablesReportServiceIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = D("2026-09-16");
    static final LocalDate START = D("2026-10-02");
    static final LocalDate END = D("2027-10-01");
    static final LocalDate AS_OF = D("2027-01-15");

    @Autowired ReceivablesReportService service;
    @Autowired LedgerQueryService ledger;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired ChequeService cheques;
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
    Renter tenantA;
    Renter tenantB;
    UUID lease1;
    UUID lease2;
    Property towers;

    @BeforeEach
    void setUp() {
        fx = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        tenantA = fx.createRenter("Tenant A");
        lease1 = fx.draftLease(fx.unit(), tenantA, CONTRACT, START, END,
                List.of(line("RENT", "12000"), line("PARKING_FEE", "1200"), line("COOLING", "2400")));
        grid.saveRows(lease1, List.of(
                pdc(1, "000301", "2026-10-02"), pdc(2, "000302", "2026-12-02"), pdc(3, "000303", "2027-02-02"),
                pdc(4, "000304", "2027-04-02"), pdc(5, "000305", "2027-06-02")));
        leasePosting.post(lease1);
        List<ChequeDTO> rows1 = grid.list(lease1);
        ChequeDTO c1 = rows1.get(0), c2 = rows1.get(1);
        cheques.deposit(c1.id(), ChequeActionRequest.on(c1.chequeDate()));
        cheques.clear(c1.id(), ChequeActionRequest.on(c1.chequeDate()));
        cheques.deposit(c2.id(), ChequeActionRequest.on(c2.chequeDate()));
        cheques.bounce(c2.id(), new ChequeActionRequest(c2.chequeDate(), null, ChequeFailureReason.ACCOUNT_CLOSED, null));

        towers = fx.createProperty("TWR");
        Unit unit201 = fx.createUnit(towers, "201");
        tenantB = fx.createRenter("Tenant B");
        lease2 = fx.draftLease(unit201, tenantB, CONTRACT, START, END, List.of(line("RENT", "6000")));
        fx.generateGrid(lease2, 1, START);
        leasePosting.post(lease2);
        ChequeDTO b1 = grid.list(lease2).get(0);
        cheques.deposit(b1.id(), ChequeActionRequest.on(b1.chequeDate()));
        cheques.bounce(b1.id(), new ChequeActionRequest(b1.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        ReplaceChequeRequest replacement = new ReplaceChequeRequest(List.of(new ChequeRowInput(null, null, D("2026-10-05"),
                "000499", D("2026-10-20"), "Emirates NBD", null, null, new BigDecimal("6000"), "Rent (replacement)",
                ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT)), D("2026-10-05"), "replaced");
        // Posting starts the signed-contract job, which holds the contract's row for a moment; replace locks it NOWAIT.
        for (int attempt = 1; ; attempt++) {
            try {
                cheques.replace(b1.id(), replacement);
                break;
            } catch (RowLockedException e) {
                if (attempt == 20) throw e;
                sleep(250);
            }
        }
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ------------------------------------------------------------------ Tenant Outstanding

    @Test
    void tenantOutstandingShowsEachTenantsBalancePdcsAndNetDue() {
        ReportGridDTO g = json(service.tenantOutstanding(filter(AS_OF, null, false), "it"));
        List<Map<String, String>> rows = rows(g);
        assertThat(rows).extracting(r -> r.get("tenant")).containsExactly("Tenant A", "Tenant B");

        Map<String, String> a = rows.get(0);
        assertThat(a.get("netDue")).isEqualTo("3120.00");
        assertThat(a.get("pdcs")).isEqualTo("9360.00");
        assertThat(a.get("ledgerBalance")).isEqualTo("12480.00");
        assertThat(a.get("oldestOverdue")).isEqualTo("2026-12-02");
        assertThat(a.get("pastDue")).isEqualTo("0.00");
        assertThat(a.get("overdue")).isEqualTo("3120.00");
        assertThat(a.get("units")).startsWith("101 (GLA_");

        Map<String, String> b = rows.get(1);
        assertThat(b.get("netDue")).isEqualTo("0.00");
        assertThat(b.get("pdcs")).isEqualTo("6000.00");
        assertThat(b.get("pastDue")).isEqualTo("6000.00");
        assertThat(b.get("overdue")).isEqualTo("6000.00");
        assertThat(b.get("oldestOverdue")).isEqualTo("2026-10-20");
        assertThat(b.get("units")).startsWith("201 (TWR_");

        assertThat(total(g)).containsEntry("netDue", "3120.00").containsEntry("pdcs", "15360.00")
                .containsEntry("ledgerBalance", "18480.00").containsEntry("pastDue", "6000.00")
                .containsEntry("overdue", "9120.00");
    }

    /** Item 2's acceptance: the report's balances add up to the trial balance of the tenant receivable roles. */
    @Test
    void tenantOutstandingTiesToTheTrialBalanceOfTheReceivableRolesOnEveryDay() {
        for (String day : List.of("2026-09-15", "2026-09-30", "2026-10-03", "2026-12-01", "2026-12-02", "2027-01-15",
                "2027-12-31")) {
            LocalDate asOf = D(day);
            Map<String, String> t = total(json(service.tenantOutstanding(filter(asOf, null, false), "it")));
            BigDecimal rent = trialBalance(asOf, "RENT_RECEIVABLE");
            BigDecimal pdc = trialBalance(asOf, "PDC_RECEIVABLE");
            assertThat(new BigDecimal(t.get("netDue"))).as("net due on %s", day).isEqualByComparingTo(rent);
            assertThat(new BigDecimal(t.get("pdcs"))).as("PDCs on %s", day).isEqualByComparingTo(pdc);
            assertThat(new BigDecimal(t.get("ledgerBalance"))).as("ledger balance on %s", day)
                    .isEqualByComparingTo(rent.add(pdc));
        }
        // Not a vacuous tie: the receivable roles carry money on the report day.
        assertThat(trialBalance(AS_OF, "RENT_RECEIVABLE")).isEqualByComparingTo("3120.00");
        assertThat(trialBalance(AS_OF, "PDC_RECEIVABLE")).isEqualByComparingTo("15360.00");
    }

    @Test
    void onlyWithBalanceLeavesSettledTenantsOut() {
        // Tenant B owes nothing but still has a cheque in hand: a ledger balance, so it stays.
        assertThat(rows(json(service.tenantOutstanding(filter(AS_OF, null, true), "it"))))
                .extracting(r -> r.get("tenant")).containsExactly("Tenant A", "Tenant B");
        // Before any contract was posted nobody owes anything.
        assertThat(rows(json(service.tenantOutstanding(filter(D("2026-09-15"), null, true), "it")))).isEmpty();
    }

    @Test
    void aPropertyFilterKeepsThatBuildingOnly() {
        ReportGridDTO g = json(service.tenantOutstanding(filter(AS_OF, towers.getId(), false), "it"));
        assertThat(rows(g)).extracting(r -> r.get("tenant")).containsExactly("Tenant B");
        assertThat(total(g)).containsEntry("pdcs", "6000.00").containsEntry("netDue", "0.00");
    }

    /** Item 8: another organisation's tenants, contracts and buildings never show. */
    @Test
    void anotherOrganisationsDataNeverAppears() {
        UUID ours = fx.tenantId();
        LeaseTestFixtures other = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        Renter stranger = other.createRenter("Other Org Tenant");
        UUID foreignLease = other.draftLease(other.unit(), stranger, CONTRACT, START, END, List.of(line("RENT", "9000")));
        other.generateGrid(foreignLease, 1, START);
        leasePosting.post(foreignLease);
        ChequeDTO fc = grid.list(foreignLease).get(0);
        cheques.deposit(fc.id(), ChequeActionRequest.on(fc.chequeDate()));
        cheques.bounce(fc.id(), new ChequeActionRequest(fc.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        UUID foreignProperty = other.property().getId();

        TenantContextHolder.setTenantId(ours);
        ReportGridDTO outstanding = json(service.tenantOutstanding(filter(AS_OF, null, false), "it"));
        assertThat(rows(outstanding)).extracting(r -> r.get("tenant")).containsExactly("Tenant A", "Tenant B");
        assertThat(total(outstanding)).containsEntry("netDue", "3120.00").containsEntry("pdcs", "15360.00");
        assertThat(texts(json(service.ageing(filter(AS_OF, null, true), "it")))).noneMatch(s -> s.contains("Other Org"));
        assertThat(texts(json(service.unitReceivables(filter(AS_OF, null, true), "it"))))
                .noneMatch(s -> s.contains("Other Org") || s.contains(other.propertyName()));
        assertThat(texts(json(service.chequeBounces(new BounceFilter(D("2026-01-01"), D("2027-12-31"), null, "en"), "it"))))
                .noneMatch(s -> s.contains("Other Org"));
        // Naming the other organisation's building is "not found", never its data.
        assertThatThrownBy(() -> service.tenantOutstanding(filter(AS_OF, foreignProperty, false), "it"))
                .isInstanceOf(NotFoundException.class);

        // And the other organisation sees only its own tenant.
        TenantContextHolder.setTenantId(other.tenantId());
        assertThat(rows(json(service.tenantOutstanding(filter(AS_OF, null, false), "it"))))
                .extracting(r -> r.get("tenant")).containsExactly("Other Org Tenant");
        TenantContextHolder.setTenantId(ours);
    }

    // ------------------------------------------------------------------ AR Ageing

    @Test
    void ageingBucketsTheNetDueByContractAndTiesToTheOutstandingTotal() {
        ReportGridDTO g = json(service.ageing(filter(AS_OF, null, true), "it"));
        assertThat(bands(g)).containsExactly("PARTY|Tenant Name : Tenant A", "PARTY|Tenant Name : Tenant B");
        Map<String, String> row = rows(g).get(0);
        assertThat(row).containsEntry("current", "0.00").containsEntry("d1to30", "0.00")
                .containsEntry("d31to60", "3120.00").containsEntry("d61to90", "0.00").containsEntry("d90plus", "0.00")
                .containsEntry("netDue", "3120.00").containsEntry("pastDue", "0.00").containsEntry("total", "3120.00");
        assertThat(item(g, "row").refs()).containsEntry("leaseId", lease1.toString());
        // Tenant B: 000499 (20 Oct) never banked, 87 days past its date.
        assertThat(rows(g).get(1)).containsEntry("d61to90", "6000.00").containsEntry("netDue", "0.00")
                .containsEntry("pastDue", "6000.00").containsEntry("total", "6000.00");

        // By mid-March the bounce is 103 days late, and 000303 (2 Feb), never banked, is 41 days past its date.
        Map<String, String> march = rows(json(service.ageing(filter(D("2027-03-15"), null, true), "it"))).get(0);
        assertThat(march).containsEntry("d90plus", "3120.00").containsEntry("d31to60", "3120.00")
                .containsEntry("netDue", "3120.00").containsEntry("pastDue", "3120.00").containsEntry("total", "6240.00");

        for (String day : List.of("2026-12-15", "2027-01-15", "2027-03-15")) {
            Map<String, String> ageing = total(json(service.ageing(filter(D(day), null, true), "it")));
            Map<String, String> outstanding = total(json(service.tenantOutstanding(filter(D(day), null, false), "it")));
            assertThat(ageing.get("netDue")).as("ageing net due on %s", day).isEqualTo(outstanding.get("netDue"));
            assertThat(ageing.get("pastDue")).as("ageing past due on %s", day).isEqualTo(outstanding.get("pastDue"));
            assertThat(new BigDecimal(ageing.get("total"))).as("ageing total on %s", day)
                    .isEqualByComparingTo(new BigDecimal(outstanding.get("netDue")).add(new BigDecimal(outstanding.get("pastDue"))));
            BigDecimal buckets = BigDecimal.ZERO;
            for (String k : ReceivableAgeing.BUCKETS) {
                buckets = buckets.add(new BigDecimal(ageing.get(k)));
            }
            assertThat(buckets).as("buckets on %s", day).isEqualByComparingTo(new BigDecimal(ageing.get("total")));
            BigDecimal late = buckets.subtract(new BigDecimal(ageing.get("current")));
            assertThat(late).as("overdue on %s", day).isEqualByComparingTo(new BigDecimal(outstanding.get("overdue")));
        }
    }

    // ------------------------------------------------------------------ Unit-wise Receivables

    @Test
    void unitWiseReceivablesGroupByBuildingAndTie() {
        ReportGridDTO g = json(service.unitReceivables(filter(AS_OF, null, true), "it"));
        // Both buildings are named "Marina Heights <random>": their order is by name, whichever that is.
        List<String> bands = bands(g);
        assertThat(bands).hasSize(2);
        assertThat(bands).anyMatch(b -> b.contains(fx.propertyName())).anyMatch(b -> b.contains(towers.getNameEn()));

        Map<String, String> u101 = rows(g).stream().filter(r -> "101".equals(r.get("unit"))).findFirst().orElseThrow();
        assertThat(u101).containsEntry("tenant", "Tenant A").containsEntry("balance", "3120.00")
                .containsEntry("pastDue", "0.00").containsEntry("overdue", "3120.00").containsEntry("pdcs", "9360.00");
        Map<String, String> u201 = rows(g).stream().filter(r -> "201".equals(r.get("unit"))).findFirst().orElseThrow();
        assertThat(u201).containsEntry("tenant", "Tenant B").containsEntry("balance", "0.00")
                .containsEntry("pastDue", "6000.00").containsEntry("overdue", "6000.00").containsEntry("pdcs", "6000.00");

        Map<String, String> outstanding = total(json(service.tenantOutstanding(filter(AS_OF, null, false), "it")));
        assertThat(total(g)).containsEntry("balance", outstanding.get("netDue")).containsEntry("pdcs", outstanding.get("pdcs"))
                .containsEntry("pastDue", outstanding.get("pastDue")).containsEntry("overdue", outstanding.get("overdue"));
    }

    // ------------------------------------------------------------------ Cheque Bounce

    @Test
    void chequeBounceReportListsReturnedChequesInThePeriodWithTheirReplacements() {
        ReportGridDTO g = json(service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), null, "en"), "it"));
        List<Map<String, String>> rows = rows(g);
        assertThat(rows).extracting(r -> r.get("tenant")).containsExactly("Tenant A", "Tenant B");
        assertThat(rows.get(0)).containsEntry("chqNo", "000302").containsEntry("amount", "3120.00")
                .containsEntry("returnedOn", "2026-12-02").containsEntry("reason", "Account closed")
                .containsEntry("replaced", "No");
        assertThat(rows.get(0).get("replacement")).isNull();
        assertThat(rows.get(1)).containsEntry("amount", "6000.00").containsEntry("returnedOn", "2026-10-02")
                .containsEntry("replaced", "Yes");
        assertThat(rows.get(1).get("replacement")).startsWith("000499 · 20/10/2026");
        assertThat(total(g)).containsEntry("amount", "9120.00");

        assertThat(rows(json(service.chequeBounces(new BounceFilter(D("2026-11-01"), D("2026-12-31"), null, "en"), "it"))))
                .extracting(r -> r.get("chqNo")).containsExactly("000302");
        assertThat(rows(json(service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), towers.getId(), "en"), "it"))))
                .extracting(r -> r.get("tenant")).containsExactly("Tenant B");
    }

    /**
     * Client, 23 Dec 2026: the report says whether each return is still open, what it still owes, and the day the
     * paper came back from the bank (changeset 235). Tenant A's 000302 is owed in full; Tenant B's was replaced, so it
     * is settled and owes nothing. Open or settled is the Returned / replace queue's own figure.
     */
    @Test
    void chequeBounceReportShowsStatusOutstandingAndTheDayThePaperCameBack() {
        UUID b1 = jdbc.queryForObject("select id from cheques where lease_id = ? and status = 'REPLACED'", UUID.class,
                lease2);
        jdbc.update("update cheques set received_back_on = ? where id = ?", D("2026-10-06"), b1);

        ReportGridDTO g = json(service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), null, "en"), "it"));
        List<Map<String, String>> rows = rows(g);
        assertThat(rows.get(0)).containsEntry("chqNo", "000302").containsEntry("bounceStatus", "Open")
                .containsEntry("outstanding", "3120.00");
        assertThat(rows.get(0).get("receivedBack")).isNull();
        assertThat(rows.get(1)).containsEntry("bounceStatus", "Settled").containsEntry("outstanding", "0.00")
                .containsEntry("receivedBack", "2026-10-06");
        assertThat(total(g)).containsEntry("outstanding", "3120.00");
        assertThat(g.columns()).extracting(c -> c.key()).contains("bounceStatus", "outstanding", "receivedBack");

        ReportGridDTO ar = json(service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), null, "ar"), "it"));
        assertThat(rows(ar).get(0)).containsEntry("bounceStatus", "مفتوح");
        assertThat(rows(ar).get(1)).containsEntry("bounceStatus", "مسدد");
        String csv = new String(service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), null, "en"), "it")
                .file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8);
        assertThat(csv).contains("Status", "Outstanding", "Received back from bank", "Settled", "Open");
    }

    // ------------------------------------------------------------------ files and pages

    @Test
    void everyReportExportsToExcelCsvAndPdfInBothLanguages() {
        for (String lang : List.of("en", "ar")) {
            List<ReportSheet> sheets = List.of(
                    service.tenantOutstanding(new ArFilter(AS_OF, null, false, lang), "it"),
                    service.ageing(new ArFilter(AS_OF, null, true, lang), "it"),
                    service.unitReceivables(new ArFilter(AS_OF, null, true, lang), "it"),
                    service.chequeBounces(new BounceFilter(D("2026-10-01"), D("2026-12-31"), null, lang), "it"));
            for (ReportSheet s : sheets) {
                for (ExportFormat f : ExportFormat.values()) {
                    assertThat(s.file(f, labels, 50_000, List.of())).as("%s %s %s", s.key(), f, lang).isNotEmpty();
                }
            }
        }
        ReportSheet s = service.tenantOutstanding(filter(AS_OF, null, false), "it");
        String csv = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of("units")), StandardCharsets.UTF_8);
        assertThat(csv).contains("Ledger balance", "Uncleared PDCs", "Net due", "Tenant A")
                .doesNotContain("Units");
        assertThat(s.filename(ExportFormat.XLSX)).isEqualTo("tenant-outstanding-2027-01-15.xlsx");
    }

    @Test
    void smallPagesAddUpToTheWholeReport() {
        ReportSheet s = service.tenantOutstanding(filter(AS_OF, null, false), "it");
        ReportGridDTO first = s.json(labels, 0, 1);
        assertThat(first.page().pageCount()).isEqualTo(2);
        List<Map<String, String>> paged = new ArrayList<>(rows(first));
        paged.addAll(rows(s.json(labels, 1, 1)));
        assertThat(paged).isEqualTo(rows(json(s)));
        assertThat(total(first)).isEqualTo(total(json(s)));

        ReportSheet u = service.unitReceivables(filter(AS_OF, null, true), "it");
        List<Map<String, String>> unitPaged = new ArrayList<>(rows(u.json(labels, 0, 1)));
        unitPaged.addAll(rows(u.json(labels, 1, 1)));
        assertThat(unitPaged).isEqualTo(rows(json(u)));
    }

    // ------------------------------------------------------------------ helpers

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService);
    }

    /** Σ balance of the trial balance's rows whose account the organisation maps to {@code role}. */
    private BigDecimal trialBalance(LocalDate asOf, String role) {
        Set<UUID> accounts = new HashSet<>(jdbc.queryForList("""
                select account_id from property_account_mappings where tenant_id = ? and role = ?
                union select account_id from tenant_default_account_mappings where tenant_id = ? and role = ?""",
                UUID.class, fx.tenantId(), role, fx.tenantId(), role));
        assertThat(accounts).as("accounts mapped to %s", role).isNotEmpty();
        return ledger.trialBalance(asOf, null).stream().filter(r -> accounts.contains(r.accountId()))
                .map(TrialBalanceRowDTO::balance).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }

    private static ArFilter filter(LocalDate asOf, UUID propertyId, boolean onlyWithBalance) {
        return new ArFilter(asOf, propertyId, onlyWithBalance, "en");
    }

    private static ChequeRowInput pdc(int seq, String number, String chequeDate) {
        return new ChequeRowInput(null, seq, CONTRACT, number, D(chequeDate), "Emirates NBD", null, null,
                new BigDecimal("3120"), "Rent " + seq, ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static LocalDate D(String s) {
        return LocalDate.parse(s);
    }

    static List<String> bands(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("band")).map(i -> i.band() + "|" + i.label()).toList();
    }

    static List<Map<String, String>> rows(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(ReportGridDTO.Item::cells).toList();
    }

    static ReportGridDTO.Item item(ReportGridDTO g, String type) {
        return g.items().stream().filter(i -> i.type().equals(type)).findFirst().orElseThrow();
    }

    static Map<String, String> total(ReportGridDTO g) {
        ReportGridDTO.Item last = g.items().get(g.items().size() - 1);
        assertThat(last.type()).isEqualTo("total");
        return last.cells();
    }

    /** Every label and cell text of the grid. */
    static List<String> texts(ReportGridDTO g) {
        List<String> out = new ArrayList<>();
        for (ReportGridDTO.Item i : g.items()) {
            if (i.label() != null) out.add(i.label());
            out.addAll(i.cells().values());
        }
        return out;
    }
}
