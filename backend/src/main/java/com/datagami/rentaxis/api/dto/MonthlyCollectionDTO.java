package com.datagami.rentaxis.api.dto;

import java.math.BigDecimal;

/**
 * One month of the dashboard "collection vs expected" series.
 *
 * @param month     short month label, e.g. "Jun"
 * @param ym        year-month key, e.g. "2026-06" (stable for sorting/keys)
 * @param expected  total scheduled amount due in the month (by dueDate)
 * @param collected total amount received against that month's dues
 *                  (status COLLECTED / DEPOSITED / CLEARED)
 * @param pending   the month's rows still to clear — REGISTERED, DEPOSITED or
 *                  ONLINE_PENDING, dated in the month: the "Pending this month" card's
 *                  own basis, so its sparkline plots the same figure
 */
public record MonthlyCollectionDTO(String month, String ym, BigDecimal expected, BigDecimal collected, BigDecimal pending) {

    /** Without the pending figure (zero). */
    public MonthlyCollectionDTO(String month, String ym, BigDecimal expected, BigDecimal collected) {
        this(month, ym, expected, collected, BigDecimal.ZERO);
    }
}
