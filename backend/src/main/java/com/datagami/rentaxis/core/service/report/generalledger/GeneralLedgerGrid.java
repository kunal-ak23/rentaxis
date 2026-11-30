package com.datagami.rentaxis.core.service.report.generalledger;

import com.datagami.rentaxis.api.dto.ledger.AccountLedgerDTO;
import com.datagami.rentaxis.api.dto.ledger.LedgerRowDTO;
import com.datagami.rentaxis.core.service.report.generalledger.GeneralLedgerReportService.Result;
import com.datagami.rentaxis.core.service.report.grid.Band;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.GridRenderer;
import com.datagami.rentaxis.core.service.report.grid.GroupTotals;
import com.datagami.rentaxis.core.service.report.grid.ReportColumn;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.grid.ReportWriter;
import com.datagami.rentaxis.core.service.report.grid.RowStyle;
import com.datagami.rentaxis.core.service.report.grid.XlsxStyle;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Renders a {@link Result} in the General Ledger screen's layout (PACT): an ACCOUNT band per account, its balance
 * brought forward, its rows with a running balance, a Sub Total, then the REPORT TOTAL. The columns the viewer hid on
 * screen are left out of the file entirely, as the Tenant Ledger does ({@code TenantStatementGrid}).
 */
public final class GeneralLedgerGrid {

    public static final String KEY = "general-ledger";

    /** The screen's columns, in its order. */
    public static final List<ReportColumn> COLUMNS = List.of(
            ReportColumn.date("docDate", "col.docDate", 12, "dd-MM-yyyy"),
            ReportColumn.idText("docNo", "col.docNo", 14, "journal"),
            ReportColumn.text("particular", "col.particular", 36),
            ReportColumn.money("debit", "col.debit", 14),
            ReportColumn.money("credit", "col.credit", 14),
            ReportColumn.balance("balance", "col.balance", 16, "debit", "credit"),
            ReportColumn.idText("unit", "col.unit", 12),
            ReportColumn.text("tower", "col.tower", 22),
            ReportColumn.text("tenant", "col.tenant", 24),
            ReportColumn.text("narration", "col.narration", 36));

    /** The column keys a viewer may hide: every column but the date and the two figures the totals are made of. */
    public static final Set<String> HIDEABLE = Set.of("docNo", "particular", "balance", "unit", "tower", "tenant",
            "narration");

    private GeneralLedgerGrid() {
    }

    /** The columns a file prints; unknown or non-hideable keys are ignored. */
    static List<ReportColumn> columns(Collection<String> hidden) {
        if (hidden == null || hidden.isEmpty()) {
            return COLUMNS;
        }
        return COLUMNS.stream().filter(c -> !(HIDEABLE.contains(c.key()) && hidden.contains(c.key()))).toList();
    }

    static void feed(Result r, ReportWriter w, ReportLabels.Bound labels, List<ReportColumn> columns) {
        w.begin(r.meta(), columns);
        // Without the Balance column there is no brought-forward row (the writer has no balance to start).
        boolean balance = columns.stream().anyMatch(c -> "balance".equals(c.key()));
        Set<String> keys = columns.stream().map(ReportColumn::key).collect(Collectors.toSet());
        boolean ar = "ar".equals(r.meta().lang());
        GroupTotals report = GroupTotals.debitCredit(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        for (AccountLedgerDTO l : r.ledgers()) {
            String name = ar && l.accountNameAr() != null && !l.accountNameAr().isBlank() ? l.accountNameAr() : l.accountName();
            w.openGroup(1, Band.ACCOUNT, labels.get("generalLedger.accountBand", l.accountCode(), name));
            if (balance) {
                w.opening(l.openingBalance());
            }
            BigDecimal dr = BigDecimal.ZERO;
            BigDecimal cr = BigDecimal.ZERO;
            for (LedgerRowDTO row : l.rows()) {
                dr = dr.add(nz(row.debit()));
                cr = cr.add(nz(row.credit()));
                w.row(cells(row, r, keys), RowStyle.PLAIN, refs(row));
            }
            GroupTotals totals = GroupTotals.debitCredit(l.openingBalance(), dr, cr);
            w.closeGroup(labels.get("report.subTotal"), totals);
            report = report.plus(totals);
        }
        w.end(report);
    }

    /** The file's bytes, with the columns the viewer hid on screen left out. */
    public static byte[] file(Result r, ExportFormat f, ReportLabels labels, int rowCap, Collection<String> hidden) {
        ReportLabels.Bound bound = labels.bind(r.meta().lang());
        List<ReportColumn> cols = columns(hidden);
        return GridRenderer.render(f, XlsxStyle.TENANT_LEDGER, bound, rowCap, w -> feed(r, w, bound, cols));
    }

    /** {@code general-ledger-<from>-<to>.<ext>}, with {@code -ar} before the dot for an Arabic report. */
    public static String filename(Result r, ExportFormat f) {
        String ar = "ar".equals(r.meta().lang()) ? "-ar" : "";
        return KEY + "-" + r.meta().from() + "-" + r.meta().to() + ar + "." + f.ext();
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> cells(LedgerRowDTO row, Result r, Set<String> keys) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("docDate", row.entryDate());
        c.put("docNo", row.entryNumber());
        c.put("particular", row.particular());
        c.put("debit", blankZero(row.debit()));
        c.put("credit", blankZero(row.credit()));
        c.put("unit", row.unitId() == null ? null : r.units().get(row.unitId()));
        c.put("tower", row.propertyId() == null ? null : r.properties().get(row.propertyId()));
        c.put("tenant", row.renterId() == null ? null : r.renters().get(row.renterId()));
        c.put("narration", row.narration());
        c.keySet().retainAll(keys);
        return c;
    }

    private static Map<String, UUID> refs(LedgerRowDTO row) {
        Map<String, UUID> refs = new LinkedHashMap<>();
        refs.put("entryId", row.entryId());
        refs.put("leaseId", row.leaseId());
        refs.put("chequeId", row.chequeId());
        refs.values().removeIf(Objects::isNull);
        return refs;
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal blankZero(BigDecimal v) {
        return v == null || v.signum() == 0 ? null : v;
    }
}
