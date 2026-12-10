package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "parking_spots")
@Getter
@Setter
public class ParkingSpot extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "property_id", nullable = false)
    private UUID propertyId;

    @Column(name = "spot_number", nullable = false, length = 32)
    private String spotNumber;

    @Column(length = 32)
    private String level;

    @Column(nullable = false)
    private boolean covered = true;

    /**
     * Bay types (changeset 198, client demo 2026-12-01): an accessible bay, a bay kept
     * for visitors (never bookable by tenants), and a bay with an EV charger. Any mix.
     */
    @Column(nullable = false)
    private boolean handicap = false;

    @Column(nullable = false)
    private boolean visitor = false;

    @Column(name = "ev_charging", nullable = false)
    private boolean evCharging = false;

    /** Newline-delimited HTTPS image URLs, exposed as a gallery to renters. */
    @Column(name = "photo_urls", columnDefinition = "text")
    private String photoUrls;

    @Column(nullable = false)
    private boolean active = true;

    /**
     * Attached parking (changeset 175): the unit this bay is allocated to, or null
     * for a bookable bay. An attached bay is never bookable; the renter on that
     * unit's current contract sees it as allocated parking. The link is to the
     * unit, not a contract, so it carries over from one contract to the next.
     */
    @Column(name = "attached_unit_id")
    private UUID attachedUnitId;

    /**
     * Changeset 211 (client meeting 2026-12-07): the plate of the vehicle using an
     * attached bay, printed on the unit's contract beside the bay. Optional; it
     * belongs to the attachment, so detaching the bay or moving it to another unit
     * clears it.
     */
    @Column(name = "vehicle_plate", length = 32)
    private String vehiclePlate;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    public void onPreUpdate() {
        this.updatedAt = Instant.now();
    }

    /** F14-50: FREE, PER_BOOKING or PER_HOUR (parking: FREE or PER_BOOKING). */
    @Column(name = "fee_type", nullable = false, length = 12)
    private String feeType = "FREE";

    /** Income leaf the booking fee credits (changeset 192); null = the role default. */
    @Column(name = "income_account_id")
    private UUID incomeAccountId;

    @Column(name = "fee_amount", nullable = false, precision = 14, scale = 2)
    private java.math.BigDecimal feeAmount = java.math.BigDecimal.ZERO;
}
