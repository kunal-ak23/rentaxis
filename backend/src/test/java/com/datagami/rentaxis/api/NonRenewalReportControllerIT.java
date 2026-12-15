package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.UserPropertyAssignment;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserPropertyAssignmentRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.datagami.rentaxis.testsupport.XlsxText;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.ResponseEntity;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.ACCOUNTANT;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.PROPERTY_MANAGER;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.RENTER;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.SECURITY_GUARD;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.SUPER_ADMIN;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.TENANT_ADMIN;
import static com.datagami.rentaxis.domain.entity.enums.UserRole.TENANT_USER;
import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;

/**
 * The Non-renewal report over HTTP: who may call it (the Rent Roll's lease readers; a property manager only for their
 * own buildings), its Excel, PDF (English and Arabic) and CSV files, and another organisation's building or tower as a
 * 404. Synthetic data only: one marked contract in each of two buildings, ending February 2027.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class NonRenewalReportControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/finance/reports/non-renewal";
    private static final String RANGE = "?from=2027-02&to=2027-03";
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService leasePosting;
    @Autowired UserPropertyAssignmentRepository assignmentRepo;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private UUID tenant;
    private User accountant;
    private User manager;
    private Property first;
    private Property second;
    private UUID otherOrgProperty;
    private UUID otherOrgTower;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, leasePosting);
        tenant = fx.tenantId();
        first = fx.property();
        UUID a = fx.postedLease(LocalDate.of(2026, 2, 20), LocalDate.of(2026, 3, 1), LocalDate.of(2027, 2, 28),
                List.of(line("RENT", "12000")), 2, null).lease().getId();
        second = fx.createProperty("SEC");
        UUID b = fx.postedLease(fx.createUnit(second, "901"), fx.createRenter("Second Tenant"), LocalDate.of(2026, 2, 20),
                LocalDate.of(2026, 3, 1), LocalDate.of(2027, 2, 28), List.of(line("RENT", "7000")), 2, null).lease().getId();
        jdbc.update("update leases set not_renewing_at = now() where id in (?, ?)", a, b);

        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        accountant = http.user(tenant, ACCOUNTANT);
        manager = http.user(tenant, PROPERTY_MANAGER);
        UserPropertyAssignment assignment = new UserPropertyAssignment();
        assignment.setUserId(manager.getId());
        assignment.setPropertyId(first.getId());
        assignmentRepo.save(assignment);

        UUID otherOrg = http.tenant("NR-Other-");
        otherOrgProperty = http.property("Other Tower").getId();
        otherOrgTower = UUID.randomUUID();
        jdbc.update("insert into buildings (id, tenant_id, property_id, name_en) values (?, ?, ?, 'Other T')",
                otherOrgTower, otherOrg, otherOrgProperty);
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @Test
    void theLeaseReadersReachEveryHandlerAndNobodyElseDoes() {
        for (UserRole ok : List.of(SUPER_ADMIN, TENANT_ADMIN, ACCOUNTANT, PROPERTY_MANAGER)) {
            User caller = http.user(tenant, ok);
            for (String p : List.of("", ".xlsx", ".pdf", ".csv")) {
                assertThat(http.status(caller, GET, BASE + p + RANGE)).as(ok + p).isEqualTo(200);
            }
        }
        for (UserRole no : List.of(TENANT_USER, RENTER, SECURITY_GUARD)) {
            User caller = http.user(tenant, no);
            for (String p : List.of("", ".xlsx", ".pdf", ".csv")) {
                assertThat(http.status(caller, GET, BASE + p + RANGE)).as(no + p).isEqualTo(403);
            }
        }
    }

    @Test
    void financeRolesSeeEveryBuildingAndAManagerOnlyTheirOwn() {
        assertThat(tenants(json(accountant, RANGE))).containsExactlyInAnyOrder("Test Renter", "Second Tenant");
        assertThat(tenants(json(manager, RANGE))).containsExactly("Test Renter");
        assertThat(new String(file(manager, ".csv" + RANGE).getBody(), StandardCharsets.UTF_8))
                .doesNotContain("Second Tenant");
        assertThat(http.status(manager, GET, BASE + RANGE + "&propertyId=" + second.getId())).isEqualTo(404);
        assertThat(http.status(manager, GET, BASE + ".pdf" + RANGE + "&propertyId=" + second.getId())).isEqualTo(404);
    }

    @Test
    void anotherOrganisationsBuildingOrTowerIsNotFoundAndABadMonthIsRefused() {
        assertThat(http.status(accountant, GET, BASE + RANGE + "&propertyId=" + otherOrgProperty)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + ".xlsx" + RANGE + "&buildingId=" + otherOrgTower)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + "?from=not-a-month")).isEqualTo(400);
        assertThat(http.status(accountant, GET, BASE + "?from=2027-03&to=2027-02")).isEqualTo(400);
    }

    @Test
    void excelPdfInBothLanguagesAndCsvCarryTheirTypeAndName() {
        ResponseEntity<byte[]> x = file(accountant, ".xlsx" + RANGE);
        assertThat(x.getHeaders().getContentType().toString()).isEqualTo(XLSX);
        assertThat(x.getHeaders().getFirst("Content-Disposition")).startsWith("attachment")
                .contains("non-renewal-2027-02-01-2027-03-31.xlsx");
        for (String lang : List.of("en", "ar")) {
            ResponseEntity<byte[]> pdf = file(accountant, ".pdf" + RANGE + "&lang=" + lang);
            assertThat(pdf.getStatusCode().value()).as(lang).isEqualTo(200);
            assertThat(pdf.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
            assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
            assertThat(pdf.getHeaders().getFirst("Content-Disposition"))
                    .contains("ar".equals(lang) ? "non-renewal-2027-02-01-2027-03-31-ar.pdf" : "non-renewal-2027-02-01-2027-03-31.pdf");
        }
        ResponseEntity<byte[]> csv = file(accountant, ".csv" + RANGE + "&hide=reason");
        assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
        assertThat(new String(csv.getBody(), StandardCharsets.UTF_8)).contains("Annual rent", "Second Tenant", "19000.00")
                .doesNotContain("Marked not renewing");
        assertThat(XlsxText.of(x.getBody())).contains("Non-renewal Report", "February 2027", "Second Tenant");
        assertThat(XlsxText.of(file(accountant, ".xlsx" + RANGE + "&lang=ar").getBody()))
                .contains("تقرير عدم التجديد", "فبراير 2027");
    }

    // ------------------------------------------------------------------

    private ReportGridDTO json(User caller, String query) {
        ResponseEntity<ReportGridDTO> r = http.request(caller, GET, BASE + query).retrieve()
                .toEntity(ReportGridDTO.class);
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getBody();
    }

    private ResponseEntity<byte[]> file(User caller, String suffix) {
        return http.request(caller, GET, BASE + suffix).retrieve().onStatus(s -> true, (req, res) -> { })
                .toEntity(byte[].class);
    }

    private static List<String> tenants(ReportGridDTO g) {
        return g.items().stream().filter(i -> i.type().equals("row")).map(i -> i.cells().get("tenant")).toList();
    }
}
