package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.lease.LeaseVat;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.grid.TotalRule;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import com.datagami.rentaxis.domain.entity.enums.LeaseStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The Lease Dump (the client accountant's voice note of 9 Dec 2026): one row for every contract the organisation ever
 * created, whatever its status (drafts, pending signature, active, on notice, on hold, expired, terminated, renewed and
 * closed), with everything the contract and its lines, cheques and attached parking hold. The lease equivalent of the
 * General Ledger dump: "from the beginning", optionally "till" a day and narrowed to where each contract stood on it
 * ({@link State}, 14 Dec 2026). A renewal is a contract of its own, with its own row and a
 * "renewal of" column naming the contract it follows.
 *
 * <p>Money: {@code rent} is the gross of the RENT lines, {@code otherCharges} the gross of the fee lines,
 * {@code discounts} the discounts and rent-free allowances of both, so {@code contractAmount = rent + otherCharges -
 * discounts} (the lines' net). {@code vat} is {@link LeaseVat}'s rule on each line (a deposit is never taxed) and
 * {@code totalValue = contractAmount + vat}. The deposit is held against the tenancy, so it is shown beside the
 * contract value, not inside it.</p>
 *
 * <p>Every statement binds the organisation ({@code :t}) on every table it reads, so it never depends on the Hibernate
 * tenant filter; the service runs in one read-only transaction. A property manager is narrowed to their buildings by
 * {@link PropertyScope}; the finance roles see every building.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class LeaseDumpReportService {

    public static final String KEY = "lease-dump";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantLedgerQueries names;
    private final PropertyScope propertyScope;
    private final ReportLabels labels;
    private final Clock clock;

    public LeaseDumpReportService(NamedParameterJdbcTemplate jdbc, TenantLedgerQueries names,
                                  PropertyScope propertyScope, ReportLabels labels, Clock clock) {
        this.jdbc = jdbc;
        this.names = names;
        this.propertyScope = propertyScope;
        this.labels = labels;
        this.clock = clock;
    }

    /**
     * The optional filters: the building; the contract statuses (today's, as stored; none named means every status);
     * {@code asOf}, the day the report is "till" (only contracts made on or before it: their contract date, else
     * agreement date, else start date); and {@code state}, where each contract stood on that day (today when no day is
     * named). With none of them, every contract ever created, as before (14 Dec 2026).
     */
    public record Filter(UUID propertyId, Set<LeaseStatus> statuses, LocalDate asOf, State state, String lang) {
        public Filter {
            statuses = statuses == null || statuses.isEmpty() ? Set.of() : EnumSet.copyOf(statuses);
            lang = ReportLabels.lang(lang);
        }

        public Filter(UUID propertyId, Set<LeaseStatus> statuses, String lang) {
            this(propertyId, statuses, null, null, lang);
        }
    }

    /**
     * Where a contract stood on a day, from its dates, not its stored status (which is today's). Only contracts that
     * went on the books (not a draft, not waiting for a signature) have one. Its last day is its termination date when
     * it was terminated (before or after its end date), else its end date: the rule of
     * {@code LeaseRepository.coveringOn}, which the Rent Roll and the dashboard's occupancy share.
     * <ul>
     *   <li>{@link #ACTIVE}: started on or before the day and its last day on or after it, or on hold now (a
     *       holdover keeps running past its end date);</li>
     *   <li>{@link #TERMINATED}: terminated, its termination date before the day;</li>
     *   <li>{@link #RENEWED}: not terminated and not on hold, its end date before the day, and a renewal of it on the
     *       books, made on or before the day (expired and replaced by a renewal);</li>
     *   <li>{@link #EXPIRED}: not terminated and not on hold, its end date before the day, and no such renewal.</li>
     * </ul>
     * A contract that starts after the day has none of them, nor has a TERMINATED contract with no termination date
     * (left out of occupancy the same way). As on the Rent Roll, holdover is known only from today's status: a
     * holdover since closed as "moved out" reads EXPIRED from the day after its end date.
     */
    public enum State {
        ACTIVE, EXPIRED, RENEWED, TERMINATED;

        /** The SQL condition on {@code l} (a constant per state; {@code :t} and {@code :day} bound). */
        String sql() {
            String renewal = """
                    exists (select 1 from leases s
                            where s.tenant_id = :t and s.renewed_from_lease_id = l.id
                              and s.status not in ('DRAFT', 'PENDING_SIGNATURE')
                              and coalesce(s.contract_date, s.agreement_date, s.start_date) <= :day)""";
            String ended = "l.terminated_on is null and l.status not in ('TERMINATED', 'ON_HOLD') and l.end_date < :day";
            return POSTED + " and " + switch (this) {
                case ACTIVE -> "l.start_date <= :day and (l.status <> 'TERMINATED' or l.terminated_on is not null)"
                        + " and (l.status = 'ON_HOLD' or coalesce(l.terminated_on, l.end_date) >= :day)";
                case TERMINATED -> "l.terminated_on is not null and l.terminated_on < :day";
                case RENEWED -> ended + " and " + renewal;
                case EXPIRED -> ended + " and not " + renewal;
            };
        }

        private static final String POSTED = "l.status not in ('DRAFT', 'PENDING_SIGNATURE')";
    }

    // ------------------------------------------------------------------ columns

    static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.idText("contractNo", "col.contractNo", 18, "lease"),
            ReportColumn.idText("externalRef", "col.externalRef", 18),
            ReportColumn.idText("renewalOf", "col.renewalOf", 18),
            ReportColumn.text("kind", "col.leaseKind", 12),
            ReportColumn.text("status", "col.status", 16),
            ReportColumn.text("building", "col.building", 22),
            ReportColumn.idText("unit", "col.unit", 12),
            ReportColumn.text("unitType", "col.unitType", 12),
            ReportColumn.text("tenant", "col.tenant", 30),
            ReportColumn.idText("tenantPhone", "col.tenantPhone", 16),
            ReportColumn.text("tenantEmail", "col.tenantEmail", 26),
            ReportColumn.date("agreementDate", "col.agreementDate", 14, DAY),
            ReportColumn.date("contractDate", "col.contractDate", 14, DAY),
            ReportColumn.date("startDate", "col.startDate", 14, DAY),
            ReportColumn.date("endDate", "col.endDate", 14, DAY),
            ReportColumn.integer("termDays", "col.termDays", 10, TotalRule.NONE),
            ReportColumn.date("noticeDate", "col.noticeDate", 14, DAY),
            ReportColumn.date("terminatedOn", "col.terminatedOn", 14, DAY),
            ReportColumn.money("rent", "col.rent", 16),
            ReportColumn.money("discounts", "col.discounts", 16),
            ReportColumn.money("otherCharges", "col.otherCharges", 16),
            ReportColumn.money("contractAmount", "col.contractAmount", 16),
            ReportColumn.money("vat", "col.vat", 14),
            ReportColumn.money("totalValue", "col.totalValue", 16),
            ReportColumn.money("deposit", "col.deposit", 16),
            ReportColumn.text("paymentMethod", "col.paymentMethod", 14),
            ReportColumn.integer("instalments", "col.instalments", 12, TotalRule.NONE),
            ReportColumn.integer("graceDays", "col.graceDays", 12, TotalRule.NONE),
            ReportColumn.date("freeFrom", "col.freeFrom", 14, DAY),
            ReportColumn.date("freeTo", "col.freeTo", 14, DAY),
            ReportColumn.idText("ejari", "col.ejari", 18),
            ReportColumn.text("parking", "col.parking", 18),
            ReportColumn.text("createdBy", "col.createdBy", 22),
            ReportColumn.date("createdAt", "col.createdAt", 14, DAY),
            ReportColumn.text("postedBy", "col.postedBy", 22),
            ReportColumn.date("postedAt", "col.postedAt", 14, DAY));

    /** What a viewer may hide: everything but the contract, its place, its tenant, its dates, status and amounts. */
    static final Set<String> HIDEABLE = Set.of("externalRef", "unitType", "tenantPhone", "tenantEmail", "agreementDate",
            "contractDate", "termDays", "noticeDate", "terminatedOn", "rent", "discounts", "otherCharges", "vat",
            "deposit", "paymentMethod", "instalments", "graceDays", "freeFrom", "freeTo", "ejari", "parking",
            "createdBy", "createdAt", "postedBy", "postedAt");

    // ------------------------------------------------------------------ the report

    public ReportSheet leaseDump(Filter f, String generatedBy) {
        UUID t = Search.requireTenant();
        boolean ar = "ar".equals(f.lang());
        ReportLabels.Bound l = labels.bind(f.lang());
        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            TenantLedgerQueries.NamedRef p = names.property(t, f.propertyId())
                    .orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", ReceivablesReportService.pick(ar, p.name(), p.nameAr())));
        }
        if (!f.statuses().isEmpty()) {
            filters.add(new ReportFilter("filter.leaseStatus", f.statuses().stream()
                    .map(s -> l.get("leaseStatus." + s)).collect(Collectors.joining(", "))));
        }
        LocalDate day = f.asOf() != null ? f.asOf() : LocalDate.now(clock.withZone(DUBAI));
        if (f.state() != null) {
            filters.add(new ReportFilter("filter.leaseState", l.get("leaseState." + f.state())));
        }
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? null : List.of(f.propertyId()));

        List<ReportSheet.Row> rows = new ArrayList<>();
        if (!selection.empty()) {
            List<Raw> raws = read(t, selection, f.statuses(), f.asOf(), f.state(), day);
            Map<UUID, String> users = users(t, raws);
            Map<UUID, String> numbers = new HashMap<>();
            raws.forEach(r -> numbers.put(r.id(), r.contractNo() != null ? r.contractNo() : l.get("leaseDump.noNumber")));
            // A predecessor the filter left out is named by one batched read, inside the viewer's whole scope.
            Set<UUID> missing = new java.util.HashSet<>();
            for (Raw r : raws) {
                UUID prev = r.renewedFrom() != null ? r.renewedFrom() : r.transferredFrom();
                if (prev != null && !numbers.containsKey(prev)) missing.add(prev);
            }
            Map<UUID, String> others = otherContracts(t, missing, propertyScope.requireSelection(null), l);
            for (Raw r : raws) {
                rows.add(row(r, numbers, others, users, ar, l));
            }
        }
        ReportMeta meta = new ReportMeta(KEY, "leaseDump.title", names.orgName(t).orElse(null), filters, null, null,
                day, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, f.lang());
        return ReportSheet.flat(KEY, meta, COLUMNS, HIDEABLE, rows);
    }

    private ReportSheet.Row row(Raw r, Map<UUID, String> numbers, Map<UUID, String> others, Map<UUID, String> users, boolean ar,
                                ReportLabels.Bound l) {
        Map<String, Object> c = new LinkedHashMap<>();
        BigDecimal contractAmount = r.rent().add(r.otherCharges()).subtract(r.discounts());
        // A draft has no number until it posts; the row still needs a name to open it by.
        c.put("contractNo", r.contractNo() != null ? r.contractNo() : l.get("leaseDump.noNumber"));
        c.put("externalRef", blankToNull(r.externalRef()));
        UUID predecessor = r.renewedFrom() != null ? r.renewedFrom() : r.transferredFrom();
        c.put("renewalOf", predecessor == null ? null : numbers.containsKey(predecessor) ? numbers.get(predecessor) : others.get(predecessor));
        c.put("kind", l.get(r.renewedFrom() != null ? "leaseKind.RENEWAL"
                : r.transferredFrom() != null ? "leaseKind.TRANSFER" : "leaseKind.NEW"));
        c.put("status", l.get("leaseStatus." + r.status()));
        c.put("building", ReceivablesReportService.pick(ar, r.buildingName(), r.buildingNameAr()));
        c.put("unit", r.unitNumber());
        c.put("unitType", r.unitType() == null ? null : l.get("unitType." + r.unitType()));
        c.put("tenant", ReceivablesReportService.pick(ar, r.renterName(), r.renterNameAr()));
        c.put("tenantPhone", blankToNull(r.renterPhone()));
        c.put("tenantEmail", blankToNull(r.renterEmail()));
        c.put("agreementDate", r.agreementDate());
        c.put("contractDate", r.contractDate());
        c.put("startDate", r.startDate());
        c.put("endDate", r.endDate());
        c.put("termDays", r.termDays());
        c.put("noticeDate", r.noticeDate());
        c.put("terminatedOn", r.terminatedOn());
        c.put("rent", r.rent());
        c.put("discounts", r.discounts());
        c.put("otherCharges", r.otherCharges());
        c.put("contractAmount", contractAmount);
        c.put("vat", r.vat());
        c.put("totalValue", contractAmount.add(r.vat()));
        c.put("deposit", r.deposit());
        c.put("paymentMethod", r.paymentMethod() == null ? null : l.get("paymentMethod." + r.paymentMethod()));
        c.put("instalments", r.instalments());
        c.put("graceDays", r.graceDays());
        c.put("freeFrom", r.freeFrom());
        c.put("freeTo", r.freeTo());
        c.put("ejari", blankToNull(r.ejari()));
        c.put("parking", blankToNull(r.parking()));
        c.put("createdBy", r.createdBy() == null ? null : users.get(r.createdBy()));
        c.put("createdAt", day(r.createdAt()));
        c.put("postedBy", r.postedBy() == null ? null : users.get(r.postedBy()));
        c.put("postedAt", day(r.postedAt()));
        return new ReportSheet.Row(c, Map.of("leaseId", r.id()));
    }

    /**
     * Predecessors the filter left out of the report (another building, another status), named by their own
     * number in one query. One outside the viewer's buildings is left out of the map, so its cell stays blank.
     */
    private Map<UUID, String> otherContracts(UUID t, Set<UUID> ids, PropertyScope.Selection scope,
                                             ReportLabels.Bound l) {
        Map<UUID, String> out = new HashMap<>();
        if (ids.isEmpty() || scope.empty()) {
            return out;
        }
        jdbc.query("""
                select l.id, l.contract_number, l.external_contract_ref, p.code
                from leases l
                left join units u on u.id = l.unit_id and u.tenant_id = :t
                left join properties p on p.id = u.property_id and p.tenant_id = :t
                where l.tenant_id = :t and l.id in (:ids)
                  and (:unrestricted or u.property_id in (:propertyIds))""",
                new MapSqlParameterSource("t", t).addValue("ids", ids)
                        .addValue("unrestricted", scope.unrestricted()).addValue("propertyIds", scope.sqlIds()), rs -> {
                    long n = rs.getLong("contract_number");
                    String number = rs.wasNull() ? blankToNull(rs.getString("external_contract_ref"))
                            : LeaseService.displayContractNumber(rs.getString("code"), n);
                    out.put(uuid(rs, "id"), number != null ? number : l.get("leaseDump.noNumber"));
                });
        return out;
    }

    // ------------------------------------------------------------------ reading

    private record Raw(UUID id, String contractNo, String externalRef, UUID renewedFrom, UUID transferredFrom,
                       String status, String buildingName, String buildingNameAr, String unitNumber, String unitType,
                       String renterName, String renterNameAr, String renterPhone, String renterEmail,
                       LocalDate agreementDate, LocalDate contractDate, LocalDate startDate, LocalDate endDate,
                       Integer termDays, LocalDate noticeDate, LocalDate terminatedOn, BigDecimal rent,
                       BigDecimal discounts, BigDecimal otherCharges, BigDecimal vat, BigDecimal deposit,
                       String paymentMethod, long instalments, int graceDays, LocalDate freeFrom, LocalDate freeTo,
                       String ejari, String parking, UUID createdBy, Instant createdAt, UUID postedBy,
                       Instant postedAt) {}

    private List<Raw> read(UUID t, PropertyScope.Selection selection, Set<LeaseStatus> statuses, LocalDate asOf,
                           State state, LocalDate day) {
        MapSqlParameterSource p = new MapSqlParameterSource("t", t)
                .addValue("asOf", asOf, java.sql.Types.DATE)
                .addValue("day", day)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds())
                .addValue("allStatuses", statuses.isEmpty())
                .addValue("statuses", statuses.isEmpty() ? List.of("-") : statuses.stream().map(Enum::name).toList())
                .addValue("vatRate", LeaseVat.RATE);
        // The rent-free allowance is part of what a line gives away; the net is gross - discount - rent-free.
        return jdbc.query("""
                select l.id, l.contract_number, l.external_contract_ref, l.renewed_from_lease_id,
                       l.transferred_from_lease_id, l.status, l.agreement_date, l.contract_date, l.start_date,
                       l.end_date, l.total_days, l.notice_date, l.terminated_on, l.payment_method,
                       l.grace_period_days, l.grace_start_date, l.grace_end_date, l.ejari_number,
                       l.posted_by, l.posted_at,
                       p.name_en as building, p.name_ar as building_ar, p.code as property_code,
                       u.unit_number, u.type as unit_type,
                       r.name_en as renter, r.name_ar as renter_ar, r.phone, r.email,
                       coalesce(ln.rent, 0) as rent, coalesce(ln.discounts, 0) as discounts,
                       coalesce(ln.other_charges, 0) as other_charges, coalesce(ln.vat, 0) as vat,
                       coalesce(ln.deposit, 0) as deposit,
                       coalesce(ch.instalments, 0) as instalments,
                       pk.bays, ev.created_at, ev.created_by
                from leases l
                left join units u on u.id = l.unit_id and u.tenant_id = :t
                left join properties p on p.id = u.property_id and p.tenant_id = :t
                left join renters r on r.id = l.renter_id and r.tenant_id = :t
                left join lateral (
                    select sum(case when ct.behaviour = 'RENT' then x.gross_amount else 0 end) as rent,
                           sum(case when ct.behaviour <> 'DEPOSIT' then x.discount_amount + x.rent_free_amount
                                    else 0 end) as discounts,
                           sum(case when ct.behaviour = 'FEE' then x.gross_amount else 0 end) as other_charges,
                           sum(case when ct.behaviour <> 'DEPOSIT' and x.vat_applicable
                                    then round(x.net_amount * :vatRate, 2) else 0 end) as vat,
                           sum(case when ct.behaviour = 'DEPOSIT' then x.net_amount else 0 end) as deposit
                    from lease_lines x
                    join charge_types ct on ct.id = x.charge_type_id and ct.tenant_id = :t
                    where x.tenant_id = :t and x.lease_id = l.id) ln on true
                left join lateral (
                    select count(*) as instalments
                    from cheques c
                    where c.tenant_id = :t and c.lease_id = l.id
                      and c.status not in ('CANCELLED', 'REPLACED', 'RETURNED', 'TRANSFERRED')
                      and (c.row_kind <> 'DEPOSIT'
                           -- before changeset 108 a row has no kind: a deposit row says so in its narration
                           -- and carries the amount of a deposit line (the rule InstalmentVat applies)
                           or (c.row_kind is null and not (
                               lower(coalesce(c.narration, '')) like '%%deposit%%'
                               and exists (select 1 from lease_lines d
                                           join charge_types dct on dct.id = d.charge_type_id and dct.tenant_id = :t
                                           where d.tenant_id = :t and d.lease_id = l.id
                                             and dct.behaviour = 'DEPOSIT' and d.net_amount = c.amount))))) ch on true
                left join lateral (
                    select string_agg(s.spot_number, ', ' order by s.spot_number) as bays
                    from parking_spots s
                    where s.tenant_id = :t and s.attached_unit_id = l.unit_id and s.active) pk on true
                left join lateral (
                    select e.created_at, e.created_by
                    from lease_events e
                    where e.tenant_id = :t and e.lease_id = l.id
                    order by e.created_at, e.id
                    limit 1) ev0 on true
                -- An imported contract has no creation event: the import batch that made it says who and when.
                left join lateral (
                    select b.created_at, j.created_by
                    from import_batch_leases bl
                    join import_batches b on b.id = bl.batch_id and b.tenant_id = :t
                    left join import_jobs j on j.id = b.import_job_id and j.tenant_id = :t
                    where bl.lease_id = l.id
                    order by b.created_at, b.id
                    limit 1) ib on ev0.created_at is null
                cross join lateral (select coalesce(ev0.created_at, ib.created_at) as created_at,
                                           coalesce(ev0.created_by, ib.created_by) as created_by) ev
                where l.tenant_id = :t
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and (:allStatuses or l.status in (:statuses))
                  and (cast(:asOf as date) is null
                       or coalesce(l.contract_date, l.agreement_date, l.start_date) <= :asOf)
                  and %s
                order by coalesce(ev.created_at, cast(l.contract_date as timestamptz),
                                  cast(l.start_date as timestamptz)), l.contract_number, l.id
                """.formatted(state == null ? "true" : "(" + state.sql() + ")"), p, (rs, i) -> {
            long n = rs.getLong("contract_number");
            String number = rs.wasNull() ? null : LeaseService.displayContractNumber(rs.getString("property_code"), n);
            if (number == null) {
                number = blankToNull(rs.getString("external_contract_ref"));
            }
            int total = rs.getInt("total_days");
            Integer termDays = rs.wasNull() ? null : total;
            java.sql.Timestamp created = rs.getTimestamp("created_at");
            java.sql.Timestamp posted = rs.getTimestamp("posted_at");
            return new Raw(uuid(rs, "id"), number, rs.getString("external_contract_ref"),
                    uuid(rs, "renewed_from_lease_id"), uuid(rs, "transferred_from_lease_id"), rs.getString("status"),
                    rs.getString("building"), rs.getString("building_ar"), rs.getString("unit_number"),
                    rs.getString("unit_type"), rs.getString("renter"), rs.getString("renter_ar"),
                    rs.getString("phone"), rs.getString("email"), date(rs, "agreement_date"),
                    date(rs, "contract_date"), date(rs, "start_date"), date(rs, "end_date"), termDays,
                    date(rs, "notice_date"), date(rs, "terminated_on"), rs.getBigDecimal("rent"),
                    rs.getBigDecimal("discounts"), rs.getBigDecimal("other_charges"), rs.getBigDecimal("vat"),
                    rs.getBigDecimal("deposit"), rs.getString("payment_method"), rs.getLong("instalments"),
                    rs.getInt("grace_period_days"), date(rs, "grace_start_date"), date(rs, "grace_end_date"),
                    rs.getString("ejari_number"), rs.getString("bays"), uuid(rs, "created_by"),
                    created == null ? null : created.toInstant(), uuid(rs, "posted_by"),
                    posted == null ? null : posted.toInstant());
        });
    }

    private Map<UUID, String> users(UUID t, List<Raw> raws) {
        Set<UUID> ids = new java.util.HashSet<>();
        for (Raw r : raws) {
            if (r.createdBy() != null) ids.add(r.createdBy());
            if (r.postedBy() != null) ids.add(r.postedBy());
        }
        Map<UUID, String> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        jdbc.query("select id, name, email from users where (tenant_id = :t or tenant_id is null) and id in (:ids)",
                new MapSqlParameterSource("t", t).addValue("ids", ids), rs -> {
                    String name = rs.getString("name");
                    out.put(uuid(rs, "id"), name != null && !name.isBlank() ? name : rs.getString("email"));
                });
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static LocalDate day(Instant at) {
        return at == null ? null : at.atZone(DUBAI).toLocalDate();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }

    private static UUID uuid(ResultSet rs, String col) throws SQLException {
        return rs.getObject(col, UUID.class);
    }

    private static LocalDate date(ResultSet rs, String col) throws SQLException {
        java.sql.Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }
}
