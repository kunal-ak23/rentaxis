package com.datagami.rentaxis.core.service.bank;

import com.datagami.rentaxis.api.dto.bank.BankRecDTOs;
import com.datagami.rentaxis.api.exception.NotFoundException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

/**
 * Bank reconciliation, statement first (client meeting 14 Dec 2026). The user
 * imports the statement; {@link BankMatchService#proposals} pairs its credit
 * lines with the DEPOSITED cheques they clear; this service serves the review
 * screen and acts on it:
 * <ul>
 *   <li>Approve: each approved row is the existing clear-cheques action
 *       ({@link BankLineActionService#clearCheques}), so the cheque is cleared on the
 *       statement line's date through {@code ChequeService.clearBatch} and
 *       {@code PostingService}, exactly as a manual clear, and the line is tied to its
 *       CRT by a CREATED match. One transaction: a refusal on any row clears none.</li>
 *   <li>Reject: the line is kept off the review screen (changeset 224) and is matched
 *       by hand as before. Restore puts it back.</li>
 * </ul>
 * The book-first flow (deposit, clear by hand, then match) is untouched.
 */
@Service
public class BankClearReviewService {

    private final BankAccountLedgerService ledgers;
    private final BankMatchService matches;
    private final BankLineActionService actions;
    private final BankStatementImportService imports;
    private final NamedParameterJdbcTemplate jdbc;

    private static final java.time.format.DateTimeFormatter DMY = java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy");

    public BankClearReviewService(BankAccountLedgerService ledgers, BankMatchService matches,
                                  BankLineActionService actions, BankStatementImportService imports,
                                  NamedParameterJdbcTemplate jdbc) {
        this.ledgers = ledgers;
        this.matches = matches;
        this.actions = actions;
        this.imports = imports;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public BankRecDTOs.ClearReview review(UUID bankAccountId, LocalDate from, LocalDate to) {
        UUID t = BankAccountLedgerService.requireTenant();
        ledgers.requireBankAccount(bankAccountId);
        Optional<BankRecDTOs.Profile> profile = imports.profile(bankAccountId);
        boolean mapped = profile.map(p -> p.columns() != null && p.columns().containsKey("chequeNo")).orElse(false);
        List<BankRecDTOs.ClearReviewRow> rows = matches.proposals(bankAccountId, from, to).stream().map(BankClearReviewService::row).toList();
        List<BankRecDTOs.StatementLine> rejected = jdbc.query("""
                select l.id, l.seq, l.txn_date, l.value_date, l.description, l.reference, l.cheque_no, l.amount,
                       l.running_balance, l.drawee_account_no
                from bank_clear_rejections x
                join bank_statement_lines l on l.id = x.statement_line_id and l.tenant_id = x.tenant_id
                where x.tenant_id = :t and x.bank_account_id = :b
                  and not exists (select 1 from bank_match_statement_lines ml
                                  where ml.tenant_id = l.tenant_id and ml.statement_line_id = l.id and not ml.released)
                  and (cast(:from as date) is null or l.txn_date >= :from)
                  and (cast(:to as date) is null or l.txn_date <= :to)
                order by l.txn_date, l.seq""",
                new MapSqlParameterSource("t", t).addValue("b", bankAccountId).addValue("from", from).addValue("to", to),
                (rs, i) -> new BankRecDTOs.StatementLine(rs.getObject("id", UUID.class), rs.getLong("seq"),
                        rs.getObject("txn_date", LocalDate.class), rs.getObject("value_date", LocalDate.class),
                        rs.getString("description"), rs.getString("reference"), rs.getString("cheque_no"),
                        rs.getBigDecimal("amount"), rs.getBigDecimal("running_balance"), null, null,
                        rs.getString("drawee_account_no")));
        return new BankRecDTOs.ClearReview(bankAccountId, profile.isPresent(), mapped, BankMatchService.CLEARING_WINDOW_DAYS,
                rows, rejected);
    }

    private static BankRecDTOs.ClearReviewRow row(BankMatchService.Proposal p) {
        BankMatchService.SLine l = p.line();
        String text = BankMatchService.narration(l);
        List<BankRecDTOs.ClearReviewCheque> cs = p.candidates().stream().map(c -> {
            DraweeAccount.Verdict v = DraweeAccount.compare(l.drawee(), c.drawee());
            return new BankRecDTOs.ClearReviewCheque(c.id(), c.chequeNo(), c.amount(), c.chequeDate(), c.depositedAt(),
                    c.earliest().plusDays(BankMatchService.CLEARING_WINDOW_DAYS), c.payer(), c.unit(), c.property(), c.bank(),
                    c.routing(), c.drawee(), v == DraweeAccount.Verdict.UNKNOWN ? null : v.name(),
                    c.routing() != null && BankMatchService.contains(text, c.routing()),
                    c.bank() != null && BankMatchService.contains(text, c.bank().trim().replaceAll("\\s+", " ")),
                    c.inWindow(l.date()));
        }).toList();
        return new BankRecDTOs.ClearReviewRow(new BankRecDTOs.StatementLine(l.id(), l.seq(), l.txn(), l.value(),
                l.description(), l.reference(), l.chequeNo(), l.amount(), l.balance(), l.matchId(), l.matchStatus(), l.drawee()),
                p.method(), p.confidence(), p.reasons(), cs, p.picked().stream().map(BankMatchService.Deposited::id).toList());
    }

    /**
     * Clear the approved rows, against the proposals worked out now over every
     * unmatched line of the account (PR #546 review I-1): a row that names its
     * cheques is approved with exactly those; an AMBIGUOUS row with the one cheque
     * the user chose among its candidates, except an ambiguous deposit-day group,
     * which is matched by hand. A cheque is approved for one line only.
     */
    @Transactional
    public BankRecDTOs.ClearSuggestedResult approve(UUID bankAccountId, BankRecDTOs.ApproveClearingsInput in) {
        BankAccountLedgerService.requireTenant();
        ledgers.requireBankAccount(bankAccountId);
        List<BankRecDTOs.ApproveClearing> items = in == null || in.items() == null ? List.of() : in.items();
        if (items.isEmpty()) throw BankRecRefusal.refuse("selectProposals", "Select the rows to approve");
        Map<UUID, BankMatchService.Proposal> byLine = new HashMap<>();
        matches.proposals(bankAccountId, null, null).forEach(p -> byLine.put(p.line().id(), p));
        Set<UUID> lines = new HashSet<>();
        Set<UUID> cheques = new HashSet<>();
        List<List<UUID>> chosen = new ArrayList<>();
        for (BankRecDTOs.ApproveClearing item : items) {
            BankMatchService.Proposal p = item == null ? null : byLine.get(item.statementLineId());
            if (p == null) {
                throw BankRecRefusal.refuse("proposalGone", "A row is no longer proposed (it was matched, rejected or its "
                        + "cheque changed); reload the review");
            }
            String line = DMY.format(p.line().date()) + " " + StatementValues.money(p.line().amount());
            if (!lines.add(item.statementLineId())) {
                throw BankRecRefusal.refuse("lineTwice", "The line of " + line + " is approved twice", "line", line);
            }
            List<UUID> ids = List.copyOf(new LinkedHashSet<>(item.chequeIds() == null ? List.of() : item.chequeIds()));
            if (ids.isEmpty()) {
                throw BankRecRefusal.refuse("chooseCheque", "Choose the cheque the line of " + line + " clears", "line", line);
            }
            boolean fits;
            if (!p.picked().isEmpty()) {
                Set<UUID> picked = new HashSet<>();
                p.picked().forEach(c -> picked.add(c.id()));
                fits = picked.equals(new HashSet<>(ids));
            } else {
                if ("GROUP".equals(p.method())) {
                    // PR #546 review M-1: one deposit day's cheques that another line also fits;
                    // a single choice cannot add up to the line, so it is matched by hand.
                    throw BankRecRefusal.refuse("groupNeedsManual", "The line of " + line + " is a deposit day's total "
                            + "that another line also fits; match it by hand in the workspace", "line", line);
                }
                Set<UUID> offered = new HashSet<>();
                p.candidates().forEach(c -> offered.add(c.id()));
                fits = ids.size() == 1 && offered.containsAll(ids);
            }
            if (!fits) {
                throw BankRecRefusal.refuse("chequeNotProposed", "A cheque approved for the line of " + line
                        + " is not one the review proposes for it", "line", line);
            }
            for (UUID id : ids) {
                if (!cheques.add(id)) {
                    throw BankRecRefusal.refuse("chequeApprovedTwice", "One cheque is approved for two lines; choose one line for it");
                }
            }
            chosen.add(ids);
        }
        List<String> numbers = new ArrayList<>();
        int posted = 0;
        for (int i = 0; i < items.size(); i++) {
            numbers.addAll(actions.clearCheques(new BankRecDTOs.ClearChequesInput(
                    List.of(items.get(i).statementLineId()), chosen.get(i))).entryNumbers());
            posted++;
        }
        return new BankRecDTOs.ClearSuggestedResult(posted, numbers);
    }

    /** Keep the lines off the review screen; they stay unmatched for manual matching. */
    @Transactional
    public int reject(UUID bankAccountId, List<UUID> statementLineIds) {
        UUID t = BankAccountLedgerService.requireTenant();
        ledgers.requireBankAccount(bankAccountId);
        List<UUID> ids = requireLines(t, bankAccountId, statementLineIds);
        Integer live = jdbc.queryForObject("""
                select count(*) from bank_match_statement_lines where tenant_id = :t and statement_line_id in (:ids) and not released""",
                new MapSqlParameterSource("t", t).addValue("ids", ids), Integer.class);
        if (live != null && live > 0) throw BankRecRefusal.refuse("lineAlreadyMatched", "The statement line is already matched");
        // PR #546 review M-5: only a credit line the review proposes a clearing for (or one
        // already rejected, again) is rejected.
        Set<UUID> already = new HashSet<>(jdbc.queryForList(
                "select statement_line_id from bank_clear_rejections where tenant_id = :t and statement_line_id in (:ids)",
                new MapSqlParameterSource("t", t).addValue("ids", ids), UUID.class));
        Integer debits = jdbc.queryForObject("select count(*) from bank_statement_lines where tenant_id = :t and id in (:ids) and amount <= 0",
                new MapSqlParameterSource("t", t).addValue("ids", ids), Integer.class);
        if (debits != null && debits > 0) {
            throw BankRecRefusal.refuse("rejectCreditOnly", "Only a credit line's proposed clearing can be rejected");
        }
        Set<UUID> proposed = new HashSet<>();
        matches.proposals(bankAccountId, null, null).forEach(p -> proposed.add(p.line().id()));
        for (UUID id : ids) {
            if (!already.contains(id) && !proposed.contains(id)) {
                throw BankRecRefusal.refuse("lineNotProposed", "The line has no proposed clearing to reject");
            }
        }
        int n = 0;
        for (UUID id : ids) {
            n += jdbc.update("""
                    insert into bank_clear_rejections (id, tenant_id, bank_account_id, statement_line_id, rejected_by)
                    values (:id, :t, :b, :l, :u) on conflict (tenant_id, statement_line_id) do nothing""",
                    new MapSqlParameterSource("id", UUID.randomUUID()).addValue("t", t).addValue("b", bankAccountId)
                            .addValue("l", id).addValue("u", BankStatementImportService.currentUserId()));
        }
        return n;
    }

    /** Put rejected lines back on the review screen. */
    @Transactional
    public int restore(UUID bankAccountId, List<UUID> statementLineIds) {
        UUID t = BankAccountLedgerService.requireTenant();
        ledgers.requireBankAccount(bankAccountId);
        List<UUID> ids = requireLines(t, bankAccountId, statementLineIds);
        return jdbc.update("delete from bank_clear_rejections where tenant_id = :t and bank_account_id = :b and statement_line_id in (:ids)",
                new MapSqlParameterSource("t", t).addValue("b", bankAccountId).addValue("ids", ids));
    }

    /** The lines, every one of this tenant's bank account; the account row locked first, as every match write does. */
    private List<UUID> requireLines(UUID t, UUID bankAccountId, List<UUID> statementLineIds) {
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(statementLineIds == null ? List.of() : statementLineIds));
        if (ids.isEmpty()) throw BankRecRefusal.refuse("selectLine", "Select a statement line");
        matches.lockAccount(t, bankAccountId);
        Integer n = jdbc.queryForObject("""
                select count(*) from bank_statement_lines where tenant_id = :t and bank_account_id = :b and id in (:ids)""",
                new MapSqlParameterSource("t", t).addValue("b", bankAccountId).addValue("ids", ids), Integer.class);
        if (n == null || n != ids.size()) throw new NotFoundException("Statement line not found");
        return ids;
    }
}
