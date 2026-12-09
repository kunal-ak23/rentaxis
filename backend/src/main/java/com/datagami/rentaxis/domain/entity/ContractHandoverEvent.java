package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * One move of a contract's paper file (changeset 202): from which stage to which, forward or
 * returned, the items ticked, the note, and who moved it when. Append-only.
 *
 * <p>{@code movedByName} is a snapshot of the mover's display name, so the history still
 * reads after the account is deleted ({@code movedBy} has no foreign key for the same
 * reason: account deletion must not be blocked by, or rewrite, a file's history).</p>
 */
@Entity
@Table(name = "contract_handover_events")
@Getter
@Setter
public class ContractHandoverEvent extends BaseTenantEntity {

    /** A forward move, or a return to the stage before with a note. */
    public enum Action { ADVANCE, RETURN }

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @Column(name = "lease_id", nullable = false)
    private UUID leaseId;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_stage", nullable = false, length = 30)
    private HandoverStage fromStage;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_stage", nullable = false, length = 30)
    private HandoverStage toStage;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private Action action;

    @Column(columnDefinition = "TEXT")
    private String note;

    /** The checklist keys ticked for this move (forward moves; empty on a return). */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "checked_items", columnDefinition = "jsonb", nullable = false)
    private List<String> checkedItems = new ArrayList<>();

    /**
     * Changeset 211: the optional checklist keys this move marked "Not applicable" (today only
     * {@code THIRD_PARTY_DECLARATION}). Never also in {@link #checkedItems}; empty on every
     * older event.
     */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.JSON)
    @Column(name = "not_applicable_items", columnDefinition = "jsonb", nullable = false)
    private List<String> notApplicableItems = new ArrayList<>();

    @Column(name = "moved_by")
    private UUID movedBy;

    @Column(name = "moved_by_name", length = 200)
    private String movedByName;

    /**
     * Changeset 207: a reserved key for an entry no person made (today only
     * {@code FILED_BEFORE_TRACKING}, the go-live backfill). The web translates it; null for every
     * move someone made.
     */
    @Column(name = "system_note", length = 40)
    private String systemNote;

    @Column(name = "moved_at", nullable = false)
    private Instant movedAt = Instant.now();
}
