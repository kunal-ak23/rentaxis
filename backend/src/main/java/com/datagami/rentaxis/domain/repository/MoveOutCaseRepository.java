package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.MoveOutCase;
import com.datagami.rentaxis.domain.entity.enums.MoveOutCaseStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Every query names the organisation as well as relying on the tenant filter. */
@Repository
public interface MoveOutCaseRepository extends JpaRepository<MoveOutCase, UUID> {

    @Query("select c from MoveOutCase c where c.id = :id and c.tenantId = :tenantId")
    Optional<MoveOutCase> findScoped(@Param("id") UUID id, @Param("tenantId") UUID tenantId);

    @Query("select c from MoveOutCase c where c.lease.id = :leaseId and c.tenantId = :tenantId "
            + "and c.status in :statuses order by c.createdAt desc")
    List<MoveOutCase> findByLeaseAndStatusIn(@Param("leaseId") UUID leaseId, @Param("tenantId") UUID tenantId,
                                             @Param("statuses") Collection<MoveOutCaseStatus> statuses);

    @Query("select c from MoveOutCase c where c.lease.id = :leaseId and c.tenantId = :tenantId order by c.createdAt desc")
    List<MoveOutCase> findByLease(@Param("leaseId") UUID leaseId, @Param("tenantId") UUID tenantId);

    @Query("select c from MoveOutCase c where c.tenantId = :tenantId and c.status in :statuses order by c.createdAt asc")
    List<MoveOutCase> findByStatusIn(@Param("tenantId") UUID tenantId,
                                     @Param("statuses") Collection<MoveOutCaseStatus> statuses);
}
