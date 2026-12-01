package com.datagami.rentaxis.api.dto;

/**
 * Demo feedback 2026-09-29: the parking counts on a property's Overview, in one
 * round trip instead of paging every spot. {@code total} is the active spots,
 * {@code assigned} the active ones held by an approved booking, {@code free}
 * the rest; {@code inactive} (deactivated spots) is reported apart and in none
 * of the other three. {@code attached} (changeset 175) is the active spots allocated
 * to a unit: never bookable, so never free, and not in {@code assigned}.
 *
 * <p>Changeset 198: {@code handicap}, {@code visitor} and {@code evCharging} count the
 * active bays carrying each type (a bay can be in several). Visitor bays are not
 * bookable, so an unattached visitor bay is never free.</p>
 */
public record ParkingSummaryDTO(long total, long assigned, long free, long inactive, long attached,
                                long handicap, long visitor, long evCharging) {
    public ParkingSummaryDTO(long total, long assigned, long free, long inactive, long attached) {
        this(total, assigned, free, inactive, attached, 0, 0, 0);
    }

    public ParkingSummaryDTO(long total, long assigned, long free, long inactive) {
        this(total, assigned, free, inactive, 0);
    }
}
