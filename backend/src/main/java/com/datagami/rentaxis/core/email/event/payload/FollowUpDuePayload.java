package com.datagami.rentaxis.core.email.event.payload;

import java.util.List;
import java.util.UUID;

/**
 * The day's digest of renewal follow-ups for one staff user in one organisation.
 * {@code userId} is the recipient (RecipientRole.USER). {@code leaseId} is set when every line
 * is on one lease, so the e-mail opens that contract rather than the dashboard.
 */
public record FollowUpDuePayload(
        UUID userId,
        UUID tenantId,
        String tenantName,
        String todayIso,
        int count,
        UUID leaseId,
        List<Item> items
) {
    /** One follow-up line. {@code overdue} marks one announced on an earlier day and still open. */
    public record Item(UUID leaseId, String unitNumber, String propertyName, String contractRef,
                       String note, String dueDateIso, boolean overdue) {}
}
