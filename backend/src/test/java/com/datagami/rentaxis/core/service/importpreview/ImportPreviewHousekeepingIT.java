package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.entity.LandlordOrg;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.datagami.rentaxis.domain.repository.LandlordOrgRepository;
import com.datagami.rentaxis.testsupport.AbstractPostgresIT;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Review of #528: the open-preview cap and the scheduled purge (M1), and the states a
 * preview the executor refused is left in (M2).
 */
@SpringBootTest
class ImportPreviewHousekeepingIT extends AbstractPostgresIT {

    @Autowired ImportPreviewService previews;
    @Autowired ImportPreviewRepository previewRepo;
    @Autowired ImportPreviewPurgeJob purgeJob;
    @Autowired ImportJobRepository jobs;
    @Autowired LandlordOrgRepository orgs;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
    }

    private UUID tenant(String prefix) {
        LandlordOrg org = new LandlordOrg();
        org.setName(prefix + UUID.randomUUID());
        UUID id = orgs.save(org).getId();
        TenantContextHolder.setTenantId(id);
        return id;
    }

    private ImportPreview start() {
        return previews.startWorkbook(ImportPreview.Kind.PORTFOLIO, "p.xlsx", new byte[] { 1, 2, 3 }, null);
    }

    private long rows(UUID tenantId) {
        return jdbc.queryForObject("select count(*) from import_previews where tenant_id = ?", Long.class, tenantId);
    }

    @Test
    void anOrganisationMayHoldTwentyOpenPreviewsAndAnEndedOneMakesRoom() {
        tenant("Cap-");
        List<ImportPreview> open = new ArrayList<>();
        for (int i = 0; i < ImportPreviewService.MAX_OPEN; i++) open.add(start());
        assertThatThrownBy(this::start)
                .isInstanceOfSatisfying(ImportPreviewService.PreviewRefusedException.class, e -> {
                    assertThat(e.status()).isEqualTo(409);
                    assertThat(e.code()).isEqualTo(ImportPreviewService.LIMIT_CODE);
                });
        previews.cancel(open.get(0).getId(), ImportPreview.Kind.PORTFOLIO);
        assertThat(start().getStatus()).isEqualTo(ImportPreview.Status.PREVIEWING);
    }

    @Test
    void theOpenPreviewCapIsPerOrganisation() {
        tenant("CapA-");
        for (int i = 0; i < ImportPreviewService.MAX_OPEN; i++) start();
        tenant("CapB-");
        assertThat(start().getStatus()).isEqualTo(ImportPreview.Status.PREVIEWING);
    }

    @Test
    void theScheduledPurgeDeletesEveryOrganisationsExpiredPreviewsAndNothingElse() {
        UUID a = tenant("PurgeA-");
        ImportPreview aOld = start();
        ImportPreview aNew = start();
        UUID b = tenant("PurgeB-");
        ImportPreview bOld = start();
        TenantContextHolder.clear();
        Instant past = Instant.now().minus(1, ChronoUnit.HOURS);
        jdbc.update("update import_previews set expires_at = ? where id in (?, ?)",
                java.sql.Timestamp.from(past), aOld.getId(), bOld.getId());

        assertThat(purgeJob.runAt(Instant.now())).isGreaterThanOrEqualTo(2);

        assertThat(rows(a)).isEqualTo(1);
        assertThat(rows(b)).isZero();
        assertThat(previewRepo.findById(aNew.getId())).isPresent();
    }

    @Test
    void aPreviewTheExecutorRefusedIsFailedWithItsJob() {
        UUID t = tenant("Refused-");
        ImportPreview p = start();
        previews.failed(p.getId(), t);
        ImportPreview after = previewRepo.findByIdAndTenantId(p.getId(), t).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(ImportPreview.Status.FAILED);
        assertThat(after.getFileBytes()).isNull();
        assertThat(jobs.findById(p.getImportJobId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    }

    /** 15 Dec 2026: a preview that failed says why, on the preview and on its job. */
    @Test
    void aFailedPreviewKeepsItsReason() {
        UUID t = tenant("Failed-");
        ImportPreview p = start();
        com.datagami.rentaxis.api.dto.ImportErrorDTO reason = com.datagami.rentaxis.api.dto.ImportErrorDTO.file(
                "General", "File", "The preview could not be completed — reference ABCD1234");
        reason.setCode("preview.failedRef");
        reason.setArgs(java.util.Map.of("reference", "ABCD1234"));
        previews.failed(p.getId(), t, reason);
        ImportPreview after = previewRepo.findByIdAndTenantId(p.getId(), t).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(ImportPreview.Status.FAILED);
        ImportPlan.Preview plan = ImportPreviewService.read(after.getPreview());
        assertThat(plan.canApprove()).isFalse();
        assertThat(plan.errors()).singleElement().satisfies(e -> {
            assertThat(e.getMessage()).isEqualTo("The preview could not be completed — reference ABCD1234");
            assertThat(e.getCode()).isEqualTo("preview.failedRef");
        });
        com.datagami.rentaxis.domain.entity.ImportJob job = jobs.findById(p.getImportJobId()).orElseThrow();
        assertThat(job.getStatus()).isEqualTo("FAILED");
        assertThat(job.getErrors()).contains("reference ABCD1234").contains("preview.failedRef");
    }

    @Test
    void anApproveTheExecutorRefusedCanBePressedAgain() {
        UUID t = tenant("Retry-");
        ImportPreview p = start();
        ImportPlan.Preview plan = new ImportPlan().finish(List.of(), List.of());
        previews.ready(p.getId(), t, plan, ImportPlan.fingerprint(new byte[] { 1, 2, 3 }, plan));
        assertThat(previews.approveWorkbook(p.getId(), ImportPreview.Kind.PORTFOLIO, null).started()).isTrue();

        previews.approvalNotStarted(p.getId(), t);

        assertThat(previewRepo.findByIdAndTenantId(p.getId(), t).orElseThrow().getStatus())
                .isEqualTo(ImportPreview.Status.READY);
        assertThat(jobs.findById(p.getImportJobId()).orElseThrow().getStatus()).isEqualTo("PREVIEW_READY");
        assertThat(previews.approveWorkbook(p.getId(), ImportPreview.Kind.PORTFOLIO, null).started()).isTrue();
    }
}
