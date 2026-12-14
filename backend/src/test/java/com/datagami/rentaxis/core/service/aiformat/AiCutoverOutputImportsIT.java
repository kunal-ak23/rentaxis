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
    @Autowired com.datagami.rentaxis.core.service.cutover.CutoverFixture cutoverFixture;
    @Autowired com.datagami.rentaxis.core.service.cutover.ContractImportPersistService contractPersist;
    @Autowired com.datagami.rentaxis.core.service.cutover.ContractImportPostService postService;
    @Autowired com.datagami.rentaxis.core.service.cutover.ImportBatchService batches;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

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

    /**
     * PR #541 review: the AI workbook is right only as an acquisition dated at its cut-off.
     * The upload puts the cut-off on the batch; a go-live post and an acquisition the day
     * before are refused with nothing written; the acquisition on the cut-off posts, its
     * "Collected by the previous owner" rows settled with the previous owner (no receipt
     * journal), and every journal of the batch balances.
     */
    @Test
    void theAiWorkbookPostsOnlyAsAnAcquisitionFromItsCutOff() throws Exception {
        byte[] workbook = format(CutoffFixture.singleBuildingPlan(), CutoffFixture.singleBuilding());
        java.time.LocalDate cutoff = java.time.LocalDate.of(2026, 10, 6);
        UUID tenant = cutoverFixture.newCutOverTenant("AI-ACQ");
        cutoverFixture.authenticateAsTenantAdmin();
        try {
            UUID batchId;
            try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(workbook))) {
                batchId = contractPersist.persist(wb, cutoverFixture.newJob()).batchId();
            }
            var batch = batches.get(batchId);
            assertThat(batch.getCutoffDate()).isEqualTo(cutoff);
            assertThat(batch.getAcquisitionDate()).as("offered to the post dialog").isEqualTo(cutoff);

            batches.setAcquisitionDate(batchId, null);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> postService.post(batchId))
                    .isInstanceOf(com.datagami.rentaxis.api.exception.BusinessRuleViolationException.class)
                    .hasMessageContaining("Post it as an acquisition dated 2026-10-06")
                    .hasMessageContaining("not as the go-live cut-over");
            batches.setAcquisitionDate(batchId, cutoff.minusDays(1));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> postService.post(batchId))
                    .isInstanceOf(com.datagami.rentaxis.api.exception.BusinessRuleViolationException.class)
                    .hasMessageContaining("The acquisition date 2026-10-05 is before the cut-off date 2026-10-06");
            assertThat(jdbc.queryForObject("select count(*) from journal_entries where import_batch_id = ?",
                    Long.class, batchId)).as("nothing written by a refused post").isZero();

            batches.setAcquisitionDate(batchId, cutoff);
            var result = postService.post(batchId);
            assertThat(result.failures()).as(String.valueOf(result.failures())).isEmpty();
            assertThat(result.leasesPosted()).isEqualTo(5);

            var collected = jdbc.queryForList("select status, settled_before_acquisition, crt_journal_id"
                    + " from cheques where tenant_id = ? and narration = ?", tenant, CutoverAssembler.COLLECTED);
            assertThat(collected).hasSize(5).allSatisfy(c -> {
                assertThat(c.get("status")).isEqualTo("CLEARED");
                assertThat(c.get("settled_before_acquisition")).isEqualTo(true);
                assertThat(c.get("crt_journal_id")).as("no receipt into our bank").isNull();
            });
            assertThat(jdbc.queryForList("""
                    select e.id from journal_entries e join journal_lines l on l.journal_entry_id = e.id
                     where e.import_batch_id = ? group by e.id having sum(l.debit) <> sum(l.credit)""",
                    UUID.class, batchId)).as("every journal of the batch balances").isEmpty();
            assertThat(jdbc.queryForObject("select count(*) from journal_entries where import_batch_id = ?",
                    Long.class, batchId)).isPositive();
            assertThat(jdbc.queryForObject("select min(entry_date) from journal_entries where import_batch_id = ?",
                    java.time.LocalDate.class, batchId)).isEqualTo(cutoff);
        } finally {
            cutoverFixture.clearAuthentication();
            TenantContextHolder.clear();
        }
    }

    /** The AI single-building workbook, persisted after {@code edit} changed it; the tenant left in context. */
    private UUID persistEdited(java.util.function.Consumer<Workbook> edit) throws Exception {
        byte[] workbook = format(CutoffFixture.singleBuildingPlan(), CutoffFixture.singleBuilding());
        cutoverFixture.newCutOverTenant("AI-ROWS");
        cutoverFixture.authenticateAsTenantAdmin();
        try (Workbook wb = new XSSFWorkbook(new ByteArrayInputStream(workbook))) {
            edit.accept(wb);
            return contractPersist.persist(wb, cutoverFixture.newJob()).batchId();
        }
    }

    /**
     * PR #541 follow-up (i): the user moved the cut-off in Notes B2 back from 2026-10-06
     * to 2026-10-03. The marker guard is satisfied by an acquisition on 2026-10-04, but
     * the balancing rows still say the previous owner banked them on 2026-10-05: the rows
     * refuse it. An acquisition after that day posts.
     */
    @Test
    void anEditedCutOffDateCannotMoveTheAcquisitionBeforeThePreviousOwnersCollections() throws Exception {
        try {
            UUID batchId = persistEdited(wb -> wb.getSheet("Notes").getRow(1).getCell(1).setCellValue("2026-10-03"));
            assertThat(batches.get(batchId).getCutoffDate()).isEqualTo(java.time.LocalDate.of(2026, 10, 3));

            batches.setAcquisitionDate(batchId, java.time.LocalDate.of(2026, 10, 4));
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> postService.post(batchId))
                    .isInstanceOf(com.datagami.rentaxis.api.exception.BusinessRuleViolationException.class)
                    .hasMessageContaining("the previous owner's collections, cleared on 2026-10-05")
                    .hasMessageContaining("post it as an acquisition dated after 2026-10-05");
            assertThat(jdbc.queryForObject("select count(*) from journal_entries where import_batch_id = ?",
                    Long.class, batchId)).isZero();

            batches.setAcquisitionDate(batchId, java.time.LocalDate.of(2026, 10, 6));
            assertThat(postService.post(batchId).leasesPosted()).isEqualTo(5);
        } finally {
            cutoverFixture.clearAuthentication();
            TenantContextHolder.clear();
        }
    }

    /** PR #541 follow-up (ii): with the Notes sheet deleted there is no marker, and the rows still refuse go-live. */
    @Test
    void withoutItsNotesSheetTheAiWorkbookStillRefusesGoLive() throws Exception {
        try {
            UUID batchId = persistEdited(wb -> wb.removeSheetAt(wb.getSheetIndex("Notes")));
            assertThat(batches.get(batchId).getCutoffDate()).as("no marker").isNull();
            assertThat(batches.get(batchId).getAcquisitionDate()).isNull();

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> postService.post(batchId))
                    .isInstanceOf(com.datagami.rentaxis.api.exception.BusinessRuleViolationException.class)
                    .hasMessageContaining("This batch holds 5 cheque rows")
                    .hasMessageContaining("the previous owner's collections")
                    .hasMessageContaining("not as the go-live cut-over");
            assertThat(jdbc.queryForObject("select count(*) from journal_entries where import_batch_id = ?",
                    Long.class, batchId)).isZero();
        } finally {
            cutoverFixture.clearAuthentication();
            TenantContextHolder.clear();
        }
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
