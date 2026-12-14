package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.api.dto.report.ReportGridDTO;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.GridRenderer;
import com.datagami.rentaxis.core.service.report.grid.GroupPager;
import com.datagami.rentaxis.core.service.report.grid.GroupTotals;
import com.datagami.rentaxis.core.service.report.grid.JsonGridSink;
import com.datagami.rentaxis.core.service.report.grid.Kind;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;
import com.datagami.rentaxis.core.service.report.grid.ReportWriter;
import com.datagami.rentaxis.core.service.report.grid.RowStyle;
import com.datagami.rentaxis.core.service.report.grid.TotalRule;
import com.datagami.rentaxis.core.service.report.grid.XlsxStyle;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * One run of a receivables or payables summary report, read inside the service's transaction and rendered after it
 * through the shared report grid ({@link ReportWriter}), so the screen, Excel, PDF and CSV print the same figures.
 *
 * <p>A sheet is either flat (one list of rows and the REPORT TOTAL) or grouped (a band per group, its rows and a
 * Sub Total, then the REPORT TOTAL). Every summed column is a MONEY column; the totals are summed here from the rows
 * and handed to the writer as authoritative, so it checks them against its own on every whole group.</p>
 *
 * @param key          the report key (file name, {@code ReportGridDTO.meta.reportKey})
 * @param meta         the title band
 * @param columns      every column, in print order
 * @param hideable     the column keys a viewer may hide (left out of the file too)
 * @param band         the groups' band style; ignored when {@code flat}
 * @param flat         rows without groups
 * @param groups       the groups (a flat sheet has exactly one, unlabelled)
 * @param subtotalKey  the reports-bundle key of a group's Sub Total label
 */
public record ReportSheet(String key, ReportMeta meta, List<ReportColumn> columns, Set<String> hideable, Band band,
                          boolean flat, List<Group> groups, String subtotalKey) {

    public ReportSheet {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(meta, "meta");
        columns = List.copyOf(columns);
        hideable = Set.copyOf(hideable);
        groups = List.copyOf(groups);
        if (flat && groups.size() != 1) {
            throw new IllegalArgumentException("A flat sheet has exactly one group");
        }
    }

    /** A printed row: its cells by column key and its drill-down ids. */
    public record Row(Map<String, Object> cells, Map<String, UUID> refs) {
        public Row {
            cells = cells == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(cells));
            refs = refs == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(refs));
        }
    }

    /**
     * A group: its band label ({@code null} in a flat sheet), its rows and, on a sheet with a BALANCE column, the
     * balance it opens with ({@code null}: no brought-forward row, the running balance starts at zero).
     */
    public record Group(String label, List<Row> rows, BigDecimal opening) {
        public Group {
            rows = List.copyOf(rows);
        }

        public Group(String label, List<Row> rows) {
            this(label, rows, null);
        }
    }

    /** A flat sheet's rows. */
    public static ReportSheet flat(String key, ReportMeta meta, List<ReportColumn> columns, Set<String> hideable,
                                   List<Row> rows) {
        return new ReportSheet(key, meta, columns, hideable, Band.GROUP, true, List.of(new Group(null, rows)), null);
    }

    /** Every row of the report. */
    public long totalRows() {
        return groups.stream().mapToLong(g -> g.rows().size()).sum();
    }

    /** The units a screen page is made of: one per row of a flat sheet, else the groups' row counts. */
    List<Integer> pagerCounts() {
        if (flat) {
            return java.util.Collections.nCopies(groups.get(0).rows().size(), 1);
        }
        return groups.stream().map(g -> g.rows().size()).toList();
    }

    /** Σ of each summed column over {@code rows}. */
    GroupTotals totals(List<Row> rows) {
        Map<String, BigDecimal> sums = new HashMap<>();
        for (ReportColumn c : columns) {
            if (c.totalRule() == TotalRule.SUM && c.kind() == Kind.MONEY) {
                BigDecimal s = BigDecimal.ZERO;
                for (Row r : rows) {
                    Object v = r.cells().get(c.key());
                    if (v instanceof BigDecimal b) {
                        s = s.add(b);
                    }
                }
                sums.put(c.key(), s);
            }
        }
        return new GroupTotals(sums, 0, BigDecimal.ZERO);
    }

    /** A group's totals: its rows' sums and, with a BALANCE column, its closing balance (opening + Σ debit − Σ credit). */
    GroupTotals totals(Group g) {
        GroupTotals sums = totals(g.rows());
        ReportColumn balance = balanceColumn();
        if (balance == null) {
            return sums;
        }
        BigDecimal closing = g.opening() == null ? BigDecimal.ZERO : g.opening();
        for (Row r : g.rows()) {
            closing = closing.add(number(r.cells().get(balance.debitKey()))).subtract(number(r.cells().get(balance.creditKey())));
        }
        return new GroupTotals(sums.sums(), 0, closing);
    }

    /** The REPORT TOTAL: every row's sums, and the groups' closing balances added up. */
    public GroupTotals grandTotals() {
        GroupTotals sums = totals(groups.stream().flatMap(g -> g.rows().stream()).toList());
        if (balanceColumn() == null) {
            return sums;
        }
        BigDecimal closing = BigDecimal.ZERO;
        for (Group g : groups) {
            closing = closing.add(totals(g).closing());
        }
        return new GroupTotals(sums.sums(), 0, closing);
    }

    private ReportColumn balanceColumn() {
        return columns.stream().filter(c -> c.kind() == Kind.BALANCE).findFirst().orElse(null);
    }

    private static BigDecimal number(Object v) {
        return v instanceof BigDecimal b ? b : BigDecimal.ZERO;
    }

    /** The balance a group's page break carries forward: its opening plus the rows before {@code firstRow} (1-based). */
    private BigDecimal carriedForward(Group g, int firstRow) {
        ReportColumn balance = balanceColumn();
        if (balance == null || g.opening() == null) {
            return null;
        }
        BigDecimal b = g.opening();
        for (int i = 0; i < firstRow - 1 && i < g.rows().size(); i++) {
            Row r = g.rows().get(i);
            b = b.add(number(r.cells().get(balance.debitKey()))).subtract(number(r.cells().get(balance.creditKey())));
        }
        return b;
    }

    /** The columns a file prints: the hideable ones the viewer hid are left out entirely. */
    public List<ReportColumn> printed(Collection<String> hidden) {
        if (hidden == null || hidden.isEmpty()) {
            return columns;
        }
        return columns.stream().filter(c -> !(hideable.contains(c.key()) && hidden.contains(c.key()))).toList();
    }

    // ------------------------------------------------------------------ rendering

    /** Writes the sheet ({@code span == null}: all of it) into {@code w}. */
    void feed(ReportWriter w, ReportLabels.Bound labels, List<ReportColumn> cols, GroupPager.PageSpan span) {
        if (span != null) {
            w.markPartial();
        }
        w.begin(meta, cols);
        Set<String> keys = cols.stream().map(ReportColumn::key).collect(Collectors.toSet());
        if (flat) {
            List<Row> rows = groups.get(0).rows();
            int from = span == null ? 0 : span.firstGroup();
            int to = span == null ? rows.size() - 1 : span.lastGroup();
            for (int i = from; i <= to && i < rows.size(); i++) {
                write(w, rows.get(i), keys);
            }
            w.end(grandTotals());
            return;
        }
        int firstGroup = span == null ? 0 : span.firstGroup();
        int lastGroup = span == null ? groups.size() - 1 : span.lastGroup();
        for (int gi = firstGroup; gi <= lastGroup && gi < groups.size(); gi++) {
            Group g = groups.get(gi);
            int first = span != null && gi == span.firstGroup() ? span.firstRow() : 1;
            int last = span != null && gi == span.lastGroup() ? span.lastRow() : g.rows().size();
            if (first > 1) {
                w.continueGroup(1, band, g.label(), carriedForward(g, first));
            } else {
                w.openGroup(1, band, g.label());
                if (g.opening() != null && balanceColumn() != null) {
                    w.opening(g.opening());
                }
            }
            for (int r = first; r <= last && r <= g.rows().size(); r++) {
                write(w, g.rows().get(r - 1), keys);
            }
            if (last < g.rows().size()) {
                break;                                        // the page stops inside this group
            }
            w.closeGroup(labels.get(subtotalKey), totals(g));
        }
        w.end(grandTotals());
    }

    private static void write(ReportWriter w, Row row, Set<String> keys) {
        Map<String, Object> cells = new LinkedHashMap<>(row.cells());
        cells.keySet().retainAll(keys);
        w.row(cells, RowStyle.PLAIN, row.refs());
    }

    /** One screen page ({@code page} 0-based) of at most {@code pageRows} rows. */
    public ReportGridDTO json(ReportLabels labels, int page, int pageRows) {
        List<GroupPager.PageSpan> plan = GroupPager.plan(pagerCounts(), Math.max(1, pageRows));
        int index = Math.max(0, Math.min(page, plan.size() - 1));
        GroupPager.PageSpan span = plan.get(index);
        int units = pagerCounts().size();
        ReportGridDTO.Page p = new ReportGridDTO.Page(index, plan.size(), pageRows, totalRows(), units,
                span.firstGroup(), span.lastGroup(), false, false);
        JsonGridSink sink = new JsonGridSink(p);
        ReportLabels.Bound bound = labels.bind(meta.lang());
        feed(new ReportWriter(sink, bound, Integer.MAX_VALUE), bound, columns, plan.size() == 1 ? null : span);
        return sink.result();
    }

    /** The whole report as a file, the columns the viewer hid left out. */
    public byte[] file(ExportFormat f, ReportLabels labels, int rowCap, Collection<String> hidden) {
        ReportLabels.Bound bound = labels.bind(meta.lang());
        List<ReportColumn> cols = printed(hidden);
        return GridRenderer.render(f, XlsxStyle.PACT, bound, rowCap, w -> feed(w, bound, cols, null));
    }

    /** {@code <key>-<as-of or from-to>.<ext>}, with {@code -ar} before the dot for an Arabic report. */
    public String filename(ExportFormat f) {
        String when = meta.asOf() != null ? meta.asOf().toString()
                : meta.from() + "-" + meta.to();
        String ar = "ar".equals(meta.lang()) ? "-ar" : "";
        return key + "-" + when + ar + "." + f.ext();
    }
}
