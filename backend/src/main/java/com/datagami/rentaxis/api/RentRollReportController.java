package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.RentRollReportService;
import com.datagami.rentaxis.core.service.report.receivables.RentRollReportService.Filter;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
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

/**
 * Reports › Rent Roll (the client accountant, 14 Dec 2026): on one day, one row per occupied unit with its tenant,
 * contract, rent, deposit held and the day the tenant moved in. A JSON endpoint for one screen page and
 * {@code /rent-roll.{xlsx|pdf|csv}} for the whole report ({@code hide} names the columns hidden on screen, left out of
 * the file). Read-only.
 *
 * <p>The lease readers, as the Lease Dump: finance roles see every building; a PROPERTY_MANAGER sees their assigned
 * buildings ({@code PropertyScope}, in the service; naming another building or one of its towers is a 404). Explicit
 * {@code @PreAuthorize} on every method. A file over its format's row cap is a 422.</p>
 */
@RestController
@RequestMapping("/api/v1/finance/reports")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
public class RentRollReportController {

    private final RentRollReportService service;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public RentRollReportController(RentRollReportService service, ReportLabels labels, ReportCaps caps,
                                    UserRepository users) {
        this.service = service;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    @GetMapping("/rent-roll")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ReportGridDTO rentRoll(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) UUID buildingId,
            @RequestParam(defaultValue = "false") boolean includeVacant,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        ReportSheet sheet = service.rentRoll(new Filter(asOf, propertyId, buildingId, includeVacant, lang), callerName());
        return sheet.json(labels, page, caps.screenPageRows());
    }

    @GetMapping("/rent-roll.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> rentRollFile(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) UUID buildingId,
            @RequestParam(defaultValue = "false") boolean includeVacant,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        ReportSheet sheet = service.rentRoll(new Filter(asOf, propertyId, buildingId, includeVacant, lang), callerName());
        ExportFormat f = ExportFormat.of(format);
        caps.requireWithin(f, sheet.totalRows());
        return ReportFiles.response(sheet.file(f, labels, caps.maxRows(f), hide == null ? List.of() : hide), f,
                sheet.filename(f));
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
