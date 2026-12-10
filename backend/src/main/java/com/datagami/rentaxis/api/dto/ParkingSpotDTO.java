package com.datagami.rentaxis.api.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record ParkingSpotDTO(
        UUID id,
        UUID propertyId,
        String spotNumber,
        String level,
        List<String> photoUrls,
        boolean covered,
        boolean active,
        List<UUID> buildingIds,
        boolean held,
        long pendingCount,
        Instant createdAt,
        Instant updatedAt,
        /* F14-50 */ String feeType,
        java.math.BigDecimal feeAmount,
        /* Attached parking (changeset 175): the unit this bay is allocated to; null = bookable. */
        UUID attachedUnitId,
        String attachedUnitNumber,
        String attachedBuildingName,
        /* changeset 192 */ UUID incomeAccountId,
        /* changeset 198: bay types */ boolean handicap,
        boolean visitor,
        boolean evCharging,
        /* changeset 211: the vehicle using an attached bay; printed on the unit's contract */ String vehiclePlate) {
    public ParkingSpotDTO(UUID id, UUID propertyId, String spotNumber, String level, List<String> photoUrls,
                          boolean covered, boolean active, List<UUID> buildingIds, boolean held, long pendingCount,
                          Instant createdAt, Instant updatedAt, String feeType, java.math.BigDecimal feeAmount,
                          UUID attachedUnitId, String attachedUnitNumber, String attachedBuildingName,
                          UUID incomeAccountId, boolean handicap, boolean visitor, boolean evCharging) {
        this(id, propertyId, spotNumber, level, photoUrls, covered, active, buildingIds, held, pendingCount,
                createdAt, updatedAt, feeType, feeAmount, attachedUnitId, attachedUnitNumber, attachedBuildingName,
                incomeAccountId, handicap, visitor, evCharging, null);
    }

    public ParkingSpotDTO(UUID id, UUID propertyId, String spotNumber, String level, List<String> photoUrls,
                          boolean covered, boolean active, List<UUID> buildingIds, boolean held, long pendingCount,
                          Instant createdAt, Instant updatedAt, String feeType, java.math.BigDecimal feeAmount,
                          UUID attachedUnitId, String attachedUnitNumber, String attachedBuildingName,
                          UUID incomeAccountId) {
        this(id, propertyId, spotNumber, level, photoUrls, covered, active, buildingIds, held, pendingCount,
                createdAt, updatedAt, feeType, feeAmount, attachedUnitId, attachedUnitNumber, attachedBuildingName,
                incomeAccountId, false, false, false);
    }

    public ParkingSpotDTO(UUID id,
        UUID propertyId,
        String spotNumber,
        String level,
        List<String> photoUrls,
        boolean covered,
        boolean active,
        List<UUID> buildingIds,
        boolean held,
        long pendingCount,
        Instant createdAt,
        Instant updatedAt,
        String feeType,
        java.math.BigDecimal feeAmount) {
        this(id, propertyId, spotNumber, level, photoUrls, covered, active, buildingIds, held, pendingCount,
                createdAt, updatedAt, feeType, feeAmount, null, null, null, null);
    }

    public ParkingSpotDTO(UUID id,
        UUID propertyId,
        String spotNumber,
        String level,
        List<String> photoUrls,
        boolean covered,
        boolean active,
        List<UUID> buildingIds,
        boolean held,
        long pendingCount,
        Instant createdAt,
        Instant updatedAt) {
        this(id, propertyId, spotNumber, level, photoUrls, covered, active, buildingIds, held, pendingCount, createdAt, updatedAt, "FREE", java.math.BigDecimal.ZERO);
    }

}
