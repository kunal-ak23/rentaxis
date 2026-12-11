package com.datagami.rentaxis.core.service.report.revenue;

import com.datagami.rentaxis.core.service.recognition.ProrationEngine;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionQueries.Segment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * What a contract's rent should have put into income by a day, by the per-day rule (spec §8, decision D10): the
 * day rate is the segment's rent ÷ its days, each calendar month earns day rate × its actual days (rounded to the
 * fils), and the segment's last month absorbs the rounding. It is computed here from the contract's rent segments
 * with {@link ProrationEngine}, not read off the recognition schedule, so it is an independent check on the books.
 *
 * <p>Recognition is booked at the end of each month (decision D13), so a month counts once its last day is on or
 * before the day asked for: a report to the 15th expects the months that ended before it, not half a month. The
 * shapes a segment takes:</p>
 * <ul>
 *   <li>a live segment: its months, sliced from its own amount and window;</li>
 *   <li>a segment cut short (a termination, or an amendment keeping what the old terms earned before it): the months
 *       of its original amount and window, the month holding the cut re-cut to end there, exactly as
 *       {@link ProrationEngine#truncate} cuts them;</li>
 *   <li>an amendment's catch-up (a closed segment with no day rate): its amount, earned on the amendment day, the
 *       day after its window;</li>
 *   <li>a building's previous owner's days (a closed segment before the acquisition): not ours, nothing.</li>
 * </ul>
 * A back-dated contract posted with a later "income from" month earns the months before it in one catch-up on the
 * posting day ({@code BackdatedIncome.catchUpOn}): those months count from that day.
 */
public final class ExpectedRecognition {

    private ExpectedRecognition() {
    }

    /**
     * Σ of what the contract's rent segments have earned through {@code through}.
     *
     * @param contractDate the contract date (the back-dated catch-up's day when income starts in its month)
     * @param incomeFrom   the first month income is recognised in its own month, or null (every month in its own)
     * @param acquiredOn   the day an acquired building's books start for this contract, or null
     */
    public static BigDecimal through(List<Segment> segments, LocalDate contractDate, LocalDate incomeFrom,
                                     LocalDate acquiredOn, LocalDate through) {
        BigDecimal total = BigDecimal.ZERO;
        if (segments == null || through == null) {
            return total.setScale(2, RoundingMode.HALF_UP);
        }
        for (Segment s : segments) {
            if (s.from() == null || s.to() == null || s.amount() == null) {
                continue;
            }
            boolean perDay = s.dayRate() != null && s.dayRate().signum() > 0;
            if (!perDay && !"ACTIVE".equals(s.status())) {
                // A closed segment without a day rate: an amendment's catch-up, or the previous owner's days.
                if (acquiredOn != null && s.to().isBefore(acquiredOn)) {
                    continue;
                }
                if (!s.to().plusDays(1).isAfter(through)) {
                    total = total.add(s.amount());
                }
                continue;
            }
            List<ProrationEngine.Slice> slices;
            if (perDay && s.originalAmount() != null && s.originalTo() != null && s.originalTo().isAfter(s.to())
                    && s.originalAmount().signum() >= 0) {
                slices = ProrationEngine.truncate(ProrationEngine.slice(s.originalAmount(), s.from(), s.originalTo()),
                        s.dayRate(), s.to());
            } else if (perDay && "TRUNCATED".equals(s.status()) && s.originalTo() == null
                    && s.amount().signum() >= 0 && !s.to().isBefore(s.from())) {
                // A segment cut short before original_amount / original_to_date were kept: its months were sliced at
                // the stored day rate, not at its earned amount ÷ its shortened days.
                slices = atDayRate(s.amount(), s.dayRate(), s.from(), s.to());
            } else if (s.amount().signum() >= 0 && !s.to().isBefore(s.from())) {
                slices = ProrationEngine.slice(s.amount(), s.from(), s.to());
            } else {
                continue;
            }
            for (ProrationEngine.Slice slice : slices) {
                LocalDate due = slice.periodEnd();
                if (incomeFrom != null && contractDate != null && due.isBefore(incomeFrom)) {
                    due = catchUpOn(contractDate, incomeFrom);
                }
                if (!due.isAfter(through)) {
                    total = total.add(slice.amount());
                }
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * What the engine's schedule holds for a segment truncated before its original figures were stored: every month
     * {@code round(dayRate × its days, 2)} ({@link ProrationEngine#truncate} keeps the original months, sliced at that
     * same stored rate), the month of the cut {@code amount} less the months before it ({@code amount} is
     * {@code earnedThrough}, so this is the cut slice {@code truncate} computes).
     */
    static List<ProrationEngine.Slice> atDayRate(BigDecimal amount, BigDecimal dayRate, LocalDate from, LocalDate to) {
        List<ProrationEngine.Slice> out = new java.util.ArrayList<>();
        BigDecimal running = BigDecimal.ZERO;
        LocalDate cursor = from;
        while (!cursor.isAfter(to)) {
            LocalDate monthEnd = cursor.withDayOfMonth(cursor.lengthOfMonth());
            LocalDate end = monthEnd.isBefore(to) ? monthEnd : to;
            int days = ProrationEngine.daysInclusive(cursor, end);
            BigDecimal v = end.isEqual(to) ? amount.subtract(running).setScale(2, RoundingMode.HALF_UP)
                    : dayRate.multiply(BigDecimal.valueOf(days)).setScale(2, RoundingMode.HALF_UP);
            out.add(new ProrationEngine.Slice(cursor, end, days, v));
            running = running.add(v);
            cursor = end.plusDays(1);
        }
        return out;
    }

    /** {@code BackdatedIncome.catchUpOn}: the contract date when income starts in its month, else that month's end. */
    static LocalDate catchUpOn(LocalDate contractDate, LocalDate incomeFrom) {
        if (YearMonth.from(incomeFrom).equals(YearMonth.from(contractDate))) {
            return contractDate;
        }
        return YearMonth.from(incomeFrom).atEndOfMonth();
    }
}
