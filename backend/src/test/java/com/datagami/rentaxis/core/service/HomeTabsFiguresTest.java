package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardChequeReturnsDTO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** Cheque returns' "collected" (PR #562 review): opening + returned - outstanding, never below zero. */
class HomeTabsFiguresTest {

    @Test
    void collectedIsTheRollForward() {
        assertThat(HomeTabsService.FiguresBuilder.collected(new BigDecimal("12000"), new BigDecimal("18000"),
                new BigDecimal("25000"))).isEqualByComparingTo("5000");
    }

    @Test
    void collectedIsNeverNegativeWhenTheOpeningIsSmallerThanWhatIsOutstanding() {
        // A returned cheque's open amount grew (the contract's receivable rose from another debt): 1,000 opening,
        // nothing returned in the period, 4,000 outstanding.
        assertThat(HomeTabsService.FiguresBuilder.collected(new BigDecimal("1000"), BigDecimal.ZERO,
                new BigDecimal("4000"))).isEqualByComparingTo("0");

        HomeTabsService.FiguresBuilder b = new HomeTabsService.FiguresBuilder();
        b.add(new BigDecimal("1000"), null, new BigDecimal("4000"), 120, null);
        DashboardChequeReturnsDTO.Figures f = b.figures();
        assertThat(f.collectedAmount()).isEqualByComparingTo("0");
        assertThat(f.openingAmount()).isEqualByComparingTo("1000");
        assertThat(f.outstandingAmount()).isEqualByComparingTo("4000");
        assertThat(f.ageing().d90plus().amount()).isEqualByComparingTo("4000");
    }
}
