package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.noc.CreateNocRequest;
import com.datagami.rentaxis.api.dto.noc.NocDecisionRequest;
import com.datagami.rentaxis.api.dto.noc.NocEligibilityDTO;
import com.datagami.rentaxis.api.dto.noc.NocRequestDTO;
import com.datagami.rentaxis.core.service.noc.NocService;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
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

import java.util.List;
import java.util.UUID;

/**
 * No Objection Certificates: request, check, approve (issue) or reject, each step by a
 * different person, each behind the balance gate. The role gates here say who may call;
 * {@code NocService} holds the maker-checker rule and, for a property manager, the
 * buildings they are assigned.
 */
@RestController
@RequestMapping("/api/v1")
public class NocController {

    private final NocService service;

    public NocController(NocService service) {
        this.service = service;
    }

    /** Read-only: may this contract have its NOC today, and if not, why (with amounts). */
    @GetMapping("/leases/{leaseId}/noc/eligibility")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public NocEligibilityDTO eligibility(@PathVariable UUID leaseId) {
        return service.eligibility(leaseId);
    }

    @GetMapping("/leases/{leaseId}/noc")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public List<NocRequestDTO> forLease(@PathVariable UUID leaseId) {
        return service.forLease(leaseId);
    }

    @PostMapping("/leases/{leaseId}/noc")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public NocRequestDTO request(@PathVariable UUID leaseId, @Valid @RequestBody(required = false) CreateNocRequest body) {
        return service.request(leaseId, body);
    }

    @GetMapping("/noc-requests")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public Page<NocRequestDTO> list(@RequestParam(required = false) NocStatus status,
                                    @RequestParam(required = false) UUID propertyId,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "25") int size) {
        return service.search(status, propertyId, page, size);
    }

    @GetMapping("/noc-requests/{id}")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public NocRequestDTO get(@PathVariable UUID id) {
        return service.get(id);
    }

    @PostMapping("/noc-requests/{id}/check")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public NocRequestDTO check(@PathVariable UUID id, @Valid @RequestBody(required = false) NocDecisionRequest body) {
        return service.check(id, body == null ? null : body.note());
    }

    @PostMapping("/noc-requests/{id}/approve")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public NocRequestDTO approve(@PathVariable UUID id) {
        return service.approve(id);
    }

    /** A checker rejects a REQUESTED request, an approver a CHECKED one (the service tells them apart). */
    @PostMapping("/noc-requests/{id}/reject")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
    public NocRequestDTO reject(@PathVariable UUID id, @Valid @RequestBody NocDecisionRequest body) {
        return service.reject(id, body == null ? null : body.note());
    }

    /** Withdraw an issued NOC: the organisation's admins, with a reason. The number stays used. */
    @PostMapping("/noc-requests/{id}/revoke")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public NocRequestDTO revoke(@PathVariable UUID id, @Valid @RequestBody NocDecisionRequest body) {
        return service.revoke(id, body == null ? null : body.note());
    }

    @GetMapping("/noc-requests/{id}/certificate")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> certificate(@PathVariable UUID id) {
        NocService.Certificate c = service.certificate(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + c.fileName() + "\"")
                .body(c.pdf());
    }

    /** The move-out letter to the building's security team: staff only, never the renter portal. */
    @GetMapping("/noc-requests/{id}/security-letter")
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT', 'PROPERTY_MANAGER')")
    public ResponseEntity<byte[]> securityLetter(@PathVariable UUID id) {
        NocService.Certificate c = service.securityLetter(id);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + c.fileName() + "\"")
                .body(c.pdf());
    }
}
