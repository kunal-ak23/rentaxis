package com.datagami.rentaxis.domain.entity;

import com.datagami.rentaxis.domain.entity.enums.DocumentType;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.util.UUID;

@Entity
@Table(name = "lease_documents")
@Getter
@Setter
public class LeaseDocument extends BaseTenantEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.AUTO)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "lease_id", nullable = false)
    private Lease lease;

    @Column(name = "document_url", nullable = false)
    private String documentUrl;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private DocumentType type;

    /** PR #359 R1: when the document was made — a renter sees their side of an assignment only. */
    /** Changeset 219: a parking contract's number and bay, e.g. "12-P1 · B-07"; null on other documents. */
    @Column(name = "reference", length = 64)
    private String reference;

    @Column(name = "created_at", nullable = false, updatable = false)
    private java.time.Instant createdAt = java.time.Instant.now();
}
