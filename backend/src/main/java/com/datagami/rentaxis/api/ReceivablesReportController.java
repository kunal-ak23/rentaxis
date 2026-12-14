package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFiles;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.payables.SupplierLedgerReportService;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.AgeingOptions;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.AgeingView;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.ArFilter;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesReportService.BounceFilter;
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
 * Accounting › Accounts Receivable and Accounts Payable reports (the client accountant's list of 5 Dec 2026): Tenant
 * Outstanding, AR Ageing, Unit-wise Receivables, Cheque Bounce, Advance Paid and the Supplier Ledger. Each has a JSON endpoint for one
 * screen page and one {@code /<key>.{format}} handler for its xlsx, pdf and csv files ({@code hide} names the columns
 * hidden on screen, left out of the file). Read-only. The AR Ageing defaults to the client's year-end ageing (10 Dec
 * 2026): by invoice day, 30-day buckets up to a year, one row per tenant; {@code basis=DUE&buckets=STANDARD&view=CONTRACT}
 * is #508's report.
 *
 * <p>Finance roles only, as the other finance registers, with an explicit {@code @PreAuthorize} on every method.
 * Organisation required ({@code OrganisationRequiredInterceptor}). A file over its format's row cap is a 422.</p>
 */
@RestController
@RequestMapping("/api/v1/finance/reports")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
public class ReceivablesReportController {

    private final ReceivablesReportService service;
    private final SupplierLedgerReportService supplierLedger;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final UserRepository users;

    public ReceivablesReportController(ReceivablesReportService service, SupplierLedgerReportService supplierLedger,
                                       ReportLabels labels, ReportCaps caps, UserRepository users) {
        this.service = service;
        this.supplierLedger = supplierLedger;
        this.labels = labels;
        this.caps = caps;
        this.users = users;
    }

    // ------------------------------------------------------------------ Tenant Outstanding

    @GetMapping("/tenant-outstanding")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO tenantOutstanding(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "false") boolean onlyWithBalance,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(service.tenantOutstanding(new ArFilter(asOf, propertyId, onlyWithBalance, lang), callerName()), page);
    }

    @GetMapping("/tenant-outstanding.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> tenantOutstandingFile(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "false") boolean onlyWithBalance,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, service.tenantOutstanding(new ArFilter(asOf, propertyId, onlyWithBalance, lang), callerName()), hide);
    }

    // ------------------------------------------------------------------ AR Ageing

    @GetMapping("/ar-ageing")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO arAgeing(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "INVOICE") ReceivableAgeing.Basis basis,
            @RequestParam(defaultValue = "MONTHLY") ReceivableAgeing.Buckets buckets,
            @RequestParam(defaultValue = "TENANT") AgeingView view,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(service.ageing(new ArFilter(asOf, propertyId, true, lang), new AgeingOptions(basis, buckets, view),
                callerName()), page);
    }

    @GetMapping("/ar-ageing.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> arAgeingFile(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "INVOICE") ReceivableAgeing.Basis basis,
            @RequestParam(defaultValue = "MONTHLY") ReceivableAgeing.Buckets buckets,
            @RequestParam(defaultValue = "TENANT") AgeingView view,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, service.ageing(new ArFilter(asOf, propertyId, true, lang),
                new AgeingOptions(basis, buckets, view), callerName()), hide);
    }

    // ------------------------------------------------------------------ Unit-wise Receivables

    @GetMapping("/unit-receivables")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO unitReceivables(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(service.unitReceivables(new ArFilter(asOf, propertyId, true, lang), callerName()), page);
    }

    @GetMapping("/unit-receivables.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> unitReceivablesFile(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, service.unitReceivables(new ArFilter(asOf, propertyId, true, lang), callerName()), hide);
    }

    // ------------------------------------------------------------------ Cheque Bounce

    @GetMapping("/cheque-bounces")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO chequeBounces(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(service.chequeBounces(new BounceFilter(from, to, propertyId, lang), callerName()), page);
    }

    @GetMapping("/cheque-bounces.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> chequeBouncesFile(
            @PathVariable String format,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) UUID propertyId,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, service.chequeBounces(new BounceFilter(from, to, propertyId, lang), callerName()), hide);
    }

    // ------------------------------------------------------------------ Advance Paid

    @GetMapping("/advances-paid")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO advancesPaid(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(service.advancesPaid(asOf, lang, callerName()), page);
    }

    @GetMapping("/advances-paid.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> advancesPaidFile(
            @PathVariable String format,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOf,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, service.advancesPaid(asOf, lang, callerName()), hide);
    }

    // ------------------------------------------------------------------ Supplier Ledger

    /** One supplier's payable ledger over a period: brought forward, every entry, running and closing balance. */
    @GetMapping("/supplier-ledger")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ReportGridDTO supplierLedger(
            @RequestParam UUID vendorId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "en") String lang) {
        return json(supplierLedger.ledger(vendorId, from, to, lang, callerName()), page);
    }

    @GetMapping("/supplier-ledger.{format:xlsx|pdf|csv}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public ResponseEntity<byte[]> supplierLedgerFile(
            @PathVariable String format,
            @RequestParam UUID vendorId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<String> hide,
            @RequestParam(defaultValue = "en") String lang) {
        return file(format, supplierLedger.ledger(vendorId, from, to, lang, callerName(), ExportFormat.of(format)), hide);
    }

    // ------------------------------------------------------------------

    private ReportGridDTO json(ReportSheet sheet, int page) {
        return sheet.json(labels, page, caps.screenPageRows());
    }

    private ResponseEntity<byte[]> file(String format, ReportSheet sheet, List<String> hide) {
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
