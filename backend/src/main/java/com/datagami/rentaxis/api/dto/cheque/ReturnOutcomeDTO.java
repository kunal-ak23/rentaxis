package com.datagami.rentaxis.api.dto.cheque;

import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Where a returned cheque stands on the Returned / replace screen (client, 23 Dec 2026): a bounce stays listed after
 * it is settled, with how and when. {@code settled} is the queue's own test (the debt the ledger no longer carries);
 * {@code outstanding} is what it still carries, zero once settled. {@code how} and {@code settledOn} describe a settled
 * row and are null on an open one; {@code settledOn} is also null when the ledger closed it without a dated document
 * this screen can name.
 *
 * @param replacements the instruments that replaced it (first replacement first), on a REPLACED row
 * @param receiptNumbers the receipts (RR-yy/n, RCP-yy/n) taken on the contract since the bounce, when a receipt paid it
 */
public record ReturnOutcomeDTO(boolean settled,
                               How how,
                               LocalDate settledOn,
                               BigDecimal outstanding,
                               List<Replacement> replacements,
                               List<String> receiptNumbers) {

    public enum How {
        /** Replaced by new paper (at least one replacement is a cheque). */
        REPLACED,
        /** Paid by cash or transfer: a replacement that is not a cheque, or receipts on the contract since the bounce. */
        RECEIPT,
        /** The contract's final settlement absorbed the debt. */
        SETTLEMENT,
        /** An approved bad-debt write-off took it. */
        WRITTEN_OFF,
        /** It moved with the renter to another unit's contract. */
        TRANSFERRED,
        /** The paper was handed back to the renter. */
        RETURNED,
        /** The ledger no longer carries it, closed by an entry this screen cannot name (a credit note, a journal). */
        LEDGER
    }

    public record Replacement(UUID id, String chequeNumber, ChequeMode mode, ChequeStatus status, LocalDate date,
                              String receiptNumber) {
    }
}
