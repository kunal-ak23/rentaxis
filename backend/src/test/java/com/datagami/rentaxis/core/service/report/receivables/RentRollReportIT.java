package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.lease.TerminateLeaseRequest;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.lease.LeaseTerminationService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.RentRollReportService.Filter;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LaterBusinessDayConfig;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.XlsxText;
import org.apache.poi.xssf.usermodel.XSSFSheet;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportIT.rows;
import static com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportIT.texts;
import static com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportIT.total;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Rent Roll on synthetic data. Building M (the fixture's) with tower T1:
 * <ul>
 *   <li>unit 101 (T1, 2 BHK): Tenant A, 2 Oct 2026 – 1 Oct 2027, rent 12,000, deposit 1,000; renewed 2 Oct 2027 –
 *       1 Oct 2028 with the deposit carried forward;</li>
 *   <li>unit 102 (T1): Tenant B, a six-month contract (1 Jan – 30 Jun 2027, 181 days), rent 30,000, deposit
 *       5,000;</li>
 *   <li>unit 103: Tenant C, 2 Oct 2026 – 1 Oct 2027, terminated on 15 Feb 2027;</li>
 *   <li>unit 104: a draft only.</li>
 * </ul>
 * Building TWR: unit 201, Tenant D, 2 Oct 2026 – 1 Oct 2027, rent 8,000. A second organisation never shows.
 */
@Import(LaterBusinessDayConfig.class)
@SpringBootTest
class RentRollReportIT extends AbstractPostgresIT {

    static final LocalDate CONTRACT = LocalDate.parse("2026-09-16");
    static final LocalDate START = LocalDate.parse("2026-10-02");
    static final LocalDate END = LocalDate.parse("2027-10-01");
    static final LocalDate MARCH = LocalDate.parse("2027-03-01");

    @Autowired RentRollReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired LeaseRenewalService renewal;
    @Autowired LeaseTerminationService termination;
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
    Property twr;
    UUID tower;
    UUID leaseA;
    UUID renewalA;
    UUID leaseB;
    String building;

    @BeforeEach
    void setUp() {
        fx = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        // Named so the fixture's building sorts before TWR.
        building = "A Building " + UUID.randomUUID().toString().substring(0, 6);
        jdbc.update("update properties set name_en = ? where id = ?", building, fx.property().getId());
        tower = UUID.randomUUID();
        jdbc.update("insert into buildings (id, tenant_id, property_id, name_en, name_ar) values (?, ?, ?, 'T1', 'برج 1')",
                tower, fx.tenantId(), fx.property().getId());

        Unit u101 = placed(fx.unit(), tower, "BHK2");
        leaseA = fx.postedLease(u101, fx.createRenter("Tenant A"), CONTRACT, START, END,
                List.of(line("RENT", "12000"), line("SECURITY_DEPOSIT", "1000")), 4, null).lease().getId();
        renewalA = renewal.renew(leaseA, new RenewLeaseRequest(LocalDate.parse("2027-09-01"),
                LocalDate.parse("2027-10-02"), LocalDate.parse("2028-10-01"), null, true)).getId();
        fx.generateGrid(renewalA, 4, LocalDate.parse("2027-10-02"));
        leasePosting.post(renewalA);

        Unit u102 = unitIn(fx.property(), "102", tower, "STUDIO");
        leaseB = fx.postedLease(u102, fx.createRenter("Tenant B"), LocalDate.parse("2026-12-15"),
                LocalDate.parse("2027-01-01"), LocalDate.parse("2027-06-30"),
                List.of(line("RENT", "30000"), line("SECURITY_DEPOSIT", "5000")), 2, null).lease().getId();

        Unit u103 = unitIn(fx.property(), "103", null, "BHK1");
        UUID leaseC = fx.postedLease(u103, fx.createRenter("Tenant C"), CONTRACT, START, END,
                List.of(line("RENT", "6000")), 2, null).lease().getId();
        termination.terminate(leaseC, new TerminateLeaseRequest(LocalDate.parse("2027-02-15"), null, null, "Leaving"),
                null);

        Unit u104 = unitIn(fx.property(), "104", null, "BHK1");
        fx.draftLease(u104, fx.createRenter("Tenant Draft"), CONTRACT, START, END, List.of(line("RENT", "7000")));

        twr = fx.createProperty("TWR");
        jdbc.update("update properties set name_en = ? where id = ?", "B Tower " + UUID.randomUUID(), twr.getId());
        fx.postedLease(unitIn(twr, "201", null, "OFFICE"), fx.createRenter("Tenant D"), CONTRACT, START, END,
                List.of(line("RENT", "8000")), 2, null);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void oneRowPerOccupiedUnitWithItsContractRentDepositAndATotal() {
        ReportGridDTO g = json(service.rentRoll(new Filter(MARCH, null, null, false, "en"), "it"));
        assertThat(g.columns()).extracting(ReportGridDTO.Column::key).containsExactly("building", "tower", "unit",
                "unitType", "tenant", "contractNo", "startDate", "endDate", "annualRent", "contractAmount", "depositHeld",
                "tenantSince");
        List<Map<String, String>> rows = rows(g);
        // 103 was terminated on 15 Feb and 104 has only a draft: neither is occupied on 1 Mar.
        assertThat(rows).extracting(r -> r.get("tenant")).containsExactly("Tenant A", "Tenant B", "Tenant D");

        Map<String, String> a = rows.get(0);
        assertThat(a).containsEntry("tower", "T1").containsEntry("unit", "101").containsEntry("unitType", "2 BHK")
                .containsEntry("startDate", "2026-10-02").containsEntry("endDate", "2027-10-01")
                .containsEntry("annualRent", "12000.00").containsEntry("contractAmount", "12000.00")
                .containsEntry("depositHeld", "1000.00").containsEntry("tenantSince", "2026-10-02");
        assertThat(a.get("building")).isEqualTo(building);
        // A six-month contract's rent over a year: 30,000 / 181 days x 365.
        assertThat(rows.get(1)).containsEntry("annualRent", "60497.24").containsEntry("contractAmount", "30000.00")
                .containsEntry("depositHeld", "5000.00");
        assertThat(rows.get(2)).containsEntry("unit", "201").containsEntry("depositHeld", "0.00");

        assertThat(total(g)).containsEntry("annualRent", "80497.24").containsEntry("contractAmount", "50000.00")
                .containsEntry("depositHeld", "6000.00");
        assertThat(g.items().stream().filter(i -> i.type().equals("row")).map(i -> i.refs().get("leaseId")))
                .contains(leaseA.toString(), leaseB.toString());
    }

    /**
     * Across a renewal the row is the contract running on the day, the tenant's first start stays the first
     * contract's and the deposit carried forward is held on the renewal. A contract terminated on 15 Feb still holds
     * its unit that day.
     */
    @Test
    void theContractOnTheDayTenantSinceAcrossRenewalsAndTheTerminationDay() {
        List<Map<String, String>> nov = rows(json(service.rentRoll(
                new Filter(LocalDate.parse("2027-11-01"), fx.property().getId(), null, false, "en"), "it")));
        // On 1 Nov 2027: 101's renewal runs; 102's six months are over; 103 terminated.
        assertThat(nov).hasSize(1);
        assertThat(nov.get(0)).containsEntry("tenant", "Tenant A").containsEntry("startDate", "2027-10-02")
                .containsEntry("tenantSince", "2026-10-02").containsEntry("depositHeld", "1000.00");

        List<Map<String, String>> feb = rows(json(service.rentRoll(
                new Filter(LocalDate.parse("2027-02-15"), fx.property().getId(), null, false, "en"), "it")));
        // The termination day is still occupied. 103 has no tower, so it sorts ahead of T1's units.
        assertThat(feb).extracting(r -> r.get("tenant")).containsExactly("Tenant C", "Tenant A", "Tenant B");
        List<Map<String, String>> before = rows(json(service.rentRoll(
                new Filter(LocalDate.parse("2026-10-01"), null, null, false, "en"), "it")));
        assertThat(before).isEmpty();
    }

    /**
     * The renewal's contract date (1 Sep 2027) comes before the old contract's end (1 Oct 2027), and the deposit is
     * carried forward on the contract date. In between, the old contract still holds the unit and its renewal chain
     * still holds the deposit.
     */
    @Test
    void aDepositCarriedToTheRenewalIsStillHeldBeforeTheOldContractEnds() {
        List<Map<String, String>> sep = rows(json(service.rentRoll(
                new Filter(LocalDate.parse("2027-09-15"), fx.property().getId(), tower, false, "en"), "it")));
        assertThat(sep).extracting(r -> r.get("unit")).containsExactly("101");
        assertThat(sep.get(0)).containsEntry("tenant", "Tenant A").containsEntry("startDate", "2026-10-02")
                .containsEntry("depositHeld", "1000.00");
        // Before the carry-forward the deposit sits on the old contract; the total is the same.
        List<Map<String, String>> aug = rows(json(service.rentRoll(
                new Filter(LocalDate.parse("2027-08-31"), fx.property().getId(), tower, false, "en"), "it")));
        assertThat(aug.get(0)).containsEntry("depositHeld", "1000.00");
    }

    /**
     * A contract on hold (holdover) keeps its unit past its end date, as {@code LeaseRepository.coveringOn} and the
     * dashboard count it. A terminated contract with no termination date occupies nothing.
     */
    @Test
    void aHoldoverOccupiesItsUnitAndATerminatedContractWithNoDateDoesNot() {
        Filter july = new Filter(LocalDate.parse("2027-07-15"), fx.property().getId(), tower, true, "en");
        assertThat(rows(json(service.rentRoll(july, "it")))).filteredOn(r -> "102".equals(r.get("unit")))
                .extracting(r -> r.get("tenant")).containsExactly("Vacant");

        jdbc.update("update leases set status = 'ON_HOLD' where id = ?", leaseB);
        assertThat(rows(json(service.rentRoll(july, "it")))).filteredOn(r -> "102".equals(r.get("unit")))
                .singleElement().satisfies(r -> assertThat(r).containsEntry("tenant", "Tenant B")
                        .containsEntry("endDate", "2027-06-30").containsEntry("depositHeld", "5000.00"));

        jdbc.update("update leases set status = 'TERMINATED', terminated_on = null where id = ?", leaseB);
        assertThat(rows(json(service.rentRoll(new Filter(MARCH, fx.property().getId(), tower, true, "en"), "it"))))
                .filteredOn(r -> "102".equals(r.get("unit"))).extracting(r -> r.get("tenant"))
                .containsExactly("Vacant");
    }

    @Test
    void vacantUnitsComeLastWithBlanksAndTheFiltersNarrow() {
        List<Map<String, String>> all = rows(json(service.rentRoll(new Filter(MARCH, null, null, true, "en"), "it")));
        assertThat(all).extracting(r -> r.get("unit")).containsExactly("101", "102", "201", "103", "104");
        Map<String, String> vacant = all.get(3);
        assertThat(vacant).containsEntry("tenant", "Vacant");
        assertThat(vacant.get("contractNo")).isNullOrEmpty();
        assertThat(vacant.get("annualRent")).isNullOrEmpty();

        assertThat(rows(json(service.rentRoll(new Filter(MARCH, fx.property().getId(), tower, true, "en"), "it"))))
                .extracting(r -> r.get("unit")).containsExactly("101", "102");
        assertThat(rows(json(service.rentRoll(new Filter(MARCH, twr.getId(), null, false, "en"), "it"))))
                .extracting(r -> r.get("unit")).containsExactly("201");
        // A tower of another building is a 404, not an empty report.
        assertThatThrownBy(() -> service.rentRoll(new Filter(MARCH, twr.getId(), tower, false, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void anotherOrganisationsUnitsNeverAppear() {
        UUID ours = fx.tenantId();
        LeaseTestFixtures other = fixtures().bootstrap().withLeaseServices(leaseService, grid, leasePosting);
        other.postedLease(other.unit(), other.createRenter("Other Org Tenant"), CONTRACT, START, END,
                List.of(line("RENT", "9000")), 2, null);
        UUID foreignProperty = other.property().getId();
        UUID foreignTower = UUID.randomUUID();
        jdbc.update("insert into buildings (id, tenant_id, property_id, name_en) values (?, ?, ?, 'Other T')",
                foreignTower, other.tenantId(), foreignProperty);

        TenantContextHolder.setTenantId(ours);
        ReportGridDTO g = json(service.rentRoll(new Filter(MARCH, null, null, true, "en"), "it"));
        assertThat(texts(g)).noneMatch(s -> s.contains("Other Org") || s.contains(other.propertyName()));
        assertThat(rows(g)).hasSize(5);
        assertThatThrownBy(() -> service.rentRoll(new Filter(MARCH, foreignProperty, null, false, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.rentRoll(new Filter(MARCH, null, foreignTower, false, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void excelPdfAndCsvInEnglishAndArabic() throws IOException {
        for (String lang : List.of("en", "ar")) {
            ReportSheet s = service.rentRoll(new Filter(MARCH, null, null, true, lang), "it");
            for (ExportFormat f : ExportFormat.values()) {
                assertThat(s.file(f, labels, 50_000, List.of())).as("%s %s", f, lang).isNotEmpty();
            }
            XSSFSheet sheet = new XSSFWorkbook(new ByteArrayInputStream(
                    s.file(ExportFormat.XLSX, labels, 50_000, List.of()))).getSheetAt(0);
            assertThat(sheet.isRightToLeft()).isEqualTo("ar".equals(lang));
            String csv = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of("depositHeld")),
                    StandardCharsets.UTF_8);
            assertThat(XlsxText.of(s.file(ExportFormat.XLSX, labels, 50_000, List.of())))
                    .contains("ar".equals(lang) ? "سجل الإيجارات" : "Rent Roll");
            assertThat(csv).contains("Tenant A", "60497.24")
                    .contains("ar".equals(lang) ? "شاغرة" : "Vacant")
                    .doesNotContain("ar".equals(lang) ? "التأمين المحتفظ به" : "Deposit held");
            assertThat(s.filename(ExportFormat.PDF)).isEqualTo("rent-roll-2027-03-01" + ("ar".equals(lang) ? "-ar" : "")
                    + ".pdf");
        }
    }

    @Test
    void annualRentIsTheRentOverOneYear() {
        assertThat(RentRollReportService.annual(new BigDecimal("12000"), 365)).isEqualByComparingTo("12000");
        assertThat(RentRollReportService.annual(new BigDecimal("12000"), 366)).isEqualByComparingTo("12000");
        assertThat(RentRollReportService.annual(new BigDecimal("12000"), null)).isEqualByComparingTo("12000");
        assertThat(RentRollReportService.annual(new BigDecimal("24000"), 730)).isEqualByComparingTo("12000");
        assertThat(RentRollReportService.annual(new BigDecimal("30000"), 181)).isEqualByComparingTo("60497.24");
    }

    // ------------------------------------------------------------------

    private Unit unitIn(Property p, String number, UUID towerId, String type) {
        return placed(fx.createUnit(p, number), towerId, type);
    }

    private Unit placed(Unit u, UUID towerId, String type) {
        jdbc.update("update units set building_id = ?, type = ? where id = ?", towerId, type, u.getId());
        return unitRepo.findById(u.getId()).orElseThrow();
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService);
    }

    private ReportGridDTO json(ReportSheet s) {
        return s.json(labels, 0, 10_000);
    }
}
