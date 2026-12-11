package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.CreateLeaseDTO;
import com.datagami.rentaxis.api.dto.ParkingSpotCreateRequest;
import com.datagami.rentaxis.api.dto.lease.LeaseLineInput;
import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.FacilityService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * PR #533 review, over HTTP: a draft's additional-parking line must name its bay
 * (M1), and the bookings list shows a contract's bay reservation with its contract
 * and no renter (M8). Synthetic names and figures only.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdditionalParkingContractHttpIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired FacilityService facilities;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired PropertyService propertyService;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired JdbcTemplate jdbc;

    private static final LocalDate CONTRACT_DATE = LocalDate.of(2027, 2, 20);
    private static final LocalDate START = LocalDate.of(2027, 3, 1);
    private static final LocalDate END = LocalDate.of(2028, 2, 29);

    private LeaseTestFixtures fx;
    private User admin;

    @BeforeEach
    void setUp() {
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
        User u = new User();
        u.setEmail("admin-" + UUID.randomUUID() + "@t.io");
        u.setName("ADMIN");
        u.setRole(UserRole.TENANT_ADMIN);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(fx.tenantId());
        admin = userRepo.save(u);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> call(HttpMethod method, String path, Object body) {
        RestClient.RequestBodySpec spec = RestClient.builder()
                .baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", admin.getId().toString())
                .header("X-User-Role", admin.getRole().name())
                .header("X-Tenant-Id", admin.getTenantId().toString())
                .header("X-User-Tenant-Id", admin.getTenantId().toString());
        if (body != null) spec = spec.contentType(MediaType.APPLICATION_JSON).body(body);
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    private ParkingSpot bay(String number) {
        return facilities.createParkingSpot(fx.tenantId(),
                new ParkingSpotCreateRequest(fx.property().getId(), number, "B1", null, null, null, null));
    }

    private static LeaseLineInput bayLine(String gross, UUID spotId) {
        return new LeaseLineInput(null, "ADDITIONAL_PARKING_FEE", new BigDecimal(gross), BigDecimal.ZERO,
                null, null, null, null, null, null, spotId);
    }

    /** M1: the draft editor's save with an additional-parking line that names no bay is refused, coded. */
    @Test
    @SuppressWarnings("rawtypes")
    void aDraftSaveWithABaylessAdditionalParkingLineIsRefused() {
        UUID id = fx.draftLease(CONTRACT_DATE, START, END, List.of(line("RENT", "60000")));
        CreateLeaseDTO form = fx.draftDto(START, END, List.of(line("RENT", "60000"), bayLine("1500", null)));
        form.setContractDate(CONTRACT_DATE);

        ResponseEntity<Map> res = call(HttpMethod.PUT, "/api/v1/leases/" + id, form);
        assertThat(res.getStatusCode().is4xxClientError()).as("status %s", res.getStatusCode()).isTrue();
        assertThat(res.getBody().get("code")).isEqualTo("parking.contractBayRequired");
        assertThat((String) res.getBody().get("message")).contains("must name the bay it rents");
        assertThat(jdbc.queryForObject("select count(*) from lease_lines where lease_id = ?", Long.class, id))
                .isEqualTo(1L);

        // With the bay it saves.
        ParkingSpot b7 = bay("B-07");
        CreateLeaseDTO ok = fx.draftDto(START, END, List.of(line("RENT", "60000"), bayLine("1500", b7.getId())));
        ok.setContractDate(CONTRACT_DATE);
        assertThat(call(HttpMethod.PUT, "/api/v1/leases/" + id, ok).getStatusCode().value()).isEqualTo(200);
    }

    /** M8: the bookings list shows a contract's reservation with no renter, naming the contract. */
    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void theBookingsListShowsAContractReservationWithItsContract() {
        ParkingSpot b7 = bay("B-07");
        UUID leaseId = fx.postedLease(fx.unit(), fx.renter(), CONTRACT_DATE, START, END,
                List.of(line("RENT", "60000"), bayLine("3660", b7.getId())), 4, null).lease().getId();
        Long number = jdbc.queryForObject("select contract_number from leases where id = ?", Long.class, leaseId);
        assertThat(number).isNotNull();

        ResponseEntity<Map> res = call(HttpMethod.GET, "/api/v1/bookings?propertyId=" + fx.property().getId(), null);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.getBody().get("content");
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r.get("resourceName")).isEqualTo("B-07");
            assertThat(r.get("renterUserId")).isNull();
            assertThat(r.get("renterName")).isNull();
            assertThat(r.get("leaseId")).isEqualTo(leaseId.toString());
            assertThat(((Number) r.get("contractNumber")).longValue()).isEqualTo(number);
            assertThat(r.get("status")).isEqualTo("APPROVED");
        });
    }
}
