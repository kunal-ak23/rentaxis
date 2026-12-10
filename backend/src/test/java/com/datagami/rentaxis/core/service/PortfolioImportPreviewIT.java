package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.core.service.importpreview.ImportPlan;
import com.datagami.rentaxis.core.service.importpreview.ImportPreviewService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.apache.poi.ss.usermodel.Workbook;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.buildLegacyWorkbook;
import static com.datagami.rentaxis.core.service.PortfolioImportServiceTest.writeRow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ruling 10 Dec 2026 for the v1 portfolio workbook: a preview first, and Approve imports
 * exactly the previewed plan — once, and only while the data it was planned against
 * still hold. The reuse rules themselves are #524's ({@code PortfolioImportExistingDataTest}).
 */
@SpringBootTest
class PortfolioImportPreviewIT extends AbstractPostgresIT {

    @Autowired PortfolioImportService importService;
    @Autowired ImportPreviewService previews;
    @Autowired ImportPreviewRepository previewRepo;
    @Autowired ImportJobRepository jobs;
    @Autowired LandlordOrgRepository orgs;
    @Autowired JdbcTemplate jdbc;

    UUID tenantId;
    final UUID userId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        LandlordOrg org = new LandlordOrg();
        org.setName("IT-PREVIEW-" + UUID.randomUUID());
        tenantId = orgs.save(org).getId();
        TenantContextHolder.setTenantId(tenantId);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    private byte[] bytes(Workbook wb) throws Exception {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            wb.write(out);
            return out.toByteArray();
        }
    }

    private UUID preview(Workbook wb) throws Exception {
        ImportPreview p = previews.startWorkbook(ImportPreview.Kind.PORTFOLIO, "portfolio.xlsx", bytes(wb), userId);
        importService.previewAsync(p.getId(), tenantId);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportPreview.Status s = previewRepo.findByIdAndTenantId(p.getId(), tenantId).orElseThrow().getStatus();
            if (s != ImportPreview.Status.PREVIEWING) {
                assertThat(s).isEqualTo(ImportPreview.Status.READY);
                assertThat(jobs.findById(p.getImportJobId()).orElseThrow().getStatus()).isEqualTo("PREVIEW_READY");
                return p.getId();
            }
            Thread.sleep(100);
        }
        throw new AssertionError("preview never finished");
    }

    private ImportJob approve(UUID previewId) throws Exception {
        ImportPreviewService.Approved a = previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId);
        if (a.started()) importService.applyPreviewAsync(previewId, tenantId, null);
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            ImportJob job = jobs.findById(a.jobId()).orElseThrow();
            String s = job.getStatus();
            if ("COMPLETED".equals(s) || "VALIDATION_FAILED".equals(s) || "FAILED".equals(s)) return job;
            Thread.sleep(100);
        }
        throw new AssertionError("job never finished");
    }

    private ImportPlan.Preview plan(UUID previewId) {
        return previews.get(previewId, ImportPreview.Kind.PORTFOLIO).plan();
    }

    private Map<String, Long> counts() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String t : List.of("properties", "buildings", "units", "renters", "leases", "cheques",
                "journal_entries", "import_batches", "parking_spots")) {
            out.put(t, jdbc.queryForObject("select count(*) from " + t + " where tenant_id = ?", Long.class, tenantId));
        }
        return out;
    }

    /** The legacy workbook again, unit 101's rent typed differently, and a new unit 102. */
    private static Workbook second() {
        Workbook wb = buildLegacyWorkbook();
        PortfolioImportServiceTest.setCell(wb, "Units", 1, "ExpectedRent", "65000");
        writeRow(wb.getSheet("Units"), 2, "Marina Heights", "Tower A", "102", "STUDIO", "450", "40000");
        return wb;
    }

    @Test
    void previewThenApproveAndASecondWorkbookReusesWithoutDuplicating() throws Exception {
        Map<String, Long> empty = counts();
        UUID first = preview(buildLegacyWorkbook());
        assertThat(counts()).isEqualTo(empty);
        ImportPlan.Preview p1 = plan(first);
        assertThat(p1.canApprove()).isTrue();
        assertThat(p1.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        assertThat(p1.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        assertThat(p1.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(1, 0, 0, 0));
        ImportJob job1 = approve(first);
        assertThat(job1.getStatus()).as(job1.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> afterFirst = counts();
        assertThat(afterFirst.get("properties")).isOne();
        assertThat(afterFirst.get("units")).isOne();
        assertThat(afterFirst.get("leases")).isOne();

        UUID secondId = preview(second());
        assertThat(counts()).isEqualTo(afterFirst);
        ImportPlan.Preview p2 = plan(secondId);
        assertThat(p2.canApprove()).isTrue();
        assertThat(p2.summary().get(ImportPlan.Kind.PROPERTY)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.UNIT)).isEqualTo(new ImportPlan.Counts(1, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.RENTER)).isEqualTo(new ImportPlan.Counts(0, 1, 0, 0));
        assertThat(p2.summary().get(ImportPlan.Kind.CONTRACT)).isEqualTo(new ImportPlan.Counts(0, 0, 1, 0));
        assertThat(p2.rows()).filteredOn(r -> r.kind() == ImportPlan.Kind.UNIT && r.action() == ImportPlan.Action.REUSE)
                .singleElement().satisfies(r -> assertThat(r.differences()).extracting(ImportPlan.Difference::field)
                        .containsExactly("ExpectedRent"));

        ImportJob job2 = approve(secondId);
        assertThat(job2.getStatus()).as(job2.getErrors()).isEqualTo("COMPLETED");
        Map<String, Long> afterSecond = counts();
        assertThat(afterSecond.get("properties")).isOne();
        assertThat(afterSecond.get("buildings")).isEqualTo(afterFirst.get("buildings"));
        assertThat(afterSecond.get("units")).isEqualTo(2);
        assertThat(afterSecond.get("renters")).isOne();
        assertThat(afterSecond.get("leases")).isOne();
        assertThat(jdbc.queryForObject("select expected_rent from units where tenant_id = ? and unit_number = '101'",
                BigDecimal.class, tenantId)).isEqualByComparingTo("60000");
        // The file is not kept after the import.
        assertThat(previewRepo.findByIdAndTenantId(secondId, tenantId).orElseThrow().getFileBytes()).isNull();
    }

    @Test
    void aUnitAddedAfterThePreviewMakesItStaleAndNothingIsImported() throws Exception {
        approve(preview(buildLegacyWorkbook()));
        UUID previewId = preview(second());
        UUID propertyId = jdbc.queryForObject("select id from properties where tenant_id = ?", UUID.class, tenantId);
        UUID buildingId = jdbc.queryForObject("select id from buildings where tenant_id = ?", UUID.class, tenantId);
        jdbc.update("insert into units (id, tenant_id, property_id, building_id, unit_number, type) values (?, ?, ?, ?, '102', 'BHK1')",
                UUID.randomUUID(), tenantId, propertyId, buildingId);
        Map<String, Long> before = counts();

        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("VALIDATION_FAILED");
        assertThat(job.getErrors()).contains(ImportPreviewService.STALE_MESSAGE).contains(ImportPreviewService.STALE_CODE);
        assertThat(counts()).isEqualTo(before);
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo(ImportPreviewService.STALE_CODE));
    }

    @Test
    void anOverlappingLeaseIsAnErrorThatBlocksApprove() throws Exception {
        approve(preview(buildLegacyWorkbook()));
        Workbook wb = buildLegacyWorkbook();
        writeRow(wb.getSheet("Renters"), 2, "Other Renter", "", "other@email.com", "+971501234568");
        PortfolioImportServiceTest.setCell(wb, "Leases", 1, "RenterEmail", "other@email.com");
        Map<String, Long> before = counts();
        UUID previewId = preview(wb);
        ImportPlan.Preview p = plan(previewId);
        assertThat(p.canApprove()).isFalse();
        assertThat(p.summary().get(ImportPlan.Kind.CONTRACT).error()).isOne();
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class,
                        e -> assertThat(e.code()).isEqualTo("import.previewHasErrors"));
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void approvingTwiceImportsOnce() throws Exception {
        UUID previewId = preview(buildLegacyWorkbook());
        ImportJob job = approve(previewId);
        assertThat(job.getStatus()).isEqualTo("COMPLETED");
        ImportPreviewService.Approved again = previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId);
        assertThat(again.started()).isFalse();
        assertThat(again.jobId()).isEqualTo(job.getId());
        assertThat(counts().get("leases")).isOne();
        assertThat(counts().get("properties")).isOne();
    }

    @Test
    void anotherOrganisationCannotSeeOrApproveThePreview() throws Exception {
        UUID previewId = preview(buildLegacyWorkbook());
        LandlordOrg other = new LandlordOrg();
        other.setName("IT-PREVIEW-OTHER-" + UUID.randomUUID());
        UUID otherId = orgs.save(other).getId();
        TenantContextHolder.setTenantId(otherId);
        assertThatThrownBy(() -> previews.get(previewId, ImportPreview.Kind.PORTFOLIO)).hasMessageContaining("not found");
        assertThatThrownBy(() -> previews.approveWorkbook(previewId, ImportPreview.Kind.PORTFOLIO, userId))
                .hasMessageContaining("not found");
        // The executor, handed another organisation's id, finds nothing either.
        assertThatThrownBy(() -> previews.load(previewId, otherId)).hasMessageContaining("not found");
        TenantContextHolder.setTenantId(tenantId);
        assertThat(counts().get("properties")).isZero();
    }
}
