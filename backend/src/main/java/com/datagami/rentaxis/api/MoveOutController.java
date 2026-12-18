package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseDTO;
import com.datagami.rentaxis.api.dto.moveout.MoveOutCaseRequest;
import com.datagami.rentaxis.api.dto.moveout.MoveOutSettingsDTO;
import com.datagami.rentaxis.api.dto.noc.NocDecisionRequest;
import com.datagami.rentaxis.core.service.MoveOutLedgerPdfService;
import com.datagami.rentaxis.core.service.RentReceiptService;
import com.datagami.rentaxis.core.service.moveout.MoveOutCaseService;
import com.datagami.rentaxis.core.service.moveout.MoveOutSettingsService;
import com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Move-out cases (the client's vacating SOP): the requester records the notice and the
 * penalty, accounts approve it onto the settlement. The role gates say who may call;
 * {@code MoveOutCaseService} holds the requester-is-not-the-approver rule and, for a
 * property manager, the buildings they are assigned.
 */
@RestController
@RequestMapping("/api/v1")
public class MoveOutController {

    private final MoveOutCaseService cases;
    private final MoveOutSettingsService settings;
    private final MoveOutLedgerPdfService ledger;

    public MoveOutController(MoveOutCaseService cases, MoveOutSettingsService settings, MoveOutLedgerPdfService ledger) {
        this.cases = cases;
        this.settings = settings;
        this.ledger = ledger;
    }

    /** The contract's case, or 204 when it never had one. */
    @GetMapping("/leases/{leaseId}/move-out-case")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<MoveOutCaseDTO> current(@PathVariable UUID leaseId) {
        MoveOutCaseDTO c = cases.current(leaseId);
        return c == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(c);
    }

    /** The figures these answers would give, with nothing saved. */
    @PostMapping("/leases/{leaseId}/move-out-case/preview")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO preview(@PathVariable UUID leaseId, @Valid @RequestBody MoveOutCaseRequest body) {
        return cases.preview(leaseId, body);
    }

    @PostMapping("/leases/{leaseId}/move-out-case")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO create(@PathVariable UUID leaseId, @Valid @RequestBody MoveOutCaseRequest body) {
        return cases.create(leaseId, body);
    }

    /** The accounts' intake list; {@code status} repeats (default: every live case). */
    @GetMapping("/move-out-cases")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public List<MoveOutCaseDTO> list(@RequestParam(required = false) Set<MoveOutCaseStatus> status) {
        return cases.list(status);
    }

    @GetMapping("/move-out-cases/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO get(@PathVariable UUID id) {
        return cases.get(id);
    }

    @PutMapping("/move-out-cases/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO update(@PathVariable UUID id, @Valid @RequestBody MoveOutCaseRequest body) {
        return cases.update(id, body);
    }

    @PostMapping("/move-out-cases/{id}/submit")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO submit(@PathVariable UUID id) {
        return cases.submit(id);
    }

    @PostMapping("/move-out-cases/{id}/approve")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public MoveOutCaseDTO approve(@PathVariable UUID id) {
        return cases.approve(id);
    }

    @PostMapping("/move-out-cases/{id}/reject")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public MoveOutCaseDTO reject(@PathVariable UUID id, @Valid @RequestBody NocDecisionRequest body) {
        return cases.reject(id, body == null ? null : body.note());
    }

    @PostMapping("/move-out-cases/{id}/reopen")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public MoveOutCaseDTO reopen(@PathVariable UUID id) {
        return cases.reopen(id);
    }

    @PostMapping("/move-out-cases/{id}/cancel")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO cancel(@PathVariable UUID id, @Valid @RequestBody NocDecisionRequest body) {
        return cases.cancel(id, body == null ? null : body.note());
    }

    /** A clearance document; download and delete go through the lease attachment endpoints. */
    @PostMapping("/move-out-cases/{id}/documents")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutCaseDTO upload(@PathVariable UUID id, @RequestParam("kind") ClearanceDocumentKind kind,
                                 @RequestParam(value = "name", required = false) String name,
                                 @RequestParam("file") MultipartFile file) throws IOException {
        return cases.uploadDocument(id, kind, name, file);
    }

    /** The tenant move-out ledger (EN + AR) as a PDF. */
    @GetMapping("/move-out-cases/{id}/ledger.pdf")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> ledger(@PathVariable UUID id) {
        RentReceiptService.Receipt r = ledger.pdf(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + r.fileName() + "\"")
                .body(r.pdf());
    }

    /** Settings › Move-out: read by every staff role (the case screen shows the rules). */
    @GetMapping("/settings/move-out")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public MoveOutSettingsDTO getSettings() {
        return settings.get();
    }

    /** Settings › Move-out: the organisation's admins only. */
    @PutMapping("/settings/move-out")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public MoveOutSettingsDTO updateSettings(@RequestBody MoveOutSettingsDTO body) {
        return settings.update(body);
    }
}
