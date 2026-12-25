package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeMode;
import com.datagami.rentaxis.domain.entity.enums.ChequeStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The cheque register's read side.
 *
 * <p>Every register query excludes cheques whose lease is still {@code DRAFT} or
 * {@code PENDING_SIGNATURE}: those rows are a proposal the renter has not agreed
 * to, so counting them would overstate what the landlord is owed. The filter is
 * on the lease's status rather than the cheque's because a draft lease's cheques
 * are legitimately {@code REGISTERED} in the UI sense — they exist, they are just
 * not yet receivable.</p>
 *
 * <p>Enum comparisons bind parameters or name fully-qualified literals rather
 * than bare strings: Hibernate 7 resolves a bare {@code 'REGISTERED'} against an
 * enum-typed path inconsistently, and a literal that silently fails to match
 * would empty the day's deposit run without any error.</p>
 */
@Repository
public interface ChequeRepository extends JpaRepository<Cheque, UUID> {

    /**
     * The dashboard's "pending this month" as a where clause over {@code Cheque c}: rows in
     * {@code :statuses} maturing in {@code [:from, :toExclusive)} on a lease past signature,
     * within the caller's properties. Shared by the summary and its per-property breakdown.
     */
    String STATUS_DATED_IN_SCOPE = """
        c.status in :statuses
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and c.chequeDate >= :from and c.chequeDate < :toExclusive
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
        """;

    /** {@link #aggregateMonthly}'s two sums: every live row ("expected") and the CLEARED ones ("collected"). */
    String MONTHLY_SUMS = """
        coalesce(sum(c.amount), 0),
               coalesce(sum(case when c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CLEARED
                                 then c.amount else 0 end), 0)
        """;

    /** {@link #aggregateMonthly}'s rows: live instruments dated in {@code [:from, :toExclusive)}, within the caller's properties. */
    String MONTHLY_IN_SCOPE = """
        c.chequeDate >= :from and c.chequeDate < :toExclusive
          and c.status not in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CANCELLED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.RETURNED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REPLACED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.TRANSFERRED)
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
          and c.settledBeforeAcquisition = false
        """;

    /**
     * What makes a row part of the <em>register</em> rather than of a lease's grid.
     *
     * <p>A {@code DRAFT} cheque is a proposal: it has no {@code PDR} behind it and
     * nobody has handed the paper over. It is read and edited through the grid
     * ({@code GET/PUT /api/v1/leases/&#123;id&#125;/cheques}) and it is invisible to
     * every query below — {@code search}, the summary totals, the activity feed and
     * the per-lease stats all exclude it, and so does {@code get} on a single id.</p>
     *
     * <p>Filtering on the lease's status alone was not enough. An imported lease is
     * created DRAFT, given its grid and then moved to ACTIVE without posting, so its
     * rows are DRAFT cheques on a non-draft lease — the exact combination that used
     * to appear on the register as instruments with no journal behind them.</p>
     *
     * <p>Not a constant Java can share (JPQL is a string literal per method), so it
     * is written out in each query and named here so the rule has one home.</p>
     */
    String REGISTER_ROW = """
        c.status <> ChequeStatus.DRAFT
          and c.lease.status not in (LeaseStatus.DRAFT, LeaseStatus.PENDING_SIGNATURE)""";

    /** The lease's instalment schedule in schedule order. */
    List<Cheque> findByLease_IdOrderBySeqNoAsc(UUID leaseId);

    /**
     * {@link #findByLease_IdOrderBySeqNoAsc} for several leases in one query — every
     * status, as the per-lease grid read returns them. Grouped by lease in the caller
     * (scale #14, the renter page's all-cheques read).
     */
    List<Cheque> findByLease_IdInOrderBySeqNoAsc(java.util.Collection<UUID> leaseIds);

    /**
     * Scale PR B2 final-review fix (task 6): same as {@link #findByLease_IdOrderBySeqNoAsc},
     * with an {@code id} tiebreak — {@code seq_no} is not unique (e.g. a replaced or
     * renumbered instalment can share it with another row), so "same rows, same order" was
     * not strictly true without one. Used by the web-facing single-lease grid read
     * ({@code ChequeGenerationService.list}); the many internal accounting/posting call
     * sites of {@link #findByLease_IdOrderBySeqNoAsc} are left as-is — out of scope for this
     * fix, and re-ordering them is its own, separately-reviewed change.
     */
    List<Cheque> findByLease_IdOrderBySeqNoAscIdAsc(UUID leaseId);

    /**
     * {@link #findByLease_IdOrderBySeqNoAscIdAsc} for several leases in one query — the
     * tiebroken counterpart of {@link #findByLease_IdInOrderBySeqNoAsc}, used by the renter
     * page's all-cheques read ({@code ChequeGenerationService.listForRenter}, scale #14).
     */
    List<Cheque> findByLease_IdInOrderBySeqNoAscIdAsc(java.util.Collection<UUID> leaseIds);

    /**
     * Drop a lease's cheques in one status. Used with {@code DRAFT} when a draft
     * lease's lines change: the proposed instalments were cut from amounts that
     * no longer exist, and there is nothing on a DRAFT cheque worth preserving.
     * Scoped by status rather than by lease alone so this can never reach a
     * cheque that has been registered, banked or cleared.
     */
    @Modifying
    void deleteByLease_IdAndStatus(UUID leaseId, ChequeStatus status);

    /**
     * QA-14 review: a draft grid now survives a draft save, so a renter-name
     * correction must reach its payer names. Only rows still carrying the old name:
     * a payer typed on one cheque is left alone.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
        update Cheque c set c.payerName = :newName
        where c.tenantId = :tenantId and c.renter.id = :renterId and c.status = :status
          and (c.payerName = :oldName or c.payerName is null)
        """)
    int renamePayer(@Param("tenantId") UUID tenantId, @Param("renterId") UUID renterId,
                    @Param("status") ChequeStatus status,
                    @Param("oldName") String oldName, @Param("newName") String newName);

    /**
     * Client ask 14 Dec 2026: the renter's cheques that carry both MICR numbers, newest
     * first, so the next contract or charge can offer the bank details they last paid
     * from. By the row's own payer (review r1): after an assignment the lease's renter
     * is the new one, and the old renter's account must not be offered to them. A
     * draft, a bounced and a cancelled cheque are left out: not paper in hand, or an
     * account that did not pay. Nor a cheque written before the lease was assigned to
     * this renter (review r2 M1): posting an assignment moves the open rows' renter to
     * the assignee, but the paper, and its MICR line, is still the outgoing renter's.
     * The caller filters what it may read and takes the first.
     */
    @Query("""
        select c from Cheque c
        where c.tenantId = :tenantId and c.renter.id = :renterId
          and c.mode = com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC
          and c.status not in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.BOUNCED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CANCELLED)
          and c.routingNumber is not null and c.draweeAccountNo is not null
          and not exists (
              select 1 from LeaseAssignment a
              where a.tenantId = c.tenantId and a.leaseId = c.lease.id and a.toRenterId = :renterId
                and a.status = 'POSTED' and a.postedAt > c.createdAt)
        order by c.createdAt desc, c.seqNo desc
        """)
    List<Cheque> findRecentWithMicr(@Param("tenantId") UUID tenantId, @Param("renterId") UUID renterId,
                                    Pageable pageable);

    /**
     * How many of the lease's cheques have moved past {@code DRAFT}. Deleting a
     * draft lease refuses on a non-zero count: those rows are paper in hand or
     * money in transit, and the FK on {@code cheques.lease_id} would otherwise
     * fail as an opaque 500.
     */
    long countByLease_IdAndStatusNot(UUID leaseId, ChequeStatus status);

    /**
     * Pessimistic write lock on a single cheque so concurrent lifecycle transitions
     * (one caller clearing it while another marks it bounced) serialize their
     * check-then-update on {@code status}. Without it, two callers under
     * {@code READ_COMMITTED} both observe {@code DEPOSITED}, both pass their guard,
     * and the ledger gets a clearing entry and a bounce reversal for the same money.
     *
     * <p>NOWAIT: a stuck holder must not park every other caller on the shared
     * connection pool. Callers catch
     * {@link org.springframework.dao.PessimisticLockingFailureException} — the type
     * Spring Data's exception translation actually throws — and surface a "try
     * again" rather than a 500.</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "0"))
    @Query("select c from Cheque c where c.id = :id")
    Optional<Cheque> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Batch form of {@link #findByIdForUpdate}, for bulk deposit and bulk clear
     * runs. All-or-nothing: one contended row fails the whole call, so a caller
     * never gets a half-locked set it then mutates.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "0"))
    @Query("select c from Cheque c where c.id in :ids")
    List<Cheque> findAllByIdForUpdate(@Param("ids") Collection<UUID> ids);

    /** The renter's own view of what they still owe, oldest instrument first. */
    List<Cheque> findByRenter_IdAndStatusInOrderByChequeDateAsc(UUID renterId, Collection<ChequeStatus> statuses);

    /**
     * The register screen. Every filter is optional; the casts let Postgres infer a
     * type for the bare {@code is null} test, which it otherwise rejects outright
     * once a caller passes a non-null filter.
     *
     * <p>{@code search} is matched with {@code like} against lowercased columns, so
     * the <em>caller</em> passes an already-lowercased, already-wildcarded term —
     * {@code "%" + term.toLowerCase() + "%"} — not a bare word.</p>
     *
     * <p>{@code unit} is joined explicitly with a LEFT JOIN because the column is
     * nullable: dereferencing {@code c.unit.unitNumber} inline would make Hibernate
     * emit an INNER join and silently drop every cheque that has no unit from the
     * register <em>and</em> from its total count, even when no search term was
     * given. {@code c.lease} and {@code c.lease.renter} are non-null, so their
     * implicit joins are safe.</p>
     *
     * <p>{@code unrestricted}/{@code propertyIds} are how a property manager is kept
     * inside their own buildings, the same shape {@code PenaltyAssessmentRepository}
     * uses: the caller passes {@code false} with the ids they were assigned, and a
     * manager assigned to nothing is answered without a query at all. Filtering a
     * page the database has already counted would report totals covering buildings
     * the caller may not see and hand back short pages.</p>
     *
     * <p>{@code depositedFrom}/{@code depositedTo} bound {@code depositedAt} — a row
     * never banked (or withdrawn since) has none and drops out once either is given.
     * {@code leaseId} narrows to one contract (plan A4).</p>
     *
     * <p>{@code DRAFT} rows are excluded — see {@link #REGISTER_ROW}. A caller that
     * passes {@code status = DRAFT} therefore gets nothing, which is correct: the
     * grid is read through {@code GET /api/v1/leases/&#123;id&#125;/cheques}.</p>
     */
    @Query("""
        select c from Cheque c
        left join c.unit u
        where (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and (cast(:status as string) is null or c.status = :status)
          and (cast(:mode as string) is null or c.mode = :mode)
          and (cast(:from as LocalDate) is null or c.chequeDate >= :from)
          and (cast(:to as LocalDate) is null or c.chequeDate <= :to)
          and (cast(:depositedFrom as LocalDate) is null or c.depositedAt >= :depositedFrom)
          and (cast(:depositedTo as LocalDate) is null or c.depositedAt <= :depositedTo)
          and (cast(:leaseId as java.util.UUID) is null or c.lease.id = :leaseId)
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
          and (cast(:search as string) is null
               or lower(c.lease.renter.nameEn) like :search
               or lower(c.chequeNumber) like :search
               or lower(u.unitNumber) like :search)
        """)
    Page<Cheque> search(@Param("propertyId") UUID propertyId,
                        @Param("status") ChequeStatus status,
                        @Param("mode") ChequeMode mode,
                        @Param("from") LocalDate from,
                        @Param("to") LocalDate to,
                        @Param("depositedFrom") LocalDate depositedFrom,
                        @Param("depositedTo") LocalDate depositedTo,
                        @Param("leaseId") UUID leaseId,
                        @Param("search") String search,
                        @Param("unrestricted") boolean unrestricted,
                        @Param("propertyIds") Collection<UUID> propertyIds,
                        Pageable pageable);


    /**
     * The Due list's predicate ({@link #OPEN_DUE_CTE}) for one lease — what the renter still
     * owes on this contract today, which is what a settlement deducts from their deposit.
     *
     * <p>Same status and date predicate as {@link #OPEN_DUE_CTE}, word for word, and it has
     * to stay that way: the register screen and the settlement preview disagreeing about
     * whether a cheque is owed is a number the accountant cannot reconcile against any
     * screen. It takes every BOUNCED row; what the ledger still carries on each is the
     * caller's to price. Not expressed as {@link #openDueIds} with a lease filter because that
     * query is paged and property-scoped for a caller; a settlement is scoped by the
     * lease itself and wants every row, not a page of them.</p>
     *
     * <p>DRAFT rows cannot appear: they are neither REGISTERED, DEPOSITED nor
     * BOUNCED. The lease-status exclusion still earns its place — a draft lease's
     * grid can carry REGISTERED rows after an import — though a lease being settled
     * is past that point by definition.</p>
     */
    @Query("""
        select c from Cheque c
        where c.lease.id = :leaseId
          and ((c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
                and c.chequeDate <= :today)
               or c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.BOUNCED)
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
        order by c.seqNo asc
        """)
    List<Cheque> findDueForLease(@Param("leaseId") UUID leaseId, @Param("today") LocalDate today);

    /**
     * The day's deposit run: paper the landlord physically walks to the bank. Only
     * {@code PDC} rows — cash and transfers never were paper — and only ones not
     * already banked.
     */
    @Query("""
        select c from Cheque c
        where c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED
          and c.mode = com.datagami.rentaxis.domain.entity.enums.ChequeMode.PDC
          and c.chequeDate <= :today
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
        """)
    Page<Cheque> findToDeposit(@Param("propertyId") UUID propertyId,
                               @Param("today") LocalDate today,
                               @Param("unrestricted") boolean unrestricted,
                               @Param("propertyIds") Collection<UUID> propertyIds,
                               Pageable pageable);

    /**
     * The post-dated book for a month: what matures between {@code from} and
     * {@code to} and has not been settled yet, in maturity order (spec §7.4).
     *
     * <p>Uncleared instruments only — {@code REGISTERED}, {@code DEPOSITED} and
     * {@code ONLINE_PENDING}, which is a session in flight over an instalment
     * nothing has settled. A cleared row is money already in, a bounced one belongs
     * on the due list rather than the forward book, and a cancelled or returned one
     * is paper nobody holds.</p>
     */
    @Query("""
        select c from Cheque c
        where c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
          and c.chequeDate >= :from and c.chequeDate <= :to
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
        order by c.chequeDate asc, c.seqNo asc
        """)
    List<Cheque> findPostDated(@Param("propertyId") UUID propertyId,
                               @Param("from") LocalDate from,
                               @Param("to") LocalDate to,
                               @Param("unrestricted") boolean unrestricted,
                               @Param("propertyIds") Collection<UUID> propertyIds);

    /** {@link #findPostDated}, a page at a time (scale P1-3); the caller's page carries the order. */
    @Query(value = """
        select c from Cheque c
        where c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
          and c.chequeDate >= :from and c.chequeDate <= :to
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
        """)
    Page<Cheque> findPostDatedPaged(@Param("propertyId") UUID propertyId,
                                    @Param("from") LocalDate from,
                                    @Param("to") LocalDate to,
                                    @Param("unrestricted") boolean unrestricted,
                                    @Param("propertyIds") Collection<UUID> propertyIds,
                                    Pageable pageable);

    /**
     * {@link #findPostDatedPaged}'s rows per maturity date: {@code [LocalDate chequeDate, Long count,
     * BigDecimal amount]}, in date order: one row per maturity date in the window. The web always
     * sends both ends of a window of at most 366 days; a from-only or to-only request is open to
     * 2099 / from 2000 ({@code ChequeQueryService.pdcWindow}), so it can be one row per day of
     * that span. The paged post-dated screen shows each day's full subtotal and the window's
     * total from it.
     */
    @Query("""
        select c.chequeDate, count(c), coalesce(sum(c.amount), 0) from Cheque c
        where c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                           com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
          and c.chequeDate >= :from and c.chequeDate <= :to
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
        group by c.chequeDate
        order by c.chequeDate
        """)
    List<Object[]> postDatedByDay(@Param("propertyId") UUID propertyId,
                                  @Param("from") LocalDate from,
                                  @Param("to") LocalDate to,
                                  @Param("unrestricted") boolean unrestricted,
                                  @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The running total a page of {@link #findPostDatedPaged} opens with: the sum of the first
     * {@code limit} rows in that query's order ({@code chequeDate, seqNo, id}), added up in SQL
     * (review P3-1: it used to pull {@code offset} amounts into Java).
     *
     * <p>Native, so the Hibernate tenant filter does not apply: {@code tenant_id} is bound here
     * ({@code allTenants} only for a SUPER_ADMIN with no organisation selected, as on
     * {@link #OPEN_DUE_CTE}), and the status, window, lease-status and property-scope predicates
     * are {@link #findPostDatedPaged}'s, column for column.</p>
     */
    @Query(nativeQuery = true, value = """
        select coalesce(sum(x.amount), 0) from (
            select c.amount
            from cheques c
                 join leases l on l.id = c.lease_id
            where (:allTenants = true or c.tenant_id = :tenantId)
              and c.status in ('REGISTERED', 'DEPOSITED', 'ONLINE_PENDING')
              and c.cheque_date >= :from and c.cheque_date <= :to
              and l.status not in ('DRAFT', 'PENDING_SIGNATURE')
              and (cast(:propertyId as uuid) is null or c.property_id = :propertyId)
              and (:unrestricted = true or c.property_id in (:propertyIds))
            order by c.cheque_date asc, c.seq_no asc, c.id asc
            limit :limit
        ) x
        """)
    java.math.BigDecimal postDatedAmountBefore(@Param("tenantId") UUID tenantId,
                                               @Param("allTenants") boolean allTenants,
                                               @Param("propertyId") UUID propertyId,
                                               @Param("from") LocalDate from,
                                               @Param("to") LocalDate to,
                                               @Param("unrestricted") boolean unrestricted,
                                               @Param("propertyIds") Collection<UUID> propertyIds,
                                               @Param("limit") int limit);

    /**
     * Count and value per status for the register's summary tiles, in one pass over
     * the index rather than one query per tile.
     *
     * <p>Returns {@code [ChequeStatus, Long count, BigDecimal amount]}. Statuses
     * with no rows are simply absent — the caller zero-fills, which is cheaper than
     * making Postgres invent them. There is never a {@code DRAFT} bucket: a grid row
     * is a proposal, and a tile counting it would tell the landlord they hold paper
     * nobody has handed over.</p>
     */
    @Query("""
        select c.status, count(c), coalesce(sum(c.amount), 0) from Cheque c
        where c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
          and c.settledBeforeAcquisition = false
        group by c.status
        """)
    List<Object[]> totalsByStatus(@Param("propertyId") UUID propertyId,
                                  @Param("unrestricted") boolean unrestricted,
                                  @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The named leases' <em>register</em> rows, in schedule order — the input to
     * per-lease stats.
     *
     * <p>A query rather than the derived {@code findByLease_IdIn…}: that one had no
     * status filter of any kind, so a draft grid on an imported lease counted
     * towards the lease's totals as instruments the renter had handed over.</p>
     */
    @Query("""
        select c from Cheque c
        where c.lease.id in :leaseIds
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
        order by c.lease.id asc, c.seqNo asc
        """)
    List<Cheque> findRegisterRowsForLeases(@Param("leaseIds") Collection<UUID> leaseIds);

    /**
     * {@link #findRegisterRowsForLeases} with draft and awaiting-signature contracts too
     * (scale #14: the renter page's tiles cover every contract). A draft contract's grid
     * rows are still DRAFT and still left out — they are proposals, not instruments.
     */
    @Query("""
        select c from Cheque c
        where c.lease.id in :leaseIds
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
        order by c.lease.id asc, c.seqNo asc
        """)
    List<Cheque> findRegisterRowsForLeasesIncludingDrafts(@Param("leaseIds") Collection<UUID> leaseIds);

    /**
     * Value of the rows in these statuses maturing in {@code [from, toExclusive)} —
     * what the dashboard means by "expected this month".
     */
    @Query("select coalesce(sum(c.amount), 0) from Cheque c where " + STATUS_DATED_IN_SCOPE)
    BigDecimal sumByStatusInAndChequeDateBetween(@Param("statuses") Collection<ChequeStatus> statuses,
                                                 @Param("from") LocalDate from,
                                                 @Param("toExclusive") LocalDate toExclusive,
                                                 @Param("unrestricted") boolean unrestricted,
                                                 @Param("propertyIds") Collection<UUID> propertyIds);

    /** {@link #sumByStatusInAndChequeDateBetween} per month: {@code [String yyyy-MM, BigDecimal amount]}. */
    @Query("select function('to_char', c.chequeDate, 'YYYY-MM'), coalesce(sum(c.amount), 0) from Cheque c where "
            + STATUS_DATED_IN_SCOPE + " group by function('to_char', c.chequeDate, 'YYYY-MM')")
    List<Object[]> sumByStatusInByMonth(@Param("statuses") Collection<ChequeStatus> statuses,
                                        @Param("from") LocalDate from,
                                        @Param("toExclusive") LocalDate toExclusive,
                                        @Param("unrestricted") boolean unrestricted,
                                        @Param("propertyIds") Collection<UUID> propertyIds);

    /** {@link #sumByStatusInAndChequeDateBetween} per property: {@code [UUID propertyId, BigDecimal amount]}. */
    @Query("select c.property.id, coalesce(sum(c.amount), 0) from Cheque c where " + STATUS_DATED_IN_SCOPE
            + " group by c.property.id")
    List<Object[]> sumByStatusInAndChequeDateBetweenByProperty(@Param("statuses") Collection<ChequeStatus> statuses,
                                                               @Param("from") LocalDate from,
                                                               @Param("toExclusive") LocalDate toExclusive,
                                                               @Param("unrestricted") boolean unrestricted,
                                                               @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The register's most recent movements, newest first — the dashboard's activity
     * feed. Paged by the caller so the query stops at ten rather than sorting the
     * whole table into memory, and scoped to the caller's properties so a manager's
     * feed cannot narrate another building's collections.
     */
    @Query("""
        select c from Cheque c left join fetch c.unit left join fetch c.property
        where c.statusChangedAt is not null
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
        order by c.statusChangedAt desc
        """)
    List<Cheque> findRecentlyChanged(@Param("unrestricted") boolean unrestricted,
                                     @Param("propertyIds") Collection<UUID> propertyIds,
                                     Pageable pageable);

    long countByLease_IdAndStatusIn(UUID leaseId, Collection<ChequeStatus> statuses);

    /** How many times this lease has bounced. */
    long countByLease_IdAndBouncedAtIsNotNull(UUID leaseId);

    /**
     * F14-22: the bounces that count towards the penalty threshold — every return
     * except a TECHNICAL_RETURN, which is the bank's error, not the renter's.
     */
    @org.springframework.data.jpa.repository.Query("""
            select count(c) from Cheque c
            where c.lease.id = :leaseId and c.bouncedAt is not null
              and (c.failureReason is null
                   or c.failureReason <> com.datagami.rentaxis.domain.entity.enums.ChequeFailureReason.TECHNICAL_RETURN)""")
    long countPenalisableBounces(@org.springframework.data.repository.query.Param("leaseId") UUID leaseId);

    /**
     * The retention purge's worklist: id, tenant and blob path only.
     *
     * <p>A projection rather than the entity because the job deletes a blob and
     * blanks three columns — it has no use for the lease, the renter or the
     * journals a managed {@code Cheque} would drag behind it, and the purge runs
     * across every tenant in one pass.</p>
     *
     * <p>Paged so one night's backlog cannot load an unbounded result set into a
     * scheduled job's heap; the job takes a bounded batch per run and the next run
     * takes the next one, because the rows it purged no longer match.</p>
     */
    @Query("""
        select new com.datagami.rentaxis.domain.repository.ChequeImagePurgeRow(
                   c.id, c.tenantId, c.imageBlobPath)
        from Cheque c
        where c.imageBlobPath is not null and c.chequeDate < :cutoff
        order by c.chequeDate asc
        """)
    List<ChequeImagePurgeRow> findImagePurgeBatch(@Param("cutoff") LocalDate cutoff, Pageable pageable);

    /**
     * Forget one purged image. A modifying query rather than a load-mutate-save so
     * the job never has a managed entity whose tenant filter it would have to
     * arrange; the id came from {@link #findImagePurgeBatch}, which is the scope.
     */
    @Modifying
    @Query("""
        update Cheque c set c.imageUrl = null, c.imageBlobPath = null, c.imageUploadedAt = null
        where c.id = :id
        """)
    void clearImage(@Param("id") UUID id);

    /**
     * Collections actually banked in a window — {@code [from, to)}, upper bound
     * exclusive so consecutive periods neither double-count nor drop a day.
     */
    @Query("""
        select coalesce(sum(c.amount), 0) from Cheque c
        where c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CLEARED
          and c.clearedAt >= :from and c.clearedAt < :to
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (cast(:propertyId as java.util.UUID) is null or c.property.id = :propertyId)
          and (:unrestricted = true or c.property.id in :propertyIds)
          and c.settledBeforeAcquisition = false
        """)
    BigDecimal sumClearedBetween(@Param("from") LocalDate from,
                                 @Param("to") LocalDate to,
                                 @Param("propertyId") UUID propertyId,
                                 @Param("unrestricted") boolean unrestricted,
                                 @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * What cleared in {@code [from, to)}, split by when it was due: before the
     * window (arrears), inside it, and after it (advance) — the dashboard's
     * collection tile (gap #59).
     *
     * <p>Returns one row {@code [BigDecimal dueBefore, BigDecimal dueWithin,
     * BigDecimal dueAfter]}. The where clause is {@link #sumClearedBetween}'s
     * exactly, so the three columns always add up to what that method reports for
     * the same window and scope. A cleared row with no cheque date counts as due
     * within the window — it cannot be arrears or advance of anything.</p>
     */
    @Query("""
        select coalesce(sum(case when c.chequeDate < :from then c.amount else 0 end), 0),
               coalesce(sum(case when c.chequeDate is null
                                  or (c.chequeDate >= :from and c.chequeDate < :to)
                                 then c.amount else 0 end), 0),
               coalesce(sum(case when c.chequeDate >= :to then c.amount else 0 end), 0)
        from Cheque c
        where c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CLEARED
          and c.clearedAt >= :from and c.clearedAt < :to
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
          and c.settledBeforeAcquisition = false
        """)
    List<Object[]> sumClearedBetweenByDueWindow(@Param("from") LocalDate from,
                                                @Param("to") LocalDate to,
                                                @Param("unrestricted") boolean unrestricted,
                                                @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The register grouped by the month a cheque matures in, expected against
     * collected — the dashboard's twelve-month chart in one query.
     *
     * <p>Returns {@code [String yyyy-MM, BigDecimal expected, BigDecimal collected]}.
     * "Expected" is every live instrument dated in the month; "collected" is the
     * subset that cleared. Cancelled, returned and superseded rows are excluded
     * from both: a replaced cheque and its replacement are the same money, and
     * counting each would double the month.</p>
     */
    @Query("select function('to_char', c.chequeDate, 'YYYY-MM'), " + MONTHLY_SUMS + " from Cheque c where "
            + MONTHLY_IN_SCOPE + " group by function('to_char', c.chequeDate, 'YYYY-MM')")
    List<Object[]> aggregateMonthly(@Param("from") LocalDate from,
                                    @Param("toExclusive") LocalDate toExclusive,
                                    @Param("unrestricted") boolean unrestricted,
                                    @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * {@link #aggregateMonthly} per property:
     * {@code [UUID propertyId, String yyyy-MM, BigDecimal expected, BigDecimal collected]}.
     */
    @Query("select c.property.id, function('to_char', c.chequeDate, 'YYYY-MM'), " + MONTHLY_SUMS
            + " from Cheque c where " + MONTHLY_IN_SCOPE
            + " group by c.property.id, function('to_char', c.chequeDate, 'YYYY-MM')")
    List<Object[]> aggregateMonthlyByProperty(@Param("from") LocalDate from,
                                              @Param("toExclusive") LocalDate toExclusive,
                                              @Param("unrestricted") boolean unrestricted,
                                              @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The reminder job's list: live instruments maturing on one date. Bounded by
     * date rather than scanned, because the job runs across every tenant.
     */
    @Query("""
        select c from Cheque c
        where c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED
          and c.chequeDate = :on
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
        """)
    List<Cheque> findRegisteredMaturingOn(@Param("on") LocalDate on);

    /**
     * Every cheque due across every tenant — what the overdue reminder job walks.
     * Unscoped by property on purpose: the job has no caller to be restricted to,
     * and the tenant filter is off because a scheduled run has no tenant context.
     */
    @Query("""
        select c from Cheque c
        where ((c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
                and c.chequeDate <= :today)
               or c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.BOUNCED)
          and c.lease.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                                     com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
        """)
    List<Cheque> findAllDue(@Param("today") LocalDate today);

    /**
     * {@link #findAllDue} for one organisation, a slice at a time (scale P1-1): the daily
     * reminder job pages through it instead of loading every due row of every tenant.
     * The lease is fetched for its grace period; order is by id so pages do not overlap.
     */
    @Query("""
        select c from Cheque c join fetch c.lease l
        where c.tenantId = :tenantId
          and ((c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                             com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING)
                and c.chequeDate <= :today)
               or c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.BOUNCED)
          and l.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
        order by c.id
        """)
    org.springframework.data.domain.Slice<Cheque> findAllDue(@Param("tenantId") UUID tenantId,
                                                            @Param("today") LocalDate today,
                                                            Pageable pageable);

    /** The property statement's register rows (finance-ops spec §1, sections 2 and 4). Tenant-filtered: call inside a transaction. */
    List<Cheque> findByProperty_IdAndChequeDateBetweenOrderByChequeDateAsc(UUID propertyId, LocalDate from, LocalDate to);

    /**
     * Section 4's candidates for "owed on {@code at}": dated by then, on the register by
     * then (posted on or before {@code at} — a write-off reversal's restored row is dated
     * back to the original due date but did not exist before the reversal), and either
     * still uncleared, cleared only after {@code at}, or bounced on or before {@code at}
     * <em>whatever its status today</em> (PR #399 R1 P2-1: a later write-off, replacement
     * or return moves the row to CANCELLED / REPLACED / RETURNED, and a closed period must
     * not change because of it — the ledger as at {@code at} prices those rows; the section
     * then keeps only those still bounced on {@code at}, see
     * {@code StandardStatementSections.Outstanding}).
     *
     * <p>{@code postingDate <= at} reads the register as it stood (PR #399 R1-P3a). Two
     * consequences, both intended: a backdated contract's PDCs (posted on the signing date,
     * after some of their cheque dates) are not in the periods before it was signed; and
     * {@code LeaseChequeRegistrar} posts a row's PDR on max(postingDate, the lease's
     * not-before date), so a row can be on the register here a little before its PDR is
     * in the ledger.</p>
     *
     * <p>The status
     * filter keeps years of cleared history out; the fetch joins keep the renter / unit /
     * lease reads to this one query.
     */
    @Query("""
        select c from Cheque c
          left join fetch c.lease left join fetch c.renter left join fetch c.unit
        where c.property.id = :propertyId and c.chequeDate <= :at
          and (c.postingDate is null or c.postingDate <= :at)
          and (c.status in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REGISTERED,
                            com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DEPOSITED,
                            com.datagami.rentaxis.domain.entity.enums.ChequeStatus.ONLINE_PENDING,
                            com.datagami.rentaxis.domain.entity.enums.ChequeStatus.BOUNCED)
               or (c.status = com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CLEARED and c.clearedAt > :at)
               or (c.bouncedAt is not null and c.bouncedAt <= :at
                   and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT))
        order by c.chequeDate asc
        """)
    List<Cheque> findOwedCandidatesAt(@Param("propertyId") UUID propertyId, @Param("at") LocalDate at);

    /**
     * Home's cheque returns (Dec 2026): every cheque returned on or before {@code at} (its bounce day, or the day an
     * imported cheque was recorded as returned), whatever became of it since, on a contract past signature, in the
     * caller's organisation and properties. The fetch joins load what {@link
     * com.datagami.rentaxis.core.service.cheque.BounceHistory} and {@link
     * com.datagami.rentaxis.core.service.cheque.BouncedDebt} read (the replacement, the lease's unit and property).
     * {@code propertyIds} must not be empty (callers pass a sentinel when unrestricted).
     */
    @Query("""
        select c from Cheque c
          join fetch c.lease l
          left join fetch l.unit lu left join fetch lu.property
          left join fetch c.replacedBy
          left join fetch c.property
        where (:allTenants = true or c.tenantId = :tenantId)
          and ((c.bouncedAt is not null and c.bouncedAt <= :at)
               or (c.bouncedAt is null and c.importedBouncedOn is not null and c.importedBouncedOn <= :at))
          and c.status <> com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT
          and l.status not in (com.datagami.rentaxis.domain.entity.enums.LeaseStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.LeaseStatus.PENDING_SIGNATURE)
          and (:unrestricted = true or c.property.id in :propertyIds)
        """)
    List<Cheque> findReturnedOnOrBefore(@Param("tenantId") UUID tenantId,
                                        @Param("allTenants") boolean allTenants,
                                        @Param("at") LocalDate at,
                                        @Param("unrestricted") boolean unrestricted,
                                        @Param("propertyIds") Collection<UUID> propertyIds);

    /** PR #399 R1-P1: the successor lease's copies of transferred rows (when the transfer happened). */
    List<Cheque> findByTransferredFromIdIn(Collection<UUID> sourceIds);

    /**
     * F14-19: numbered cheques of this renter on <em>other</em> leases that are still
     * instruments (not a draft, replaced, cancelled or handed back) — the candidates a new
     * row with the same drawer bank and number would duplicate.
     */
    @Query("""
        select c from Cheque c join fetch c.lease l left join fetch l.unit
        where c.renter.id = :renterId and replace(c.chequeNumber, ' ', '') in :numbers and l.id <> :leaseId
          and c.status not in (com.datagami.rentaxis.domain.entity.enums.ChequeStatus.DRAFT,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.REPLACED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.CANCELLED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.RETURNED,
                               com.datagami.rentaxis.domain.entity.enums.ChequeStatus.TRANSFERRED)
        """)
    /** {@code numbers} with every space removed; stored numbers are compared the same way. */
    List<Cheque> findLiveNumberedOnOtherLeases(@org.springframework.data.repository.query.Param("renterId") UUID renterId,
                                               @org.springframework.data.repository.query.Param("numbers") java.util.Collection<String> numbers,
                                               @org.springframework.data.repository.query.Param("leaseId") UUID leaseId);

    /**
     * The due rows with what of each is still open, in SQL (scale P1-9 / P1-10).
     *
     * <p>The due predicate is {@code ChequeDueRules.due} written in SQL: REGISTERED / DEPOSITED /
     * ONLINE_PENDING dated on or before today, or BOUNCED whatever its date, on a lease past
     * signature, in the caller's properties. {@code open_amount} is {@code BouncedDebt}'s rule:
     * a bounced row counts only for the debt the lease's rent receivable still carries
     * (Σdebit − Σcredit on the lease dimension, floored at zero), allocated newest bounce
     * first; every other row is open in full. The receivable is the lease's own account, else
     * the property's RENT_RECEIVABLE mapping, else the organisation default
     * ({@code AccountResolver}). {@code overdue} is {@code ChequeDueRules.overdue}:
     * {@code chequeDate + grace < today}.</p>
     *
     * <p>Native, so the tenant is bound here rather than by the Hibernate filter: every row
     * and every correlated read (ledger, mappings) is the row's own organisation's.
     * {@code allTenants} is for a SUPER_ADMIN with no organisation selected only, who read
     * across organisations before this was SQL and still does; everyone else passes their
     * tenant. {@code propertyIds} must not be empty (callers pass a sentinel when unrestricted).</p>
     */
    String OPEN_DUE_CTE = """
        with due as (
            select c.id, c.tenant_id, c.lease_id, coalesce(c.amount, 0) as amount, c.status, c.cheque_date, c.bounced_at,
                   c.property_id, c.unit_id, c.renter_id, c.cheque_number, c.seq_no,
                   c.cheque_date + coalesce(l.grace_period_days, 0) as grace_end,
                   l.receivable_account_id, u.property_id as unit_property_id
            from cheques c
                 join leases l on l.id = c.lease_id
                 left join units u on u.id = l.unit_id
            where (:allTenants = true or c.tenant_id = :tenantId)
              and ((c.status in ('REGISTERED', 'DEPOSITED', 'ONLINE_PENDING') and c.cheque_date <= :today)
                   or c.status = 'BOUNCED')
              and l.status not in ('DRAFT', 'PENDING_SIGNATURE')
              and (cast(:propertyId as uuid) is null or c.property_id = :propertyId)
              and (:unrestricted = true or c.property_id in (:propertyIds))
        ),
        bounced as (
            select d.id, d.lease_id,
                   coalesce(sum(d.amount) over (partition by d.lease_id
                        order by d.bounced_at desc nulls last, d.cheque_date desc nulls last, d.id
                        rows between unbounded preceding and 1 preceding), 0) as before_amount
            from due d where d.status = 'BOUNCED'
        ),
        balances as (
            select bl.lease_id,
                   greatest(coalesce((select sum(jl.debit) - sum(jl.credit) from journal_lines jl
                                      where jl.tenant_id = bl.tenant_id and jl.lease_id = bl.lease_id
                                        and jl.account_id = coalesce(bl.receivable_account_id,
                                            (select m.account_id from property_account_mappings m
                                                 join accounts a on a.id = m.account_id
                                             where m.tenant_id = bl.tenant_id and m.property_id = bl.unit_property_id
                                               and m.role = 'RENT_RECEIVABLE' and a.is_active and not a.is_group
                                             limit 1),
                                            (select m.account_id from tenant_default_account_mappings m
                                                 join accounts a on a.id = m.account_id
                                             where m.tenant_id = bl.tenant_id and m.role = 'RENT_RECEIVABLE'
                                               and a.is_active and not a.is_group
                                             limit 1))), 0), 0) as balance
            from (select distinct d.tenant_id, d.lease_id, d.receivable_account_id, d.unit_property_id
                  from due d where d.status = 'BOUNCED') bl
        ),
        open_due as (
            select d.*,
                   case when d.status = 'BOUNCED'
                        then greatest(0, least(d.amount, bal.balance - b.before_amount))
                        else d.amount end as open_amount,
                   d.grace_end < :today as overdue,
                   greatest(0, :today - d.grace_end) as days_overdue
            from due d
                 left join bounced b on b.id = d.id
                 left join balances bal on bal.lease_id = d.lease_id
        )
        """;

    /** Due and overdue totals over {@link #OPEN_DUE_CTE}: rows with nothing open are not counted. */
    interface DueTotals {
        long getDueCount(); BigDecimal getDueAmount(); long getOverdueCount(); BigDecimal getOverdueAmount();
        /** Tutorial 40: the BOUNCED rows whose debt the ledger still carries, at what it still carries. */
        long getBouncedCount(); BigDecimal getBouncedAmount();
    }

    @Query(value = OPEN_DUE_CTE + """
        select count(*) as dueCount, coalesce(sum(o.open_amount), 0) as dueAmount,
               count(*) filter (where o.overdue) as overdueCount,
               coalesce(sum(o.open_amount) filter (where o.overdue), 0) as overdueAmount,
               count(*) filter (where o.status = 'BOUNCED') as bouncedCount,
               coalesce(sum(o.open_amount) filter (where o.status = 'BOUNCED'), 0) as bouncedAmount
        from open_due o where o.open_amount > 0
        """, nativeQuery = true)
    DueTotals dueTotals(@Param("tenantId") UUID tenantId,
                        @Param("allTenants") boolean allTenants,
                        @Param("today") LocalDate today,
                        @Param("propertyId") UUID propertyId,
                        @Param("unrestricted") boolean unrestricted,
                        @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * {@link #dueTotals}'s overdue amount per property, over the same {@link #OPEN_DUE_CTE}:
     * {@code [UUID propertyId, BigDecimal overdueAmount]}. Properties with nothing overdue are absent.
     */
    @Query(value = OPEN_DUE_CTE + """
        select o.property_id, coalesce(sum(o.open_amount), 0)
        from open_due o where o.open_amount > 0 and o.overdue
        group by o.property_id
        """, nativeQuery = true)
    List<Object[]> overdueByProperty(@Param("tenantId") UUID tenantId,
                                     @Param("allTenants") boolean allTenants,
                                     @Param("today") LocalDate today,
                                     @Param("propertyId") UUID propertyId,
                                     @Param("unrestricted") boolean unrestricted,
                                     @Param("propertyIds") Collection<UUID> propertyIds);

    /** One aging-report row: a due row with something still open. */
    interface OpenDueRow {
        UUID getChequeId(); UUID getLeaseId(); String getRenterName(); String getPropertyName();
        String getUnitNumber(); String getChequeNumber(); LocalDate getChequeDate();
        BigDecimal getOpenAmount(); boolean getOverdue(); int getDaysOverdue();
    }

    @Query(value = OPEN_DUE_CTE + """
        select o.id as chequeId, o.lease_id as leaseId, r.name_en as renterName, p.name_en as propertyName,
               u.unit_number as unitNumber, o.cheque_number as chequeNumber, o.cheque_date as chequeDate,
               o.open_amount as openAmount, o.overdue as overdue, o.days_overdue as daysOverdue
        from open_due o
             left join renters r on r.id = o.renter_id
             left join properties p on p.id = o.property_id
             left join units u on u.id = o.unit_id
        where o.open_amount > 0
        order by o.cheque_date, o.seq_no, o.id
        """, nativeQuery = true)
    List<OpenDueRow> openDueRows(@Param("tenantId") UUID tenantId,
                                 @Param("allTenants") boolean allTenants,
                                 @Param("today") LocalDate today,
                                 @Param("propertyId") UUID propertyId,
                                 @Param("unrestricted") boolean unrestricted,
                                 @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * Tutorial 40: the ids of {@link #OPEN_DUE_CTE}'s rows with something still open, a page
     * at a time, oldest instalment first — the Due list ({@code onlyBounced = false}) and the
     * Returned / replace queue ({@code onlyBounced = true}). A bounced row whose debt the
     * ledger has closed (settlement, replacement, write-off) is on neither. The caller
     * passes an unsorted page: the order is fixed here.
     *
     * <p>{@code ChequeRepositoryIT.theDuePredicateAndTheDueQueriesAgreeOnEveryStatus} walks
     * every status on both sides of its date against {@code ChequeDueRules.due}, so a status
     * added to the rule and not to {@link #OPEN_DUE_CTE} fails rather than quietly dropping
     * money off the Due list.</p>
     */
    @Query(value = OPEN_DUE_CTE + """
        select o.id from open_due o
        where o.open_amount > 0 and (:onlyBounced = false or o.status = 'BOUNCED')
        order by o.cheque_date, o.seq_no, o.id
        """,
        countQuery = OPEN_DUE_CTE + """
        select count(*) from open_due o
        where o.open_amount > 0 and (:onlyBounced = false or o.status = 'BOUNCED')
        """, nativeQuery = true)
    Page<UUID> openDueIds(@Param("tenantId") UUID tenantId,
                          @Param("allTenants") boolean allTenants,
                          @Param("today") LocalDate today,
                          @Param("propertyId") UUID propertyId,
                          @Param("unrestricted") boolean unrestricted,
                          @Param("propertyIds") Collection<UUID> propertyIds,
                          @Param("onlyBounced") boolean onlyBounced,
                          Pageable pageable);

    /**
     * The Returned / replace screen's history (client, 23 Dec 2026): every returned cheque (a bounce day, an imported
     * return, or BOUNCED) on a posted contract, a page at a time, in {@link #openDueIds}'s order. With
     * {@code settledOnly} only the ones {@link #openDueIds} ({@code onlyBounced = true}) leaves out: the debt the
     * ledger no longer carries (a replacement, receipt, settlement or write-off closed it), so Open and Settled
     * split the returned cheques exactly and Settled can never show a row the queue still offers. The
     * Open view itself stays {@link #openDueIds}. Same tenant and property scope.
     */
    @Query(value = OPEN_DUE_CTE + """
        select c.id from cheques c
             join leases l on l.id = c.lease_id
             left join open_due o on o.id = c.id and o.status = 'BOUNCED' and o.open_amount > 0
        where (:allTenants = true or c.tenant_id = :tenantId)
          and (c.bounced_at is not null or c.imported_bounced_on is not null or c.status = 'BOUNCED')
          and c.status <> 'DRAFT'
          and l.status not in ('DRAFT', 'PENDING_SIGNATURE')
          and (cast(:propertyId as uuid) is null or c.property_id = :propertyId)
          and (:unrestricted = true or c.property_id in (:propertyIds))
          and (:settledOnly = false or o.id is null)
        order by c.cheque_date, c.seq_no, c.id
        """,
        countQuery = OPEN_DUE_CTE + """
        select count(*) from cheques c
             join leases l on l.id = c.lease_id
             left join open_due o on o.id = c.id and o.status = 'BOUNCED' and o.open_amount > 0
        where (:allTenants = true or c.tenant_id = :tenantId)
          and (c.bounced_at is not null or c.imported_bounced_on is not null or c.status = 'BOUNCED')
          and c.status <> 'DRAFT'
          and l.status not in ('DRAFT', 'PENDING_SIGNATURE')
          and (cast(:propertyId as uuid) is null or c.property_id = :propertyId)
          and (:unrestricted = true or c.property_id in (:propertyIds))
          and (:settledOnly = false or o.id is null)
        """, nativeQuery = true)
    Page<UUID> returnedIds(@Param("tenantId") UUID tenantId,
                           @Param("allTenants") boolean allTenants,
                           @Param("today") LocalDate today,
                           @Param("propertyId") UUID propertyId,
                           @Param("unrestricted") boolean unrestricted,
                           @Param("propertyIds") Collection<UUID> propertyIds,
                           @Param("settledOnly") boolean settledOnly,
                           Pageable pageable);

    /**
     * What {@link #OPEN_DUE_CTE} still carries on each of {@code ids} that is BOUNCED: {@code [UUID chequeId,
     * BigDecimal openAmount]}, the figure the Returned / replace queue and the Bounced tile read. A row absent from
     * the answer carries nothing (it is not BOUNCED any more, or its debt was closed). The ids come from rows the
     * caller already read under its own scope; the CTE is unrestricted by property for that reason, never by tenant.
     */
    @Query(value = OPEN_DUE_CTE + """
        select o.id, o.open_amount from open_due o
        where o.status = 'BOUNCED' and o.id in (:ids)
        """, nativeQuery = true)
    List<Object[]> bouncedOpenAmountsOf(@Param("tenantId") UUID tenantId,
                                        @Param("allTenants") boolean allTenants,
                                        @Param("today") LocalDate today,
                                        @Param("propertyId") UUID propertyId,
                                        @Param("unrestricted") boolean unrestricted,
                                        @Param("propertyIds") Collection<UUID> propertyIds,
                                        @Param("ids") Collection<UUID> ids);
}
