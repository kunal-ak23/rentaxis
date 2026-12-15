package com.datagami.rentaxis.api.dto.lease;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;
import java.util.List;

/**
 * Add a charge to a posted lease mid-term, as an addendum.
 *
 * <p>Additive, like an extension, but the end date does not move: every RENT line
 * covers {@code effectiveFrom} through the lease's current end date (or a window
 * inside it), and a fee is charged once. A DEPOSIT is refused. {@code cheques}
 * are registered immediately and must total what the lines charge including VAT,
 * unless {@code acceptChequeMismatch} is true.</p>
 *
 * @param contractDate the addendum's own date, which its TCO and the new cheques'
 *                     PDRs carry. Defaults to today.
 * @param ejariNumber  optional; blank means Ejari re-registration is pending.
 * @param acceptChequeMismatch client ask (14 Dec 2026): the user saw the difference
 *                     between the cheques and the charge and confirmed it. A shortfall
 *                     stays on the renter's receivable; an excess sits on it as a credit
 *                     (an advance). Null or false keeps the old rule: the totals must agree.
 */
public record AddChargeRequest(@NotNull(message = "The addendum needs an effective date") LocalDate effectiveFrom,
                               LocalDate contractDate,
                               String ejariNumber,
                               String reason,
                               @NotEmpty(message = "At least one line is required")
                               List<@Valid LeaseLineInput> lines,
                               @NotEmpty(message = "At least one cheque row is required")
                               List<@Valid ChequeRowInput> cheques,
                               Boolean acceptChequeMismatch) {

    /** A request that holds the cheques to the charge (the totals must agree). */
    public AddChargeRequest(LocalDate effectiveFrom, LocalDate contractDate, String ejariNumber, String reason,
                            List<LeaseLineInput> lines, List<ChequeRowInput> cheques) {
        this(effectiveFrom, contractDate, ejariNumber, reason, lines, cheques, null);
    }
}
