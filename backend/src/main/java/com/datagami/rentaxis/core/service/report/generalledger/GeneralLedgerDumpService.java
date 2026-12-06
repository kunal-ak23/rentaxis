package com.datagami.rentaxis.core.service.report.generalledger;

import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.report.grid.ExportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportFormat;
import com.datagami.rentaxis.core.service.report.grid.ReportLabels;
import com.datagami.rentaxis.core.service.report.statement.ReportCsv;
import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries;
import com.datagami.rentaxis.core.util.Search;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.streaming.SXSSFSheet;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * "Export all accounts": every journal line in a date range (and, optionally, on some
 * properties) as one CSV or xlsx, with no row cap. The General Ledger file
 * ({@link GeneralLedgerReportService}) builds its ledgers in memory and so stops at the
 * ledger's 20,000-row ceiling and the file caps (50,000 rows); this one streams.
 *
 * <p><b>Streaming.</b> One account at a time, in the screen's account order
 * ({@link GeneralLedgerReportService#byCode}); each account's lines are read through a
 * forward-only cursor ({@link #FETCH_SIZE} rows a round trip, inside the read-only
 * transaction, which is what makes the PostgreSQL driver use one) and written to a temp
 * file: a CSV line at a time, or an SXSSF workbook that keeps {@link #ROW_WINDOW} rows in
 * memory and the rest in its own temp file. Nothing holds the whole ledger.</p>
 *
 * <p><b>Never a short file.</b> {@link #build} finishes the whole file inside the
 * transaction before the controller sends a byte; the controller then sends it with its
 * Content-Length and deletes it. A failure while building is an ordinary error status,
 * never a 200 with a truncated body.</p>
 *
 * <p><b>Columns</b> are the General Ledger file's, flattened: the account (code, name)
 * that the file prints as a band leads each row, then Doc Date, Doc No, Particular,
 * Debit, Credit, Balance (running per account from its balance brought forward, with
 * Dr/Cr), Unit, Tower, Tenant and Narration. Each account opens with its balance
 * brought forward; an account with an opening balance but no line in the range is listed
 * with that row alone, so the file's closing balances add up to a trial balance.</p>
 *
 * <p><b>Property filter</b>: the P&amp;L drill-down rule ({@code LedgerQueryService}'s
 * {@code effectiveProperty}, finance-ops spec §1): a line belongs to
 * {@code coalesce(line property, account property)}, so a property-level account's lines
 * count for its property even when the line carries none. The screen applies this rule
 * only on a drill-down; otherwise it filters on the line's own property.</p>
 *
 * <p><b>Scope.</b> Finance roles (the controller's {@code @PreAuthorize}); every query is
 * bound to the caller's {@code tenant_id}; a property id from another organisation, or
 * outside a property-scoped caller's assignment, is a 404.</p>
 */
@Service
public class GeneralLedgerDumpService {

    /** Rows per round trip of the cursor. */
    static final int FETCH_SIZE = 2_000;

    /** Rows an SXSSF sheet keeps in memory; the rest are flushed to its temp file. */
    static final int ROW_WINDOW = 200;

    /** Rows per xlsx sheet, header included: Excel's limit is 1,048,576; a longer ledger continues on the next sheet. */
    static final int SHEET_ROWS = 1_000_000;

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("dd-MM-yyyy");

    /** The validated question: the range, the properties (empty = all), the language. */
    public record Plan(UUID tenantId, LocalDate from, LocalDate to, List<UUID> propertyIds, String lang) {
        /** {@code general-ledger-all-<from>-<to>.<ext>}, with {@code -ar} before the dot for an Arabic file. */
        public String filename(ExportFormat f) {
            return "general-ledger-all-" + from + "-" + to + ("ar".equals(lang) ? "-ar" : "") + "." + f.ext();
        }
    }

    private record AccountRef(UUID id, String code, String name, String nameAr) {
    }

    private final NamedParameterJdbcTemplate streaming;
    private final NamedParameterJdbcTemplate jdbc;
    private final TenantLedgerQueries names;
    private final ReportLabels labels;
    private final PropertyScope propertyScope;

    public GeneralLedgerDumpService(DataSource dataSource, NamedParameterJdbcTemplate jdbc, TenantLedgerQueries names,
                                    ReportLabels labels, PropertyScope propertyScope) {
        JdbcTemplate cursor = new JdbcTemplate(dataSource);
        cursor.setFetchSize(FETCH_SIZE);
        this.streaming = new NamedParameterJdbcTemplate(cursor);
        this.jdbc = jdbc;
        this.names = names;
        this.labels = labels;
        this.propertyScope = propertyScope;
    }

    /**
     * Checks the question before a byte is written, so a bad range or a foreign property is
     * an ordinary 400/404 rather than a broken download.
     */
    @Transactional(readOnly = true)
    public Plan plan(LocalDate from, LocalDate to, List<UUID> propertyIds, String lang) {
        UUID t = Search.requireTenant();
        if (from == null || to == null) {
            throw new BusinessRuleViolationException("Give the from and the to date", "ledger.rangeRequired", Map.of());
        }
        if (to.isBefore(from)) {
            throw new BusinessRuleViolationException("'to' must not be before 'from'", "ledger.rangeOrder", Map.of());
        }
        List<UUID> props = propertyIds == null ? List.of()
                : propertyIds.stream().filter(Objects::nonNull).distinct().toList();
        for (UUID id : props) {
            propertyScope.requireCanAccessProperty(id);
            names.property(t, id).orElseThrow(() -> new NotFoundException("Property not found"));
        }
        return new Plan(t, from, to, props, ReportLabels.lang(lang));
    }

    /** A finished export: the temp file (the caller sends and deletes it), its size, and the journal lines in it. */
    public record Built(Path file, long size, long lines) {
    }

    /**
     * Builds the whole file of {@code plan} in a temp file, inside one read-only snapshot.
     * On any failure the temp file is deleted and the error propagates: nothing is sent.
     */
    @Transactional(readOnly = true, timeout = 900, isolation = Isolation.REPEATABLE_READ)
    public Built build(Plan plan, ExportFormat format) throws IOException {
        if (format == ExportFormat.PDF) {
            throw new BusinessRuleViolationException("All accounts export as Excel or CSV", "ledger.dumpFormat", Map.of());
        }
        Path file = Files.createTempFile("gl-dump-", "." + format.ext());
        try {
            long lines;
            try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(file), 64 * 1024)) {
                lines = write(plan, format, out);
            }
            return new Built(file, Files.size(file), lines);
        } catch (IOException | RuntimeException | Error e) {
            Files.deleteIfExists(file);
            throw e;
        }
    }

    /** Writes the whole ledger of {@code plan} to {@code out}; returns the journal lines written. */
    long write(Plan plan, ExportFormat format, OutputStream out) throws IOException {
        if (!Objects.equals(plan.tenantId(), Search.requireTenant())) {
            throw new NotFoundException("Property not found");
        }
        ReportLabels.Bound l = labels.bind(plan.lang());
        List<String> head = List.of(l.get("generalLedger.accountCode"), l.get("generalLedger.accountName"),
                l.get("col.docDate"), l.get("col.docNo"), l.get("col.particular"), l.get("col.debit"),
                l.get("col.credit"), l.get("col.balance"), l.get("report.drCr"), l.get("col.unit"),
                l.get("col.tower"), l.get("col.tenant"), l.get("col.narration"));
        return switch (format) {
            case CSV -> writeCsv(plan, l, head, out);
            case XLSX -> writeXlsx(plan, l, head, out);
            case PDF -> throw new BusinessRuleViolationException("All accounts export as Excel or CSV",
                    "ledger.dumpFormat", Map.of());
        };
    }

    // ------------------------------------------------------------------ the rows

    /** One printed line: a journal line, or (no date) an account's balance brought forward. */
    private record Line(String code, String name, LocalDate date, String docNo, String particular, BigDecimal debit,
                        BigDecimal credit, BigDecimal balance, String unit, String tower, String tenant,
                        String narration) {
    }

    @FunctionalInterface
    private interface LineSink {
        void accept(Line line) throws IOException;
    }

    /** Feeds every line of the plan to {@code sink}, account by account; returns the journal lines fed. */
    private long feed(Plan plan, ReportLabels.Bound l, LineSink sink) throws IOException {
        boolean ar = "ar".equals(plan.lang());
        List<AccountRef> accounts = accountsToList(plan);
        Map<UUID, BigDecimal> openings = openings(plan);
        long written = 0;
        for (AccountRef a : accounts) {
            String name = ar && a.nameAr() != null && !a.nameAr().isBlank() ? a.nameAr() : a.name();
            BigDecimal opening = openings.getOrDefault(a.id(), BigDecimal.ZERO);
            sink.accept(new Line(a.code(), name, null, null, l.get("report.broughtForward"), null, null, opening,
                    null, null, null, null));
            BigDecimal[] running = {opening};
            long[] count = {0};
            try {
                streaming.query(LINES_SQL, params(plan).addValue("account", a.id()), (ResultSet rs) -> {
                BigDecimal dr = nz(rs.getBigDecimal("debit"));
                BigDecimal cr = nz(rs.getBigDecimal("credit"));
                running[0] = running[0].add(dr).subtract(cr);
                String lineNarration = rs.getString("line_narration");
                try {
                    sink.accept(new Line(a.code(), name, rs.getObject("entry_date", LocalDate.class),
                            rs.getString("entry_number"), rs.getString("particular"), dr, cr, running[0],
                            rs.getString("unit_number"), pick(ar, rs, "property"), pick(ar, rs, "renter"),
                            lineNarration != null ? lineNarration : rs.getString("entry_narration")));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                count[0]++;
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();   // the temp file could not be written
            }
            written += count[0];
        }
        return written;
    }

    /**
     * Every account with a line in the range, or a non-zero balance brought forward, on the
     * properties, in the screen's order. {@code a.tenant_id = :t} / {@code l.tenant_id = :t}
     * are the tenant guards of this query, as in {@link #LINES_SQL}.
     */
    private List<AccountRef> accountsToList(Plan plan) {
        List<AccountRef> out = jdbc.query("""
                select a.id, a.code, a.name, a.name_ar
                from accounts a
                where a.tenant_id = :t
                  and (exists (select 1 from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                               where l.tenant_id = :t and l.account_id = a.id
                                 and e.entry_date between :from and :to
                                 and (:allProperties or coalesce(l.property_id, a.property_id) in (:props)))
                       or (select coalesce(sum(l.debit), 0) - coalesce(sum(l.credit), 0)
                           from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                           where l.tenant_id = :t and l.account_id = a.id and e.entry_date < :from
                             and (:allProperties or coalesce(l.property_id, a.property_id) in (:props))) <> 0)
                """, params(plan), (rs, n) -> new AccountRef(rs.getObject("id", UUID.class), rs.getString("code"),
                rs.getString("name"), rs.getString("name_ar")));
        return out.stream()
                .sorted(Comparator.comparing(AccountRef::code, GeneralLedgerReportService::byCode)
                        .thenComparing(a -> a.id().toString()))
                .toList();
    }

    /** Each account's balance before {@code from} (debit-positive) on the same properties. */
    private Map<UUID, BigDecimal> openings(Plan plan) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        jdbc.query("""
                select l.account_id, coalesce(sum(l.debit), 0) - coalesce(sum(l.credit), 0) as balance
                from journal_lines l join journal_entries e on e.id = l.journal_entry_id
                     join accounts a on a.id = l.account_id
                where l.tenant_id = :t and e.entry_date < :from
                  and (:allProperties or coalesce(l.property_id, a.property_id) in (:props))
                group by l.account_id
                """, params(plan), rs -> {
            out.put(rs.getObject("account_id", UUID.class), nz(rs.getBigDecimal("balance")));
        });
        return out;
    }

    /**
     * One account's lines in the screen's order. The Particular is the counter-account the
     * posting paired the line with, else every other account on the entry (as
     * {@code LedgerQueryService} prints it).
     */
    private static final String LINES_SQL = """
            select e.entry_date, e.entry_number, e.narration as entry_narration, l.narration as line_narration,
                   l.debit, l.credit,
                   coalesce(ca.name, (select string_agg(distinct oa.name, ' / ' order by oa.name)
                                      from journal_lines o join accounts oa on oa.id = o.account_id
                                      where o.journal_entry_id = l.journal_entry_id and o.tenant_id = l.tenant_id
                                        and o.account_id <> l.account_id), '') as particular,
                   u.unit_number, p.name_en as property_en, p.name_ar as property_ar,
                   r.name_en as renter_en, r.name_ar as renter_ar
            from journal_lines l
            join journal_entries e on e.id = l.journal_entry_id
            join accounts la on la.id = l.account_id
            left join accounts ca on ca.id = l.contra_account_id
            left join units u on u.id = l.unit_id
            left join properties p on p.id = l.property_id
            left join renters r on r.id = l.renter_id
            where l.tenant_id = :t and l.account_id = :account
              and e.entry_date between :from and :to
              and (:allProperties or coalesce(l.property_id, la.property_id) in (:props))
            order by e.entry_date, e.created_at, e.entry_number, l.line_no
            """;

    private static MapSqlParameterSource params(Plan plan) {
        return new MapSqlParameterSource("t", plan.tenantId()).addValue("from", plan.from()).addValue("to", plan.to())
                .addValue("allProperties", plan.propertyIds().isEmpty())
                .addValue("props", Search.scopeIds(plan.propertyIds()));
    }

    // ------------------------------------------------------------------ CSV

    private long writeCsv(Plan plan, ReportLabels.Bound l, List<String> head, OutputStream out) throws IOException {
        out.write(ReportCsv.encode(List.of(text(head)), true));
        long n = feed(plan, l, line -> {
            List<String> cells = new ArrayList<>(13);
            cells.add(line.code());
            cells.add(line.name());
            cells.add(line.date() == null ? "" : DAY.format(line.date()));
            cells.add(line.docNo());
            cells.add(line.particular());
            cells.add(money(line.debit()));
            cells.add(money(line.credit()));
            cells.add(line.balance() == null ? "" : line.balance().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            cells.add(line.balance() == null ? "" : line.balance().signum() < 0 ? "Cr" : "Dr");
            cells.add(line.unit());
            cells.add(line.tower());
            cells.add(line.tenant());
            cells.add(line.narration());
            out.write(ReportCsv.encode(List.of(text(cells)), false));
        });
        out.flush();
        return n;
    }

    private static List<String> text(List<String> cells) {
        List<String> out = new ArrayList<>(cells.size());
        for (String c : cells) out.add(c == null ? "" : ReportFormat.cellText(c));
        return out;
    }

    // ------------------------------------------------------------------ xlsx

    private long writeXlsx(Plan plan, ReportLabels.Bound l, List<String> head, OutputStream out) throws IOException {
        try (SXSSFWorkbook wb = new SXSSFWorkbook(null, ROW_WINDOW, true)) {
            Font bold = wb.createFont();
            bold.setBold(true);
            CellStyle headStyle = wb.createCellStyle();
            headStyle.setFont(bold);
            CellStyle dateStyle = wb.createCellStyle();
            dateStyle.setDataFormat(wb.createDataFormat().getFormat("dd-mm-yyyy"));
            CellStyle moneyStyle = wb.createCellStyle();
            moneyStyle.setDataFormat(wb.createDataFormat().getFormat("#,##0.00"));
            String sheetName = l.get("generalLedger.allAccounts").replaceAll("[\\\\/?*\\[\\]:]", " ");
            int[] sheetNo = {0};
            int[] rowNo = {0};
            SXSSFSheet[] sheet = {null};
            Runnable newSheet = () -> {
                sheetNo[0]++;
                String name = sheetNo[0] == 1 ? sheetName : sheetName + " (" + sheetNo[0] + ")";
                sheet[0] = wb.createSheet(name.length() > 31 ? name.substring(0, 31) : name);
                if ("ar".equals(plan.lang())) sheet[0].setRightToLeft(true);
                Row h = sheet[0].createRow(0);
                for (int i = 0; i < head.size(); i++) {
                    Cell c = h.createCell(i);
                    c.setCellValue(head.get(i));
                    c.setCellStyle(headStyle);
                }
                sheet[0].createFreezePane(0, 1);
                rowNo[0] = 1;
            };
            newSheet.run();
            long n = feed(plan, l, line -> {
                if (rowNo[0] >= SHEET_ROWS) newSheet.run();
                Row r = sheet[0].createRow(rowNo[0]++);
                text(r, 0, line.code());
                text(r, 1, line.name());
                if (line.date() != null) {
                    Cell c = r.createCell(2);
                    c.setCellValue(line.date());
                    c.setCellStyle(dateStyle);
                }
                text(r, 3, line.docNo());
                text(r, 4, line.particular());
                number(r, 5, line.debit(), moneyStyle);
                number(r, 6, line.credit(), moneyStyle);
                if (line.balance() != null) {
                    Cell c = r.createCell(7);
                    c.setCellValue(line.balance().doubleValue());
                    c.setCellStyle(moneyStyle);
                    text(r, 8, line.balance().signum() < 0 ? "Cr" : "Dr");
                }
                text(r, 9, line.unit());
                text(r, 10, line.tower());
                text(r, 11, line.tenant());
                text(r, 12, line.narration());
            });
            wb.write(out);
            out.flush();
            return n;
        }
    }

    private static void text(Row r, int col, String v) {
        if (v == null || v.isEmpty()) return;
        r.createCell(col).setCellValue(ReportFormat.cellText(v));
    }

    private static void number(Row r, int col, BigDecimal v, CellStyle style) {
        if (v == null || v.signum() == 0) return;
        Cell c = r.createCell(col);
        c.setCellValue(v.doubleValue());
        c.setCellStyle(style);
    }

    // ------------------------------------------------------------------

    private static String pick(boolean ar, ResultSet rs, String prefix) throws SQLException {
        String en = rs.getString(prefix + "_en");
        String arName = rs.getString(prefix + "_ar");
        return ar && arName != null && !arName.isBlank() ? arName : en;
    }

    private static String money(BigDecimal v) {
        return v == null || v.signum() == 0 ? "" : v.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString();
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
