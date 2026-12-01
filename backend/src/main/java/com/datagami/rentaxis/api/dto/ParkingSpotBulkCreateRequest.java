package com.datagami.rentaxis.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Creates one spot per entry in spotNumbers, all sharing level/covered/buildingIds
 * and, when attachedUnitId is given (changeset 175), all allocated to that unit.
 */
public record ParkingSpotBulkCreateRequest(
        UUID propertyId,
        List<@NotBlank @Size(max = 32) String> spotNumbers,
        @Size(max = 32) String level,
        Boolean covered,
        List<UUID> buildingIds,
        UUID attachedUnitId,
        /* changeset 198: bay types for every bay created, null = false */ Boolean handicap,
        Boolean visitor,
        Boolean evCharging) {

    public ParkingSpotBulkCreateRequest(UUID propertyId, List<String> spotNumbers, String level, Boolean covered,
                                        List<UUID> buildingIds, UUID attachedUnitId) {
        this(propertyId, spotNumbers, level, covered, buildingIds, attachedUnitId, null, null, null);
    }

    public ParkingSpotBulkCreateRequest(UUID propertyId, List<String> spotNumbers, String level, Boolean covered,
                                        List<UUID> buildingIds) {
        this(propertyId, spotNumbers, level, covered, buildingIds, null, null, null, null);
    }
}
