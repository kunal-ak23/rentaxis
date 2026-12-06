package com.datagami.rentaxis.api.dto.lease.handover;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** One move of a contract's file: from, to, forward ({@code ADVANCE}) or back ({@code RETURN}), what was ticked, who and when. */
public record HandoverEventView(
        UUID id,
        HandoverStage fromStage,
        HandoverStage toStage,
        String action,
        String note,
        List<String> checkedItems,
        UUID movedBy,
        String movedByName,
        Instant movedAt) {
}
