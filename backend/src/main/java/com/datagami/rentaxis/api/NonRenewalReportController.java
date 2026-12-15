package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.NonRenewalReportService;
import com.datagami.rentaxis.core.service.report.receivables.NonRenewalReportService.Filter;
import com.datagami.rentaxis.domain.repository.UserRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

/**
 * Reports › Non-renewal (the client, 15 Dec 2026): the contracts that will not be renewed, building-wise and
 * month-wise, over a range of months ({@code from}/{@code to} as {@code YYYY-MM}; default this month and the five
 * after it). A JSON endpoint for the screen (the whole report) and {@code /non-renewal.{xlsx|pdf|csv}} for the file
 * ({@code hide} names the columns hidden on screen, left out of the file). Read-only.
 *
 * <p>The Rent Roll's roles and scope: finance roles see every building; a PROPERTY_MANAGER their assigned buildings
 * ({@code PropertyScope}, in the service; naming another building or one of its towers is a 404). Explicit
 * {@code @PreAuthorize} on every method. A file over its format's row cap is a 422.</p>
 */
@RestController
@RequestMapping("/api/v1/finance/reports")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
public class NonRenewalReportController {

    private final NonRenewalReportService service;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public NonRenewalReportController(NonRenewalReportService service, ReportLabels labels, ReportCaps caps,
                                      UserRepository users) {
        this.service = service;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    @GetMapping("/non-renewal")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ReportGridDTO nonRenewal(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) UUID buildingId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return service.nonRenewal(new Filter(month(from), month(to), propertyId, buildingId, lang), callerName())
                .json(labels);
    }

    @GetMapping("/non-renewal.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> nonRenewalFile(
            @PathVariable String format,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) UUID buildingId,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        NonRenewalReportService.Sheet sheet = service.nonRenewal(
                new Filter(month(from), month(to), propertyId, buildingId, lang), callerName());
        ExportFormat f = ExportFormat.of(format);
        caps.requireWithin(f, sheet.totalRows());
        return ReportFiles.response(sheet.file(f, labels, caps.maxRows(f), hide == null ? List.of() : hide), f,
                sheet.filename(f));
    }

    /** {@code YYYY-MM} (a full date is read as its month), or null when the caller says nothing. */
    static YearMonth month(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        try {
            return YearMonth.parse(v.length() > 7 ? v.substring(0, 7) : v);
        } catch (DateTimeParseException e) {
            throw new BusinessRuleViolationException("A month must be in YYYY-MM form, not '" + value + "'");
        }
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
