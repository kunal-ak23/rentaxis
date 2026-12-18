package com.datagami.rentaxis.api.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Cheque returns" tab (client meeting, 16 Dec 2026): returned (bounced) cheques for a period, overall and per
 * building. {@code asOf} is the period's last day, or today when the period has not ended yet.
 *
 * <p>A returned cheque is outstanding on a day while it is still a bounce then ({@code BounceHistory}: not yet
 * replaced, written off, handed back or transferred) and for the part of it the contract's rent receivable still
 * carries then ({@code BouncedDebt}: newest bounce first). So the figures roll forward:
 * {@code collected = opening + returned - outstanding}, where "collected" is everything that settled a returned
 * cheque in the period (a receipt, a replacement, a settlement or a write-off).</p>
 *
 * @param byStatus the returns outstanding on {@code asOf} by follow-up status (changeset 231), most urgent first;
 *                 {@code PENDING} is "no status set yet"
 */
public record DashboardChequeReturnsDTO(LocalDate from, LocalDate to, LocalDate asOf, Figures totals,
                                        List<Building> buildings, List<StatusCount> byStatus) {

    /**
     * @param openingCount / openingAmount returned before {@code from} and still outstanding the day before it
     * @param returnedCount / returnedAmount returned in the period (face value)
     * @param collectedAmount opening + returned - outstanding, never below zero
     * @param outstandingCount / outstandingAmount still outstanding on {@code asOf}, whenever returned
     * @param ageing the outstanding by days from its bounce day to {@code asOf}
     * @param legalCases outstanding returns at LEGAL_NOTICE or LEGAL_CASE
     * @param status the most urgent follow-up status among the outstanding returns
     *               ({@code ChequeFollowUpStatus.URGENCY}; PENDING: none set), null when nothing is outstanding
     */
    public record Figures(int openingCount, BigDecimal openingAmount, int returnedCount, BigDecimal returnedAmount,
                          BigDecimal collectedAmount, int outstandingCount, BigDecimal outstandingAmount,
                          Ageing ageing, int legalCases, String status) {
    }

    /** The outstanding by age since the bounce day: 0-30, 31-60, 61-90, over 90 days. */
    public record Ageing(Bucket d0to30, Bucket d31to60, Bucket d61to90, Bucket d90plus) {
    }

    public record Bucket(int count, BigDecimal amount) {
    }

    public record Building(UUID propertyId, String nameEn, String nameAr, Figures figures) {
    }

    public record StatusCount(String status, int count, BigDecimal amount) {
    }
}
