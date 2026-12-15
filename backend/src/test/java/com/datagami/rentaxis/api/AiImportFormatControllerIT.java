package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Property;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.Emirate;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.datagami.rentaxis.testsupport.TestIdentities;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFRow;
import org.apache.poi.xssf.usermodel.XSSFSheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "Let AI format it" over HTTP, behind {@code ApiSecurityFilter}: the not-configured
 * path (the test context has no Azure OpenAI), the role gate, and the dry-run
 * validation answering for the caller's organisation only and writing nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AiImportFormatControllerIT extends AbstractPostgresIT {

    private static final String BASE = "/api/v1/import/portfolio/ai-format";

    @LocalServerPort int port;
    @Autowired ObjectMapper json;
    @Autowired LandlordOrgRepository orgRepo;
    @Autowired UserRepository userRepo;
    @Autowired PropertyRepository propertyRepo;

    private UUID orgA;
    private UUID orgB;
    private String heldName;

    @BeforeEach
    void setUp() {
        orgA = TestIdentities.org(orgRepo);
        orgB = TestIdentities.org(orgRepo);
        heldName = "Scoped Tower " + UUID.randomUUID();
        TenantContextHolder.setTenantId(orgA);
        Property p = new Property();
        p.setNameEn(heldName);
        p.setEmirate(Emirate.DUBAI);
        p.setTenantId(orgA);
        propertyRepo.save(p);
        TenantContextHolder.clear();
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    @Test
    void statusSaysUnavailableWhenAzureOpenAIIsNotConfigured() throws Exception {
        JsonNode body = body(call("GET", BASE + "/status", user(UserRole.TENANT_ADMIN, orgA), null), HttpStatus.OK);
        assertThat(body.path("available").asBoolean()).isFalse();
    }

    @Test
    void formattingWithoutAzureOpenAIIsA503ThatSaysSo() throws Exception {
        JsonNode body = body(call("POST", BASE, user(UserRole.TENANT_ADMIN, orgA),
                file("roll.csv", "Unit\nG01\n".getBytes(StandardCharsets.UTF_8))), HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(body.path("error").asText()).isEqualTo("AI formatting is not configured");
        assertThat(body.path("code").asText()).isEqualTo("aiFormat.notConfigured");
    }

    @Test
    void onlyTheRolesThatImportPortfoliosMayUseIt() {
        for (UserRole role : new UserRole[]{UserRole.PROPERTY_MANAGER, UserRole.TENANT_USER, UserRole.ACCOUNTANT}) {
            User caller = user(role, orgA);
            assertThat(call("GET", BASE + "/status", caller, null).getStatusCode()).as(role.name())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(call("POST", BASE + "/validate", caller, file("x.xlsx", new byte[]{1})).getStatusCode())
                    .as(role.name()).isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    void aSuperAdminWithNoOrganisationSelectedIsA400OnEveryEndpoint() throws Exception {
        User admin = user(UserRole.SUPER_ADMIN, null);
        for (var c : new Object[][]{
                {"GET", BASE + "/status", null},
                {"POST", BASE, file("roll.csv", "Unit\nG01\n".getBytes(StandardCharsets.UTF_8))},
                {"POST", BASE + "/validate", file("x.xlsx", workbookWithProperty(heldName))}}) {
            @SuppressWarnings("unchecked")
            MultiValueMap<String, Object> form = (MultiValueMap<String, Object>) c[2];
            JsonNode body = body(call((String) c[0], (String) c[1], admin, form), HttpStatus.BAD_REQUEST);
            // OrganisationRequiredInterceptor answers before the controller's own check; same sentence.
            assertThat(body.path("message").asText()).as((String) c[1]).isEqualTo(PortfolioImportController.NO_TENANT);
        }
    }

    @Test
    void validationIsScopedToTheCallersOrganisationAndWritesNothing() throws Exception {
        byte[] workbook = workbookWithProperty(heldName);

        JsonNode inA = body(call("POST", BASE + "/validate", user(UserRole.TENANT_ADMIN, orgA),
                file("formatted.xlsx", workbook)), HttpStatus.OK);
        // Since #524 (7 Dec meeting) an existing property is reused, not refused: the
        // organisation that holds the name sees the reuse warning, the other does not.
        assertThat(inA.path("valid").asBoolean()).as(inA.toString()).isTrue();
        assertThat(inA.path("warnings").toString()).contains("already exists, so it is used");

        long before = propertyRepo.findAll().stream().filter(p -> orgB.equals(p.getTenantId())).count();
        JsonNode inB = body(call("POST", BASE + "/validate", user(UserRole.TENANT_ADMIN, orgB),
                file("formatted.xlsx", workbook)), HttpStatus.OK);
        assertThat(inB.path("errors").toString()).doesNotContain("already exists");
        assertThat(inB.path("warnings").toString()).doesNotContain("already exists, so it is used");
        assertThat(inB.path("valid").asBoolean()).as(inB.toString()).isTrue();
        assertThat(propertyRepo.findAll().stream().filter(p -> orgB.equals(p.getTenantId())).count())
                .as("a dry run persists nothing").isEqualTo(before);
    }

    @Test
    void validatingSomethingThatIsNotAWorkbookIsA400() throws Exception {
        JsonNode body = body(call("POST", BASE + "/validate", user(UserRole.TENANT_ADMIN, orgA),
                file("x.xlsx", "nope".getBytes(StandardCharsets.UTF_8))), HttpStatus.BAD_REQUEST);
        assertThat(body.path("error").asText()).contains(".xlsx");
    }

    // ------------------------------------------------------------------

    /** The live template, sample rows removed, one property row. */
    private static byte[] workbookWithProperty(String name) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(new PortfolioTemplateService().generateTemplate()))) {
            for (int s = 0; s < wb.getNumberOfSheets(); s++) {
                XSSFSheet sheet = wb.getSheetAt(s);
                for (int r = sheet.getLastRowNum(); r >= 1; r--) {
                    if (sheet.getRow(r) != null) sheet.removeRow(sheet.getRow(r));
                }
            }
            XSSFRow row = wb.getSheet("Properties").createRow(1);
            row.createCell(0).setCellValue(name);
            row.createCell(2).setCellValue("DUBAI");
            row.createCell(4).setCellValue("RESIDENTIAL");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static MultiValueMap<String, Object> file(String filename, byte[] bytes) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        });
        return form;
    }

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

    private ResponseEntity<String> call(String method, String path, User caller, MultiValueMap<String, Object> form) {
        RestClient client = RestClient.builder().baseUrl("http://localhost:" + port).build();
        RestClient.RequestBodySpec spec = (method.equals("GET") ? client.method(org.springframework.http.HttpMethod.GET)
                : client.method(org.springframework.http.HttpMethod.POST)).uri(path)
                .header("X-User-Id", caller.getId().toString())
                .header("X-User-Role", caller.getRole().name());
        if (caller.getTenantId() != null) {
            spec = spec.header("X-Tenant-Id", caller.getTenantId().toString())
                    .header("X-User-Tenant-Id", caller.getTenantId().toString());
        }
        if (form != null) spec = spec.contentType(MediaType.MULTIPART_FORM_DATA).body(form);
        return spec.retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
    }

    private JsonNode body(ResponseEntity<String> res, HttpStatus expected) throws Exception {
        assertThat(res.getStatusCode()).as(res.getBody()).isEqualTo(expected);
        return json.readTree(res.getBody());
    }
}
