package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.GridRenderer;
import com.datagami.rentaxis.core.service.report.grid.GroupPager;
import com.datagami.rentaxis.core.service.report.grid.JsonGridSink;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportWriter;
import com.datagami.rentaxis.core.service.report.grid.RowStyle;
import com.datagami.rentaxis.core.service.report.grid.XlsxStyle;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementResult.Line;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantStatementResult.Tenant;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Renders a {@link TenantStatementResult}, the Tenant Ledger "by tenant" layout the client's accountant used in
 * PACT RevenU: a PARTY band per tenant, then
 * <ol>
 *   <li>"Posted": brought forward, the posted rows with a running balance, Sub Total;</li>
 *   <li>"List of PDCs / Receipts": the uncleared cheques by maturity, with their Sub Total;</li>
 * </ol>
 * and the tenant's total (posted balance + uncleared PDCs), then the REPORT TOTAL. A page that starts inside a
 * section re-opens it as "(continued)" with the balance carried forward.
 */
public final class TenantStatementGrid {

    public static final String KEY = "tenant-statement";

    /** The client's column list, in his order. */
    public static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.date("docDate", "col.docDate", 12, "dd-MM-yyyy"),
            ReportColumn.idText("docNo", "col.docNo", 14, "journal"),
            ReportColumn.text("particular", "col.particular", 36),
            ReportColumn.money("debit", "col.debit", 14),
            ReportColumn.money("credit", "col.credit", 14),
            ReportColumn.balance("balance", "col.balance", 16, "debit", "credit"),
            // ID_TEXT: "101 (TWR)" stays left-to-right inside an Arabic page (screen and PDF), a text cell in Excel.
            ReportColumn.idText("unit", "col.unit", 14),
            ReportColumn.idText("chqNo", "col.chqNo", 12),
            ReportColumn.date("chequeDate", "col.chequeDate", 12, "dd/MM/yyyy"),
            ReportColumn.text("payeeBank", "col.payeeBank", 18),
            ReportColumn.date("clearedDate", "col.clearedDate", 12, "dd/MM/yyyy"),
            ReportColumn.text("postedBy", "col.postedBy", 18));

    /** The column keys a caller may hide (every column but the figures the totals are made of). */
    public static final Set<String> HIDEABLE = Set.of("docNo", "balance", "unit", "chqNo", "chequeDate", "payeeBank",
            "clearedDate", "postedBy");

    private TenantStatementGrid() {
    }

    /**
     * The columns a file prints: the named ones left out entirely (not merely hidden, so an Excel user cannot unhide
     * them); unknown or non-hideable keys are ignored.
     */
    static List<ReportColumn> columns(Collection<String> hidden) {
        if (hidden == null || hidden.isEmpty()) {
            return COLUMNS;
        }
        return COLUMNS.stream().filter(c -> !(HIDEABLE.contains(c.key()) && hidden.contains(c.key()))).toList();
    }

    public static void feed(TenantStatementResult r, ReportWriter w, ReportLabels.Bound labels, List<ReportColumn> columns) {
        GroupPager.PageSpan span = r.span();
        if (span != null) {
            w.markPartial();
        }
        w.begin(r.meta(), columns);
        // Without the Balance column (hidden by the viewer) there is no brought-forward or carried-forward row.
        boolean balance = columns.stream().anyMatch(c -> "balance".equals(c.key()));
        Set<String> keys = columns.stream().map(ReportColumn::key).collect(java.util.stream.Collectors.toSet());
        Map<UUID, List<Line>> byTenant = new LinkedHashMap<>();
        for (Line l : r.lines()) {
            byTenant.computeIfAbsent(key(l.renterId()), k -> new ArrayList<>()).add(l);
        }
        String posted = labels.get("tenantStatement.posted");
        String pdcs = labels.get("tenantStatement.pdcs");
        for (Tenant t : r.tenants()) {
            if (span != null && (t.ordinal() < span.firstGroup() || t.ordinal() > span.lastGroup())) {
                continue;
            }
            List<Line> ls = byTenant.getOrDefault(key(t.renterId()), List.of());
            List<Line> postedRows = ls.stream().filter(l -> !l.pending()).toList();
            List<Line> pdcRows = ls.stream().filter(Line::pending).toList();
            boolean startsMid = span != null && t.ordinal() == span.firstGroup() && span.firstRow() > 1;
            int firstRow = startsMid ? span.firstRow() : 1;
            int lastRow = span == null || t.ordinal() < span.lastGroup() ? t.rowCount() : span.lastRow();

            if (startsMid) {
                w.continueGroup(1, Band.PARTY, t.label(), null);
            } else {
                w.openGroup(1, Band.PARTY, t.label());
            }

            // 1. Posted
            boolean postedOpen = false;
            if (!startsMid) {
                w.openGroup(2, Band.GROUP, posted);
                if (balance) {
                    w.opening(t.opening());
                }
                postedOpen = true;
            } else if (firstRow <= t.postedCount()) {
                w.continueGroup(2, Band.GROUP, posted, balance ? carried(t.opening(), postedRows) : null);
                postedOpen = true;
            }
            for (Line l : postedRows) {
                w.row(cells(l, keys), RowStyle.PLAIN, refs(l));
            }
            if (lastRow < t.postedCount()) {
                w.end(r.reportTotals());                      // the page stops inside the posted rows
                return;
            }
            if (postedOpen) {
                w.closeGroup(labels.get("report.subTotal"), t.postedTotals());
            }
            if (lastRow < t.rowCount() && lastRow <= t.postedCount()) {
                w.end(r.reportTotals());                      // the page ends on the last posted row: PDCs start next page
                return;
            }

            // 2. List of PDCs / Receipts
            if (t.pdcCount() > 0) {
                if (firstRow > t.postedCount() + 1) {
                    w.continueGroup(2, Band.GROUP, pdcs, balance ? carried(BigDecimal.ZERO, pdcRows) : null);
                } else {
                    w.openGroup(2, Band.GROUP, pdcs);
                }
                for (Line l : pdcRows) {
                    w.row(cells(l, keys), RowStyle.PLAIN, refs(l));
                }
                if (lastRow < t.rowCount()) {
                    w.end(r.reportTotals());                  // the page stops inside the PDC list
                    return;
                }
                w.closeGroup(labels.get("tenantStatement.pdcSubTotal"), t.pdcTotals());
            }
            w.closeGroup(labels.get("tenantStatement.tenantTotal"), t.totals());
        }
        w.end(r.reportTotals());
    }

    /** The screen's grid (every column shown; the page hides columns itself). */
    public static ReportGridDTO json(TenantStatementResult r, ReportLabels labels) {
        GroupPager.PageSpan s = r.span();
        ReportGridDTO.Page page = s == null
                ? ReportGridDTO.Page.whole(r.totalRows(), r.tenants().size())
                : new ReportGridDTO.Page(r.page(), r.pageCount(), r.pageRows(), r.totalRows(), r.tenants().size(),
                        s.firstGroup(), s.lastGroup(), false, false);
        JsonGridSink sink = new JsonGridSink(page);
        ReportLabels.Bound bound = labels.bind(r.meta().lang());
        feed(r, new ReportWriter(sink, bound, Integer.MAX_VALUE), bound, COLUMNS);
        return sink.result();
    }

    /** The file's bytes, with the columns the user hid on screen hidden here too. */
    public static byte[] file(TenantStatementResult r, ExportFormat f, ReportLabels labels, int rowCap, Collection<String> hidden) {
        ReportLabels.Bound bound = labels.bind(r.meta().lang());
        List<ReportColumn> cols = columns(hidden);
        return GridRenderer.render(f, XlsxStyle.TENANT_LEDGER, bound, rowCap, w -> feed(r, w, bound, cols));
    }

    /** {@code tenant-statement-<from>-<to>.<ext>}, with {@code -ar} before the dot for an Arabic report. */
    public static String filename(TenantStatementResult r, ExportFormat f) {
        String ar = "ar".equals(r.meta().lang()) ? "-ar" : "";
        return KEY + "-" + r.meta().from() + "-" + r.meta().to() + ar + "." + f.ext();
    }

    // ------------------------------------------------------------------

    /** The balance the earlier page ended on: {@code start} plus the section's movement before this page's first row. */
    private static BigDecimal carried(BigDecimal start, List<Line> ls) {
        if (ls.isEmpty()) {
            return start;
        }
        Line l0 = ls.get(0);
        return start.add(l0.movement()).subtract(nz(l0.debit()).subtract(nz(l0.credit())));
    }

    /** The row's cells for the columns this file prints (a column the viewer hid is left out). */
    private static Map<String, Object> cells(Line l, Set<String> keys) {
        Map<String, Object> c = cells(l);
        c.keySet().retainAll(keys);
        return c;
    }

    private static Map<String, Object> cells(Line l) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("docDate", l.entryDate());
        c.put("docNo", l.entryNumber());
        c.put("particular", l.particular());
        c.put("debit", l.debit());
        c.put("credit", l.credit());
        c.put("unit", l.unit());
        c.put("chqNo", l.chqNo());
        c.put("chequeDate", l.chequeDate());
        c.put("payeeBank", l.payeeBank());
        c.put("clearedDate", l.clearedDate());
        c.put("postedBy", l.postedBy());
        return c;
    }

    private static Map<String, UUID> refs(Line l) {
        Map<String, UUID> refs = new LinkedHashMap<>();
        refs.put("entryId", l.entryId());
        refs.put("leaseId", l.leaseId());
        refs.put("chequeId", l.chequeId());
        refs.values().removeIf(Objects::isNull);
        return refs;
    }

    /** "No tenant" lines group under the nil UUID. */
    private static UUID key(UUID renterId) {
        return renterId == null ? TenantStatementQueries.NONE : renterId;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
