package com.datagami.rentaxis.api.dto.cheque;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Plan A4: several deposited cheques pulled back from the bank in one act, the
 * mirror of {@link ClearBatchRequest}. One date and one optional reason cover
 * every row; all or nothing.
 */
public record WithdrawBatchRequest(List<UUID> chequeIds, LocalDate date, String reason) {
}
