package com.datagami.rentaxis.core.service.moveout;

import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * The vacating SOP's standard figures, with nothing read or written.
 *
 * <ul>
 *   <li><b>Normal vacating.</b> Days notified = expiry − notice date. At least the
 *       threshold (default 60): no penalty. Fewer: N days' rent (default 10) at the
 *       contract's day rate, which is the project's per-day rule — the rent of the RENT
 *       line(s) running on the last day ÷ the days of their window — rounded to fils
 *       HALF_UP like every other per-day charge (the holdover's overstay).</li>
 *   <li><b>Early termination.</b> Days informed = requested move-out − notice date.
 *       Option A or B: that many months' rent (defaults 1 and 2), at the contract's
 *       monthly figure ({@link #monthlyFromDayRate}: the day rate × 365 ÷ 12, from the
 *       same rent line as the normal vacating's day rate). Plus the cheque pull-out
 *       charge: the organisation's fee × the post-dated cheques handed back.</li>
 * </ul>
 */
public final class MoveOutPenaltyCalculator {

    private MoveOutPenaltyCalculator() { }

    /** What the rules give, before anybody changes a figure. */
    public record Standard(int daysNotified, MoveOutPenaltyBasis basis, Integer penaltyDays, Integer penaltyMonths,
                           BigDecimal penalty, BigDecimal pullout) { }

    /**
     * @param dayRate      the contract's day rate on its last day (normal vacating); may be null for early termination
     * @param monthlyRent  the contract's monthly rent (early termination); may be null for normal vacating
     * @param option       OPTION_A or OPTION_B for an early termination; ignored otherwise
     */
    public static Standard standard(MoveOutKind kind, LocalDate noticeDate, LocalDate requestedMoveOut,
                                    LocalDate expiry, BigDecimal dayRate, BigDecimal monthlyRent,
                                    MoveOutPenaltyBasis option, int thresholdDays, int penaltyDays,
                                    int optionAMonths, int optionBMonths, BigDecimal pulloutFeeEach,
                                    int pdcsReturned) {
        if (kind == MoveOutKind.NORMAL_VACATING) {
            int days = (int) ChronoUnit.DAYS.between(noticeDate, expiry);
            if (days >= thresholdDays || penaltyDays <= 0) {
                return new Standard(days, MoveOutPenaltyBasis.NONE, null, null, zero(), zero());
            }
            BigDecimal penalty = nz(dayRate).multiply(BigDecimal.valueOf(penaltyDays)).setScale(2, RoundingMode.HALF_UP);
            return new Standard(days, MoveOutPenaltyBasis.SHORT_NOTICE, penaltyDays, null, penalty, zero());
        }
        int days = (int) ChronoUnit.DAYS.between(noticeDate, requestedMoveOut);
        MoveOutPenaltyBasis basis = option == MoveOutPenaltyBasis.OPTION_B ? MoveOutPenaltyBasis.OPTION_B
                : MoveOutPenaltyBasis.OPTION_A;
        int months = basis == MoveOutPenaltyBasis.OPTION_B ? optionBMonths : optionAMonths;
        BigDecimal penalty = nz(monthlyRent).multiply(BigDecimal.valueOf(months)).setScale(2, RoundingMode.HALF_UP);
        BigDecimal pullout = nz(pulloutFeeEach).multiply(BigDecimal.valueOf(Math.max(0, pdcsReturned)))
                .setScale(2, RoundingMode.HALF_UP);
        return new Standard(days, basis, null, months, penalty, pullout);
    }

    /**
     * One month's rent for the early-termination options, from the per-day rule: the day
     * rate (rent ÷ term days) × 365 ÷ 12, rounded HALF_UP to fils. A contract of any length
     * gets the same month; rent ÷ whole months would overstate a short or irregular term.
     */
    public static BigDecimal monthlyFromDayRate(BigDecimal dayRate) {
        if (dayRate == null) return null;
        return dayRate.multiply(BigDecimal.valueOf(365)).divide(BigDecimal.valueOf(12), 2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal zero() {
        return BigDecimal.ZERO.setScale(2);
    }
}
