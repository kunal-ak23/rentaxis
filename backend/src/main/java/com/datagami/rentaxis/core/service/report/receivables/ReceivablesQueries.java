package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.domain.repository.ChequeRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The read model of the receivables reports (Tenant Outstanding, AR Ageing, Unit-wise Receivables, Cheque Bounce).
 * Every statement binds the organisation ({@code :t}) on every table it reads, so it never depends on the Hibernate
 * tenant filter; the callers run inside a read-only transaction.
 *
 * <p>"Receivable" is the ledger, not the cheque register: the leaves of sub-type {@code RECEIVABLE} (the
 * {@code RENT_RECEIVABLE} role: the contract raised, less every instrument registered against it and every receipt)
 * and of sub-type {@code PDC_RECEIVABLE} (the {@code PDC_RECEIVABLE} role: instruments registered and not yet
 * cleared, bounced or taken back). So the reports add up to the trial balance of those two roles.</p>
 */
@Component
public class ReceivablesQueries {

    /** Stands in for "no renter" / "no contract" in maps and SQL. */
    static final UUID NONE = new UUID(0, 0);

    private final NamedParameterJdbcTemplate jdbc;

    public ReceivablesQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * The receivable lines up to {@code asOf}, summed by renter, contract, kind, due day and whether they are open
     * items. {@code pdc} marks the PDC receivable. {@code unitId}/{@code propertyId} are the line's own dimensions,
     * read only for a line without a contract. Every line counts in the balances, so they still add up to the trial
     * balance; {@code item} says whether a debit may also carry part of that balance in the ageing:
     * <ul>
     *   <li>Both legs of a reversal whose two legs are on or before {@code asOf} are not open items (they net to
     *       zero): a contract amendment's old TCO, a mistaken charge taken back, a registration reversed because the
     *       cheque was replaced (the replacement's own registration takes over). Otherwise a later mirror would pull
     *       an old debt into a recent bucket.</li>
     *   <li>Except when the instalment is really owed again: a contract instalment (not a charge's collection row,
     *       not a settlement row) the user cancelled, with nothing replacing it, on a contract still running (active,
     *       on notice or on hold), its current registration being the one reversed (not lowered and registered
     *       again) and no bad-debt write-off taking it. Then the mirror's debit stays an open item, due on the
     *       cheque's own date, so a cheque cancelled months ahead of its date is not overdue. The case is named, not
     *       the exceptions: a hand-back (RETURNED) only ever comes from a termination, a transfer or a credit
     *       addendum, each crediting the receivable itself; a transfer marks rows TRANSFERRED and carries the
     *       balance; a reversed or credited charge cancels its collection row; a write-off credits the debt. None of
     *       them is owed again, and any other flow is not an open item either until it is named here. Like the
     *       past-due list, the row's and the contract's status are today's.</li>
     * </ul>
     * {@code due} is that cheque date for such a mirror; for another line about a cheque the earlier of the cheque's
     * date and the entry's (a bounce puts the debt back as of the cheque's date, or the bounce day when the cheque
     * was banked early); else the entry date. {@code invoiced} is the invoice day the invoice-basis ageing reads: for a
     * bounce (its {@code CBR}), the day the cheque came back: the client's rule (14 Dec 2026) is that a returned
     * cheque re-opens the receivable on its bounce day, and a part payment against it leaves the rest aged from that
     * day; for another line about a cheque, the cheque's date (an instalment is invoiced on its date, so a
     * cancellation never makes the debt younger); else the entry date of the line's journal, the day the debt was
     * raised (the TCO's contract day, a charge's or penalty's posting day).
     */
    public record Movement(UUID renterId, UUID leaseId, boolean pdc, LocalDate due, LocalDate invoiced, boolean item,
                           BigDecimal debit, BigDecimal credit, UUID unitId, UUID propertyId) {}

    public List<Movement> movements(UUID tenantId, LocalDate asOf, PropertyScope.Selection selection) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("asOf", asOf)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                with lines as (
                    select l.renter_id, l.lease_id, (a.account_sub_type = 'PDC_RECEIVABLE') as pdc,
                           case when e.reversal_of_id is not null and c.cheque_date is not null then c.cheque_date
                                when c.cheque_date is not null then least(c.cheque_date, e.entry_date)
                                else e.entry_date end as due,
                           -- A bounce (CBR) re-opens the receivable on the day the cheque came back (client,
                           -- 14 Dec 2026), so the invoice-basis ageing reads it from that day.
                           case when e.doc_type = 'CBR' then e.entry_date
                                else coalesce(c.cheque_date, e.entry_date) end as invoiced,
                           (not exists (select 1 from journal_entries m
                                        where m.tenant_id = :t
                                          and m.id = coalesce(e.reversed_by_id, e.reversal_of_id)
                                          and m.entry_date <= :asOf)
                            or (e.reversal_of_id is not null
                                and c.pdr_journal_id = e.reversal_of_id
                                and c.status = 'CANCELLED'
                                and c.replaced_by_id is null
                                and c.penalty_assessment_id is null
                                and c.settlement_id is null
                                and cl.status in ('ACTIVE', 'NOTICE_GIVEN', 'ON_HOLD')
                                and not exists (select 1 from bad_debt_write_offs w
                                                where w.tenant_id = :t
                                                  and w.lease_id = c.lease_id
                                                  and w.journal_id is not null
                                                  and position(cast(c.id as text) in coalesce(w.item_ids, '')) > 0))) as item,
                           case when l.lease_id is null then l.unit_id end as unit_id,
                           case when l.lease_id is null then coalesce(l.property_id, a.property_id) end as property_id,
                           l.debit, l.credit
                    from journal_lines l
                    join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                    join accounts a on a.id = l.account_id and a.tenant_id = :t
                    left join cheques c on c.id = l.cheque_id and c.tenant_id = :t
                    left join leases cl on cl.id = c.lease_id and cl.tenant_id = :t
                    where l.tenant_id = :t
                      and e.entry_date <= :asOf
                      and a.is_group = false
                      and a.account_sub_type in ('RECEIVABLE', 'PDC_RECEIVABLE')
                      and (:unrestricted or coalesce(l.property_id, a.property_id) in (:propertyIds))
                )
                select renter_id, lease_id, pdc, due, invoiced, item, unit_id, property_id,
                       coalesce(sum(debit), 0) as debit, coalesce(sum(credit), 0) as credit
                from lines
                group by 1, 2, 3, 4, 5, 6, 7, 8
                """, p, (rs, i) -> new Movement(uuid(rs, "renter_id"), uuid(rs, "lease_id"), rs.getBoolean("pdc"),
                date(rs, "due"), date(rs, "invoiced"), rs.getBoolean("item"), rs.getBigDecimal("debit"),
                rs.getBigDecimal("credit"), uuid(rs, "unit_id"), uuid(rs, "property_id")));
    }

    /** A tenant's receivable movements up to the day: what was charged and what was paid or credited. */
    public record DebitCredit(BigDecimal debit, BigDecimal credit) {}

    /**
     * Each tenant's total debit and total credit on the receivable leaves ({@code RECEIVABLE} and
     * {@code PDC_RECEIVABLE}, the lines {@link #movements} reads) up to {@code asOf}, by the line's renter ({@link #NONE}
     * for a line without one). The two leaves are one tenant account here: each journal's lines for a tenant are
     * netted first, so an amount moved between the leaves inside one journal (a PDC registered, a bounce putting it
     * back, a registration reversed) is neither a debit nor a credit. A journal that raises the tenant's debt (a
     * contract, a charge, a penalty) is a debit; one that lowers it (a cheque cleared, a receipt, a credit note, a
     * reversal) a credit. So debit − credit is the tenant's ledger balance, line for line the same sum as the
     * movements'.
     */
    public Map<UUID, DebitCredit> debitCredit(UUID tenantId, LocalDate asOf, PropertyScope.Selection selection) {
        Map<UUID, DebitCredit> out = new HashMap<>();
        if (selection.empty()) {
            return out;
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("asOf", asOf)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        jdbc.query("""
                with per_entry as (
                    select l.renter_id, l.journal_entry_id, sum(l.debit) - sum(l.credit) as net
                    from journal_lines l
                    join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                    join accounts a on a.id = l.account_id and a.tenant_id = :t
                    where l.tenant_id = :t
                      and e.entry_date <= :asOf
                      and a.is_group = false
                      and a.account_sub_type in ('RECEIVABLE', 'PDC_RECEIVABLE')
                      and (:unrestricted or coalesce(l.property_id, a.property_id) in (:propertyIds))
                    group by l.renter_id, l.journal_entry_id
                )
                select renter_id,
                       coalesce(sum(case when net > 0 then net else 0 end), 0) as debit,
                       coalesce(sum(case when net < 0 then -net else 0 end), 0) as credit
                from per_entry
                group by renter_id
                """, p, rs -> {
                    UUID renter = uuid(rs, "renter_id");
                    out.put(renter == null ? NONE : renter,
                            new DebitCredit(rs.getBigDecimal("debit"), rs.getBigDecimal("credit")));
                });
        return out;
    }

    /**
     * An instalment the app's Due list counts as overdue on {@code asOf} and not yet received: a schedule row
     * (cheque, cash, transfer, online) still registered, deposited or pending, dated on or before the day and past
     * its contract's grace period. {@link ChequeRepository#OPEN_DUE_CTE} decides, word for word, with the as-of day
     * as its "today"; a bounced row is left out here because the ledger's receivable already carries it. Such a row
     * still sits in the PDC receivable (it is part of the uncleared PDCs), so these are shown beside the net due,
     * never added to it. The row's status is today's: a report on a past day sees a row cleared since as cleared. The
     * renter is the contract's (as on its ledger lines), not the row's own stamp, so the row cannot open a
     * tenant line of its own.
     */
    public record PastDue(UUID chequeId, UUID renterId, UUID leaseId, LocalDate due, BigDecimal amount) {}

    public List<PastDue> pastDue(UUID tenantId, LocalDate asOf, PropertyScope.Selection selection) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("allTenants", false)
                .addValue("tenantId", tenantId)
                .addValue("today", asOf)
                .addValue("propertyId", null, Types.OTHER)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query(ChequeRepository.OPEN_DUE_CTE + """
                select od.id, coalesce(lz.renter_id, od.renter_id) as renter_id, od.lease_id, od.cheque_date,
                       od.open_amount
                from open_due od
                join cheques c on c.id = od.id and c.tenant_id = :t
                join leases lz on lz.id = od.lease_id and lz.tenant_id = :t
                where od.tenant_id = :t
                  and od.status <> 'BOUNCED'
                  and od.overdue
                  and od.open_amount > 0
                  and c.posting_date <= :today
                order by od.cheque_date, od.id
                """, p, (rs, i) -> new PastDue(uuid(rs, "id"), uuid(rs, "renter_id"), uuid(rs, "lease_id"),
                date(rs, "cheque_date"), rs.getBigDecimal("open_amount")));
    }

    /** A renter's names. */
    public record Named(UUID id, String name, String nameAr) {}

    public Map<UUID, Named> renters(UUID tenantId, Collection<UUID> ids) {
        Map<UUID, Named> out = new HashMap<>();
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return out;
        }
        jdbc.query("select id, name_en, name_ar from renters where tenant_id = :t and id in (:ids)",
                new MapSqlParameterSource("t", tenantId).addValue("ids", wanted),
                rs -> {
                    UUID id = uuid(rs, "id");
                    out.put(id, new Named(id, rs.getString("name_en"), rs.getString("name_ar")));
                });
        return out;
    }

    /** A contract with its unit and building, named as the lease screens name it. */
    public record Contract(UUID id, String name, UUID unitId, String unitNumber, UUID propertyId, String propertyName,
                           String propertyNameAr, String propertyCode) {}

    public Map<UUID, Contract> contracts(UUID tenantId, Collection<UUID> ids) {
        Map<UUID, Contract> out = new HashMap<>();
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return out;
        }
        jdbc.query("""
                select l.id, l.contract_number, l.external_contract_ref, l.start_date,
                       u.id as unit_id, u.unit_number, p.id as property_id, p.name_en, p.name_ar, p.code
                from leases l
                left join units u on u.id = l.unit_id and u.tenant_id = :t
                left join properties p on p.id = u.property_id and p.tenant_id = :t
                where l.tenant_id = :t and l.id in (:ids)""",
                new MapSqlParameterSource("t", tenantId).addValue("ids", wanted), rs -> {
                    UUID id = uuid(rs, "id");
                    long n = rs.getLong("contract_number");
                    String name = rs.wasNull() ? null : LeaseService.displayContractNumber(rs.getString("code"), n);
                    String ref = rs.getString("external_contract_ref");
                    if (name == null && ref != null && !ref.isBlank()) {
                        name = ref.strip();
                    }
                    String unit = rs.getString("unit_number");
                    if (name == null) {
                        LocalDate start = date(rs, "start_date");
                        name = (unit == null ? "" : unit.strip() + " · ") + (start == null ? "" : start.toString());
                    }
                    out.put(id, new Contract(id, name, uuid(rs, "unit_id"), unit, uuid(rs, "property_id"),
                            rs.getString("name_en"), rs.getString("name_ar"), rs.getString("code")));
                });
        return out;
    }

    /** A unit and its building, for a line that carries a unit but no contract. */
    public Map<UUID, Contract> units(UUID tenantId, Collection<UUID> ids) {
        Map<UUID, Contract> out = new HashMap<>();
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return out;
        }
        jdbc.query("""
                select u.id as unit_id, u.unit_number, p.id as property_id, p.name_en, p.name_ar, p.code
                from units u
                left join properties p on p.id = u.property_id and p.tenant_id = :t
                where u.tenant_id = :t and u.id in (:ids)""",
                new MapSqlParameterSource("t", tenantId).addValue("ids", wanted), rs -> {
                    UUID id = uuid(rs, "unit_id");
                    out.put(id, new Contract(null, null, id, rs.getString("unit_number"), uuid(rs, "property_id"),
                            rs.getString("name_en"), rs.getString("name_ar"), rs.getString("code")));
                });
        return out;
    }

    /** A building's names. */
    public Map<UUID, Contract> properties(UUID tenantId, Collection<UUID> ids) {
        Map<UUID, Contract> out = new HashMap<>();
        List<UUID> wanted = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (wanted.isEmpty()) {
            return out;
        }
        jdbc.query("select id, name_en, name_ar, code from properties where tenant_id = :t and id in (:ids)",
                new MapSqlParameterSource("t", tenantId).addValue("ids", wanted), rs -> {
                    UUID id = uuid(rs, "id");
                    out.put(id, new Contract(null, null, null, null, id, rs.getString("name_en"), rs.getString("name_ar"),
                            rs.getString("code")));
                });
        return out;
    }

    /**
     * One returned cheque: returned on {@code returnedOn} (its bounce day, or the day an imported cheque was recorded
     * as returned), with the cheque that replaced it, if any.
     */
    public record Bounce(UUID chequeId, UUID leaseId, UUID renterId, String renterName, String renterNameAr,
                         String unitNumber, String propertyCode, String chequeNumber, String bank, BigDecimal amount,
                         LocalDate chequeDate, LocalDate returnedOn, String reason, String status, UUID replacementId,
                         String replacementNumber, LocalDate replacementDate, BigDecimal replacementAmount,
                         LocalDate receivedBackOn) {}

    public List<Bounce> bounces(UUID tenantId, LocalDate from, LocalDate to, PropertyScope.Selection selection,
                                boolean arabic) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("from", from)
                .addValue("to", to)
                .addValue("arabic", arabic)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                select c.id, c.lease_id, c.renter_id, r.name_en as renter_name, r.name_ar as renter_name_ar,
                       u.unit_number, p.code as property_code, c.cheque_number, c.payee_bank, c.amount, c.cheque_date,
                       coalesce(c.bounced_at, c.imported_bounced_on) as returned_on, c.failure_reason, c.status,
                       rep.id as rep_id, rep.cheque_number as rep_number, rep.cheque_date as rep_date,
                       rep.amount as rep_amount, c.received_back_on
                from cheques c
                left join renters r on r.id = c.renter_id and r.tenant_id = :t
                left join units u on u.id = c.unit_id and u.tenant_id = :t
                left join properties p on p.id = coalesce(c.property_id, u.property_id) and p.tenant_id = :t
                left join cheques rep on rep.id = c.replaced_by_id and rep.tenant_id = :t
                where c.tenant_id = :t
                  and coalesce(c.bounced_at, c.imported_bounced_on) between :from and :to
                  and (:unrestricted or coalesce(c.property_id, u.property_id) in (:propertyIds))
                order by (c.renter_id is null),
                         lower(case when :arabic and nullif(btrim(r.name_ar), '') is not null then r.name_ar
                                    else r.name_en end),
                         u.unit_number, coalesce(c.bounced_at, c.imported_bounced_on), c.cheque_number, c.id
                """, p, (rs, i) -> new Bounce(uuid(rs, "id"), uuid(rs, "lease_id"), uuid(rs, "renter_id"),
                rs.getString("renter_name"), rs.getString("renter_name_ar"), rs.getString("unit_number"),
                rs.getString("property_code"), rs.getString("cheque_number"), rs.getString("payee_bank"),
                rs.getBigDecimal("amount"), date(rs, "cheque_date"), date(rs, "returned_on"),
                rs.getString("failure_reason"), rs.getString("status"), uuid(rs, "rep_id"), rs.getString("rep_number"),
                date(rs, "rep_date"), rs.getBigDecimal("rep_amount"), date(rs, "received_back_on")));
    }

    /** The organisation's vendors' names, for the Advance Paid report's bands. */
    public Map<UUID, Named> vendors(UUID tenantId) {
        Map<UUID, Named> out = new HashMap<>();
        jdbc.query("select id, name_en, name_ar from vendors where tenant_id = :t",
                new MapSqlParameterSource("t", tenantId), rs -> {
                    UUID id = uuid(rs, "id");
                    out.put(id, new Named(id, rs.getString("name_en"), rs.getString("name_ar")));
                });
        return out;
    }

    // ------------------------------------------------------------------

    static UUID uuid(ResultSet rs, String col) throws SQLException {
        return rs.getObject(col, UUID.class);
    }

    static LocalDate date(ResultSet rs, String col) throws SQLException {
        java.sql.Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }
}
