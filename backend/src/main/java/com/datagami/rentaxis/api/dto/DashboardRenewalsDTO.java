package com.datagami.rentaxis.api.dto;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's "Leasing &amp; renewals" tab (client meeting, 16 Dec 2026): the contracts ending in {@code [from, to]}
 * (today to today + {@code days}) by where their renewal stands, overall, per property manager and per building.
 *
 * <p>There is no renewal-notice record yet. {@code pendingNotice} counts, for now, the contracts ending in
 * {@code [noticeFrom, noticeTo]} (90 to 100 days ahead) still {@code pending}: no renewal drafted and no "not
 * renewing" signal.</p>
 */
public record DashboardRenewalsDTO(int days, LocalDate from, LocalDate to, LocalDate noticeFrom, LocalDate noticeTo,
                                   Counts totals, List<Manager> managers, List<Building> buildings) {

    /**
     * One state each, in this order: {@code renewed} (a renewal posted), {@code drafted} (a renewal drafted, not yet
     * posted), {@code notRenewing} (the "Not renewing" mark, a notice to vacate or the renter's "Move out"), else
     * {@code pending}.
     */
    public record Counts(int total, int renewed, int drafted, int notRenewing, int pending, int pendingNotice) {
    }

    /**
     * A property manager assigned to the buildings of the contracts counted ({@code user_property_assignments}). A
     * building with two managers counts under both; {@code userId} null is the buildings with none.
     */
    public record Manager(UUID userId, String name, Counts counts) {
    }

    public record Building(UUID propertyId, String nameEn, String nameAr, Counts counts) {
    }
}
