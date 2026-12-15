package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.lease.ChargeTypeService;
import com.datagami.rentaxis.core.service.lease.ChequeGenerationService;
import com.datagami.rentaxis.core.service.lease.LeasePostingService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.RenterRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.CrossTenantHttp;
import com.datagami.rentaxis.testsupport.LeaseTestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.LeaseTestFixtures.line;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Safe delete of a property or a building, over HTTP against Postgres: a property
 * with nothing accounting- or history-bearing goes in one transaction with every
 * row hanging off it; a posted contract blocks with a coded 409 and nothing moves;
 * a draft goes with its property; a building delete takes only its own units;
 * archive hides and unarchive restores; another organisation's id is a 404 and a
 * property manager is a 403; every delete and archive is in the audit log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PortfolioSafeDeleteIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired RenterRepository renterRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired BuildingRepository buildingRepo;
    @Autowired ParkingSpotRepository spotRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired ChargeTypeService chargeTypeService;
    @Autowired LeaseService leaseService;
    @Autowired ChequeGenerationService chequeGeneration;
    @Autowired LeasePostingService posting;
    @Autowired JdbcTemplate jdbc;

    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Dubai"));

    private CrossTenantHttp http;
    private LeaseTestFixtures fx;
    private UUID tenant;
    private User admin;
    private Property property;
    private Building towerA;
    private Building towerB;
    private Unit unit101;
    private Unit unit102;
    private Unit unit201;
    private ParkingSpot bay;
    private List<UUID> propertyAccounts;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        fx = new LeaseTestFixtures(orgRepo, userRepo, renterRepo, unitRepo,
                propertyService, accountService, propertyAccountService, chargeTypeService)
                .bootstrap()
                .withLeaseServices(leaseService, chequeGeneration, posting);
        tenant = fx.tenantId();
        property = fx.property();
        towerA = building(property, "Tower A");
        towerB = building(property, "Tower B");
        unit101 = inTower(fx.unit(), towerA);
        unit102 = inTower(fx.createUnit(property, "102"), towerA);
        unit201 = inTower(fx.createUnit(property, "201"), towerB);

        bay = new ParkingSpot();
        bay.setTenantId(tenant);
        bay.setPropertyId(property.getId());
        bay.setSpotNumber("P-1");
        bay.setAttachedUnitId(unit102.getId());
        bay = spotRepo.save(bay);
        jdbc.update("insert into parking_spot_building_scopes (id, tenant_id, parking_spot_id, building_id) values (?,?,?,?)",
                UUID.randomUUID(), tenant, bay.getId(), towerA.getId());
        jdbc.update("insert into property_amenities (id, tenant_id, property_id, name_en) values (?,?,?,?)",
                UUID.randomUUID(), tenant, property.getId(), "Pool");
        jdbc.update("insert into property_contacts (id, tenant_id, property_id, category, name, phone) values (?,?,?,?,?,?)",
                UUID.randomUUID(), tenant, property.getId(), "PLUMBER", "Test Plumber", "+971500000000");
        propertyAccounts = jdbc.queryForList("select id from accounts where tenant_id = ? and property_id = ?",
                UUID.class, tenant, property.getId());
        assertThat(propertyAccounts).as("the property's own generated accounts").isNotEmpty();

        admin = http.admin(tenant);
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    // ---------------------------------------------------------------- helpers

    private Building building(Property p, String name) {
        return building(p, name, tenant);
    }

    private Building building(Property p, String name, UUID tenantId) {
        Building b = new Building();
        b.setProperty(p);
        b.setNameEn(name);
        b.setTenantId(tenantId);
        return buildingRepo.save(b);
    }

    private Unit inTower(Unit u, Building b) {
        u.setBuilding(b);
        return unitRepo.save(u);
    }

    private void asTenant() {
        TenantContextHolder.setTenantId(tenant);
        fx.asTenantAdmin();
    }

    private void done() {
        TenantContextHolder.clear();
        LeaseTestFixtures.clearAuth();
    }

    private UUID amenity(String name, Building... scopes) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into property_amenities (id, tenant_id, property_id, name_en) values (?,?,?,?)",
                id, tenant, property.getId(), name);
        for (Building b : scopes) {
            jdbc.update("insert into amenity_building_scopes (id, tenant_id, amenity_id, building_id) values (?,?,?,?)",
                    UUID.randomUUID(), tenant, id, b.getId());
        }
        return id;
    }

    private boolean active(String table, UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select active from " + table + " where id = ?", Boolean.class, id));
    }

    private long n(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    /** Row counts of everything the property owns, by table, for before/after comparisons. */
    private Map<String, Long> footprint() {
        UUID p = property.getId();
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("properties", n("select count(*) from properties where id = ?", p));
        m.put("buildings", n("select count(*) from buildings where property_id = ?", p));
        m.put("units", n("select count(*) from units where property_id = ?", p));
        m.put("leases", n("select count(*) from leases l join units u on u.id = l.unit_id where u.property_id = ?", p));
        m.put("cheques", n("select count(*) from cheques where property_id = ?", p));
        m.put("parking_spots", n("select count(*) from parking_spots where property_id = ?", p));
        m.put("parking_spot_building_scopes", n("select count(*) from parking_spot_building_scopes where parking_spot_id = ?", bay.getId()));
        m.put("property_amenities", n("select count(*) from property_amenities where property_id = ?", p));
        m.put("property_contacts", n("select count(*) from property_contacts where property_id = ?", p));
        m.put("property_account_mappings", n("select count(*) from property_account_mappings where property_id = ?", p));
        // Ids the test read itself, so inlining them is safe.
        m.put("accounts", n("select count(*) from accounts where tenant_id = ? and id in ("
                + String.join(",", propertyAccounts.stream().map(id -> "'" + id + "'").toList()) + ")", tenant));
        m.put("journal_lines", n("select count(*) from journal_lines where tenant_id = ? and property_id = ?", tenant, p));
        return m;
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> call(User who, HttpMethod method, String path) {
        return http.call(who, method, path, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Number> byKey(Object list) {
        Map<String, Number> m = new LinkedHashMap<>();
        for (Map<String, Object> row : (List<Map<String, Object>>) list) {
            m.put((String) row.get("key"), (Number) row.get("count"));
        }
        return m;
    }

    private List<Map<String, Object>> propertyList(User who, boolean includeArchived) {
        return http.request(who, HttpMethod.GET, "/api/v1/properties" + (includeArchived ? "?includeArchived=true" : ""))
                .retrieve().body(new ParameterizedTypeReference<List<Map<String, Object>>>() { });
    }

    @SuppressWarnings("unchecked")
    private boolean listed(List<Map<String, Object>> rows, UUID id) {
        return rows.stream().anyMatch(r -> id.toString().equals(((Map<String, Object>) r.get("property")).get("id")));
    }

    private List<Map<String, Object>> buildingList(User who, UUID propertyId, boolean includeArchived) {
        return http.request(who, HttpMethod.GET, "/api/v1/buildings/property/" + propertyId
                        + (includeArchived ? "?includeArchived=true" : ""))
                .retrieve().body(new ParameterizedTypeReference<List<Map<String, Object>>>() { });
    }

    // ------------------------------------------------------------------ tests

    @Test
    void anEmptyPropertyIsDeletedWithEverythingHangingOffItAndNoOrphans() {
        Map<String, Long> before = footprint();
        assertThat(before).containsEntry("buildings", 2L).containsEntry("units", 3L)
                .containsEntry("parking_spots", 1L).containsEntry("property_amenities", 1L)
                .containsEntry("property_contacts", 1L).containsEntry("journal_lines", 0L);

        var check = call(admin, HttpMethod.GET, "/api/v1/properties/" + property.getId() + "/delete-check");
        assertThat(check.getStatusCode().value()).isEqualTo(200);
        assertThat(check.getBody().get("canDelete")).as(String.valueOf(check.getBody())).isEqualTo(true);
        assertThat((List<?>) check.getBody().get("blockers")).isEmpty();
        Map<String, Number> removes = byKey(check.getBody().get("removes"));
        assertThat(removes.get("buildings").longValue()).isEqualTo(2);
        assertThat(removes.get("units").longValue()).isEqualTo(3);
        assertThat(removes.get("parkingBays").longValue()).isEqualTo(1);
        assertThat(removes.get("amenities").longValue()).isEqualTo(1);
        assertThat(removes.get("contacts").longValue()).isEqualTo(1);
        assertThat(removes.get("accounts").longValue()).isEqualTo(propertyAccounts.size());

        var res = call(admin, HttpMethod.DELETE, "/api/v1/properties/" + property.getId());
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(byKey(res.getBody().get("removed"))).isEqualTo(removes);

        Map<String, Long> after = footprint();
        assertThat(after.values()).as("no row of the property survives: " + after).allMatch(v -> v == 0L);
        // Orphans by id, not only by property: the units' own rows and the bay's scope.
        UUID[] unitIds = {unit101.getId(), unit102.getId(), unit201.getId()};
        for (UUID u : unitIds) {
            assertThat(n("select count(*) from units where id = ?", u)).isZero();
            assertThat(n("select count(*) from parking_spots where attached_unit_id = ?", u)).isZero();
        }
        assertThat(n("select count(*) from buildings where id in (?, ?)", towerA.getId(), towerB.getId())).isZero();
        assertThat(n("select count(*) from accounts where property_id = ?", property.getId())).isZero();

        // The audit entry: who, what, the counts.
        Map<String, Object> audit = jdbc.queryForMap(
                "select entity_type, entity_name, action, performed_by, performed_by_role, counts::text as counts"
                        + " from portfolio_audit_log where tenant_id = ? and entity_id = ?", tenant, property.getId());
        assertThat(audit.get("entity_type")).isEqualTo("PROPERTY");
        assertThat(audit.get("action")).isEqualTo("DELETE");
        assertThat(audit.get("entity_name")).isEqualTo(property.getNameEn());
        assertThat(audit.get("performed_by")).isEqualTo(admin.getId());
        assertThat(audit.get("performed_by_role")).isEqualTo("TENANT_ADMIN");
        assertThat((String) audit.get("counts")).contains("\"units\": 3").contains("\"buildings\": 2");

        // Gone is gone: a second delete is a 404.
        assertThat(call(admin, HttpMethod.DELETE, "/api/v1/properties/" + property.getId()).getStatusCode().value())
                .isEqualTo(404);
    }

    @Test
    void aPostedContractBlocksTheDeleteWith409AndNothingIsDeleted() {
        asTenant();
        fx.postedLease(unit101, fx.renter(), today.minusDays(35), today.minusDays(30), today.plusDays(300),
                List.of(line("RENT", "60000")), 1, LeaseTestFixtures.nextChequeNumber());
        done();
        Map<String, Long> before = footprint();
        assertThat(before.get("journal_lines")).isPositive();

        var check = call(admin, HttpMethod.GET, "/api/v1/properties/" + property.getId() + "/delete-check");
        assertThat(check.getBody().get("canDelete")).as(String.valueOf(check.getBody())).isEqualTo(false);
        Map<String, Number> blockers = byKey(check.getBody().get("blockers"));
        assertThat(blockers.get("contracts").longValue()).isEqualTo(1);
        assertThat(blockers.get("journalLines").longValue()).isPositive();
        assertThat(blockers.get("cheques").longValue()).isPositive();
        assertThat(blockers).containsKey("postedAccounts");

        var res = call(admin, HttpMethod.DELETE, "/api/v1/properties/" + property.getId());
        assertThat(res.getStatusCode().value()).isEqualTo(409);
        assertThat(res.getBody().get("code")).isEqualTo("property.deleteBlocked");
        assertThat(res.getBody().get("archiveAvailable")).isEqualTo(true);
        assertThat(byKey(res.getBody().get("blockers"))).isEqualTo(blockers);
        assertThat(footprint()).isEqualTo(before);

        // The tower holding the contract is blocked the same way; the old DELETE has no way round it.
        var tower = call(admin, HttpMethod.DELETE, "/api/v1/buildings/" + towerA.getId());
        assertThat(tower.getStatusCode().value()).isEqualTo(409);
        assertThat(tower.getBody().get("code")).isEqualTo("building.deleteBlocked");
        assertThat(footprint()).isEqualTo(before);
        assertThat(n("select count(*) from portfolio_audit_log where tenant_id = ? and action = 'DELETE'", tenant)).isZero();
    }

    @Test
    void aPropertyWithOnlyADraftContractIsDeletedAndTheDraftGoesWithIt() {
        asTenant();
        UUID draft = fx.draftLease(unit101, fx.renter(), today, today.plusDays(10), today.plusDays(375),
                List.of(line("RENT", "60000")));
        fx.unnumberedGrid(draft, 2, today.plusDays(10));
        done();
        long draftCheques = n("select count(*) from cheques where lease_id = ? and status = 'DRAFT'", draft);
        assertThat(draftCheques).isPositive();

        var check = call(admin, HttpMethod.GET, "/api/v1/properties/" + property.getId() + "/delete-check");
        assertThat(check.getBody().get("canDelete")).as(String.valueOf(check.getBody())).isEqualTo(true);
        Map<String, Number> removes = byKey(check.getBody().get("removes"));
        assertThat(removes.get("draftContracts").longValue()).isEqualTo(1);
        assertThat(removes.get("draftCheques").longValue()).isEqualTo(draftCheques);

        assertThat(call(admin, HttpMethod.DELETE, "/api/v1/properties/" + property.getId()).getStatusCode().value())
                .isEqualTo(200);
        assertThat(n("select count(*) from leases where id = ?", draft)).isZero();
        assertThat(n("select count(*) from cheques where lease_id = ?", draft)).isZero();
        assertThat(n("select count(*) from lease_lines where lease_id = ?", draft)).isZero();
        assertThat(footprint().values()).allMatch(v -> v == 0L);
    }

    @Test
    void deletingABuildingRemovesOnlyThatBuildingsUnits() {
        // A bay of the property attached to the tower's unit outlives the unit, detached.
        ParkingSpot towerBay = new ParkingSpot();
        towerBay.setTenantId(tenant);
        towerBay.setPropertyId(property.getId());
        towerBay.setSpotNumber("P-2");
        towerBay.setAttachedUnitId(unit201.getId());
        towerBay = spotRepo.save(towerBay);

        var check = call(admin, HttpMethod.GET, "/api/v1/buildings/" + towerB.getId() + "/delete-check");
        assertThat(check.getStatusCode().value()).isEqualTo(200);
        assertThat(byKey(check.getBody().get("removes")).get("units").longValue()).isEqualTo(1);

        assertThat(call(admin, HttpMethod.DELETE, "/api/v1/buildings/" + towerB.getId()).getStatusCode().value())
                .isEqualTo(200);
        assertThat(n("select count(*) from buildings where id = ?", towerB.getId())).isZero();
        assertThat(n("select count(*) from units where id = ?", unit201.getId())).isZero();
        // Everything else of the property stays.
        assertThat(n("select count(*) from buildings where id = ?", towerA.getId())).isEqualTo(1);
        assertThat(n("select count(*) from units where id in (?, ?)", unit101.getId(), unit102.getId())).isEqualTo(2);
        assertThat(n("select count(*) from properties where id = ?", property.getId())).isEqualTo(1);
        assertThat(n("select count(*) from parking_spots where id = ?", bay.getId())).isEqualTo(1);
        assertThat(n("select count(*) from parking_spots where id = ? and attached_unit_id is null and tenant_id = ?",
                towerBay.getId(), tenant)).isEqualTo(1);
        assertThat(n("select count(*) from accounts where tenant_id = ? and property_id = ?", tenant, property.getId()))
                .isEqualTo(propertyAccounts.size());
        assertThat(n("select count(*) from portfolio_audit_log where tenant_id = ? and entity_id = ? and action = 'DELETE'"
                + " and entity_type = 'BUILDING'", tenant, towerB.getId())).isEqualTo(1);
    }

    @Test
    void archiveHidesFromListsPickersAndDashboardAndUnarchiveRestores() {
        int propertiesBefore = ((Number) call(admin, HttpMethod.GET, "/api/v1/dashboard/summary").getBody()
                .get("totalProperties")).intValue();
        assertThat(listed(propertyList(admin, false), property.getId())).isTrue();

        // A building first: hidden from its property's list and the all-buildings picker.
        assertThat(call(admin, HttpMethod.POST, "/api/v1/buildings/" + towerB.getId() + "/archive").getStatusCode().value())
                .isEqualTo(200);
        assertThat(buildingList(admin, property.getId(), false)).extracting(b -> b.get("id"))
                .containsExactly(towerA.getId().toString());
        assertThat(buildingList(admin, property.getId(), true)).extracting(b -> b.get("id"))
                .contains(towerA.getId().toString(), towerB.getId().toString());

        var archived = call(admin, HttpMethod.POST, "/api/v1/properties/" + property.getId() + "/archive");
        assertThat(archived.getStatusCode().value()).isEqualTo(200);
        assertThat(archived.getBody().get("archivedAt")).isNotNull();
        assertThat(listed(propertyList(admin, false), property.getId())).isFalse();
        assertThat(listed(propertyList(admin, true), property.getId())).isTrue();
        assertThat(((Number) call(admin, HttpMethod.GET, "/api/v1/dashboard/summary").getBody()
                .get("totalProperties")).intValue()).isEqualTo(propertiesBefore - 1);
        // Still readable by id (reports and ledgers link to it).
        assertThat(call(admin, HttpMethod.GET, "/api/v1/properties/" + property.getId()).getStatusCode().value())
                .isEqualTo(200);

        // No new contract on an archived property's unit.
        asTenant();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> fx.draftLease(unit101, fx.renter(), today,
                        today.plusDays(10), today.plusDays(375), List.of(line("RENT", "60000"))))
                .hasMessageContaining("archived");
        done();

        assertThat(call(admin, HttpMethod.POST, "/api/v1/properties/" + property.getId() + "/unarchive")
                .getStatusCode().value()).isEqualTo(200);
        assertThat(call(admin, HttpMethod.POST, "/api/v1/buildings/" + towerB.getId() + "/unarchive")
                .getStatusCode().value()).isEqualTo(200);
        assertThat(listed(propertyList(admin, false), property.getId())).isTrue();
        assertThat(buildingList(admin, property.getId(), false)).hasSize(2);
        assertThat(((Number) call(admin, HttpMethod.GET, "/api/v1/dashboard/summary").getBody()
                .get("totalProperties")).intValue()).isEqualTo(propertiesBefore);

        assertThat(jdbc.queryForList("select action from portfolio_audit_log where tenant_id = ? order by performed_at, action",
                String.class, tenant)).containsExactlyInAnyOrder("ARCHIVE", "ARCHIVE", "UNARCHIVE", "UNARCHIVE");
    }

    @Test
    void aPropertyWithALiveContractCannotBeArchived() {
        asTenant();
        fx.postedLease(unit101, fx.renter(), today.minusDays(35), today.minusDays(30), today.plusDays(300),
                List.of(line("RENT", "60000")), 1, LeaseTestFixtures.nextChequeNumber());
        done();
        var res = call(admin, HttpMethod.POST, "/api/v1/properties/" + property.getId() + "/archive");
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("code")).isEqualTo("property.archiveBlocked");
        assertThat(n("select count(*) from properties where id = ? and archived_at is null", property.getId())).isEqualTo(1);
        // The empty tower can be.
        assertThat(call(admin, HttpMethod.POST, "/api/v1/buildings/" + towerB.getId() + "/archive").getStatusCode().value())
                .isEqualTo(200);
    }

    /**
     * An amenity or bay scoped to the deleted tower alone would read as "every tower"
     * once its scope rows cascade ({@code FacilityService.visible}): it is deactivated
     * instead, and the check says so. One scoped to another tower too keeps that scope.
     */
    @Test
    void deletingATowerDeactivatesAmenitiesAndBaysScopedOnlyToIt_neverWidensThem() {
        UUID gym = amenity("Gym", towerA);
        UUID lounge = amenity("Lounge", towerA, towerB);
        UUID pool = jdbc.queryForObject("select id from property_amenities where tenant_id = ? and name_en = 'Pool'",
                UUID.class, tenant);
        ParkingSpot shared = new ParkingSpot();
        shared.setTenantId(tenant);
        shared.setPropertyId(property.getId());
        shared.setSpotNumber("P-3");
        shared = spotRepo.save(shared);
        for (Building b : List.of(towerA, towerB)) {
            jdbc.update("insert into parking_spot_building_scopes (id, tenant_id, parking_spot_id, building_id) values (?,?,?,?)",
                    UUID.randomUUID(), tenant, shared.getId(), b.getId());
        }

        var check = call(admin, HttpMethod.GET, "/api/v1/buildings/" + towerA.getId() + "/delete-check");
        assertThat(check.getStatusCode().value()).isEqualTo(200);
        Map<String, Number> removes = byKey(check.getBody().get("removes"));
        assertThat(removes.get("amenitiesDeactivated")).as(String.valueOf(removes)).isNotNull();
        assertThat(removes.get("amenitiesDeactivated").longValue()).isEqualTo(1);
        assertThat(removes.get("parkingBaysDeactivated").longValue()).isEqualTo(1);

        var res = call(admin, HttpMethod.DELETE, "/api/v1/buildings/" + towerA.getId());
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(byKey(res.getBody().get("removed"))).containsEntry("amenitiesDeactivated", 1);

        assertThat(active("property_amenities", gym)).as("tower-only amenity").isFalse();
        assertThat(n("select count(*) from amenity_building_scopes where amenity_id = ?", gym)).isZero();
        assertThat(active("property_amenities", lounge)).as("amenity of another tower too").isTrue();
        assertThat(jdbc.queryForList("select building_id from amenity_building_scopes where amenity_id = ?", UUID.class, lounge))
                .containsExactly(towerB.getId());
        assertThat(active("property_amenities", pool)).as("property-wide amenity").isTrue();
        assertThat(active("parking_spots", bay.getId())).as("tower-only bay").isFalse();
        assertThat(active("parking_spots", shared.getId())).as("bay of another tower too").isTrue();
    }

    /** Archive is refused while a draft exists: the draft could still be posted onto a hidden property. */
    @Test
    void aDraftContractBlocksArchiveAndTheCheckSaysSo() {
        asTenant();
        fx.draftLease(unit101, fx.renter(), today, today.plusDays(10), today.plusDays(375), List.of(line("RENT", "60000")));
        done();

        var check = call(admin, HttpMethod.GET, "/api/v1/properties/" + property.getId() + "/delete-check");
        assertThat(byKey(check.getBody().get("archiveBlockers"))).containsEntry("draftContracts", 1);

        var res = call(admin, HttpMethod.POST, "/api/v1/properties/" + property.getId() + "/archive");
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("code")).isEqualTo("property.archiveBlocked");
        assertThat(call(admin, HttpMethod.POST, "/api/v1/buildings/" + towerA.getId() + "/archive").getStatusCode().value())
                .isEqualTo(400);
        assertThat(n("select count(*) from properties where id = ? and archived_at is null", property.getId())).isEqualTo(1);
        assertThat(n("select count(*) from buildings where id = ? and archived_at is null", towerA.getId())).isEqualTo(1);
        // The tower without the draft can be.
        assertThat(call(admin, HttpMethod.POST, "/api/v1/buildings/" + towerB.getId() + "/archive").getStatusCode().value())
                .isEqualTo(200);
    }

    /** P0: another organisation's property or building is a 404 on every door, and none of its rows move. */
    @Test
    void anotherTenantsIdIs404AndTheirDataIsUntouched() {
        UUID other = http.tenant("SafeDelete-other-");
        Property theirs = http.property("Test Property");
        Building theirTower = building(theirs, "Tower A", other);
        TenantContextHolder.clear();
        long theirAccounts = n("select count(*) from accounts where tenant_id = ? and property_id = ?", other, theirs.getId());

        for (String path : List.of("/api/v1/properties/" + theirs.getId(), "/api/v1/buildings/" + theirTower.getId())) {
            assertThat(call(admin, HttpMethod.GET, path + "/delete-check").getStatusCode().value()).as(path).isEqualTo(404);
            assertThat(call(admin, HttpMethod.DELETE, path).getStatusCode().value()).as(path).isEqualTo(404);
            assertThat(call(admin, HttpMethod.POST, path + "/archive").getStatusCode().value()).as(path).isEqualTo(404);
            assertThat(call(admin, HttpMethod.POST, path + "/unarchive").getStatusCode().value()).as(path).isEqualTo(404);
        }
        assertThat(n("select count(*) from properties where id = ? and archived_at is null", theirs.getId())).isEqualTo(1);
        assertThat(n("select count(*) from buildings where id = ? and archived_at is null", theirTower.getId())).isEqualTo(1);
        assertThat(n("select count(*) from accounts where tenant_id = ? and property_id = ?", other, theirs.getId()))
                .isEqualTo(theirAccounts);
        assertThat(n("select count(*) from portfolio_audit_log where tenant_id = ?", other)).isZero();
        assertThat(n("select count(*) from portfolio_audit_log where entity_id in (?, ?)", theirs.getId(), theirTower.getId()))
                .isZero();
    }

    @Test
    void onlyAdminsMayCheckDeleteArchiveOrUnarchive() {
        for (UserRole role : List.of(UserRole.PROPERTY_MANAGER, UserRole.ACCOUNTANT)) {
            User who = http.user(tenant, role);
            if (role == UserRole.PROPERTY_MANAGER) {
                jdbc.update("insert into user_property_assignments (id, user_id, property_id) values (?, ?, ?)",
                        UUID.randomUUID(), who.getId(), property.getId());
            }
            for (String path : List.of("/api/v1/properties/" + property.getId(), "/api/v1/buildings/" + towerB.getId())) {
                assertThat(http.status(who, HttpMethod.GET, path + "/delete-check")).as(role + " " + path).isEqualTo(403);
                assertThat(http.status(who, HttpMethod.DELETE, path)).as(role + " " + path).isEqualTo(403);
                assertThat(http.status(who, HttpMethod.POST, path + "/archive")).as(role + " " + path).isEqualTo(403);
                assertThat(http.status(who, HttpMethod.POST, path + "/unarchive")).as(role + " " + path).isEqualTo(403);
            }
        }
        assertThat(n("select count(*) from properties where id = ? and archived_at is null", property.getId())).isEqualTo(1);
        assertThat(n("select count(*) from buildings where id = ?", towerB.getId())).isEqualTo(1);
    }
}
