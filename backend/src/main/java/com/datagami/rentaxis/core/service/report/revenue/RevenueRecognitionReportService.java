package com.datagami.rentaxis.core.service.report.revenue;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.receivables.ReportSheet;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionQueries.GlTotals;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionQueries.LeaseLedger;
import com.datagami.rentaxis.core.service.report.revenue.RevenueRecognitionQueries.Segment;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * General Ledger › Revenue recognition reconciliation (the client accountant's "Revenue recurring reconciliation",
 * 5 Dec 2026): for a period, one row per contract with rent on the books — its rent, what the ledger recognised
 * before the period, in it and to its end, what is still deferred (advance rent) at its end, and what the per-day
 * rule says should have been recognised by then ({@link ExpectedRecognition}), with the difference flagged.
 *
 * <p>The amounts are read off the journal lines {@code PostingService} wrote on the rental-income and advance-rent
 * leaves for each contract ({@link RevenueRecognitionQueries}), never off the schedule, so the report reconciles what
 * the books say. Two tie-outs prove it is complete: Σ recognised in the period = the rental-income movement of the
 * general ledger for the same period and buildings, and Σ deferred = the advance-rent balance on the period end.</p>
 *
 * <p>A contract is listed when its term overlaps the period, or its ledger moved in the period, or it still holds
 * advance rent at the period end, or it differs from the per-day rule (a run behind on a contract that has ended).
 * A contract that was fully recognised before the period and does none of these is left out. The expected figure
 * counts months that ended on or before the period end <em>and</em> today: a month still running has not been
 * recognised by anyone yet.</p>
 *
 * <p>Every read is bound to the caller's organisation and runs in one read-only REPEATABLE READ transaction (an
 * untransacted read once leaked data across organisations). The controller admits the finance roles only, as the
 * AR reports (#508); a property manager would still be narrowed to their buildings by {@link PropertyScope}.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class RevenueRecognitionReportService {

    public static final String KEY = "revenue-recognition";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern(DAY);
    /** A period longer than this is refused: the report is a month-end tool, and a decade is a typo. */
    private static final int MAX_PERIOD_DAYS = 3 * 366;

    private final RevenueRecognitionQueries queries;
    private final TenantLedgerQueries names;
    private final PropertyScope propertyScope;
    private final ReportLabels labels;
    private final Clock clock;

    public RevenueRecognitionReportService(RevenueRecognitionQueries queries, TenantLedgerQueries names,
                                           PropertyScope propertyScope, ReportLabels labels, Clock clock) {
        this.queries = queries;
        this.names = names;
        this.propertyScope = propertyScope;
        this.labels = labels;
        this.clock = clock;
    }

    /** The report's filter: the period, the building ({@code null}: all) and a contract search ({@code null}: none). */
    public record Filter(LocalDate from, LocalDate to, UUID propertyId, String search, String lang) {
        public Filter {
            lang = ReportLabels.lang(lang);
            search = search == null || search.isBlank() ? null : search.strip();
        }
    }

    /**
     * The two tie-outs and the counts the page shows above the table. {@code applicable} is false while a contract
     * search narrows the rows (the general ledger is not narrowed by it, so a difference would mean nothing).
     */
    public record TieOut(LocalDate from, LocalDate to, LocalDate expectedThrough, int contracts, int flagged,
                         BigDecimal recognisedInPeriod, BigDecimal glIncomeInPeriod, BigDecimal incomeDifference,
                         boolean incomeTies, BigDecimal deferredAtEnd, BigDecimal glDeferredAtEnd,
                         BigDecimal deferredDifference, boolean deferredTies, boolean applicable) {}

    static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.idText("contract", "col.contract", 18, "lease"),
            ReportColumn.text("tenant", "col.tenant", 26),
            ReportColumn.idText("unit", "col.unit", 12),
            ReportColumn.text("building", "col.building", 22),
            ReportColumn.date("termStart", "col.termStart", 12, DAY),
            ReportColumn.date("termEnd", "col.termEnd", 12, DAY),
            ReportColumn.money("contractRent", "col.contractRent", 15),
            ReportColumn.money("recognisedBefore", "col.recognisedBefore", 15),
            ReportColumn.money("recognisedInPeriod", "col.recognisedInPeriod", 15),
            ReportColumn.money("recognisedToDate", "col.recognisedToDate", 15),
            ReportColumn.money("deferred", "col.deferredAtEnd", 15),
            ReportColumn.money("expected", "col.expectedToDate", 15),
            ReportColumn.money("difference", "col.difference", 14),
            ReportColumn.text("check", "col.recognitionCheck", 14),
            ReportColumn.text("status", "col.contractStatus", 20));

    static final Set<String> HIDEABLE = Set.of("building", "contractRent", "recognisedBefore", "status");

    /** One contract's line, before it is printed. */
    record Line(LeaseLedger lease, String contract, BigDecimal recognisedToDate, BigDecimal expected,
                BigDecimal difference) {}

    /** The prepared run: the rows, the general ledger's own figures and the names to print them with. */
    private record Run(UUID tenantId, Filter filter, LocalDate expectedThrough, List<Line> lines, GlTotals gl,
                       List<ReportFilter> filters, String orgName) {}

    private Run run(Filter f, LocalDate today) {
        UUID t = Search.requireTenant();
        if (f.from() == null || f.to() == null) {
            throw new BusinessRuleViolationException("Both period dates are required");
        }
        if (f.to().isBefore(f.from())) {
            throw new BusinessRuleViolationException("The period ends before it starts");
        }
        if (f.to().toEpochDay() - f.from().toEpochDay() > MAX_PERIOD_DAYS) {
            throw new BusinessRuleViolationException("The period is longer than three years; pick a shorter one");
        }
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? List.of() : List.of(f.propertyId()));
        boolean ar = "ar".equals(f.lang());
        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            TenantLedgerQueries.NamedRef p = names.property(t, f.propertyId())
                    .orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", pick(ar, p.name(), p.nameAr())));
        }
        if (f.search() != null) {
            filters.add(new ReportFilter("filter.contractSearch", f.search()));
        }
        LocalDate through = today.isBefore(f.to()) ? today : f.to();

        List<LeaseLedger> leases = queries.leases(t, f.from(), f.to(), selection, f.search());
        Map<UUID, List<Segment>> segments = queries.segments(t, leases.stream().map(LeaseLedger::leaseId).toList());
        List<Line> lines = new ArrayList<>();
        for (LeaseLedger l : leases) {
            BigDecimal toDate = nz(l.recognisedBefore()).add(nz(l.recognisedInPeriod()));
            BigDecimal expected = ExpectedRecognition.through(segments.get(l.leaseId()), l.contractDate(),
                    l.incomeFromDate(), l.acquiredOn(), through);
            BigDecimal difference = toDate.subtract(expected).setScale(2, RoundingMode.HALF_UP);
            boolean overlaps = !l.startDate().isAfter(f.to()) && !effectiveEnd(l).isBefore(f.from());
            boolean moved = nz(l.recognisedInPeriod()).signum() != 0;
            boolean deferred = nz(l.deferred()).signum() != 0;
            if (!overlaps && !moved && !deferred && difference.signum() == 0) {
                continue;
            }
            lines.add(new Line(l, LeaseService.displayContractNumber(l.propertyCode(), l.contractNumber()),
                    toDate, expected, difference));
        }
        lines.sort(Comparator.comparing((Line x) -> lower(pick(ar, x.lease().propertyName(), x.lease().propertyNameAr())))
                .thenComparing(x -> naturalKey(x.lease().unitNumber()))
                .thenComparing(x -> x.lease().startDate())
                .thenComparing(x -> x.lease().leaseId().toString()));
        GlTotals gl = queries.gl(t, f.from(), f.to(), selection);
        return new Run(t, f, through, lines, gl, filters, names.orgName(t).orElse(null));
    }

    /** The report as a sheet for the screen and the files: the rows, then the tie-outs in the title band. */
    public ReportSheet sheet(Filter f, String generatedBy) {
        return sheet(f, generatedBy, today());
    }

    ReportSheet sheet(Filter f, String generatedBy, LocalDate today) {
        Run r = run(f, today);
        ReportLabels.Bound l = labels.bind(f.lang());
        boolean ar = "ar".equals(f.lang());
        List<ReportSheet.Row> rows = new ArrayList<>(r.lines().size());
        for (Line x : r.lines()) {
            LeaseLedger le = x.lease();
            Map<String, Object> cells = new LinkedHashMap<>();
            cells.put("contract", x.contract() != null ? x.contract()
                    : le.externalRef() != null && !le.externalRef().isBlank() ? le.externalRef().strip() : null);
            cells.put("tenant", Objects.toString(pick(ar, le.renterName(), le.renterNameAr()), ""));
            cells.put("unit", le.unitNumber() == null ? null : le.unitNumber().strip());
            cells.put("building", buildingName(le, ar));
            cells.put("termStart", le.startDate());
            cells.put("termEnd", le.endDate());
            cells.put("contractRent", nz(le.contractRent()).setScale(2, RoundingMode.HALF_UP));
            cells.put("recognisedBefore", nz(le.recognisedBefore()));
            cells.put("recognisedInPeriod", nz(le.recognisedInPeriod()));
            cells.put("recognisedToDate", x.recognisedToDate());
            cells.put("deferred", nz(le.deferred()));
            cells.put("expected", x.expected());
            cells.put("difference", x.difference());
            cells.put("check", l.get(checkKey(x.difference())));
            cells.put("status", status(le, f.to(), l));
            Map<String, UUID> refs = new LinkedHashMap<>();
            refs.put("leaseId", le.leaseId());
            rows.add(new ReportSheet.Row(cells, refs));
        }
        TieOut tie = tieOut(r);
        List<ReportFilter> lines = new ArrayList<>(r.filters());
        lines.add(new ReportFilter("revrec.expectedThrough", r.expectedThrough().format(DAY_FORMAT)));
        if (tie.applicable()) {
            lines.add(new ReportFilter("revrec.tieIncome", tieText(l, tie.incomeTies(), tie.incomeDifference(),
                    tie.glIncomeInPeriod())));
            lines.add(new ReportFilter("revrec.tieDeferred", tieText(l, tie.deferredTies(), tie.deferredDifference(),
                    tie.glDeferredAtEnd())));
        } else {
            lines.add(new ReportFilter("revrec.tieIncome", l.get("revrec.tieNotApplicable")));
        }
        ReportMeta meta = new ReportMeta(KEY, "revrec.title", r.orgName(), lines, f.from(), f.to(), null,
                ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, f.lang());
        return ReportSheet.flat(KEY, meta, COLUMNS, HIDEABLE, rows);
    }

    /** The tie-outs alone, for the page's summary above the table. */
    public TieOut tieOut(Filter f) {
        return tieOut(run(f, today()));
    }

    TieOut tieOut(Filter f, LocalDate today) {
        return tieOut(run(f, today));
    }

    private static TieOut tieOut(Run r) {
        BigDecimal inPeriod = BigDecimal.ZERO;
        BigDecimal deferred = BigDecimal.ZERO;
        int flagged = 0;
        for (Line x : r.lines()) {
            inPeriod = inPeriod.add(nz(x.lease().recognisedInPeriod()));
            deferred = deferred.add(nz(x.lease().deferred()));
            if (x.difference().signum() != 0) {
                flagged++;
            }
        }
        inPeriod = inPeriod.setScale(2, RoundingMode.HALF_UP);
        deferred = deferred.setScale(2, RoundingMode.HALF_UP);
        BigDecimal glIncome = nz(r.gl().incomeInPeriod()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal glDeferred = nz(r.gl().deferredAtEnd()).setScale(2, RoundingMode.HALF_UP);
        BigDecimal incomeDiff = inPeriod.subtract(glIncome);
        BigDecimal deferredDiff = deferred.subtract(glDeferred);
        return new TieOut(r.filter().from(), r.filter().to(), r.expectedThrough(), r.lines().size(), flagged,
                inPeriod, glIncome, incomeDiff, incomeDiff.signum() == 0, deferred, glDeferred, deferredDiff,
                deferredDiff.signum() == 0, r.filter().search() == null);
    }

    // ------------------------------------------------------------------ helpers

    private LocalDate today() {
        return LocalDate.now(clock.withZone(DUBAI));
    }

    /** The last day the contract runs: its termination day when it was cut short, else its end. */
    private static LocalDate effectiveEnd(LeaseLedger l) {
        return l.terminatedOn() != null && l.terminatedOn().isBefore(l.endDate()) ? l.terminatedOn() : l.endDate();
    }

    static String checkKey(BigDecimal difference) {
        int s = difference.signum();
        return s == 0 ? "revrec.check.ok" : s < 0 ? "revrec.check.behind" : "revrec.check.ahead";
    }

    /**
     * The contract's state as the accountant reads it at the period end: "Not started" when its term begins after
     * it, its termination day when it was terminated, else its status.
     */
    private static String status(LeaseLedger l, LocalDate to, ReportLabels.Bound labels) {
        if (l.startDate().isAfter(to)) {
            return labels.get("revrec.status.notStarted");
        }
        String s = labels.get("leaseStatus." + l.status());
        if (l.terminatedOn() != null && ("TERMINATED".equals(l.status()) || "CLOSED".equals(l.status()))) {
            return labels.get("revrec.status.terminatedOn", s, l.terminatedOn().format(DAY_FORMAT));
        }
        return s;
    }

    private static String tieText(ReportLabels.Bound l, boolean ties, BigDecimal difference, BigDecimal gl) {
        return ties ? l.get("revrec.tiesYes", gl) : l.get("revrec.tiesNo", difference, gl);
    }

    private static String buildingName(LeaseLedger l, boolean ar) {
        String name = Objects.toString(pick(ar, l.propertyName(), l.propertyNameAr()), "");
        return l.propertyCode() == null || l.propertyCode().isBlank() ? name : name + " (" + l.propertyCode() + ")";
    }

    /** "2" before "10": a unit number's digits compare as a number, padded. */
    static String naturalKey(String s) {
        if (s == null) {
            return "~";
        }
        StringBuilder out = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+|\\D+").matcher(s.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String part = m.group();
            out.append(Character.isDigit(part.charAt(0)) ? "%012d".formatted(Long.parseLong(part.length() > 12
                    ? part.substring(part.length() - 12) : part)) : part);
        }
        return out.toString();
    }

    static String pick(boolean ar, String en, String arName) {
        return ar && arName != null && !arName.isBlank() ? arName : en;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
