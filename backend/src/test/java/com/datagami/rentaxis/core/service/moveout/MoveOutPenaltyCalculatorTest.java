package com.datagami.rentaxis.core.service.moveout;

import com.datagami.rentaxis.core.service.recognition.ProrationEngine;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/** The vacating SOP's standard figures, with nothing read or written. */
class MoveOutPenaltyCalculatorTest {

    private static final LocalDate EXPIRY = LocalDate.of(2026, 12, 31);
    private static final BigDecimal DAY_RATE = new BigDecimal("98.630137");   // 36,000 / 365
    private static final BigDecimal MONTHLY = new BigDecimal("3000.00");

    private static MoveOutPenaltyCalculator.Standard normal(LocalDate notice, int threshold, int days) {
        return MoveOutPenaltyCalculator.standard(MoveOutKind.NORMAL_VACATING, notice, EXPIRY, EXPIRY, DAY_RATE, MONTHLY,
                null, threshold, days, 1, 2, new BigDecimal("250"), 3);
    }

    private static MoveOutPenaltyCalculator.Standard early(MoveOutPenaltyBasis option, int pdcs) {
        return MoveOutPenaltyCalculator.standard(MoveOutKind.EARLY_TERMINATION, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 30), EXPIRY, null, MONTHLY, option, 60, 10, 1, 2, new BigDecimal("250"), pdcs);
    }

    @Test
    void seventyDaysIsInTime() {
        var s = normal(EXPIRY.minusDays(70), 60, 10);
        assertThat(s.daysNotified()).isEqualTo(70);
        assertThat(s.basis()).isEqualTo(MoveOutPenaltyBasis.NONE);
        assertThat(s.penalty()).isEqualByComparingTo("0");
        assertThat(s.pullout()).isEqualByComparingTo("0");
    }

    @Test
    void exactlyTheThresholdIsInTime() {
        assertThat(normal(EXPIRY.minusDays(60), 60, 10).basis()).isEqualTo(MoveOutPenaltyBasis.NONE);
        assertThat(normal(EXPIRY.minusDays(59), 60, 10).basis()).isEqualTo(MoveOutPenaltyBasis.SHORT_NOTICE);
    }

    @Test
    void fiftyDaysCostsTenDaysRentRoundedHalfUp() {
        var s = normal(EXPIRY.minusDays(50), 60, 10);
        assertThat(s.daysNotified()).isEqualTo(50);
        assertThat(s.basis()).isEqualTo(MoveOutPenaltyBasis.SHORT_NOTICE);
        assertThat(s.penaltyDays()).isEqualTo(10);
        assertThat(s.penalty()).isEqualTo(new BigDecimal("986.30"));
        // A normal vacating carries no pull-out charge.
        assertThat(s.pullout()).isEqualByComparingTo("0");
    }

    @Test
    void zeroPenaltyDaysSwitchesTheRuleOff() {
        assertThat(normal(EXPIRY.minusDays(5), 60, 0).basis()).isEqualTo(MoveOutPenaltyBasis.NONE);
    }

    @Test
    void aMonthIsTheDayRateTimes365Over12OnAnIrregularTerm() {
        // 1 Jan to 15 Dec 2026: 349 days at 34,900 is 100.00 a day. Rent ÷ whole months
        // (11) would say 3,172.73; the per-day rule says 100 × 365 ÷ 12 = 3,041.67.
        BigDecimal rate = ProrationEngine.dayRate(new BigDecimal("34900"), LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 12, 15));
        assertThat(rate).isEqualByComparingTo("100");
        BigDecimal monthly = MoveOutPenaltyCalculator.monthlyFromDayRate(rate);
        assertThat(monthly).isEqualTo(new BigDecimal("3041.67"));
        var b = MoveOutPenaltyCalculator.standard(MoveOutKind.EARLY_TERMINATION, LocalDate.of(2026, 9, 1),
                LocalDate.of(2026, 9, 30), LocalDate.of(2026, 12, 15), rate, monthly, MoveOutPenaltyBasis.OPTION_B,
                60, 10, 1, 2, BigDecimal.ZERO, 0);
        assertThat(b.penalty()).isEqualTo(new BigDecimal("6083.34"));
        // A whole year at 36,000 is 3,000.00 a month, as before.
        assertThat(MoveOutPenaltyCalculator.monthlyFromDayRate(DAY_RATE)).isEqualTo(new BigDecimal("3000.00"));
    }

    @Test
    void optionsAAndBAreMonthsOfRentPlusThePullOutPerCheque() {
        var a = early(MoveOutPenaltyBasis.OPTION_A, 2);
        assertThat(a.daysNotified()).isEqualTo(29);
        assertThat(a.basis()).isEqualTo(MoveOutPenaltyBasis.OPTION_A);
        assertThat(a.penaltyMonths()).isEqualTo(1);
        assertThat(a.penalty()).isEqualTo(new BigDecimal("3000.00"));
        assertThat(a.pullout()).isEqualTo(new BigDecimal("500.00"));

        var b = early(MoveOutPenaltyBasis.OPTION_B, 3);
        assertThat(b.penaltyMonths()).isEqualTo(2);
        assertThat(b.penalty()).isEqualTo(new BigDecimal("6000.00"));
        assertThat(b.pullout()).isEqualTo(new BigDecimal("750.00"));

        // No option given: option A.
        assertThat(early(null, 0).basis()).isEqualTo(MoveOutPenaltyBasis.OPTION_A);
        assertThat(early(null, 0).pullout()).isEqualByComparingTo("0");
    }
}
