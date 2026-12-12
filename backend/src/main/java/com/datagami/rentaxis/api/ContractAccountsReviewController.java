package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.LeaseDTO;
import com.datagami.rentaxis.api.dto.lease.PostLeaseDryRunResponse;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.lease.ContractAccountsReviewService;
import com.datagami.rentaxis.core.service.lease.ContractAccountsReviewService.AccountsReviewView;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Accounts approval of a contract before it posts (client answer #2). Leasing (a property
 * manager for their own buildings, a tenant admin, a super admin) submits an unposted contract
 * to accounts; accounts (an accountant, a tenant admin, a super admin) return it with a reason,
 * or approve it with the Post button ({@code POST /leases/{id}/post}, which is the approval).
 * Object-level checks (organisation, property scope, state) are the service's.
 */
@RestController
@RequestMapping("/api/v1/leases")
public class ContractAccountsReviewController {

    private static final String STAFF = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER','ACCOUNTANT')";
    private static final String LEASING = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','PROPERTY_MANAGER')";
    private static final String ACCOUNTS = "hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT')";

    private final ContractAccountsReviewService service;

    public ContractAccountsReviewController(ContractAccountsReviewService service) {
        this.service = service;
    }

    /** Body of a submit: the lease version the screen loaded (optional). */
    public record SubmitRequest(Long version) {}

    /** Body of a return: the reason (required) and the lease version the screen loaded (optional). */
    public record ReturnRequest(String reason, Long version) {}

    /** "Waiting for accounts": unposted contracts leasing submitted, oldest submission first. */
    @GetMapping("/accounts-queue")
    @PreAuthorize(STAFF)
    public ResponseEntity<Page<LeaseDTO>> queue(@RequestParam(required = false) UUID propertyId,
                                                @RequestParam(required = false) UUID buildingId,
                                                @RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(service.queue(propertyId, buildingId, page, size));
    }

    @GetMapping("/{id}/accounts-review")
    @PreAuthorize(STAFF)
    public ResponseEntity<AccountsReviewView> view(@PathVariable UUID id) {
        return ResponseEntity.ok(service.view(id));
    }

    /**
     * Submit to accounts. {@code dryRun=true} answers what the submit would be refused on (the
     * Post dialog's validation) and writes nothing.
     */
    @PostMapping("/{id}/accounts/submit")
    @PreAuthorize(LEASING)
    public ResponseEntity<Object> submit(@PathVariable UUID id,
                                         @RequestParam(name = "dryRun", defaultValue = "false") boolean dryRun,
                                         @RequestBody(required = false) SubmitRequest body,
                                         @RequestHeader(value = "If-Match", required = false) String ifMatch) {
        if (dryRun) {
            PostLeaseDryRunResponse dry = service.submitDryRun(id);
            return ResponseEntity.ok(dry);
        }
        Long expected = body != null && body.version() != null ? body.version() : LeaseService.versionFromIfMatch(ifMatch);
        return ResponseEntity.ok(service.submit(id, expected));
    }

    @PostMapping("/{id}/accounts/return")
    @PreAuthorize(ACCOUNTS)
    public ResponseEntity<AccountsReviewView> returnToLeasing(@PathVariable UUID id,
                                                              @RequestBody(required = false) ReturnRequest body) {
        return ResponseEntity.ok(service.returnToLeasing(id, body == null ? null : body.reason(),
                body == null ? null : body.version()));
    }
}
