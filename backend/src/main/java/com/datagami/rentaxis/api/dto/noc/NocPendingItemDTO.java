package com.datagami.rentaxis.api.dto.noc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A cheque, payment row or charge that stands between the contract and its NOC. */
public record NocPendingItemDTO(UUID id, String reference, LocalDate date, BigDecimal amount, String mode,
                                String status, String description) {
}
