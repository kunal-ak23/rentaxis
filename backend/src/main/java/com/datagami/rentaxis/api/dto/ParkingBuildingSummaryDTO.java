package com.datagami.rentaxis.api.dto;

import java.util.UUID;

/**
 * Client demo 2026-12-01: one building's parking counts on the Parking tab. A null
 * {@code buildingId} is the row for bays scoped to all towers and not attached.
 * {@code total} is the active bays; {@code attached} those allocated to a unit;
 * {@code available} the bookable ones free today (not attached, not a visitor bay,
 * not held by an approved booking); the three type counts may overlap.
 */
public record ParkingBuildingSummaryDTO(UUID buildingId, String buildingName, long total, long attached,
                                        long available, long handicap, long visitor, long evCharging) {
}
