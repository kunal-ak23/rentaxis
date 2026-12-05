package com.datagami.rentaxis.api.dto.noc;

import com.datagami.rentaxis.domain.entity.enums.NocReason;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Whether the contract may have its NOC today, and if not, why (read-only; the same
 * gate runs again at request, at check and at approval).
 *
 * @param receivableBalance the rent receivable on the contract, debit-positive; negative is a credit
 *                          the landlord owes the tenant and does not block
 * @param suggestedReason   the NOC reason the contract's own state points to
 * @param suggestedMoveOutDate the termination date, the held-over move-out date, or the end date
 * @param current           the live request (open or approved), or null
 */
public record NocEligibilityDTO(UUID leaseId, boolean eligible, List<NocBlockerDTO> blockers,
                                BigDecimal receivableBalance, NocReason suggestedReason,
                                LocalDate suggestedMoveOutDate, NocRequestDTO current) {
}
