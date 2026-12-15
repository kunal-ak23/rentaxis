package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.lease.RenewLeaseRequest;
import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.lease.LeaseRenewalService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.NonRenewalReportService.Filter;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.XlsxText;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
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
 * The Non-renewal report on synthetic data, February–March 2027.
 * <ul>
 *   <li>Building A (the fixture's), tower T1: unit 101 marked "not renewing", ends 28 Feb 2027, rent 12,000; unit
 *       102 under notice, ends 15 Feb 2027, rent 24,000.</li>
 *   <li>Building A, no tower: 103 the renter answered "Move out", ends 31 Mar 2027, rent 6,000; 104 marked but a
 *       renewal is drafted, ends 20 Feb 2027; 105 no signal, ends 10 Feb 2027.</li>
 *   <li>Building B: 201 marked, ends 10 Mar 2027, rent 8,000.</li>
 * </ul>
 * A second organisation's marked contract ends 28 Feb 2027 and never shows.
 */
@SpringBootTest
class NonRenewalReportIT extends AbstractPostgresIT {

    static final YearMonth FEB = YearMonth.of(2027, 2);
    static final YearMonth MAR = YearMonth.of(2027, 3);

    @Autowired NonRenewalReportService service;
    @Autowired ReportLabels labels;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService grid;
    @Autowired LeasePostingService leasePosting;
    @Autowired LeaseRenewalService renewal;
    @Autowired AccountService accountService;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired JdbcTemplate jdbc;

    LeaseTestFixtures fx;
    Property b;
    UUID tower;
    UUID lease101;
    UUID lease104;
    String buildingA;
    String buildingB;
    UUID foreignProperty;
    UUID foreignLease;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures other = fixtures();
        foreignLease = posted(other, other.unit(), "Other Org Tenant", LocalDate.parse("2027-02-28"), "9000");
        jdbc.update("update leases set not_renewing_at = now() where id = ?", foreignLease);
        foreignProperty = other.property().getId();
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();

        fx = fixtures();
        buildingA = "A Building " + UUID.randomUUID().toString().substring(0, 6);
        jdbc.update("update properties set name_en = ?, name_ar = ? where id = ?", buildingA, "المبنى أ", fx.property().getId());
        tower = UUID.randomUUID();
        jdbc.update("insert into buildings (id, tenant_id, property_id, name_en, name_ar) values (?, ?, ?, 'T1', 'برج 1')",
                tower, fx.tenantId(), fx.property().getId());
        jdbc.update("update units set building_id = ? where id = ?", tower, fx.unit().getId());

        lease101 = posted(fx, fx.unit(), "Test Tenant 101", LocalDate.parse("2027-02-28"), "12000");
        jdbc.update("update leases set not_renewing_at = now() where id = ?", lease101);
        Unit u102 = fx.createUnit(fx.property(), "102");
        jdbc.update("update units set building_id = ? where id = ?", tower, u102.getId());
        UUID lease102 = posted(fx, unitRepo.findById(u102.getId()).orElseThrow(), "Test Tenant 102",
                LocalDate.parse("2027-02-15"), "24000");
        jdbc.update("update leases set status = 'NOTICE_GIVEN', notice_date = '2026-12-01' where id = ?", lease102);
        UUID lease103 = posted(fx, fx.createUnit(fx.property(), "103"), "Test Tenant 103", LocalDate.parse("2027-03-31"), "6000");
        jdbc.update("""
                insert into renewal_opportunities (id, tenant_id, lease_id, stage, intent, intent_captured_at, opened_at)
                values (?, ?, ?, 'INTENT_CAPTURED', 'MOVE_OUT', now(), now())""", UUID.randomUUID(), fx.tenantId(), lease103);
        lease104 = posted(fx, fx.createUnit(fx.property(), "104"), "Test Tenant 104", LocalDate.parse("2027-02-20"), "7000");
        renewal.renew(lease104, new RenewLeaseRequest(LocalDate.parse("2027-01-15"), LocalDate.parse("2027-02-21"),
                LocalDate.parse("2028-02-20"), null, false));
        jdbc.update("update leases set not_renewing_at = now() where id = ?", lease104);
        posted(fx, fx.createUnit(fx.property(), "105"), "Test Tenant 105", LocalDate.parse("2027-02-10"), "5000");

        b = fx.createProperty("TWB");
        buildingB = "B Building " + UUID.randomUUID().toString().substring(0, 6);
        jdbc.update("update properties set name_en = ? where id = ?", buildingB, b.getId());
        UUID lease201 = posted(fx, fx.createUnit(b, "201"), "Test Tenant 201", LocalDate.parse("2027-03-10"), "8000");
        jdbc.update("update leases set not_renewing_at = now() where id = ?", lease201);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    /** Building, then month, then the rows by end date; a Sub Total of count and annual rent for each. */
    @Test
    void groupedByBuildingThenMonthWithCountAndRentSubtotals() {
        ReportGridDTO g = json(new Filter(FEB, MAR, null, null, "en"));
        assertThat(g.columns()).extracting(ReportGridDTO.Column::key)
                .containsExactly("unit", "tower", "tenant", "contractNo", "endDate", "annualRent", "reason", "units");
        // The date printed is the day the contract leaves, so it is labelled so.
        assertThat(g.columns()).filteredOn(c -> c.key().equals("endDate")).extracting(ReportGridDTO.Column::label)
                .containsExactly("Leaves on");
        List<String> shape = g.items().stream()
                .map(i -> i.type() + ":" + i.level() + ":" + (i.label() != null ? i.label() : i.cells().get("unit")))
                .toList();
        assertThat(shape).containsExactly(
                "band:1:" + buildingA,
                "band:2:February 2027", "row:2:102", "row:2:101", "subtotal:2:Total February 2027",
                "band:2:March 2027", "row:2:103", "subtotal:2:Total March 2027",
                "subtotal:1:Total " + buildingA,
                "band:1:" + buildingB,
                "band:2:March 2027", "row:2:201", "subtotal:2:Total March 2027",
                "subtotal:1:Total " + buildingB,
                "total:0:REPORT TOTAL");

        List<Map<String, String>> subtotals = g.items().stream().filter(i -> i.type().equals("subtotal"))
                .map(ReportGridDTO.Item::cells).toList();
        assertThat(subtotals.get(0)).containsEntry("units", "2").containsEntry("annualRent", "36000.00");
        assertThat(subtotals.get(1)).containsEntry("units", "1").containsEntry("annualRent", "6000.00");
        assertThat(subtotals.get(2)).containsEntry("units", "3").containsEntry("annualRent", "42000.00");
        assertThat(subtotals.get(4)).containsEntry("units", "1").containsEntry("annualRent", "8000.00");
        assertThat(total(g)).containsEntry("units", "4").containsEntry("annualRent", "50000.00");

        Map<String, String> r101 = rows(g).get(1);
        assertThat(r101).containsEntry("tenant", "Test Tenant 101").containsEntry("tower", "T1")
                .containsEntry("endDate", "2027-02-28").containsEntry("annualRent", "12000.00")
                .containsEntry("reason", "Marked not renewing");
        assertThat(r101.get("contractNo")).isNotBlank();
        assertThat(rows(g).get(0)).containsEntry("reason", "Notice to vacate");
        assertThat(rows(g).get(2)).containsEntry("reason", "Tenant chose to move out");
        assertThat(g.items().stream().filter(i -> i.type().equals("row")).map(i -> i.refs().get("leaseId")))
                .contains(lease101.toString()).doesNotContain(lease104.toString());
        assertThat(g.page().totalGroups()).isEqualTo(2);
        assertThat(g.page().totalRows()).isEqualTo(4);
    }

    /** A renewal drafted keeps 104 off; no signal keeps 105 off; the months picked bound the end date. */
    @Test
    void theRuleAndTheMonthRange() {
        assertThat(rows(json(new Filter(FEB, FEB, null, null, "en")))).extracting(r -> r.get("unit"))
                .containsExactly("102", "101");
        assertThat(rows(json(new Filter(MAR, MAR, null, null, "en")))).extracting(r -> r.get("unit"))
                .containsExactly("103", "201");
        assertThat(rows(json(new Filter(YearMonth.of(2027, 4), YearMonth.of(2027, 9), null, null, "en")))).isEmpty();
        assertThat(texts(json(new Filter(FEB, MAR, null, null, "en")))).noneMatch(s -> s.contains("Test Tenant 104")
                || s.contains("Test Tenant 105"));

        assertThatThrownBy(() -> service.nonRenewal(new Filter(MAR, FEB, null, null, "en"), "it"))
                .isInstanceOf(BusinessRuleViolationException.class);
        assertThatThrownBy(() -> service.nonRenewal(new Filter(FEB, FEB.plusMonths(24), null, null, "en"), "it"))
                .isInstanceOf(BusinessRuleViolationException.class);
        // The default: this month and the five after it.
        YearMonth now = YearMonth.now(ZoneId.of("Asia/Dubai"));
        NonRenewalReportService.Sheet d = service.nonRenewal(new Filter(null, null, null, null, "en"), "it");
        assertThat(d.meta().from()).isEqualTo(now.atDay(1));
        assertThat(d.meta().to()).isEqualTo(now.plusMonths(5).atEndOfMonth());
    }

    /**
     * A past month is complete: an expiry closed since still shows, a termination does not. A contract under notice
     * falls in the month its renter leaves (the intended move-out date), not the month the contract would have ended;
     * a move-out given as after the end leaves on the end date, so it cannot carry the contract out of its month.
     */
    @Test
    void pastMonthsKeepClosedExpiriesAndANoticeFallsInItsMoveOutMonth() {
        YearMonth nov = YearMonth.of(2026, 11);
        UUID closed = posted(fx, fx.createUnit(b, "202"), "Test Tenant 202", LocalDate.parse("2026-11-20"), "9000");
        jdbc.update("update leases set status = 'CLOSED', not_renewing_at = now() where id = ?", closed);
        UUID terminated = posted(fx, fx.createUnit(b, "203"), "Test Tenant 203", LocalDate.parse("2026-11-25"), "9000");
        jdbc.update("update leases set status = 'CLOSED', terminated_on = '2026-10-31', not_renewing_at = now() where id = ?",
                terminated);
        UUID leaving = posted(fx, fx.createUnit(b, "204"), "Test Tenant 204", LocalDate.parse("2027-06-30"), "9000");
        jdbc.update("update leases set status = 'NOTICE_GIVEN', intended_move_out_date = '2027-02-14' where id = ?", leaving);
        UUID late = posted(fx, fx.createUnit(b, "205"), "Test Tenant 205", LocalDate.parse("2027-02-20"), "9000");
        jdbc.update("update leases set status = 'NOTICE_GIVEN', intended_move_out_date = '2027-04-10' where id = ?", late);

        assertThat(rows(json(new Filter(nov, nov, null, null, "en")))).extracting(r -> r.get("unit"))
                .containsExactly("202");
        ReportGridDTO feb = json(new Filter(FEB, FEB, b.getId(), null, "en"));
        assertThat(rows(feb)).extracting(r -> r.get("unit")).containsExactly("204", "205");
        assertThat(rows(feb).get(0)).containsEntry("endDate", "2027-02-14").containsEntry("reason", "Notice to vacate");
        assertThat(rows(feb).get(1)).containsEntry("endDate", "2027-02-20");
        assertThat(rows(json(new Filter(YearMonth.of(2027, 6), YearMonth.of(2027, 6), b.getId(), null, "en")))).isEmpty();
        assertThat(rows(json(new Filter(YearMonth.of(2027, 4), YearMonth.of(2027, 4), b.getId(), null, "en")))).isEmpty();
    }

    @Test
    void theBuildingAndTowerFiltersNarrowAndAnotherOrganisationNeverShows() {
        assertThat(rows(json(new Filter(FEB, MAR, fx.property().getId(), null, "en")))).extracting(r -> r.get("unit"))
                .containsExactly("102", "101", "103");
        assertThat(rows(json(new Filter(FEB, MAR, fx.property().getId(), tower, "en")))).extracting(r -> r.get("unit"))
                .containsExactly("102", "101");
        assertThat(texts(json(new Filter(FEB, MAR, null, null, "en")))).noneMatch(s -> s.contains("Other Org"));
        assertThatThrownBy(() -> service.nonRenewal(new Filter(FEB, MAR, foreignProperty, null, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> service.nonRenewal(new Filter(FEB, MAR, b.getId(), tower, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
    }

    @Test
    void aPropertyManagerSeesTheirAssignedBuildingsOnly() {
        asPropertyManagerFor(b.getId());
        ReportGridDTO g = json(new Filter(FEB, MAR, null, null, "en"));
        assertThat(rows(g)).extracting(r -> r.get("unit")).containsExactly("201");
        assertThat(texts(g)).noneMatch(s -> s.contains(buildingA));
        assertThatThrownBy(() -> service.nonRenewal(new Filter(FEB, MAR, fx.property().getId(), null, "en"), "it"))
                .isInstanceOf(NotFoundException.class);
        asPropertyManagerFor(null);
        assertThat(rows(json(new Filter(FEB, MAR, null, null, "en")))).isEmpty();
    }

    @Test
    void excelPdfAndCsvInEnglishAndArabic() throws IOException {
        for (String lang : List.of("en", "ar")) {
            boolean ar = "ar".equals(lang);
            NonRenewalReportService.Sheet s = service.nonRenewal(new Filter(FEB, MAR, null, null, lang), "it");
            for (ExportFormat f : ExportFormat.values()) {
                assertThat(s.file(f, labels, 50_000, List.of())).as("%s %s", f, lang).isNotEmpty();
            }
            byte[] xlsx = s.file(ExportFormat.XLSX, labels, 50_000, List.of());
            assertThat(new XSSFWorkbook(new ByteArrayInputStream(xlsx)).getSheetAt(0).isRightToLeft()).isEqualTo(ar);
            assertThat(XlsxText.of(xlsx)).contains(ar ? "تقرير عدم التجديد" : "Non-renewal Report",
                    ar ? "فبراير 2027" : "February 2027", ar ? "تاريخ المغادرة" : "Leaves on");
            String csv = new String(s.file(ExportFormat.CSV, labels, 50_000, List.of("reason")), StandardCharsets.UTF_8);
            assertThat(csv).contains("Test Tenant 101", "36000.00", "50000.00", ar ? "المبنى أ" : buildingA)
                    .contains(ar ? "الإيجار السنوي" : "Annual rent")
                    .doesNotContain(ar ? "السبب" : "Why");
            assertThat(new String(s.file(ExportFormat.CSV, labels, 50_000, List.of()), StandardCharsets.UTF_8))
                    .contains(ar ? "إشعار بالإخلاء" : "Notice to vacate");
            assertThat(s.filename(ExportFormat.PDF)).isEqualTo("non-renewal-2027-02-01-2027-03-31" + (ar ? "-ar" : "") + ".pdf");
        }
    }

    // ------------------------------------------------------------------

    private UUID posted(LeaseTestFixtures f, Unit unit, String tenant, LocalDate end, String rent) {
        LocalDate start = end.minusYears(1).plusDays(1);
        return f.postedLease(unit, f.createRenter(tenant), start.minusDays(10), start, end,
                List.of(line("RENT", rent)), 2, null).lease().getId();
    }

    private LeaseTestFixtures fixtures() {
        return new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap().withLeaseServices(leaseService, grid, leasePosting);
    }

    private ReportGridDTO json(Filter f) {
        return service.nonRenewal(f, "it").json(labels);
    }

    private void asPropertyManagerFor(UUID propertyId) {
        User pm = new User();
        pm.setEmail("pm-" + UUID.randomUUID() + "@t.io");
        pm.setName("PM");
        pm.setRole(UserRole.PROPERTY_MANAGER);
        pm.setStatus(UserStatus.ACTIVE);
        pm.setPasswordHash("x");
        pm.setTenantId(fx.tenantId());
        UUID userId = userRepo.save(pm).getId();
        if (propertyId != null) {
            UserPropertyAssignment a = new UserPropertyAssignment();
            a.setUserId(userId);
            a.setPropertyId(propertyId);
            assignmentRepo.save(a);
        }
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(userId.toString(), null,
                List.of(new SimpleGrantedAuthority("ROLE_PROPERTY_MANAGER"))));
    }
}
