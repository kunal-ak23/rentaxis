package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.ledger.AccountLedgerDTO;
import com.datagami.rentaxis.api.dto.ledger.TrialBalanceRowDTO;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService;
import com.datagami.rentaxis.core.service.ledger.LedgerQueryService.LedgerFilter;
import com.datagami.rentaxis.core.service.report.generalledger.GeneralLedgerGrid;
import com.datagami.rentaxis.core.service.report.generalledger.GeneralLedgerReportService;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.domain.repository.UserRepository;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import com.datagami.rentaxis.core.service.report.generalledger.GeneralLedgerDumpService;
import com.datagami.rentaxis.core.util.AttachmentNames;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import java.io.IOException;
import java.nio.file.Files;

/** Read-only ledger reporting (spec §6). The write side is PostingService alone. */
@RestController
@RequestMapping("/api/v1/finance")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
public class LedgerController {

    private final LedgerQueryService service;
    private final GeneralLedgerReportService generalLedgerReport;
    private final GeneralLedgerDumpService generalLedgerDump;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public LedgerController(LedgerQueryService service, GeneralLedgerReportService generalLedgerReport,
                            GeneralLedgerDumpService generalLedgerDump,
                            ReportLabels labels, ReportCaps caps, UserRepository users) {
        this.service = service;
        this.generalLedgerReport = generalLedgerReport;
        this.generalLedgerDump = generalLedgerDump;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    /**
     * The General Ledger. {@code propertyIds} takes several properties at once (client feedback of 27 Nov);
     * {@code propertyId} is the one-property form older links send, and the two are merged.
     * {@code hideReversed} leaves out both legs of every reversal inside the period.
     */
    @GetMapping("/ledger")
    public ResponseEntity<List<AccountLedgerDTO>> generalLedger(
            @RequestParam(required = false) List<UUID> accountIds,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId, @RequestParam(required = false) List<UUID> propertyIds,
            @RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) UUID leaseId, @RequestParam(required = false) UUID renterId,
            @RequestParam(defaultValue = "false") boolean effectiveProperty,
            @RequestParam(defaultValue = "false") boolean hideReversed) {
        return ResponseEntity.ok(service.generalLedger(accountIds,
                new LedgerFilter(from, to, propertyId, unitId, leaseId, renterId, effectiveProperty, propertyIds, hideReversed)));
    }

    /**
     * The General Ledger as an xlsx, pdf (English or Arabic) or csv file, for the same filter as {@code /ledger};
     * {@code hide} names the columns hidden on screen, which the file leaves out.
     */
    @GetMapping("/ledger.{format:xlsx|pdf|csv}")
    public ResponseEntity<byte[]> generalLedgerFile(
            @PathVariable String format,
            @RequestParam(required = false) List<UUID> accountIds,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId, @RequestParam(required = false) List<UUID> propertyIds,
            @RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) UUID leaseId, @RequestParam(required = false) UUID renterId,
            @RequestParam(defaultValue = "false") boolean effectiveProperty,
            @RequestParam(defaultValue = "false") boolean hideReversed,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        ExportFormat f = ExportFormat.of(format);
        GeneralLedgerReportService.Result r = generalLedgerReport.export(accountIds,
                new LedgerFilter(from, to, propertyId, unitId, leaseId, renterId, effectiveProperty, propertyIds, hideReversed),
                f, lang, callerName());
        return ReportFiles.response(GeneralLedgerGrid.file(r, f, labels, caps.maxRows(f), hide == null ? List.of() : hide),
                f, GeneralLedgerGrid.filename(r, f));
    }

    /**
     * "Export all accounts": every journal line from {@code from} to {@code to} (on
     * {@code propertyIds}, else every property) as CSV or xlsx with no row cap
     * ({@code GeneralLedgerDumpService}). The whole file is built in a temp file first and
     * sent with its Content-Length, so a failure is an ordinary error status and never a
     * 200 with a short file. The temp file is deleted once sent.
     */
    @GetMapping("/ledger/all.{format:xlsx|csv}")
    public void generalLedgerDump(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<UUID> propertyIds,
            @RequestParam(defaultValue = "en") String lang,
            HttpServletResponse response) throws IOException {
        ExportFormat f = ExportFormat.of(format);
        GeneralLedgerDumpService.Plan plan =
                generalLedgerDump.plan(from, to, propertyIds, lang);
        GeneralLedgerDumpService.Built built = generalLedgerDump.build(plan, f);
        try {
            response.setContentType(f.mediaType().toString());
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, AttachmentNames.attachment(plan.filename(f)));
            response.setContentLengthLong(built.size());
            Files.copy(built.file(), response.getOutputStream());
        } finally {
            Files.deleteIfExists(built.file());
        }
    }

    @GetMapping("/ledger/account/{accountId}")
    public ResponseEntity<AccountLedgerDTO> accountLedger(@PathVariable UUID accountId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId, @RequestParam(required = false) UUID unitId,
            @RequestParam(required = false) UUID leaseId, @RequestParam(required = false) UUID renterId) {
        return ResponseEntity.ok(service.accountLedger(accountId, new LedgerFilter(from, to, propertyId, unitId, leaseId, renterId)));
    }

    @GetMapping("/ledger/renter/{renterId}")
    public ResponseEntity<List<AccountLedgerDTO>> renterLedger(@PathVariable UUID renterId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(service.renterLedger(renterId, from, to));
    }

    @GetMapping("/ledger/vendor/{vendorId}")
    public ResponseEntity<AccountLedgerDTO> vendorLedger(@PathVariable UUID vendorId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(service.vendorLedger(vendorId, from, to));
    }

    @GetMapping("/trial-balance")
    public ResponseEntity<List<TrialBalanceRowDTO>> trialBalance(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            // Spec 2026-09-24 §3: the pre-closing TB the accountant reviews — the
            // year-end closing entry dated on the as-of date is left out.
            @RequestParam(defaultValue = "false") boolean excludeClosing) {
        return ResponseEntity.ok(service.trialBalance(asOf, propertyId, excludeClosing));
    }

    /** The name the file's "Generated … by …" line prints (as the register reports); the file is still produced without one. */
    private String callerName() {
        try {
            return users.findById(CallerIdentity.callerId())
                    .map(u -> u.getName() != null && !u.getName().isBlank() ? u.getName() : u.getEmail())
                    .orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
