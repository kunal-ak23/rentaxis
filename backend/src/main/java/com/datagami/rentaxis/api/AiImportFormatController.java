package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.ImportErrorDTO;
import com.datagami.rentaxis.core.service.PortfolioImportService;
import com.datagami.rentaxis.core.service.aiformat.AiFormatException;
import com.datagami.rentaxis.core.service.aiformat.AiImportFormatService;
import com.datagami.rentaxis.core.service.aiformat.FormattedOutput;
import com.datagami.rentaxis.core.service.aiformat.PlanPrompt;
import com.datagami.rentaxis.core.service.aiformat.SourceFileReader;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * "Let AI format it", beside the portfolio import it feeds. Same roles as the v1
 * portfolio upload; an organisation must be selected. Nothing here imports: the
 * format call returns a workbook for the user to review, and the validate call runs
 * the import's own validation on a workbook and writes nothing.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/import/portfolio/ai-format")
@RequiredArgsConstructor
public class AiImportFormatController {

    private static final String ROLES = "hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')";
    /** The cut-over upload's own roles (PortfolioImportController): the accountant assembles it. */
    private static final String CUTOVER_ROLES = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')";
    private static final long MAX_VALIDATE_BYTES = 10L * 1024 * 1024;

    private final AiImportFormatService service;

    public record StatusDTO(boolean available) {
    }

    public record NoteDTO(String type, String sheet, Integer row, String column, String detail) {
        static NoteDTO of(FormattedOutput.Note n) {
            return new NoteDTO(n.type().name(), n.sheet(), n.row(), n.column(), n.detail());
        }
    }

    /**
     * {@code cutoverSuggested}: the file looks like a building-handover cut-off sheet, which
     * the cut-over (acquisition) path formats properly. {@code cutoffDate}: the acquisition
     * date the cut-over path used ("" on the portfolio path).
     */
    public record FormatResultDTO(String fileName, String workbookBase64, Map<String, Integer> rowsPerSheet,
                                  int flaggedCells, int noteCount, List<NoteDTO> notes, List<String> assumptions,
                                  boolean cutoverSuggested, String cutoffDate) {
        static FormatResultDTO of(AiImportFormatService.Formatted f) {
            return new FormatResultDTO(f.fileName(), Base64.getEncoder().encodeToString(f.workbook()),
                    f.rowsPerSheet(), f.flaggedCells(), f.noteCount(), f.notes().stream().map(NoteDTO::of).toList(),
                    f.assumptions(), f.cutoverSuggested(), f.cutoffDate());
        }
    }

    public record ValidateResultDTO(boolean valid, List<ImportErrorDTO> errors, List<ImportErrorDTO> warnings) {
    }

    /** Whether the button should show. */
    @GetMapping("/status")
    @PreAuthorize(ROLES)
    public ResponseEntity<?> status() {
        if (TenantContextHolder.getTenantId() == null) return noTenant();
        return ResponseEntity.ok(new StatusDTO(service.isAvailable()));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(ROLES)
    public ResponseEntity<?> format(@RequestParam("file") MultipartFile file) {
        if (TenantContextHolder.getTenantId() == null) return noTenant();
        if (!service.isAvailable()) return error(AiFormatException.notConfigured());
        if (file == null || file.isEmpty()) return badRequest("Choose a file to format");
        if (file.getSize() > SourceFileReader.MAX_FILE_BYTES) {
            return error(AiFormatException.badFile(SourceFileReader.TOO_LARGE));
        }
        try {
            // The bytes are copied into memory only once a slot is held (a BUSY request never reads them).
            AiImportFormatService.Formatted f = service.formatUpload(file::getBytes, file.getOriginalFilename());
            return ResponseEntity.ok(FormatResultDTO.of(f));
        } catch (AiFormatException e) {
            return error(e);
        } catch (IOException e) {
            return badRequest("The uploaded file could not be read");
        }
    }

    /** Whether the cut-over page's button should show. */
    @GetMapping("/cutover/status")
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> cutoverStatus() {
        if (TenantContextHolder.getTenantId() == null) return noTenant();
        return ResponseEntity.ok(new StatusDTO(service.isAvailable()));
    }

    /**
     * A previous owner's building-handover ("cut-off") file into the cut-over workbook, for
     * Finance → Import Batches → Upload cut-over workbook (which dry-runs it before anything
     * posts). {@code cutoffDate} (yyyy-MM-dd, optional) is the acquisition date; without it
     * the date the file states is used.
     */
    @PostMapping(path = "/cutover", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(CUTOVER_ROLES)
    public ResponseEntity<?> formatCutover(@RequestParam("file") MultipartFile file,
                                           @RequestParam(value = "cutoffDate", required = false) String cutoffDate) {
        if (TenantContextHolder.getTenantId() == null) return noTenant();
        if (!service.isAvailable()) return error(AiFormatException.notConfigured());
        if (file == null || file.isEmpty()) return badRequest("Choose a file to format");
        if (file.getSize() > SourceFileReader.MAX_FILE_BYTES) {
            return error(AiFormatException.badFile(SourceFileReader.TOO_LARGE));
        }
        LocalDate cutoff = null;
        if (cutoffDate != null && !cutoffDate.isBlank()) {
            try {
                cutoff = LocalDate.parse(cutoffDate.trim());
            } catch (DateTimeParseException e) {
                return badRequest("The cut-off date must be a date (yyyy-MM-dd)");
            }
        }
        try {
            AiImportFormatService.Formatted f = service.formatUpload(file::getBytes, file.getOriginalFilename(),
                    PlanPrompt.Target.CUTOVER, cutoff);
            return ResponseEntity.ok(FormatResultDTO.of(f));
        } catch (AiFormatException e) {
            return error(e);
        } catch (IOException e) {
            return badRequest("The uploaded file could not be read");
        }
    }

    /** The existing import's validation as a dry run: errors and warnings, nothing persisted. */
    @PostMapping(path = "/validate", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(ROLES)
    public ResponseEntity<?> validate(@RequestParam("file") MultipartFile file) {
        if (TenantContextHolder.getTenantId() == null) return noTenant();
        if (file == null || file.isEmpty()) return badRequest("Choose a workbook to validate");
        if (file.getSize() > MAX_VALIDATE_BYTES) return badRequest("File size exceeds the 10MB limit");
        try {
            PortfolioImportService.ValidationOutcome outcome = service.validate(file.getBytes());
            outcome.errors().forEach(e -> e.setSeverity(ImportErrorDTO.Severity.ERROR));
            outcome.warnings().forEach(w -> w.setSeverity(ImportErrorDTO.Severity.WARNING));
            return ResponseEntity.ok(new ValidateResultDTO(outcome.errors().isEmpty(),
                    outcome.errors(), outcome.warnings()));
        } catch (AiFormatException e) {
            return error(e);
        } catch (IOException e) {
            return badRequest("The uploaded file could not be read");
        }
    }

    private static ResponseEntity<?> noTenant() {
        return badRequest(PortfolioImportController.NO_TENANT);
    }

    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message, "message", message));
    }

    private static ResponseEntity<?> error(AiFormatException e) {
        String code = switch (e.reason()) {
            case NOT_CONFIGURED -> "aiFormat.notConfigured";
            case UNMAPPABLE -> "aiFormat.unmappable";
            case AI_FAILED -> "aiFormat.aiFailed";
            case BAD_FILE -> "aiFormat.badFile";
            case BUSY -> "aiFormat.busy";
        };
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("error", e.getMessage());
        body.put("message", e.getMessage());
        body.put("code", code);
        // The sentence's own code (WorkbookGuard's, say), for the screen to translate it.
        if (e.detailCode() != null) body.put("detailCode", e.detailCode());
        return ResponseEntity.status(e.reason().status()).body(body);
    }
}
