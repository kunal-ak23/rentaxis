package com.datagami.rentaxis.domain.entity.enums;

/** What the standard move-out penalty was computed from. */
public enum MoveOutPenaltyBasis {
    /** Normal vacating with enough notice: no penalty. */
    NONE,
    /** Normal vacating with less notice than the threshold: N days' rent at the day rate. */
    SHORT_NOTICE,
    /** Early termination, option A (default one month's rent). */
    OPTION_A,
    /** Early termination, option B (default two months' rent). */
    OPTION_B
}
