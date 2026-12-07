package com.datagami.rentaxis.core.service.bank;

import com.datagami.rentaxis.api.dto.bank.BankRecDTOs;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;

/**
 * "Bank GL balance vs statement balance" (client gap note 5 Dec 2026, General Ledger):
 * the last step of his flow, live as of a day, without starting a reconciliation.
 *
 * <pre>
 * difference  = statement balance at asOf − GL balance at asOf
 * explained   = Σ unmatched statement lines − Σ unmatched book items
 * unexplained = difference − explained
 * </pre>
 *
 * <p>Matched means a CONFIRMED match that pairs the item inside the day: a book item
 * whose match has a statement line dated on or before {@code asOf} (or a contra pair
 * all dated by then); a statement line whose match's book items are all dated by
 * then. SUGGESTED is not matched. Book items count from the reconciliation's start
 * (the bank account's start date, else its first reconciliation's, else the first
 * statement line), as the reconciliation statement counts them; the opening items
 * stand for what was outstanding before it.</p>
 *
 * <p>Read-only, native SQL with an explicit {@code tenant_id} on every statement.</p>
 */
@Service
public class BankGlSummaryService {

    private final BankAccountLedgerService ledgers;
    private final BankMatchService matches;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public BankGlSummaryService(BankAccountLedgerService ledgers, BankMatchService matches,
                                NamedParameterJdbcTemplate jdbc, Clock clock) {
        this.ledgers = ledgers;
        this.matches = matches;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    private record Line(UUID id, LocalDate date, String description, String reference, String chequeNo, BigDecimal amount) { }

    private record Item(UUID id, LocalDate date, String entryNumber, String narration, String chequeNo, BigDecimal amount) { }

    @Transactional(readOnly = true)
    public BankRecDTOs.GlSummary summary(UUID bankAccountId, LocalDate asOfIn) {
        UUID t = BankAccountLedgerService.requireTenant();
        ledgers.requireBankAccount(bankAccountId);
        Set<UUID> leaves = ledgers.leafSet(bankAccountId);
        MapSqlParameterSource p = new MapSqlParameterSource("t", t).addValue("b", bankAccountId)
                .addValue("leaves", leaves.isEmpty() ? Set.of(new UUID(0, 0)) : leaves);

        LocalDate asOf = asOfIn != null ? asOfIn : jdbc.queryForList(
                "select max(txn_date) from bank_statement_lines where tenant_id = :t and bank_account_id = :b", p, LocalDate.class)
                .stream().filter(Objects::nonNull).findFirst().orElse(LocalDate.now(clock));
        p.addValue("asOf", asOf);
        LocalDate from = jdbc.queryForList("""
                select coalesce(b.rec_start_date,
                                (select min(r.period_from) from bank_reconciliations r
                                  where r.tenant_id = b.tenant_id and r.bank_account_id = b.id),
                                (select min(l.txn_date) from bank_statement_lines l
                                  where l.tenant_id = b.tenant_id and l.bank_account_id = b.id))
                from bank_accounts b where b.tenant_id = :t and b.id = :b""", p, LocalDate.class)
                .stream().filter(Objects::nonNull).findFirst().orElse(asOf);
        p.addValue("from", from);

        BigDecimal statement = jdbc.queryForList("""
                select running_balance from bank_statement_lines where tenant_id = :t and bank_account_id = :b and txn_date <= :asOf
                order by txn_date desc, seq desc limit 1""", p, BigDecimal.class).stream().findFirst().orElse(null);
        BigDecimal gl = jdbc.queryForObject("""
                select coalesce(sum(jl.debit - jl.credit), 0) from journal_lines jl
                join journal_entries je on je.id = jl.journal_entry_id and je.tenant_id = jl.tenant_id
                where jl.tenant_id = :t and jl.account_id in (:leaves) and je.entry_date <= :asOf""", p, BigDecimal.class);
        if (leaves.isEmpty()) gl = BigDecimal.ZERO;

        // Confirmed matches: their statement lines' dates and their book items' dates.
        Map<UUID, List<LocalDate>> matchLineDates = new HashMap<>();
        Map<UUID, List<LocalDate>> matchBookDates = new HashMap<>();
        Map<UUID, UUID> lineMatch = new HashMap<>();
        Map<UUID, UUID> journalMatch = new HashMap<>();
        Map<UUID, UUID> openingMatch = new HashMap<>();
        jdbc.query("""
                select m.id as match_id, l.id as line_id, l.txn_date from bank_matches m
                join bank_match_statement_lines ml on ml.match_id = m.id and not ml.released and ml.tenant_id = m.tenant_id
                join bank_statement_lines l on l.id = ml.statement_line_id
                where m.tenant_id = :t and m.bank_account_id = :b and m.status = 'CONFIRMED'""", p, rs -> {
            UUID m = rs.getObject("match_id", UUID.class);
            matchLineDates.computeIfAbsent(m, k -> new ArrayList<>()).add(rs.getObject("txn_date", LocalDate.class));
            lineMatch.put(rs.getObject("line_id", UUID.class), m);
        });
        jdbc.query("""
                select m.id as match_id, i.journal_line_id, i.opening_item_id, coalesce(je.entry_date, o.item_date) as d
                from bank_matches m
                join bank_match_book_items i on i.match_id = m.id and not i.released and i.tenant_id = m.tenant_id
                left join journal_lines jl on jl.id = i.journal_line_id
                left join journal_entries je on je.id = jl.journal_entry_id
                left join bank_rec_opening_items o on o.id = i.opening_item_id
                where m.tenant_id = :t and m.bank_account_id = :b and m.status = 'CONFIRMED'""", p, rs -> {
            UUID m = rs.getObject("match_id", UUID.class);
            UUID j = rs.getObject("journal_line_id", UUID.class);
            UUID o = rs.getObject("opening_item_id", UUID.class);
            // An opening item stands for the day before the start: always "by then".
            matchBookDates.computeIfAbsent(m, k -> new ArrayList<>()).add(j != null ? rs.getObject("d", LocalDate.class) : LocalDate.MIN);
            if (j != null) journalMatch.put(j, m);
            else if (o != null) openingMatch.put(o, m);
        });

        // ---- statement lines from the start to the day
        List<Line> lines = jdbc.query("""
                select id, txn_date, description, reference, cheque_no, amount from bank_statement_lines
                where tenant_id = :t and bank_account_id = :b and txn_date between :from and :asOf
                order by txn_date, seq""", p,
                (rs, i) -> new Line(rs.getObject("id", UUID.class), rs.getObject("txn_date", LocalDate.class),
                        rs.getString("description"), rs.getString("reference"), rs.getString("cheque_no"), rs.getBigDecimal("amount")));
        List<BankRecDTOs.RecItem> unmatchedLines = new ArrayList<>();
        for (Line l : lines) {
            UUID m = lineMatch.get(l.id());
            boolean matched = m != null && matchBookDates.getOrDefault(m, List.of()).stream().noneMatch(d -> d.isAfter(asOf));
            if (!matched) {
                unmatchedLines.add(new BankRecDTOs.RecItem("STATEMENT", l.id(), l.date(), l.reference(), l.description(),
                        l.chequeNo(), l.amount(), false));
            }
        }

        // ---- book items from the start to the day (and those confirmed off the statement before it)
        List<BankRecDTOs.RecItem> unmatchedBook = new ArrayList<>();
        if (!leaves.isEmpty()) {
            List<Item> items = jdbc.query("""
                    select jl.id, je.entry_date, je.entry_number, coalesce(jl.narration, je.narration) as narration,
                           (jl.debit - jl.credit) as amount,
                           case je.source_type
                             when 'CHEQUE' then (select c.cheque_number from cheques c where c.id = je.source_id and c.tenant_id = je.tenant_id)
                             when 'ISSUED_CHEQUE' then (select ic.cheque_number from issued_cheques ic where ic.id = je.source_id and ic.tenant_id = je.tenant_id)
                             when 'VOUCHER' then (select v.cheque_number from vouchers v where v.id = je.source_id and v.tenant_id = je.tenant_id)
                           end as cheque_no
                    from journal_lines jl
                    join journal_entries je on je.id = jl.journal_entry_id and je.tenant_id = jl.tenant_id
                    where jl.tenant_id = :t and jl.account_id in (:leaves) and je.doc_type <> 'OB'
                      and (je.entry_date between :from and :asOf
                           or (je.entry_date < :from and exists (select 1 from bank_off_statement_items o
                                   where o.tenant_id = je.tenant_id and o.bank_account_id = :b and o.journal_entry_id = je.id)))
                    order by je.entry_date, je.entry_number, jl.line_no""", p,
                    (rs, i) -> new Item(rs.getObject("id", UUID.class), rs.getObject("entry_date", LocalDate.class),
                            rs.getString("entry_number"), rs.getString("narration"), rs.getString("cheque_no"),
                            rs.getBigDecimal("amount")));
            for (Item i : items) {
                if (!matchedBook(journalMatch.get(i.id()), matchLineDates, matchBookDates, asOf)) {
                    unmatchedBook.add(new BankRecDTOs.RecItem("JOURNAL", i.id(), i.date(), i.entryNumber(), i.narration(),
                            i.chequeNo(), i.amount(), false));
                }
            }
        }
        for (BankRecDTOs.OpeningItem o : matches.openingItems(t, bankAccountId)) {
            if (!matchedBook(openingMatch.get(o.id()), matchLineDates, matchBookDates, asOf)) {
                unmatchedBook.add(new BankRecDTOs.RecItem("OPENING", o.id(), o.itemDate(),
                        o.reference() == null ? "" : o.reference(), o.description(), o.chequeNo(), o.amount(), false));
            }
        }

        BigDecimal linesTotal = total(unmatchedLines);
        BigDecimal bookTotal = total(unmatchedBook);
        BigDecimal difference = statement == null ? null : statement.subtract(gl);
        BigDecimal unexplained = difference == null ? null : difference.subtract(linesTotal.subtract(bookTotal));
        return new BankRecDTOs.GlSummary(bankAccountId, asOf, from, statement, gl, difference, unmatchedLines,
                linesTotal, unmatchedBook, bookTotal, unexplained);
    }

    /** A book item is matched by the day when its confirmed match has a line by then, or is a contra pair all dated by then. */
    private static boolean matchedBook(UUID m, Map<UUID, List<LocalDate>> lineDates, Map<UUID, List<LocalDate>> bookDates,
                                       LocalDate asOf) {
        if (m == null) return false;
        List<LocalDate> ls = lineDates.getOrDefault(m, List.of());
        if (!ls.isEmpty()) return ls.stream().anyMatch(d -> !d.isAfter(asOf));
        return bookDates.getOrDefault(m, List.of()).stream().noneMatch(d -> d.isAfter(asOf));
    }

    private static BigDecimal total(List<BankRecDTOs.RecItem> items) {
        return items.stream().map(BankRecDTOs.RecItem::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }
}
