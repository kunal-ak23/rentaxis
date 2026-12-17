package com.datagami.rentaxis.api.dto;

import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The stored settlement row — the draft as it was saved, or the record of what
 * finalise posted.
 *
 * <p>The live statement is {@code GET /{id}/settlement/preview}
 * ({@code SettlementStatementDTO}); this is the row. On a DRAFT the statement
 * fields carry the figures as of the last save and will move again; on a FINALIZED
 * one they are the figures the {@code STL} was posted against and never move.</p>
 */
@Getter
@Setter
public class SettlementResponseDTO {
    private UUID id;
    private UUID leaseId;
    /** Same figure as {@link #depositsHeld}; kept for the renter portal's existing field name. */
    private BigDecimal depositAmount;
    private BigDecimal totalDeductions;
    private BigDecimal totalAdditions;
    /** F14-61: output VAT on the VAT-able recharges — on a FINALIZED row, what the STL booked. */
    private BigDecimal totalDeductionVat;
    /** F14-61: {@code totalDeductions + totalDeductionVat}. */
    private BigDecimal totalDeductionsGross;
    /** What the landlord pays out — {@code max(netRefund, 0)}. */
    private BigDecimal refundAmount;
    /** F14-36: paid so far by payment vouchers naming this settlement, and what is still owed. */
    private BigDecimal refundPaid;
    private BigDecimal refundOutstanding;
    private String notes;
    private String status;
    private UUID settledBy;
    private String settledByName;
    private LocalDateTime settledAt;
    private LocalDateTime createdAt;

    // --- the statement (spec §9.2) --------------------------------------
    private LocalDate settlementDate;
    private BigDecimal earnedRent;
    private BigDecimal receivedTotal;
    /** Debit-positive: +ve the renter owes, −ve the landlord does. */
    private BigDecimal receivableBalance;
    private BigDecimal depositsHeld;
    /** APPROVED assessments not yet collected. They sit on the register, not in {@link #receivableBalance}. */
    private BigDecimal penaltiesOutstanding;
    /** What the renter still owes — {@code max(-netRefund, 0)}. */
    private BigDecimal balanceDue;
    /**
     * #102 / review P2-1: on a FINALIZED row, what the renter still owes on this
     * lease <em>now</em>, read live from the ledger — the rent receivable plus the
     * PDC receivable (the settlement's collection row and any cheque still held),
     * on the lease and its renter, floored at zero. Unlike {@link #balanceDue} it
     * moves with every receipt and write-off after the move-out. Null on a draft.
     */
    private BigDecimal stillDue;
    private UUID refundBankAccountId;

    // --- what finalise wrote --------------------------------------------
    /** The {@code STL}, or null on a draft. */
    private UUID journalId;
    /** That entry's number, e.g. {@code STL/2027/0004}. */
    private String journalNumber;
    /** The CASH row raised to collect a balance the deposit could not cover. */
    private UUID collectionChequeId;
    /** Plan A7: whether the deposit is applied against the balance (false: refunded on its own). */
    private boolean applyDeposit;
    /**
     * Plan A7: what is still open on a FINALIZED settlement's balance-due row: the
     * most a settlement payment may record. Null on a draft.
     */
    private BigDecimal receivableOutstanding;

    /** Plan A7 review (M3): deposit applied against the balance after finalise. */
    private BigDecimal depositAppliedAfter;

    /** Client answer #15: the draft keeps (forfeits) the deposit left after the deductions. */
    private boolean forfeitDeposit;
    /** #15: the part of that remainder asked for; null = all of it. */
    private BigDecimal forfeitAmount;
    /** #15: what the settlement credits (credited, once FINALIZED) to forfeited income. */
    private BigDecimal depositForfeited;
    /**
     * Review #550: the terminated contract's figures frozen with this row (finalised, or
     * last saved). Null on a contract that was not terminated and on a settlement
     * finalised before they were stored — the page then shows no breakdown.
     */
    private com.datagami.rentaxis.api.dto.settlement.SettlementStatementDTO.TerminationFigures terminationFigures;

    private List<DeductionDTO> deductions;

    @Getter
    @Setter
    public static class DeductionDTO {
        private UUID id;
        private String category;
        private String description;
        private BigDecimal amount;
        /** F14-61: the VAT this deduction carries on top of {@link #amount}, and the two together. */
        private BigDecimal vatAmount;
        private BigDecimal grossAmount;
        private boolean autoCalculated;
        /** Changeset 234: the approved move-out case that placed this line; read-only on the grid. */
        private UUID moveOutCaseId;
        private String type;
        private String additionCategory;
        /** The leaf this line posts to: its own override, else the category's default. */
        private UUID accountId;
        private String accountName;
        private List<DeductionAttachmentDTO> attachments;
    }
}
