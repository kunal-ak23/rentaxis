package com.datagami.rentaxis.core.service.report.revenue;

import com.datagami.rentaxis.core.security.PropertyScope;
import com.datagami.rentaxis.core.util.Search;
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
import java.util.UUID;

/**
 * The read model of the Revenue recognition reconciliation (General Ledger, the client accountant's list of
 * 5 Dec 2026). Every statement binds the organisation ({@code :t}) on every table it reads, so it never depends on the
 * Hibernate tenant filter; the caller runs inside a read-only transaction.
 *
 * <p>"Rental income" and "advance rent" are the leaves whose {@code accounts.report_line} is {@code RENTAL_INCOME} or
 * {@code ADVANCE_RENT}: the key the P&amp;L and the VAT return already group these leaves by, one per property. The
 * amounts are what {@code PostingService} wrote on those leaves (the lease's {@code TCO} crediting advance rent, each
 * month's {@code CIL} moving it to income, a termination's unearned-rent {@code TCR}, reversals and their mirrors),
 * never the recognition schedule. The year-end closing entry ({@code YEC}) is left out: it moves income to retained
 * earnings and is not recognition.</p>
 */
@Component
public class RevenueRecognitionQueries {

    private final NamedParameterJdbcTemplate jdbc;

    public RevenueRecognitionQueries(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * A contract with rent on the books by {@code to}: its header, unit, building and renter, and what its own ledger
     * lines say. Amounts are credit-positive: {@code recognisedBefore} the rental income the recognition engine
     * credited before {@code from}, {@code recognisedInPeriod} from {@code from} to {@code to}, {@code deferred} the
     * advance-rent balance on {@code to}. "The recognition engine" is its {@code CIL} entries (a reversal of one is a
     * {@code CIL} too): the only lines the per-day rule speaks for. {@code otherInPeriod} is every other line on a
     * rental-income leaf carrying the contract in the period (a use-and-occupation charge on a holdover, a journal
     * voucher to a rental-income leaf, a credit note): outside the per-day check, inside the GL tie-out.
     */
    public record LeaseLedger(UUID leaseId, Long contractNumber, String externalRef, LocalDate startDate,
                              LocalDate endDate, LocalDate terminatedOn, String status, LocalDate contractDate,
                              LocalDate incomeFromDate, LocalDate acquiredOn, BigDecimal contractRent,
                              UUID renterId, String renterName, String renterNameAr, UUID unitId, String unitNumber,
                              UUID propertyId, String propertyName, String propertyNameAr, String propertyCode,
                              BigDecimal recognisedBefore, BigDecimal recognisedInPeriod, BigDecimal deferred,
                              String unitType, String propertyType, BigDecimal otherInPeriod) {}

    /**
     * Every contract on the caller's properties with a line on a rental-income or advance-rent leaf dated on or
     * before {@code to}. {@code search} (blank: none) matches the contract number (with or without its building's
     * code), the external reference, the tenant's name or the unit number.
     */
    public List<LeaseLedger> leases(UUID tenantId, LocalDate from, LocalDate to, PropertyScope.Selection selection,
                                    String search) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("from", from)
                .addValue("to", to)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds())
                .addValue("q", Search.like(search), Types.VARCHAR);
        return jdbc.query("""
                with sums as (
                    select l.lease_id,
                           coalesce(sum(case when a.report_line = 'RENTAL_INCOME' and e.doc_type = 'CIL'
                                                  and e.entry_date < :from
                                             then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as before_period,
                           coalesce(sum(case when a.report_line = 'RENTAL_INCOME' and e.doc_type = 'CIL'
                                                  and e.entry_date >= :from
                                             then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as in_period,
                           coalesce(sum(case when a.report_line = 'RENTAL_INCOME' and e.doc_type <> 'CIL'
                                                  and e.entry_date >= :from
                                             then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as other_in_period,
                           coalesce(sum(case when a.report_line = 'ADVANCE_RENT'
                                             then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as deferred
                    from journal_lines l
                    join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                    join accounts a on a.id = l.account_id and a.tenant_id = :t
                    where l.tenant_id = :t
                      and l.lease_id is not null
                      and e.entry_date <= :to
                      and e.doc_type <> 'YEC'
                      and a.is_group = false
                      and a.report_line in ('RENTAL_INCOME', 'ADVANCE_RENT')
                    group by l.lease_id
                )
                select ls.id, ls.contract_number, ls.external_contract_ref, ls.start_date, ls.end_date,
                       ls.terminated_on, ls.status, ls.contract_date, ls.income_from_date, ls.acquired_on,
                       coalesce(ls.current_rent_amount, ls.rent_amount) as contract_rent,
                       r.id as renter_id, r.name_en as renter_name, r.name_ar as renter_name_ar,
                       u.id as unit_id, u.unit_number, u.type as unit_type, pr.id as property_id, pr.name_en,
                       pr.name_ar, pr.code, pr.type as property_type, s.before_period, s.in_period, s.deferred,
                       s.other_in_period
                from sums s
                join leases ls on ls.id = s.lease_id and ls.tenant_id = :t
                left join renters r on r.id = ls.renter_id and r.tenant_id = :t
                left join units u on u.id = ls.unit_id and u.tenant_id = :t
                left join properties pr on pr.id = u.property_id and pr.tenant_id = :t
                where (:unrestricted or pr.id in (:propertyIds))
                  and (cast(:q as varchar) is null
                       or lower(cast(ls.contract_number as varchar)) like :q
                       or lower(coalesce(pr.code, '') || '/' || coalesce(cast(ls.contract_number as varchar), '')) like :q
                       or lower(coalesce(ls.external_contract_ref, '')) like :q
                       or lower(coalesce(r.name_en, '')) like :q
                       or lower(coalesce(r.name_ar, '')) like :q
                       or lower(coalesce(u.unit_number, '')) like :q)
                """, p, (rs, i) -> new LeaseLedger(uuid(rs, "id"), longOrNull(rs, "contract_number"),
                rs.getString("external_contract_ref"), date(rs, "start_date"), date(rs, "end_date"),
                date(rs, "terminated_on"), rs.getString("status"), date(rs, "contract_date"),
                date(rs, "income_from_date"), date(rs, "acquired_on"), rs.getBigDecimal("contract_rent"),
                uuid(rs, "renter_id"), rs.getString("renter_name"), rs.getString("renter_name_ar"),
                uuid(rs, "unit_id"), rs.getString("unit_number"), uuid(rs, "property_id"), rs.getString("name_en"),
                rs.getString("name_ar"), rs.getString("code"), rs.getBigDecimal("before_period"),
                rs.getBigDecimal("in_period"), rs.getBigDecimal("deferred"), rs.getString("unit_type"),
                rs.getString("property_type"), rs.getBigDecimal("other_in_period")));
    }

    /**
     * A rent segment still in force (ACTIVE, or TRUNCATED by a termination, an amendment catch-up or an acquisition):
     * the window, amount and day rate the per-day rule earns it by. A periodic fee's segment (it names its own income
     * leaf) is not rent and is left out.
     */
    public record Segment(UUID leaseId, LocalDate from, LocalDate to, BigDecimal amount, BigDecimal dayRate,
                          String status, BigDecimal originalAmount, LocalDate originalTo) {}

    public Map<UUID, List<Segment>> segments(UUID tenantId, Collection<UUID> leaseIds) {
        Map<UUID, List<Segment>> out = new HashMap<>();
        if (leaseIds.isEmpty()) {
            return out;
        }
        jdbc.query("""
                select s.lease_id, s.from_date, s.to_date, s.amount, s.day_rate, s.status, s.original_amount,
                       s.original_to_date
                from rent_segments s
                where s.tenant_id = :t
                  and s.lease_id in (:ids)
                  and s.status in ('ACTIVE', 'TRUNCATED')
                  and s.income_account_id is null
                order by s.lease_id, s.from_date, s.created_at
                """, new MapSqlParameterSource("t", tenantId).addValue("ids", List.copyOf(leaseIds)), rs -> {
            UUID lease = uuid(rs, "lease_id");
            out.computeIfAbsent(lease, k -> new java.util.ArrayList<>()).add(new Segment(lease, date(rs, "from_date"),
                    date(rs, "to_date"), rs.getBigDecimal("amount"), rs.getBigDecimal("day_rate"),
                    rs.getString("status"), rs.getBigDecimal("original_amount"), date(rs, "original_to_date")));
        });
        return out;
    }

    /**
     * The general ledger for the same filter, read straight off the leaves without regard to any contract: the
     * rental income credited from {@code from} to {@code to} and the advance-rent balance on {@code to}
     * (credit-positive). A line counts under its own property dimension, the per-property trial balance's rule.
     */
    public record GlTotals(BigDecimal incomeInPeriod, BigDecimal deferredAtEnd) {}

    public GlTotals gl(UUID tenantId, LocalDate from, LocalDate to, PropertyScope.Selection selection) {
        if (selection.empty()) {
            return new GlTotals(BigDecimal.ZERO, BigDecimal.ZERO);
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("from", from)
                .addValue("to", to)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.queryForObject("""
                select coalesce(sum(case when a.report_line = 'RENTAL_INCOME' and e.entry_date >= :from
                                         then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as income,
                       coalesce(sum(case when a.report_line = 'ADVANCE_RENT'
                                         then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as deferred
                from journal_lines l
                join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                join accounts a on a.id = l.account_id and a.tenant_id = :t
                where l.tenant_id = :t
                  and e.entry_date <= :to
                  and e.doc_type <> 'YEC'
                  and a.is_group = false
                  and a.report_line in ('RENTAL_INCOME', 'ADVANCE_RENT')
                  and (:unrestricted or l.property_id in (:propertyIds))
                """, p, (rs, i) -> new GlTotals(rs.getBigDecimal("income"), rs.getBigDecimal("deferred")));
    }

    /**
     * {@link #gl} per building: the same leaves and the same rule (a line counts under its own property dimension),
     * one entry per property with a line on them, plus one with a {@code null} property for lines that carry none
     * (only when the caller sees every building, as the whole-book figure counts them). The entries add up to
     * {@link #gl} for the same filter.
     */
    public record GlByProperty(UUID propertyId, String name, String nameAr, String code, BigDecimal incomeInPeriod,
                               BigDecimal deferredAtEnd) {}

    public List<GlByProperty> glByProperty(UUID tenantId, LocalDate from, LocalDate to,
                                           PropertyScope.Selection selection) {
        if (selection.empty()) {
            return List.of();
        }
        MapSqlParameterSource p = new MapSqlParameterSource("t", tenantId)
                .addValue("from", from)
                .addValue("to", to)
                .addValue("unrestricted", selection.unrestricted())
                .addValue("propertyIds", selection.sqlIds());
        return jdbc.query("""
                select l.property_id, pr.name_en, pr.name_ar, pr.code,
                       coalesce(sum(case when a.report_line = 'RENTAL_INCOME' and e.entry_date >= :from
                                         then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as income,
                       coalesce(sum(case when a.report_line = 'ADVANCE_RENT'
                                         then coalesce(l.credit, 0) - coalesce(l.debit, 0) end), 0) as deferred
                from journal_lines l
                join journal_entries e on e.id = l.journal_entry_id and e.tenant_id = :t
                join accounts a on a.id = l.account_id and a.tenant_id = :t
                left join properties pr on pr.id = l.property_id and pr.tenant_id = :t
                where l.tenant_id = :t
                  and e.entry_date <= :to
                  and e.doc_type <> 'YEC'
                  and a.is_group = false
                  and a.report_line in ('RENTAL_INCOME', 'ADVANCE_RENT')
                  and (:unrestricted or l.property_id in (:propertyIds))
                group by l.property_id, pr.name_en, pr.name_ar, pr.code
                """, p, (rs, i) -> new GlByProperty(uuid(rs, "property_id"), rs.getString("name_en"),
                rs.getString("name_ar"), rs.getString("code"), rs.getBigDecimal("income"),
                rs.getBigDecimal("deferred")));
    }

    // ------------------------------------------------------------------

    static UUID uuid(ResultSet rs, String col) throws SQLException {
        return rs.getObject(col, UUID.class);
    }

    static LocalDate date(ResultSet rs, String col) throws SQLException {
        java.sql.Date d = rs.getDate(col);
        return d == null ? null : d.toLocalDate();
    }

    static Long longOrNull(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }
}
