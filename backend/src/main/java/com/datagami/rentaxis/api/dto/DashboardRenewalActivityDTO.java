package com.datagami.rentaxis.api.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Home's renewal activity (client meeting, 16 Dec 2026): who drafted each renewal and who posted it, for the renewals
 * drafted or posted between {@code from} and {@code to} (Dubai days, inclusive), and who marked contracts "not
 * renewing" in that time. The source is the renewal's "drafted" event ({@code lease_events}, its creator) and its
 * posting stamp ({@code leases.posted_by}); a renewal brought in by an import has no "drafted" event and is left out.
 *
 * @param items the renewals, latest first, at most {@code MAX_ITEMS}; {@code truncated} when there were more
 */
public record DashboardRenewalActivityDTO(LocalDate from, LocalDate to, List<User> users, List<Item> items,
                                          boolean truncated) {

    public static final int MAX_ITEMS = 200;

    /** One user's part in the period: renewals drafted, renewals posted, contracts marked "not renewing". */
    public record User(UUID userId, String name, int drafted, int posted, int markedNotRenewing) {
    }

    public record Item(UUID leaseId, UUID renewedFromLeaseId, String status, String contractNo, String unitNumber,
                       UUID propertyId, String propertyNameEn, String propertyNameAr,
                       Instant draftedAt, UUID draftedBy, String draftedByName,
                       Instant postedAt, UUID postedBy, String postedByName) {
    }
}
