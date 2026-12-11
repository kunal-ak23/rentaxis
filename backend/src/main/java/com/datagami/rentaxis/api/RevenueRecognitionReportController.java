package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionReportService;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionReportService.Filter;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionReportService.TieOut;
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
 * Accounting › General Ledger › Revenue recognition reconciliation: per contract, the rent recognised before, in and
 * to the end of a period and what is still deferred, against the per-day rule, with the two tie-outs to the general
 * ledger ({@code groupBy=building}: a band, Sub Total and tie-outs per building). A JSON endpoint for one screen
 * page, one for the tie-outs (whole book and per building), and {@code /revenue-recognition.{format}} for
 * the xlsx, pdf and csv files ({@code hide} names the columns hidden on screen, left out of the file). Read-only.
 *
 * <p>Finance roles only, as the AR reports of #508, with an explicit {@code @PreAuthorize} on every method: a
 * property manager is refused. Organisation required ({@code OrganisationRequiredInterceptor}). A file over its
 * format's row cap is a 422.</p>
 */
@RestController
@RequestMapping("/api/v1/finance/reports")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
public class RevenueRecognitionReportController {

    private final RevenueRecognitionReportService service;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public RevenueRecognitionReportController(RevenueRecognitionReportService service, ReportLabels labels,
                                              ReportCaps caps, UserRepository users) {
        this.service = service;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    @GetMapping("/revenue-recognition")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO report(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String groupBy,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        ReportSheet sheet = service.sheet(new Filter(from, to, propertyId, search, lang, groupBy), callerName());
        return sheet.json(labels, page, caps.screenPageRows());
    }

    @GetMapping("/revenue-recognition/tie-out")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public TieOut tieOut(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "en") String lang) {
        return service.tieOut(new Filter(from, to, propertyId, search, lang));
    }

    @GetMapping("/revenue-recognition.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> file(
            @PathVariable String format,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String groupBy,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        ExportFormat f = ExportFormat.of(format);
        ReportSheet sheet = service.sheet(new Filter(from, to, propertyId, search, lang, groupBy), callerName());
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
