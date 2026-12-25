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
 * @param receiptNumbers the receipts tied to this return that paid it: a cash or transfer replacement's RR-yy/n, or an
 *        RCP receipt posted against this cheque (never a reversed one, never a receipt for something else)
 */
public record ReturnOutcomeDTO(boolean settled,
                               How how,
                               LocalDate settledOn,
                               BigDecimal outstanding,
                               List<Replacement> replacements,
                               List<String> receiptNumbers) {

    public enum How {
        /** Replaced by new paper (at least one replacement is a cheque that has not bounced). */
        REPLACED,
        /** Replaced by cash or a transfer that has not landed yet: settled in the register, money pending. */
        REPLACED_PENDING,
        /** Replaced, but the replacement bounced in turn: that bounce is its own open (or settled) row. */
        REPLACEMENT_BOUNCED,
        /** Paid by cash or transfer tied to this return: replacements that landed, or RCP receipts against it. */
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

    /** One replacing instrument; {@code bounced} when it came back from the bank in turn. */
    public record Replacement(UUID id, String chequeNumber, ChequeMode mode, ChequeStatus status, LocalDate date,
                              String receiptNumber, boolean bounced) {
    }
}
