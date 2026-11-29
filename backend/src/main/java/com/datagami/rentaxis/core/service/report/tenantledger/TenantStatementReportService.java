package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.GroupPager;
import com.datagami.rentaxis.core.service.report.grid.ReportCaps;
import com.datagami.rentaxis.core.service.report.grid.ReportFilter;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries.NamedRef;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries.Scope;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementQueries.GroupRow;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementQueries.LineRow;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementQueries.PageBounds;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementResult.Line;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementResult.Tenant;
import com.datagami.rentaxis.core.util.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * The Tenant Ledger's "by tenant" layout (client feedback of 27 Nov, PACT RevenU): one ledger per tenant across every
 * receivable account, unit and building, with a Posted section and a List of PDCs / Receipts
 * ({@link TenantStatementQueries}). Same filter, property scope, 404 rules and REPEATABLE READ snapshot as
 * {@link TenantLedgerReportService}.
 */
@Service
@Transactional(readOnly = true, timeout = 60, isolation = Isolation.REPEATABLE_READ)
public class TenantStatementReportService {

    private static final ZoneId DUBAI = ZoneId.of("Asia/Dubai");

    private final TenantStatementQueries queries;
    private final TenantLedgerQueries names;
    private final PropertyScope propertyScope;
    private final ReportLabels labels;
    private final ReportCaps caps;
    private final Clock clock;

    public TenantStatementReportService(TenantStatementQueries queries, TenantLedgerQueries names,
                                        PropertyScope propertyScope, ReportLabels labels, ReportCaps caps, Clock clock) {
        this.queries = queries;
        this.names = names;
        this.propertyScope = propertyScope;
        this.labels = labels;
        this.caps = caps;
        this.clock = clock;
    }

    /** One screen page of whole tenants while they fit, a longer tenant split across pages. */
    public TenantStatementResult page(TenantLedgerFilter f, int page, int pageRows, String generatedBy) {
        Objects.requireNonNull(f, "filter");
        Prepared p = prepare(f, generatedBy);
        int size = Math.max(1, Math.min(pageRows, caps.screenPageRows()));
        List<GroupPager.PageSpan> plan = GroupPager.plan(p.groups().stream().map(GroupRow::rowCount).toList(), size);
        int index = Math.max(0, Math.min(page, plan.size() - 1));
        GroupPager.PageSpan span = plan.get(index);
        List<LineRow> raw = List.of();
        if (p.scope() != null && span.lastGroup() >= span.firstGroup()) {
            List<GroupRow> onPage = p.groups().subList(span.firstGroup(), span.lastGroup() + 1);
            List<UUID> renters = onPage.stream().map(GroupRow::renterId).filter(Objects::nonNull).toList();
            boolean noTenant = onPage.stream().anyMatch(g -> g.renterId() == null);
            raw = queries.lines(p.scope(), renters, noTenant, new PageBounds(onPage.get(0).renterId(), span.firstRow(),
                    onPage.get(onPage.size() - 1).renterId(), span.lastRow()));
        }
        return p.result(lines(p, raw), span, index, plan.size(), size);
    }

    /** The whole report for a file; over the format's row cap it is a 422 before any line is read. */
    public TenantStatementResult export(TenantLedgerFilter f, ExportFormat format, String generatedBy) {
        Objects.requireNonNull(f, "filter");
        Objects.requireNonNull(format, "format");
        Prepared p = prepare(f, generatedBy);
        caps.requireWithin(format, p.totalRows());
        List<LineRow> raw = p.scope() == null ? List.of() : queries.lines(p.scope(), null, false, null);
        return p.result(lines(p, raw), null, 0, 1, 0);
    }

    // ------------------------------------------------------------------

    private record Prepared(TenantLedgerFilter filter, ReportMeta meta, Scope scope, List<GroupRow> groups,
                            List<Tenant> tenants, ReportLabels.Bound labels) {

        long totalRows() {
            return groups.stream().mapToLong(GroupRow::rowCount).sum();
        }

        TenantStatementResult result(List<Line> lines, GroupPager.PageSpan span, int page, int pageCount, int pageRows) {
            return new TenantStatementResult(meta, tenants, lines, span, page, pageCount, pageRows, totalRows());
        }
    }

    private Prepared prepare(TenantLedgerFilter f, String generatedBy) {
        UUID t = Search.requireTenant();
        PropertyScope.Selection selection = propertyScope.requireSelection(
                f.propertyId() == null ? List.of() : List.of(f.propertyId()));
        ReportLabels.Bound l = labels.bind(f.lang());
        boolean ar = "ar".equals(f.lang());

        List<ReportFilter> filters = new ArrayList<>();
        if (f.propertyId() != null) {
            NamedRef property = names.property(t, f.propertyId()).orElseThrow(() -> new NotFoundException("Property not found"));
            filters.add(new ReportFilter("filter.property", name(ar, property)));
        }
        if (f.accountIds().isEmpty()) {
            filters.add(new ReportFilter("filter.accounts", l.get("filter.allReceivable")));
        } else {
            Map<UUID, NamedRef> found = names.accounts(t, f.accountIds());
            if (!found.keySet().containsAll(f.accountIds())) {
                throw new NotFoundException("Account not found");
            }
            filters.add(new ReportFilter("filter.accounts",
                    found.values().stream().map(a -> name(ar, a)).collect(Collectors.joining(", "))));
        }
        if (f.renterId() != null) {
            NamedRef renter = names.renter(t, f.renterId()).orElseThrow(() -> new NotFoundException("Renter not found"));
            filters.add(new ReportFilter("filter.tenant", name(ar, renter)));
        }
        if (f.leaseId() != null) {
            NamedRef lease = names.lease(t, f.leaseId()).orElseThrow(() -> new NotFoundException("Lease not found"));
            filters.add(new ReportFilter("filter.contract", name(ar, lease)));
        }
        if (f.onlyWithBalance()) {
            filters.add(new ReportFilter("filter.onlyWithBalance", l.get("report.yes")));
        }
        if (f.hideReversed()) {
            filters.add(new ReportFilter("filter.hideReversed", l.get("report.yes")));
        }
        ReportMeta meta = new ReportMeta(TenantStatementGrid.KEY, "tenantLedger.title", names.orgName(t).orElse(null),
                filters, f.from(), f.to(), null, ZonedDateTime.now(clock).withZoneSameInstant(DUBAI), generatedBy, f.lang());

        List<UUID> accountIds = f.accountIds().isEmpty() ? names.receivableLeafIds(t) : f.accountIds();
        if (accountIds.isEmpty() || selection.empty()) {
            return new Prepared(f, meta, null, List.of(), List.of(), l);
        }
        Scope scope = new Scope(t, f.from(), f.to(), accountIds, f.renterId(), f.leaseId(), selection,
                f.onlyWithBalance(), f.hideReversed(), ar);
        List<GroupRow> groups = queries.groups(scope);
        List<Tenant> tenants = new ArrayList<>(groups.size());
        for (int i = 0; i < groups.size(); i++) {
            GroupRow g = groups.get(i);
            String renter = g.renterId() == null ? l.get("tenantLedger.noTenant")
                    : Objects.toString(TenantLedgerRules.pick(ar, g.renterName(), g.renterNameAr()), "");
            tenants.add(new Tenant(i, g.renterId(), l.get("tenantLedger.tenantBand", renter), nz(g.opening()),
                    nz(g.debit()), nz(g.credit()), g.postedCount(), nz(g.pdcDebit()), nz(g.pdcCredit()), g.pdcCount()));
        }
        return new Prepared(f, meta, scope, groups, tenants, l);
    }

    private static List<Line> lines(Prepared p, List<LineRow> raw) {
        boolean ar = "ar".equals(p.filter().lang());
        List<Line> out = new ArrayList<>(raw.size());
        for (LineRow r : raw) {
            out.add(new Line(r.renterId(), r.rn(), r.pending(), nz(r.movement()), r.entryId(), r.entryNumber(),
                    r.entryDate(), TenantStatementRules.particular(r, p.labels(), ar), blankZero(r.debit()),
                    blankZero(r.credit()), TenantStatementRules.unit(r.unitNumber(), r.propertyCode()),
                    TenantLedgerRules.chqNo(r.chequeId(), r.chequeNumber(), r.chequeMode()),
                    r.chequeId() == null ? null : r.chequeDate(),
                    TenantLedgerRules.payeeBank(r.chequeId(), r.payeeBank(), r.chequeMode()),
                    TenantStatementRules.clearedDate(r.chequeId(), r.clearedAt(), p.filter().to()),
                    TenantStatementRules.postedBy(r.postedByName(), p.labels()), r.leaseId(), r.chequeId()));
        }
        return out;
    }

    private static String name(boolean ar, NamedRef ref) {
        return Objects.toString(TenantLedgerRules.pick(ar, ref.name(), ref.nameAr()), "");
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal blankZero(BigDecimal v) {
        return v == null || v.signum() == 0 ? null : v;
    }
}
