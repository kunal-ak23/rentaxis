package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.payables.AdvanceDTO;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.cheque.ChequeQueryService;
import com.datagami.rentaxis.core.service.payables.PayablesService;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Aged;
import com.datagami.rentaxis.core.service.report.receivables.ReceivableAgeing.Debit;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesQueries.Bounce;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesQueries.Contract;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesQueries.Movement;
import com.datagami.rentaxis.core.service.report.receivables.ReceivablesQueries.Named;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The accountant's receivables reports (5 Dec 2026 list) and the Advance Paid report, read-only over the ledger:
 * <ul>
 *   <li><b>Tenant Outstanding</b>: one row per tenant: total debit, total credit, ledger balance (their difference),
 *       uncleared PDCs, net due, instalments past due, overdue, oldest overdue day;</li>
 *   <li><b>AR Ageing</b>: each tenant's net due and instalments past due, by contract or one row per tenant, aged by
 *       invoice day or due day ({@link ReceivableAgeing.Basis}), in Current / 1-30 / 31-60 / 61-90 / 90+, in
 *       0-30 / 31-60 / 61-90 / 90+ or in 30-day buckets up to a year ({@link ReceivableAgeing.Buckets});</li>
 *   <li><b>Unit-wise Receivables</b>: by building and unit: balance, instalments past due, overdue, pending PDCs;</li>
 *   <li><b>Cheque Bounce</b>: the cheques returned in a period, with their replacements;</li>
 *   <li><b>Advance Paid</b>: every vendor's unallocated payments and supplier credit notes.</li>
 * </ul>
 *
 * <p>The first three read the same movements ({@link ReceivablesQueries#movements}), so they tie: Σ net due of the
 * Tenant Outstanding = the AR Ageing's net due = the Unit-wise balance = the trial balance of the {@code RECEIVABLE}
 * leaves (the {@code RENT_RECEIVABLE} role) on the day, and Σ ledger balance = that plus the {@code PDC_RECEIVABLE}
 * leaves; the Tenant Outstanding's Σ (total debit − total credit) is that same Σ ledger balance. The instalments
 * past due and not received ({@link ReceivablesQueries#pastDue}: the app's Due list's rule)
 * are still in the PDC receivable, so they are shown in their own column and never added to the net due; the
 * ageing's total and the overdue figures count them: AR Ageing total = net due + instalments past due, and overdue =
 * the late part of the net due + instalments past due. Every read is bound to the caller's organisation and runs in
 * one read-only REPEATABLE READ transaction (an untransacted read once leaked data across organisations); a property
 * manager is narrowed to their buildings by
 * {@link PropertyScope}, though the controller admits finance roles only.</p>
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class ReceivablesReportService {

    public static final String TENANT_OUTSTANDING = "tenant-outstanding";
    public static final String AR_AGEING = "ar-ageing";
    public static final String UNIT_RECEIVABLES = "unit-receivables";
    public static final String CHEQUE_BOUNCES = "cheque-bounces";
    public static final String ADVANCES_PAID = "advances-paid";

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");
    private static final String DAY = "dd/MM/yyyy";

    private final ReceivablesQueries queries;
    private final TenantLedgerQueries names;
    private final PayablesService payables;
    private final PropertyScope propertyScope;
    private final ReportLabels labels;
    private final Clock clock;
    private final com.datagami.rentaxis.domain.repository.ChequeRepository cheques;

    public ReceivablesReportService(ReceivablesQueries queries, TenantLedgerQueries names, PayablesService payables,
                                    PropertyScope propertyScope, ReportLabels labels, Clock clock,
                                    com.datagami.rentaxis.domain.repository.ChequeRepository cheques) {
        this.cheques = cheques;
        this.queries = queries;
        this.names = names;
        this.payables = payables;
        this.propertyScope = propertyScope;
        this.labels = labels;
        this.clock = clock;
    }

    /** The filter of the three receivable reports. {@code asOf} {@code null} is today (Dubai). */
    public record ArFilter(LocalDate asOf, UUID propertyId, boolean onlyWithBalance, String lang) {
        public ArFilter {
            lang = ReportLabels.lang(lang);
        }
    }

    /**
     * How the AR Ageing ages and prints: the {@code basis} each open debit is aged from, the {@code buckets} and the
     * {@code view} (a row per contract within a band per tenant, or one row per tenant). Every combination has the
     * same net due, instalments past due and total, row for row: only the buckets move.
     */
    public record AgeingOptions(ReceivableAgeing.Basis basis, ReceivableAgeing.Buckets buckets, AgeingView view) {
        /** #508's report: by due day, Current to 90+, by contract. */
        public static final AgeingOptions BY_DUE_DATE = new AgeingOptions(ReceivableAgeing.Basis.DUE,
                ReceivableAgeing.Buckets.STANDARD, AgeingView.CONTRACT);
        /** The client's year-end ageing (10 Dec 2026): by invoice day, 30-day buckets up to a year, by tenant. */
        public static final AgeingOptions BY_INVOICE = new AgeingOptions(ReceivableAgeing.Basis.INVOICE,
                ReceivableAgeing.Buckets.MONTHLY, AgeingView.TENANT);

        public AgeingOptions {
            Objects.requireNonNull(basis, "basis");
            Objects.requireNonNull(buckets, "buckets");
            Objects.requireNonNull(view, "view");
        }
    }

    /** The AR Ageing's rows: one per contract (in a band per tenant), or one per tenant. */
    public enum AgeingView { CONTRACT, TENANT }

    /** The Cheque Bounce report's filter: the returned day between {@code from} and {@code to}. */
    public record BounceFilter(LocalDate from, LocalDate to, UUID propertyId, String lang) {
        public BounceFilter {
            Objects.requireNonNull(from, "from");
            Objects.requireNonNull(to, "to");
            lang = ReportLabels.lang(lang);
        }
    }

    // ------------------------------------------------------------------ columns

    static final List<ReportColumn> OUTSTANDING_COLUMNS = List.of(
            ReportColumn.text("tenant", "col.tenant", 30),
            ReportColumn.text("contracts", "col.contracts", 28),
            ReportColumn.idText("units", "col.units", 22),
            ReportColumn.money("totalDebit", "col.totalDebit", 16),
            ReportColumn.money("totalCredit", "col.totalCredit", 16),
            ReportColumn.money("ledgerBalance", "col.ledgerBalance", 16),
            ReportColumn.money("pdcs", "col.unclearedPdcs", 16),
            ReportColumn.money("netDue", "col.netDue", 16),
            ReportColumn.money("pastDue", "col.pastDue", 18),
            ReportColumn.money("overdue", "col.overdue", 16),
            ReportColumn.date("oldestOverdue", "col.oldestOverdue", 14, DAY));

    static final List<ReportColumn> AGEING_COLUMNS = ageingColumns(AgeingOptions.BY_DUE_DATE);

    /**
     * The AR Ageing's columns: the contract and unit (or the tenant), a column per bucket (label key
     * {@code col.age<Key>}: {@code current} is {@code col.ageCurrent}), the net due, the instalments past due and the
     * total.
     */
    static List<ReportColumn> ageingColumns(AgeingOptions o) {
        List<ReportColumn> cols = new ArrayList<>();
        if (o.view() == AgeingView.TENANT) {
            cols.add(ReportColumn.text("tenant", "col.tenant", 30));
        } else {
            cols.add(ReportColumn.idText("contract", "col.contract", 20, "lease"));
            cols.add(ReportColumn.idText("unit", "col.unit", 16));
        }
        int width = o.buckets() == ReceivableAgeing.Buckets.MONTHLY ? 12 : 14;
        for (String k : o.buckets().keys()) {
            // By invoice day the first standard bucket is what was invoiced today (or is dated later), not
            // "not due yet".
            String label = "current".equals(k) && o.basis() == ReceivableAgeing.Basis.INVOICE
                    ? "col.ageToday" : bucketLabel(k);
            cols.add(ReportColumn.money(k, label, width));
        }
        cols.add(ReportColumn.money("netDue", "col.netDue", 16));
        cols.add(ReportColumn.money("pastDue", "col.pastDue", 18));
        cols.add(ReportColumn.money("total", "col.total", 16));
        return List.copyOf(cols);
    }

    /** {@code current} → {@code col.ageCurrent}, {@code d1to30} → {@code col.age1to30}, {@code m0to30} → {@code col.ageM0to30}. */
    static String bucketLabel(String key) {
        if (key.startsWith("d")) {
            return "col.age" + key.substring(1);
        }
        return "col.age" + Character.toUpperCase(key.charAt(0)) + key.substring(1);
    }

    static final List<ReportColumn> UNIT_COLUMNS = List.of(
            ReportColumn.idText("unit", "col.unit", 14),
            ReportColumn.text("tenant", "col.tenant", 28),
            ReportColumn.idText("contract", "col.contract", 20, "lease"),
            ReportColumn.money("balance", "col.netDue", 16),
            ReportColumn.money("pastDue", "col.pastDue", 18),
            ReportColumn.money("overdue", "col.overdue", 16),
            ReportColumn.money("pdcs", "col.pendingPdcs", 16));

    static final List<ReportColumn> BOUNCE_COLUMNS = List.of(
            ReportColumn.text("tenant", "col.tenant", 28),
            ReportColumn.idText("unit", "col.unit", 16),
            ReportColumn.idText("chqNo", "col.chqNo", 14, "lease"),
            ReportColumn.text("bank", "col.bank", 18),
            ReportColumn.date("chequeDate", "col.chequeDate", 12, DAY),
            ReportColumn.money("amount", "col.amount", 14),
            ReportColumn.date("returnedOn", "col.returnedOn", 12, DAY),
            ReportColumn.text("reason", "col.reason", 24),
            ReportColumn.text("replaced", "col.replaced", 10),
            ReportColumn.idText("replacement", "col.replacement", 26),
            // Client, 23 Dec 2026: whether the return is still open, what it still owes, and the day the paper
            // physically came back from the bank (changeset 235).
            ReportColumn.text("bounceStatus", "col.status", 10),
            ReportColumn.money("outstanding", "col.outstanding", 14),
            ReportColumn.date("receivedBack", "col.receivedBack", 12, DAY));

    static final List<ReportColumn> ADVANCE_COLUMNS = List.of(
            ReportColumn.idText("voucherNo", "col.voucherNo", 16),
            ReportColumn.text("type", "col.type", 18),
            ReportColumn.date("docDate", "col.docDate", 12, DAY),
            ReportColumn.text("method", "col.method", 14),
            ReportColumn.idText("reference", "col.reference", 18),
            ReportColumn.money("paid", "col.paid", 16),
            ReportColumn.money("allocated", "col.allocated", 16),
            ReportColumn.money("open", "col.openAdvance", 16));

    // ------------------------------------------------------------------ positions

    /**
     * One contract's receivable on the day (a line without a contract counts under its renter, unit and building):
     * {@code receivable} the RENT_RECEIVABLE balance (net due), {@code pdc} the PDC_RECEIVABLE balance (uncleared
     * instruments), {@code pastDue} the instalments past due and not received (part of {@code pdc}; see
     * {@link ReceivablesQueries#pastDue}), {@code aged} the receivable's FIFO ageing plus those instalments, each from
     * its due day (so its buckets add up to {@code receivable + pastDue}).
     */
    record Position(UUID renterId, UUID leaseId, UUID unitId, UUID propertyId, BigDecimal receivable, BigDecimal pdc,
                    BigDecimal pastDue, Aged aged, List<Debit> debits, List<Debit> pastDueItems) {
        BigDecimal ledger() {
            return receivable.add(pdc);
        }

        /** The receivable aged FIFO plus the instalments past due, on {@code basis} in {@code set}. */
        Aged aged(LocalDate asOf, ReceivableAgeing.Basis basis, ReceivableAgeing.Buckets set) {
            return ReceivableAgeing.age(receivable, debits, asOf, basis, set)
                    .plus(ReceivableAgeing.ageOpenItems(pastDueItems, asOf, basis, set));
        }
    }

    private record Key(UUID renterId, UUID leaseId, UUID unitId, UUID propertyId) {}

    private static final class Acc {
        BigDecimal receivable = BigDecimal.ZERO;
        BigDecimal pdc = BigDecimal.ZERO;
        BigDecimal pastDue = BigDecimal.ZERO;
        final List<Debit> debits = new ArrayList<>();
        final List<Debit> pastDueItems = new ArrayList<>();
    }

    /** The prepared run: the scope's positions and the names to print them with. */
    private record Run(UUID tenantId, LocalDate asOf, PropertyScope.Selection selection, boolean ar,
                       List<Position> positions, Map<UUID, Named> renters,
                       Map<UUID, Contract> contracts, Map<UUID, Contract> units, Map<UUID, Contract> properties,
                       Map<UUID, Contract> buildings, List<ReportFilter> filters, String orgName) {

        /** The filter band plus the AR Ageing's options. */
        Run withFilters(List<ReportFilter> more) {
            List<ReportFilter> all = new ArrayList<>(filters);
            all.addAll(more);
            return new Run(tenantId, asOf, selection, ar, positions, renters, contracts, units, properties, buildings,
                    all, orgName);
        }
    }

    private Run run(ArFilter f) {
        UUID t = Search.requireTenant();
        LocalDate asOf = f.asOf() != null ? f.asOf() : LocalDate.now(clock.withZone(DUBAI));
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? List.of() : List.of(f.propertyId()));
        boolean ar = "ar".equals(f.lang());
        ReportLabels.Bound l = labels.bind(f.lang());
        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            TenantLedgerQueries.NamedRef p = names.property(t, f.propertyId())
                    .orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", pick(ar, p.name(), p.nameAr())));
        }
        if (f.onlyWithBalance()) {
            filters.add(new ReportFilter("filter.onlyWithBalance", l.get("report.yes")));
        }

        Map<Key, Acc> byKey = new LinkedHashMap<>();
        for (Movement m : queries.movements(t, asOf, selection)) {
            Key k = new Key(m.renterId(), m.leaseId(), m.leaseId() == null ? m.unitId() : null,
                    m.leaseId() == null ? m.propertyId() : null);
            Acc a = byKey.computeIfAbsent(k, x -> new Acc());
            BigDecimal net = nz(m.debit()).subtract(nz(m.credit()));
            if (m.pdc()) {
                a.pdc = a.pdc.add(net);
            } else {
                a.receivable = a.receivable.add(net);
                if (m.item() && nz(m.debit()).signum() > 0) {
                    a.debits.add(new Debit(m.due(), m.invoiced() == null ? m.due() : m.invoiced(), m.debit()));
                }
            }
        }
        for (ReceivablesQueries.PastDue d : queries.pastDue(t, asOf, selection)) {
            Acc a = byKey.computeIfAbsent(new Key(d.renterId(), d.leaseId(), null, null), x -> new Acc());
            a.pastDue = a.pastDue.add(d.amount());
            // An instalment is invoiced on its cheque's date: invoiced and due on the same day.
            a.pastDueItems.add(new Debit(d.due(), d.amount()));
        }
        List<Position> positions = new ArrayList<>(byKey.size());
        byKey.forEach((k, a) -> positions.add(new Position(k.renterId(), k.leaseId(), k.unitId(), k.propertyId(),
                a.receivable, a.pdc, a.pastDue, ReceivableAgeing.age(a.receivable, a.debits, asOf)
                        .plus(ReceivableAgeing.ageOpenItems(a.pastDueItems, asOf)), List.copyOf(a.debits),
                List.copyOf(a.pastDueItems))));

        Set<UUID> leaseIds = positions.stream().map(Position::leaseId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, Contract> contracts = queries.contracts(t, leaseIds);
        Set<UUID> unitIds = positions.stream().map(Position::unitId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<UUID, Contract> units = queries.units(t, unitIds);
        Set<UUID> propertyIds = positions.stream().map(Position::propertyId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, Contract> properties = queries.properties(t, propertyIds);
        Map<UUID, Named> renters = queries.renters(t, positions.stream().map(Position::renterId).toList());
        // Each building's names, once: a contract's, else a unit's, else the building's own row.
        Map<UUID, Contract> buildings = new HashMap<>(properties);
        units.values().forEach(c -> { if (c.propertyId() != null) buildings.put(c.propertyId(), c); });
        contracts.values().forEach(c -> { if (c.propertyId() != null) buildings.put(c.propertyId(), c); });
        return new Run(t, asOf, selection, ar, positions, renters, contracts, units, properties, buildings, filters,
                names.orgName(t).orElse(null));
    }

    private ReportMeta meta(String key, String titleKey, Run r, String lang, String generatedBy) {
        return new ReportMeta(key, titleKey, r.orgName(), r.filters(), null, null, r.asOf(),
                ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, lang);
    }

    // ------------------------------------------------------------------ Tenant Outstanding

    /**
     * One row per tenant, by name ("No tenant" last): the contracts and units, the total debit and total credit of
     * the tenant's receivable up to the day ({@link ReceivablesQueries#debitCredit}), the ledger balance (their
     * difference: net due + the uncleared PDCs), the uncleared PDCs, the net due, the instalments past due and not received, what is overdue
     * (the late part of the net due + those instalments) and the oldest overdue day. With {@code onlyWithBalance}, a
     * tenant whose ledger balance and net due are both nil is left out.
     */
    public ReportSheet tenantOutstanding(ArFilter f, String generatedBy) {
        Run r = run(f);
        ReportLabels.Bound l = labels.bind(f.lang());
        Map<UUID, ReceivablesQueries.DebitCredit> debitCredit = queries.debitCredit(r.tenantId(), r.asOf(),
                r.selection());
        Map<UUID, List<Position>> byRenter = new LinkedHashMap<>();
        for (Position p : r.positions()) {
            byRenter.computeIfAbsent(orNone(p.renterId()), k -> new ArrayList<>()).add(p);
        }
        List<ReportSheet.Row> rows = new ArrayList<>();
        for (UUID renter : sortedRenters(byRenter.keySet(), r)) {
            List<Position> ps = byRenter.get(renter);
            BigDecimal receivable = ps.stream().map(Position::receivable).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal pdc = ps.stream().map(Position::pdc).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal pastDue = ps.stream().map(Position::pastDue).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal ledger = receivable.add(pdc);
            if (f.onlyWithBalance() && ledger.signum() == 0 && receivable.signum() == 0) {
                continue;
            }
            Aged aged = ps.stream().map(Position::aged).reduce(Aged.zero(), Aged::plus);
            Set<String> contractNames = new LinkedHashSet<>();
            Set<String> unitNames = new LinkedHashSet<>();
            ps.stream().sorted(Comparator.comparing(p -> Objects.toString(unitLabel(p, r), "")))
                    .forEach(p -> {
                        Contract c = p.leaseId() == null ? null : r.contracts().get(p.leaseId());
                        if (c != null && c.name() != null) {
                            contractNames.add(c.name());
                        }
                        String u = unitLabel(p, r);
                        if (u != null) {
                            unitNames.add(u);
                        }
                    });
            Map<String, Object> cells = new LinkedHashMap<>();
            cells.put("tenant", renterName(renter, r, l));
            cells.put("contracts", contractNames.isEmpty() ? null : String.join(", ", contractNames));
            cells.put("units", unitNames.isEmpty() ? null : String.join(", ", unitNames));
            ReceivablesQueries.DebitCredit dc = debitCredit.getOrDefault(renter,
                    new ReceivablesQueries.DebitCredit(BigDecimal.ZERO, BigDecimal.ZERO));
            cells.put("totalDebit", dc.debit());
            cells.put("totalCredit", dc.credit());
            cells.put("ledgerBalance", ledger);
            cells.put("pdcs", pdc);
            cells.put("netDue", receivable);
            cells.put("pastDue", pastDue);
            cells.put("overdue", aged.overdue());
            cells.put("oldestOverdue", aged.oldestOverdue());
            Map<String, UUID> refs = new LinkedHashMap<>();
            if (!NONE_ID.equals(renter)) {
                refs.put("renterId", renter);
            }
            rows.add(new ReportSheet.Row(cells, refs));
        }
        return ReportSheet.flat(TENANT_OUTSTANDING, meta(TENANT_OUTSTANDING, "tenantOutstanding.title", r, f.lang(),
                generatedBy), OUTSTANDING_COLUMNS, Set.of("contracts", "units", "overdue", "oldestOverdue"), rows);
    }

    // ------------------------------------------------------------------ AR Ageing

    /** #508's AR Ageing: by due day, Current to 90+, a row per contract ({@link AgeingOptions#BY_DUE_DATE}). */
    public ReportSheet ageing(ArFilter f, String generatedBy) {
        return ageing(f, AgeingOptions.BY_DUE_DATE, generatedBy);
    }

    /**
     * Each tenant with a net due or an instalment past due, by name: the net due aged FIFO over the contract's open
     * debits, each from its invoice day or its due day ({@code o.basis()}), and each instalment past due aged from
     * its own day (an instalment is raised and due on its date, so both bases read the same day), in
     * {@code o.buckets()}. Every contract is aged on its own, so a credit on one contract never settles another's
     * debt.
     * <ul>
     *   <li>{@link AgeingView#CONTRACT}: a PARTY band per tenant, a row per contract, the tenant's Sub Total;</li>
     *   <li>{@link AgeingView#TENANT}: one row per tenant, the sum of its contract rows.</li>
     * </ul>
     * The REPORT TOTAL's net due and instalments past due equal the Tenant Outstanding's, its total is their sum, and
     * each row's buckets add up to its total, whatever the options.
     */
    public ReportSheet ageing(ArFilter f, AgeingOptions o, String generatedBy) {
        ReportLabels.Bound l = labels.bind(f.lang());
        Run r = run(f).withFilters(List.of(
                new ReportFilter("filter.ageingBasis", l.get("ageing.basis." + o.basis())),
                new ReportFilter("filter.ageingBuckets", l.get("ageing.buckets." + o.buckets())),
                new ReportFilter("filter.ageingView", l.get("ageing.view." + o.view()))));
        Map<UUID, List<Position>> byRenter = new LinkedHashMap<>();
        for (Position p : r.positions()) {
            if (p.receivable().signum() != 0 || p.pastDue().signum() != 0) {
                byRenter.computeIfAbsent(orNone(p.renterId()), k -> new ArrayList<>()).add(p);
            }
        }
        List<String> keys = o.buckets().keys();
        List<ReportColumn> columns = ageingColumns(o);
        ReportMeta meta = meta(AR_AGEING, "arAgeing.title", r, f.lang(), generatedBy);
        if (o.view() == AgeingView.TENANT) {
            List<ReportSheet.Row> rows = new ArrayList<>();
            for (UUID renter : sortedRenters(byRenter.keySet(), r)) {
                List<Position> ps = byRenter.get(renter);
                Aged aged = ps.stream().map(p -> p.aged(r.asOf(), o.basis(), o.buckets()))
                        .reduce(Aged.zero(o.buckets()), Aged::plus);
                BigDecimal netDue = ps.stream().map(Position::receivable).reduce(BigDecimal.ZERO, BigDecimal::add);
                BigDecimal pastDue = ps.stream().map(Position::pastDue).reduce(BigDecimal.ZERO, BigDecimal::add);
                Map<String, Object> cells = new LinkedHashMap<>();
                cells.put("tenant", renterName(renter, r, l));
                putBuckets(cells, keys, aged);
                cells.put("netDue", netDue);
                cells.put("pastDue", pastDue);
                cells.put("total", netDue.add(pastDue));
                Map<String, UUID> refs = new LinkedHashMap<>();
                if (!NONE_ID.equals(renter)) {
                    refs.put("renterId", renter);
                }
                rows.add(new ReportSheet.Row(cells, refs));
            }
            return ReportSheet.flat(AR_AGEING, meta, columns, Set.of("netDue", "pastDue"), rows);
        }
        List<ReportSheet.Group> groups = new ArrayList<>();
        for (UUID renter : sortedRenters(byRenter.keySet(), r)) {
            List<ReportSheet.Row> rows = new ArrayList<>();
            List<Position> ps = new ArrayList<>(byRenter.get(renter));
            ps.sort(Comparator.comparing((Position p) -> Objects.toString(contractName(p, r), "~"))
                    .thenComparing(p -> Objects.toString(unitLabel(p, r), "")));
            for (Position p : ps) {
                Map<String, Object> cells = new LinkedHashMap<>();
                cells.put("contract", contractName(p, r));
                cells.put("unit", unitLabel(p, r));
                putBuckets(cells, keys, p.aged(r.asOf(), o.basis(), o.buckets()));
                cells.put("netDue", p.receivable());
                cells.put("pastDue", p.pastDue());
                cells.put("total", p.receivable().add(p.pastDue()));
                Map<String, UUID> refs = new LinkedHashMap<>();
                if (p.leaseId() != null) {
                    refs.put("leaseId", p.leaseId());
                }
                rows.add(new ReportSheet.Row(cells, refs));
            }
            groups.add(new ReportSheet.Group(l.get("tenantLedger.tenantBand", renterName(renter, r, l)), rows));
        }
        return new ReportSheet(AR_AGEING, meta, columns, Set.of("unit", "netDue", "pastDue"), Band.PARTY, false, groups,
                "report.subTotal");
    }

    private static void putBuckets(Map<String, Object> cells, List<String> keys, Aged aged) {
        for (int i = 0; i < keys.size(); i++) {
            cells.put(keys.get(i), aged.buckets().get(i));
        }
    }

    // ------------------------------------------------------------------ Unit-wise Receivables

    /**
     * By building (a GROUP band, by name; "No building" last), a row per unit and contract with something on it: the
     * tenant, the net due, the instalments past due and not received, what is overdue (the late part of the net due +
     * those instalments) and the pending PDCs, by unit number.
     */
    public ReportSheet unitReceivables(ArFilter f, String generatedBy) {
        Run r = run(f);
        ReportLabels.Bound l = labels.bind(f.lang());
        Map<UUID, List<Position>> byProperty = new LinkedHashMap<>();
        for (Position p : r.positions()) {
            if (p.receivable().signum() != 0 || p.pdc().signum() != 0 || p.pastDue().signum() != 0) {
                byProperty.computeIfAbsent(orNone(propertyOf(p, r)), k -> new ArrayList<>()).add(p);
            }
        }
        List<UUID> order = new ArrayList<>(byProperty.keySet());
        order.sort(Comparator.comparing((UUID id) -> NONE_ID.equals(id))
                .thenComparing(id -> lower(buildingName(id, r, l))));
        List<ReportSheet.Group> groups = new ArrayList<>();
        for (UUID property : order) {
            List<Position> ps = new ArrayList<>(byProperty.get(property));
            ps.sort(Comparator.comparing((Position p) -> naturalKey(unitNumber(p, r)))
                    .thenComparing(p -> lower(renterName(orNone(p.renterId()), r, l))));
            List<ReportSheet.Row> rows = new ArrayList<>();
            for (Position p : ps) {
                Map<String, Object> cells = new LinkedHashMap<>();
                cells.put("unit", unitNumber(p, r));
                cells.put("tenant", renterName(orNone(p.renterId()), r, l));
                cells.put("contract", contractName(p, r));
                cells.put("balance", p.receivable());
                cells.put("pastDue", p.pastDue());
                cells.put("overdue", p.aged().overdue());
                cells.put("pdcs", p.pdc());
                Map<String, UUID> refs = new LinkedHashMap<>();
                if (p.leaseId() != null) {
                    refs.put("leaseId", p.leaseId());
                }
                rows.add(new ReportSheet.Row(cells, refs));
            }
            groups.add(new ReportSheet.Group(buildingName(property, r, l), rows));
        }
        return new ReportSheet(UNIT_RECEIVABLES, meta(UNIT_RECEIVABLES, "unitReceivables.title", r, f.lang(),
                generatedBy), UNIT_COLUMNS, Set.of("contract"), Band.GROUP, false, groups, "report.subTotal");
    }

    // ------------------------------------------------------------------ Cheque Bounce

    /** The cheques returned between {@code from} and {@code to}, by tenant and unit, with what replaced them. */
    public ReportSheet chequeBounces(BounceFilter f, String generatedBy) {
        UUID t = Search.requireTenant();
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? List.of() : List.of(f.propertyId()));
        boolean ar = "ar".equals(f.lang());
        ReportLabels.Bound l = labels.bind(f.lang());
        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            TenantLedgerQueries.NamedRef p = names.property(t, f.propertyId())
                    .orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", pick(ar, p.name(), p.nameAr())));
        }
        List<ReportSheet.Row> rows = new ArrayList<>();
        List<Bounce> bounces = queries.bounces(t, f.from(), f.to(), selection, ar);
        // Open or settled by the Returned / replace queue's own figure (OPEN_DUE_CTE), so the report and the screen
        // never disagree on a return; what it still carries is the Outstanding column.
        Map<UUID, BigDecimal> open = bounces.isEmpty() ? Map.of()
                : com.datagami.rentaxis.core.service.cheque.ReturnOutcomes.openAmounts(cheques.bouncedOpenAmountsOf(t,
                        false, LocalDate.now(clock), null, true, ChequeQueryService.nonEmpty(List.of()),
                        bounces.stream().map(Bounce::chequeId).toList()));
        for (Bounce b : bounces) {
            Map<String, Object> cells = new LinkedHashMap<>();
            cells.put("tenant", b.renterId() == null ? l.get("tenantLedger.noTenant")
                    : Objects.toString(pick(ar, b.renterName(), b.renterNameAr()), ""));
            cells.put("unit", unit(b.unitNumber(), b.propertyCode()));
            cells.put("chqNo", b.chequeNumber());
            cells.put("bank", b.bank());
            cells.put("chequeDate", b.chequeDate());
            cells.put("amount", b.amount());
            cells.put("returnedOn", b.returnedOn());
            cells.put("reason", b.reason() == null ? null : l.get("bounceReason." + b.reason()));
            boolean replaced = b.replacementId() != null || "REPLACED".equals(b.status());
            cells.put("replaced", l.get(replaced ? "report.yes" : "report.no"));
            cells.put("replacement", b.replacementId() == null ? null : replacement(b));
            BigDecimal owed = "BOUNCED".equals(b.status()) ? nz(open.get(b.chequeId())) : BigDecimal.ZERO;
            cells.put("bounceStatus", l.get(owed.signum() > 0 ? "bounceStatus.OPEN" : "bounceStatus.SETTLED"));
            cells.put("outstanding", owed);
            cells.put("receivedBack", b.receivedBackOn());
            Map<String, UUID> refs = new LinkedHashMap<>();
            refs.put("chequeId", b.chequeId());
            if (b.leaseId() != null) {
                refs.put("leaseId", b.leaseId());
            }
            rows.add(new ReportSheet.Row(cells, refs));
        }
        ReportMeta meta = new ReportMeta(CHEQUE_BOUNCES, "chequeBounces.title", names.orgName(t).orElse(null), filters,
                f.from(), f.to(), null, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, f.lang());
        return ReportSheet.flat(CHEQUE_BOUNCES, meta, BOUNCE_COLUMNS,
                Set.of("bank", "chequeDate", "reason", "replacement", "receivedBack"),
                rows);
    }

    // ------------------------------------------------------------------ Advance Paid

    /** Every vendor (a PARTY band, by name) with its payments not yet allocated to an invoice on {@code asOf}. */
    public ReportSheet advancesPaid(LocalDate asOf, String lang, String generatedBy) {
        UUID t = Search.requireTenant();
        LocalDate day = asOf != null ? asOf : LocalDate.now(clock.withZone(DUBAI));
        String lg = ReportLabels.lang(lang);
        boolean ar = "ar".equals(lg);
        ReportLabels.Bound l = labels.bind(lg);
        Map<UUID, Named> vendors = queries.vendors(t);
        Map<UUID, List<AdvanceDTO>> byVendor = new TreeMap<>(Comparator
                .comparing((UUID id) -> lower(vendorName(id, vendors, ar)))
                .thenComparing(UUID::toString));
        for (AdvanceDTO a : payables.advancesAsOf(day)) {
            byVendor.computeIfAbsent(a.vendorId(), k -> new ArrayList<>()).add(a);
        }
        List<ReportSheet.Group> groups = new ArrayList<>();
        byVendor.forEach((vendor, advances) -> {
            List<ReportSheet.Row> rows = new ArrayList<>();
            for (AdvanceDTO a : advances) {
                Map<String, Object> cells = new LinkedHashMap<>();
                cells.put("voucherNo", a.voucherNumber());
                cells.put("type", l.get("PCN".equals(a.docType()) ? "advancesPaid.creditNote" : "advancesPaid.payment"));
                cells.put("docDate", a.docDate());
                cells.put("method", a.paymentMethod() == null ? null : l.get("paymentMethod." + a.paymentMethod()));
                cells.put("reference", a.reference());
                cells.put("paid", a.paid());
                cells.put("allocated", a.allocated());
                cells.put("open", a.unallocated());
                rows.add(new ReportSheet.Row(cells, Map.of()));
            }
            groups.add(new ReportSheet.Group(l.get("advancesPaid.vendorBand", vendorName(vendor, vendors, ar)), rows));
        });
        ReportMeta meta = new ReportMeta(ADVANCES_PAID, "advancesPaid.title", names.orgName(t).orElse(null), List.of(),
                null, null, day, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, lg);
        return new ReportSheet(ADVANCES_PAID, meta, ADVANCE_COLUMNS, Set.of("method", "reference"), Band.PARTY, false,
                groups, "report.subTotal");
    }

    // ------------------------------------------------------------------ helpers

    private static final UUID NONE_ID = ReceivablesQueries.NONE;

    private static UUID orNone(UUID id) {
        return id == null ? NONE_ID : id;
    }

    /** Tenants by printed name (case-insensitive), "No tenant" last. */
    private List<UUID> sortedRenters(Set<UUID> ids, Run r) {
        List<UUID> out = new ArrayList<>(ids);
        out.sort(Comparator.comparing((UUID id) -> NONE_ID.equals(id))
                .thenComparing(id -> lower(renterName(id, r, null)))
                .thenComparing(UUID::toString));
        return out;
    }

    private static String renterName(UUID id, Run r, ReportLabels.Bound l) {
        if (NONE_ID.equals(id)) {
            return l == null ? "" : l.get("tenantLedger.noTenant");
        }
        Named n = r.renters().get(id);
        return n == null ? "" : Objects.toString(pick(r.ar(), n.name(), n.nameAr()), "");
    }

    private static String vendorName(UUID id, Map<UUID, Named> vendors, boolean ar) {
        Named n = vendors.get(id);
        return n == null ? "" : Objects.toString(pick(ar, n.name(), n.nameAr()), "");
    }

    private static String contractName(Position p, Run r) {
        Contract c = p.leaseId() == null ? null : r.contracts().get(p.leaseId());
        return c == null ? null : c.name();
    }

    /** The unit and building a position sits in: its contract's, else the line's own. */
    private static Contract place(Position p, Run r) {
        if (p.leaseId() != null) {
            return r.contracts().get(p.leaseId());
        }
        if (p.unitId() != null) {
            return r.units().get(p.unitId());
        }
        return p.propertyId() == null ? null : r.properties().get(p.propertyId());
    }

    private static UUID propertyOf(Position p, Run r) {
        Contract c = place(p, r);
        return c == null ? null : c.propertyId();
    }

    private static String unitNumber(Position p, Run r) {
        Contract c = place(p, r);
        return c == null ? null : c.unitNumber();
    }

    /** {@code "101 (TWR)"}: the unit and its building's code. */
    private static String unitLabel(Position p, Run r) {
        Contract c = place(p, r);
        return c == null ? null : unit(c.unitNumber(), c.propertyCode());
    }

    private static String unit(String unitNumber, String propertyCode) {
        if (unitNumber == null || unitNumber.isBlank()) {
            return null;
        }
        return propertyCode == null || propertyCode.isBlank() ? unitNumber.strip()
                : unitNumber.strip() + " (" + propertyCode.strip() + ")";
    }

    private static String buildingName(UUID id, Run r, ReportLabels.Bound l) {
        if (NONE_ID.equals(id)) {
            return l.get("unitReceivables.noBuilding");
        }
        Contract c = r.buildings().get(id);
        if (c == null) {
            return "";
        }
        String name = Objects.toString(pick(r.ar(), c.propertyName(), c.propertyNameAr()), "");
        return c.propertyCode() == null || c.propertyCode().isBlank() ? name : name + " (" + c.propertyCode() + ")";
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

    private static String replacement(Bounce b) {
        StringBuilder s = new StringBuilder(Objects.toString(b.replacementNumber(), "—"));
        if (b.replacementDate() != null) {
            s.append(" · ").append(b.replacementDate().format(java.time.format.DateTimeFormatter.ofPattern(DAY)));
        }
        return s.toString();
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
