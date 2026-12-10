package com.datagami.rentaxis.domain.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * One dry run of an import (changeset 215, ruling 10 Dec 2026): the uploaded file,
 * kept between the preview and the Approve, the plan the preview showed, and its
 * fingerprint. See {@code ImportPreviewService}.
 */
@Entity
@Table(name = "import_previews")
@Getter
@Setter
public class ImportPreview extends BaseTenantEntity {

    public enum Kind { PORTFOLIO, CUTOVER, UNITS_CSV }

    public enum Status { PREVIEWING, READY, APPROVED, CANCELLED, STALE, FAILED }

    @Id
    private UUID id = UUID.randomUUID();

    @Column(nullable = false, length = 16)
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    private Kind kind;

    @Column(nullable = false, length = 16)
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    private Status status = Status.PREVIEWING;

    @Column(name = "file_name")
    private String fileName;

    @Column(name = "file_bytes")
    private byte[] fileBytes;

    @Column(name = "property_id")
    private UUID propertyId;

    @Column(name = "building_id")
    private UUID buildingId;

    @Column(name = "import_job_id")
    private UUID importJobId;

    @Column(name = "plan_fingerprint", length = 64)
    private String planFingerprint;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "preview", columnDefinition = "jsonb")
    private String preview;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "result", columnDefinition = "jsonb")
    private String result;

    @Column(name = "created_by")
    private UUID createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "approved_by")
    private UUID approvedBy;

    @jakarta.persistence.PrePersist
    @Override
    public void onPrePersist() {
        super.onPrePersist();
        if (createdAt == null) createdAt = Instant.now();
    }
}
