package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.FacilityService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.BookingRequest;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.BookingRequestRepository;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client demo 2026-12-01: parking bay types (handicap, visitor, EV charging) and
 * editing a bay's attached unit after it was created.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ParkingSpotTypesIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired ParkingSpotRepository spotRepo;
    @Autowired BookingRequestRepository bookingRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired BuildingRepository buildingRepo;
    @Autowired FacilityService facilityService;
    @Autowired com.datagami.rentaxis.core.service.PortfolioTemplateService templates;

    private CrossTenantHttp http;
    private UUID tenantId;
    private Property property;
    private UUID towerA;
    private Unit unit1;
    private Unit unit2;
    private User admin;
    private User renter;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenantId = http.tenant("PType-");
        property = http.property("Creek View");
        Building b = new Building();
        b.setProperty(property);
        b.setNameEn("Tower A");
        towerA = buildingRepo.save(b).getId();
        unit1 = unit("101", b);
        unit2 = unit("102", b);
        admin = http.admin(tenantId);
        renter = http.user(tenantId, UserRole.RENTER);
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private Unit unit(String number, Building b) {
        Unit u = new Unit();
        u.setProperty(property);
        u.setBuilding(b);
        u.setUnitNumber(number);
        return unitRepo.save(u);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> create(Map<String, Object> extra) {
        Map<String, Object> body = new HashMap<>();
        body.put("propertyId", property.getId());
        body.put("spotNumber", "B-" + UUID.randomUUID().toString().substring(0, 5));
        body.putAll(extra);
        return http.call(admin, HttpMethod.POST, "/api/v1/parking-spots", body);
    }

    @SuppressWarnings("rawtypes")
    private ResponseEntity<Map> update(Object id, Map<String, Object> body) {
        return http.call(admin, HttpMethod.PUT, "/api/v1/parking-spots/" + id, body);
    }

    private void book(UUID spotId, BookingRequestStatus status) {
        BookingRequest b = new BookingRequest();
        b.setTenantId(tenantId);
        b.setPropertyId(property.getId());
        b.setResourceType(BookingResourceType.PARKING_SPOT);
        b.setParkingSpotId(spotId);
        b.setUnitId(unit1.getId());
        b.setRenterUserId(renter.getId());
        b.setStatus(status);
        bookingRepo.save(b);
    }

    private ParkingSpot reload(Object id) {
        return spotRepo.findById(UUID.fromString(id.toString())).orElseThrow();
    }

    @Test
    void theThreeTypesRoundTripThroughCreateBulkEditAndList() {
        var created = create(Map.of("handicap", true, "evCharging", true));
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(created.getBody()).containsEntry("handicap", true).containsEntry("visitor", false)
                .containsEntry("evCharging", true).containsEntry("covered", true);
        Object id = created.getBody().get("id");

        var edited = update(id, Map.of("handicap", false, "visitor", true));
        assertThat(edited.getStatusCode().value()).isEqualTo(200);
        assertThat(edited.getBody()).containsEntry("handicap", false).containsEntry("visitor", true)
                .containsEntry("evCharging", true);   // not sent = unchanged
        ParkingSpot saved = reload(id);
        assertThat(saved.isHandicap()).isFalse();
        assertThat(saved.isVisitor()).isTrue();
        assertThat(saved.isEvCharging()).isTrue();

        Map<String, Object> bulk = new HashMap<>();
        bulk.put("propertyId", property.getId());
        bulk.put("spotNumbers", List.of("V-1", "V-2"));
        bulk.put("visitor", true);
        bulk.put("covered", false);
        var bulkRes = http.request(admin, HttpMethod.POST, "/api/v1/parking-spots/bulk")
                .contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(bulk)
                .retrieve().toEntity(List.class);
        assertThat(bulkRes.getStatusCode().value()).isEqualTo(201);
        for (Object row : bulkRes.getBody()) {
            assertThat((Map<Object, Object>) row).containsEntry("visitor", true).containsEntry("handicap", false)
                    .containsEntry("evCharging", false).containsEntry("covered", false);
        }

        var list = http.call(admin, HttpMethod.GET, "/api/v1/parking-spots?propertyId=" + property.getId() + "&size=50", null);
        List<?> content = (List<?>) list.getBody().get("content");
        assertThat(content).hasSize(3);
        assertThat(content.stream().map(r -> (Object) ((Map<?, ?>) r).get("visitor")).toList()).containsOnly((Object) true);
    }

    @Test
    void visitorBaysAreNotOfferedToTenantsNorCountedFree() {
        Object free = create(Map.of("evCharging", true)).getBody().get("id");
        Object visitor = create(Map.of("visitor", true, "handicap", true)).getBody().get("id");
        Map<String, Object> attachedBody = new HashMap<>();
        attachedBody.put("attachedUnitId", unit1.getId());
        create(attachedBody);

        TenantContextHolder.setTenantId(tenantId);
        Unit u = unitRepo.findWithPlaceByTenantIdAndId(tenantId, unit1.getId()).orElseThrow();
        List<UUID> offered = facilityService.visibleFacilities(tenantId, u).parkingSpots().stream()
                .map(ParkingSpot::getId).toList();
        assertThat(offered).containsExactly(UUID.fromString(free.toString()));
        assertThat(facilityService.parkingSpotVisibleToUnit(reload(visitor), u)).isFalse();
        TenantContextHolder.clear();

        var summary = http.call(admin, HttpMethod.GET, "/api/v1/parking-spots/summary?propertyId=" + property.getId(), null);
        assertThat(summary.getBody()).containsEntry("total", 3).containsEntry("attached", 1).containsEntry("free", 1)
                .containsEntry("visitor", 1).containsEntry("handicap", 1).containsEntry("evCharging", 1);

        var byBuilding = http.request(admin, HttpMethod.GET,
                        "/api/v1/parking-spots/summary/buildings?propertyId=" + property.getId())
                .retrieve().toEntity(List.class);
        assertThat(byBuilding.getStatusCode().value()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = byBuilding.getBody();
        // Tower A holds the attached bay; the two unscoped bays are in the "all towers" row.
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("buildingId", towerA.toString()).containsEntry("total", 1)
                .containsEntry("attached", 1).containsEntry("available", 0);
        assertThat(rows.get(1)).containsEntry("buildingId", null).containsEntry("total", 2)
                .containsEntry("available", 1).containsEntry("visitor", 1).containsEntry("handicap", 1)
                .containsEntry("evCharging", 1);
    }

    @Test
    void aBayATenantWasPromisedCannotBecomeAVisitorBay() {
        Object id = create(Map.of()).getBody().get("id");
        book(UUID.fromString(id.toString()), BookingRequestStatus.PENDING);

        var res = update(id, Map.of("visitor", true, "handicap", true));
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("code")).isEqualTo("parking.visitorHasBookings");
        ParkingSpot after = reload(id);
        assertThat(after.isVisitor()).isFalse();
        assertThat(after.isHandicap()).isFalse(); // the whole edit is refused
    }

    @Test
    void theAttachedUnitCanBeChangedOrClearedAfterCreation() {
        Map<String, Object> body = new HashMap<>();
        body.put("attachedUnitId", unit1.getId());
        body.put("buildingIds", List.of(towerA));
        Object id = create(body).getBody().get("id");
        assertThat(reload(id).getAttachedUnitId()).isEqualTo(unit1.getId());

        Map<String, Object> move = new HashMap<>();
        move.put("setAttachment", true);
        move.put("attachedUnitId", unit2.getId());
        var moved = update(id, move);
        assertThat(moved.getStatusCode().value()).isEqualTo(200);
        assertThat(moved.getBody()).containsEntry("attachedUnitNumber", "102");
        assertThat(reload(id).getAttachedUnitId()).isEqualTo(unit2.getId());

        Map<String, Object> clear = new HashMap<>();
        clear.put("setAttachment", true);
        clear.put("attachedUnitId", null);
        clear.put("evCharging", true);
        var cleared = update(id, clear);
        assertThat(cleared.getStatusCode().value()).isEqualTo(200);
        ParkingSpot after = reload(id);
        assertThat(after.getAttachedUnitId()).isNull();
        assertThat(after.isEvCharging()).isTrue();
    }

    @Test
    void attachingABayWithABookingIsRefusedAndLeavesItAsItWas() {
        Object id = create(Map.of()).getBody().get("id");
        book(UUID.fromString(id.toString()), BookingRequestStatus.APPROVED);

        Map<String, Object> attach = new HashMap<>();
        attach.put("setAttachment", true);
        attach.put("attachedUnitId", unit1.getId());
        attach.put("level", "B2");
        var res = update(id, attach);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("code")).isEqualTo("parking.attachHasBookings");
        ParkingSpot after = reload(id);
        assertThat(after.getAttachedUnitId()).isNull();
        assertThat(after.getLevel()).isNull();
    }

    @Test
    void bothPortfolioTemplatesCarryTheTypeColumnsOnTheParkingSheet() throws Exception {
        for (byte[] template : List.of(templates.generateTemplate(), templates.generateCutOverTemplate())) {
            try (var wb = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(template))) {
                var header = wb.getSheet("Parking").getRow(0);
                assertThat(List.of(6, 7, 8).stream().map(i -> header.getCell(i).getStringCellValue()).toList())
                        .containsExactly("Handicap", "Visitor", "EvCharging");
            }
        }
    }

    @Test
    void aVisitorBayIsNeverAUnitsParking() {
        // Attaching a visitor bay is refused, from the edit form and at creation.
        Object visitorBay = create(Map.of("visitor", true)).getBody().get("id");
        Map<String, Object> attach = new HashMap<>();
        attach.put("setAttachment", true);
        attach.put("attachedUnitId", unit1.getId());
        var res = update(visitorBay, attach);
        assertThat(res.getStatusCode().value()).isEqualTo(400);
        assertThat(res.getBody().get("code")).isEqualTo("parking.attachVisitor");
        assertThat(reload(visitorBay).getAttachedUnitId()).isNull();

        Map<String, Object> both = new HashMap<>();
        both.put("visitor", true);
        both.put("attachedUnitId", unit1.getId());
        var created = create(both);
        assertThat(created.getStatusCode().value()).isEqualTo(400);
        assertThat(created.getBody().get("code")).isEqualTo("parking.attachVisitor");

        // Ticking Visitor on an attached bay is refused; detaching in the same edit is fine.
        Map<String, Object> attached = new HashMap<>();
        attached.put("attachedUnitId", unit2.getId());
        Object bay = create(attached).getBody().get("id");
        var tick = update(bay, Map.of("visitor", true));
        assertThat(tick.getStatusCode().value()).isEqualTo(400);
        assertThat(tick.getBody().get("code")).isEqualTo("parking.visitorAttached");
        assertThat(reload(bay).isVisitor()).isFalse();

        Map<String, Object> detachAndTick = new HashMap<>();
        detachAndTick.put("setAttachment", true);
        detachAndTick.put("attachedUnitId", null);
        detachAndTick.put("visitor", true);
        var ok = update(bay, detachAndTick);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(reload(bay).isVisitor()).isTrue();
        assertThat(reload(bay).getAttachedUnitId()).isNull();
    }
}
