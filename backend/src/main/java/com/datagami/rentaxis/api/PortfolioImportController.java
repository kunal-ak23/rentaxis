package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.api.dto.PortfolioImportJobDetailsDTO;
import com.datagami.rentaxis.api.dto.PortfolioImportResultDTO;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.PortfolioTemplateService;
import com.datagami.rentaxis.core.service.WorkbookGuard;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.ImportJob;
import com.datagami.rentaxis.domain.repository.ImportJobRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.*;

@Slf4j
@RestController
@RequestMapping("/api/v1/import/portfolio")
@RequiredArgsConstructor
public class PortfolioImportController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PortfolioImportController.class);

    private final PortfolioImportService importService;
    private final PortfolioTemplateService templateService;
    private final ImportJobRepository importJobRepository;

    private static final ObjectMapper objectMapper = new ObjectMapper();

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> importPortfolio(
            @RequestParam("file") MultipartFile file) {
        UUID userId = CallerIdentity.callerId();
        String filename = file.getOriginalFilename();
        if (filename == null || !filename.toLowerCase().endsWith(".xlsx")) {
            return ResponseEntity.badRequest().body(Map.of("error", "Only .xlsx files are supported"));
        }

        if (file.getSize() > 5 * 1024 * 1024) {
            return ResponseEntity.badRequest().body(Map.of("error", "File size exceeds 5MB limit"));
        }

        try {
            byte[] fileBytes = file.getBytes();
            UUID tenantId = TenantContextHolder.getTenantId();

            ImportJob job = new ImportJob();
            job.setStatus("VALIDATING");
            job.setFileName(filename);
            job.setCreatedBy(userId);
            ImportJob savedJob = importJobRepository.save(job);

            // The caller's own authentication rides along: the rows the sheet marks
            // ACTIVE are posted on the executor thread, and posting runs through
            // LeaseAccessPolicy, which fails closed for a thread with no user.
            importService.processImportAsync(fileBytes, savedJob, tenantId,
                    SecurityContextHolder.getContext().getAuthentication());

            return ResponseEntity.ok(Map.of("jobId", savedJob.getId()));
        } catch (Exception e) {
            // Break-it R3 data3 F4: the detail stays in the log, under the reference shown.
            com.datagami.rentaxis.core.service.ImportFailures.Safe safe = com.datagami.rentaxis.core.service.ImportFailures
                    .safe(e, com.datagami.rentaxis.core.service.ImportFailures.Kind.IMPORT, log, "Starting portfolio import");
            return ResponseEntity.internalServerError().body(Map.of("error", safe.message(), "message", safe.message()));
        }
    }

    @GetMapping("/{jobId}/status")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<PortfolioImportResultDTO> getStatus(@PathVariable UUID jobId) {
        return importJobRepository.findById(jobId)
                .filter(job -> job.getTenantId().equals(TenantContextHolder.getTenantId()))
                .map(job -> ResponseEntity.ok(mapToResult(job)))
                .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/template")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<byte[]> downloadTemplate() {
        try {
            byte[] template = templateService.generateTemplate();
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=portfolio-import-template.xlsx")
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(template);
        } catch (Exception e) {
            log.error("Failed to generate template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // ==================================================================
    // Accounting v2 cut-over (spec §10.3)
    // ==================================================================
    //
    // A sub-path of the same controller, deliberately: there is ONE importer, one
    // import_jobs table and one polling contract, and the cut-over is a second
    // sheet dialect rather than a second pipeline. What it does need of its own is
    // a role gate — every cut-over control admits ACCOUNTANT as well, because the
    // person who assembles a cut-over workbook out of a PACT export is the
    // accountant, and a template they must ask an admin to fetch is a template they
    // will rebuild by hand. The v1 endpoints above keep the roles they had.

    /** Same wording as {@code RecognitionController.NO_TENANT} — one sentence, said consistently. */
    static final String NO_TENANT = "Select an organisation first";

    /** Every cut-over control. */
    private static final String CUTOVER_ROLES = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')";

    /** The ordinary multipart ceiling; the global handler turns an over-size upload into a 400. */
    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;

    /** What the upload answers with. A record, so the shape is the contract. */
    public record ImportJobStartedDTO(UUID jobId) {}

    @GetMapping("/cutover/template")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> downloadCutOverTemplate() {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        try {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=contract-import-template.xlsx")
                    .contentType(MediaType.parseMediaType(
                            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(templateService.generateCutOverTemplate());
        } catch (Exception e) {
            log.error("Failed to generate the cut-over template", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * Upload a cut-over workbook. Answers {@code {"jobId": …}} at once and does the
     * work on the import executor, exactly as the v1 upload does — a six-hundred
     * contract workbook is not a request anybody should hold a connection open for.
     *
     * <p>The file is checked by its <em>signature</em>, not by its name or its
     * declared content type: a renamed executable with an .xlsx extension would
     * otherwise reach the parser, and the browser's Content-Type is whatever the
     * client felt like sending.</p>
     */
    @PostMapping(path = "/cutover", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> importCutOver(@RequestParam("file") MultipartFile file) {
        // Who uploaded it comes from the AUTHENTICATED principal, not from the
        // client-supplied X-User-Id header (review M7) — the same source
        // ImportBatchController.post uses. Attribution only, so this was cosmetic
        // rather than a hole, but the header is the subject of an open P0 and a new
        // endpoint should not add a reader of it. The v1 upload above reads the
        // principal too (PR #342).
        UUID userId = currentUserId(SecurityContextHolder.getContext().getAuthentication());
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;

        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Choose a cut-over workbook to upload"));
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            return ResponseEntity.badRequest().body(Map.of("error", "File size exceeds the 10MB limit"));
        }

        byte[] fileBytes;
        try {
            fileBytes = file.getBytes();
        } catch (Exception e) {
            log.error("Failed to read the uploaded cut-over workbook", e);
            return ResponseEntity.badRequest().body(Map.of("error", "The uploaded file could not be read"));
        }
        // By signature, never by the filename or the browser's Content-Type. The
        // same check WorkbookGuard applies before it parses anything, done here so
        // an obviously wrong file is a 400 rather than a job that fails a second later.
        if (!WorkbookGuard.looksLikeXlsx(fileBytes)) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "Only .xlsx workbooks are supported; this file is not one"));
        }

        UUID tenantId = TenantContextHolder.getTenantId();
        ImportJob job = new ImportJob();
        job.setStatus("VALIDATING");
        String filename = file.getOriginalFilename();
        job.setFileName(filename == null || filename.isBlank() ? "cutover.xlsx" : filename);
        job.setCreatedBy(userId);
        ImportJob savedJob = importJobRepository.save(job);

        importService.processCutoverImportAsync(fileBytes, savedJob, tenantId);
        return ResponseEntity.ok(new ImportJobStartedDTO(savedJob.getId()));
    }

    /**
     * The poll. Its own path rather than the v1 one so the cut-over's wider role gate
     * does not widen the v1 import's; the body is the same DTO, with
     * {@code importBatchId} filled in once the persist phase has run.
     */
    @GetMapping("/cutover/{jobId}/status")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> getCutOverStatus(@PathVariable UUID jobId) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        return importJobRepository.findById(jobId)
                .filter(job -> job.getTenantId().equals(TenantContextHolder.getTenantId()))
                .<ResponseEntity<?>>map(job -> ResponseEntity.ok(mapToResult(job)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    // ==================================================================
    // The dry run (ruling 10 Dec 2026): upload, preview, then Approve or Cancel
    // ==================================================================
    //
    // Each import keeps its own role gate: the portfolio preview admits who the
    // portfolio upload admits, the cut-over preview who the cut-over upload admits.
    // A preview is found by id AND kind, so one door cannot act on the other's.

    @PostMapping(path = "/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> previewPortfolio(@RequestParam("file") MultipartFile file) {
        return startPreview(file, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO, 5L * 1024 * 1024);
    }

    @GetMapping("/preview/{previewId}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> getPortfolioPreview(@PathVariable UUID previewId) {
        return getPreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO);
    }

    @PostMapping("/preview/{previewId}/approve")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> approvePortfolioPreview(@PathVariable UUID previewId) {
        return approvePreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO);
    }

    @PostMapping("/preview/{previewId}/cancel")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> cancelPortfolioPreview(@PathVariable UUID previewId) {
        return cancelPreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO);
    }

    /**
     * 15 Dec 2026 (partial import): the rows the preview does not add (or the approved
     * import did not add), as a workbook to fix and upload again: only those rows and the
     * rows they need, with a Reason column. 404 when there are none or the file is gone.
     */
    @GetMapping("/preview/{previewId}/not-added")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<?> notAddedRows(@PathVariable UUID previewId,
                                          @RequestParam(value = "locale", required = false) String locale) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.FileAndPlan fp =
                previewService.fileAndPlan(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO);
        // #555 review, minor 7: the Reason column in the caller's language, where it has one.
        boolean arabic = locale != null && locale.trim().toLowerCase(java.util.Locale.ROOT).startsWith("ar");
        Map<com.datagami.rentaxis.core.service.PartialImport.Ref, String> rows = new LinkedHashMap<>();
        for (com.datagami.rentaxis.core.service.importpreview.ImportPlan.Row r : fp.plan().rows()) {
            if (r.action() != com.datagami.rentaxis.core.service.importpreview.ImportPlan.Action.ERROR || r.row() == null) continue;
            String reason = String.join(" ", r.errors());
            if (arabic) {
                reason = String.join(" ", r.errors().stream().map(msg -> arabicReason(fp.plan().errors(), r, msg)).toList());
            }
            rows.merge(new com.datagami.rentaxis.core.service.PartialImport.Ref(r.sheet(), r.row()),
                    reason, (a, b) -> a.equals(b) || b.isEmpty() ? a : a + " " + b);
        }
        if (rows.isEmpty()) {
            return ResponseEntity.status(404).body(Map.of("error", "Every row of this file is imported; there is nothing to download."));
        }
        try (org.apache.poi.ss.usermodel.Workbook wb = WorkbookGuard.open(fp.file())) {
            byte[] out = com.datagami.rentaxis.core.service.PartialImport.notAddedWorkbook(wb, rows, arabic);
            return ResponseEntity.ok()
                    .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"not-added-rows.xlsx\"")
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .body(out);
        } catch (java.io.IOException e) {
            log.warn("Not-added download of import preview {} failed", previewId, e);
            return ResponseEntity.status(500).body(Map.of("error", "The download could not be built; try again."));
        }
    }

    /** A plan row's error in Arabic when the preview's coded error of that row and text has Arabic. */
    private static String arabicReason(List<com.datagami.rentaxis.api.dto.ImportErrorDTO> errors,
                                       com.datagami.rentaxis.core.service.importpreview.ImportPlan.Row row, String message) {
        if (errors != null) {
            for (com.datagami.rentaxis.api.dto.ImportErrorDTO e : errors) {
                if (e.getCode() != null && java.util.Objects.equals(e.getSheet(), row.sheet())
                        && java.util.Objects.equals(e.getRow(), row.row()) && message.equals(e.getMessage())) {
                    return com.datagami.rentaxis.core.service.PartialImport.reasonText(e, true);
                }
            }
        }
        return message;
    }

    @PostMapping(path = "/cutover/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> previewCutOver(@RequestParam("file") MultipartFile file) {
        return startPreview(file, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER, MAX_UPLOAD_BYTES);
    }

    @GetMapping("/cutover/preview/{previewId}")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> getCutOverPreview(@PathVariable UUID previewId) {
        return getPreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER);
    }

    @PostMapping("/cutover/preview/{previewId}/approve")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> approveCutOverPreview(@PathVariable UUID previewId) {
        return approvePreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER);
    }

    @PostMapping("/cutover/preview/{previewId}/cancel")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> cancelCutOverPreview(@PathVariable UUID previewId) {
        return cancelPreview(previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind.CUTOVER);
    }

    private com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previewService;

    @org.springframework.beans.factory.annotation.Autowired
    public void setPreviewService(com.datagami.rentaxis.core.service.importpreview.ImportPreviewService previewService) {
        this.previewService = previewService;
    }

    private ResponseEntity<?> startPreview(MultipartFile file, com.datagami.rentaxis.domain.entity.ImportPreview.Kind kind,
                                           long maxBytes) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Choose a workbook to upload"));
        }
        if (file.getSize() > maxBytes) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "File size exceeds the " + (maxBytes / (1024 * 1024)) + "MB limit"));
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "The uploaded file could not be read"));
        }
        if (!WorkbookGuard.looksLikeXlsx(bytes)) {
            return ResponseEntity.badRequest().body(Map.of("error",
                    "Only .xlsx workbooks are supported; this file is not one"));
        }
        String filename = file.getOriginalFilename();
        UUID userId = currentUserId(SecurityContextHolder.getContext().getAuthentication());
        com.datagami.rentaxis.domain.entity.ImportPreview staged;
        try {
            staged = previewService.startWorkbook(kind, filename == null || filename.isBlank() ? "import.xlsx" : filename,
                    bytes, userId);
        } catch (com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException e) {
            return refused(e);
        }
        try {
            importService.previewAsync(staged.getId(), TenantContextHolder.getTenantId());
        } catch (org.springframework.core.task.TaskRejectedException e) {
            // Review of #528 (M2): the executor is full. The preview and its job are
            // marked FAILED rather than left PREVIEWING for ever; uploading again retries.
            log.warn("Import preview {} not started: import executor saturated", staged.getId());
            previewService.failed(staged.getId(), TenantContextHolder.getTenantId());
            return refused(new com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException(
                    503, com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.BUSY_CODE,
                    "The importer is busy; upload the file again in a minute."));
        }
        return ResponseEntity.ok(Map.of("previewId", staged.getId(), "jobId", staged.getImportJobId()));
    }

    private ResponseEntity<?> getPreview(UUID previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind kind) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        return ResponseEntity.ok(previewService.get(previewId, kind));
    }

    private ResponseEntity<?> approvePreview(UUID previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind kind) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        try {
            var approved = previewService.approveWorkbook(previewId, kind, currentUserId(auth));
            // Only the call that moved the preview to APPROVED starts the import, and only
            // once that move has committed: a second click is answered with the same job.
            if (approved.started()) {
                try {
                    importService.applyPreviewAsync(previewId, TenantContextHolder.getTenantId(),
                            kind == com.datagami.rentaxis.domain.entity.ImportPreview.Kind.PORTFOLIO ? auth : null);
                } catch (org.springframework.core.task.TaskRejectedException e) {
                    // Review of #528 (M2): nothing ran. Back to READY, so Approve can be pressed again.
                    log.warn("Import preview {} approved but not started: import executor saturated", previewId);
                    previewService.approvalNotStarted(previewId, TenantContextHolder.getTenantId());
                    return refused(new com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException(
                            503, com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.BUSY_CODE,
                            "The importer is busy; press Approve again in a minute."));
                }
            }
            return ResponseEntity.ok(Map.of("previewId", approved.previewId(), "jobId", approved.jobId(),
                    "started", approved.started()));
        } catch (com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException e) {
            return refused(e);
        }
    }

    private ResponseEntity<?> cancelPreview(UUID previewId, com.datagami.rentaxis.domain.entity.ImportPreview.Kind kind) {
        ResponseEntity<?> noTenant = tenantMissing();
        if (noTenant != null) return noTenant;
        try {
            return ResponseEntity.ok(previewService.cancel(previewId, kind));
        } catch (com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException e) {
            return refused(e);
        }
    }

    static ResponseEntity<?> refused(com.datagami.rentaxis.core.service.importpreview.ImportPreviewService.PreviewRefusedException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", true, "message", e.getMessage(),
                "code", e.code(), "status", e.status()));
    }

    /**
     * {@code ApiSecurityFilter} authorises a SUPER_ADMIN unconditionally but only
     * populates {@code TenantContextHolder} once they have picked an organisation.
     * Without this guard a platform admin with none selected reaches a service that
     * assumes an ambient tenant — and the Hibernate tenant filter is left off when
     * the context is empty, so an import would write its rows nowhere in particular.
     *
     * @return the 400 to return, or null when an organisation is selected.
     */
    private ResponseEntity<?> tenantMissing() {
        return TenantContextHolder.getTenantId() == null
                ? ResponseEntity.badRequest().body(Map.of("error", NO_TENANT))
                : null;
    }

    /**
     * Every row of a list, carrying the severity the list it came from means.
     *
     * <p>Stamped here rather than trusted from the stored JSON: the column holds rows
     * written before {@code severity} existed, and the two arrays have always been
     * the real classification. A null list is a list of none, not a null.</p>
     */
    private static List<ImportErrorDTO> stamped(List<ImportErrorDTO> rows, ImportErrorDTO.Severity severity) {
        if (rows == null) return Collections.emptyList();
        rows.forEach(r -> r.setSeverity(severity));
        return rows;
    }

    /** Same shape as {@code PostingService.currentUserId}: null for a system-run job. */
    private static UUID currentUserId(Authentication auth) {
        if (auth == null || !(auth.getPrincipal() instanceof String s)) return null;
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Package-private for unit tests. */
    PortfolioImportResultDTO mapToResult(ImportJob job) {
        PortfolioImportResultDTO dto = new PortfolioImportResultDTO();
        dto.setJobId(job.getId());
        dto.setStatus(job.getStatus());
        dto.setPropertiesCreated(job.getPropertiesCreated());
        dto.setBuildingsCreated(job.getBuildingsCreated());
        dto.setUnitsCreated(job.getUnitsCreated());
        dto.setRentersCreated(job.getRentersCreated());
        dto.setLeasesCreated(job.getLeasesCreated());
        // The job's schedules_created column now counts the cheque rows the import
        // built; the wire name follows what it holds.
        dto.setChequesCreated(job.getSchedulesCreated());

        // Cut-over only; null on every v1 job, and on a cut-over job that never
        // reached the persist phase.
        dto.setImportBatchId(job.getImportBatchId());

        // The errors column carries either:
        //   - the legacy array form (List<ImportErrorDTO>) for jobs older than the
        //     bulk-import counters extension and validation-failed jobs, or
        //   - the new wrapper form (PortfolioImportJobDetailsDTO) carrying counters
        //     and warnings alongside any errors. Detect by the first non-whitespace
        //     character so existing rows keep parsing.
        String raw = job.getErrors();
        if (raw == null) {
            dto.setErrors(Collections.emptyList());
        } else {
            String trimmed = raw.stripLeading();
            if (trimmed.startsWith("{")) {
                try {
                    PortfolioImportJobDetailsDTO details = objectMapper.readValue(raw, PortfolioImportJobDetailsDTO.class);
                    dto.setErrors(stamped(details.getErrors(), ImportErrorDTO.Severity.ERROR));
                    dto.setWarnings(stamped(details.getWarnings(), ImportErrorDTO.Severity.WARNING));
                    if (details.getNotAdded() != null && !details.getNotAdded().isEmpty()) {
                        dto.setNotAdded(stamped(details.getNotAdded(), ImportErrorDTO.Severity.ERROR));
                    }
                    if (details.getChequesFromSheet() != null) dto.setChequesFromSheet(details.getChequesFromSheet());
                    if (details.getBookingDepositsCreated() != null) dto.setBookingDepositsCreated(details.getBookingDepositsCreated());
                    if (details.getContractsCreated() != null) dto.setContractsCreated(details.getContractsCreated());
                    if (details.getMappingsCreated() != null) dto.setMappingsCreated(details.getMappingsCreated());
                    if (details.getLeasesPosted() != null) dto.setLeasesPosted(details.getLeasesPosted());
                    dto.setParkingBaysCreated(details.getParkingBaysCreated());
                    dto.setParkingBaysUpdated(details.getParkingBaysUpdated());
                    dto.setChequeStatusesChanged(details.getChequeStatusesChanged());
                } catch (Exception e) {
                    log.warn("Failed to parse import job {} errors as wrapper object: {}", job.getId(), e.toString());
                    dto.setErrors(List.of(ImportErrorDTO.file("General", "File", "Could not parse error details")));
                }
            } else {
                try {
                    dto.setErrors(stamped(objectMapper.readValue(raw,
                            new TypeReference<List<ImportErrorDTO>>() {}), ImportErrorDTO.Severity.ERROR));
                } catch (Exception e) {
                    log.warn("Failed to parse import job {} errors as legacy array: {}", job.getId(), e.toString());
                    dto.setErrors(List.of(ImportErrorDTO.file("General", "File", "Could not parse error details")));
                }
            }
        }

        return dto;
    }
}
