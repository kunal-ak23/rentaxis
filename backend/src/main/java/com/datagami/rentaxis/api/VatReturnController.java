package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.vat.VatReturnDTO;
import com.datagami.rentaxis.core.service.vat.VatReturnExport;
import com.datagami.rentaxis.core.service.vat.VatReturnService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * #55: the quarterly VAT return, or the same boxes over any date range. Tenant-wide, so finance roles only; marking a
 * period filed (and re-opening one) is for an organisation admin.
 */
@RestController
@RequestMapping("/api/v1/finance/vat-returns")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
public class VatReturnController {

    private static final MediaType CSV = MediaType.parseMediaType("text/csv; charset=UTF-8");

    private final VatReturnService service;

    public VatReturnController(VatReturnService service) {
        this.service = service;
    }

    /**
     * {@code outputDifferenceReason} and {@code acknowledgedDifference}: S16-04 / R1 P2-1, required
     * only to file a return whose output check fails — the reason, and the difference the filer saw.
     */
    public record FileRequest(LocalDate periodStart, String filingReference, String outputDifferenceReason,
                              @com.datagami.rentaxis.api.validation.Money(allowNegative = true) java.math.BigDecimal acknowledgedDifference) { }

    public record ReopenRequest(String reason) { }

    /**
     * The return for a VAT period ({@code periodStart}) or for any {@code from}–{@code to}
     * (both days included; a range that is exactly a period is that period, filing state
     * and all). The exports and the drill-down take the same parameters, so they cover the
     * same days.
     */
    @GetMapping
    public VatReturnDTO get(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return read(periodStart, from, to);
    }

    private VatReturnDTO read(LocalDate periodStart, LocalDate from, LocalDate to) {
        if (from != null || to != null) return service.get(from, to);
        return service.get(periodStart);
    }

    /** {@code vat-return-<from>[_<to>]}: a period keeps its old name, a free range names both ends. */
    private static String fileBase(VatReturnDTO r) {
        return "vat-return-" + r.periodStart() + (VatReturnService.RANGE.equals(r.status()) ? "_" + r.periodEnd() : "");
    }

    @GetMapping("/filings")
    public List<VatReturnDTO.Filing> filings() {
        return service.filings();
    }

    @GetMapping("/documents")
    public List<VatReturnDTO.Document> documents(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam String box) {
        if (from != null || to != null) return service.documents(from, to, box);
        return service.documents(periodStart, box);
    }

    @PostMapping("/file")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public VatReturnDTO file(@jakarta.validation.Valid @RequestBody FileRequest r) {
        return service.file(r.periodStart(), r.filingReference(), r.outputDifferenceReason(), r.acknowledgedDifference());
    }

    @PostMapping("/{id}/reopen")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public VatReturnDTO reopen(@PathVariable UUID id, @RequestBody ReopenRequest r) {
        return service.reopen(id, r == null ? null : r.reason());
    }

    @GetMapping("/return.pdf")
    public ResponseEntity<byte[]> pdf(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                      @RequestParam(defaultValue = "en") String lang) {
        VatReturnDTO r = read(periodStart, from, to);
        return file(VatReturnExport.pdf(r, lang), MediaType.APPLICATION_PDF,
                fileBase(r) + "-" + ("ar".equals(lang) ? "ar" : "en") + ".pdf");
    }

    @GetMapping("/return.csv")
    public ResponseEntity<byte[]> csv(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                      @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                      @RequestParam(defaultValue = "en") String lang) {
        VatReturnDTO r = read(periodStart, from, to);
        return file(VatReturnExport.csv(r, lang), CSV, fileBase(r) + ".csv");
    }

    private static ResponseEntity<byte[]> file(byte[] body, MediaType type, String name) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .contentType(type).body(body);
    }
}
