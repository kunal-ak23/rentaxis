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
 * The Rent Roll over HTTP: who may call it (the lease readers; a property manager only for their own buildings), the
 * Excel, PDF (English and Arabic) and CSV files, and another organisation's building or tower as a 404. Synthetic
 * data only: one occupied unit in Marina, one in Palm, as of 1 Dec 2026.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RentRollReportControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/finance/reports/rent-roll";
    private static final String AS_OF = "?asOf=2026-12-01";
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
    private Property marina;
    private Property palm;
    private UUID otherOrgProperty;
    private UUID otherOrgTower;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo, propertyService,
                accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, leasePosting);
        tenant = fx.tenantId();
        marina = fx.property();
        fx.postedLease(LocalDate.of(2026, 9, 16), LocalDate.of(2026, 10, 2), LocalDate.of(2027, 10, 1),
                List.of(line("RENT", "12000")), 4, null);
        palm = fx.createProperty("PALM");
        fx.postedLease(fx.createUnit(palm, "901"), fx.createRenter("Palm Tenant"), LocalDate.of(2026, 9, 16),
                LocalDate.of(2026, 10, 2), LocalDate.of(2027, 10, 1), List.of(line("RENT", "7000")), 2, null);

        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        accountant = http.user(tenant, ACCOUNTANT);
        manager = http.user(tenant, PROPERTY_MANAGER);
        UserPropertyAssignment a = new UserPropertyAssignment();
        a.setUserId(manager.getId());
        a.setPropertyId(marina.getId());
        assignmentRepo.save(a);

        UUID otherOrg = http.tenant("RR-Other-");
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
                assertThat(http.status(caller, GET, BASE + p + AS_OF)).as(ok + p).isEqualTo(200);
            }
        }
        for (UserRole no : List.of(TENANT_USER, RENTER, SECURITY_GUARD)) {
            User caller = http.user(tenant, no);
            for (String p : List.of("", ".xlsx", ".pdf", ".csv")) {
                assertThat(http.status(caller, GET, BASE + p + AS_OF)).as(no + p).isEqualTo(403);
            }
        }
    }

    @Test
    void financeRolesSeeEveryBuildingAndAManagerOnlyTheirOwn() {
        assertThat(tenants(json(accountant, AS_OF))).containsExactlyInAnyOrder("Test Renter", "Palm Tenant");
        assertThat(tenants(json(manager, AS_OF))).containsExactly("Test Renter");
        assertThat(new String(file(manager, ".csv" + AS_OF).getBody(), StandardCharsets.UTF_8))
                .doesNotContain("Palm Tenant");
        assertThat(http.status(manager, GET, BASE + AS_OF + "&propertyId=" + palm.getId())).isEqualTo(404);
        assertThat(http.status(manager, GET, BASE + ".pdf" + AS_OF + "&propertyId=" + palm.getId())).isEqualTo(404);
        // Vacant units of the manager's building only.
        assertThat(tenants(json(manager, AS_OF + "&includeVacant=true"))).containsExactly("Test Renter");
    }

    @Test
    void anotherOrganisationsBuildingOrTowerIsNotFound() {
        assertThat(http.status(accountant, GET, BASE + AS_OF + "&propertyId=" + otherOrgProperty)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + ".xlsx" + AS_OF + "&buildingId=" + otherOrgTower)).isEqualTo(404);
        assertThat(http.status(accountant, GET, BASE + "?asOf=not-a-day")).isEqualTo(400);
    }

    @Test
    void excelPdfInBothLanguagesAndCsvCarryTheirTypeAndName() {
        ResponseEntity<byte[]> x = file(accountant, ".xlsx" + AS_OF);
        assertThat(x.getHeaders().getContentType().toString()).isEqualTo(XLSX);
        assertThat(x.getHeaders().getFirst("Content-Disposition")).startsWith("attachment")
                .contains("rent-roll-2026-12-01.xlsx");
        for (String lang : List.of("en", "ar")) {
            ResponseEntity<byte[]> pdf = file(accountant, ".pdf" + AS_OF + "&lang=" + lang);
            assertThat(pdf.getStatusCode().value()).as(lang).isEqualTo(200);
            assertThat(pdf.getHeaders().getContentType().toString()).isEqualTo("application/pdf");
            assertThat(new String(pdf.getBody(), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
            assertThat(pdf.getHeaders().getFirst("Content-Disposition"))
                    .contains("ar".equals(lang) ? "rent-roll-2026-12-01-ar.pdf" : "rent-roll-2026-12-01.pdf");
        }
        ResponseEntity<byte[]> csv = file(accountant, ".csv" + AS_OF);
        assertThat(csv.getHeaders().getContentType().toString()).startsWith("text/csv");
        assertThat(new String(csv.getBody(), StandardCharsets.UTF_8)).contains("Annual rent", "Palm Tenant", "19000.00");
        assertThat(XlsxText.of(x.getBody())).contains("Rent Roll", "Annual rent", "Palm Tenant");
        assertThat(new String(file(accountant, ".csv" + AS_OF + "&lang=ar").getBody(), StandardCharsets.UTF_8))
                .contains("الإيجار السنوي");
        assertThat(XlsxText.of(file(accountant, ".xlsx" + AS_OF + "&lang=ar").getBody()))
                .contains("سجل الإيجارات", "الإيجار السنوي");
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
