package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardActivityPageDTO;
import com.datagami.rentaxis.api.dto.DashboardVacancyDTO;
import com.datagami.rentaxis.api.dto.NonRenewalBuildingsDTO;
import com.datagami.rentaxis.api.dto.PortfolioPropertyDTO;
import com.datagami.rentaxis.api.dto.PortfolioUnitsPageDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.cheque.ChequeQueryService;
import com.datagami.rentaxis.core.service.renewal.NonRenewalRule;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.core.util.UnitFloors;
import com.datagami.rentaxis.domain.entity.Lease;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import com.datagami.rentaxis.domain.entity.enums.UnitStatus;
import com.datagami.rentaxis.domain.repository.BuildingRepository;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.LeaseRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import com.datagami.rentaxis.domain.repository.UnitRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The portfolio dashboard (client request, Dec 2026): a tile per property — what the
 * landlord calls a building — and one property's units below it.
 *
 * <p><b>One definition, two shapes.</b> Each figure is the summary's own query
 * ({@link DashboardService#getSummary}) grouped by property instead of summed: the
 * where clauses are shared constants on the repositories, so the tiles add up to the
 * portfolio cards by construction, and {@code PortfolioDashboardServiceIT} checks it.</p>
 *
 * <p><b>Scoped like the summary.</b> A property manager sees their assigned
 * properties only; every read runs in a read-only transaction so the Hibernate tenant
 * filter is on, and the reads that can name a property bind the organisation in SQL as
 * well. Another organisation's property id is a 404, never an empty page.</p>
 *
 * <p><b>Aggregates, not a walk.</b> The tiles are seven grouped queries whatever the
 * number of properties. A property's unit list reads the property's units as plain
 * columns (hundreds of rows), classifies and pages them in memory, then loads the
 * contracts of the page's units only.</p>
 */
@Service
@RequiredArgsConstructor
public class PortfolioDashboardService {

    /** The summary's "expiring" window. */
    static final int EXPIRING_SOON_DAYS = 30;
    /** The insights' look-ahead for contracts ending. */
    static final int EXPIRING_HORIZON_DAYS = 90;
    static final int MAX_PAGE_SIZE = 100;

    private static final List<String> STATUSES = List.of("OCCUPIED", "RESERVED", "VACANT", "MAINTENANCE");

    private final PropertyRepository propertyRepository;
    private final UnitRepository unitRepository;
    private final BuildingRepository buildingRepository;
    private final LeaseRepository leaseRepository;
    private final ChequeRepository chequeRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final PropertyScope propertyScope;
    private final NamedParameterJdbcTemplate jdbc;

    /** Every property the caller may see, oldest first, with its occupancy and {@code month}'s money (null: this month). */
    @Transactional(readOnly = true)
    public List<PortfolioPropertyDTO> properties(YearMonth month) {
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return List.of();
        }
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        LocalDate today = LocalDate.now();
        YearMonth m = month == null ? YearMonth.from(today) : month;
        LocalDate monthStart = m.atDay(1);
        LocalDate nextMonthStart = m.plusMonths(1).atDay(1);
        LocalDate lastMonthStart = m.minusMonths(1).atDay(1);
        boolean unrestricted = scope.unrestricted();
        var ids = scope.sqlIds();

        Map<UUID, PortfolioPropertyDTO> byId = occupancy(scope, tenant, today);
        if (byId.isEmpty()) {
            return List.of();
        }
        for (Object[] row : leaseRepository.countExpiringByPropertyInScope(today, today.plusDays(EXPIRING_SOON_DAYS), unrestricted, ids)) {
            with(byId, row[0], dto -> dto.setExpiringIn30Days(count(row[1])));
        }
        for (Object[] row : leaseRepository.countExpiringByPropertyInScope(today, today.plusDays(EXPIRING_HORIZON_DAYS), unrestricted, ids)) {
            with(byId, row[0], dto -> dto.setExpiringIn90Days(count(row[1])));
        }

        // --- The month's money, by due date (the summary's collection tile) ---
        String thisYm = ym(m);
        String lastYm = ym(m.minusMonths(1));
        for (Object[] row : chequeRepository.aggregateMonthlyByProperty(lastMonthStart, nextMonthStart, unrestricted, ids)) {
            String rowYm = (String) row[1];
            BigDecimal expected = nz(row[2]);
            BigDecimal collected = nz(row[3]);
            with(byId, row[0], dto -> {
                if (thisYm.equals(rowYm)) {
                    dto.setDueThisMonth(dto.getDueThisMonth().add(expected));
                    dto.setCollectedThisMonth(dto.getCollectedThisMonth().add(collected));
                } else if (lastYm.equals(rowYm)) {
                    dto.setDueLastMonth(dto.getDueLastMonth().add(expected));
                    dto.setCollectedLastMonth(dto.getCollectedLastMonth().add(collected));
                }
            });
        }
        for (Object[] row : chequeRepository.sumByStatusInAndChequeDateBetweenByProperty(
                DashboardService.OUTSTANDING, monthStart, nextMonthStart, unrestricted, ids)) {
            with(byId, row[0], dto -> dto.setPendingThisMonth(nz(row[1])));
        }
        for (Object[] row : chequeRepository.overdueByProperty(tenant.tenantId(), tenant.allTenants(), today, null,
                unrestricted, ChequeQueryService.nonEmpty(scope.propertyIds()))) {
            with(byId, row[0], dto -> dto.setOverdueAmount(nz(row[1])));
        }
        return new ArrayList<>(byId.values());
    }

    /**
     * Home's "Building-wise Vacancy" card: the portfolio's units by occupancy today and each building's vacancy, on
     * the Unit Status card's definitions ({@link #occupancy}): the portfolio's counts are the summary's
     * ({@code DashboardService#getSummary}) and each building's add up to them. Vacancy is vacant ÷ total units; a
     * reserved unit (a contract starting later) and one under maintenance are neither occupied nor vacant.
     */
    @Transactional(readOnly = true)
    public DashboardVacancyDTO vacancy() {
        return vacancyOn(LocalDate.now());
    }

    /**
     * {@link #vacancy()} with occupancy as of {@code day} (Home's Brief compares today with the first of the month).
     * The units are today's: a unit carries no date it was set up, so one added since counts on both days.
     */
    @Transactional(readOnly = true)
    public DashboardVacancyDTO vacancyOn(LocalDate day) {
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return new DashboardVacancyDTO(0, 0, 0, 0, 0, 0.0, List.of());
        }
        Map<UUID, PortfolioPropertyDTO> byId = occupancy(scope, Search.tenantOrSuperAdmin(), day);
        int total = 0, occupied = 0, vacant = 0, reserved = 0, maintenance = 0;
        List<DashboardVacancyDTO.Building> buildings = new ArrayList<>();
        for (PortfolioPropertyDTO p : byId.values()) {
            total += p.getTotalUnits();
            occupied += p.getOccupiedUnits();
            vacant += p.getVacantUnits();
            reserved += p.getReservedUnits();
            maintenance += p.getMaintenanceUnits();
            buildings.add(new DashboardVacancyDTO.Building(p.getId(), p.getNameEn(), p.getNameAr(), p.getTotalUnits(),
                    p.getOccupiedUnits(), p.getVacantUnits(), p.getReservedUnits(), p.getMaintenanceUnits(),
                    rate(p.getVacantUnits(), p.getTotalUnits())));
        }
        return new DashboardVacancyDTO(total, occupied, vacant, reserved, maintenance, rate(vacant, total), buildings);
    }

    /**
     * Home's "Non Renewal Buildings" card: each building the caller may see with at least one non-renewal unit whose
     * contract leaves between today and {@code months} (null: {@link NonRenewalRule#DASHBOARD_MONTHS}; 1 to 12) months
     * on, or is a holdover, by {@link NonRenewalRule#DASHBOARD}: a contract carrying a "Not renewing" mark, a notice to
     * vacate or the renter's "Move out" answer, with no renewal drafted or posted from it. Buildings by name.
     */
    @Transactional(readOnly = true)
    public NonRenewalBuildingsDTO nonRenewals(Integer months) {
        int n = months == null ? NonRenewalRule.DASHBOARD_MONTHS : Math.max(1, Math.min(months, 12));
        LocalDate today = LocalDate.now();
        LocalDate to = today.plusMonths(n);
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return new NonRenewalBuildingsDTO(n, today, to, List.of());
        }
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        Map<UUID, PortfolioPropertyDTO> tiles = occupancy(scope, tenant, today);
        MapSqlParameterSource params = scoped(tenant, scope).addValue("nrFrom", today).addValue("nrTo", to);
        List<NonRenewalBuildingsDTO.Building> out = new ArrayList<>();
        jdbc.query("""
                select u.property_id, count(distinct l.unit_id) as units,
                       count(distinct l.unit_id) filter (where """ + NonRenewalRule.HOLDOVER + """
                ) as holdovers,
                       max(""" + NonRenewalRule.LEAVES + ") filter (where not " + NonRenewalRule.HOLDOVER + """
                ) as last_end
                from leases l
                join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                where (:allTenants or l.tenant_id = :t)
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and """ + NonRenewalRule.DASHBOARD + """
                group by u.property_id
                """, params, rs -> {
            PortfolioPropertyDTO tile = tiles.get(rs.getObject("property_id", UUID.class));
            if (tile == null) {
                return;
            }
            int units = rs.getInt("units");
            java.sql.Date last = rs.getDate("last_end");
            LocalDate lastEnd = last == null ? null : last.toLocalDate();
            out.add(new NonRenewalBuildingsDTO.Building(tile.getId(), tile.getNameEn(), tile.getNameAr(),
                    tile.getTotalUnits(), units, rate(units, tile.getTotalUnits()), rs.getInt("holdovers"), lastEnd,
                    lastEnd == null ? 0 : NonRenewalRule.monthsAhead(today, lastEnd)));
        });
        out.sort(Comparator.comparing(NonRenewalBuildingsDTO.Building::nameEn, PortfolioDashboardService::naturalNullsLast)
                .thenComparing(NonRenewalBuildingsDTO.Building::propertyId));
        return new NonRenewalBuildingsDTO(n, today, to, out);
    }

    /** The activity types the Daily Activities list can be narrowed to. */
    static final List<String> ACTIVITY_TYPES = List.of(DashboardActivityPageDTO.NEW_CONTRACT, DashboardActivityPageDTO.RENEWAL);

    /**
     * Home's "Daily Activities": new contracts and renewals as they went on the books, newest first.
     *
     * <p>The source is the contract's own posting stamp, {@code leases.posted_at} and {@code leases.posted_by}, which
     * {@code LeasePostingService} writes when the contract is posted: the moment it became a contract, and the user who
     * posted it. A contract renewing another ({@code renewed_from_lease_id}) is a RENEWAL; any other posted contract
     * (a transfer to another unit included) a NEW_CONTRACT. Imports are not the day's activity and are left out: a
     * cut-over or acquisition contract (any of its posting journals carries an import batch, amendments included, or
     * the batch lists it) and a portfolio-workbook contract (it has no "drafted" event, which every contract drafted in
     * the app records and neither importer writes; a workbook of hundreds would otherwise flood the list). So is a
     * contract reverted to draft (its stamp is cleared).</p>
     *
     * @param from first day (Dubai) of the posting time, or null
     * @param to   last day (Dubai), inclusive, or null
     * @param type NEW_CONTRACT, RENEWAL, or null/blank for both
     */
    @Transactional(readOnly = true)
    public DashboardActivityPageDTO activities(LocalDate from, LocalDate to, String type, int page, int size) {
        String kind = type == null || type.isBlank() ? null : type.trim().toUpperCase(Locale.ROOT);
        if (kind != null && !ACTIVITY_TYPES.contains(kind)) {
            throw new BusinessRuleViolationException("type must be one of " + ACTIVITY_TYPES + ", not '" + type + "'");
        }
        if (from != null && to != null && to.isBefore(from)) {
            throw new BusinessRuleViolationException("The end date is before the start date.");
        }
        int pageSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int pageNo = Math.max(0, page);
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return new DashboardActivityPageDTO(List.of(), pageNo, pageSize, 0, 0);
        }
        MapSqlParameterSource params = scoped(Search.tenantOrSuperAdmin(), scope);
        String tables = """
                from leases l
                join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                join properties p on p.id = u.property_id and p.tenant_id = l.tenant_id
                """;
        // Imports are not the day's activity. A cut-over contract: any of its posting journals (not only the one
        // posting_journal_id names now: an amendment reposts without the batch and repoints it) carries the batch,
        // or the batch lists it. A cut-over or portfolio-workbook contract: it has no "drafted" event, which every
        // contract drafted in the app (new, renewal, transfer) records and neither importer writes.
        StringBuilder where = new StringBuilder("""
                where (:allTenants or l.tenant_id = :t)
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and l.posted_at is not null
                  and not exists (select 1 from journal_entries je
                                  where je.tenant_id = l.tenant_id and je.source_type = 'LEASE' and je.source_id = l.id
                                    and je.import_batch_id is not null)
                  and not exists (select 1 from import_batch_leases bl
                                  join import_batches b on b.id = bl.batch_id and b.tenant_id = l.tenant_id
                                  where bl.lease_id = l.id)
                  and exists (select 1 from lease_events e
                              where e.lease_id = l.id and e.tenant_id = l.tenant_id and e.previous_state is null)
                """);
        ZoneId zone = ZoneId.systemDefault();
        if (from != null) {
            where.append("  and l.posted_at >= :from\n");
            params.addValue("from", java.sql.Timestamp.from(from.atStartOfDay(zone).toInstant()));
        }
        if (to != null) {
            where.append("  and l.posted_at < :to\n");
            params.addValue("to", java.sql.Timestamp.from(to.plusDays(1).atStartOfDay(zone).toInstant()));
        }
        if (kind != null) {
            where.append(DashboardActivityPageDTO.RENEWAL.equals(kind)
                    ? "  and l.renewed_from_lease_id is not null\n" : "  and l.renewed_from_lease_id is null\n");
        }
        Long total = jdbc.queryForObject("select count(*) " + tables + where, params, Long.class);
        long totalElements = total == null ? 0 : total;
        int totalPages = (int) ((totalElements + pageSize - 1) / pageSize);
        params.addValue("limit", pageSize).addValue("offset", (long) pageNo * pageSize);
        // The poster is read by id; a SUPER_ADMIN acting for the organisation has no organisation of their own.
        List<DashboardActivityPageDTO.Item> items = jdbc.query("""
                select l.id, l.posted_at, l.posted_by, l.renewed_from_lease_id, l.contract_number, l.external_contract_ref,
                       u.unit_number, p.id as property_id, p.name_en, p.name_ar, p.code,
                       r.name_en as renter_en, r.name_ar as renter_ar,
                       coalesce(nullif(trim(us.name), ''), us.email) as user_name
                """ + tables + """
                left join renters r on r.id = l.renter_id and r.tenant_id = l.tenant_id
                left join users us on us.id = l.posted_by and (us.tenant_id = l.tenant_id or us.tenant_id is null)
                """ + where + """
                order by l.posted_at desc, l.id
                limit :limit offset :offset
                """, params, (rs, i) -> activity(rs));
        return new DashboardActivityPageDTO(items, pageNo, pageSize, totalElements, totalPages);
    }

    /**
     * Each property the caller may see, oldest first, with its buildings and its units by occupancy today: the
     * summary's Unit Status formula per property. OCCUPIED is a posted contract covering today
     * ({@link LeaseRepository#OCCUPIED_ON_IN_SCOPE}: a holdover ON_HOLD contract included, a terminated one through its
     * termination date); RESERVED a posted contract starting later on a unit nothing occupies; MAINTENANCE the unit's
     * flag where nothing occupies or reserves it; VACANT the rest. Shared by the tiles and the vacancy card, so the
     * two cannot disagree.
     */
    private Map<UUID, PortfolioPropertyDTO> occupancy(DashboardService.Scope scope, Search.TenantScope tenant, LocalDate today) {
        boolean unrestricted = scope.unrestricted();
        var ids = scope.sqlIds();
        Map<UUID, PortfolioPropertyDTO> byId = new LinkedHashMap<>();
        for (Object[] row : propertyRepository.dashboardTilesInScope(tenant.tenantId(), tenant.allTenants(), unrestricted, ids)) {
            PortfolioPropertyDTO dto = new PortfolioPropertyDTO();
            dto.setId(uuid(row[0]));
            dto.setNameEn((String) row[1]);
            dto.setNameAr((String) row[2]);
            dto.setCode((String) row[3]);
            byId.put(dto.getId(), dto);
        }
        if (byId.isEmpty()) {
            return byId;
        }

        for (Object[] row : buildingRepository.countByPropertyIds(byId.keySet())) {
            with(byId, row[0], dto -> dto.setBuildings(count(row[1])));
        }

        // --- Occupancy: the summary's formula per property ---
        for (Object[] row : unitRepository.countByPropertyAndStatusInScope(unrestricted, ids)) {
            int n = count(row[2]);
            with(byId, row[0], dto -> dto.setTotalUnits(dto.getTotalUnits() + n));
        }
        Set<UUID> occupiedUnits = new HashSet<>();
        for (Object[] row : leaseRepository.unitPropertyIdsOccupiedOnInScope(today, unrestricted, ids)) {
            if (occupiedUnits.add(uuid(row[0]))) {
                with(byId, row[1], dto -> dto.setOccupiedUnits(dto.getOccupiedUnits() + 1));
            }
        }
        Set<UUID> reservedUnits = new HashSet<>();
        for (Object[] row : leaseRepository.unitPropertyIdsReservedAfterInScope(today, unrestricted, ids)) {
            UUID unitId = uuid(row[0]);
            if (!occupiedUnits.contains(unitId) && reservedUnits.add(unitId)) {
                with(byId, row[1], dto -> dto.setReservedUnits(dto.getReservedUnits() + 1));
            }
        }
        // Maintenance only where no lease occupies or reserves the unit: the table's order.
        Map<UUID, Integer> maintenance = new HashMap<>();
        for (Object[] row : unitRepository.unitPropertyIdsWithStatusInScope(UnitStatus.MAINTENANCE, unrestricted, ids)) {
            UUID unitId = uuid(row[0]);
            if (!occupiedUnits.contains(unitId) && !reservedUnits.contains(unitId)) {
                maintenance.merge(uuid(row[1]), 1, Integer::sum);
            }
        }
        for (PortfolioPropertyDTO dto : byId.values()) {
            int maint = maintenance.getOrDefault(dto.getId(), 0);
            dto.setMaintenanceUnits(maint);
            dto.setVacantUnits(Math.max(0, dto.getTotalUnits() - dto.getOccupiedUnits() - dto.getReservedUnits() - maint));
            dto.setOccupancyRate(dto.getTotalUnits() == 0 ? 0.0 : (double) dto.getOccupiedUnits() / dto.getTotalUnits() * 100.0);
        }
        return byId;
    }

    /**
     * One property's units, filtered and paged, each with the contract that explains it
     * today. {@code floor} is a floor as {@link UnitFloors#floorOf} reads it ("" or null:
     * any); {@code status} one of OCCUPIED, RESERVED, VACANT, MAINTENANCE.
     */
    @Transactional(readOnly = true)
    public PortfolioUnitsPageDTO units(UUID propertyId, String floor, String status, UUID buildingId, int page, int size) {
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        // Not found, not forbidden: a 403 would confirm another organisation's id exists.
        if (scope.blocked() || (!scope.unrestricted() && !scope.propertyIds().contains(propertyId))
                || propertyRepository.findInTenant(propertyId, tenant.tenantId(), tenant.allTenants()).isEmpty()) {
            throw new NotFoundException("Property not found");
        }
        // PR #548 review r1: the same answer through the property scope, which is what
        // PropertyScopeCoverageTest reads for, and for the building filter's property.
        propertyScope.requireCanAccessProperty(propertyId);
        if (buildingId != null) {
            UUID buildingProperty = buildingRepository.findById(buildingId)
                    .filter(b -> tenant.allTenants() || java.util.Objects.equals(b.getTenantId(), tenant.tenantId()))
                    .map(b -> b.getProperty() == null ? null : b.getProperty().getId())
                    .orElse(null);
            if (!propertyId.equals(buildingProperty)) {
                throw new NotFoundException("Building not found");
            }
            propertyScope.requireCanAccessProperty(buildingProperty, "Building not found");
        }
        String wantedStatus = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        if (wantedStatus != null && !STATUSES.contains(wantedStatus)) {
            throw new BusinessRuleViolationException("status must be one of " + STATUSES + ", not '" + status + "'");
        }
        String wantedFloor = floor == null || floor.isBlank() ? null : floor.trim();
        int pageSize = Math.max(1, Math.min(size, MAX_PAGE_SIZE));
        int pageNo = Math.max(0, page);

        LocalDate today = LocalDate.now();
        List<UUID> only = List.of(propertyId);
        Set<UUID> occupied = new HashSet<>(leaseRepository.unitIdsOccupiedOnInScope(today, false, only));
        Set<UUID> reserved = new HashSet<>(leaseRepository.unitIdsReservedAfterInScope(today, false, only));

        List<UnitLine> all = new ArrayList<>();
        for (Object[] row : unitRepository.dashboardRowsOfProperty(propertyId, tenant.tenantId(), tenant.allTenants())) {
            UUID unitId = uuid(row[0]);
            String unitNumber = (String) row[1];
            String unitStatus = occupied.contains(unitId) ? "OCCUPIED"
                    : reserved.contains(unitId) ? "RESERVED"
                    : row[5] == UnitStatus.MAINTENANCE ? "MAINTENANCE" : "VACANT";
            all.add(new UnitLine(unitId, unitNumber, uuid(row[2]), (String) row[3], (String) row[4],
                    UnitFloors.floorOf(unitNumber), unitStatus, reserved.contains(unitId)));
        }

        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        STATUSES.forEach(s -> statusCounts.put(s, 0));
        all.forEach(u -> statusCounts.merge(u.status(), 1, Integer::sum));

        Map<UUID, PortfolioUnitsPageDTO.BuildingOption> buildings = new LinkedHashMap<>();
        all.stream().filter(u -> u.buildingId() != null)
                .sorted(Comparator.comparing(UnitLine::buildingNameEn, PortfolioDashboardService::naturalNullsLast))
                .forEach(u -> buildings.putIfAbsent(u.buildingId(),
                        new PortfolioUnitsPageDTO.BuildingOption(u.buildingId(), u.buildingNameEn(), u.buildingNameAr())));

        List<UnitLine> inBuilding = all.stream()
                .filter(u -> buildingId == null || buildingId.equals(u.buildingId()))
                .toList();
        TreeSet<String> floors = new TreeSet<>(UnitFloors.FLOOR_ORDER);
        inBuilding.forEach(u -> floors.add(u.floor()));

        List<UnitLine> matching = inBuilding.stream()
                .filter(u -> wantedFloor == null || wantedFloor.equals(u.floor()))
                .filter(u -> wantedStatus == null || wantedStatus.equals(u.status()))
                .sorted(Comparator.comparing(UnitLine::buildingNameEn, PortfolioDashboardService::naturalNullsLast)
                        .thenComparing(UnitLine::floor, UnitFloors.FLOOR_ORDER)
                        .thenComparing(UnitLine::unitNumber, UnitFloors::natural)
                        .thenComparing(UnitLine::unitId))
                .toList();

        int total = matching.size();
        int totalPages = (total + pageSize - 1) / pageSize;
        // Past the end (a filter or a refresh shrank the list): the last page, not an empty one.
        pageNo = Math.min(pageNo, Math.max(0, totalPages - 1));
        int from = Math.min(pageNo * pageSize, total);
        List<UnitLine> pageLines = matching.subList(from, Math.min(from + pageSize, total));

        Map<UUID, List<Lease>> leasesByUnit = new HashMap<>();
        if (!pageLines.isEmpty()) {
            for (Lease l : leaseRepository.currentOrUpcomingOnUnits(pageLines.stream().map(UnitLine::unitId).toList(), today)) {
                leasesByUnit.computeIfAbsent(l.getUnit().getId(), k -> new ArrayList<>()).add(l);
            }
        }
        List<PortfolioUnitsPageDTO.Row> rows = pageLines.stream()
                .map(u -> row(u, leasesByUnit.getOrDefault(u.unitId(), List.of()), today))
                .toList();

        return new PortfolioUnitsPageDTO(rows, pageNo, pageSize, total, totalPages,
                floors.stream().filter(f -> !f.isEmpty()).toList(), new ArrayList<>(buildings.values()), statusCounts);
    }

    private record UnitLine(UUID unitId, String unitNumber, UUID buildingId, String buildingNameEn, String buildingNameAr,
                            String floor, String status, boolean nextBooked) {
    }

    /** The contract that explains the unit, and the note the table shows beside it. */
    private static PortfolioUnitsPageDTO.Row row(UnitLine u, List<Lease> leases, LocalDate today) {
        Lease upcoming = leases.stream()
                .filter(l -> l.getStartDate() != null && l.getStartDate().isAfter(today))
                .filter(l -> l.getStatus() == LeaseStatus.ACTIVE || l.getStatus() == LeaseStatus.NOTICE_GIVEN)
                .min(Comparator.comparing(Lease::getStartDate))
                .orElse(null);
        Lease lease = null;
        String note = null;
        LocalDate noteDate = null;
        switch (u.status()) {
            case "OCCUPIED" -> {
                lease = leases.stream()
                        .filter(l -> l.getStartDate() == null || !l.getStartDate().isAfter(today))
                        .max(Comparator.comparing(Lease::getStartDate, Comparator.nullsFirst(Comparator.naturalOrder())))
                        .orElse(null);
                if (u.nextBooked() && upcoming != null) {
                    // A renewal only when the next contract says it renews this one;
                    // another renter's booking is just the next contract.
                    note = lease != null && lease.getId() != null && lease.getId().equals(upcoming.getRenewedFromLeaseId())
                            ? "RENEWAL_BOOKED" : "NEXT_CONTRACT";
                    noteDate = upcoming.getStartDate();
                } else if (lease != null && expiringWithin(lease, today, today.plusDays(EXPIRING_HORIZON_DAYS))) {
                    note = "EXPIRING";
                    noteDate = lease.getEndDate();
                } else if (lease != null && leavingWithin(lease, today, today.plusDays(EXPIRING_HORIZON_DAYS))) {
                    // Notice given or terminated early: not "expiring" (the tiles' count is
                    // ACTIVE contracts), but the unit is about to fall vacant all the same.
                    note = "LEAVING";
                    noteDate = endOf(lease);
                }
            }
            case "RESERVED" -> {
                lease = upcoming;
                note = "BOOKING";
                noteDate = upcoming == null ? null : upcoming.getStartDate();
            }
            case "MAINTENANCE" -> note = "UNDER_MAINTENANCE";
            default -> note = "READY_TO_LEASE";
        }
        return new PortfolioUnitsPageDTO.Row(u.unitId(), u.unitNumber(), u.buildingId(), u.buildingNameEn(), u.buildingNameAr(),
                u.floor(), u.status(),
                lease == null ? null : lease.getId(),
                lease == null || lease.getRenter() == null ? null : lease.getRenter().getNameEn(),
                lease == null || lease.getRenter() == null ? null : lease.getRenter().getNameAr(),
                lease == null ? null : lease.getStartDate(),
                lease == null ? null : endOf(lease),
                lease == null ? null : LeaseService.monthlyRentOf(lease),
                note, noteDate);
    }

    /**
     * The tiles' "expiring" ({@link LeaseRepository#EXPIRING_IN_SCOPE}) for one lease: an
     * ACTIVE contract whose end date falls in {@code [from, to]}. The row's EXPIRING note
     * uses this same rule as the tile's count, so a unit never shows "Ends in" for a
     * contract the count leaves out. The converse does not hold: a counted contract whose
     * unit already has its next contract booked is noted RENEWAL_BOOKED or NEXT_CONTRACT.
     */
    static boolean expiringWithin(Lease lease, LocalDate from, LocalDate to) {
        LocalDate end = lease.getEndDate();
        return lease.getStatus() == LeaseStatus.ACTIVE && end != null && !end.isBefore(from) && !end.isAfter(to);
    }

    /**
     * A tenancy on its way out that the expiring count leaves out: notice given, or
     * terminated with a termination date still to come, ending in {@code [from, to]}
     * (the termination date when there is one).
     */
    static boolean leavingWithin(Lease lease, LocalDate from, LocalDate to) {
        boolean leaving = lease.getStatus() == LeaseStatus.NOTICE_GIVEN
                || (lease.getStatus() == LeaseStatus.TERMINATED && lease.getTerminatedOn() != null);
        LocalDate end = endOf(lease);
        return leaving && end != null && !end.isBefore(from) && !end.isAfter(to);
    }

    /** The day the tenancy ends: a termination date cuts the term short. */
    private static LocalDate endOf(Lease lease) {
        return lease.getTerminatedOn() != null ? lease.getTerminatedOn() : lease.getEndDate();
    }

    /** The organisation and the property scope, as every dashboard SQL read binds them. */
    private static MapSqlParameterSource scoped(Search.TenantScope tenant, DashboardService.Scope scope) {
        return new MapSqlParameterSource("t", tenant.tenantId())
                .addValue("allTenants", tenant.allTenants())
                .addValue("unrestricted", scope.unrestricted())
                .addValue("propertyIds", scope.sqlIds());
    }

    private static DashboardActivityPageDTO.Item activity(java.sql.ResultSet rs) throws java.sql.SQLException {
        String contractNo = null;
        long n = rs.getLong("contract_number");
        if (!rs.wasNull()) {
            contractNo = LeaseService.displayContractNumber(rs.getString("code"), n);
        }
        if (contractNo == null) {
            String ref = rs.getString("external_contract_ref");
            contractNo = ref == null || ref.isBlank() ? null : ref.strip();
        }
        java.sql.Timestamp at = rs.getTimestamp("posted_at");
        return new DashboardActivityPageDTO.Item(
                rs.getObject("id", UUID.class),
                at == null ? null : at.toInstant(),
                rs.getObject("posted_by", UUID.class),
                rs.getString("user_name"),
                rs.getObject("renewed_from_lease_id", UUID.class) != null
                        ? DashboardActivityPageDTO.RENEWAL : DashboardActivityPageDTO.NEW_CONTRACT,
                contractNo,
                rs.getString("unit_number"),
                rs.getObject("property_id", UUID.class),
                rs.getString("name_en"),
                rs.getString("name_ar"),
                rs.getString("renter_en"),
                rs.getString("renter_ar"));
    }

    /** {@code part} of {@code total} as a percentage, 0 when there is nothing to divide. */
    private static double rate(int part, int total) {
        return total == 0 ? 0.0 : (double) part / total * 100.0;
    }

    private static int naturalNullsLast(String a, String b) {
        if (a == null || b == null) {
            return Objects.equals(a, b) ? 0 : a == null ? 1 : -1;
        }
        return UnitFloors.natural(a, b);
    }

    private static void with(Map<UUID, PortfolioPropertyDTO> byId, Object propertyId,
                             java.util.function.Consumer<PortfolioPropertyDTO> action) {
        PortfolioPropertyDTO dto = byId.get(uuid(propertyId));
        if (dto != null) {
            action.accept(dto);
        }
    }

    private static String ym(YearMonth m) {
        return String.format("%04d-%02d", m.getYear(), m.getMonthValue());
    }

    private static UUID uuid(Object value) {
        if (value == null) return null;
        return value instanceof UUID u ? u : UUID.fromString(value.toString());
    }

    private static int count(Object value) {
        return value == null ? 0 : ((Number) value).intValue();
    }

    private static BigDecimal nz(Object value) {
        if (value == null) return BigDecimal.ZERO;
        return value instanceof BigDecimal b ? b : new BigDecimal(value.toString());
    }
}
