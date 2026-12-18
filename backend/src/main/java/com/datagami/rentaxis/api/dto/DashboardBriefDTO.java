package com.datagami.rentaxis.api.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Brief" tab (client meeting and mock-up, 16-17 Dec 2026): the portfolio's headline figures against the
 * first of the month, and one row per building with every figure the Brief's sections read; each section shows the
 * columns it needs. {@code totals} is the sum of the rows.
 *
 * @param months         the months of {@link Row#renewalsPending}, "YYYY-MM", this month first
 * @param noticeFromDays the renewal-notice window: contracts ending this many days ahead...
 * @param noticeToDays   ...to this many (inclusive)
 * @param upcomingDays   the notice pipeline: notice windows opening within this many days
 */
public record DashboardBriefDTO(LocalDate today, LocalDate monthStart, Kpis kpis, List<String> months,
                                int noticeFromDays, int noticeToDays, int upcomingDays, List<Row> buildings,
                                Row totals) {

    /**
     * Today's figures and the same figures on the first of the month. The units are today's on both days: a unit
     * carries no date it was set up, so a unit added this month counts on the first as well.
     */
    public record Kpis(int buildings, int totalUnits, int occupiedUnits, double occupancyRate, int vacantUnits,
                       double vacancyRate, int occupiedAtMonthStart, double occupancyRateAtMonthStart,
                       int vacantAtMonthStart, double vacancyRateAtMonthStart, BigDecimal chequeOutstanding,
                       int chequeOutstandingCount, BigDecimal chequeOutstandingAtMonthStart,
                       int chequeOutstandingCountAtMonthStart) {
    }

    /**
     * One building.
     *
     * @param renewalsPending   per month of {@code months}: contracts ending that month (this month: from today) with
     *                          no renewal drafted or posted and no "not renewing" signal
     * @param expiredContracts  contracts past their end date, not renewed (no renewal posted), not terminated and not
     *                          closed: the renter has not been moved out on the books
     * @param legalCases        outstanding returned cheques at LEGAL_NOTICE or LEGAL_CASE
     * @param chequeReturnsOpen returned cheques outstanding today, and their amount in {@code chequeOutstanding}
     * @param chequeStatus      the most urgent follow-up status among them (PENDING: none set); null with none open
     * @param chequeOpening     returned cheques outstanding on the last day of last month
     * @param chequeCollected   what settled returned cheques this month
     * @param renewalsPostedToday / newContractsToday Daily Activities' posted contracts today
     * @param draftsOpenToday   contracts drafted today and not yet posted
     * @param noticesDue        pending contracts in the notice window today, and the nearest of them in days
     * @param upcomingNotices   pending contracts whose notice window opens within {@code upcomingDays}, and the span
     *                          of days their notices fall due ({@code upcomingFrom} to {@code upcomingTo})
     */
    public record Row(UUID propertyId, String nameEn, String nameAr, int totalUnits, int occupiedUnits,
                      int vacantUnits, int reservedUnits, int maintenanceUnits, double vacancyRate,
                      List<Integer> renewalsPending, int renewalsPendingTotal, int expiredContracts, int legalCases,
                      int chequeReturnsOpen, BigDecimal chequeOutstanding, String chequeStatus,
                      BigDecimal chequeOpening, BigDecimal chequeCollected, int renewalsPostedToday,
                      int newContractsToday, int draftsOpenToday, int noticesDue, Integer noticeNearestDays,
                      int upcomingNotices, LocalDate upcomingFrom, LocalDate upcomingTo) {
    }
}
