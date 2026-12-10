package com.datagami.rentaxis.api.dto;

import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Patch semantics: null = unchanged; non-null buildingIds replaces the scope set.
 *
 * <p>Attached parking (changeset 175): {@code setAttachment = true} also sets the bay's
 * unit to {@code attachedUnitId} (null = detach) in the same transaction as the rest
 * of the edit, so a refused part leaves the bay exactly as it was. Absent or false
 * leaves the attachment alone.</p>
 *
 * <p>Income account (changeset 192): null {@code incomeAccountId} = unchanged;
 * {@code clearIncomeAccount = true} clears it.</p>
 *
 * <p>Bay types (changeset 198): null {@code handicap}, {@code visitor} or {@code evCharging}
 * = unchanged.</p>
 *
 * <p>Vehicle plate (changeset 211): null = unchanged, blank = cleared. Only an attached
 * bay carries one; it is printed on the attached unit's contract.</p>
 */
public record ParkingSpotUpdateRequest(
        @Size(max = 32) String spotNumber,
        @Size(max = 32) String level,
        Boolean covered,
        Boolean active,
        List<UUID> buildingIds,
        /* F14-50 */ String feeType,
        @com.datagami.rentaxis.api.validation.Money java.math.BigDecimal feeAmount,
        Boolean setAttachment,
        UUID attachedUnitId,
        UUID incomeAccountId,
        Boolean clearIncomeAccount,
        /* changeset 198: bay types, null = unchanged */ Boolean handicap,
        Boolean visitor,
        Boolean evCharging,
        /* changeset 211: null = unchanged, blank = clear; only on an attached bay */ @Size(max = 32) String vehiclePlate) {
    public ParkingSpotUpdateRequest(String spotNumber, String level, Boolean covered, Boolean active,
                                    List<UUID> buildingIds, String feeType, java.math.BigDecimal feeAmount,
                                    Boolean setAttachment, UUID attachedUnitId, UUID incomeAccountId,
                                    Boolean clearIncomeAccount, Boolean handicap, Boolean visitor, Boolean evCharging) {
        this(spotNumber, level, covered, active, buildingIds, feeType, feeAmount, setAttachment, attachedUnitId,
                incomeAccountId, clearIncomeAccount, handicap, visitor, evCharging, null);
    }
    public ParkingSpotUpdateRequest(String spotNumber, String level, Boolean covered, Boolean active,
                                    List<UUID> buildingIds, String feeType, java.math.BigDecimal feeAmount,
                                    Boolean setAttachment, UUID attachedUnitId, UUID incomeAccountId,
                                    Boolean clearIncomeAccount) {
        this(spotNumber, level, covered, active, buildingIds, feeType, feeAmount, setAttachment, attachedUnitId,
                incomeAccountId, clearIncomeAccount, null, null, null, null);
    }
    public ParkingSpotUpdateRequest(@Size(max = 32) String spotNumber,
        @Size(max = 32) String level,
        Boolean covered,
        Boolean active,
        List<UUID> buildingIds,
        String feeType,
        java.math.BigDecimal feeAmount,
        Boolean setAttachment,
        UUID attachedUnitId) {
        this(spotNumber, level, covered, active, buildingIds, feeType, feeAmount, setAttachment, attachedUnitId, null, null, null, null, null, null);
    }
    public ParkingSpotUpdateRequest(@Size(max = 32) String spotNumber,
        @Size(max = 32) String level,
        Boolean covered,
        Boolean active,
        List<UUID> buildingIds,
        String feeType,
        java.math.BigDecimal feeAmount) {
        this(spotNumber, level, covered, active, buildingIds, feeType, feeAmount, null, null, null, null, null, null, null, null);
    }
    public ParkingSpotUpdateRequest(@Size(max = 32) String spotNumber,
        @Size(max = 32) String level,
        Boolean covered,
        Boolean active,
        List<UUID> buildingIds) {
        this(spotNumber, level, covered, active, buildingIds, null, null, null, null, null, null, null, null, null, null);
    }

}
