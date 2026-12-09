package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.api.dto.cheque.ChequeActionRequest;
import com.datagami.rentaxis.api.dto.cheque.ChequeDTO;
import com.datagami.rentaxis.api.dto.cheque.ReplaceChequeRequest;
import com.datagami.rentaxis.api.dto.lease.ChequeRowInput;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.RowLockedException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.cheque.ChequeService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Renter;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The Tenant Ledger "by tenant" layout (client feedback of 27 Nov) on synthetic data.
 *
 * <p>Tenant A holds two contracts in two buildings. Contract 1 (unit 101): rent 12,000, a parking fee of 1,200 and
 * cooling charges of 2,400, paid by five cheques of 3,120: 000301 cleared, 000302 bounced and replaced by 000399,
 * 000303 deposited, 000304 registered, 000305 cancelled. Contract 2 (unit 201, another building): rent 6,000 in one
 * registered cheque. Everything is posted by the user "Accountant One".</p>
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class TenantStatementReportServiceIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = D("2026-09-16");
    static final LocalDate START = D("2026-10-02");
    static final LocalDate END = D("2027-10-01");
    static final LocalDate FROM = D("2026-09-01");
    static final LocalDate TO = D("2027-09-30");

    @Autowired TenantStatementReportService service;
    @Autowired TenantStatementQueries queries;
    @Autowired TenantLedgerQueries names;
    @Autowired ReportLabels labels;
    @Autowired ReportCaps caps;
    @Autowired Clock clock;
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
    @Autowired PlatformTransactionManager txManager;

    LeaseTestFixtures fx;
    Renter tenantA;
    UUID lease1;
    UUID lease2;
    Property building2;
    List<ChequeDTO> rows1;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, grid, leasePosting);
        User accountant = new User();
        accountant.setEmail("acc+" + UUID.randomUUID() + "@test");
        accountant.setName("Accountant One");
        accountant.setRole(UserRole.ACCOUNTANT);
        accountant.setStatus(UserStatus.ACTIVE);
        accountant.setPasswordHash("x");
        accountant.setTenantId(fx.tenantId());
        accountant = userRepo.save(accountant);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                accountant.getId().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_TENANT_ADMIN"))));

        tenantA = fx.createRenter("Tenant A");
        lease1 = fx.draftLease(fx.unit(), tenantA, CONTRACT, START, END,
                List.of(line("RENT", "12000"), line("PARKING_FEE", "1200"), line("COOLING", "2400")));
        grid.saveRows(lease1, List.of(
                pdc(1, "000301", "2026-10-02", "Rent - 1st"),
                pdc(2, "000302", "2026-12-02", "Rent - 2nd"),
                pdc(3, "000303", "2027-02-02", "Rent - 3rd"),
                pdc(4, "000304", "2027-04-02", "Rent - 4th"),
                pdc(5, "000305", "2027-06-02", "Rent - 5th")));
        leasePosting.post(lease1);
        rows1 = grid.list(lease1);
        ChequeDTO c1 = rows1.get(0), c2 = rows1.get(1), c3 = rows1.get(2), c5 = rows1.get(4);
        cheques.deposit(c1.id(), ChequeActionRequest.on(c1.chequeDate()));
        cheques.clear(c1.id(), ChequeActionRequest.on(c1.chequeDate()));
        cheques.deposit(c2.id(), ChequeActionRequest.on(c2.chequeDate()));
        cheques.bounce(c2.id(), new ChequeActionRequest(c2.chequeDate(), null, ChequeFailureReason.BOUNCE, null));
        ReplaceChequeRequest replacement = new ReplaceChequeRequest(List.of(new ChequeRowInput(null, null, D("2026-12-05"),
                "000399", D("2026-12-20"), "Emirates NBD", null, null, new BigDecimal("3120"), "Rent - 2nd (replacement)",
                ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT)), D("2026-12-05"), "replaced");
        // Posting starts the signed-contract job, which holds the contract's row for a moment; replace locks it NOWAIT.
        for (int attempt = 1; ; attempt++) {
            try {
                cheques.replace(c2.id(), replacement);
                break;
            } catch (RowLockedException e) {
                if (attempt == 20) throw e;
                sleep(250);
            }
        }
        cheques.deposit(c3.id(), ChequeActionRequest.on(c3.chequeDate()));
        cheques.cancel(c5.id(), ChequeActionRequest.on(D("2026-11-01")));

        building2 = fx.createProperty("TWR");
        Unit unit201 = fx.createUnit(building2, "201");
        lease2 = fx.draftLease(unit201, tenantA, CONTRACT, START, END, List.of(line("RENT", "6000")));
        fx.generateGrid(lease2, 1, START);
        leasePosting.post(lease2);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void oneTenantAcrossTwoBuildingsIsOneLedgerWithPostedThenPdcs() {
        ReportGridDTO g = json(filter(null, null));
        assertThat(bands(g)).containsExactly("PARTY|Tenant Name : Tenant A", "GROUP|Posted", "GROUP|List of PDCs - Receipts");
        List<Map<String, String>> posted = section(g, "Posted");
        List<Map<String, String>> pdcs = section(g, "List of PDCs - Receipts");

        // Both buildings' units on one ledger.
        assertThat(posted).extracting(r -> r.get("unit")).anyMatch(u -> u != null && u.startsWith("101 (GLA_"));
        assertThat(posted).extracting(r -> r.get("unit")).anyMatch(u -> u != null && u.startsWith("201 (TWR_"));

        // Uncleared cheques (registered or deposited) by maturity, not in the posted section.
        assertThat(pdcs).extracting(r -> r.get("chqNo")).containsSubsequence("000399", "000303", "000304");
        assertThat(pdcs).hasSize(4);
        assertThat(pdcs).allSatisfy(r -> {
            assertThat(r.get("credit")).isNotNull();
            assertThat(r.get("chequeDate")).isNotNull();
            assertThat(r.get("clearedDate")).isNull();
        });
        assertThat(posted).extracting(r -> r.get("chqNo")).doesNotContain("000303", "000304", "000399");

        // The cleared cheque is posted with its cleared date.
        Map<String, String> cleared = posted.stream().filter(r -> "000301".equals(r.get("chqNo"))).findFirst().orElseThrow();
        assertThat(cleared.get("clearedDate")).isEqualTo("2026-10-02");
        assertThat(cleared.get("credit")).isEqualTo("3120.00");

        // Sections' subtotals; the tenant's total = posted balance + PDCs = the receivable's GL balance.
        Map<String, String> pdcSub = subtotal(g, "Sub Total (PDCs)");
        assertThat(pdcSub).containsEntry("credit", "15360.00");
        BigDecimal postedClosing = new BigDecimal(subtotal(g, "Sub Total").get("balance"));
        BigDecimal total = new BigDecimal(subtotal(g, "Total (balance + PDCs)").get("balance"));
        assertThat(total).isEqualByComparingTo(postedClosing.subtract(new BigDecimal("15360")));
        assertThat(total).isEqualByComparingTo(glBalance(tenantA.getId()));
        assertThat(new BigDecimal(total(g).get("balance"))).isEqualByComparingTo(total);

        // Running balance: each posted row's balance is the previous one plus debit minus credit.
        BigDecimal running = BigDecimal.ZERO;
        for (Map<String, String> r : posted) {
            running = running.add(num(r.get("debit"))).subtract(num(r.get("credit")));
            assertThat(new BigDecimal(r.get("balance"))).isEqualByComparingTo(running);
        }
    }

    @Test
    void parkingAndCoolingShowTheirOwnNamesAndChequeEventsAreNarrated() {
        List<Map<String, String>> posted = section(json(filter(null, null)), "Posted");
        List<String> particulars = posted.stream().map(r -> r.get("particular")).toList();
        assertThat(particulars).contains("Parking Fee", "Cooling Charges");
        assertThat(particulars).noneMatch(p -> p != null && p.toLowerCase().contains("unearned"));

        assertThat(particulars).anyMatch(p -> p != null && p.endsWith("Cheque 000302 bounced"));
        assertThat(particulars).anyMatch(p -> p != null && p.endsWith("Cheque 000302 replaced by 000399"));
        assertThat(particulars.stream().filter(p -> p != null && p.endsWith("Cheque 000305 cancelled")).count())
                .as("the cancelled cheque's registration and its reversal").isEqualTo(2);
        assertThat(section(json(filter(null, null)), "List of PDCs - Receipts"))
                .anyMatch(r -> r.get("particular").endsWith("Replaces cheque 000302"));
    }

    @Test
    void everyRowSaysWhoPostedIt() {
        ReportGridDTO g = json(filter(null, null));
        assertThat(rows(g)).isNotEmpty().allSatisfy(r -> assertThat(r.get("postedBy")).isEqualTo("Accountant One"));
    }

    @Test
    void aChequeMovesToPostedWhenItClears() {
        ChequeDTO c3 = rows1.get(2);
        cheques.clear(c3.id(), ChequeActionRequest.on(c3.chequeDate()));

        ReportGridDTO now = json(filter(null, null));
        assertThat(section(now, "List of PDCs - Receipts")).extracting(r -> r.get("chqNo")).doesNotContain("000303").hasSize(3);
        Map<String, String> moved = section(now, "Posted").stream().filter(r -> "000303".equals(r.get("chqNo")))
                .findFirst().orElseThrow();
        assertThat(moved.get("clearedDate")).isEqualTo("2027-02-02");
        assertThat(new BigDecimal(subtotal(now, "Total (balance + PDCs)").get("balance")))
                .isEqualByComparingTo(glBalance(tenantA.getId()));

        // Seen on a day before it cleared, it was still a PDC.
        ReportGridDTO before = json(new TenantLedgerFilter(FROM, D("2027-01-31"), null, List.of(), null, null, false, false, "en"));
        assertThat(section(before, "List of PDCs - Receipts")).extracting(r -> r.get("chqNo")).contains("000303");
        assertThat(section(before, "Posted")).extracting(r -> r.get("chqNo")).doesNotContain("000303");
    }

    @Test
    void aContractFilterNarrowsToThatContract() {
        ReportGridDTO g = json(filter(null, lease2));
        assertThat(rows(g)).allSatisfy(r -> assertThat(r.get("unit")).startsWith("201 (TWR_"));
        assertThat(section(g, "List of PDCs - Receipts")).singleElement()
                .satisfies(r -> assertThat(r.get("credit")).isEqualTo("6000.00"));
    }

    @Test
    void aPropertyManagerSeesOnlyTheirBuildingsLines() {
        PropertyScope scope = mock(PropertyScope.class);
        when(scope.requireSelection(any())).thenReturn(new PropertyScope.Selection(false, List.of(fx.property().getId()), false));
        TenantStatementReportService scoped = new TenantStatementReportService(queries, names, scope, labels, caps, clock);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        ReportGridDTO g = tx.execute(s -> TenantStatementGrid.json(scoped.export(filter(null, null), ExportFormat.XLSX, "pm"), labels));

        assertThat(rows(g)).isNotEmpty().allSatisfy(r -> {
            String unit = r.get("unit");
            assertThat(unit == null || unit.startsWith("101 (GLA_")).as("unit %s", unit).isTrue();
        });
        assertThat(subtotal(g, "Sub Total (PDCs)")).containsEntry("credit", "9360.00");

        when(scope.requireSelection(any())).thenReturn(new PropertyScope.Selection(false, List.of(), true));
        ReportGridDTO none = tx.execute(s -> TenantStatementGrid.json(scoped.export(filter(null, null), ExportFormat.XLSX, "pm"), labels));
        assertThat(rows(none)).isEmpty();
    }

    @Test
    void smallPagesCarryTheBalancesAndAddUpToTheExport() {
        List<Map<String, String>> whole = rows(json(filter(null, null)));
        TenantStatementResult first = service.page(filter(null, null), 0, 4, "it");
        assertThat(first.pageCount()).isGreaterThan(2);
        List<Map<String, String>> paged = new ArrayList<>();
        for (int p = 0; p < first.pageCount(); p++) {
            paged.addAll(rows(TenantStatementGrid.json(service.page(filter(null, null), p, 4, "it"), labels)));
        }
        assertThat(paged).isEqualTo(whole);
    }

    @Test
    void filesCarryTheNewColumnsAndHonourHiddenOnes() {
        TenantStatementResult r = service.export(filter(null, null), ExportFormat.CSV, "it");
        String csv = new String(TenantStatementGrid.file(r, ExportFormat.CSV, labels, 50_000, List.of("postedBy")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertThat(csv).contains("Doc Date", "Doc No", "Particular", "Unit", "Cheque Date", "Cleared Date",
                "List of PDCs - Receipts");
        assertThat(csv).doesNotContain("Posted by", "Accountant One");
        byte[] xlsx = TenantStatementGrid.file(service.export(filter(null, null), ExportFormat.XLSX, "it"),
                ExportFormat.XLSX, labels, 50_000, List.of());
        assertThat(xlsx).isNotEmpty();
        byte[] pdf = TenantStatementGrid.file(service.export(filter(null, null), ExportFormat.PDF, "it"),
                ExportFormat.PDF, labels, 5_000, List.of());
        assertThat(pdf).isNotEmpty();
    }

    @Test
    void eachPeriodsPostedClosingIsTheNextPeriodsBroughtForward() {
        // 000301 (registered 16 Sep) clears 2 Oct; 000302 bounces 2 Dec and is replaced 5 Dec; 000305 is cancelled 1 Nov.
        for (String split : List.of("2026-10-01", "2026-10-03", "2026-11-02", "2026-12-01", "2026-12-03", "2026-12-06")) {
            LocalDate day = D(split);
            ReportGridDTO before = json(new TenantLedgerFilter(FROM, day.minusDays(1), null, List.of(), null, null, false, false, "en"));
            ReportGridDTO after = json(new TenantLedgerFilter(day, TO, null, List.of(), null, null, false, false, "en"));
            assertThat(new BigDecimal(opening(after)))
                    .as("brought forward on %s", split)
                    .isEqualByComparingTo(new BigDecimal(subtotal(before, "Sub Total").get("balance")));
        }
    }

    @Test
    void aChequeRegisteredBeforeTheWindowAndClearedInItIsPostedOnItsClearingDay() {
        ReportGridDTO oct = json(new TenantLedgerFilter(D("2026-10-01"), D("2026-10-31"), null, List.of(), null, null, false, false, "en"));
        Map<String, String> cleared = section(oct, "Posted").stream().filter(r -> "000301".equals(r.get("chqNo")))
                .findFirst().orElseThrow(() -> new AssertionError("000301 not posted in October"));
        assertThat(cleared.get("docDate")).isEqualTo("2026-10-02");
        assertThat(cleared.get("chequeDate")).isEqualTo("2026-10-02");
        assertThat(cleared.get("clearedDate")).isEqualTo("2026-10-02");
        assertThat(cleared.get("credit")).isEqualTo("3120.00");
        // Before it cleared, September listed it as a PDC and left it out of the posted balance.
        ReportGridDTO sep = json(new TenantLedgerFilter(FROM, D("2026-09-30"), null, List.of(), null, null, false, false, "en"));
        assertThat(section(sep, "List of PDCs - Receipts")).extracting(r -> r.get("chqNo")).contains("000301");
        assertThat(section(sep, "Posted")).extracting(r -> r.get("chqNo")).doesNotContain("000301");

        // A bounce inside the window: the registration and the return are both posted on the bounce day.
        ReportGridDTO dec = json(new TenantLedgerFilter(D("2026-12-01"), D("2026-12-31"), null, List.of(), null, null, false, false, "en"));
        List<Map<String, String>> bounced = section(dec, "Posted").stream().filter(r -> "000302".equals(r.get("chqNo"))).toList();
        assertThat(bounced).hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(r -> assertThat(r.get("docDate")).isEqualTo("2026-12-02"));
        assertThat(bounced).anyMatch(r -> "3120.00".equals(r.get("credit")))
                .anyMatch(r -> "3120.00".equals(r.get("debit")));

        // Posted rows run in date order.
        List<String> dates = section(json(filter(null, null)), "Posted").stream().map(r -> r.get("docDate")).toList();
        assertThat(dates).isSorted();
    }

    @Test
    void aLoweredChequeIsJudgedByTheRegistrationLiveOnTheReportDay() {
        ChequeDTO c4 = rows1.get(3);
        new TransactionTemplate(txManager).executeWithoutResult(s ->
                cheques.reduceUnpaidBySystem(c4.id(), new BigDecimal("1000"), D("2027-01-10"), "credit back"));

        // On 31 Dec the first registration (3,120) was live: a PDC, not a posted row.
        ReportGridDTO dec = json(new TenantLedgerFilter(FROM, D("2026-12-31"), null, List.of(), null, null, false, false, "en"));
        assertThat(section(dec, "List of PDCs - Receipts")).filteredOn(r -> "000304".equals(r.get("chqNo")))
                .singleElement().satisfies(r -> assertThat(r.get("credit")).isEqualTo("3120.00"));
        assertThat(section(dec, "Posted")).extracting(r -> r.get("chqNo")).doesNotContain("000304");

        // Now the new registration (2,120) is the PDC; the old one and its reversal are posted and net to nothing.
        ReportGridDTO now = json(filter(null, null));
        assertThat(section(now, "List of PDCs - Receipts")).filteredOn(r -> "000304".equals(r.get("chqNo")))
                .singleElement().satisfies(r -> assertThat(r.get("credit")).isEqualTo("2120.00"));
        List<Map<String, String>> old = section(now, "Posted").stream().filter(r -> "000304".equals(r.get("chqNo"))).toList();
        assertThat(old).hasSize(2);
        assertThat(new BigDecimal(subtotal(now, "Total (balance + PDCs)").get("balance")))
                .isEqualByComparingTo(glBalance(tenantA.getId()));
    }

    @Test
    void aPageEndingOnTheLastPostedRowLeavesThePdcListToTheNextPage() {
        TenantStatementResult whole = service.export(filter(null, null), ExportFormat.XLSX, "it");
        int posted = whole.tenants().get(0).postedCount();
        ReportGridDTO first = TenantStatementGrid.json(service.page(filter(null, null), 0, posted, "it"), labels);
        assertThat(bands(first)).containsExactly("PARTY|Tenant Name : Tenant A", "GROUP|Posted");
        assertThat(rows(first)).hasSize(posted);
        ReportGridDTO second = TenantStatementGrid.json(service.page(filter(null, null), 1, posted, "it"), labels);
        assertThat(bands(second)).containsExactly("PARTY|Tenant Name : Tenant A (continued)", "GROUP|List of PDCs - Receipts");
        assertThat(subtotal(second, "Sub Total (PDCs)")).containsEntry("credit", "15360.00");
    }

    @Test
    void anExcelFileLeavesHiddenColumnsOut() throws Exception {
        byte[] xlsx = TenantStatementGrid.file(service.export(filter(null, null), ExportFormat.XLSX, "it"),
                ExportFormat.XLSX, labels, 50_000, List.of("postedBy", "balance"));
        List<String> texts = new ArrayList<>();
        try (org.apache.poi.xssf.usermodel.XSSFWorkbook wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(
                new java.io.ByteArrayInputStream(xlsx))) {
            wb.getSheetAt(0).forEach(row -> row.forEach(cell -> {
                if (cell.getCellType() == org.apache.poi.ss.usermodel.CellType.STRING) texts.add(cell.getStringCellValue());
            }));
        }
        assertThat(texts).contains("Doc Date", "Unit", "Cleared Date", "List of PDCs - Receipts")
                .doesNotContain("Posted by", "Accountant One", "Balance", "Balance brought forward");
    }

    @Test
    void aLoweredThenClearedChequeLeavesOnItsReversalDayAndReturnsWhenItClears() {
        ChequeDTO c4 = rows1.get(3);
        new TransactionTemplate(txManager).executeWithoutResult(s ->
                cheques.reduceUnpaidBySystem(c4.id(), new BigDecimal("1000"), D("2027-01-10"), "credit back"));
        cheques.deposit(c4.id(), ChequeActionRequest.on(D("2027-04-02")));
        cheques.clear(c4.id(), ChequeActionRequest.on(D("2027-04-02")));

        LocalDate from = D("2026-12-01");
        ReportGridDTO g = json(new TenantLedgerFilter(from, TO, null, List.of(), null, null, false, false, "en"));
        List<Map<String, String>> c4Rows = section(g, "Posted").stream().filter(r -> "000304".equals(r.get("chqNo"))).toList();
        // The first registration (3,120) and its reversal on the lowering day; the new one (2,120) on its clearing day.
        assertThat(c4Rows).extracting(r -> r.get("docDate") + "|" + r.get("debit") + "|" + r.get("credit") + "|" + r.get("clearedDate"))
                .containsExactly("2027-01-10|null|3120.00|null", "2027-01-10|3120.00|null|null", "2027-04-02|null|2120.00|2027-04-02");
        assertThat(section(g, "List of PDCs - Receipts")).extracting(r -> r.get("chqNo")).doesNotContain("000304");
        assertBalanceOnEachDayIsThatDaysClosing(from, g);
    }

    @Test
    void aCancelledChequeRegisteredBeforeTheWindowIsPostedOnItsReversalDay() {
        // 000305: registered 16 Sep, cancelled 1 Nov.
        LocalDate from = D("2026-10-01");
        ReportGridDTO g = json(new TenantLedgerFilter(from, TO, null, List.of(), null, null, false, false, "en"));
        List<Map<String, String>> c5Rows = section(g, "Posted").stream().filter(r -> "000305".equals(r.get("chqNo"))).toList();
        assertThat(c5Rows).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("docDate")).isEqualTo("2026-11-01");
            assertThat(r.get("clearedDate")).isNull();
        });
        assertThat(section(g, "Posted")).allSatisfy(r -> assertThat(r.get("docDate")).isGreaterThanOrEqualTo(from.toString()));
        assertBalanceOnEachDayIsThatDaysClosing(from, g);
    }

    /**
     * The running balance on the last Posted row of each day equals the posted closing of the same report run to that
     * day: a row is never counted on a day its registration was not on the books.
     */
    private void assertBalanceOnEachDayIsThatDaysClosing(LocalDate from, ReportGridDTO g) {
        List<Map<String, String>> posted = section(g, "Posted");
        BigDecimal running = new BigDecimal(opening(g));
        Map<String, BigDecimal> lastOfDay = new java.util.LinkedHashMap<>();
        for (Map<String, String> r : posted) {
            running = running.add(num(r.get("debit"))).subtract(num(r.get("credit")));
            assertThat(new BigDecimal(r.get("balance"))).isEqualByComparingTo(running);
            lastOfDay.put(r.get("docDate"), running);
        }
        lastOfDay.forEach((day, balance) -> {
            ReportGridDTO upTo = json(new TenantLedgerFilter(from, D(day), null, List.of(), null, null, false, false, "en"));
            assertThat(new BigDecimal(subtotal(upTo, "Sub Total").get("balance")))
                    .as("posted balance on %s", day).isEqualByComparingTo(balance);
        });
    }

    // ------------------------------------------------------------------

    private BigDecimal glBalance(UUID renterId) {
        return jdbc.queryForObject("""
                select coalesce(sum(l.debit - l.credit), 0) from journal_lines l
                join accounts a on a.id = l.account_id
                where l.tenant_id = ? and l.renter_id = ? and a.account_sub_type = 'RECEIVABLE' and a.is_group = false""",
                BigDecimal.class, fx.tenantId(), renterId);
    }

    private ReportGridDTO json(TenantLedgerFilter f) {
        return TenantStatementGrid.json(service.export(f, ExportFormat.XLSX, "it"), labels);
    }

    private TenantLedgerFilter filter(UUID renterId, UUID leaseId) {
        return new TenantLedgerFilter(FROM, TO, null, List.of(), renterId, leaseId, false, false, "en");
    }

    private static ChequeRowInput pdc(int seq, String number, String chequeDate, String narration) {
        return new ChequeRowInput(null, seq, CONTRACT, number, D(chequeDate), "Emirates NBD", null, null,
                new BigDecimal("3120"), narration, ChequeMode.PDC).withMicr(LeaseTestFixtures.ROUTING, LeaseTestFixtures.ACCOUNT);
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

    static BigDecimal num(String s) {
        return s == null ? BigDecimal.ZERO : new BigDecimal(s);
    }

    static List<String> bands(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("band")).map(i -> i.band() + "|" + i.label()).toList();
    }

    static List<Map<String, String>> rows(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(ReportGridDTO.Item::cells).toList();
    }

    /** The rows under the GROUP band {@code label}, up to that section's subtotal. */
    static List<Map<String, String>> section(ReportGridDTO g, String label) {
        List<Map<String, String>> out = new ArrayList<>();
        boolean in = false;
        for (ReportGridDTO.Item i : g.items()) {
            if (i.type().equals("band")) {
                in = label.equals(i.label());
            } else if (i.type().equals("subtotal")) {
                in = false;
            } else if (in && i.type().equals("row")) {
                out.add(i.cells());
            }
        }
        return out;
    }

    static Map<String, String> subtotal(ReportGridDTO g, String label) {
        return g.items().stream().filter(i -> i.type().equals("subtotal") && label.equals(i.label()))
                .findFirst().orElseThrow(() -> new AssertionError("no subtotal " + label)).cells();
    }

    static String opening(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("opening")).findFirst().orElseThrow().cells().get("balance");
    }

    static Map<String, String> total(ReportGridDTO g) {
        return g.items().get(g.items().size() - 1).cells();
    }
}
