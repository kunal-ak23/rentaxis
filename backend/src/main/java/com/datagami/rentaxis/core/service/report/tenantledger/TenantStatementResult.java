package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.core.service.report.grid.GroupPager;
import com.datagami.rentaxis.core.service.report.grid.GroupTotals;
import com.datagami.rentaxis.core.service.report.grid.ReportMeta;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * One run of the Tenant Ledger's "by tenant" layout ({@link TenantStatementQueries}), read inside the service's
 * transaction and rendered after it by {@link TenantStatementGrid}. {@code tenants} carries every group with its SQL
 * figures, {@code lines} only this page's rows (or every row for an export); {@code span} is {@code null} for an
 * export.
 */
public record TenantStatementResult(ReportMeta meta, List<Tenant> tenants, List<Line> lines, GroupPager.PageSpan span,
                                    int page, int pageCount, int pageRows, long totalRows) {

    public TenantStatementResult {
        Objects.requireNonNull(meta, "meta");
        tenants = tenants == null ? List.of() : List.copyOf(tenants);
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    /**
     * One tenant: {@code ordinal} is its 0-based place among the report's groups. The posted section is
     * {@code opening} plus {@code debit}/{@code credit} over {@code postedCount} rows; the PDC section is
     * {@code pdcDebit}/{@code pdcCredit} over {@code pdcCount} rows.
     */
    public record Tenant(int ordinal, UUID renterId, String label, BigDecimal opening, BigDecimal debit,
                         BigDecimal credit, int postedCount, BigDecimal pdcDebit, BigDecimal pdcCredit, int pdcCount) {

        public int rowCount() {
            return postedCount + pdcCount;
        }

        public GroupTotals postedTotals() {
            return GroupTotals.debitCredit(opening, debit, credit);
        }

        public GroupTotals pdcTotals() {
            return GroupTotals.debitCredit(BigDecimal.ZERO, pdcDebit, pdcCredit);
        }

        /** Both sections: the closing is the posted balance plus the uncleared cheques, the General Ledger's balance. */
        public GroupTotals totals() {
            return postedTotals().plus(pdcTotals());
        }
    }

    /** One printed row; a zero debit or credit is {@code null} (a blank cell). */
    public record Line(UUID renterId, int rn, boolean pending, BigDecimal movement, UUID entryId, String entryNumber,
                       LocalDate entryDate, String particular, BigDecimal debit, BigDecimal credit, String unit,
                       String chqNo, LocalDate chequeDate, String payeeBank, LocalDate clearedDate, String postedBy,
                       UUID leaseId, UUID chequeId) {}

    /** Σ of every tenant's totals: the REPORT TOTAL. */
    public GroupTotals reportTotals() {
        return tenants.stream().map(Tenant::totals)
                .reduce(GroupTotals.debitCredit(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO), GroupTotals::plus);
    }
}
