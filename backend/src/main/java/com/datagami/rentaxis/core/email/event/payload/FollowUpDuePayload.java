package com.datagami.rentaxis.core.email.event.payload;

import java.util.List;
import java.util.UUID;

/**
 * The day's digest of renewal follow-ups for one staff user in one organisation.
 * {@code userId} is the recipient (RecipientRole.USER).
 */
public record FollowUpDuePayload(
        UUID userId,
        UUID tenantId,
        String tenantName,
        String todayIso,
        int count,
        List<Item> items
) {
    /** One follow-up line. {@code overdue} marks one announced on an earlier day and still open. */
    public record Item(UUID leaseId, String unitNumber, String propertyName, String contractRef,
                       String note, String dueDateIso, boolean overdue) {}
}
