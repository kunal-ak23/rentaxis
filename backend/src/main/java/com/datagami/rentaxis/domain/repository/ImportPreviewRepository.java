package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.ImportPreview;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface ImportPreviewRepository extends JpaRepository<ImportPreview, UUID> {

    /** The preview, scoped by the tenant explicitly (the import executor's thread has no filter). */
    Optional<ImportPreview> findByIdAndTenantId(UUID id, UUID tenantId);

    /** The same, holding the row: Approve and Cancel serialise on it, so a double click imports once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ImportPreview p where p.id = :id and p.tenantId = :tenantId")
    Optional<ImportPreview> lockByIdAndTenantId(@Param("id") UUID id, @Param("tenantId") UUID tenantId);

    /** Housekeeping when an organisation starts a new preview: its own expired rows go. */
    @Modifying
    @Query("delete from ImportPreview p where p.tenantId = :tenantId and p.expiresAt < :before")
    int deleteExpired(@Param("tenantId") UUID tenantId, @Param("before") Instant before);

    /**
     * The scheduled purge ({@code ImportPreviewPurgeJob}): every organisation's expired
     * rows, file bytes and all. Deliberately not tenant-scoped: it runs with no tenant
     * in context and touches only rows past their {@code expires_at}.
     */
    @Modifying
    @org.springframework.transaction.annotation.Transactional
    @Query("delete from ImportPreview p where p.expiresAt < :before")
    int deleteAllExpired(@Param("before") Instant before);

    /** The organisation's previews still open (running or waiting for Approve) and not yet expired. */
    @Query("select count(p) from ImportPreview p where p.tenantId = :tenantId and p.expiresAt >= :now"
            + " and p.status in (com.datagami.rentaxis.domain.entity.ImportPreview.Status.PREVIEWING,"
            + " com.datagami.rentaxis.domain.entity.ImportPreview.Status.READY)")
    long countOpen(@Param("tenantId") UUID tenantId, @Param("now") Instant now);
}
