package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.renewal.NonRenewalRule;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.GridRenderer;
import com.datagami.rentaxis.core.service.report.grid.JsonGridSink;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.grid.ReportWriter;
import com.datagami.rentaxis.core.service.report.grid.RowStyle;
import com.datagami.rentaxis.core.service.report.grid.TotalRule;
import com.datagami.rentaxis.core.service.report.grid.XlsxStyle;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The Non-renewal report (the client, 15 Dec 2026: "non renewal also i need building wise &amp; month wise report"):
 * the contracts that will not be renewed, ending in a range of months, grouped by building and, inside each building,
 * by the month the contract ends. Each row is a unit with its tenant, contract number, end date, annual rent and why
 * it counts; each month and each building closes with a Sub Total of its count and annual rent, then the REPORT TOTAL.
 *
 * <p><b>Non-renewal</b> is {@link NonRenewalRule#REPORT}, the dashboard card's rule over the months picked: a contract
 * that went on the books and was not terminated early (ACTIVE, NOTICE_GIVEN, ON_HOLD, EXPIRED, or CLOSED after its
 * expiry, so a past month is complete whether or not its contracts have been closed since), leaving in the months
 * picked, carrying a "Not renewing" mark, a notice to vacate or the renter's "Move out" answer, from which no renewal
 * has been drafted or posted. The <b>Leaves on</b> date shown, and the month a row falls in, is the day it leaves
 * ({@link NonRenewalRule#LEAVES}): under notice, the earlier of the intended move-out date (when on file) and the
 * contract's end date; otherwise the end date.</p>
 *
 * <p><b>Annual rent</b> is the Rent Roll's: the rent charged now ({@code current_rent_amount}, else
 * {@code rent_amount}) over one year ({@link RentRollReportService#annual}).</p>
 *
 * <p>The lease readers, as the Rent Roll: finance roles see every building; a PROPERTY_MANAGER their assigned ones
 * ({@link PropertyScope}; naming another building or one of its towers is a 404). Every statement binds the
 * organisation ({@code :t}) on every table it reads, in one read-only transaction.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class NonRenewalReportService {

    public static final String KEY = "non-renewal";
    /** The longest range of months one report covers. */
    static final int MAX_MONTHS = 24;
    /** The default range: this month and the five after it. */
    static final int DEFAULT_MONTHS = 6;

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";

    private final NamedParameterJdbcTemplate jdbc;
    private final TenantLedgerQueries names;
    private final PropertyScope propertyScope;
    private final Clock clock;

    public NonRenewalReportService(NamedParameterJdbcTemplate jdbc, TenantLedgerQueries names,
                                   PropertyScope propertyScope, Clock clock) {
        this.jdbc = jdbc;
        this.names = names;
        this.propertyScope = propertyScope;
        this.clock = clock;
    }

    /** The months (null: this month, and five months on), the optional building and tower, and the language. */
    public record Filter(YearMonth from, YearMonth to, UUID propertyId, UUID buildingId, String lang) {
        public Filter {
            lang = ReportLabels.lang(lang);
        }
    }

    static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.idText("unit", "col.unit", 10),
            ReportColumn.text("tower", "col.tower", 14),
            ReportColumn.text("tenant", "col.tenant", 28),
            ReportColumn.idText("contractNo", "col.contractNo", 18, "lease"),
            ReportColumn.date("endDate", "col.leavesOn", 12, DAY),
            ReportColumn.money("annualRent", "col.annualRent", 16),
            ReportColumn.text("reason", "col.nonRenewalReason", 24),
            ReportColumn.integer("units", "col.nonRenewalUnits", 8, TotalRule.COUNT));

    /** What a viewer may hide. */
    static final Set<String> HIDEABLE = Set.of("tower", "reason");

    // ------------------------------------------------------------------ the report

    public Sheet nonRenewal(Filter f, String generatedBy) {
        UUID t = Search.requireTenant();
        LocalDate today = LocalDate.now(clock.withZone(DUBAI));
        YearMonth from = f.from() != null ? f.from() : YearMonth.from(today);
        YearMonth to = f.to() != null ? f.to() : from.plusMonths(DEFAULT_MONTHS - 1);
        if (to.isBefore(from)) {
            throw new BusinessRuleViolationException("The last month is before the first month.");
        }
        if (from.plusMonths(MAX_MONTHS).isBefore(to.plusMonths(1))) {
            throw new BusinessRuleViolationException("Pick at most " + MAX_MONTHS + " months.");
        }
        boolean ar = "ar".equals(f.lang());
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

        List<Raw> raws = selection.empty() ? List.of() : new ArrayList<>(read(t, from.atDay(1), to.atEndOfMonth(), f, selection));
        Locale locale = Locale.forLanguageTag(ar ? "ar" : "en");
        DateTimeFormatter monthFormat = DateTimeFormatter.ofPattern("MMMM yyyy", locale);
        List<Raw> sorted = raws.stream()
                .sorted(Comparator.comparing((Raw r) -> lower(ReceivablesReportService.pick(ar, r.building(), r.buildingAr())))
                        .thenComparing(Raw::propertyId)
                        .thenComparing(Raw::endDate)
                        .thenComparing(r -> ReceivablesReportService.naturalKey(r.unitNumber()))
                        .thenComparing(r -> r.leaseId().toString()))
                .toList();
        Map<UUID, BuildingGroup> buildings = new LinkedHashMap<>();
        for (Raw r : sorted) {
            BuildingGroup b = buildings.computeIfAbsent(r.propertyId(),
                    k -> new BuildingGroup(ReceivablesReportService.pick(ar, r.building(), r.buildingAr()), new LinkedHashMap<>()));
            YearMonth m = YearMonth.from(r.endDate());
            b.months().computeIfAbsent(m, k -> new MonthGroup(monthFormat.format(m), new ArrayList<>())).rows().add(r);
        }
        ReportMeta meta = new ReportMeta(KEY, "nonRenewal.title", names.orgName(t).orElse(null), filters,
                from.atDay(1), to.atEndOfMonth(), null, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy,
                f.lang());
        return new Sheet(meta, new ArrayList<>(buildings.values()), sorted.size(), ar);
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

    // ------------------------------------------------------------------ reading

    private record Raw(UUID leaseId, UUID propertyId, String building, String buildingAr, String unitNumber,
                       String tower, String towerAr, String renter, String renterAr, String contractNo,
                       LocalDate endDate, Integer termDays, BigDecimal rent, boolean notice, boolean marked,
                       boolean moveOut) {}

    private List<Raw> read(UUID t, LocalDate from, LocalDate to, Filter f, PropertyScope.Selection selection) {
        MapSqlParameterSource p = new MapSqlParameterSource("t", t)
                .addValue("nrFrom", from)
                .addValue("nrTo", to)
                .addValue("buildingId", f.buildingId(), Types.OTHER)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                select l.id as lease_id, """ + NonRenewalRule.LEAVES + """
                 as end_date, l.contract_number, l.external_contract_ref, l.total_days,
                       coalesce(l.current_rent_amount, l.rent_amount) as rent,
                       (l.status = 'NOTICE_GIVEN' or l.notice_date is not null) as notice,
                       (l.not_renewing_at is not null) as marked,
                       exists (select 1 from renewal_opportunities ro
                               where ro.lease_id = l.id and ro.tenant_id = :t and ro.intent = 'MOVE_OUT') as move_out,
                       u.unit_number, p.id as property_id, p.name_en as building, p.name_ar as building_ar, p.code,
                       b.name_en as tower, b.name_ar as tower_ar, r.name_en as renter, r.name_ar as renter_ar
                from leases l
                join units u on u.id = l.unit_id and u.tenant_id = :t
                join properties p on p.id = u.property_id and p.tenant_id = :t
                left join buildings b on b.id = u.building_id and b.tenant_id = :t
                left join renters r on r.id = l.renter_id and r.tenant_id = :t
                where l.tenant_id = :t
                  and (:unrestricted or u.property_id in (:propertyIds))
                  and (cast(:buildingId as uuid) is null or u.building_id = :buildingId)
                  and """ + NonRenewalRule.REPORT, p, (rs, i) -> raw(rs));
    }

    private static Raw raw(ResultSet rs) throws SQLException {
        String number = null;
        long n = rs.getLong("contract_number");
        if (!rs.wasNull()) {
            number = LeaseService.displayContractNumber(rs.getString("code"), n);
        }
        if (number == null) {
            String ref = rs.getString("external_contract_ref");
            number = ref == null || ref.isBlank() ? null : ref.strip();
        }
        int days = rs.getInt("total_days");
        Integer termDays = rs.wasNull() ? null : days;
        return new Raw(rs.getObject("lease_id", UUID.class), rs.getObject("property_id", UUID.class),
                rs.getString("building"), rs.getString("building_ar"), rs.getString("unit_number"),
                rs.getString("tower"), rs.getString("tower_ar"), rs.getString("renter"), rs.getString("renter_ar"),
                number, rs.getDate("end_date").toLocalDate(), termDays, rs.getBigDecimal("rent"),
                rs.getBoolean("notice"), rs.getBoolean("marked"), rs.getBoolean("move_out"));
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ rendering

    private record BuildingGroup(String label, Map<YearMonth, MonthGroup> months) {}

    private record MonthGroup(String label, List<Raw> rows) {}

    /**
     * One run of the report, read inside the transaction and rendered after it through the shared report grid, so
     * the screen, Excel, PDF and CSV print the same figures: a band per building, a band per month inside it, the
     * month's rows and its Sub Total, the building's Sub Total, then the REPORT TOTAL. The screen gets it whole.
     */
    public static final class Sheet {
        private final ReportMeta meta;
        private final List<BuildingGroup> buildings;
        private final long totalRows;
        private final boolean ar;

        private Sheet(ReportMeta meta, List<BuildingGroup> buildings, long totalRows, boolean ar) {
            this.meta = meta;
            this.buildings = buildings;
            this.totalRows = totalRows;
            this.ar = ar;
        }

        public long totalRows() {
            return totalRows;
        }

        public ReportMeta meta() {
            return meta;
        }

        /** The whole report, as the screen's grid. */
        public ReportGridDTO json(ReportLabels labels) {
            JsonGridSink sink = new JsonGridSink(ReportGridDTO.Page.whole(totalRows, buildings.size()));
            ReportLabels.Bound bound = labels.bind(meta.lang());
            feed(new ReportWriter(sink, bound, Integer.MAX_VALUE), bound, COLUMNS);
            return sink.result();
        }

        /** The whole report as a file, the hideable columns the viewer hid left out. */
        public byte[] file(ExportFormat f, ReportLabels labels, int rowCap, Collection<String> hidden) {
            ReportLabels.Bound bound = labels.bind(meta.lang());
            List<ReportColumn> cols = hidden == null || hidden.isEmpty() ? COLUMNS
                    : COLUMNS.stream().filter(c -> !(HIDEABLE.contains(c.key()) && hidden.contains(c.key()))).toList();
            return GridRenderer.render(f, XlsxStyle.PACT, bound, rowCap, w -> feed(w, bound, cols));
        }

        /** {@code non-renewal-<from>-<to>.<ext>}, with {@code -ar} before the dot for an Arabic report. */
        public String filename(ExportFormat f) {
            return KEY + "-" + meta.from() + "-" + meta.to() + ("ar".equals(meta.lang()) ? "-ar" : "") + "." + f.ext();
        }

        private void feed(ReportWriter w, ReportLabels.Bound labels, List<ReportColumn> cols) {
            w.begin(meta, cols);
            Set<String> keys = cols.stream().map(ReportColumn::key).collect(Collectors.toSet());
            for (BuildingGroup b : buildings) {
                w.openGroup(1, Band.GROUP, b.label());
                for (MonthGroup m : b.months().values()) {
                    w.openGroup(2, Band.GROUP, m.label());
                    for (Raw r : m.rows()) {
                        Map<String, Object> cells = cells(r, labels);
                        cells.keySet().retainAll(keys);
                        w.row(cells, RowStyle.PLAIN, Map.of("leaseId", r.leaseId()));
                    }
                    w.closeGroup(labels.get("nonRenewal.monthTotal", m.label()));
                }
                w.closeGroup(labels.get("nonRenewal.buildingTotal", b.label()));
            }
            w.end();
        }

        private Map<String, Object> cells(Raw r, ReportLabels.Bound labels) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("unit", r.unitNumber());
            c.put("tower", ReceivablesReportService.pick(ar, r.tower(), r.towerAr()));
            c.put("tenant", ReceivablesReportService.pick(ar, r.renter(), r.renterAr()));
            c.put("contractNo", r.contractNo() != null ? r.contractNo() : labels.get("leaseDump.noNumber"));
            c.put("endDate", r.endDate());
            c.put("annualRent", RentRollReportService.annual(r.rent(), r.termDays()));
            List<String> why = new ArrayList<>();
            if (r.notice()) why.add(labels.get("nonRenewal.reason.notice"));
            if (r.marked()) why.add(labels.get("nonRenewal.reason.marked"));
            if (r.moveOut()) why.add(labels.get("nonRenewal.reason.moveOut"));
            c.put("reason", String.join(", ", why));
            return c;
        }
    }
}
