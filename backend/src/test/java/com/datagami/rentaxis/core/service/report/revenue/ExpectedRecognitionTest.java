package com.datagami.rentaxis.core.service.report.revenue;

import com.datagami.rentaxis.core.service.recognition.ProrationEngine;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionQueries.Segment;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The per-day rule's "expected recognised to date", on the spec's reference fixture (§8.2). */
class ExpectedRecognitionTest {

    static final UUID LEASE = UUID.randomUUID();
    static final LocalDate FROM = D("2026-09-24");
    static final LocalDate TO = D("2027-09-23");
    static final BigDecimal RENT = new BigDecimal("51000");

    static Segment live() {
        return new Segment(LEASE, FROM, TO, RENT, ProrationEngine.dayRate(RENT, FROM, TO), "ACTIVE", null, null);
    }

    @Test
    void countsWholeMonthsEndedByTheDayByTheSpecTable() {
        assertThat(through(List.of(live()), "2026-09-29")).isEqualByComparingTo("0.00");
        assertThat(through(List.of(live()), "2026-09-30")).isEqualByComparingTo("978.08");
        // Mid-month: October is not recognised until its last day.
        assertThat(through(List.of(live()), "2026-10-15")).isEqualByComparingTo("978.08");
        assertThat(through(List.of(live()), "2026-10-31")).isEqualByComparingTo("5309.59");
        assertThat(through(List.of(live()), "2027-02-28")).isEqualByComparingTo("22076.72");
        // The last period absorbs the rounding: the whole rent, exactly.
        assertThat(through(List.of(live()), "2027-09-23")).isEqualByComparingTo("51000.00");
        assertThat(through(List.of(live()), "2030-01-01")).isEqualByComparingTo("51000.00");
    }

    @Test
    void aTerminatedSegmentEarnsItsOriginalMonthsThenTheCutMonth() {
        // Terminated on 15 Feb 2027: 145 days at 139.726027 = 20,260.27.
        BigDecimal earned = ProrationEngine.earnedThrough(RENT, FROM, TO, D("2027-02-15"));
        Segment cut = new Segment(LEASE, FROM, D("2027-02-15"), earned, ProrationEngine.dayRate(RENT, FROM, TO),
                "TRUNCATED", RENT, TO);
        assertThat(earned).isEqualByComparingTo("20260.27");
        assertThat(through(List.of(cut), "2027-01-31")).isEqualByComparingTo("18164.39");
        assertThat(through(List.of(cut), "2027-02-15")).isEqualByComparingTo("20260.27");
        assertThat(through(List.of(cut), "2027-12-31")).isEqualByComparingTo("20260.27");
    }

    @Test
    void anAmendmentCatchUpCountsOnTheAmendmentDayAndThePreviousOwnersDaysNever() {
        Segment catchUp = new Segment(LEASE, D("2026-09-24"), D("2026-12-14"), new BigDecimal("-120.50"),
                BigDecimal.ZERO, "TRUNCATED", null, null);
        assertThat(through(List.of(catchUp), "2026-12-14")).isEqualByComparingTo("0.00");
        assertThat(through(List.of(catchUp), "2026-12-15")).isEqualByComparingTo("-120.50");

        Segment theirs = new Segment(LEASE, D("2026-09-24"), D("2026-10-31"), new BigDecimal("5309.59"),
                BigDecimal.ZERO, "TRUNCATED", null, null);
        assertThat(ExpectedRecognition.through(List.of(theirs), D("2026-09-01"), null, D("2026-11-01"), D("2027-01-01")))
                .isEqualByComparingTo("0.00");
    }

    @Test
    void aBackdatedContractsFoldedMonthsCountOnTheCatchUpDay() {
        // Posted on 10 Dec 2026 with income from December: Sep–Nov are recognised on the contract date.
        LocalDate contract = D("2026-12-10");
        LocalDate incomeFrom = D("2026-12-01");
        assertThat(ExpectedRecognition.through(List.of(live()), contract, incomeFrom, null, D("2026-11-30")))
                .isEqualByComparingTo("0.00");
        assertThat(ExpectedRecognition.through(List.of(live()), contract, incomeFrom, null, D("2026-12-10")))
                .isEqualByComparingTo("9501.37");
        assertThat(ExpectedRecognition.through(List.of(live()), contract, incomeFrom, null, D("2026-12-31")))
                .isEqualByComparingTo("13832.88");
        // Income from a month before the contract's: the catch-up is that month's end.
        assertThat(ExpectedRecognition.catchUpOn(contract, D("2026-11-01"))).isEqualTo(D("2026-11-30"));
    }

    /**
     * A segment truncated before original_amount / original_to_date were stored (both null): the engine's schedule is
     * still its original months at the stored day rate, then the cut month. 10,000 over the same year cut on 15 Feb 2027
     * is the case where re-slicing the earned amount over the shortened window drifts: October would be 849.31, the
     * engine posted 849.32.
     */
    @Test
    void aLegacyTruncatedSegmentWithoutItsOriginalWindowFollowsTheEngineToTheCent() {
        BigDecimal rent = new BigDecimal("10000");
        LocalDate cutOn = D("2027-02-15");
        BigDecimal rate = ProrationEngine.dayRate(rent, FROM, TO);
        BigDecimal earned = ProrationEngine.earnedThrough(rent, FROM, TO, cutOn);
        Segment legacy = new Segment(LEASE, FROM, cutOn, earned, rate, "TRUNCATED", null, null);
        List<ProrationEngine.Slice> engine = ProrationEngine.truncate(ProrationEngine.slice(rent, FROM, TO), rate, cutOn);

        BigDecimal posted = BigDecimal.ZERO;
        for (ProrationEngine.Slice month : engine) {
            posted = posted.add(month.amount());
            assertThat(through(List.of(legacy), month.periodEnd().toString())).as("through %s", month.periodEnd())
                    .isEqualByComparingTo(posted);
        }
        assertThat(engine.get(1).amount()).isEqualByComparingTo("849.32");
        assertThat(through(List.of(legacy), "2026-10-31")).isEqualByComparingTo("1041.10");
        assertThat(posted).isEqualByComparingTo(earned);
    }

    private static BigDecimal through(List<Segment> segments, String day) {
        return ExpectedRecognition.through(segments, D("2026-09-01"), null, null, D(day));
    }

    static LocalDate D(String s) {
        return LocalDate.parse(s);
    }
}
