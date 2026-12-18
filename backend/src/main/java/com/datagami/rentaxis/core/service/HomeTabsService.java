package com.datagami.rentaxis.core.service;

import com.datagami.rentaxis.api.dto.DashboardActivityPageDTO;
import com.datagami.rentaxis.api.dto.DashboardBriefDTO;
import com.datagami.rentaxis.api.dto.DashboardChequeReturnsDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalActivityDTO;
import com.datagami.rentaxis.api.dto.DashboardRenewalsDTO;
import com.datagami.rentaxis.api.dto.DashboardVacancyDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.core.security.LeaseAccessPolicy;
import com.datagami.rentaxis.core.service.cheque.BounceHistory;
import com.datagami.rentaxis.core.service.cheque.BouncedDebt;
import com.datagami.rentaxis.core.service.renewal.NonRenewalRule;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.domain.entity.Cheque;
import com.datagami.rentaxis.domain.entity.enums.ChequeFollowUpStatus;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import com.datagami.rentaxis.domain.repository.PropertyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Home's three tabs (client meeting, 16 Dec 2026): Brief, Leasing &amp; renewals, Cheque returns.
 *
 * <p><b>Reused, not redefined.</b> Occupancy is {@link PortfolioDashboardService#vacancy()} (the Unit Status card's
 * formula); "not renewing" is {@link NonRenewalRule#SIGNAL}; a returned cheque's history is {@link BounceHistory} and
 * what of it is still owed is {@link BouncedDebt#openAmountsAt} (the owner statement's reading), so the figures here
 * cannot drift from the cards and reports they sit beside.</p>
 *
 * <p><b>Scoped like the rest of Home.</b> Every read runs in a read-only transaction (the tenant filter is on), binds
 * the organisation in SQL as well, and keeps to the caller's properties ({@link DashboardService.Scope}): a property
 * manager sees their assigned buildings only. The buildings are the Home tiles' (archived properties left out), and
 * each total is the sum of its building rows.</p>
 */
@Service
@RequiredArgsConstructor
public class HomeTabsService {

    /** The Leasing tab's look-ahead for renewals due. */
    public static final int RENEWAL_DAYS = 100;
    /**
     * The renewal-notice window (client mock-up, 17 Dec 2026: "110-93 days"): a notice is due for a contract ending
     * between these many days ahead (inclusive). There is no notice record yet, so "pending" is a contract with no
     * renewal drafted and no "not renewing" signal.
     */
    public static final int NOTICE_FROM_DAYS = 93;
    public static final int NOTICE_TO_DAYS = 110;
    /** The notice pipeline: notice windows opening within this many days after the current one. */
    public static final int UPCOMING_DAYS = 105;
    /** The Brief's renewal months: this month and the next three. */
    public static final int BRIEF_MONTHS = 4;

    static final String RENEWED = "RENEWED";
    static final String DRAFTED = "DRAFTED";
    static final String NOT_RENEWING = "NOT_RENEWING";
    static final String PENDING = "PENDING";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");

    // lease_events.created_at is a zone-less timestamp holding UTC wall time (the database session runs on UTC;
    // see spring.datasource.hikari.connection-init-sql). The queries below read it as
    // (e.created_at at time zone 'UTC'), an instant, so it compares with instants bound from the JVM's Dubai zone.
    // Compared raw, the first four hours of a Dubai day fell on the day before.

    private final PortfolioDashboardService portfolio;
    private final PropertyRepository propertyRepository;
    private final ChequeRepository chequeRepository;
    private final LeaseAccessPolicy leaseAccessPolicy;
    private final BounceHistory bounceHistory;
    private final BouncedDebt bouncedDebt;
    private final NamedParameterJdbcTemplate jdbc;

    // ------------------------------------------------------------------ Brief

    /**
     * The Brief: headline figures today and on the first of the month, and per building its units by occupancy,
     * renewals pending by month, expired contracts, legal cases, returned cheques outstanding with their most urgent
     * follow-up status, today's posted contracts, and the renewal notices due now and coming up.
     */
    @Transactional(readOnly = true)
    public DashboardBriefDTO brief() {
        LocalDate today = LocalDate.now();
        YearMonth first = YearMonth.from(today);
        LocalDate monthStart = first.atDay(1);
        List<String> months = new ArrayList<>();
        for (int i = 0; i < BRIEF_MONTHS; i++) {
            months.add(first.plusMonths(i).toString());
        }
        DashboardVacancyDTO vacancy = portfolio.vacancyOn(today);
        DashboardVacancyDTO atStart = portfolio.vacancyOn(monthStart);
        DashboardChequeReturnsDTO cheques = chequeReturns(monthStart, today, today);
        Map<UUID, DashboardChequeReturnsDTO.Figures> chequesBy = new HashMap<>();
        cheques.buildings().forEach(b -> chequesBy.put(b.propertyId(), b.figures()));

        Map<UUID, BriefCounts> by = new HashMap<>();
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (!scope.blocked()) {
            Search.TenantScope tenant = Search.tenantOrSuperAdmin();
            LocalDate monthsEnd = first.plusMonths(BRIEF_MONTHS - 1).atEndOfMonth();
            LocalDate noticeFrom = today.plusDays(NOTICE_FROM_DAYS);
            LocalDate noticeTo = today.plusDays(NOTICE_TO_DAYS);
            LocalDate upcomingTo = noticeTo.plusDays(UPCOMING_DAYS);
            LocalDate readTo = monthsEnd.isAfter(upcomingTo) ? monthsEnd : upcomingTo;
            // From today: a contract that ended earlier this month unrenewed is an expired contract, not a renewal.
            for (RenewalRow r : renewalRows(scope, tenant, today, readTo)) {
                if (!PENDING.equals(r.state())) {
                    continue;
                }
                BriefCounts c = by.computeIfAbsent(r.propertyId(), k -> new BriefCounts());
                int idx = months.indexOf(YearMonth.from(r.endDate()).toString());
                if (idx >= 0) {
                    c.pending[idx]++;
                }
                if (!r.endDate().isBefore(noticeFrom) && !r.endDate().isAfter(noticeTo)) {
                    c.noticesDue++;
                    int days = (int) ChronoUnit.DAYS.between(today, r.endDate());
                    c.nearest = c.nearest == null ? days : Math.min(c.nearest, days);
                } else if (r.endDate().isAfter(noticeTo) && !r.endDate().isAfter(upcomingTo)) {
                    c.upcoming++;
                    LocalDate due = r.endDate().minusDays(NOTICE_TO_DAYS);
                    LocalDate last = r.endDate().minusDays(NOTICE_FROM_DAYS);
                    c.upcomingFrom = c.upcomingFrom == null || due.isBefore(c.upcomingFrom) ? due : c.upcomingFrom;
                    c.upcomingTo = c.upcomingTo == null || last.isAfter(c.upcomingTo) ? last : c.upcomingTo;
                }
            }
            MapSqlParameterSource params = scoped(tenant, scope).addValue("today", today);
            jdbc.query("""
                    select u.property_id, count(distinct l.id) as expired
                    from leases l
                    join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                    where (:allTenants or l.tenant_id = :t)
                      and (:unrestricted or u.property_id in (:propertyIds))
                      and l.terminated_on is null
                      and l.end_date < :today
                      and l.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD', 'EXPIRED')
                      and not\s""" + POSTED_RENEWAL + """

                    group by u.property_id
                    """, params, rs -> {
                by.computeIfAbsent(rs.getObject("property_id", UUID.class), k -> new BriefCounts()).expired =
                        rs.getInt("expired");
            });
            // Today's posted contracts: Daily Activities' own read, page by page.
            for (int page = 0; ; page++) {
                DashboardActivityPageDTO acts = portfolio.activities(today, today, null, page, PortfolioDashboardService.MAX_PAGE_SIZE);
                for (DashboardActivityPageDTO.Item it : acts.content()) {
                    BriefCounts c = by.computeIfAbsent(it.propertyId(), k -> new BriefCounts());
                    if (DashboardActivityPageDTO.RENEWAL.equals(it.type())) c.renewalsToday++;
                    else c.newToday++;
                }
                if (page + 1 >= acts.totalPages()) break;
            }
            ZoneId zone = ZoneId.systemDefault();
            params.addValue("dayFrom", today.atStartOfDay(zone).toOffsetDateTime())
                    .addValue("dayTo", today.plusDays(1).atStartOfDay(zone).toOffsetDateTime());
            jdbc.query("""
                    select u.property_id, count(distinct l.id) as drafts
                    from leases l
                    join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                    where (:allTenants or l.tenant_id = :t)
                      and (:unrestricted or u.property_id in (:propertyIds))
                      and l.status in ('DRAFT', 'PENDING_SIGNATURE')
                      and exists (select 1 from lease_events e
                                  where e.lease_id = l.id and e.tenant_id = l.tenant_id and e.previous_state is null
                                    and (e.created_at at time zone 'UTC') >= :dayFrom and (e.created_at at time zone 'UTC') < :dayTo)
                    group by u.property_id
                    """, params, rs -> {
                by.computeIfAbsent(rs.getObject("property_id", UUID.class), k -> new BriefCounts()).drafts =
                        rs.getInt("drafts");
            });
        }

        List<DashboardBriefDTO.Row> rows = new ArrayList<>();
        BriefCounts sum = new BriefCounts();
        DashboardChequeReturnsDTO.Figures none = emptyFigures();
        for (DashboardVacancyDTO.Building b : vacancy.buildings()) {
            BriefCounts c = by.getOrDefault(b.propertyId(), new BriefCounts());
            sum.addAll(c);
            rows.add(row(b.propertyId(), b.nameEn(), b.nameAr(), b.totalUnits(), b.occupiedUnits(), b.vacantUnits(),
                    b.reservedUnits(), b.maintenanceUnits(), b.vacancyRate(), c,
                    chequesBy.getOrDefault(b.propertyId(), none)));
        }
        DashboardBriefDTO.Row totals = row(null, null, null, vacancy.totalUnits(), vacancy.occupiedUnits(),
                vacancy.vacantUnits(), vacancy.reservedUnits(), vacancy.maintenanceUnits(), vacancy.vacancyRate(), sum,
                cheques.totals());
        DashboardChequeReturnsDTO.Figures ct = cheques.totals();
        DashboardBriefDTO.Kpis kpis = new DashboardBriefDTO.Kpis(vacancy.buildings().size(), vacancy.totalUnits(),
                vacancy.occupiedUnits(), rate(vacancy.occupiedUnits(), vacancy.totalUnits()), vacancy.vacantUnits(),
                vacancy.vacancyRate(), atStart.occupiedUnits(), rate(atStart.occupiedUnits(), atStart.totalUnits()),
                atStart.vacantUnits(), atStart.vacancyRate(), ct.outstandingAmount(), ct.outstandingCount(),
                ct.openingAmount(), ct.openingCount());
        return new DashboardBriefDTO(today, monthStart, kpis, months, NOTICE_FROM_DAYS, NOTICE_TO_DAYS, UPCOMING_DAYS,
                rows, totals);
    }

    private static DashboardBriefDTO.Row row(UUID id, String nameEn, String nameAr, int total, int occupied, int vacant,
                                             int reserved, int maintenance, double vacancyRate, BriefCounts c,
                                             DashboardChequeReturnsDTO.Figures f) {
        int pendingTotal = 0;
        for (int p : c.pending) pendingTotal += p;
        return new DashboardBriefDTO.Row(id, nameEn, nameAr, total, occupied, vacant, reserved, maintenance,
                vacancyRate, list(c.pending), pendingTotal, c.expired, f.legalCases(), f.outstandingCount(),
                f.outstandingAmount(), f.status(), f.openingAmount(), f.collectedAmount(), c.renewalsToday,
                c.newToday, c.drafts, c.noticesDue, c.nearest, c.upcoming, c.upcomingFrom, c.upcomingTo);
    }

    /** A building's Brief counts. */
    private static final class BriefCounts {
        final int[] pending = new int[BRIEF_MONTHS];
        int expired, renewalsToday, newToday, drafts, noticesDue, upcoming;
        Integer nearest;
        LocalDate upcomingFrom, upcomingTo;

        void addAll(BriefCounts o) {
            for (int i = 0; i < BRIEF_MONTHS; i++) pending[i] += o.pending[i];
            expired += o.expired;
            renewalsToday += o.renewalsToday;
            newToday += o.newToday;
            drafts += o.drafts;
            noticesDue += o.noticesDue;
            upcoming += o.upcoming;
            if (o.nearest != null) nearest = nearest == null ? o.nearest : Math.min(nearest, o.nearest);
            if (o.upcomingFrom != null && (upcomingFrom == null || o.upcomingFrom.isBefore(upcomingFrom))) upcomingFrom = o.upcomingFrom;
            if (o.upcomingTo != null && (upcomingTo == null || o.upcomingTo.isAfter(upcomingTo))) upcomingTo = o.upcomingTo;
        }
    }

    private static double rate(int part, int total) {
        return total == 0 ? 0.0 : (double) part / total * 100.0;
    }

    // ------------------------------------------------------------------ Leasing & renewals

    /**
     * The contracts ending in the next {@code days} (null: {@link #RENEWAL_DAYS}; 1 to 366) by where their renewal
     * stands, overall, per property manager and per building, with the pending-notice count: contracts still
     * pending (there is no renewal-notice record yet) that end {@link #NOTICE_FROM_DAYS} to {@link #NOTICE_TO_DAYS}
     * days ahead.
     */
    @Transactional(readOnly = true)
    public DashboardRenewalsDTO renewals(Integer days) {
        int n = days == null ? RENEWAL_DAYS : Math.max(1, Math.min(days, 366));
        LocalDate today = LocalDate.now();
        LocalDate to = today.plusDays(n);
        LocalDate noticeFrom = today.plusDays(NOTICE_FROM_DAYS);
        LocalDate noticeTo = today.plusDays(NOTICE_TO_DAYS);
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return new DashboardRenewalsDTO(n, today, to, noticeFrom, noticeTo, new Counter().counts(),
                    List.of(), List.of());
        }
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        Map<UUID, Named> buildings = buildings(scope, tenant);
        Map<UUID, List<Named>> managersOf = managers(scope, tenant);

        Counter total = new Counter();
        Map<UUID, Counter> byBuilding = new LinkedHashMap<>();
        Map<UUID, Counter> byManager = new HashMap<>();
        Map<UUID, String> managerNames = new HashMap<>();
        Counter unassigned = new Counter();
        // The two windows in one read: the renewals due and the notice window, whichever ends later.
        LocalDate readTo = to.isAfter(noticeTo) ? to : noticeTo;
        for (RenewalRow r : renewalRows(scope, tenant, today, readTo)) {
            if (!buildings.containsKey(r.propertyId())) {
                continue;
            }
            boolean due = !r.endDate().isAfter(to);
            boolean notice = PENDING.equals(r.state()) && !r.endDate().isBefore(noticeFrom)
                    && !r.endDate().isAfter(noticeTo);
            if (!due && !notice) {
                continue;
            }
            List<Counter> counters = new ArrayList<>();
            counters.add(total);
            counters.add(byBuilding.computeIfAbsent(r.propertyId(), k -> new Counter()));
            List<Named> pms = managersOf.getOrDefault(r.propertyId(), List.of());
            if (pms.isEmpty()) {
                counters.add(unassigned);
            }
            for (Named pm : pms) {
                managerNames.put(pm.id(), pm.nameEn());
                counters.add(byManager.computeIfAbsent(pm.id(), k -> new Counter()));
            }
            for (Counter c : counters) {
                if (due) c.add(r.state());
                if (notice) c.pendingNotice++;
            }
        }

        List<DashboardRenewalsDTO.Manager> managers = new ArrayList<>();
        byManager.forEach((id, c) -> managers.add(new DashboardRenewalsDTO.Manager(id, managerNames.get(id), c.counts())));
        managers.sort(Comparator.comparing((DashboardRenewalsDTO.Manager m) -> m.name() == null ? "" : m.name().toLowerCase(Locale.ROOT))
                .thenComparing(DashboardRenewalsDTO.Manager::userId));
        if (unassigned.any()) {
            managers.add(new DashboardRenewalsDTO.Manager(null, null, unassigned.counts()));
        }
        List<DashboardRenewalsDTO.Building> rows = new ArrayList<>();
        for (Map.Entry<UUID, Named> b : buildings.entrySet()) {
            Counter c = byBuilding.get(b.getKey());
            if (c != null) {
                rows.add(new DashboardRenewalsDTO.Building(b.getKey(), b.getValue().nameEn(), b.getValue().nameAr(), c.counts()));
            }
        }
        return new DashboardRenewalsDTO(n, today, to, noticeFrom, noticeTo, total.counts(), managers, rows);
    }

    /**
     * Who drafted and who posted each renewal drafted or posted between {@code from} and {@code to} (Dubai days,
     * inclusive; null: this month so far), and who marked contracts "not renewing" then.
     */
    @Transactional(readOnly = true)
    public DashboardRenewalActivityDTO renewalActivity(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now(DUBAI);
        LocalDate f = from == null ? today.withDayOfMonth(1) : from;
        LocalDate t = to == null ? today : to;
        if (t.isBefore(f)) {
            throw new BusinessRuleViolationException("The end date is before the start date.");
        }
        if (t.isAfter(f.plusYears(1))) {
            throw new BusinessRuleViolationException("The period may be at most one year.");
        }
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked()) {
            return new DashboardRenewalActivityDTO(f, t, List.of(), List.of(), false);
        }
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        MapSqlParameterSource params = scoped(tenant, scope)
                .addValue("from", f.atStartOfDay(DUBAI).toOffsetDateTime())
                .addValue("to", t.plusDays(1).atStartOfDay(DUBAI).toOffsetDateTime());
        List<DashboardRenewalActivityDTO.Item> items = jdbc.query("""
                select s.id, s.renewed_from_lease_id, s.status, s.contract_number, s.external_contract_ref,
                       u.unit_number, p.id as property_id, p.name_en, p.name_ar, p.code,
                       d.created_at as drafted_at, d.created_by as drafted_by,
                       coalesce(nullif(trim(du.name), ''), du.email) as drafted_by_name,
                       s.posted_at, s.posted_by,
                       coalesce(nullif(trim(pu.name), ''), pu.email) as posted_by_name
                from leases s
                join units u on u.id = s.unit_id and u.tenant_id = s.tenant_id
                join properties p on p.id = u.property_id and p.tenant_id = s.tenant_id
                join lateral (select (e.created_at at time zone 'UTC') as created_at, e.created_by from lease_events e
                              where e.lease_id = s.id and e.tenant_id = s.tenant_id and e.previous_state is null
                              order by e.created_at, e.id limit 1) d on true
                left join users du on du.id = d.created_by and (du.tenant_id = s.tenant_id or du.tenant_id is null)
                left join users pu on pu.id = s.posted_by and (pu.tenant_id = s.tenant_id or pu.tenant_id is null)
                where (:allTenants or s.tenant_id = :t)
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and p.archived_at is null
                  and s.renewed_from_lease_id is not null
                  and ((d.created_at >= :from and d.created_at < :to)
                       or (s.posted_at >= :from and s.posted_at < :to))
                order by coalesce(s.posted_at, d.created_at) desc, s.id
                """, params, (rs, i) -> new DashboardRenewalActivityDTO.Item(
                rs.getObject("id", UUID.class),
                rs.getObject("renewed_from_lease_id", UUID.class),
                rs.getString("status"),
                contractNo(rs),
                rs.getString("unit_number"),
                rs.getObject("property_id", UUID.class),
                rs.getString("name_en"),
                rs.getString("name_ar"),
                instant(rs.getTimestamp("drafted_at")),
                rs.getObject("drafted_by", UUID.class),
                rs.getString("drafted_by_name"),
                instant(rs.getTimestamp("posted_at")),
                rs.getObject("posted_by", UUID.class),
                rs.getString("posted_by_name")));

        Instant fromAt = f.atStartOfDay(DUBAI).toInstant();
        Instant toAt = t.plusDays(1).atStartOfDay(DUBAI).toInstant();
        Map<UUID, int[]> byUser = new LinkedHashMap<>();
        Map<UUID, String> names = new HashMap<>();
        for (DashboardRenewalActivityDTO.Item it : items) {
            if (it.draftedBy() != null && within(it.draftedAt(), fromAt, toAt)) {
                byUser.computeIfAbsent(it.draftedBy(), k -> new int[3])[0]++;
                names.put(it.draftedBy(), it.draftedByName());
            }
            if (it.postedBy() != null && within(it.postedAt(), fromAt, toAt)) {
                byUser.computeIfAbsent(it.postedBy(), k -> new int[3])[1]++;
                names.put(it.postedBy(), it.postedByName());
            }
        }
        jdbc.query("""
                select l.not_renewing_by as user_id, coalesce(nullif(trim(us.name), ''), us.email) as user_name,
                       count(*) as marked
                from leases l
                join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                join properties p on p.id = u.property_id and p.tenant_id = l.tenant_id
                left join users us on us.id = l.not_renewing_by and (us.tenant_id = l.tenant_id or us.tenant_id is null)
                where (:allTenants or l.tenant_id = :t)
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and p.archived_at is null
                  and l.not_renewing_by is not null
                  and l.not_renewing_at >= :from and l.not_renewing_at < :to
                group by l.not_renewing_by, us.name, us.email
                """, params, rs -> {
            UUID id = rs.getObject("user_id", UUID.class);
            byUser.computeIfAbsent(id, k -> new int[3])[2] += rs.getInt("marked");
            names.putIfAbsent(id, rs.getString("user_name"));
        });
        List<DashboardRenewalActivityDTO.User> users = new ArrayList<>();
        byUser.forEach((id, c) -> users.add(new DashboardRenewalActivityDTO.User(id, names.get(id), c[0], c[1], c[2])));
        users.sort(Comparator.comparing((DashboardRenewalActivityDTO.User u) -> u.name() == null ? "" : u.name().toLowerCase(Locale.ROOT))
                .thenComparing(DashboardRenewalActivityDTO.User::userId));
        boolean truncated = items.size() > DashboardRenewalActivityDTO.MAX_ITEMS;
        return new DashboardRenewalActivityDTO(f, t, users,
                truncated ? items.subList(0, DashboardRenewalActivityDTO.MAX_ITEMS) : items, truncated);
    }

    // ------------------------------------------------------------------ Cheque returns

    /**
     * {@link #chequeReturns(LocalDate, LocalDate, LocalDate)} as of today. Null {@code from}: 1 January of
     * {@code to}'s year, or this year; null {@code to}: 31 December of {@code from}'s year.
     */
    @Transactional(readOnly = true)
    public DashboardChequeReturnsDTO chequeReturns(LocalDate from, LocalDate to) {
        LocalDate today = LocalDate.now();
        LocalDate f = from != null ? from : (to != null ? to : today).withDayOfYear(1);
        LocalDate t = to != null ? to : f.withMonth(12).withDayOfMonth(31);
        return chequeReturns(f, t, today);
    }

    /**
     * The returned cheques of {@code [from, to]} as they stood on {@code asOf} = the earlier of {@code to} and
     * {@code today}: opening (returned before {@code from}, still outstanding the day before it), returned in the
     * period, collected, outstanding on {@code asOf} and its ageing from the bounce day, overall and per building.
     */
    @Transactional(readOnly = true)
    public DashboardChequeReturnsDTO chequeReturns(LocalDate from, LocalDate to, LocalDate today) {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        if (to.isBefore(from)) {
            throw new BusinessRuleViolationException("The end date is before the start date.");
        }
        if (ChronoUnit.DAYS.between(from, to) > 366 * 5) {
            throw new BusinessRuleViolationException("The period may be at most five years.");
        }
        LocalDate asOf = to.isAfter(today) ? today : to;
        DashboardService.Scope scope = DashboardService.Scope.of(leaseAccessPolicy);
        if (scope.blocked() || asOf.isBefore(from)) {
            return new DashboardChequeReturnsDTO(from, to, asOf, emptyFigures(), List.of(), List.of());
        }
        Search.TenantScope tenant = Search.tenantOrSuperAdmin();
        Map<UUID, Named> buildings = buildings(scope, tenant);

        List<Cheque> returned = chequeRepository.findReturnedOnOrBefore(tenant.tenantId(), tenant.allTenants(), asOf,
                scope.unrestricted(), scope.sqlIds()).stream()
                .filter(c -> tenant.allTenants() || Objects.equals(tenant.tenantId(), c.getTenantId()))
                .filter(c -> buildings.containsKey(propertyOf(c)))
                .toList();
        BounceHistory.LeftBounced left = bounceHistory.leftBouncedOn(returned);
        LocalDate openingDay = from.minusDays(1);
        Map<UUID, BigDecimal> opening = bouncedDebt.openAmountsAt(returned.stream()
                .filter(c -> returnedOn(c).isBefore(from) && BounceHistory.stillBouncedAt(c, openingDay, left))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new)), openingDay);
        Map<UUID, BigDecimal> now = bouncedDebt.openAmountsAt(returned.stream()
                .filter(c -> BounceHistory.stillBouncedAt(c, asOf, left))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new)), asOf);

        Map<UUID, FiguresBuilder> byBuilding = new LinkedHashMap<>();
        FiguresBuilder total = new FiguresBuilder();
        for (Cheque c : returned) {
            FiguresBuilder b = byBuilding.computeIfAbsent(propertyOf(c), k -> new FiguresBuilder());
            LocalDate day = returnedOn(c);
            BigDecimal open0 = opening.getOrDefault(c.getId(), BigDecimal.ZERO);
            BigDecimal openNow = now.getOrDefault(c.getId(), BigDecimal.ZERO);
            boolean inPeriod = !day.isBefore(from);
            BigDecimal amount = c.getAmount() == null ? BigDecimal.ZERO : c.getAmount();
            long age = ChronoUnit.DAYS.between(day, asOf);
            for (FiguresBuilder fb : List.of(total, b)) {
                fb.add(open0, inPeriod ? amount : null, openNow, age, c.getFollowUpStatus());
            }
        }
        List<DashboardChequeReturnsDTO.Building> rows = new ArrayList<>();
        for (Map.Entry<UUID, Named> e : buildings.entrySet()) {
            FiguresBuilder b = byBuilding.get(e.getKey());
            if (b != null) {
                rows.add(new DashboardChequeReturnsDTO.Building(e.getKey(), e.getValue().nameEn(), e.getValue().nameAr(),
                        b.figures()));
            }
        }
        List<DashboardChequeReturnsDTO.StatusCount> byStatus = new ArrayList<>();
        for (ChequeFollowUpStatus st : ChequeFollowUpStatus.URGENCY) {
            int i = ChequeFollowUpStatus.URGENCY.indexOf(st);
            if (total.statusCount[i] > 0) {
                byStatus.add(new DashboardChequeReturnsDTO.StatusCount(statusCode(st), total.statusCount[i],
                        total.statusAmount[i]));
            }
        }
        return new DashboardChequeReturnsDTO(from, to, asOf, total.figures(), rows, byStatus);
    }

    // ------------------------------------------------------------------ shared reads

    /** A renewal of contract {@code l} has been posted (it went on the books and was not cut short at once). */
    static final String POSTED_RENEWAL = """
            exists (select 1 from leases s where s.renewed_from_lease_id = l.id and s.tenant_id = l.tenant_id
                           and s.status not in ('DRAFT', 'PENDING_SIGNATURE', 'TERMINATED'))""";

    /** A follow-up status as Home reports it: its name, or PENDING when none is set. */
    static String statusCode(ChequeFollowUpStatus st) {
        return st == null ? "PENDING" : st.name();
    }

    /** One contract ending in a window and where its renewal stands. */
    record RenewalRow(UUID leaseId, UUID propertyId, LocalDate endDate, String state) {
    }

    /**
     * The contracts on a unit ending in {@code [from, to]} that went on the books and were not cut short (ACTIVE,
     * NOTICE_GIVEN, ON_HOLD, EXPIRED, RENEWED; a CLOSED one only once renewed), each with its state: RENEWED (a
     * renewal posted from it), DRAFTED (a renewal drafted, not yet posted), NOT_RENEWING ({@link NonRenewalRule#SIGNAL}),
     * else PENDING.
     */
    List<RenewalRow> renewalRows(DashboardService.Scope scope, Search.TenantScope tenant, LocalDate from, LocalDate to) {
        MapSqlParameterSource params = scoped(tenant, scope).addValue("from", from).addValue("to", to);
        String posted = POSTED_RENEWAL;
        String drafted = """
                exists (select 1 from leases s where s.renewed_from_lease_id = l.id and s.tenant_id = l.tenant_id
                               and s.status in ('DRAFT', 'PENDING_SIGNATURE'))""";
        return jdbc.query("""
                select l.id, u.property_id, l.end_date,
                       case when l.status = 'RENEWED' or\s""" + posted + """
                 then 'RENEWED'
                            when\s""" + drafted + """
                 then 'DRAFTED'
                            when\s""" + NonRenewalRule.SIGNAL + """
                 then 'NOT_RENEWING'
                            else 'PENDING' end as state
                from leases l
                join units u on u.id = l.unit_id and u.tenant_id = l.tenant_id
                where (:allTenants or l.tenant_id = :t)
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and l.terminated_on is null
                  and l.end_date >= :from and l.end_date <= :to
                  and (l.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD', 'EXPIRED', 'RENEWED')
                       or (l.status = 'CLOSED' and\s""" + posted + """
                ))
                """, params, (rs, i) -> new RenewalRow(rs.getObject("id", UUID.class),
                rs.getObject("property_id", UUID.class), rs.getDate("end_date").toLocalDate(), rs.getString("state")));
    }

    private record Named(UUID id, String nameEn, String nameAr) {
    }

    /** The Home tiles' buildings (the caller's properties, archived ones left out), in the tiles' order. */
    private Map<UUID, Named> buildings(DashboardService.Scope scope, Search.TenantScope tenant) {
        Map<UUID, Named> out = new LinkedHashMap<>();
        for (Object[] row : propertyRepository.dashboardTilesInScope(tenant.tenantId(), tenant.allTenants(),
                scope.unrestricted(), scope.sqlIds())) {
            UUID id = row[0] instanceof UUID u ? u : UUID.fromString(row[0].toString());
            out.put(id, new Named(id, (String) row[1], (String) row[2]));
        }
        return out;
    }

    /**
     * The property managers assigned to each building ({@code user_property_assignments}, the assignment that scopes
     * a PROPERTY_MANAGER), by name; their name is the user's name, else their email.
     */
    private Map<UUID, List<Named>> managers(DashboardService.Scope scope, Search.TenantScope tenant) {
        Map<UUID, List<Named>> out = new HashMap<>();
        jdbc.query("""
                select a.property_id, us.id, coalesce(nullif(trim(us.name), ''), us.email) as name
                from user_property_assignments a
                join users us on us.id = a.user_id
                join properties p on p.id = a.property_id and p.tenant_id = us.tenant_id
                where (:allTenants or us.tenant_id = :t)
                  and (:unrestricted or a.property_id in (:propertyIds))
                  and us.role = 'PROPERTY_MANAGER'
                order by lower(coalesce(nullif(trim(us.name), ''), us.email)), us.id
                """, scoped(tenant, scope), rs -> {
            out.computeIfAbsent(rs.getObject("property_id", UUID.class), k -> new ArrayList<>())
                    .add(new Named(rs.getObject("id", UUID.class), rs.getString("name"), null));
        });
        return out;
    }

    private static MapSqlParameterSource scoped(Search.TenantScope tenant, DashboardService.Scope scope) {
        return new MapSqlParameterSource("t", tenant.tenantId())
                .addValue("allTenants", tenant.allTenants())
                .addValue("unrestricted", scope.unrestricted())
                .addValue("propertyIds", scope.sqlIds());
    }

    /** The day the cheque came back: its bounce day, or the day an imported cheque was recorded as returned. */
    static LocalDate returnedOn(Cheque c) {
        return c.getBouncedAt() != null ? c.getBouncedAt() : c.getImportedBouncedOn();
    }

    private static UUID propertyOf(Cheque c) {
        if (c.getProperty() != null) {
            return c.getProperty().getId();
        }
        return c.getLease() != null && c.getLease().getUnit() != null && c.getLease().getUnit().getProperty() != null
                ? c.getLease().getUnit().getProperty().getId() : null;
    }

    private static String contractNo(java.sql.ResultSet rs) throws java.sql.SQLException {
        long n = rs.getLong("contract_number");
        if (!rs.wasNull()) {
            String no = LeaseService.displayContractNumber(rs.getString("code"), n);
            if (no != null) return no;
        }
        String ref = rs.getString("external_contract_ref");
        return ref == null || ref.isBlank() ? null : ref.strip();
    }

    private static Instant instant(java.sql.Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static boolean within(Instant at, Instant from, Instant to) {
        return at != null && !at.isBefore(from) && at.isBefore(to);
    }

    private static List<Integer> list(int[] values) {
        List<Integer> out = new ArrayList<>(values.length);
        for (int v : values) out.add(v);
        return out;
    }

    static DashboardChequeReturnsDTO.Figures emptyFigures() {
        return new FiguresBuilder().figures();
    }

    /** Renewal counts by state. */
    private static final class Counter {
        int total, renewed, drafted, notRenewing, pending, pendingNotice;

        void add(String state) {
            total++;
            switch (state) {
                case RENEWED -> renewed++;
                case DRAFTED -> drafted++;
                case NOT_RENEWING -> notRenewing++;
                default -> pending++;
            }
        }

        boolean any() {
            return total > 0 || pendingNotice > 0;
        }

        DashboardRenewalsDTO.Counts counts() {
            return new DashboardRenewalsDTO.Counts(total, renewed, drafted, notRenewing, pending, pendingNotice);
        }
    }

    /** Cheque-return figures, added up cheque by cheque. */
    static final class FiguresBuilder {
        int openingCount, returnedCount, outstandingCount;
        BigDecimal opening = BigDecimal.ZERO, returned = BigDecimal.ZERO, outstanding = BigDecimal.ZERO;
        final int[] ageCount = new int[4];
        final BigDecimal[] ageAmount = {BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO};
        int legal;
        final int[] statusCount = new int[ChequeFollowUpStatus.URGENCY.size()];
        final BigDecimal[] statusAmount = new BigDecimal[ChequeFollowUpStatus.URGENCY.size()];

        FiguresBuilder() {
            java.util.Arrays.fill(statusAmount, BigDecimal.ZERO);
        }

        /** @param returnedAmount the face value when returned in the period, else null */
        void add(BigDecimal openingAmount, BigDecimal returnedAmount, BigDecimal outstandingAmount, long age,
                 ChequeFollowUpStatus followUp) {
            if (openingAmount.signum() > 0) {
                openingCount++;
                opening = opening.add(openingAmount);
            }
            if (returnedAmount != null) {
                returnedCount++;
                returned = returned.add(returnedAmount);
            }
            if (outstandingAmount.signum() > 0) {
                outstandingCount++;
                outstanding = outstanding.add(outstandingAmount);
                int bucket = age <= 30 ? 0 : age <= 60 ? 1 : age <= 90 ? 2 : 3;
                ageCount[bucket]++;
                ageAmount[bucket] = ageAmount[bucket].add(outstandingAmount);
                if (followUp != null && followUp.legal()) legal++;
                int s = ChequeFollowUpStatus.URGENCY.indexOf(followUp);
                statusCount[s]++;
                statusAmount[s] = statusAmount[s].add(outstandingAmount);
            }
        }

        DashboardChequeReturnsDTO.Figures figures() {
            return new DashboardChequeReturnsDTO.Figures(openingCount, opening, returnedCount, returned,
                    collected(opening, returned, outstanding), outstandingCount, outstanding,
                    new DashboardChequeReturnsDTO.Ageing(bucket(0), bucket(1), bucket(2), bucket(3)), legal, status());
        }

        /**
         * Opening + returned - outstanding, never below zero. A contract's receivable can grow from other debts
         * (a new charge, a fee), which raises what its returned cheques still count for; that is not money
         * collected back, so it is not shown as a negative collection.
         */
        static BigDecimal collected(BigDecimal opening, BigDecimal returned, BigDecimal outstanding) {
            return opening.add(returned).subtract(outstanding).max(BigDecimal.ZERO);
        }

        /** The most urgent follow-up status among the outstanding returns; null when none is outstanding. */
        private String status() {
            for (int i = 0; i < statusCount.length; i++) {
                if (statusCount[i] > 0) return statusCode(ChequeFollowUpStatus.URGENCY.get(i));
            }
            return null;
        }

        private DashboardChequeReturnsDTO.Bucket bucket(int i) {
            return new DashboardChequeReturnsDTO.Bucket(ageCount[i], ageAmount[i]);
        }
    }
}
