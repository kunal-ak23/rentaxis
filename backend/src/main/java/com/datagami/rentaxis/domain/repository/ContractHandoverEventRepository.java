package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.ContractHandoverEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

/** A contract file's moves, oldest first. Binds {@code tenantId} itself, as {@link ContractHandoverRepository} does. */
public interface ContractHandoverEventRepository extends JpaRepository<ContractHandoverEvent, UUID> {

    @Query("""
        select e from ContractHandoverEvent e
        where e.tenantId = :tenantId and e.leaseId = :leaseId
        order by e.movedAt asc, e.id asc
        """)
    List<ContractHandoverEvent> history(@Param("tenantId") UUID tenantId, @Param("leaseId") UUID leaseId);
}
