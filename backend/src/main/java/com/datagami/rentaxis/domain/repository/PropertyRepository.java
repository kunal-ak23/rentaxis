package com.datagami.rentaxis.domain.repository;

import com.datagami.rentaxis.domain.entity.Property;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Repository
public interface PropertyRepository extends JpaRepository<Property, UUID> {

    /** S16-14: {@code [id, nameEn, booksStartDate]} of each of {@code ids} — an acquired property's own books start. */
    @org.springframework.data.jpa.repository.Query(
            "select p.id, p.nameEn, p.booksStartDate from Property p where p.id in :ids")
    java.util.List<Object[]> booksStartOf(@org.springframework.data.repository.query.Param("ids") java.util.Collection<UUID> ids);

    /**
     * How many live (not archived) properties the caller may see — the dashboard's first tile.
     *
     * <p>{@code unrestricted}/{@code propertyIds} are the register's scoping shape
     * ({@code LeaseAccessPolicy.visiblePropertyIds}). A caller scoped to nothing is
     * answered without a query at all, so {@code propertyIds} is never empty here.</p>
     */
    @Query("""
        select count(p) from Property p
        where (:unrestricted = true or p.id in :propertyIds)
          and p.archivedAt is null
        """)
    long countInScope(@Param("unrestricted") boolean unrestricted,
                      @Param("propertyIds") Collection<UUID> propertyIds);

    /**
     * Portfolio dashboard tiles: {@code [UUID id, String nameEn, String nameAr, String code]}
     * of each property the caller may see, oldest first (the order they were set up or
     * imported in). Bound to the organisation in SQL; {@code allTenants} is a SUPER_ADMIN
     * with none selected. {@code propertyIds} is never empty (a sentinel when unrestricted).
     */
    @Query(value = """
        select p.id, p.name_en, p.name_ar, p.code from properties p
        where (:allTenants = true or p.tenant_id = :tenantId)
          and (:unrestricted = true or p.id in (:propertyIds))
          and p.archived_at is null
        order by p.created_at asc, p.name_en asc, p.id asc
        """, nativeQuery = true)
    List<Object[]> dashboardTilesInScope(@Param("tenantId") UUID tenantId,
                                         @Param("allTenants") boolean allTenants,
                                         @Param("unrestricted") boolean unrestricted,
                                         @Param("propertyIds") Collection<UUID> propertyIds);

    /** The property if it is this organisation's ({@code allTenants}: a SUPER_ADMIN with none selected). */
    @Query("select p from Property p where p.id = :id and (:allTenants = true or p.tenantId = :tenantId)")
    java.util.Optional<Property> findInTenant(@Param("id") UUID id, @Param("tenantId") UUID tenantId,
                                              @Param("allTenants") boolean allTenants);
    /**
     * @deprecated Relies on the {@code tenantFilter} Hibernate filter being
     *     enabled by {@code TenantAspect} on the current session. That works
     *     in the typical request path but is fragile under {@code @Async} or
     *     any code path where the aspect doesn't fire. Prefer
     *     {@link #findByTenantIdAndNameEnIn(UUID, Collection)} which makes
     *     the tenant scope explicit at the SQL level.
     */
    @Deprecated
    List<Property> findByNameEnIn(Collection<String> names);

    /**
     * Explicit tenant-scoped variant. Doesn't depend on the Hibernate
     * filter, so it stays correct under async/AOP-bypass paths.
     */
    List<Property> findByTenantIdAndNameEnIn(UUID tenantId, Collection<String> names);

    /**
     * The same, matching names case-insensitively and ignoring blanks around the stored
     * name ("Marina Heights " is "marina heights"); {@code lowerNames} must already be
     * {@code SheetCells.nameKey}s. #555 review, minor 3: the stored name is trimmed of
     * exactly what {@code SheetCells.clean} trims — whitespace, the Unicode space
     * separators (a non-breaking space among them), the zero-width space and the BOM —
     * at both ends only, as nameKey does, so a name matches here exactly when its key does.
     */
    @Query(value = "select * from properties p where p.tenant_id = :tenantId and lower(regexp_replace(p.name_en,"
            + " '^[\\s\\u0085\\u00a0\\u1680\\u2000-\\u200b\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff\\u001c-\\u001f]+"
            + "|[\\s\\u0085\\u00a0\\u1680\\u2000-\\u200b\\u2028\\u2029\\u202f\\u205f\\u3000\\ufeff\\u001c-\\u001f]+$',"
            + " '', 'g')) in (:lowerNames)", nativeQuery = true)
    List<Property> findByTenantIdAndNameEnLowerIn(@Param("tenantId") UUID tenantId,
                                                  @Param("lowerNames") Collection<String> lowerNames);

    /**
     * Explicit tenant-scoped existence check. Used to verify a property
     * belongs to a given tenant before assigning it to a user, without
     * relying on the {@code tenantFilter} aspect.
     */
    boolean existsByIdAndTenantId(UUID id, UUID tenantId);

    /**
     * Explicit tenant-scoped batch lookup by id. Exists so the gate-pass
     * summaries can resolve property names for a whole list in one query
     * instead of one per row, and so guard-facing paths carry their tenant
     * scope in the SQL rather than depending on the {@code tenantFilter}
     * aspect having fired.
     *
     * <p>Prefer this over {@link #findAllById(Iterable)} on any tenant-scoped
     * path: a cross-tenant id passed to that one is caught only by the filter.
     */
    List<Property> findByTenantIdAndIdIn(UUID tenantId, Collection<UUID> ids);

    /** Explicitly tenant-scoped portfolio ordering for finance summaries. */
    List<Property> findByTenantIdOrderByNameEnAsc(UUID tenantId);
}
