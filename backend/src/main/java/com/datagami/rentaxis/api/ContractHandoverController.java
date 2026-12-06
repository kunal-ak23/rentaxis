package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.lease.handover.ContractHandoverView;
import com.datagami.rentaxis.api.dto.lease.handover.HandoverMoveRequest;
import com.datagami.rentaxis.api.dto.lease.handover.HandoverRow;
import com.datagami.rentaxis.core.service.lease.ContractHandoverService;
import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * Leasing-to-accounts handover of a posted contract's paper file (client meeting 2026-11-27,
 * item B1). Staff only: a renter never reaches it.
 *
 * <p>The role on each move is the team that holds the file at that stage. Leasing (a property
 * manager for their own buildings, a tenant admin, a super admin) submits the file to
 * accounts; accounts (an accountant, a tenant admin, a super admin) verify it, mark its cheques
 * sent to the bank, file it, and can return it one stage with a note. Object-level checks
 * (organisation, property scope, posted, order) are {@link ContractHandoverService}'s.</p>
 */
@RestController
@RequestMapping("/api/v1")
public class ContractHandoverController {

    private static final String STAFF = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER','ACCOUNTANT')";
    private static final String LEASING = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')";
    private static final String ACCOUNTS = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')";

    private final ContractHandoverService service;

    public ContractHandoverController(ContractHandoverService service) {
        this.service = service;
    }

    /** Posted contracts by where their file is; {@code stage} absent = every stage. Oldest posting first. */
    @GetMapping("/contract-handovers")
    @PreAuthorize(STAFF)
    public Page<HandoverRow> list(@RequestParam(required = false) HandoverStage stage,
                                  @RequestParam(required = false) UUID propertyId,
                                  @RequestParam(required = false) String q,
                                  @RequestParam(defaultValue = "0") int page,
                                  @RequestParam(defaultValue = "25") int size) {
        return service.list(stage, propertyId, q, page, size);
    }

    @GetMapping("/leases/{leaseId}/handover")
    @PreAuthorize(STAFF)
    public ContractHandoverView get(@PathVariable UUID leaseId) {
        return service.view(leaseId);
    }

    @PostMapping("/leases/{leaseId}/handover/submit")
    @PreAuthorize(LEASING)
    public ContractHandoverView submit(@PathVariable UUID leaseId, @Valid @RequestBody HandoverMoveRequest request) {
        return service.advance(leaseId, HandoverStage.SUBMITTED_TO_ACCOUNTS, request);
    }

    @PostMapping("/leases/{leaseId}/handover/verify")
    @PreAuthorize(ACCOUNTS)
    public ContractHandoverView verify(@PathVariable UUID leaseId, @Valid @RequestBody HandoverMoveRequest request) {
        return service.advance(leaseId, HandoverStage.VERIFIED_BY_ACCOUNTS, request);
    }

    @PostMapping("/leases/{leaseId}/handover/cheques-sent")
    @PreAuthorize(ACCOUNTS)
    public ContractHandoverView chequesSent(@PathVariable UUID leaseId, @Valid @RequestBody HandoverMoveRequest request) {
        return service.advance(leaseId, HandoverStage.CHEQUES_SENT_TO_BANK, request);
    }

    @PostMapping("/leases/{leaseId}/handover/file")
    @PreAuthorize(ACCOUNTS)
    public ContractHandoverView file(@PathVariable UUID leaseId, @Valid @RequestBody HandoverMoveRequest request) {
        return service.advance(leaseId, HandoverStage.FILED, request);
    }

    /** Back one stage, with the reason in {@code note} (required). */
    @PostMapping("/leases/{leaseId}/handover/return")
    @PreAuthorize(ACCOUNTS)
    public ContractHandoverView returnFile(@PathVariable UUID leaseId, @Valid @RequestBody HandoverMoveRequest request) {
        return service.returnFile(leaseId, request);
    }
}
