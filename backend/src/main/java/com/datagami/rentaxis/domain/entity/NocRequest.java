package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.NocReason;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;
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

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * A request for a No Objection Certificate on a contract (changeset 201). See
 * {@code NocService} for the rules: the balance gate at every step and three
 * different people for request, check and approval.
 */
@Entity
@Table(name = "noc_requests")
@Getter
@Setter
public class NocRequest extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private NocStatus status = NocStatus.REQUESTED;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private NocReason reason;

    @Column(name = "move_out_date")
    private LocalDate moveOutDate;

    @Column(columnDefinition = "text")
    private String notes;

    @Column(name = "requested_by", nullable = false)
    private UUID requestedBy;

    @Column(name = "requested_by_name")
    private String requestedByName;

    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt;

    @Column(name = "checked_by")
    private UUID checkedBy;

    @Column(name = "checked_by_name")
    private String checkedByName;

    @Column(name = "checked_at")
    private Instant checkedAt;

    @Column(name = "check_note", columnDefinition = "text")
    private String checkNote;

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

    /** The step the request was refused at: REQUESTED (by the checker) or CHECKED (by the approver). */
    @Enumerated(EnumType.STRING)
    @Column(name = "rejected_stage", length = 20)
    private NocStatus rejectedStage;

    @Column(name = "rejection_reason", columnDefinition = "text")
    private String rejectionReason;

    /** Revocation of an issued NOC (changeset 206): who, when and why. */
    @Column(name = "revoked_by")
    private UUID revokedBy;

    @Column(name = "revoked_by_name")
    private String revokedByName;

    @Column(name = "revoked_at")
    private Instant revokedAt;

    @Column(name = "revocation_reason", columnDefinition = "text")
    private String revocationReason;

    /** Optimistic guard on top of the row lock every step takes (changeset 206). */
    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "noc_number", length = 40)
    private String nocNumber;

    @Column(name = "issued_on")
    private LocalDate issuedOn;

    @Column(name = "document_id")
    private UUID documentId;

    /** The security letter's {@code yyyy/mm/nnn} reference, assigned at its first generation (changeset 213). */
    @Column(name = "security_letter_ref", length = 20)
    private String securityLetterRef;

    /** The day the letter was numbered: printed on it, and the reference's year and month. */
    @Column(name = "security_letter_issued_on")
    private LocalDate securityLetterIssuedOn;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @PreUpdate
    void touch() {
        updatedAt = Instant.now();
    }
}
