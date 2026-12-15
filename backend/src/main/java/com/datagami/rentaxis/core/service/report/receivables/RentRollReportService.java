package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Rent Roll (the client accountant, 14 Dec 2026): on one day, one row per occupied unit, with its building, tower,
 * unit type, tenant, contract, rent, contract amount, the deposit held and the day the tenant first moved into that
 * unit. Vacant units are listed after the occupied ones, with blank contract cells, when asked for.
 *
 * <p><b>Occupied</b> on the day, the rule of {@code LeaseRepository.coveringOn} read on that day: a contract on the
 * unit that went on the books (not a draft, not waiting for a signature), started on or before the day, and whose
 * last day (its termination date when it was terminated, else its end date) is on or after the day. A contract on
 * hold (a holdover: the term ran out and the renter is presumed still in) occupies its unit whatever its end date,
 * as on the dashboard. A terminated contract with no termination date is left out, as there. Otherwise the stored
 * status is not read, because it is today's: a contract that expired since still occupied its unit on a day in its
 * term. Two contracts overlapping on one unit print the one that started last.</p>
 *
 * <p><b>Limit for a past day.</b> Holdover is known only from today's status. A contract on hold now shows as
 * occupied on every day from its start, which is right for a holdover still running. A holdover that has since been
 * closed as "moved out" (now EXPIRED) shows as vacant for its holdover days, because the move-out day is not
 * stored on the contract.</p>
 *
 * <p><b>Money.</b> {@code annualRent} is the rent charged now (the contract's net rent after any credit addendum,
 * {@code leases.current_rent_amount}, else {@code rent_amount}) over one year: a contract of 360 to 366 days prints
 * its rent as it is, any other term its rent ÷ term days × 365. {@code contractAmount} is the contract's lines net of
 * discounts and rent-free allowances, the deposit left out (the Lease Dump's figure). {@code depositHeld} is read from
 * the ledger, not the contract: Σ credit − Σ debit of the deposit-held accounts up to the day, on the contract's
 * dimension and on every contract of its renewal chain, so a deposit carried forward from the previous contract,
 * partly refunded or forfeited shows what is held. The whole chain is read because the carry-forward is posted on the
 * renewal's contract date: between that day and the old contract's end the deposit already sits on the renewal.</p>
 *
 * <p><b>Tenant since</b>: the earliest start of a contract on the same unit, for the same tenant or in the same
 * renewal chain, that went on the books and started on or before this one: how long the tenant has stayed, across
 * renewals (an imported renewal with no link to its predecessor counts by tenant).</p>
 *
 * <p>Every statement binds the organisation ({@code :t}) on every table it reads; the service runs in one read-only
 * transaction. A property manager is narrowed to their buildings by {@link PropertyScope}.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class RentRollReportService {

    public static final String KEY = "rent-roll";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";
    private static final BigDecimal YEAR_DAYS = BigDecimal.valueOf(365);

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantLedgerQueries names;
    private final PropertyScope propertyScope;
    private final ReportLabels labels;
    private final Clock clock;

    public RentRollReportService(NamedParameterJdbcTemplate jdbc, TenantLedgerQueries names,
                                 PropertyScope propertyScope, ReportLabels labels, Clock clock) {
        this.jdbc = jdbc;
        this.names = names;
        this.propertyScope = propertyScope;
        this.labels = labels;
        this.clock = clock;
    }

    /**
     * The day ({@code null}: today in Dubai), the optional building ({@code propertyId}) and tower
     * ({@code buildingId}), and whether vacant units are listed too.
     */
    public record Filter(LocalDate asOf, UUID propertyId, UUID buildingId, boolean includeVacant, String lang) {
        public Filter {
            lang = ReportLabels.lang(lang);
        }
    }

    // ------------------------------------------------------------------ columns

    static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.text("building", "col.building", 22),
            ReportColumn.text("tower", "col.tower", 16),
            ReportColumn.idText("unit", "col.unit", 10),
            ReportColumn.text("unitType", "col.unitType", 12),
            ReportColumn.text("tenant", "col.tenant", 28),
            ReportColumn.idText("contractNo", "col.contractNo", 18, "lease"),
            ReportColumn.date("startDate", "col.startDate", 12, DAY),
            ReportColumn.date("endDate", "col.endDate", 12, DAY),
            ReportColumn.money("annualRent", "col.annualRent", 16),
            ReportColumn.money("contractAmount", "col.contractAmount", 16),
            ReportColumn.money("depositHeld", "col.depositHeld", 16),
            ReportColumn.date("tenantSince", "col.tenantSince", 12, DAY));

    /** What a viewer may hide: everything but the unit, its building, the tenant, the dates and the rent. */
    static final Set<String> HIDEABLE = Set.of("tower", "unitType", "contractNo", "contractAmount", "depositHeld",
            "tenantSince");

    // ------------------------------------------------------------------ the report

    public ReportSheet rentRoll(Filter f, String generatedBy) {
        UUID t = Search.requireTenant();
        LocalDate asOf = f.asOf() != null ? f.asOf() : LocalDate.now(clock.withZone(DUBAI));
        boolean ar = "ar".equals(f.lang());
        ReportLabels.Bound l = labels.bind(f.lang());
        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            TenantLedgerQueries.NamedRef p = names.property(t, f.propertyId())
                    .orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", ReceivablesReportService.pick(ar, p.name(), p.nameAr())));
        }
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? null : List.of(f.propertyId()));
        if (f.buildingId() != null) {
            filters.add(new ReportFilter("filter.tower", tower(t, f, selection, ar)));
        }
        if (f.includeVacant()) {
            filters.add(new ReportFilter("filter.includeVacant", l.get("report.yes")));
        }

        List<ReportSheet.Row> rows = new ArrayList<>();
        if (!selection.empty()) {
            List<Raw> raws = new ArrayList<>(read(t, asOf, f, selection));
            // Occupied first, then vacant; each by building, tower and unit number ("2" before "10").
            raws.sort(Comparator.comparing((Raw r) -> r.leaseId() == null)
                    .thenComparing(r -> lower(ReceivablesReportService.pick(ar, r.building(), r.buildingAr())))
                    .thenComparing(r -> lower(ReceivablesReportService.pick(ar, r.tower(), r.towerAr())))
                    .thenComparing(r -> ReceivablesReportService.naturalKey(r.unitNumber()))
                    .thenComparing(r -> r.unitId().toString()));
            for (Raw r : raws) {
                rows.add(row(r, ar, l));
            }
        }
        ReportMeta meta = new ReportMeta(KEY, "rentRoll.title", names.orgName(t).orElse(null), filters, null, null,
                asOf, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, f.lang());
        return ReportSheet.flat(KEY, meta, COLUMNS, HIDEABLE, rows);
    }

    /** The tower's name; one that is not this organisation's, not in the building named or not in scope is a 404. */
    private String tower(UUID t, Filter f, PropertyScope.Selection selection, boolean ar) {
        List<String[]> found = jdbc.query("""
                select b.name_en, b.name_ar
                from buildings b
                join properties p on p.id = b.property_id and p.tenant_id = :t
                where b.tenant_id = :t and b.id = :id
                  and (cast(:propertyId as uuid) is null or b.property_id = :propertyId)
                  and (:unrestricted or b.property_id in (:propertyIds))""",
                new MapSqlParameterSource("t", t).addValue("id", f.buildingId())
                        .addValue("propertyId", f.propertyId(), Types.OTHER)
                        .addValue("unrestricted", selection.unrestricted())
                        .addValue("propertyIds", selection.sqlIds()),
                (rs, i) -> new String[] {rs.getString("name_en"), rs.getString("name_ar")});
        if (found.isEmpty() || selection.empty()) {
            throw new NotFoundException("Tower not found");
        }
        return ReceivablesReportService.pick(ar, found.get(0)[0], found.get(0)[1]);
    }

    private ReportSheet.Row row(Raw r, boolean ar, ReportLabels.Bound l) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("building", ReceivablesReportService.pick(ar, r.building(), r.buildingAr()));
        c.put("tower", ReceivablesReportService.pick(ar, r.tower(), r.towerAr()));
        c.put("unit", r.unitNumber());
        c.put("unitType", r.unitType() == null ? null : l.get("unitType." + r.unitType()));
        if (r.leaseId() == null) {
            c.put("tenant", l.get("rentRoll.vacant"));
            return new ReportSheet.Row(c, Map.of());
        }
        c.put("tenant", ReceivablesReportService.pick(ar, r.renter(), r.renterAr()));
        c.put("contractNo", r.contractNo() != null ? r.contractNo() : l.get("leaseDump.noNumber"));
        c.put("startDate", r.startDate());
        c.put("endDate", r.endDate());
        c.put("annualRent", annual(r.rent(), r.termDays()));
        c.put("contractAmount", r.contractAmount());
        c.put("depositHeld", r.depositHeld());
        c.put("tenantSince", r.tenantSince());
        return new ReportSheet.Row(c, Map.of("leaseId", r.leaseId()));
    }

    /** The rent over one year: as it is for a term of 360 to 366 days (or none on file), else ÷ days × 365. */
    static BigDecimal annual(BigDecimal rent, Integer termDays) {
        if (rent == null) {
            return BigDecimal.ZERO;
        }
        if (termDays == null || termDays <= 0 || (termDays >= 360 && termDays <= 366)) {
            return rent;
        }
        return rent.multiply(YEAR_DAYS).divide(BigDecimal.valueOf(termDays), 2, RoundingMode.HALF_UP);
    }

    // ------------------------------------------------------------------ reading

    private record Raw(UUID unitId, String unitNumber, String unitType, String building, String buildingAr,
                       String tower, String towerAr, UUID leaseId, String contractNo, LocalDate startDate,
                       LocalDate endDate, Integer termDays, BigDecimal rent, BigDecimal contractAmount,
                       BigDecimal depositHeld, LocalDate tenantSince, String renter, String renterAr) {}

    private List<Raw> read(UUID t, LocalDate asOf, Filter f, PropertyScope.Selection selection) {
        MapSqlParameterSource p = new MapSqlParameterSource("t", t)
                .addValue("asOf", asOf)
                .addValue("buildingId", f.buildingId(), Types.OTHER)
                .addValue("includeVacant", f.includeVacant())
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                with occ as (
                    select distinct on (o.unit_id) o.id, o.unit_id
                    from leases o
                    where o.tenant_id = :t
                      and o.unit_id is not null
                      and o.status not in ('DRAFT', 'PENDING_SIGNATURE')
                      and o.start_date <= :asOf
                      and (o.status <> 'TERMINATED' or o.terminated_on is not null)
                      and (o.status = 'ON_HOLD' or coalesce(o.terminated_on, o.end_date) >= :asOf)
                    order by o.unit_id, o.start_date desc, o.id
                )
                select u.id as unit_id, u.unit_number, u.type as unit_type,
                       p.name_en as building, p.name_ar as building_ar, p.code as property_code,
                       b.name_en as tower, b.name_ar as tower_ar,
                       l.id as lease_id, l.contract_number, l.external_contract_ref, l.start_date, l.end_date,
                       l.total_days, coalesce(l.current_rent_amount, l.rent_amount) as rent,
                       r.name_en as renter, r.name_ar as renter_ar,
                       coalesce(ln.contract_amount, 0) as contract_amount,
                       coalesce(dep.held, 0) as deposit_held,
                       fs.first_start
                from units u
                join properties p on p.id = u.property_id and p.tenant_id = :t
                left join buildings b on b.id = u.building_id and b.tenant_id = :t
                left join occ on occ.unit_id = u.id
                left join leases l on l.id = occ.id and l.tenant_id = :t
                left join renters r on r.id = l.renter_id and r.tenant_id = :t
                left join lateral (
                    select sum(x.net_amount) as contract_amount
                    from lease_lines x
                    join charge_types ct on ct.id = x.charge_type_id and ct.tenant_id = :t
                    where x.tenant_id = :t and x.lease_id = l.id and ct.behaviour <> 'DEPOSIT') ln on l.id is not null
                left join lateral (
                    select sum(jl.credit) - sum(jl.debit) as held
                    from journal_lines jl
                    join journal_entries e on e.id = jl.journal_entry_id and e.tenant_id = :t
                    join accounts a on a.id = jl.account_id and a.tenant_id = :t
                    where jl.tenant_id = :t
                      and jl.lease_id in (select c.id from leases c
                                          where c.tenant_id = :t
                                            and (c.id = l.id or (l.chain_id is not null and c.chain_id = l.chain_id)))
                      and a.is_group = false and a.account_sub_type = 'DEPOSIT_HELD'
                      and e.entry_date <= :asOf) dep on l.id is not null
                left join lateral (
                    select min(s.start_date) as first_start
                    from leases s
                    where s.tenant_id = :t and s.unit_id = l.unit_id
                      and (s.renter_id = l.renter_id or s.chain_id = l.chain_id)
                      and s.status not in ('DRAFT', 'PENDING_SIGNATURE')
                      and s.start_date <= l.start_date) fs on l.id is not null
                where u.tenant_id = :t
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and (cast(:buildingId as uuid) is null or u.building_id = :buildingId)
                  and (:includeVacant or l.id is not null)
                """, p, (rs, i) -> {
            UUID leaseId = uuid(rs, "lease_id");
            String number = null;
            Integer termDays = null;
            if (leaseId != null) {
                long n = rs.getLong("contract_number");
                number = rs.wasNull() ? null : LeaseService.displayContractNumber(rs.getString("property_code"), n);
                if (number == null) {
                    String ref = rs.getString("external_contract_ref");
                    number = ref == null || ref.isBlank() ? null : ref.strip();
                }
                int days = rs.getInt("total_days");
                termDays = rs.wasNull() ? null : days;
            }
            return new Raw(uuid(rs, "unit_id"), rs.getString("unit_number"), rs.getString("unit_type"),
                    rs.getString("building"), rs.getString("building_ar"), rs.getString("tower"),
                    rs.getString("tower_ar"), leaseId, number, date(rs, "start_date"), date(rs, "end_date"), termDays,
                    rs.getBigDecimal("rent"), rs.getBigDecimal("contract_amount"), rs.getBigDecimal("deposit_held"),
                    date(rs, "first_start"), rs.getString("renter"), rs.getString("renter_ar"));
        });
    }

    // ------------------------------------------------------------------ helpers

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(java.util.Locale.ROOT);
    }

    private static UUID uuid(ResultSet rs, String col) throws SQLException {
        return rs.getObject(col, UUID.class);
    }

    private static LocalDate date(ResultSet rs, String col) throws SQLException {
        java.sql.Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }
}
