package com.datagami.rentaxis.core.service.report.tenantledger;

import com.datagami.rentaxis.core.service.report.tenantledger.TenantLedgerQueries.Scope;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * The read model of the Tenant Ledger's "by tenant" layout (PACT RevenU, client feedback of 27 Nov): one group per
 * tenant across every receivable account, unit and building, split into two sections.
 *
 * <ul>
 *   <li><b>Posted</b>: the journal lines in the window with a running balance from the opening, plus the
 *       registration of every cheque that was still uncleared before {@code from} and cleared, bounced or was taken
 *       back inside the window (dated by its clearing or bounce day);</li>
 *   <li><b>List of PDCs / Receipts</b>: the registration (PDR) line of every cheque still uncleared on {@code to}
 *       (registered or deposited, or cleared, bounced or reversed only after {@code to}), whatever its date, by
 *       maturity.</li>
 * </ul>
 *
 * <p>The opening holds only lines settled before {@code from}, so a report's posted closing is the next period's
 * brought-forward balance, and posted closing + PDCs = the receivable's General Ledger balance.</p>
 *
 * <p>Same filter, tenant binding and ordering as {@link TenantLedgerQueries} (whose {@link Scope} it takes): a
 * renter-less line is a "No tenant" group. {@code rn} numbers a group's posted rows first, then its PDC rows, so the
 * shared {@code GroupPager} pages both sections; {@code movement} is the running Σ(debit − credit) inside the row's
 * own section (the opening not included).</p>
 */
@Component
public class TenantStatementQueries {

    static final UUID NONE = TenantLedgerQueries.NONE;

    private final NamedParameterJdbcTemplate jdbc;

    public TenantStatementQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * One tenant's group. {@code opening} is the posted balance before {@code from}; {@code debit}, {@code credit}
     * and {@code postedCount} the posted rows in the window; {@code pdcDebit}, {@code pdcCredit} and
     * {@code pdcCount} the uncleared cheques.
     */
    public record GroupRow(UUID renterId, String renterName, String renterNameAr, BigDecimal opening, BigDecimal debit,
                           BigDecimal credit, int postedCount, BigDecimal pdcDebit, BigDecimal pdcCredit, int pdcCount) {

        public int rowCount() {
            return postedCount + pdcCount;
        }
    }

    /** Where a screen page starts and stops: from row {@code firstRow} of {@code first} up to row {@code lastRow} of {@code last}. */
    public record PageBounds(UUID first, int firstRow, UUID last, int lastRow) {}

    /**
     * One printed line. {@code pending} marks a PDC-section row; {@code registration} a cheque's registration line
     * and {@code reversedOn} the date of its reversal ({@code null} when it has none). The cheque fields are {@code null} on a line without
     * a cheque; {@code replacedByNumber}/{@code replacesNumber} name the cheque on the other side of a replacement.
     */
    public record LineRow(UUID renterId, int rn, boolean pending, BigDecimal movement, UUID accountId, UUID entryId,
                          String entryNumber, String docType, LocalDate entryDate, UUID reversalOfId, BigDecimal debit,
                          BigDecimal credit, UUID leaseId, String lineNarration, String entryNarration,
                          String contraName, String contraNameAr, String unitNumber, String propertyCode,
                          String postedByName, UUID chequeId, String chequeNumber, Integer chequeSeq, String chequeMode,
                          String chequeStatus, String payeeBank, LocalDate chequeDate, LocalDate clearedAt,
                          LocalDate bouncedAt, UUID cbrJournalId, UUID pdrJournalId, String replacedByNumber,
                          String replacesNumber, boolean registration, LocalDate reversedOn) {}

    /**
     * Every journal line the report reads, with three derived columns.
     *
     * <ul>
     *   <li>{@code is_reg}: the line is a cheque's registration, read from the entry itself (a PDR that is not a
     *       reversal), never from {@code cheques.pdr_journal_id}, which a later re-registration (a lowered amount)
     *       repoints to the new entry.</li>
     *   <li>{@code pending} / {@code pending_from}: the registration was live on {@code :to} / on the day before
     *       {@code :from}: not reversed, cleared or bounced by then. A cheque marked CLEARED, BOUNCED or REPLACED
     *       without its date is never live.</li>
     *   <li>{@code eff_date}: the day the row is dated and sorted by in Posted. A registration settled by
     *       {@code :to} is dated by the first of its reversal, its cheque's clearing and its cheque's bounce (PACT
     *       posts a receipt when it clears; a registration taken back, cancelled or lowered, leaves on the day of
     *       its reversal, so the running balance never counts it after that); every other line by its entry date.
     *       A reversal cannot itself be reversed ({@code PostingService} refuses it), so the first reversal is
     *       final.</li>
     * </ul>
     */
    private static final String BASE = """
            raw as (
                select l.id as line_id, l.account_id, l.renter_id, l.lease_id, l.cheque_id, l.contra_account_id,
                       l.line_no, l.debit, l.credit, l.narration as line_narration,
                       coalesce(l.unit_id, e.unit_id, c.unit_id) as unit_id,
                       e.id as entry_id, e.entry_number, e.doc_type, e.entry_date, e.created_at,
                       e.narration as entry_narration, e.posted_by, e.reversal_of_id,
                       c.cheque_date, c.cleared_at as c_cleared, c.bounced_at as c_bounced,
                       coalesce(c.id is not null and e.doc_type = 'PDR' and e.reversal_of_id is null, false) as is_reg,
                       coalesce((c.status = 'CLEARED' and c.cleared_at is null)
                                or (c.status in ('BOUNCED', 'REPLACED') and c.bounced_at is null), false) as closed_undated,
                       (select min(m.entry_date) from journal_entries m
                        where m.tenant_id = :t and m.reversal_of_id = e.id) as rev_date
                from journal_lines l
                join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                join accounts a on a.id = l.account_id and a.tenant_id = :t
                left join cheques c on c.id = l.cheque_id and c.tenant_id = :t
                where %s
            ), flagged as (
                select r.*,
                       coalesce(r.is_reg and not r.closed_undated
                                and (r.rev_date is null or r.rev_date > :to)
                                and (r.c_cleared is null or r.c_cleared > :to)
                                and (r.c_bounced is null or r.c_bounced > :to), false) as pending,
                       coalesce(r.is_reg and not r.closed_undated and r.entry_date < :from
                                and (r.rev_date is null or r.rev_date >= :from)
                                and (r.c_cleared is null or r.c_cleared >= :from)
                                and (r.c_bounced is null or r.c_bounced >= :from), false) as pending_from,
                       case when r.is_reg then coalesce(least(
                                case when r.rev_date  <= :to then r.rev_date end,
                                case when r.c_cleared <= :to then r.c_cleared end,
                                case when r.c_bounced <= :to then r.c_bounced end), r.entry_date)
                            else r.entry_date end as eff_date
                from raw r
            ), base as (
                select f.*,
                       (not f.pending and (f.entry_date >= :from or f.pending_from)) as posted,
                       (not f.pending and not f.pending_from and f.entry_date < :from) as in_opening
                from flagged f
            )""";

    private static final String FILTER = """
            l.tenant_id = :t
              and l.account_id in (:accountIds)
              and e.entry_date <= :to
              and (:hasRenter = false or l.renter_id = :renterId)
              and (:hasLease = false or l.lease_id = :leaseId)
              and (:unrestricted or coalesce(l.property_id, a.property_id) in (:propertyIds))
              and (:hideReversed = false
                   or (e.reversed_by_id is null and e.reversal_of_id is null)
                   or not exists (select 1 from journal_entries m
                                  where m.tenant_id = :t
                                    and m.id = coalesce(e.reversed_by_id, e.reversal_of_id)
                                    and m.entry_date <= :to
                                    and (m.entry_date < :from) = (e.entry_date < :from)))""";

    private static final String PAGE = """
              and (:allGroups or l.renter_id in (:pageRenters) or (:pageNoTenant and l.renter_id is null))""";

    private static final String GROUPS = ("""
            with %s, g as (
                select renter_id,
                       coalesce(sum(debit - credit) filter (where in_opening), 0) as opening,
                       coalesce(sum(debit)  filter (where posted), 0)             as debit,
                       coalesce(sum(credit) filter (where posted), 0)             as credit,
                       count(*) filter (where posted)                              as posted_count,
                       coalesce(sum(debit)  filter (where pending), 0)                                     as pdc_debit,
                       coalesce(sum(credit) filter (where pending), 0)                                     as pdc_credit,
                       count(*) filter (where pending)                                                     as pdc_count
                from base group by renter_id
            )
            select g.*, r.name_en as renter_name, r.name_ar as renter_name_ar
            from g
            left join renters r on r.id = g.renter_id and r.tenant_id = :t
            where (g.posted_count > 0 or g.opening <> 0 or g.pdc_count > 0)
              and (:onlyWithBalance = false or g.opening + g.debit - g.credit + g.pdc_debit - g.pdc_credit <> 0)
            order by (g.renter_id is null),
                     lower(case when :arabic and nullif(btrim(r.name_ar), '') is not null then r.name_ar
                                else r.name_en end),
                     g.renter_id
            """).formatted(BASE.formatted(FILTER));

    private static final String LINES = ("""
            with %s, closing as (
                select renter_id, sum(debit - credit) as bal from base group by renter_id
            ), win as (
                select b.*,
                       row_number() over (partition by b.renter_id
                                          order by b.pending, case when b.pending then b.cheque_date end,
                                                   b.eff_date, b.created_at, b.entry_number, b.line_no) as rn,
                       sum(b.debit - b.credit) over (partition by b.renter_id, b.pending
                                          order by case when b.pending then b.cheque_date end,
                                                   b.eff_date, b.created_at, b.entry_number, b.line_no
                                          rows between unbounded preceding and current row) as movement
                from base b
                where b.pending or b.posted
            )
            select s.renter_id, s.rn, s.pending, s.movement, s.account_id, s.entry_id, s.entry_number, s.doc_type,
                   s.eff_date as entry_date, s.is_reg, s.rev_date, s.reversal_of_id, s.debit, s.credit, s.lease_id, s.line_narration, s.entry_narration,
                   ca.name as contra_name, ca.name_ar as contra_name_ar,
                   u.unit_number, p.code as property_code, usr.name as posted_by_name,
                   c.id as cheque_id, c.cheque_number, c.seq_no, c.mode as cheque_mode, c.status as cheque_status,
                   c.payee_bank, c.cheque_date, c.cleared_at, c.bounced_at, c.cbr_journal_id, c.pdr_journal_id,
                   nb.cheque_number as replaced_by_number, ob.cheque_number as replaces_number
            from win s
            join closing k on k.renter_id is not distinct from s.renter_id
            left join accounts ca on ca.id = s.contra_account_id and ca.tenant_id = :t
            left join units u on u.id = s.unit_id and u.tenant_id = :t
            left join properties p on p.id = u.property_id and p.tenant_id = :t
            left join users usr on usr.id = s.posted_by and (usr.tenant_id = :t or usr.tenant_id is null)
            left join cheques c on c.id = s.cheque_id and c.tenant_id = :t
            left join cheques nb on nb.id = c.replaced_by_id and nb.tenant_id = :t
            left join cheques ob on ob.id = c.replaces_id and ob.tenant_id = :t
            where (:onlyWithBalance = false or k.bal <> 0)
              and (:allRows
                   or ((coalesce(s.renter_id, :none) <> :firstRenter or s.rn >= :firstRow)
                       and (coalesce(s.renter_id, :none) <> :lastRenter or s.rn <= :lastRow)))
            order by (s.renter_id is null), s.renter_id, s.rn
            """).formatted(BASE.formatted(FILTER + PAGE));

    /** Every tenant with an opening, a posted row or an uncleared cheque; ordered by name, "No tenant" last. */
    public List<GroupRow> groups(Scope s) {
        if (s.selectsNothing()) {
            return List.of();
        }
        return jdbc.query(GROUPS, params(s), (rs, i) -> new GroupRow(
                uuid(rs, "renter_id"), rs.getString("renter_name"), rs.getString("renter_name_ar"),
                rs.getBigDecimal("opening"), rs.getBigDecimal("debit"), rs.getBigDecimal("credit"),
                rs.getInt("posted_count"), rs.getBigDecimal("pdc_debit"), rs.getBigDecimal("pdc_credit"),
                rs.getInt("pdc_count")));
    }

    /**
     * The lines of the named tenants ({@code renters == null}: every tenant; a {@code null} member is "No tenant"),
     * cut to {@code bounds} when given. {@code rn} and {@code movement} always count from the start of the group.
     */
    public List<LineRow> lines(Scope s, Collection<UUID> renters, boolean includeNoTenant, PageBounds bounds) {
        if (s.selectsNothing() || (renters != null && renters.isEmpty() && !includeNoTenant)) {
            return List.of();
        }
        MapSqlParameterSource p = params(s);
        p.addValue("none", NONE).addValue("allRows", bounds == null);
        if (bounds == null) {
            p.addValue("firstRenter", NONE).addValue("firstRow", 1).addValue("lastRenter", NONE)
                    .addValue("lastRow", Integer.MAX_VALUE);
        } else {
            p.addValue("firstRenter", orNone(bounds.first())).addValue("firstRow", bounds.firstRow())
                    .addValue("lastRenter", orNone(bounds.last())).addValue("lastRow", bounds.lastRow());
        }
        Set<UUID> wanted = renters == null ? null : new HashSet<>(renters);
        List<UUID> ids = wanted == null ? List.of() : wanted.stream().filter(Objects::nonNull).toList();
        p.addValue("allGroups", wanted == null)
                .addValue("pageRenters", ids.isEmpty() ? List.of(NONE) : ids)
                .addValue("pageNoTenant", includeNoTenant);
        return jdbc.query(LINES, p, (rs, i) -> {
            int seq = rs.getInt("seq_no");
            Integer chequeSeq = rs.wasNull() ? null : seq;
            return new LineRow(
                    uuid(rs, "renter_id"), rs.getInt("rn"), rs.getBoolean("pending"), rs.getBigDecimal("movement"),
                    uuid(rs, "account_id"), uuid(rs, "entry_id"), rs.getString("entry_number"), rs.getString("doc_type"),
                    date(rs, "entry_date"), uuid(rs, "reversal_of_id"), rs.getBigDecimal("debit"),
                    rs.getBigDecimal("credit"), uuid(rs, "lease_id"), rs.getString("line_narration"),
                    rs.getString("entry_narration"), rs.getString("contra_name"), rs.getString("contra_name_ar"),
                    rs.getString("unit_number"), rs.getString("property_code"), rs.getString("posted_by_name"),
                    uuid(rs, "cheque_id"), rs.getString("cheque_number"), chequeSeq, rs.getString("cheque_mode"),
                    rs.getString("cheque_status"), rs.getString("payee_bank"), date(rs, "cheque_date"),
                    date(rs, "cleared_at"), date(rs, "bounced_at"), uuid(rs, "cbr_journal_id"),
                    uuid(rs, "pdr_journal_id"), rs.getString("replaced_by_number"), rs.getString("replaces_number"),
                    rs.getBoolean("is_reg"), date(rs, "rev_date"));
        });
    }

    private static MapSqlParameterSource params(Scope s) {
        return new MapSqlParameterSource("t", s.tenantId())
                .addValue("from", s.from())
                .addValue("to", s.to())
                .addValue("accountIds", s.accountIds())
                .addValue("hasRenter", s.renterId() != null)
                .addValue("renterId", s.renterId() == null ? NONE : s.renterId())
                .addValue("hasLease", s.leaseId() != null)
                .addValue("leaseId", s.leaseId() == null ? NONE : s.leaseId())
                .addValue("unrestricted", s.properties().unrestricted())
                .addValue("propertyIds", s.properties().sqlIds())
                .addValue("onlyWithBalance", s.onlyWithBalance())
                .addValue("hideReversed", s.hideReversed())
                .addValue("arabic", s.arabic());
    }

    private static UUID orNone(UUID id) {
        return id == null ? NONE : id;
    }

    private static UUID uuid(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, UUID.class);
    }

    private static LocalDate date(ResultSet rs, String column) throws SQLException {
        return rs.getObject(column, LocalDate.class);
    }
}
