package com.datagami.rentaxis.core.service.aiformat;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.LandlordOrgService;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.User;
import com.datagami.rentaxis.domain.entity.enums.UserRole;
import com.datagami.rentaxis.domain.entity.enums.UserStatus;
import com.datagami.rentaxis.domain.repository.UserRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.client.RestClient;

import java.io.ByteArrayInputStream;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * The cut-over path checked against the real thing: what the formatter writes for the
 * synthetic building-handover files passes the cut-over import's own validation in a
 * freshly provisioned organisation (blank routing/account numbers are warnings there,
 * never errors) and imports through the upload endpoint an accountant uses. The model
 * is faked (its canned plan); everything after it is production code.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AiCutoverOutputImportsIT extends AbstractPostgresIT {

    @LocalServerPort int port;

    @Autowired LandlordOrgService orgs;
    @Autowired UserRepository userRepo;
    @Autowired PortfolioImportService importService;
    @Autowired PortfolioTemplateService templates;

    private final ObjectMapper json = new ObjectMapper();
    private UUID tenantId;
    private User accountant;

    @BeforeEach
    void setUp() {
        tenantId = orgs.provisionTenant("AI Cut-over Org " + UUID.randomUUID()).getId();
        TenantContextHolder.clear();
        User u = new User();
        u.setEmail("accountant-" + UUID.randomUUID() + "@t.io");
        u.setName("Accountant");
        u.setRole(UserRole.ACCOUNTANT);
        u.setStatus(UserStatus.ACTIVE);
        u.setPasswordHash("x");
        u.setTenantId(tenantId);
        accountant = userRepo.save(u);
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    private byte[] format(String plan, byte[] file) throws Exception {
        var formatter = new AiImportFormatService(templates, new AiImportFormatServiceTest.FakeClient(plan),
                mock(PortfolioImportService.class));
        return formatter.formatUpload(() -> file, "handover.xlsx", PlanPrompt.Target.CUTOVER, null).workbook();
    }

    private void validatesWithWarningsOnly(byte[] workbook, int pdcRows) throws Exception {
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(workbook))) {
            TenantContextHolder.setTenantId(tenantId);
            PortfolioImportService.ValidationOutcome outcome = importService.validateAll(wb);
            TenantContextHolder.clear();
            assertThat(outcome.errors())
                    .as(outcome.errors().stream().map(ImportErrorDTO::toString).collect(Collectors.joining("\n")))
                    .isEmpty();
            assertThat(outcome.warnings()).filteredOn(w -> "Cheques".equals(w.getSheet()))
                    .as("one routing/account warning per PDC").hasSize(pdcRows);
        }
    }

    @Test
    void theSingleBuildingFileValidatesAndImportsThroughTheCutOverUpload() throws Exception {
        byte[] workbook = format(CutoffFixture.singleBuildingPlan(), CutoffFixture.singleBuilding());
        validatesWithWarningsOnly(workbook, 7);

        JsonNode status = upload(workbook);
        assertThat(status.get("status").asText()).as(status.toString()).isEqualTo("COMPLETED");
        assertThat(status.get("errors")).as(status.toString()).isEmpty();
        assertThat(status.get("contractsCreated").asInt()).isEqualTo(5);
        assertThat(status.get("leasesCreated").asInt()).isEqualTo(5);
    }

    @Test
    void twoBuildingsWithCollidingFlatNumbersValidate() throws Exception {
        validatesWithWarningsOnly(format(CutoffFixture.twoBuildingsPlan(), CutoffFixture.twoBuildings()), 5);
    }

    private JsonNode upload(byte[] bytes) throws Exception {
        MultipartBodyBuilder parts = new MultipartBodyBuilder();
        parts.part("file", new ByteArrayResource(bytes) {
            @Override public String getFilename() { return "handover-formatted.xlsx"; }
        });
        ResponseEntity<String> upload = request(HttpMethod.POST, "/api/v1/import/portfolio/cutover")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts.build())
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
        assertThat(upload.getStatusCode().value()).as(upload.getBody()).isEqualTo(200);
        String jobId = json.readTree(upload.getBody()).get("jobId").asText();
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ResponseEntity<String> res = request(HttpMethod.GET, "/api/v1/import/portfolio/cutover/" + jobId + "/status")
                    .retrieve().onStatus(s -> true, (req, r) -> { }).toEntity(String.class);
            JsonNode body = json.readTree(res.getBody());
            String s = body.path("status").asText();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) return body;
            Thread.sleep(200);
        }
        throw new AssertionError("Import job " + jobId + " never reached a terminal status");
    }

    private RestClient.RequestBodySpec request(HttpMethod method, String path) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", accountant.getId().toString())
                .header("X-User-Role", accountant.getRole().name())
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-User-Tenant-Id", tenantId.toString());
    }
}
