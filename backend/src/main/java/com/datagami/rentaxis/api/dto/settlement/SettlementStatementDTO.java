package com.datagami.rentaxis.api.dto.settlement;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * The move-out statement, computed live from the ledger (spec §9.2).
 *
 * <p><b>Nothing here is stored while the settlement is a draft.</b> Every figure
 * is re-derived on each read from the journals, the register and the draft's own
 * lines, so a statement opened after a cheque cleared, a penalty was approved or a
 * recognition run posted shows the new position rather than yesterday's. The
 * snapshot columns on {@code lease_settlements} are written once, by finalise, and
 * are the record of what the {@code STL} was posted against.</p>
 *
 * @param earnedRent           Σ the lease's POSTED recognition entries, net of
 *                             reversals. <b>Not</b> what the term is worth to
 *                             {@code asOf}: rent that has been earned but not yet
 *                             recognised is not in the ledger, so it is not in the
 *                             receivable either, and counting it here would show a
 *                             renter owing money no journal has raised. When
 *                             {@link #unrecognisedEntries} is non-zero the screen
 *                             tells the user to run recognition first.
 * @param receivedTotal        Σ the lease's CLEARED register rows — money actually
 *                             in the bank, for the reader's orientation. It is not
 *                             an input to {@link #netRefund}; the receivable
 *                             already nets it off.
 * @param receivableBalance    the rent receivable's closing balance on this lease,
 *                             debit-positive: <b>+ve the renter owes, −ve the
 *                             landlord does</b>. It already carries the unearned
 *                             rent a termination reversed, the PDCs it handed back
 *                             and every approved penalty.
 * @param depositsHeld         Σ the credit balance of every deposit account on this
 *                             lease, as a positive number — what the landlord is
 *                             still holding, which on a renewal that carried the
 *                             deposit forward is zero however much the contract
 *                             charged.
 * @param penaltiesOutstanding APPROVED assessments whose collection row has not
 *                             cleared. <b>Shown, never added</b> — and not because
 *                             the fine is in {@link #receivableBalance}: it is not.
 *                             Approving a penalty posts {@code Dr RENT_RECEIVABLE /
 *                             Cr penalty income} and immediately raises a CASH
 *                             collection row whose {@code PDR} credits the
 *                             receivable straight back, so the fine's net movement
 *                             there is nil and the money sits in
 *                             {@code PDC_RECEIVABLE}. It is charged already, on the
 *                             register, and a deduction line for it would charge it
 *                             a second time. It is part of
 *                             {@link #instrumentsOutstanding}.
 * @param instrumentsOutstanding the lease-dimension balance of {@code PDC_RECEIVABLE}:
 *                             what the register is still holding against this
 *                             renter — kept cheques, penalty collection rows,
 *                             anything banked but not cleared. <b>Not netted into
 *                             {@link #netRefund}</b>: an uncleared instrument is
 *                             collected through the register, never silently
 *                             deducted from a deposit. Finalising a refund while
 *                             this is positive needs
 *                             {@code acknowledgeOutstanding}.
 * @param outstandingInstruments the rows behind that figure, oldest first.
 * @param netRefund            {@code depositApplied − receivableBalance −
 *                             totalDeductions + totalAdditions}, where
 *                             {@code depositApplied} is {@code depositsHeld} only when
 *                             the draft applies the deposit (plan A7) and 0 otherwise.
 *                             <b>&gt;0 the landlord pays out, &lt;0 the renter still
 *                             owes.</b> A deposit that is not applied is refunded on its
 *                             own ({@code depositRefundable}).
 * @param unrecognisedEntries  the lease's PLANNED recognition rows. Non-zero means
 *                             earned rent is missing from {@link #earnedRent} and
 *                             from the receivable; run recognition before settling.
 * @param depositCarriedTo     #100-d: on a lease transferred out, the deposit its
 *                             successor's {@code JV} carried away — why
 *                             {@link #depositsHeld} is zero. Not in {@link #netRefund}.
 */
public record SettlementStatementDTO(
        LocalDate asOf,
        BigDecimal earnedRent,
        BigDecimal receivedTotal,
        BigDecimal receivableBalance,
        BigDecimal depositsHeld,
        BigDecimal penaltiesOutstanding,
        BigDecimal instrumentsOutstanding,
        List<OutstandingInstrumentDTO> outstandingInstruments,
        List<DeductionLineDTO> deductions,
        List<AdditionLineDTO> additions,
        BigDecimal totalDeductions,
        BigDecimal totalAdditions,
        BigDecimal netRefund,
        int unrecognisedEntries,
        /* F14-37: the output VAT on the taxable recharges, already taken off netRefund. */
        BigDecimal totalDeductionVat,
        /* F14-61: totalDeductions + totalDeductionVat — what the deductions take off the refund. */
        BigDecimal totalDeductionsGross,
        /* F14-61: the rate a VAT-able recharge carries on this lease (0 when the lease charges no VAT),
           and which categories are VAT-able, so a screen re-pricing unsaved lines uses the same rule. */
        BigDecimal vatRate,
        List<com.datagami.rentaxis.domain.entity.enums.DeductionCategory> vatableCategories,
        /* #100-d: a transferred-out lease's deposit, carried to its successor — shown, never refunded
           here; null unless a posted transfer carried a deposit off this lease. */
        DepositCarriedDTO depositCarriedTo,
        /* Follow-up ruling R1: unearned at-posting periodic fees the user may refund (off by default). */
        List<UnearnedFeeRefundDTO> unearnedFeeRefunds,
        /* Plan A7: whether the draft applies the deposit against the balance (default false). */
        boolean depositApplied,
        /* Plan A7: receivableBalance + totalDeductionsGross − totalAdditions — what the tenant owes
           before any deposit; +ve the tenant owes, −ve the landlord does. */
        BigDecimal balanceBeforeDeposit,
        /* Plan A7: the deposit refunded on its own (depositsHeld when it is not applied, else 0). */
        BigDecimal depositRefundable,
        /* Plan A7: what finalise books to refunds payable: max(netRefund, 0) + depositRefundable. */
        BigDecimal refundPayable,
        /* Client answer #15: whether this contract's deposit may be forfeited (a TERMINATED contract). */
        boolean forfeitAllowed,
        /* #15: whether the draft forfeits the deposit (needs depositApplied). */
        boolean forfeitDeposit,
        /* #15: the deposit left after the deductions — the most that can be forfeited (0 unless allowed). */
        BigDecimal depositForfeitable,
        /* #15: what finalise credits to FORFEITED_INCOME; already taken off netRefund and refundPayable. */
        BigDecimal depositForfeited,
        /* Review #534 I1: overstay charges still PROPOSED on this contract; finalise waits for them. */
        BigDecimal overstayPending,
        /* 14 Dec 2026 meeting: how a terminated contract's balance is made up, figure by figure;
           null unless the contract was terminated. */
        TerminationFigures terminationFigures) {

    /**
     * Client feedback, 14 Dec 2026: the settlement screen after a termination, as the
     * client works it out by hand. Each figure is read on its own from the ledger, the
     * register or the recognition schedule; only {@code adjustments} is what is left
     * over, and it is shown on its own line (review #550):
     *
     * <pre>
     *   earnedToTermination + charges − feesReversed + vatCharged − vatReversed
     *     − collected − stillHeld + adjustments = tenantAccount
     * </pre>
     *
     * where {@code tenantAccount} is the lease's rent receivable (+ve the tenant owes,
     * −ve the landlord does) and the deposit held is refunded or applied on top of it.
     * A FINALIZED settlement keeps the figures it was finalised with
     * ({@code SettlementResponseDTO.terminationFigures}).
     *
     * @param terminationDate     the effective date {@code T}
     * @param termDays            the contract's days, start to end inclusive
     * @param daysOccupied        start to {@code T} inclusive
     * @param contractRent        the rent the contract billed (net): its {@code TCO}s' credits to
     *                            Rent Received in Advance
     * @param earnedToTermination the rent earned through {@code T}, per day (rent ÷ term days):
     *                            the rent schedule after the termination cut it, posted or not
     * @param advanceReversed     the rent billed for after {@code T} (net), taken back out of
     *                            Rent Received in Advance by the termination's {@code TCR}
     * @param feesReversed        periodic fees billed for after {@code T}, taken back by that
     *                            {@code TCR}
     * @param vatCharged          the VAT the contract billed, rent and fees ({@code TCO} credits to
     *                            output VAT)
     * @param vatReversed         the VAT the {@code TCR} handed back on what was not supplied
     * @param pdcsReturned        Σ the cheques this termination handed back: never collected,
     *                            their registration reversed. A cheque returned earlier (a credit
     *                            addendum) is not counted
     * @param pdcsReturnedCount   how many
     * @param charges             the deposit, fees and other charges billed to the tenant's
     *                            account, net of VAT: the {@code TCO}s' other credits, plus
     *                            penalties ({@code PEN})
     * @param collected           Σ the cleared register rows — rent, deposit and fees alike
     *                            ({@code receivedTotal})
     * @param stillHeld           uncleared instruments still on the register
     *                            ({@code instrumentsOutstanding})
     * @param adjustments         everything else on the tenant's account: credit notes,
     *                            write-offs, receipts off the register, manual journals.
     *                            Zero when nothing of that kind was posted
     * @param tenantAccount       the lease's rent receivable ({@code receivableBalance})
     * @param depositHeld         the security deposit held ({@code depositsHeld})
     */
    public record TerminationFigures(LocalDate terminationDate,
                                     int termDays,
                                     int daysOccupied,
                                     BigDecimal contractRent,
                                     BigDecimal earnedToTermination,
                                     BigDecimal advanceReversed,
                                     BigDecimal feesReversed,
                                     BigDecimal vatCharged,
                                     BigDecimal vatReversed,
                                     BigDecimal pdcsReturned,
                                     int pdcsReturnedCount,
                                     BigDecimal charges,
                                     BigDecimal collected,
                                     BigDecimal stillHeld,
                                     BigDecimal adjustments,
                                     BigDecimal tenantAccount,
                                     BigDecimal depositHeld) {
    }
}
