package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.core.util.NaturalOrderComparator;
import com.datagami.rentaxis.domain.entity.Unit;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

@Repository
public interface UnitRepository extends JpaRepository<Unit, UUID> {
    /**
     * A property's units, in the order a human reads a building: by unit number.
     *
     * <p>The ordering is stated here rather than left to the database, which
     * returned them in insertion-adjacent but effectively arbitrary order —
     * creating A-101 … A-302 in sequence listed back as A-101, A-201, A-102,
     * A-103, A-203, A-202, A-301, A-302. Unusable for a tower of any size, and
     * it also made the list jump around as rows were updated.</p>
     *
     * <p>{@code order by u.unitNumber asc} in SQL is lexicographic — it put
     * "A-1001" before "A-201" — so the actual ordering is done in Java with
     * {@link NaturalOrderComparator}, which reads a trailing run of digits as a
     * number. The query below fetches unsorted; sorting the fetched (small,
     * per-property) list is cheaper than teaching Postgres to do it.</p>
     */
    default List<Unit> findByPropertyId(UUID propertyId) {
        List<Unit> units = findByPropertyIdUnordered(propertyId);
        units.sort(Comparator.comparing(Unit::getUnitNumber, NaturalOrderComparator.INSTANCE));
        return units;
    }

    @Query("select u from Unit u where u.property.id = :propertyId")
    List<Unit> findByPropertyIdUnordered(@Param("propertyId") UUID propertyId);

    /**
     * Contract pack (client, 5 Dec 2026): the units of one building, for the approval
     * forms' building statistics. Tenant-scoped in the query itself, not only by the
     * Hibernate filter, so a caller with no tenant context (a super admin) still
     * reads one organisation's building.
     */
    @Query("select u from Unit u where u.tenantId = :tenantId and u.property.id = :propertyId and u.building.id = :buildingId")
    List<Unit> findPackPlaceInBuilding(@Param("tenantId") UUID tenantId, @Param("propertyId") UUID propertyId,
                                       @Param("buildingId") UUID buildingId);

    /** The same for a property whose units name no building: the property's units without one. */
    @Query("select u from Unit u where u.tenantId = :tenantId and u.property.id = :propertyId and u.building is null")
    List<Unit> findPackPlaceWithoutBuilding(@Param("tenantId") UUID tenantId, @Param("propertyId") UUID propertyId);

    /**
     * Unit counts per status within the caller's properties — the dashboard's
     * occupancy tiles in one aggregate rather than a scan the service then walks.
     *
     * <p>Returns {@code [UnitStatus, Long count]}. Statuses with no units are
     * absent; the caller zero-fills. Scoping is the register's shape, and a caller
     * scoped to nothing is answered without a query, so {@code propertyIds} is
     * never empty. Units of an archived property or building (changeset 227) are not
     * counted.</p>
     */
    @Query("""
        select u.status, count(u) from Unit u left join u.building b
        where (:unrestricted = true or u.property.id in :propertyIds)
          and u.property.archivedAt is null and (b is null or b.archivedAt is null)
        group by u.status
        """)
    List<Object[]> countByStatusInScope(@Param("unrestricted") boolean unrestricted,
                                        @Param("propertyIds") Collection<UUID> propertyIds);

    /** {@link #countByStatusInScope} per property: {@code [UUID propertyId, UnitStatus, Long count]}. */
    @Query("""
        select u.property.id, u.status, count(u) from Unit u left join u.building b
        where (:unrestricted = true or u.property.id in :propertyIds)
          and u.property.archivedAt is null and (b is null or b.archivedAt is null)
        group by u.property.id, u.status
        """)
    List<Object[]> countByPropertyAndStatusInScope(@Param("unrestricted") boolean unrestricted,
                                                   @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * The units with a stored {@code status}, within the caller's properties:
     * {@code [UUID unitId, UUID propertyId]}. The dashboard counts a MAINTENANCE unit as
     * "maintenance" only when no lease occupies or reserves it (a leased unit keeps its
     * MAINTENANCE flag, see {@code LeaseService.applyHolder}), so it needs the ids.
     */
    @Query("""
        select u.id, u.property.id from Unit u left join u.building b
        where u.status = :status
          and (:unrestricted = true or u.property.id in :propertyIds)
          and u.property.archivedAt is null and (b is null or b.archivedAt is null)
        """)
    List<Object[]> unitPropertyIdsWithStatusInScope(@Param("status") UnitStatus status,
                                                    @Param("unrestricted") boolean unrestricted,
                                                    @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * Portfolio dashboard: one property's units as plain columns —
     * {@code [UUID id, String unitNumber, UUID buildingId, String buildingNameEn,
     * String buildingNameAr, UnitStatus status]}. Bound to the organisation here as well
     * as by the tenant filter; {@code allTenants} is a SUPER_ADMIN with none selected.
     */
    @Query("""
        select u.id, u.unitNumber, b.id, b.nameEn, b.nameAr, u.status from Unit u left join u.building b
        where u.property.id = :propertyId and (:allTenants = true or u.tenantId = :tenantId)
        """)
    List<Object[]> dashboardRowsOfProperty(@Param("propertyId") UUID propertyId,
                                           @Param("tenantId") UUID tenantId,
                                           @Param("allTenants") boolean allTenants);

    @EntityGraph(attributePaths = "property")
    List<Unit> findByIdIn(Collection<UUID> ids);

    /** Attached parking: the units bays point at, with their buildings, scoped to the tenant in SQL. */
    @Query("select u from Unit u left join fetch u.building where u.tenantId = :tenantId and u.id in :ids")
    List<Unit> findWithBuildingByTenantIdAndIdIn(@Param("tenantId") UUID tenantId,
                                                 @Param("ids") Collection<UUID> ids);

    /** Attached parking: one unit with its property and building, scoped to the tenant in SQL. */
    @Query("select u from Unit u join fetch u.property left join fetch u.building where u.tenantId = :tenantId and u.id = :id")
    Optional<Unit> findWithPlaceByTenantIdAndId(@Param("tenantId") UUID tenantId, @Param("id") UUID id);


    /**
     * Locks the unit row so an occupancy check and the status flip that follows
     * it cannot interleave with a concurrent activation of another lease on the
     * same unit. See LeaseService.claimUnitForLease.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT u FROM Unit u WHERE u.id = :id")
    Optional<Unit> findByIdForUpdate(@Param("id") UUID id);

    /** [propertyId, unit count] for the tenant, in one query (the P&L's allocation by units). */
    @Query("select u.property.id, count(u) from Unit u where u.tenantId = :tenantId and u.property is not null group by u.property.id")
    List<Object[]> countByProperty(@Param("tenantId") UUID tenantId);

    /** R2 N-1: units whose stored fields say a lease holds them — the ones a nightly sync may release. */
    @Query("""
        select u from Unit u
        where u.status = com.datagami.rentaxis.domain.entity.enums.UnitStatus.OCCUPIED
           or u.currentTenantName is not null
        """)
    List<Unit> findStoredAsHeld();

    /**
     * Scale P1-3/P1-6: the units list and picker, filtered and paged in the database.
     * {@code q} is {@code %term%}, lowercased and trimmed, matched against the unit number,
     * the current tenant's name and the property's name; {@code floorPrefix} is the
     * unit-number prefix a floor's units share ({@code "07%"} for 07-01, 07-02 ...).
     * {@code excludeStatus} drops one status (QA-37: the wizard's widened picker
     * never offers MAINTENANCE units), filtered here so the page stays full.
     */
    @org.springframework.data.jpa.repository.Query("""
        select u from Unit u
        where u.tenantId = :tenantId
          and (cast(:propertyId as java.util.UUID) is null or u.property.id = :propertyId)
          and (cast(:buildingId as java.util.UUID) is null or u.building.id = :buildingId)
          and (cast(:status as string) is null or u.status = :status)
          and (cast(:excludeStatus as string) is null or u.status is null or u.status <> :excludeStatus)
          and (cast(:floorPrefix as string) is null or u.unitNumber like :floorPrefix)
          and (cast(:q as string) is null
               or lower(u.unitNumber) like :q or lower(u.currentTenantName) like :q
               or lower(u.property.nameEn) like :q)
          and (:unrestricted = true or u.property.id in :propertyIds)
        """)
    org.springframework.data.domain.Page<Unit> searchPaged(
            @org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
            @org.springframework.data.repository.query.Param("propertyId") UUID propertyId,
            @org.springframework.data.repository.query.Param("buildingId") UUID buildingId,
            @org.springframework.data.repository.query.Param("status") com.datagami.rentaxis.domain.entity.enums.UnitStatus status,
            @org.springframework.data.repository.query.Param("excludeStatus") com.datagami.rentaxis.domain.entity.enums.UnitStatus excludeStatus,
            @org.springframework.data.repository.query.Param("floorPrefix") String floorPrefix,
            @org.springframework.data.repository.query.Param("q") String q,
            @org.springframework.data.repository.query.Param("unrestricted") boolean unrestricted,
            @org.springframework.data.repository.query.Param("propertyIds") java.util.Collection<UUID> propertyIds,
            org.springframework.data.domain.Pageable pageable);

    /** The named units of the caller's organisation with their property, scoped like {@link #searchPaged}. */
    @org.springframework.data.jpa.repository.Query("""
        select u from Unit u join fetch u.property left join fetch u.building
        where u.tenantId = :tenantId and u.id in :ids
          and (:unrestricted = true or u.property.id in :propertyIds)
        """)
    List<Unit> findNamed(@org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
                         @org.springframework.data.repository.query.Param("ids") java.util.Collection<UUID> ids,
                         @org.springframework.data.repository.query.Param("unrestricted") boolean unrestricted,
                         @org.springframework.data.repository.query.Param("propertyIds") java.util.Collection<UUID> propertyIds);

    /**
     * Unit count, vacancies and rent totals per property in one statement (scale: the
     * properties list ran two queries per property).
     * Row: propertyId, units, vacant, Σ expectedRent, Σ actualRent.
     */
    @org.springframework.data.jpa.repository.Query("""
        select u.property.id, count(u),
               sum(case when u.status = com.datagami.rentaxis.domain.entity.enums.UnitStatus.VACANT then 1 else 0 end),
               sum(coalesce(u.expectedRent, 0)), sum(coalesce(u.actualRent, 0))
        from Unit u where u.property.id in :propertyIds group by u.property.id
        """)
    List<Object[]> statsByProperty(@org.springframework.data.repository.query.Param("propertyIds") java.util.Collection<UUID> propertyIds);

    /**
     * 7 Dec 2026 meeting: the units of these properties with their property and building
     * loaded, for a portfolio import that adds to an existing property (it runs outside a
     * transaction). Tenant-scoped in the query itself.
     */
    @org.springframework.data.jpa.repository.Query(
            "select u from Unit u join fetch u.property left join fetch u.building"
                    + " where u.tenantId = :tenantId and u.property.id in :propertyIds")
    List<Unit> findWithPlaceByTenantIdAndPropertyIdIn(
            @org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
            @org.springframework.data.repository.query.Param("propertyIds") Collection<UUID> propertyIds);

    /** Units of a tenant carrying this DEWA premise number (at most one, by the unique index). */
    @org.springframework.data.jpa.repository.Query(
            "select u from Unit u where u.tenantId = :tenantId and u.dewaPremiseNumber = :dewa")
    List<Unit> findByTenantIdAndDewaPremiseNumber(@org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
                                                  @org.springframework.data.repository.query.Param("dewa") String dewa);

    /** Units of a tenant holding any of these DEWA premise numbers, property loaded (import validation: one query per sheet). */
    @org.springframework.data.jpa.repository.Query(
            "select u from Unit u join fetch u.property where u.tenantId = :tenantId and u.dewaPremiseNumber in :dewas")
    List<Unit> findByTenantIdAndDewaPremiseNumberIn(@org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
                                                    @org.springframework.data.repository.query.Param("dewas") Collection<String> dewas);

    /** Break-it R3 ops3 F1: the unit numbers already in one building (the uniqueness scope of a unit in a building). */
    @org.springframework.data.jpa.repository.Query(
            "select u.unitNumber from Unit u where u.tenantId = :tenantId and u.building.id = :buildingId")
    List<String> unitNumbersInBuilding(@org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
                                       @org.springframework.data.repository.query.Param("buildingId") UUID buildingId);

    /** Break-it R3 ops3 F1: the unit numbers of a property's units that sit in no building. */
    @org.springframework.data.jpa.repository.Query(
            "select u.unitNumber from Unit u where u.tenantId = :tenantId and u.property.id = :propertyId and u.building is null")
    List<String> unitNumbersWithoutBuilding(@org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
                                            @org.springframework.data.repository.query.Param("propertyId") UUID propertyId);

    /** One row of the promoter developer API's units feed. */
    interface PartnerFeedRow {
        UUID getUnitId();
        String getUnitNumber();
        UUID getPropertyId();
        String getPropertyName();
    }

    /**
     * The units of the properties {@code promoterUserId} is granted, in feed order
     * (property name, unit number, unit id). The tenant is checked on the unit, the
     * grant and the property, and the grant is the promoter's own: the Hibernate
     * tenant filter is not what keeps another organisation's or promoter's rows out.
     * Order is stated here once; the paging and the fingerprint both read this list.
     */
    @Query("""
        select u.id as unitId, u.unitNumber as unitNumber, p.id as propertyId, p.nameEn as propertyName
        from Unit u join u.property p, PromoterProperty pp
        where pp.propertyId = p.id
          and pp.userId = :promoterUserId
          and pp.tenantId = :tenantId
          and u.tenantId = :tenantId
          and p.tenantId = :tenantId
        order by p.nameEn asc, u.unitNumber asc, u.id asc
        """)
    List<PartnerFeedRow> findPartnerFeedRows(@Param("tenantId") UUID tenantId,
                                             @Param("promoterUserId") UUID promoterUserId);
}
