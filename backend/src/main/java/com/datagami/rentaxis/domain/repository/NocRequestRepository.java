package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.NocRequest;
import com.datagami.rentaxis.domain.entity.enums.NocStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * NOC requests. Every query names the organisation explicitly as well as running under
 * the Hibernate tenant filter: a NOC is a release of the landlord's claim, and one read
 * across organisations would be a P0.
 */
public interface NocRequestRepository extends JpaRepository<NocRequest, UUID> {

    @Query("select n from NocRequest n where n.id = :id and n.tenantId = :tenantId")
    Optional<NocRequest> findScoped(@Param("id") UUID id, @Param("tenantId") UUID tenantId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select n from NocRequest n where n.id = :id and n.tenantId = :tenantId")
    Optional<NocRequest> findScopedForUpdate(@Param("id") UUID id, @Param("tenantId") UUID tenantId);

    @Query("select n from NocRequest n where n.lease.id = :leaseId and n.tenantId = :tenantId order by n.requestedAt desc")
    List<NocRequest> findByLease(@Param("leaseId") UUID leaseId, @Param("tenantId") UUID tenantId);

    @Query("""
            select n from NocRequest n
            where n.lease.id = :leaseId and n.tenantId = :tenantId and n.status in :statuses
            """)
    List<NocRequest> findByLeaseAndStatusIn(@Param("leaseId") UUID leaseId, @Param("tenantId") UUID tenantId,
                                            @Param("statuses") Collection<NocStatus> statuses);

    /**
     * The finance list. {@code propertyIds} narrows a property manager to their assigned
     * buildings ({@code restricted = true}); a tenant-wide role passes {@code restricted = false}.
     */
    @Query(value = """
            select n from NocRequest n join n.lease l join l.unit u join u.property p
            where n.tenantId = :tenantId
              and (:anyStatus = true or n.status in :statuses)
              and (:propertyId is null or p.id = :propertyId)
              and (:restricted = false or p.id in :propertyIds)
            order by n.requestedAt desc
            """,
            countQuery = """
            select count(n) from NocRequest n join n.lease l join l.unit u join u.property p
            where n.tenantId = :tenantId
              and (:anyStatus = true or n.status in :statuses)
              and (:propertyId is null or p.id = :propertyId)
              and (:restricted = false or p.id in :propertyIds)
            """)
    Page<NocRequest> search(@Param("tenantId") UUID tenantId,
                            @Param("anyStatus") boolean anyStatus,
                            @Param("statuses") Collection<NocStatus> statuses,
                            @Param("propertyId") UUID propertyId,
                            @Param("restricted") boolean restricted,
                            @Param("propertyIds") Collection<UUID> propertyIds,
                            Pageable pageable);
}
