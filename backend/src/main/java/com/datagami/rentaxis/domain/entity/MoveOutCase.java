package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import com.datagami.rentaxis.domain.entity.enums.MoveOutKind;
import com.datagami.rentaxis.domain.entity.enums.MoveOutPenaltyBasis;
import com.datagami.rentaxis.domain.entity.enums.NoticeChannel;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A tenant leaving a contract (changeset 234; the client's vacating SOP): the notice, the
 * days notified, the standard penalty and the one applied, the cheque pull-out charge, and
 * the requester / accounts trail. See {@code MoveOutCaseService} for the rules.
 */
@Entity
@Table(name = "move_out_cases")
@Getter
@Setter
public class MoveOutCase extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private MoveOutKind kind;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private MoveOutCaseStatus status = MoveOutCaseStatus.DRAFT;

    @Column(name = "notice_date", nullable = false)
    private LocalDate noticeDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "notice_channel", nullable = false, length = 20)
    private NoticeChannel noticeChannel;

    @Column(name = "requested_move_out_date", nullable = false)
    private LocalDate requestedMoveOutDate;

    /** The contract's end date when the case was last computed. */
    @Column(name = "expiry_date", nullable = false)
    private LocalDate expiryDate;

    /** Normal vacating: expiry − notice date. Early termination: requested move-out − notice date. */
    @Column(name = "days_notified", nullable = false)
    private int daysNotified;

    /** The settings the figures were computed with, so a later settings change does not restate them. */
    @Column(name = "threshold_days")
    private Integer thresholdDays;

    @Column(name = "penalty_days")
    private Integer penaltyDays;

    @Column(name = "penalty_months")
    private Integer penaltyMonths;

    /** The RENT line(s) the day rate comes from, and their window (the per-day rule). */
    @Column(name = "rent_basis", precision = 14, scale = 2)
    private BigDecimal rentBasis;

    @Column(name = "rent_basis_from")
    private LocalDate rentBasisFrom;

    @Column(name = "rent_basis_to")
    private LocalDate rentBasisTo;

    @Column(name = "day_rate", precision = 18, scale = 6)
    private BigDecimal dayRate;

    @Column(name = "monthly_rent", precision = 14, scale = 2)
    private BigDecimal monthlyRent;

    @Enumerated(EnumType.STRING)
    @Column(name = "penalty_basis", nullable = false, length = 20)
    private MoveOutPenaltyBasis penaltyBasis = MoveOutPenaltyBasis.NONE;

    @Column(name = "standard_penalty", nullable = false, precision = 14, scale = 2)
    private BigDecimal standardPenalty = BigDecimal.ZERO;

    @Column(name = "applied_penalty", nullable = false, precision = 14, scale = 2)
    private BigDecimal appliedPenalty = BigDecimal.ZERO;

    @Column(name = "penalty_override_reason", columnDefinition = "text")
    private String penaltyOverrideReason;

    @Column(name = "pdcs_returned", nullable = false)
    private int pdcsReturned;

    @Column(name = "pullout_fee_each", nullable = false, precision = 14, scale = 2)
    private BigDecimal pulloutFeeEach = BigDecimal.ZERO;

    @Column(name = "standard_pullout", nullable = false, precision = 14, scale = 2)
    private BigDecimal standardPullout = BigDecimal.ZERO;

    @Column(name = "applied_pullout", nullable = false, precision = 14, scale = 2)
    private BigDecimal appliedPullout = BigDecimal.ZERO;

    @Column(name = "pullout_override_reason", columnDefinition = "text")
    private String pulloutOverrideReason;

    @Column(columnDefinition = "text")
    private String notes;

    @Column(name = "created_by")
    private UUID createdBy;

    @Column(name = "created_by_name")
    private String createdByName;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "submitted_by")
    private UUID submittedBy;

    @Column(name = "submitted_by_name")
    private String submittedByName;

    @Column(name = "submitted_at")
    private Instant submittedAt;

    @Column(name = "approved_by")
    private UUID approvedBy;

    @Column(name = "approved_by_name")
    private String approvedByName;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "rejected_by")
    private UUID rejectedBy;

    @Column(name = "rejected_by_name")
    private String rejectedByName;

    @Column(name = "rejected_at")
    private Instant rejectedAt;

    @Column(name = "rejection_reason", columnDefinition = "text")
    private String rejectionReason;

    /** The last person who set the case's answers (create or update); may not approve it. */
    @Column(name = "last_edited_by")
    private UUID lastEditedBy;

    @Column(name = "last_edited_by_name")
    private String lastEditedByName;

    @Column(name = "cancelled_by")
    private UUID cancelledBy;

    @Column(name = "cancelled_by_name")
    private String cancelledByName;

    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    @Column(name = "cancel_reason", columnDefinition = "text")
    private String cancelReason;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }
}
