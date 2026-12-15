package com.datagami.rentaxis.core.service.cheque;

import com.datagami.rentaxis.api.dto.cheque.LastBankDetailsDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

/**
 * Client ask (14 Dec 2026): when a renter's next contract or charge takes cheques,
 * offer the bank, routing number and account number they last paid from. About one
 * renter in ten pays some cheques from another account, so the details are offered,
 * and every row stays editable.
 *
 * <p>Read inside a read-only transaction, so the tenant filter is on; the query also
 * names the tenant. A cheque on a lease the caller may not read (a property manager's
 * other buildings) is skipped rather than shown.</p>
 */
@Service
@Transactional(readOnly = true)
public class RenterBankDetailsService {

    /** How far back to look past rows the caller may not read. */
    private static final int LOOKBACK = 20;

    private final ChequeRepository chequeRepository;
    private final LeaseRepository leaseRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;

    public RenterBankDetailsService(ChequeRepository chequeRepository, LeaseRepository leaseRepository,
                                    LeaseAccessPolicy leaseAccessPolicy) {
        this.chequeRepository = chequeRepository;
        this.leaseRepository = leaseRepository;
        this.leaseAccessPolicy = leaseAccessPolicy;
    }

    /** The details on the renter's newest cheque that carries them, for the renter of this lease. */
    public Optional<LastBankDetailsDTO> lastForLease(UUID leaseId) {
        UUID tenantId = TenantContextHolder.getTenantId();
        Lease lease = leaseRepository.findByIdScopedToTenant(leaseId)
                .orElseThrow(() -> new NotFoundException("Lease not found"));
        if (tenantId != null && !tenantId.equals(lease.getTenantId())) {
            throw new NotFoundException("Lease not found");
        }
        leaseAccessPolicy.requireReadable(lease);
        if (lease.getRenter() == null) return Optional.empty();
        return chequeRepository.findRecentWithMicr(lease.getTenantId(), lease.getRenter().getId(),
                        PageRequest.of(0, LOOKBACK)).stream()
                .filter(c -> c.getLease() != null && leaseAccessPolicy.canRead(c.getLease()))
                .findFirst()
                .map(RenterBankDetailsService::toDto);
    }

    private static LastBankDetailsDTO toDto(Cheque c) {
        return new LastBankDetailsDTO(c.getPayeeBank(), c.getRoutingNumber(), c.getDraweeAccountNo(), c.getChequeDate());
    }
}
