package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.ContractHandover;
import com.datagami.rentaxis.domain.entity.enums.HandoverStage;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

/**
 * Contract file handover (changeset 202). Every query binds {@code tenantId} itself: the
 * Hibernate tenant filter is only on inside a transaction, and these must not rely on it.
 */
public interface ContractHandoverRepository extends JpaRepository<ContractHandover, UUID> {

    @Query("select h from ContractHandover h where h.tenantId = :tenantId and h.lease.id = :leaseId")
    Optional<ContractHandover> findByLease(@Param("tenantId") UUID tenantId, @Param("leaseId") UUID leaseId);

    /** The same row, locked: two people moving the same file at once are serialised, the second sees the first's stage. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select h from ContractHandover h where h.tenantId = :tenantId and h.lease.id = :leaseId")
    Optional<ContractHandover> lockByLease(@Param("tenantId") UUID tenantId, @Param("leaseId") UUID leaseId);

    /**
     * The handover list: posted contracts (any status but {@code excluded}, i.e. not drafts)
     * with their handover row, if any. Each result is {@code [Lease, ContractHandover-or-null]}.
     *
     * <p>{@code stage} null is every stage. {@code includeMissing} is true exactly when the
     * stage asked for is {@code WITH_LEASING}: a contract whose file has never moved has no
     * row and is with leasing. {@code scoped}/{@code visible} is the properties asked for or
     * assigned ({@code PropertyScope.Selection}; {@code visible} never empty). {@code pattern} ({@code %term%},
     * lowercased, escaped) matches the contract number as shown ("CODE/12") or bare, the
     * migrated contract reference, the tenant's name in either language, and the unit number.</p>
     *
     * <p>Oldest posting first (the leases table has no created_at; the post is when a
     * contract's file comes into being), contracts posted before posting was recorded
     * first of all, then by id so pages never overlap.</p>
     */
    @Query(value = """
        select l, h from Lease l
          join fetch l.unit u
          join fetch u.property p
          left join fetch l.renter r
          left join ContractHandover h on h.lease = l and h.tenantId = :tenantId
        where l.tenantId = :tenantId
          and l.status not in :excluded
          and (cast(:stage as string) is null or h.stage = :stage or (:includeMissing = true and h.id is null))
          and (:scoped = false or p.id in :visible)
          and (cast(:pattern as string) is null
               or cast(l.contractNumber as string) like :pattern escape '\\'
               or lower(concat(p.code, '/', cast(l.contractNumber as string))) like :pattern escape '\\'
               or lower(l.externalContractRef) like :pattern escape '\\'
               or lower(r.nameEn) like :pattern escape '\\'
               or lower(r.nameAr) like :pattern escape '\\'
               or lower(u.unitNumber) like :pattern escape '\\')
        order by l.postedAt asc nulls first, l.id asc
        """,
        countQuery = """
        select count(l) from Lease l
          join l.unit u
          join u.property p
          left join l.renter r
          left join ContractHandover h on h.lease = l and h.tenantId = :tenantId
        where l.tenantId = :tenantId
          and l.status not in :excluded
          and (cast(:stage as string) is null or h.stage = :stage or (:includeMissing = true and h.id is null))
          and (:scoped = false or p.id in :visible)
          and (cast(:pattern as string) is null
               or cast(l.contractNumber as string) like :pattern escape '\\'
               or lower(concat(p.code, '/', cast(l.contractNumber as string))) like :pattern escape '\\'
               or lower(l.externalContractRef) like :pattern escape '\\'
               or lower(r.nameEn) like :pattern escape '\\'
               or lower(r.nameAr) like :pattern escape '\\'
               or lower(u.unitNumber) like :pattern escape '\\')
        """)
    Page<Object[]> search(@Param("tenantId") UUID tenantId,
                          @Param("excluded") Collection<LeaseStatus> excluded,
                          @Param("stage") HandoverStage stage,
                          @Param("includeMissing") boolean includeMissing,
                          @Param("scoped") boolean scoped,
                          @Param("visible") Collection<UUID> visible,
                          @Param("pattern") String pattern,
                          Pageable pageable);

    /**
     * The contract's paper cheques the file should hold: its live PDC rows, by the same rule
     * as {@code ChequeRepository.findLiveNumberedOnOtherLeases} — not a draft, and not
     * cancelled, handed back to the tenant (termination returns every uncleared cheque),
     * replaced by another cheque or moved to another contract.
     * Cash, transfer and online instalments are {@link #countOtherInstalments}.
     */
    @Query("""
        select count(c) from Cheque c
        where c.tenantId = :tenantId and c.lease.id = :leaseId
          and c.mode = com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC
          and c.status not in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CANCELLED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.RETURNED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REPLACED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.TRANSFERRED)
        """)
    long countFileCheques(@Param("tenantId") UUID tenantId, @Param("leaseId") UUID leaseId);

    /** The contract's live instalments paid other than by cheque (cash, transfer, online): nothing paper to count. */
    @Query("""
        select count(c) from Cheque c
        where c.tenantId = :tenantId and c.lease.id = :leaseId
          and c.mode <> com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC
          and c.status not in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CANCELLED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.RETURNED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REPLACED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.TRANSFERRED)
        """)
    long countOtherInstalments(@Param("tenantId") UUID tenantId, @Param("leaseId") UUID leaseId);
}
