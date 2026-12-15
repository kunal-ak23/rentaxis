package com.datagami.rentaxis.core.service.importpreview;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.entity.ImportPreview;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.datagami.rentaxis.domain.repository.ImportPreviewRepository;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The dry run every import goes through (ruling 10 Dec 2026): upload, a preview of what
 * approving will do, then Approve or Cancel.
 *
 * <h2>Where the file waits</h2>
 * <p>In {@code import_previews} (changeset 215), tenant-scoped and expiring after
 * {@link #TTL}. Approve imports the <em>stored</em> bytes, so what is imported is what
 * was previewed, byte for byte, and nobody has to upload the file twice. The workbook
 * imports also keep their existing {@code import_jobs} row: the preview runs on it
 * ({@code PREVIEWING} → {@code PREVIEW_READY}) and the Approve continues it
 * ({@code VALIDATING} → {@code PERSISTING} → {@code COMPLETED}), so the polling and the
 * result screen are the ones the imports already had.</p>
 *
 * <h2>Approve applies exactly what was previewed</h2>
 * <p>The preview stores a fingerprint of the file and its plan. Approve plans the same
 * bytes again against the database as it is now and compares: a different plan (a unit
 * somebody added meanwhile, a contract posted, a renter renamed) refuses with
 * {@link #STALE_MESSAGE} and writes nothing.</p>
 *
 * <h2>Once per preview</h2>
 * <p>Approve takes the preview row's lock and moves it READY → APPROVED in the same
 * transaction; a second Approve (a double click, a retry) waits for the first, finds it
 * APPROVED and is answered with the first one's job or result instead of importing
 * again.</p>
 */
@Service
public class ImportPreviewService {

    public static final Duration TTL = Duration.ofHours(24);

    public static final String STALE_CODE = "import.previewStale";
    public static final String STALE_MESSAGE = "The data changed since the preview; run the preview again.";

    /**
     * Review of #528 (M1): at most this many previews open (running or waiting for
     * Approve) per organisation at once. Each holds its file until it ends or expires.
     */
    public static final int MAX_OPEN = 20;
    public static final String LIMIT_CODE = "import.previewLimit";
    public static final String LIMIT_MESSAGE = "This organisation already has " + MAX_OPEN
            + " import previews waiting for Approve. Approve or cancel one, or wait for them to expire"
            + " (24 hours after upload), then upload the file again.";

    /** Review of #528 (M2): the import executor refused the work; nothing was lost, try again. */
    public static final String BUSY_CODE = "import.busy";

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .findAndRegisterModules();

    private final ImportPreviewRepository previews;
    private final ImportJobRepository jobs;

    public ImportPreviewService(ImportPreviewRepository previews, ImportJobRepository jobs) {
        this.previews = previews;
        this.jobs = jobs;
    }

    /** A refusal the screen can act on: {@code code} is a stable key the web translates. */
    public static class PreviewRefusedException extends RuntimeException {
        private final String code;
        private final int status;

        public PreviewRefusedException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public String code() {
            return code;
        }

        public int status() {
            return status;
        }
    }

    /** What the preview endpoints answer. {@code plan} is null while the preview is still running. */
    public record PreviewDTO(UUID previewId, UUID jobId, ImportPreview.Kind kind, ImportPreview.Status status,
                             String fileName, Instant createdAt, Instant expiresAt, ImportPlan.Preview plan,
                             Map<String, Object> result) {}

    /** What Approve answers: the job the import runs on (workbooks), and whether this call started it. */
    public record Approved(UUID previewId, UUID jobId, boolean started) {}

    // ------------------------------------------------------------------
    // workbooks: portfolio and cut-over
    // ------------------------------------------------------------------

    /**
     * Stage a workbook and its job. The caller then runs the preview on the import
     * executor ({@code PortfolioImportService.previewAsync}).
     */
    @Transactional
    public ImportPreview startWorkbook(ImportPreview.Kind kind, String fileName, byte[] bytes, UUID userId) {
        UUID tenantId = requireTenant();
        requireRoomForAnother(tenantId);
        ImportJob job = new ImportJob();
        job.setStatus("PREVIEWING");
        job.setFileName(fileName);
        job.setCreatedBy(userId);
        job = jobs.save(job);

        ImportPreview p = new ImportPreview();
        p.setKind(kind);
        p.setStatus(ImportPreview.Status.PREVIEWING);
        p.setFileName(fileName);
        p.setFileBytes(bytes);
        p.setImportJobId(job.getId());
        p.setCreatedBy(userId);
        p.setExpiresAt(Instant.now().plus(TTL));
        return previews.save(p);
    }

    /** The stored bytes and kind, for the executor thread. Explicitly tenant-scoped. */
    @Transactional(readOnly = true)
    public ImportPreview load(UUID previewId, UUID tenantId) {
        return previews.findByIdAndTenantId(previewId, tenantId)
                .orElseThrow(() -> new NotFoundException("Import preview not found"));
    }

    /** The preview is ready: its plan and fingerprint stored, its job PREVIEW_READY. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void ready(UUID previewId, UUID tenantId, ImportPlan.Preview plan, String fingerprint) {
        ImportPreview p = previews.findByIdAndTenantId(previewId, tenantId).orElse(null);
        if (p == null || p.getStatus() != ImportPreview.Status.PREVIEWING) return;
        p.setPreview(write(plan));
        p.setPlanFingerprint(fingerprint);
        p.setStatus(ImportPreview.Status.READY);
        previews.save(p);
        if (p.getImportJobId() != null) {
            jobs.findById(p.getImportJobId()).filter(j -> tenantId.equals(j.getTenantId())).ifPresent(j -> {
                j.setStatus("PREVIEW_READY");
                jobs.save(j);
            });
        }
    }

    /**
     * The preview could not be computed at all (an unreadable file is a plan with errors,
     * not this), or the executor refused to run it. The preview is FAILED and its job
     * FAILED, so neither is left waiting: uploading the file again starts a new preview.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failed(UUID previewId, UUID tenantId) {
        failed(previewId, tenantId, null);
    }

    /**
     * {@link #failed(UUID, UUID)}, saying why (15 Dec 2026): {@code reason} is stored as
     * the preview's one error (a plan that cannot be approved) and as the job's errors,
     * so the screen shows a sentence rather than an empty FAILED.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void failed(UUID previewId, UUID tenantId, ImportErrorDTO reason) {
        previews.findByIdAndTenantId(previewId, tenantId).ifPresent(p -> {
            p.setStatus(ImportPreview.Status.FAILED);
            p.setFileBytes(null);
            if (reason != null) p.setPreview(write(new ImportPlan().finish(List.of(reason), List.of())));
            previews.save(p);
            if (p.getImportJobId() != null) {
                jobs.findById(p.getImportJobId()).filter(j -> tenantId.equals(j.getTenantId()))
                        .filter(j -> "PREVIEWING".equals(j.getStatus()) || "PREVIEW_READY".equals(j.getStatus()))
                        .ifPresent(j -> {
                            j.setStatus("FAILED");
                            j.setCompletedAt(Instant.now());
                            if (reason != null) j.setErrors(write(List.of(reason)));
                            jobs.save(j);
                        });
            }
        });
    }

    /**
     * Review of #528 (M2): the executor refused the approved import, so nothing ran. The
     * preview goes back to READY and its job to PREVIEW_READY, so pressing Approve again
     * (the same fingerprint check applies) is all a retry needs.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void approvalNotStarted(UUID previewId, UUID tenantId) {
        previews.lockByIdAndTenantId(previewId, tenantId).ifPresent(p -> {
            if (p.getStatus() != ImportPreview.Status.APPROVED) return;
            p.setStatus(ImportPreview.Status.READY);
            p.setApprovedAt(null);
            p.setApprovedBy(null);
            previews.save(p);
            if (p.getImportJobId() != null) {
                jobs.findById(p.getImportJobId()).filter(j -> tenantId.equals(j.getTenantId()))
                        .filter(j -> "VALIDATING".equals(j.getStatus()))
                        .ifPresent(j -> {
                            j.setStatus("PREVIEW_READY");
                            jobs.save(j);
                        });
            }
        });
    }

    /**
     * Approve a workbook preview. Holds the preview's row lock: a second Approve waits
     * here and is answered with the first one's job.
     *
     * @return {@code started} true when this call moved the preview to APPROVED, and the
     *         caller must now run the import on the executor
     */
    @Transactional
    public Approved approveWorkbook(UUID previewId, ImportPreview.Kind kind, UUID userId) {
        ImportPreview p = lockForAct(previewId, kind);
        if (p.getStatus() == ImportPreview.Status.APPROVED) {
            return new Approved(p.getId(), p.getImportJobId(), false);
        }
        requireApprovable(p);
        p.setStatus(ImportPreview.Status.APPROVED);
        p.setApprovedAt(Instant.now());
        p.setApprovedBy(userId);
        previews.save(p);
        if (p.getImportJobId() != null) {
            jobs.findById(p.getImportJobId()).ifPresent(j -> {
                j.setStatus("VALIDATING");
                jobs.save(j);
            });
        }
        return new Approved(p.getId(), p.getImportJobId(), true);
    }

    /** The approved import ran, or was refused as stale: either way the file is no longer kept. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finished(UUID previewId, UUID tenantId, boolean stale) {
        finished(previewId, tenantId, stale, false);
    }

    /**
     * The same; with {@code keepFile} (15 Dec 2026, partial import) the file stays until
     * the preview expires, for the download of the rows that were not added.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finished(UUID previewId, UUID tenantId, boolean stale, boolean keepFile) {
        previews.findByIdAndTenantId(previewId, tenantId).ifPresent(p -> {
            if (stale) p.setStatus(ImportPreview.Status.STALE);
            if (!keepFile || stale) p.setFileBytes(null);
            previews.save(p);
        });
    }

    /** A workbook preview's file and plan, for the not-added download; 404 once the file is gone. */
    @Transactional(readOnly = true)
    public FileAndPlan fileAndPlan(UUID previewId, ImportPreview.Kind kind) {
        UUID tenantId = requireTenant();
        ImportPreview p = previews.findByIdAndTenantId(previewId, tenantId)
                .filter(x -> x.getKind() == kind)
                .orElseThrow(() -> new NotFoundException("Import preview not found"));
        ImportPlan.Preview plan = read(p.getPreview());
        // #555 review, minor 4: the file is kept 24 h; past expiresAt it is gone even
        // before the sweep clears the bytes.
        boolean expired = p.getExpiresAt() != null && p.getExpiresAt().isBefore(Instant.now());
        if (expired || p.getFileBytes() == null || plan == null) {
            throw new NotFoundException("The file of this import is no longer kept; upload it again.");
        }
        return new FileAndPlan(p.getFileBytes(), plan);
    }

    public record FileAndPlan(byte[] file, ImportPlan.Preview plan) {}

    // ------------------------------------------------------------------
    // the Units CSV: synchronous, no job
    // ------------------------------------------------------------------

    @Transactional
    public ImportPreview stageUnitsCsv(UUID propertyId, UUID buildingId, String fileName, byte[] bytes, UUID userId,
                                       ImportPlan.Preview plan, String fingerprint) {
        UUID tenantId = requireTenant();
        requireRoomForAnother(tenantId);
        ImportPreview p = new ImportPreview();
        p.setKind(ImportPreview.Kind.UNITS_CSV);
        p.setStatus(ImportPreview.Status.READY);
        p.setFileName(fileName);
        p.setFileBytes(bytes);
        p.setPropertyId(propertyId);
        p.setBuildingId(buildingId);
        p.setCreatedBy(userId);
        p.setExpiresAt(Instant.now().plus(TTL));
        p.setPreview(write(plan));
        p.setPlanFingerprint(fingerprint);
        return previews.save(p);
    }

    /**
     * The Units CSV preview, locked for its Approve; the caller (in this same
     * transaction) re-plans, compares and applies. An APPROVED one is returned as it is,
     * and the caller answers with its stored result.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ImportPreview lockUnitsCsvForApprove(UUID previewId) {
        ImportPreview p = lockForAct(previewId, ImportPreview.Kind.UNITS_CSV);
        if (p.getStatus() == ImportPreview.Status.APPROVED) return p;
        requireApprovable(p);
        return p;
    }

    /** Record the Units CSV Approve, in the caller's transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void unitsCsvApproved(ImportPreview p, UUID userId, Map<String, Object> result) {
        p.setStatus(ImportPreview.Status.APPROVED);
        p.setApprovedAt(Instant.now());
        p.setApprovedBy(userId);
        p.setResult(write(result));
        p.setFileBytes(null);
        previews.save(p);
    }

    /** Stale on Approve: recorded in a transaction of its own, so it survives the caller's rollback. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markStale(UUID previewId, UUID tenantId) {
        previews.findByIdAndTenantId(previewId, tenantId).ifPresent(p -> {
            if (p.getStatus() != ImportPreview.Status.READY) return;
            p.setStatus(ImportPreview.Status.STALE);
            p.setFileBytes(null);
            previews.save(p);
        });
    }

    // ------------------------------------------------------------------
    // all kinds
    // ------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PreviewDTO get(UUID previewId, ImportPreview.Kind kind) {
        UUID tenantId = requireTenant();
        ImportPreview p = previews.findByIdAndTenantId(previewId, tenantId)
                .filter(x -> x.getKind() == kind)
                .orElseThrow(() -> new NotFoundException("Import preview not found"));
        return dto(p);
    }

    /** Cancel: nothing was written by the preview, so all there is to do is let the file go. */
    @Transactional
    public PreviewDTO cancel(UUID previewId, ImportPreview.Kind kind) {
        ImportPreview p = lockForAct(previewId, kind);
        if (p.getStatus() == ImportPreview.Status.APPROVED) {
            throw new PreviewRefusedException(409, "import.previewApproved",
                    "This preview has already been approved; the import is running or done.");
        }
        p.setStatus(ImportPreview.Status.CANCELLED);
        p.setFileBytes(null);
        previews.save(p);
        if (p.getImportJobId() != null) {
            jobs.findById(p.getImportJobId()).ifPresent(j -> {
                j.setStatus("CANCELLED");
                j.setCompletedAt(Instant.now());
                jobs.save(j);
            });
        }
        return dto(p);
    }

    public PreviewDTO dto(ImportPreview p) {
        return new PreviewDTO(p.getId(), p.getImportJobId(), p.getKind(), p.getStatus(), p.getFileName(),
                p.getCreatedAt(), p.getExpiresAt(), read(p.getPreview()), readMap(p.getResult()));
    }

    private ImportPreview lockForAct(UUID previewId, ImportPreview.Kind kind) {
        UUID tenantId = requireTenant();
        return previews.lockByIdAndTenantId(previewId, tenantId)
                .filter(x -> x.getKind() == kind)
                .orElseThrow(() -> new NotFoundException("Import preview not found"));
    }

    /** Housekeeping, then the open-preview cap (review of #528, M1). */
    private void requireRoomForAnother(UUID tenantId) {
        Instant now = Instant.now();
        previews.deleteExpired(tenantId, now);
        if (previews.countOpen(tenantId, now) >= MAX_OPEN) {
            throw new PreviewRefusedException(409, LIMIT_CODE, LIMIT_MESSAGE);
        }
    }

    private static void requireApprovable(ImportPreview p) {
        switch (p.getStatus()) {
            case STALE -> throw new PreviewRefusedException(409, STALE_CODE, STALE_MESSAGE);
            case CANCELLED -> throw new PreviewRefusedException(409, "import.previewCancelled",
                    "This preview was cancelled; upload the file again.");
            case PREVIEWING -> throw new PreviewRefusedException(409, "import.previewRunning",
                    "The preview is still running; wait for it to finish.");
            case FAILED -> throw new PreviewRefusedException(409, "import.previewFailed",
                    "This preview could not be completed; upload the file again.");
            default -> { }
        }
        if (p.getExpiresAt() != null && p.getExpiresAt().isBefore(Instant.now())) {
            throw new PreviewRefusedException(409, "import.previewExpired",
                    "This preview has expired; run the preview again.");
        }
        ImportPlan.Preview plan = read(p.getPreview());
        if (plan == null || !plan.canApprove()) {
            throw new PreviewRefusedException(409, "import.previewHasErrors",
                    "The preview found errors; correct the file and run the preview again.");
        }
    }

    private static UUID requireTenant() {
        UUID id = TenantContextHolder.getTenantId();
        if (id == null) throw new IllegalStateException("Import preview without a tenant; refusing unscoped work");
        return id;
    }

    static String write(Object value) {
        if (value == null) return null;
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the import preview", e);
        }
    }

    public static ImportPlan.Preview read(String json) {
        if (json == null) return null;
        try {
            return JSON.readValue(json, ImportPlan.Preview.class);
        } catch (Exception e) {
            throw new IllegalStateException("Could not read the stored import preview", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMap(String json) {
        if (json == null) return null;
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            return null;
        }
    }
}
