package com.datagami.rentaxis.api.dto.lease.handover;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * A move of a contract's file, forward or back.
 *
 * @param fromStage    the stage the caller saw the file at; a move from any other stage is refused
 *                     (409), so two people acting on the same file cannot both move it
 * @param checkedItems the checklist keys ticked (forward moves: every item of the stage is required)
 * @param note         optional on a forward move, required on a return
 * @param notApplicableItems optional items marked "Not applicable" instead of ticked (changeset 211)
 */
public record HandoverMoveRequest(
        @NotNull HandoverStage fromStage,
        @Size(max = 20) List<@Size(max = 40) String> checkedItems,
        @Size(max = 1000) String note,
        @Size(max = 20) List<@Size(max = 40) String> notApplicableItems) {

    public HandoverMoveRequest(HandoverStage fromStage, List<String> checkedItems, String note) {
        this(fromStage, checkedItems, note, null);
    }
}
