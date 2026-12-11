package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.AccountService;
import com.datagami.rentaxis.core.service.ledger.PropertyAccountService;
import com.datagami.rentaxis.core.service.PropertyService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Building;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.testsupport.CrossTenantHttp.ref;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ruling 10 Dec 2026 for the Units CSV, end to end over HTTP: an existing unit number is
 * that unit, reused unchanged with its differences listed; the upload is previewed first
 * and Approve applies the previewed plan, once, and only while it still holds.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@SuppressWarnings({"unchecked", "rawtypes"})
class UnitCsvPreviewIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired AccountService accountService;
    @Autowired PropertyAccountService propertyAccountService;
    @Autowired PropertyService propertyService;
    @Autowired BuildingRepository buildingRepo;
    @Autowired JdbcTemplate jdbc;

    private CrossTenantHttp http;
    private UUID tenant;
    private User admin;
    private UUID propertyId;
    private UUID tower;

    /** Two existing units, one existing free bay, one bay attached to U-1. */
    private static final String FILE = """
            unitNumber,type,sizeSqft,expectedRent,status,building,parkingSpots
            U-1,BHK1,850,60000,VACANT,Tower A,P-1
            u-2 ,STUDIO,,45000,,Tower A,P-FREE
            U-3,BHK2,1200,80000,VACANT,Tower A,P-NEW
            U-4,BHK1,,,,Tower A,
            """;

    @BeforeEach
    void setUp() {
        http = new CrossTenantHttp(port, orgRepo, userRepo, accountService, propertyAccountService, propertyService);
        tenant = http.tenant("CsvPreview-");
        Property p = http.property("Preview Heights");
        propertyId = p.getId();
        Building b = new Building();
        b.setProperty(p);
        b.setNameEn("Tower A");
        tower = buildingRepo.save(b).getId();
        admin = http.admin(tenant);
        TenantContextHolder.clear();
        assertThat(addUnit("U-1", "50000").getStatusCode().value()).isEqualTo(200);
        assertThat(addUnit("U-2", "45000").getStatusCode().value()).isEqualTo(200);
        UUID u1 = unitId("U-1");
        bay("P-1", u1);
        bay("P-FREE", null);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private ResponseEntity<Map> addUnit(String number, String rent) {
        Map<String, Object> b = new HashMap<>();
        b.put("unitNumber", number);
        b.put("type", "BHK1");
        b.put("expectedRent", rent);
        b.put("property", ref(propertyId));
        b.put("building", ref(tower));
        return http.call(admin, HttpMethod.POST, "/api/v1/units", b);
    }

    private void bay(String number, UUID attachedUnit) {
        jdbc.update("insert into parking_spots (id, tenant_id, property_id, spot_number, attached_unit_id)"
                        + " values (?, ?, ?, ?, ?)",
                UUID.randomUUID(), tenant, propertyId, number, attachedUnit);
    }

    private UUID unitId(String number) {
        return jdbc.queryForObject("select id from units where tenant_id = ? and unit_number = ?", UUID.class, tenant, number);
    }

    private Map<String, Long> counts() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String t : List.of("properties", "buildings", "units", "renters", "leases", "cheques",
                "journal_entries", "import_batches", "parking_spots")) {
            out.put(t, jdbc.queryForObject("select count(*) from " + t + " where tenant_id = ?", Long.class, tenant));
        }
        out.put("attached", jdbc.queryForObject(
                "select count(*) from parking_spots where tenant_id = ? and attached_unit_id is not null", Long.class, tenant));
        return out;
    }

    private ResponseEntity<Map> upload(User caller, String path, String csv) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(csv.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "units.csv"; }
        });
        form.add("propertyId", propertyId.toString());
        return http.request(caller, HttpMethod.POST, path)
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form)
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(Map.class);
    }

    private ResponseEntity<Map> preview(String csv) {
        return upload(admin, "/api/v1/units/bulk/preview", csv);
    }

    private ResponseEntity<Map> approve(User caller, Object previewId) {
        return http.call(caller, HttpMethod.POST, "/api/v1/units/bulk/preview/" + previewId + "/approve", Map.of());
    }

    private static Map<String, Object> plan(ResponseEntity<Map> res) {
        return (Map<String, Object>) res.getBody().get("plan");
    }

    private static Map<String, Object> summary(ResponseEntity<Map> res, String kind) {
        return (Map<String, Object>) ((Map<String, Object>) plan(res).get("summary")).get(kind);
    }

    private static List<Map<String, Object>> rows(ResponseEntity<Map> res) {
        return (List<Map<String, Object>>) plan(res).get("rows");
    }

    @Test
    void previewListsReuseCreateAndDifferencesAndWritesNothing() {
        Map<String, Long> before = counts();
        var res = preview(FILE);
        assertThat(res.getStatusCode().value()).as(String.valueOf(res.getBody())).isEqualTo(200);
        assertThat(counts()).isEqualTo(before);
        assertThat(plan(res).get("canApprove")).isEqualTo(true);
        assertThat(summary(res, "UNIT")).containsEntry("create", 2).containsEntry("reuse", 2).containsEntry("error", 0);
        // P-1 is already U-1's (nothing to do), P-FREE is attached to U-2, P-NEW is created for U-3.
        assertThat(summary(res, "PARKING")).containsEntry("create", 1).containsEntry("reuse", 1).containsEntry("skip", 1);
        Map<String, Object> u1 = rows(res).stream().filter(r -> "UNIT".equals(r.get("kind"))
                && String.valueOf(r.get("label")).endsWith("U-1")).findFirst().orElseThrow();
        assertThat(u1.get("action")).isEqualTo("REUSE");
        assertThat((List<Map<String, Object>>) u1.get("differences")).extracting(d -> d.get("field"))
                .contains("ExpectedRent");
        Map<String, Object> u2 = rows(res).stream().filter(r -> "UNIT".equals(r.get("kind"))
                && String.valueOf(r.get("label")).endsWith("u-2")).findFirst().orElseThrow();
        assertThat((List<Map<String, Object>>) u2.get("differences")).extracting(d -> d.get("field"))
                .containsExactly("UnitType");
    }

    @Test
    void approveAppliesThePreviewOnceAndLeavesExistingUnitsAsTheyWere() {
        var res = preview(FILE);
        Object id = res.getBody().get("previewId");
        Map<String, Long> before = counts();

        var approved = approve(admin, id);
        assertThat(approved.getStatusCode().value()).as(String.valueOf(approved.getBody())).isEqualTo(200);
        assertThat(approved.getBody()).containsEntry("unitsCreated", 2).containsEntry("unitsReused", 2)
                .containsEntry("parkingCreated", 1).containsEntry("parkingAttached", 1);
        Map<String, Long> after = counts();
        assertThat(after.get("units")).isEqualTo(before.get("units") + 2);
        assertThat(after.get("parking_spots")).isEqualTo(before.get("parking_spots") + 1);
        assertThat(after.get("attached")).isEqualTo(before.get("attached") + 2);
        // The reused units are untouched: U-1's rent and U-2's type are what they were.
        assertThat(jdbc.queryForObject("select expected_rent from units where id = ?", java.math.BigDecimal.class,
                unitId("U-1"))).isEqualByComparingTo("50000");
        assertThat(jdbc.queryForObject("select type from units where id = ?", String.class, unitId("U-2")))
                .isEqualTo("BHK1");

        // A second Approve answers with the first one's result and imports nothing.
        var again = approve(admin, id);
        assertThat(again.getStatusCode().value()).isEqualTo(200);
        assertThat(again.getBody()).containsEntry("unitsCreated", 2);
        assertThat(counts()).isEqualTo(after);
    }

    @Test
    void aUnitAddedAfterThePreviewMakesItStale() {
        var res = preview(FILE);
        Object id = res.getBody().get("previewId");
        assertThat(addUnit("U-3", "1").getStatusCode().value()).isEqualTo(200);
        Map<String, Long> before = counts();

        var refused = approve(admin, id);
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).containsEntry("code", "import.previewStale")
                .containsEntry("message", "The data changed since the preview; run the preview again.");
        assertThat(counts()).isEqualTo(before);
        // Stale for good: approving again is refused too.
        assertThat(approve(admin, id).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void rowErrorsBlockApprove() {
        Map<String, Long> before = counts();
        var res = preview("""
                unitNumber,type,building,parkingSpots
                U-9,BHK1,Tower A,
                u-9,BHK1,Tower A,
                U-10,BHK1,Tower A,P-1
                """);
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(plan(res).get("canApprove")).isEqualTo(false);
        assertThat((List<Map<String, Object>>) plan(res).get("errors")).extracting(e -> e.get("message"))
                .anySatisfy(m -> assertThat((String) m).contains("listed twice"))
                .anySatisfy(m -> assertThat((String) m).contains("already attached to another unit"));
        var refused = approve(admin, res.getBody().get("previewId"));
        assertThat(refused.getStatusCode().value()).isEqualTo(409);
        assertThat(refused.getBody()).containsEntry("code", "import.previewHasErrors");
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void aDewaNumberOnAnotherUnitIsStillAnErrorButAUnitsOwnIsNot() {
        jdbc.update("update units set dewa_premise_number = '123456789' where id = ?", unitId("U-1"));
        var own = preview("""
                unitNumber,type,building,dewaPremiseNumber
                U-1,BHK1,Tower A,123456789
                """);
        assertThat(plan(own).get("canApprove")).isEqualTo(true);
        var other = preview("""
                unitNumber,type,building,dewaPremiseNumber
                U-2,BHK1,Tower A,123456789
                """);
        assertThat(plan(other).get("canApprove")).isEqualTo(false);
    }

    @Test
    void anotherOrganisationAndOtherRolesCannotActOnThePreview() {
        var res = preview(FILE);
        Object id = res.getBody().get("previewId");
        UUID otherTenant = http.tenant("CsvOther-");
        User otherAdmin = http.admin(otherTenant);
        TenantContextHolder.clear();
        assertThat(http.status(otherAdmin, HttpMethod.GET, "/api/v1/units/bulk/preview/" + id)).isEqualTo(404);
        assertThat(approve(otherAdmin, id).getStatusCode().value()).isEqualTo(404);
        assertThat(http.call(otherAdmin, HttpMethod.POST, "/api/v1/units/bulk/preview/" + id + "/cancel", Map.of())
                .getStatusCode().value()).isEqualTo(404);
        // The upload's roles, unchanged: a property manager may not preview or approve.
        User manager = http.user(tenant, UserRole.PROPERTY_MANAGER);
        TenantContextHolder.clear();
        assertThat(upload(manager, "/api/v1/units/bulk/preview", FILE).getStatusCode().value()).isEqualTo(403);
        assertThat(approve(manager, id).getStatusCode().value()).isEqualTo(403);
        assertThat(upload(manager, "/api/v1/units/bulk", FILE).getStatusCode().value()).isEqualTo(403);
        // Cancel, then Approve is refused.
        assertThat(http.call(admin, HttpMethod.POST, "/api/v1/units/bulk/preview/" + id + "/cancel", Map.of())
                .getStatusCode().value()).isEqualTo(200);
        assertThat(approve(admin, id).getBody()).containsEntry("code", "import.previewCancelled");
    }

    /**
     * Review of #528 (M7): a SUPER_ADMIN with no organisation picked reaches these routes
     * authorised but with no tenant in context. A clean 400, as the workbook routes give,
     * never a 500 from the service's "refusing unscoped work".
     */
    @Test
    void aSuperAdminWithNoOrganisationGetsABadRequestOnEveryPreviewRoute() {
        User superAdmin = http.user(tenant, UserRole.SUPER_ADMIN);
        TenantContextHolder.clear();
        String id = UUID.randomUUID().toString();
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(FILE.getBytes(StandardCharsets.UTF_8)) {
            @Override public String getFilename() { return "units.csv"; }
        });
        form.add("propertyId", propertyId.toString());
        Map<String, org.springframework.web.client.RestClient.RequestBodySpec> calls = new LinkedHashMap<>();
        calls.put("preview", noTenant(superAdmin, HttpMethod.POST, "/api/v1/units/bulk/preview")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(form));
        calls.put("get", noTenant(superAdmin, HttpMethod.GET, "/api/v1/units/bulk/preview/" + id));
        calls.put("approve", noTenant(superAdmin, HttpMethod.POST, "/api/v1/units/bulk/preview/" + id + "/approve"));
        calls.put("cancel", noTenant(superAdmin, HttpMethod.POST, "/api/v1/units/bulk/preview/" + id + "/cancel"));
        calls.forEach((name, spec) -> {
            ResponseEntity<String> res = spec.retrieve().onStatus(st -> true, (req, r) -> { }).toEntity(String.class);
            assertThat(res.getStatusCode().value()).as(name).isEqualTo(400);
            assertThat(res.getBody()).as(name).contains("Select an organisation first");
        });
    }

    /** What the proxy sends for a SUPER_ADMIN who has not picked an organisation. */
    private org.springframework.web.client.RestClient.RequestBodySpec noTenant(User caller, HttpMethod method, String path) {
        return org.springframework.web.client.RestClient.builder().baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name());
    }
}
