package com.datagami.rentaxis.api;

import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteDTO;
import com.datagami.rentaxis.api.dto.creditnote.TenantCreditNoteRequest;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.service.creditnote.TenantCreditNoteService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/**
 * A credit note to a tenant on a contract ({@link TenantCreditNoteService}). Finance
 * roles only, as every voucher is: a property manager, staff user or renter gets a 403
 * before the service is called. The posted journal ({@code SCN}) is listed and reversed
 * through the journal API like any manual voucher.
 */
@RestController
@RequestMapping("/api/v1/finance/credit-notes")
@PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN', 'ACCOUNTANT')")
public class TenantCreditNoteController {

    private final TenantCreditNoteService service;

    public TenantCreditNoteController(TenantCreditNoteService service) {
        this.service = service;
    }

    @PostMapping("/lease/{leaseId}")
    public ResponseEntity<TenantCreditNoteDTO> post(@PathVariable UUID leaseId,
                                                    @Valid @RequestBody TenantCreditNoteRequest request) {
        // A platform admin with no organisation selected: a clean 400, not a 500 (VoucherController's guard).
        if (TenantContextHolder.getTenantId() == null) {
            throw new BusinessRuleViolationException(VoucherController.NO_TENANT);
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(service.post(leaseId, request));
    }
}
