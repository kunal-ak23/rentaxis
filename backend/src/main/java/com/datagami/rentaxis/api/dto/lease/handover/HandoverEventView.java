package com.datagami.rentaxis.api.dto.lease.handover;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * One move of a contract's file: from, to, forward ({@code ADVANCE}) or back ({@code RETURN}), what was ticked, who and when.
 * {@code systemNote} is a reserved key for an entry no person made ({@code FILED_BEFORE_TRACKING}: the file was marked
 * filed when tracking went live); {@code movedBy} is then null.
 */
public record HandoverEventView(
        UUID id,
        HandoverStage fromStage,
        HandoverStage toStage,
        String action,
        String note,
        List<String> checkedItems,
        UUID movedBy,
        String movedByName,
        Instant movedAt,
        String systemNote,
        /* changeset 211: optional items marked "Not applicable" on this move */ List<String> notApplicableItems) {
}
