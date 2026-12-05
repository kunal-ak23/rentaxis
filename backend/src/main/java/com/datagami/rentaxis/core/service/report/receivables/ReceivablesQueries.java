package com.datagami.rentaxis.core.service.report.receivables;

import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.service.LeaseService;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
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
     * The receivable lines up to {@code asOf}, summed by renter, contract, kind and due day. {@code pdc} marks the PDC
     * receivable; {@code due} is the cheque's own date for a line about a cheque (a bounce puts the debt back as of
     * the cheque's date), else the entry date. {@code unitId}/{@code propertyId} are the line's own dimensions, read
     * only for a line without a contract.
     */
    public record Movement(UUID renterId, UUID leaseId, boolean pdc, LocalDate due, BigDecimal debit, BigDecimal credit,
                           UUID unitId, UUID propertyId) {}

    public List<Movement> movements(UUID tenantId, LocalDate asOf, PropertyScope.Selection selection) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("asOf", asOf)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                select l.renter_id, l.lease_id, (a.account_sub_type = 'PDC_RECEIVABLE') as pdc,
                       case when c.cheque_date is not null then least(c.cheque_date, e.entry_date)
                            else e.entry_date end as due,
                       case when l.lease_id is null then l.unit_id end as unit_id,
                       case when l.lease_id is null then coalesce(l.property_id, a.property_id) end as property_id,
                       coalesce(sum(l.debit), 0) as debit, coalesce(sum(l.credit), 0) as credit
                from journal_lines l
                join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                join accounts a on a.id = l.account_id and a.tenant_id = :t
                left join cheques c on c.id = l.cheque_id and c.tenant_id = :t
                where l.tenant_id = :t
                  and e.entry_date <= :asOf
                  and a.is_group = false
                  and a.account_sub_type in ('RECEIVABLE', 'PDC_RECEIVABLE')
                  and (:unrestricted or coalesce(l.property_id, a.property_id) in (:propertyIds))
                group by 1, 2, 3, 4, 5, 6
                """, p, (rs, i) -> new Movement(uuid(rs, "renter_id"), uuid(rs, "lease_id"), rs.getBoolean("pdc"),
                date(rs, "due"), rs.getBigDecimal("debit"), rs.getBigDecimal("credit"), uuid(rs, "unit_id"),
                uuid(rs, "property_id")));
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
                         String replacementNumber, LocalDate replacementDate, BigDecimal replacementAmount) {}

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
                       rep.amount as rep_amount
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
                date(rs, "rep_date"), rs.getBigDecimal("rep_amount")));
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
