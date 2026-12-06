package com.datagami.rentaxis.api.dto.noc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A cheque, payment row or charge that stands between the contract and its NOC, or (for
 * OTHER_CONTRACTS) another contract of the renter that owes: there {@code amount} is its
 * balance, {@code bounced} its unreplaced bounces and {@code balanceUnknown} whether its
 * receivable could not be read, so a screen can say why in its own language. {@code redactedCount}
 * marks the one item standing for contracts the caller may not read.
 */
public record NocPendingItemDTO(UUID id, String reference, LocalDate date, BigDecimal amount, String mode,
                                String status, String description, Integer bounced, Boolean balanceUnknown,
                                Integer redactedCount) {

    public NocPendingItemDTO(UUID id, String reference, LocalDate date, BigDecimal amount, String mode,
                             String status, String description) {
        this(id, reference, date, amount, mode, status, description, null, null, null);
    }

    public NocPendingItemDTO(UUID id, String reference, LocalDate date, BigDecimal amount, String mode,
                             String status, String description, Integer bounced, Boolean balanceUnknown) {
        this(id, reference, date, amount, mode, status, description, bounced, balanceUnknown, null);
    }

    /**
     * Other contracts the caller may not read (a property manager off their building): only
     * how many, never which, where or how much.
     */
    public static NocPendingItemDTO redacted(int count, String description) {
        return new NocPendingItemDTO(null, null, null, null, null, null, description, null, null, count);
    }
}
