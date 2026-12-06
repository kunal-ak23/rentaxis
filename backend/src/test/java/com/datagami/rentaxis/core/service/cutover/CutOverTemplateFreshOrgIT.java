package com.datagami.rentaxis.core.service.cutover;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.LandlordOrgService;
import com.datagami.rentaxis.core.service.PortfolioImportService;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B2 (end-to-end run on main, 2026-12-06): the cut-over template an accountant
 * downloads must import, unchanged, into an organisation that has only what
 * provisioning gives it — no hand-made accounts.
 *
 * <p>Every other cut-over test seeds six "… ST1" leaves before it imports, so the
 * template's sample row used to name those six and passed every test while failing
 * in every real organisation with "No ledger account is named 'Rental Income ST1'".
 * This one creates nothing by hand: the organisation comes from
 * {@link LandlordOrgService#provisionTenant}, the bytes come from the download
 * endpoint over HTTP, and the upload goes through the upload endpoint.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CutOverTemplateFreshOrgIT extends AbstractPostgresIT {

    private static final List<String> ACCOUNT_COLUMNS = List.of(
            "RentalIncomeAccount", "RentalReceivableAccount", "AdvanceRentAccount",
            "BankAccount", "PdcReceivableAccount", "SecurityDepositAccount");

    @LocalServerPort int port;

    @Autowired LandlordOrgService orgs;
    @Autowired UserRepository userRepo;
    @Autowired PortfolioImportService importService;

    private final ObjectMapper json = new ObjectMapper();

    UUID tenantId;
    User accountant;

    @BeforeEach
    void setUp() {
        tenantId = orgs.provisionTenant("Fresh Org " + UUID.randomUUID()).getId();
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

    @AfterEach void clear() { TenantContextHolder.clear(); }

    @Test
    void theDownloadedTemplateValidatesAndImportsUnchangedInAFreshlyProvisionedOrganisation() throws Exception {
        ResponseEntity<byte[]> download = request(HttpMethod.GET, "/api/v1/import/portfolio/cutover/template")
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(byte[].class);
        assertThat(download.getStatusCode().value()).isEqualTo(200);
        byte[] bytes = download.getBody();
        assertThat(bytes).isNotEmpty();

        // The six account cells are blank but the headers stay, so the accountant
        // still sees where their own leaves go.
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            var header = wb.getSheet("Properties").getRow(0);
            var sample = wb.getSheet("Properties").getRow(1);
            for (int i = 0; i < ACCOUNT_COLUMNS.size(); i++) {
                assertThat(header.getCell(CutoverFixture.FIRST_ACCOUNT_COLUMN + i).getStringCellValue())
                        .isEqualTo(ACCOUNT_COLUMNS.get(i));
                assertThat(header.getCell(CutoverFixture.FIRST_ACCOUNT_COLUMN + i).getCellComment())
                        .as("the header says what to type").isNotNull();
                var cell = sample.getCell(CutoverFixture.FIRST_ACCOUNT_COLUMN + i);
                assertThat(cell == null ? "" : cell.getStringCellValue()).isEmpty();
            }

            TenantContextHolder.setTenantId(tenantId);
            PortfolioImportService.ValidationOutcome outcome = importService.validateAll(wb);
            TenantContextHolder.clear();

            assertThat(outcome.errors()).as("errors: %s", outcome.errors()).isEmpty();
            // One warning per blank role: reported, never guessed.
            assertThat(outcome.warnings())
                    .filteredOn(w -> "Properties".equals(w.getSheet()))
                    .extracting(ImportErrorDTO::getField)
                    .containsExactlyInAnyOrderElementsOf(ACCOUNT_COLUMNS);
            assertThat(outcome.warnings())
                    .filteredOn(w -> "Properties".equals(w.getSheet()))
                    .allSatisfy(w -> {
                        assertThat(w.getMessage()).contains("will be taken from the account template");
                        assertThat(w.getSeverity()).isEqualTo(ImportErrorDTO.Severity.WARNING);
                        assertThat(w.getCode()).isEqualTo("import.roleFromTemplate");
                        assertThat(w.getArgs()).containsEntry("property", "Sample Tower");
                    });
        }

        MultipartBodyBuilder parts = new MultipartBodyBuilder();
        parts.part("file", new ByteArrayResource(bytes) {
            @Override public String getFilename() { return "contract-import-template.xlsx"; }
        });
        ResponseEntity<String> upload = request(HttpMethod.POST, "/api/v1/import/portfolio/cutover")
                .contentType(MediaType.MULTIPART_FORM_DATA).body(parts.build())
                .retrieve().onStatus(s -> true, (req, res) -> { }).toEntity(String.class);
        assertThat(upload.getStatusCode().value()).as(upload.getBody()).isEqualTo(200);
        String jobId = json.readTree(upload.getBody()).get("jobId").asText();

        JsonNode status = awaitTerminal(jobId);
        assertThat(status.get("status").asText()).as(status.toString()).isEqualTo("COMPLETED");
        assertThat(status.get("errors")).as(status.toString()).isEmpty();
        assertThat(status.get("importBatchId").isNull()).isFalse();
        assertThat(status.get("contractsCreated").asInt()).isEqualTo(2);
        assertThat(status.get("leasesCreated").asInt()).isEqualTo(2);
        assertThat(status.get("parkingBaysCreated").asInt()).isEqualTo(2);
        // Success with warnings: the six blank roles travel to the screen as warnings.
        List<String> warnedFields = new ArrayList<>();
        status.get("warnings").forEach(w -> {
            if ("Properties".equals(w.get("sheet").asText())) {
                warnedFields.add(w.get("field").asText());
                assertThat(w.get("severity").asText()).isEqualTo("WARNING");
                assertThat(w.get("code").asText()).isEqualTo("import.roleFromTemplate");
            }
        });
        assertThat(warnedFields).containsExactlyInAnyOrderElementsOf(ACCOUNT_COLUMNS);
        // And the account template really did cover every role the sheet left blank.
        assertThat(status.get("mappingsCreated").asInt()).isZero();
    }

    private RestClient.RequestBodySpec request(HttpMethod method, String path) {
        return RestClient.builder().baseUrl("http://localhost:" + port).build()
                .method(method).uri(path)
                .header("X-User-Id", accountant.getId().toString())
                .header("X-User-Role", accountant.getRole().name())
                .header("X-Tenant-Id", tenantId.toString())
                .header("X-User-Tenant-Id", tenantId.toString());
    }

    private JsonNode awaitTerminal(String jobId) throws Exception {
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
}
