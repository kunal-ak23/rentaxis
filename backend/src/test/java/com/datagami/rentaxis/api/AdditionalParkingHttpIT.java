package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client answers #4/#6/#8: {@code GET /api/v1/parking-spots/available-for-contract}
 * lists the bays a contract may rent as additional parking. A property manager sees
 * only the buildings assigned to them, another Organisation's caller never sees a
 * bay of this one, and a tenant (renter) cannot call it at all.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AdditionalParkingHttpIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired ParkingSpotRepository spotRepo;
    @Autowired JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private User adminA;
    private User managerA;
    private User renterA;
    private User adminB;
    private UUID assigned;
    private UUID unassigned;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        UUID tenantB = http.tenant("AddPark-B-");
        adminB = http.admin(tenantB);

        UUID tenantA = http.tenant("AddPark-A-");
        assigned = http.property("Palm Ridge").getId();
        unassigned = http.property("Cedar Court").getId();
        bay(tenantA, assigned, "B-07", false);
        bay(tenantA, assigned, "V-01", true);
        bay(tenantA, unassigned, "C-01", false);
        adminA = http.admin(tenantA);
        managerA = http.user(tenantA, UserRole.PROPERTY_MANAGER);
        renterA = http.user(tenantA, UserRole.RENTER);
        jdbc.update("INSERT INTO user_property_assignments (id, user_id, property_id) VALUES (?,?,?)",
                UUID.randomUUID(), managerA.getId(), assigned);
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private void bay(UUID tenantId, UUID propertyId, String number, boolean visitor) {
        ParkingSpot s = new ParkingSpot();
        s.setTenantId(tenantId);
        s.setPropertyId(propertyId);
        s.setSpotNumber(number);
        s.setActive(true);
        s.setVisitor(visitor);
        spotRepo.save(s);
    }

    private ResponseEntity<String> get(User caller, UUID propertyId) {
        return http.request(caller, HttpMethod.GET, "/api/v1/parking-spots/available-for-contract?propertyId="
                        + propertyId + "&from=2027-03-01&to=2028-02-29")
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
    }

    @Test
    void anAdminSeesTheRentableBaysOfTheProperty() {
        var res = get(adminA, assigned);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getBody()).contains("B-07").doesNotContain("V-01").doesNotContain("C-01");
    }

    @Test
    void aPropertyManagerSeesTheirBuildingOnly() {
        var mine = get(managerA, assigned);
        assertThat(mine.getStatusCode().value()).isEqualTo(200);
        assertThat(mine.getBody()).contains("B-07");

        var other = get(managerA, unassigned);
        assertThat(other.getStatusCode().value()).isIn(403, 404);
        assertThat(other.getBody()).doesNotContain("C-01");
    }

    @Test
    void anotherOrganisationNeverSeesTheBays() {
        var res = get(adminB, assigned);
        assertThat(res.getStatusCode().value()).isIn(200, 403, 404);
        assertThat(res.getBody()).doesNotContain("B-07");
    }

    @Test
    void aTenantCannotListTheBays() {
        assertThat(get(renterA, assigned).getStatusCode().value()).isEqualTo(403);
    }
}
