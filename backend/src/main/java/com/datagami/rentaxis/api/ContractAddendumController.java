package com.datagami.rentaxis.api;

import com.datagami.rentaxis.core.service.ContractAddendumService;
import com.datagami.rentaxis.core.service.ContractAddendumService.AddendumSettings;
import com.datagami.rentaxis.core.service.ContractAddendumService.UpdateRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * Settings › Contract addendum: the organisation's additional terms (EN + AR) and
 * its grace clause. Company Admin, or a system admin with the organisation selected.
 */
@RestController
@RequestMapping("/api/v1/settings/contract-addendum")
@RequiredArgsConstructor
public class ContractAddendumController {

    private final ContractAddendumService service;

    @GetMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<AddendumSettings> get() {
        return ResponseEntity.ok(service.get());
    }

    /** Body: {@code {"clauses": [{"en","ar"}] | null, "graceClauseEn": string | null, "graceClauseAr": string | null}}. */
    @PutMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<AddendumSettings> update(@RequestBody UpdateRequest body) {
        return ResponseEntity.ok(service.update(body));
    }

    /** Reset to the built-in text. */
    @DeleteMapping
    @PreAuthorize("hasAnyRole('SUPER_ADMIN', 'TENANT_ADMIN')")
    public ResponseEntity<AddendumSettings> reset() {
        return ResponseEntity.ok(service.reset());
    }
}
