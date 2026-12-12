package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.BookingRequestStatus;
import com.datagami.rentaxis.domain.entity.enums.BookingResourceType;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * A renter's request for an amenity or a parking spot. Exactly one of
 * {@code amenityId}/{@code parkingSpotId} is non-null (DB CHECK enforces it).
 * {@code propertyId} is always derived server-side from the resource.
 */
@Entity
@Table(name = "booking_requests")
@Getter
@Setter
public class BookingRequest extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "property_id", nullable = false)
    private UUID propertyId;

    @Enumerated(EnumType.STRING)
    @Column(name = "resource_type", nullable = false, length = 20)
    private BookingResourceType resourceType;

    @Column(name = "amenity_id")
    private UUID amenityId;

    @Column(name = "parking_spot_id")
    private UUID parkingSpotId;

    @Column(name = "unit_id", nullable = false)
    private UUID unitId;

    /** Null only on a contract's own reservation ({@link #leaseId}): the tenant may have no portal login. */
    @Column(name = "renter_user_id")
    private UUID renterUserId;

    /**
     * Changeset 219: the contract this APPROVED booking reserves an additional bay for.
     * It is written and removed only by {@code ContractParkingService} from the
     * contract's lines; the booking screens may not cancel or release it.
     */
    @Column(name = "lease_id")
    private UUID leaseId;

    @Column(columnDefinition = "text")
    private String note;

    @Column(name = "preferred_date")
    private LocalDate preferredDate;

    /** End of a requested parking period. Amenities use the time window below. */
    @Column(name = "preferred_end_date")
    private LocalDate preferredEndDate;

    /** Optional requested time window on {@link #preferredDate}. Both values
     * are present together, or both absent for legacy / date-only requests. */
    @Column(name = "preferred_start_time")
    private LocalTime preferredStartTime;

    @Column(name = "preferred_end_time")
    private LocalTime preferredEndTime;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private BookingRequestStatus status = BookingRequestStatus.PENDING;

    @Column(name = "admin_note", columnDefinition = "text")
    private String adminNote;

    @Column(name = "decided_by_user_id")
    private UUID decidedByUserId;

    @Column(name = "decided_at")
    private Instant decidedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    public void onPreUpdate() {
        this.updatedAt = Instant.now();
    }

    /** F14-50: the fee quoted when the renter asked (what the portal showed them). */
    @Column(name = "fee_amount", nullable = false, precision = 14, scale = 2)
    private java.math.BigDecimal feeAmount = java.math.BigDecimal.ZERO;

    /** F14-50: the BOOKING_FEE charge raised on approval. */
    @Column(name = "charge_id")
    private UUID chargeId;

    /**
     * Spec 2026-11-19 §6: the fee type and unit amount the fee was quoted on, so an early
     * release credits the unused part at the price charged, not the bay's price today.
     * Null on bookings made before the snapshot existed (their release credits nothing).
     */
    @Column(name = "fee_type", length = 16)
    private String feeType;

    @Column(name = "fee_unit_amount", precision = 14, scale = 2)
    private java.math.BigDecimal feeUnitAmount;
}
