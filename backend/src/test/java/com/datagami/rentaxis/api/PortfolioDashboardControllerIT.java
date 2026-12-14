package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The portfolio dashboard over HTTP: the summary's roles, and another organisation's
 * property is a 404 rather than an empty page or someone else's units.
 *
 * <p>Over HTTP because {@code @PreAuthorize} and the exception mapping only bite
 * behind {@code ApiSecurityFilter} (see {@code DashboardControllerRoleIT}).</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PortfolioDashboardControllerIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired ObjectMapper json;
    @Autowired LeaseService leaseService;
    @Autowired AccountService accountService;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired ChequeGenerationService generation;
    @Autowired LeasePostingService posting;

    private static final LocalDate CONTRACT_DATE = LocalDate.now().withDayOfMonth(1).minusMonths(2).minusDays(5);
    private static final LocalDate START = LocalDate.now().withDayOfMonth(1).minusMonths(2);
    private static final LocalDate END = START.plusYears(1).minusDays(1);

    private UUID orgA;
    private UUID propertyA;
    private UUID orgB;
    private UUID propertyB;

    @BeforeEach
    void setUp() {
        LeaseTestFixtures a = orgWithOnePostedLease("51000");
        orgA = a.tenantId();
        propertyA = a.property().getId();
        LeaseTestFixtures b = orgWithOnePostedLease("24000");
        orgB = b.tenantId();
        propertyB = b.property().getId();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private LeaseTestFixtures orgWithOnePostedLease(String rent) {
        LeaseTestFixtures f = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, generation, posting);
        f.postedLease(CONTRACT_DATE, START, END, List.of(line("RENT", rent)), 12, null);
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
        return f;
    }

    @Test
    void eachOrganisationSeesItsOwnTilesOnly() {
        JsonNode a = body(get("/api/v1/dashboard/properties", user(UserRole.TENANT_ADMIN, orgA)), HttpStatus.OK);
        assertThat(a.size()).isEqualTo(1);
        assertThat(a.get(0).get("id").asText()).isEqualTo(propertyA.toString());
        assertThat(a.get(0).get("occupiedUnits").asInt()).isEqualTo(1);

        JsonNode b = body(get("/api/v1/dashboard/properties?month=" + YearMonth.now(), user(UserRole.ACCOUNTANT, orgB)), HttpStatus.OK);
        assertThat(b.size()).isEqualTo(1);
        assertThat(b.get(0).get("id").asText()).isEqualTo(propertyB.toString());
    }

    @Test
    void anotherOrganisationsPropertyIsNotFound() {
        User adminA = user(UserRole.TENANT_ADMIN, orgA);
        JsonNode mine = body(get("/api/v1/dashboard/properties/" + propertyA + "/units?size=5", adminA), HttpStatus.OK);
        assertThat(mine.get("totalElements").asInt()).isEqualTo(1);
        assertThat(mine.get("content").get(0).get("status").asText()).isEqualTo("OCCUPIED");

        assertThat(get("/api/v1/dashboard/properties/" + propertyB + "/units", adminA).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("/api/v1/dashboard/properties/" + propertyA + "/units", user(UserRole.ACCOUNTANT, orgB)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void aBadMonthOrStatusIsABadRequest() {
        User adminA = user(UserRole.TENANT_ADMIN, orgA);
        assertThat(get("/api/v1/dashboard/properties?month=December", adminA).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/api/v1/dashboard/summary?month=2026-13", adminA).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/api/v1/dashboard/properties/" + propertyA + "/units?status=LEASED", adminA).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("/api/v1/dashboard/summary?month=" + YearMonth.now().minusMonths(1), adminA).getStatusCode())
                .isEqualTo(HttpStatus.OK);
    }

    @ParameterizedTest
    @EnumSource(value = UserRole.class, names = {"TENANT_USER", "RENTER", "SECURITY_GUARD"})
    void theSummarysRefusedRolesAreRefusedHereToo(UserRole role) {
        User caller = user(role, orgA);
        assertThat(get("/api/v1/dashboard/properties", caller).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("/api/v1/dashboard/properties/" + propertyA + "/units", caller).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ------------------------------------------------------------------

    private User user(UserRole role, UUID tenant) {
        User u = new User();
        u.setEmail(role.name().toLowerCase() + "-" + UUID.randomUUID() + "@t.io");
        u.setName(role.name());
        u.setRole(role);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(tenant);
        return userRepo.save(u);
    }

    private ResponseEntity<String> get(String path, User caller) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .get().uri(path)
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name())
                .header("X-Tenant-Id", caller.getTenantId().toString())
                .header("X-User-Tenant-Id", caller.getTenantId().toString())
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
    }

    private JsonNode body(ResponseEntity<String> res, HttpStatus expected) {
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(expected);
        try {
            return json.readTree(res.getBody());
        } catch (Exception e) {
            throw new AssertionError("Response was not JSON: " + res.getBody(), e);
        }
    }

}
