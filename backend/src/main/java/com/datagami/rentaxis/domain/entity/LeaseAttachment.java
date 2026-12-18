package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "lease_attachments")
@Getter
@Setter
public class LeaseAttachment extends BaseTenantEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    @Column(nullable = false)
    private String name;

    @Column(name = "file_url", nullable = false)
    private String fileUrl;

    @Column(name = "file_type")
    private String fileType;

    @Column(name = "file_size")
    private Long fileSize;

    @Column(name = "uploaded_at")
    private Instant uploadedAt = Instant.now();

    /** The move-out case this clearance document belongs to (changeset 234); null on every other file. */
    @Column(name = "move_out_case_id")
    private java.util.UUID moveOutCaseId;

    /** Which clearance document it is (DEWA, gas, inspection report, other); null when not a clearance document. */
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @Column(name = "clearance_kind", length = 30)
    private com.datagami.rentaxis.domain.entity.enums.ClearanceDocumentKind clearanceKind;
}
