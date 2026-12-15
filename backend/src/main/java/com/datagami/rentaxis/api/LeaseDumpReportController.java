package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportService;
import com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportService.Filter;
import com.datagami.rentaxis.core.service.report.receivables.LeaseDumpReportService.State;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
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
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * Reports › Lease Dump (the accountant's voice note of 9 Dec 2026): every contract ever created, one row each, with
 * everything the contract holds; {@code asOf} keeps the contracts made on or before a day and {@code state} narrows to
 * where each stood on it (active, expired, renewed, terminated; 14 Dec 2026). A JSON endpoint for one screen page and {@code /lease-dump.{xlsx|csv}} for the whole
 * report ({@code hide} names the columns hidden on screen, left out of the file). Read-only.
 *
 * <p>Finance roles see every building; a PROPERTY_MANAGER, who already reads contracts, sees the report narrowed to
 * their assigned buildings ({@code PropertyScope}, in the service; naming another building is a 404). Explicit
 * {@code @PreAuthorize} on every method. Organisation required ({@code OrganisationRequiredInterceptor}). A file over
 * its format's row cap is a 422.</p>
 */
@RestController
@RequestMapping("/api/v1/finance/reports")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
public class LeaseDumpReportController {

    private final LeaseDumpReportService service;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public LeaseDumpReportController(LeaseDumpReportService service, ReportLabels labels, ReportCaps caps,
                                     UserRepository users) {
        this.service = service;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    @GetMapping("/lease-dump")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ReportGridDTO leaseDump(
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) List<LeaseStatus> status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) State state,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        ReportSheet sheet = service.leaseDump(filter(propertyId, status, asOf, state, lang), callerName());
        return sheet.json(labels, page, caps.screenPageRows());
    }

    @GetMapping("/lease-dump.{format:xlsx|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> leaseDumpFile(
            @PathVariable String format,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) List<LeaseStatus> status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) State state,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        ReportSheet sheet = service.leaseDump(filter(propertyId, status, asOf, state, lang), callerName());
        ExportFormat f = ExportFormat.of(format);
        caps.requireWithin(f, sheet.totalRows());
        return ReportFiles.response(sheet.file(f, labels, caps.maxRows(f), hide == null ? List.of() : hide), f,
                sheet.filename(f));
    }

    private static Filter filter(UUID propertyId, List<LeaseStatus> status, LocalDate asOf, State state, String lang) {
        return new Filter(propertyId, status == null ? null : new HashSet<>(status), asOf, state, lang);
    }

    /** The name the title band's "Generated … by …" line prints; the report is still produced without one. */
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
