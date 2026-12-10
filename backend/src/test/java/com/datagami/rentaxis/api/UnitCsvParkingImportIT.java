package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.service.UnitCsvImportService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.ParkingSpot;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.ParkingSpotBuildingScopeRepository;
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
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Client demo 2026-12-01: the Units tab's CSV upload reads an optional Building,
 * ParkingSpots and DewaPremiseNo column, and its sample is downloadable again. Old
 * files without the new columns keep importing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UnitCsvParkingImportIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired BuildingRepository buildingRepo;
    @Autowired ParkingSpotRepository spotRepo;
    @Autowired ParkingSpotBuildingScopeRepository scopeRepo;
    @Autowired UnitRepository unitRepo;
    @Autowired JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private UUID tenantId;
    private UUID propertyId;
    private Property project;
    private UUID towerA;
    private UUID towerB;
    private User admin;
    private UUID otherTenantProperty;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        http.tenant("Csv-other-");
        otherTenantProperty = http.property("Other Project").getId();

        tenantId = http.tenant("Csv-");
        Property p = http.property("Harbour Point");
        project = p;
        propertyId = p.getId();
        towerA = building(p, "Tower A");
        towerB = building(p, "Tower B");
        // A free bay the project already has, and one attached to an existing unit.
        spot("P-9", null);
        Unit existing = new Unit();
        existing.setProperty(p);
        existing.setUnitNumber("900");
        existing = unitRepo.save(existing);
        spot("P-TAKEN", existing.getId());
        admin = http.admin(tenantId);
        TenantContextHolder.clear();
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private UUID building(Property p, String name) {
        Building b = new Building();
        b.setProperty(p);
        b.setNameEn(name);
        return buildingRepo.save(b).getId();
    }

    private void spot(String number, UUID attachedUnitId) {
        ParkingSpot s = new ParkingSpot();
        s.setTenantId(tenantId);
        s.setPropertyId(propertyId);
        s.setSpotNumber(number);
        s.setAttachedUnitId(attachedUnitId);
        spotRepo.save(s);
    }

    /** The upload's status and body: the saved units (a list) on 200, an error object otherwise. */
    private record Upload(int status, Object body) {
        int getStatusCode() { return status; }

        @SuppressWarnings("unchecked")
        List<Object> errors() { return (List<Object>) ((Map<String, Object>) body).get("errors"); }
    }

    private Upload upload(UUID property, UUID building, String csv) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(csv.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "units.csv"; }
        });
        form.add("propertyId", property.toString());
        if (building != null) form.add("buildingId", building.toString());
        ResponseEntity<Object> res = http.request(admin, HttpMethod.POST, "/api/v1/units/bulk")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Object.class);
        return new Upload(res.getStatusCode().value(), res.getBody());
    }

    private Map<String, ParkingSpot> bays() {
        TenantContextHolder.setTenantId(tenantId);
        try {
            return spotRepo.findByTenantIdAndPropertyIdOrderByCreatedAtAsc(tenantId, propertyId).stream()
                    .collect(Collectors.toMap(ParkingSpot::getSpotNumber, s -> s));
        } finally {
            TenantContextHolder.clear();
        }
    }

    private Map<String, Map<String, Object>> units() {
        return jdbc.queryForList("select id, unit_number, building_id, dewa_premise_number, size_sqft from units"
                        + " where tenant_id = ? and property_id = ?", tenantId, propertyId).stream()
                .collect(Collectors.toMap(r -> (String) r.get("unit_number"), r -> r));
    }

    private long unitCount() {
        return jdbc.queryForObject("select count(*) from units where tenant_id = ? and property_id = ?",
                Long.class, tenantId, propertyId);
    }

    private List<UUID> scopeOf(ParkingSpot s) {
        return jdbc.queryForList("select building_id from parking_spot_building_scopes where parking_spot_id = ?",
                UUID.class, s.getId());
    }

    @Test
    void parkingColumnCreatesNewBaysAndAttachesExistingOnes() {
        var res = upload(propertyId, null, """
                Building,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots,DewaPremiseNo
                Tower A,101,BHK1,850,60000,VACANT,P-1;P-2,123456789
                tower b,201,STUDIO,450,35000,VACANT,P-9,
                ,G01,RETAIL,2000,150000,VACANT,,
                """);

        assertThat(res.getStatusCode()).as(String.valueOf(res.body())).isEqualTo(200);
        Map<String, Map<String, Object>> units = units();
        assertThat(units).containsKeys("101", "201", "G01");
        assertThat(units.get("101").get("building_id")).isEqualTo(towerA);
        assertThat(units.get("201").get("building_id")).isEqualTo(towerB);
        assertThat(units.get("G01").get("building_id")).isNull();
        assertThat(units.get("101").get("dewa_premise_number")).isEqualTo("123456789");

        Map<String, ParkingSpot> bays = bays();
        UUID u101 = (UUID) units.get("101").get("id");
        UUID u201 = (UUID) units.get("201").get("id");
        assertThat(bays.get("P-1").getAttachedUnitId()).isEqualTo(u101);
        assertThat(bays.get("P-2").getAttachedUnitId()).isEqualTo(u101);
        assertThat(scopeOf(bays.get("P-1"))).containsExactly(towerA);
        assertThat(bays.get("P-9").getAttachedUnitId()).isEqualTo(u201);
        assertThat(bays).hasSize(4);
    }

    @Test
    void anUnknownBuildingIsARowErrorAndNothingIsSaved() {
        var res = upload(propertyId, null, """
                Building,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots
                Tower A,101,BHK1,850,60000,VACANT,P-1
                Tower Z,102,BHK1,850,60000,VACANT,P-2
                """);

        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors())
                .containsExactly("Row 3: Building 'Tower Z' is not in this project");
        assertThat(unitCount()).isEqualTo(1); // only the fixture's unit 900
        assertThat(bays()).containsOnlyKeys("P-9", "P-TAKEN");
    }

    @Test
    void aBayTwiceInTheFileOrAttachedElsewhereIsARowErrorNamingTheRow() {
        var res = upload(propertyId, towerA, """
                UnitNumber,UnitType,ParkingSpots
                101,BHK1,P-1
                102,BHK1,P-1
                103,BHK1,P-TAKEN
                104,BHK1,P-5;P-5
                """);

        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).containsExactly(
                "Row 5: Parking bay 'P-5' is listed twice on this row");
        // Row-local problems are reported first; fix them and the file-wide ones follow.
        res = upload(propertyId, towerA, """
                UnitNumber,UnitType,ParkingSpots
                101,BHK1,P-1
                102,BHK1,P-1
                103,BHK1,P-TAKEN
                """);
        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).containsExactly(
                "Row 3: Parking bay 'P-1' is listed twice in this file (also row 2)",
                "Row 4: Parking bay 'P-TAKEN' is already attached to another unit; detach it on the Parking tab first");
        assertThat(unitCount()).isEqualTo(1);
        assertThat(bays()).containsOnlyKeys("P-9", "P-TAKEN");
    }

    @Test
    void aUnitClashAndAParkingProblemAreReportedTogether() {
        var res = upload(propertyId, null, """
                Building,UnitNumber,ParkingSpots
                Tower A,101,P-TAKEN
                Tower A,101,
                """);
        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).containsExactly(
                "Row 2: Parking bay 'P-TAKEN' is already attached to another unit; detach it on the Parking tab first",
                "Row 3: Unit 101 is listed twice in this file (also row 2)");
        assertThat(unitCount()).isEqualTo(1);
    }

    @Test
    void anOldFileWithoutTheNewColumnsStillImportsIntoThePickedBuilding() {
        var res = upload(propertyId, towerB, """
                unitNumber,type,sizeSqft,expectedRent,status
                301,BHK2,1200,85000,VACANT
                302,STUDIO,,,
                """);
        assertThat(res.getStatusCode()).isEqualTo(200);
        Map<String, Map<String, Object>> units = units();
        assertThat(units.get("301").get("building_id")).isEqualTo(towerB);
        assertThat(units.get("302").get("building_id")).isEqualTo(towerB);
        assertThat(bays()).containsOnlyKeys("P-9", "P-TAKEN");
    }

    @Test
    void anotherOrganisationsProjectIs404EvenWithTheNewColumns() {
        var res = upload(otherTenantProperty, null, """
                Building,UnitNumber,ParkingSpots
                Tower A,101,P-1
                """);
        assertThat(res.getStatusCode()).isEqualTo(404);
    }

    @Test
    void theSampleIsDownloadableAndEveryColumnIsReadByName() throws Exception {
        var res = http.request(admin, HttpMethod.GET, "/api/v1/units/import/template")
                .retrieve().toEntity(String.class);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Content-Disposition")).contains("units-import-sample.csv");
        String header = res.getBody().lines().findFirst().orElseThrow();
        assertThat(header).isEqualTo(
                "Building,UnitNumber,UnitType,Size,AreaUnit,ExpectedRent,Status,ParkingSpots,DewaPremiseNo");
        var parsed = UnitCsvImportService.parse(new java.io.ByteArrayInputStream(
                res.getBody().getBytes(StandardCharsets.UTF_8)));
        assertThat(parsed.errors()).isEmpty();
        assertThat(parsed.rows()).hasSize(4);
        assertThat(parsed.rows().get(1).parkingSpots()).containsExactly("P-102", "P-103");
        assertThat(parsed.rows().get(0).building()).isEqualTo("Tower A");
        // PR #524 review: the sample's SQM row is converted to square feet.
        assertThat(parsed.rows().get(2).unit().getAreaUnit())
                .isEqualTo(com.datagami.rentaxis.domain.entity.enums.AreaUnit.SQM);
        assertThat(parsed.rows().get(2).unit().getSizeSqft()).isEqualByComparingTo("452.08");

        // The sample imports as it stands into a project with those two towers.
        var imported = upload(propertyId, null, res.getBody());
        assertThat(imported.getStatusCode()).as(String.valueOf(imported.body())).isEqualTo(200);
        assertThat(bays()).containsKeys("P-101", "P-102", "P-103");
    }

    /** PR #524 review: the project import CSV takes an optional AreaUnit column; SQM is stored as square feet. */
    @Test
    void theProjectImportCsvReadsAnAreaUnitColumn() {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        String csv = """
                BuildingName,UnitNumber,UnitType,Size,ExpectedRent,Status,AreaUnit
                ,101,BHK1,79,60000,VACANT,SQM
                ,102,BHK1,850,60000,VACANT,
                """;
        form.add("file", new ByteArrayResource(csv.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "project.csv"; }
        });
        form.add("nameEn", "Imported With Area Units");
        form.add("emirate", "DUBAI");
        @SuppressWarnings("rawtypes")
        ResponseEntity<Map> res = http.request(admin, HttpMethod.POST, "/api/v1/properties/import")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as(String.valueOf(res.getBody())).isEqualTo(200);
        UUID newProperty = UUID.fromString((String) res.getBody().get("propertyId"));
        assertThat(jdbc.queryForList("select unit_number || ' ' || size_sqft || ' ' || area_unit from units"
                + " where property_id = ? order by unit_number", String.class, newProperty))
                .containsExactly("101 850.35 SQM", "102 850.00 SQFT");

        form.set("nameEn", "Refused Area Unit");
        form.set("file", new ByteArrayResource("""
                BuildingName,UnitNumber,UnitType,Size,ExpectedRent,Status,AreaUnit
                ,101,BHK1,79,60000,VACANT,acres
                """.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "project.csv"; }
        });
        @SuppressWarnings("rawtypes")
        ResponseEntity<Map> refused = http.request(admin, HttpMethod.POST, "/api/v1/properties/import")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Map.class);
        assertThat(String.valueOf(refused.getBody())).contains("Row 2: AreaUnit 'acres' is not SQFT or SQM (blank is SQFT)");
    }

    @Test
    void theProjectImportCsvCreatesTheParkingColumnsBaysToo() {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        String csv = """
                BuildingName,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots,DewaPremiseNo
                Tower A,101,BHK1,850,60000,VACANT,A-1;A-2,987654321
                ,V01,BHK3,4000,300000,VACANT
                """;
        form.add("file", new ByteArrayResource(csv.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "project.csv"; }
        });
        form.add("nameEn", "Imported With Parking");
        form.add("emirate", "DUBAI");
        @SuppressWarnings("rawtypes")
        ResponseEntity<Map> res = http.request(admin, HttpMethod.POST, "/api/v1/properties/import")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as(String.valueOf(res.getBody())).isEqualTo(200);
        assertThat(res.getBody().get("parkingSpotsCreated")).isEqualTo(2);
        UUID newProperty = UUID.fromString((String) res.getBody().get("propertyId"));
        UUID unit101 = jdbc.queryForObject("select id from units where property_id = ? and unit_number = '101'",
                UUID.class, newProperty);
        assertThat(jdbc.queryForObject("select dewa_premise_number from units where id = ?", String.class, unit101))
                .isEqualTo("987654321");
        assertThat(jdbc.queryForList("select spot_number from parking_spots where property_id = ? and attached_unit_id = ?"
                + " order by spot_number", String.class, newProperty, unit101)).containsExactly("A-1", "A-2");

        // A bay twice in the file is a row error, and nothing is created.
        form.set("nameEn", "Refused With Parking");
        form.set("file", new ByteArrayResource("""
                BuildingName,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots
                Tower A,101,BHK1,850,60000,VACANT,B-1
                Tower A,102,BHK1,850,60000,VACANT,B-1
                """.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "project.csv"; }
        });
        @SuppressWarnings("rawtypes")
        ResponseEntity<Map> refused = http.request(admin, HttpMethod.POST, "/api/v1/properties/import")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Map.class);
        assertThat(refused.getStatusCode().value()).isEqualTo(400);
        assertThat((List<Object>) refused.getBody().get("errors"))
                .containsExactly("Row 3: Parking bay 'B-1' is listed twice in this file (also row 2)");
        assertThat(jdbc.queryForObject("select count(*) from properties where tenant_id = ? and name_en = ?",
                Long.class, tenantId, "Refused With Parking")).isZero();
    }

    // ---- review of #504 ----

    @Test
    void anUnknownHeaderRefusesTheFileNamingItAndTheAcceptedNames() {
        var res = upload(propertyId, null, """
                Building,UnitNumber,Size (m2),Notes
                Tower A,101,80,x
                """);
        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).hasSize(1);
        assertThat((String) res.errors().getFirst())
                .startsWith("Unknown columns in the header: Size (m2), Notes. Accepted columns: Building, UnitNumber");
        assertThat(unitCount()).isEqualTo(1);
    }

    @Test
    void friendlyHeaderNamesAreReadByName() {
        var res = upload(propertyId, towerA, """
                UnitNumber,Type,Size (sqft),Rent (AED),Status
                501,BHK1,850,60000,VACANT
                """);
        assertThat(res.getStatusCode()).as(String.valueOf(res.body())).isEqualTo(200);
        assertThat(((Number) units().get("501").get("size_sqft")).intValue()).isEqualTo(850);
        assertThat(jdbc.queryForObject("select expected_rent from units where unit_number = '501' and property_id = ?",
                java.math.BigDecimal.class, propertyId)).isEqualByComparingTo("60000");
    }

    @Test
    void anOlderFilesExtraTrailingColumnsAreStillIgnored() {
        var res = upload(propertyId, towerB, """
                unitNumber,type,sizeSqft,expectedRent,status,notes,more
                601,BHK1,850,60000,VACANT,P-1,Tower A
                """);
        assertThat(res.getStatusCode()).as(String.valueOf(res.body())).isEqualTo(200);
        assertThat(units().get("601").get("building_id")).isEqualTo(towerB);
        assertThat(bays()).containsOnlyKeys("P-9", "P-TAKEN");
    }

    @Test
    void aQuotedBuildingNameMayHoldACommaAndAnUnknownBuildingIsNotAlsoAUnitClash() {
        TenantContextHolder.setTenantId(tenantId);
        UUID block = building(project, "Tower A, Block 1");
        TenantContextHolder.clear();
        var res = upload(propertyId, null, """
                Building,UnitNumber,ParkingSpots
                "Tower A, Block 1",701,"Q-1;Q-2"
                """);
        assertThat(res.getStatusCode()).as(String.valueOf(res.body())).isEqualTo(200);
        assertThat(units().get("701").get("building_id")).isEqualTo(block);
        assertThat(bays()).containsKeys("Q-1", "Q-2");

        // 900 exists without a building; on an unknown building it is only the building error.
        res = upload(propertyId, null, """
                Building,UnitNumber
                Tower Z,900
                """);
        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).containsExactly("Row 2: Building 'Tower Z' is not in this project");
    }

    @Test
    void aVisitorBayCannotBeAttachedFromTheCsv() {
        TenantContextHolder.setTenantId(tenantId);
        ParkingSpot v = new ParkingSpot();
        v.setTenantId(tenantId);
        v.setPropertyId(propertyId);
        v.setSpotNumber("VIS-1");
        v.setVisitor(true);
        spotRepo.save(v);
        TenantContextHolder.clear();
        var res = upload(propertyId, towerA, """
                UnitNumber,ParkingSpots
                801,VIS-1
                """);
        assertThat(res.getStatusCode()).isEqualTo(400);
        assertThat(res.errors()).containsExactly(
                "Row 2: Parking bay 'VIS-1' is a visitor bay and cannot be attached to a unit");
        assertThat(unitCount()).isEqualTo(1);
    }

    @Test
    void theProjectCsvReadsParkingOnlyWhereTheHeaderNamesIt() {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource("""
                BuildingName,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,Notes,Remarks
                "Tower A, Block 1",101,BHK1,850,60000,VACANT,P-1,123456789
                """.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "project.csv"; }
        });
        form.add("nameEn", "Old Layout With Notes");
        form.add("emirate", "DUBAI");
        @SuppressWarnings("rawtypes")
        ResponseEntity<Map> res = http.request(admin, HttpMethod.POST, "/api/v1/properties/import")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(Map.class);
        assertThat(res.getStatusCode().value()).as(String.valueOf(res.getBody())).isEqualTo(200);
        assertThat(res.getBody().get("parkingSpotsCreated")).isEqualTo(0);
        UUID newProperty = UUID.fromString((String) res.getBody().get("propertyId"));
        assertThat(jdbc.queryForObject("select count(*) from parking_spots where property_id = ?", Long.class, newProperty))
                .isZero();
        assertThat(jdbc.queryForObject("select name_en from buildings where property_id = ?", String.class, newProperty))
                .isEqualTo("Tower A, Block 1");
        assertThat(jdbc.queryForObject("select dewa_premise_number from units where property_id = ?", String.class,
                newProperty)).isNull();
    }
}
