package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.LeaseSettlement;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface LeaseSettlementRepository extends JpaRepository<LeaseSettlement, UUID> {
    Optional<LeaseSettlement> findByLeaseId(UUID leaseId);

    /**
     * Plan A7 review: the settlement row, locked for write. The lock a refund
     * voucher's post takes ({@code VoucherService.post}), so applying the deposit
     * after finalise and paying it out cannot both take the same refund.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from LeaseSettlement s where s.id = :id")
    Optional<LeaseSettlement> findByIdForUpdate(@Param("id") UUID id);
}
