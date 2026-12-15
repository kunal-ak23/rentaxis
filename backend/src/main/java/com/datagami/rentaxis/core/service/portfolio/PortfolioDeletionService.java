package com.datagami.rentaxis.core.service.portfolio;

import com.datagami.rentaxis.api.CallerIdentity;
import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO;
import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO.Blocker;
import com.datagami.rentaxis.api.dto.PortfolioDeleteCheckDTO.Count;
import com.datagami.rentaxis.api.dto.PortfolioDeleteResultDTO;
import com.datagami.rentaxis.api.exception.BusinessRuleViolationException;
import com.datagami.rentaxis.api.exception.DeleteBlockedException;
import com.datagami.rentaxis.api.exception.NotFoundException;
import com.datagami.rentaxis.core.service.LeaseService;
import com.datagami.rentaxis.core.tenant.TenantContextHolder;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Safe delete, archive and unarchive of a property or a building.
 *
 * <p><b>Delete</b> is a hard delete in one transaction, allowed only when nothing
 * accounting- or history-bearing hangs off the row ({@link PortfolioDeletionGraph}
 * classifies every table that points at a property, building or unit). With any
 * blocker it is a 409 ({@code property.deleteBlocked} / {@code building.deleteBlocked})
 * naming the blockers, and the client offers Archive. The ledger is never touched:
 * a journal line on the property is itself a blocker.</p>
 *
 * <p><b>Tenant isolation.</b> The target is resolved with an explicit
 * {@code tenant_id} predicate (another tenant's id is a 404), and every count,
 * update and delete below repeats {@code tenant_id = :t} on tables that carry it;
 * the rest are keyed only by ids that were themselves read under that predicate.
 * Nothing here relies on the Hibernate tenant filter.</p>
 *
 * <p>Admin-only (SUPER_ADMIN, TENANT_ADMIN) at the controllers.</p>
 */
@Service
public class PortfolioDeletionService {

    private static final Logger log = LoggerFactory.getLogger(PortfolioDeletionService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Stands in for an empty id list, so {@code in (:ids)} is valid SQL and matches nothing. */
    static final UUID NONE = new UUID(0L, 0L);

    /** Lease states that keep a unit in use: archiving under them is refused. */
    static final List<String> LIVE_LEASE_STATUSES = List.of("PENDING_SIGNATURE", "ACTIVE", "NOTICE_GIVEN", "ON_HOLD");

    public enum Kind { PROPERTY, BUILDING }

    private final NamedParameterJdbcTemplate jdbc;
    private final LeaseService leaseService;
    private final EntityManager entityManager;

    public PortfolioDeletionService(NamedParameterJdbcTemplate jdbc, LeaseService leaseService,
                                    EntityManager entityManager) {
        this.jdbc = jdbc;
        this.leaseService = leaseService;
        this.entityManager = entityManager;
    }

    // ------------------------------------------------------------------ check

    @Transactional(readOnly = true)
    public PortfolioDeleteCheckDTO check(Kind kind, UUID id) {
        Target t = resolve(kind, id, false);
        List<Blocker> blockers = blockers(t);
        return new PortfolioDeleteCheckDTO(kind.name(), t.id, t.nameEn, t.nameAr, t.archivedAt,
                blockers.isEmpty(), removes(t), blockers, archiveBlockers(t));
    }

    // ----------------------------------------------------------------- delete

    @Transactional
    public PortfolioDeleteResultDTO delete(Kind kind, UUID id) {
        // Locked: a second delete, an archive or a building added under the property
        // waits for this one rather than racing the checks below.
        Target t = resolve(kind, id, true);
        List<Blocker> blockers = blockers(t);
        if (!blockers.isEmpty()) {
            String code = kind == Kind.PROPERTY ? "property.deleteBlocked" : "building.deleteBlocked";
            throw new DeleteBlockedException(code, refusal(kind, t, blockers), blockers);
        }
        List<Count> removed = removes(t);

        // 1. Draft contracts, through the lease service's own draft delete: it knows
        //    their children (lines, draft cheques, rent-free periods, events, notes,
        //    attachments, documents) and refuses anything that is not a draft.
        for (UUID leaseId : t.draftLeaseIds) {
            leaseService.deleteDraftLease(leaseId);
        }
        entityManager.flush();
        entityManager.clear();

        MapSqlParameterSource p = t.params();
        // 2. Marketplace listings of the units (media, amenities, interests cascade).
        jdbc.update("delete from unit_listings where tenant_id = :t and unit_id in (:units)", p);
        // 3. Pointers without a foreign key, or kept rows that only name the target:
        //    detached, not deleted.
        jdbc.update("update gate_visitor_profiles set last_unit_id = null where tenant_id = :t and last_unit_id in (:units)", p);
        jdbc.update("update import_previews set building_id = null where tenant_id = :t and building_id in (:buildings)", p);
        if (kind == Kind.PROPERTY) {
            jdbc.update("update import_previews set property_id = null where tenant_id = :t and property_id = :p", p);
            jdbc.update("update staff set property_id = null where tenant_id = :t and property_id = :p", p);
            jdbc.update("update bank_accounts set property_id = null where tenant_id = :t and property_id = :p", p);
            // 4. The property's own set-up rows.
            jdbc.update("delete from parking_spots where tenant_id = :t and property_id = :p", p);
            jdbc.update("delete from property_amenities where tenant_id = :t and property_id = :p", p);
            jdbc.update("delete from property_contacts where tenant_id = :t and property_id = :p", p);
            jdbc.update("delete from rent_collection_settings where tenant_id = :t and property_id = :p", p);
        }
        if (kind == Kind.BUILDING) {
            // 4b. An amenity or bay scoped to this tower alone would, once its scope rows
            //     cascade away, read as "every tower" (FacilityService.visible). Deactivated
            //     first instead, so deleting a tower never widens who can book it.
            jdbc.update("update property_amenities a set active = false, updated_at = now() where " + AMENITY_ONLY_HERE, p);
            jdbc.update("update parking_spots b set active = false, updated_at = now() where " + BAY_ONLY_HERE, p);
        }
        // 5. Units (gate visitor registrations cascade; an attached bay of another
        //    building's property and a rental-index source unit are set null by their FKs).
        jdbc.update("delete from units where tenant_id = :t and id in (:units)", p);
        // 6. Buildings (amenity/parking scopes, gate policies, rental-index rates cascade).
        jdbc.update("delete from buildings where tenant_id = :t and id in (:buildings)", p);
        if (kind == Kind.PROPERTY) {
            // 7. Per-property accounts. Every one is unposted and unused here, or the
            //    blockers above would have refused. Mappings first: they hold the FK.
            jdbc.update("delete from property_account_mappings where tenant_id = :t and property_id = :p", p);
            jdbc.update("delete from bank_account_ledgers where account_id in (:accounts)", p);
            // Leaves before any parent of this property's own (none in the standard
            // chart, but a hand-made sub-group would hold the FK).
            for (int pass = 0; pass < 5; pass++) {
                int n = jdbc.update("""
                        delete from accounts a where a.tenant_id = :t and a.id in (:accounts)
                          and not exists (select 1 from accounts c where c.parent_id = a.id)
                        """, p);
                if (n == 0) break;
            }
            // 8. The property (geo, assignments, promoter/promo links, gate policies and
            //    rental-index rates cascade).
            jdbc.update("delete from properties where tenant_id = :t and id = :p", p);
        }

        audit(t, "DELETE", removed);
        log.info("Deleted {} {} ({}) of tenant {}: {}", kind, t.id, t.nameEn, t.tenantId, removed);
        return new PortfolioDeleteResultDTO(kind.name(), t.id, t.nameEn, removed);
    }

    // ---------------------------------------------------------------- archive

    @Transactional
    public PortfolioDeleteCheckDTO archive(Kind kind, UUID id) {
        Target t = resolve(kind, id, true);
        List<Count> archiveBlockers = archiveBlockers(t);
        if (!archiveBlockers.isEmpty()) {
            String what = kind == Kind.PROPERTY ? "property" : "building";
            long live = archiveBlockers.stream().filter(c -> c.key().equals("liveContracts")).mapToLong(Count::count).sum();
            long drafts = archiveBlockers.stream().filter(c -> c.key().equals("draftContracts")).mapToLong(Count::count).sum();
            throw new BusinessRuleViolationException(
                    "This " + what + " has " + live + " live and " + drafts + " draft contract(s). Terminate or close the"
                            + " live ones and delete the drafts before archiving it.",
                    what + ".archiveBlocked", Map.of("count", live + drafts, "live", live, "drafts", drafts));
        }
        if (t.archivedAt == null) {
            jdbc.update("update " + table(kind) + " set archived_at = now(), archived_by = :by where tenant_id = :t and id = :id",
                    t.params().addValue("by", CallerIdentity.callerId()).addValue("id", t.id));
            audit(t, "ARCHIVE", List.of());
        }
        return check(kind, id);
    }

    @Transactional
    public PortfolioDeleteCheckDTO unarchive(Kind kind, UUID id) {
        Target t = resolve(kind, id, true);
        if (t.archivedAt != null) {
            jdbc.update("update " + table(kind) + " set archived_at = null, archived_by = null where tenant_id = :t and id = :id",
                    t.params().addValue("id", t.id));
            audit(t, "UNARCHIVE", List.of());
        }
        return check(kind, id);
    }

    // ------------------------------------------------------------ the target

    /** The row and the ids hanging off it, all read under the caller's tenant. */
    record Target(Kind kind, UUID tenantId, UUID id, UUID propertyId, String nameEn, String nameAr, Instant archivedAt,
                  List<UUID> buildingIds, List<UUID> unitIds, List<UUID> leaseIds, List<UUID> draftLeaseIds,
                  List<UUID> accountIds) {

        MapSqlParameterSource params() {
            return new MapSqlParameterSource()
                    .addValue("t", tenantId)
                    // A building delete touches nothing keyed by its property.
                    .addValue("p", kind == Kind.PROPERTY ? propertyId : NONE)
                    .addValue("buildings", orNone(buildingIds))
                    .addValue("units", orNone(unitIds))
                    .addValue("leases", orNone(leaseIds))
                    .addValue("drafts", orNone(draftLeaseIds))
                    .addValue("accounts", orNone(accountIds));
        }
    }

    private static List<UUID> orNone(List<UUID> ids) {
        return ids.isEmpty() ? List.of(NONE) : ids;
    }

    private Target resolve(Kind kind, UUID id, boolean lock) {
        UUID tenantId = TenantContextHolder.getTenantId();
        if (tenantId == null) {
            throw new BusinessRuleViolationException("Select an organisation first");
        }
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("id", id).addValue("t", tenantId);
        String forUpdate = lock ? " for update" : "";
        List<Map<String, Object>> rows = kind == Kind.PROPERTY
                ? jdbc.queryForList("select id, id as property_id, name_en, name_ar, archived_at from properties"
                        + " where id = :id and tenant_id = :t" + forUpdate, p)
                : jdbc.queryForList("select id, property_id, name_en, name_ar, archived_at from buildings"
                        + " where id = :id and tenant_id = :t" + forUpdate, p);
        if (rows.isEmpty()) {
            throw new NotFoundException(kind == Kind.PROPERTY ? "Property not found" : "Building not found");
        }
        Map<String, Object> row = rows.get(0);
        UUID propertyId = (UUID) row.get("property_id");
        p.addValue("p", propertyId);

        List<UUID> buildings = kind == Kind.PROPERTY
                ? ids("select id from buildings where tenant_id = :t and property_id = :p", p)
                : List.of(id);
        List<UUID> units = kind == Kind.PROPERTY
                ? ids("select id from units where tenant_id = :t and property_id = :p", p)
                : ids("select id from units where tenant_id = :t and building_id = :id", p);
        p.addValue("units", orNone(units));
        List<UUID> leases = ids("select id from leases where tenant_id = :t and unit_id in (:units)", p);
        List<UUID> drafts = ids("select id from leases where tenant_id = :t and unit_id in (:units) and status = 'DRAFT'", p);
        List<UUID> accounts = kind == Kind.PROPERTY
                ? ids("select id from accounts where tenant_id = :t and property_id = :p", p)
                : List.of();
        Timestamp archived = (Timestamp) row.get("archived_at");
        return new Target(kind, tenantId, id, propertyId, (String) row.get("name_en"), (String) row.get("name_ar"),
                archived == null ? null : archived.toInstant(), buildings, units, leases, drafts, accounts);
    }

    private List<UUID> ids(String sql, MapSqlParameterSource p) {
        return jdbc.queryForList(sql, p, UUID.class);
    }

    private long count(String sql, MapSqlParameterSource p) {
        Long n = jdbc.queryForObject(sql, p, Long.class);
        return n == null ? 0 : n;
    }

    /**
     * What stops an archive: a live contract (its rent would go on under a hidden
     * property) or a draft (it could still be posted onto one). Drafts are refused
     * rather than deleted on archive: deleting is the Delete button's job.
     */
    private List<Count> archiveBlockers(Target t) {
        MapSqlParameterSource p = t.params().addValue("live", LIVE_LEASE_STATUSES);
        List<Count> out = new ArrayList<>();
        long live = count("select count(*) from leases where tenant_id = :t and unit_id in (:units) and status in (:live)", p);
        if (live > 0) out.add(new Count("liveContracts", live));
        if (!t.draftLeaseIds.isEmpty()) out.add(new Count("draftContracts", t.draftLeaseIds.size()));
        return out;
    }

    // ------------------------------------------------------- what is removed

    private List<Count> removes(Target t) {
        MapSqlParameterSource p = t.params();
        Map<String, Long> m = new LinkedHashMap<>();
        if (t.kind == Kind.PROPERTY) {
            m.put("buildings", (long) t.buildingIds.size());
        }
        m.put("units", (long) t.unitIds.size());
        if (t.kind == Kind.PROPERTY) {
            m.put("parkingBays", count("select count(*) from parking_spots where tenant_id = :t and property_id = :p", p));
            m.put("amenities", count("select count(*) from property_amenities where tenant_id = :t and property_id = :p", p));
        }
        m.put("listings", count("select count(*) from unit_listings where tenant_id = :t and unit_id in (:units)", p));
        m.put("draftContracts", (long) t.draftLeaseIds.size());
        m.put("draftCheques", count("select count(*) from cheques where tenant_id = :t and lease_id in (:drafts) and status = 'DRAFT'", p));
        m.put("documents", count("select count(*) from lease_attachments where lease_id in (:drafts)", p)
                + count("select count(*) from lease_documents where lease_id in (:drafts)", p)
                + count("select count(*) from unit_listing_media m join unit_listings l on l.id = m.listing_id"
                        + " where l.tenant_id = :t and l.unit_id in (:units)", p));
        if (t.kind == Kind.PROPERTY) {
            m.put("contacts", count("select count(*) from property_contacts where tenant_id = :t and property_id = :p", p));
            m.put("accounts", (long) t.accountIds.size());
            m.put("assignments",
                    count("select count(*) from user_property_assignments where property_id = :p", p)
                    + count("select count(*) from guard_property_assignments where tenant_id = :t and property_id = :p", p)
                    + count("select count(*) from promoter_property where tenant_id = :t and property_id = :p", p)
                    + count("select count(*) from promo_ad_properties where tenant_id = :t and property_id = :p", p));
            m.put("settings",
                    count("select count(*) from rent_collection_settings where tenant_id = :t and property_id = :p", p)
                    + count("select count(*) from property_geo where tenant_id = :t and property_id = :p", p)
                    + count("select count(*) from rental_index_rates where tenant_id = :t and property_id = :p", p)
                    + count("select count(*) from gate_access_policies where tenant_id = :t and property_id = :p", p));
        } else {
            m.put("amenitiesDeactivated", count("select count(*) from property_amenities a where " + AMENITY_ONLY_HERE, p));
            m.put("parkingBaysDeactivated", count("select count(*) from parking_spots b where " + BAY_ONLY_HERE, p));
            m.put("settings",
                    count("select count(*) from rental_index_rates where tenant_id = :t and building_id in (:buildings)", p)
                    + count("select count(*) from gate_access_policies where tenant_id = :t and building_id in (:buildings)", p));
        }
        List<Count> out = new ArrayList<>();
        m.forEach((k, v) -> {
            if (v > 0) out.add(new Count(k, v));
        });
        return out;
    }

    // ------------------------------------------------------------- blockers

    /**
     * Everything accounting- or history-bearing on the target, each with its count
     * and a plain reason. Package-private for the deletion-graph IT.
     */
    List<Blocker> blockers(Target t) {
        MapSqlParameterSource p = t.params();
        List<Blocker> out = new ArrayList<>();
        add(out, "contracts", "select count(*) from leases where tenant_id = :t and unit_id in (:units) and status <> 'DRAFT'", p,
                "Contracts that were sent, posted, active, expired or terminated are part of the accounting history.");
        add(out, "journalEntries", """
                select count(*) from journal_entries where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                """, p, "Journal entries are posted to it. The ledger is never deleted; it can only be reversed.");
        add(out, "journalLines", """
                select count(*) from journal_lines where tenant_id = :t
                  and (property_id = :p or unit_id in (:units)
                       or account_id in (:accounts) or contra_account_id in (:accounts))
                """, p, "Journal lines carry its property or unit dimension, or post to its accounts.");
        add(out, "postedAccounts", """
                select count(*) from accounts a where a.tenant_id = :t and a.id in (:accounts)
                  and exists (select 1 from journal_lines l where l.tenant_id = :t
                              and (l.account_id = a.id or l.contra_account_id = a.id))
                """, p, "Its own ledger accounts have postings.");
        add(out, "accountsInUse", ACCOUNTS_IN_USE, p,
                "Its own ledger accounts are used by contracts, vouchers, payments or settings elsewhere.");
        add(out, "cheques", """
                select count(*) from cheques where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                  and not (status = 'DRAFT' and lease_id in (:drafts))
                """, p, "Cheques were registered against it.");
        add(out, "invoices", """
                select count(*) from tax_invoices where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                """, p, "Tax invoices were issued for it.");
        add(out, "vatTaxPoints", """
                select count(*) from vat_tax_points where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                """, p, "VAT tax points were recorded for it.");
        add(out, "vouchers", """
                select count(*) from vouchers v where v.tenant_id = :t
                  and (v.property_id = :p or v.unit_id in (:units) or v.payment_account_id in (:accounts)
                       or exists (select 1 from voucher_lines l where l.voucher_id = v.id
                                  and (l.property_id = :p or l.unit_id in (:units) or l.account_id in (:accounts)
                                       or exists (select 1 from voucher_line_splits s
                                                  where s.voucher_line_id = l.id and s.property_id = :p))))
                """, p, "Vouchers (receipts, payments, invoices, journal vouchers) name it.");
        add(out, "settlements", "select count(*) from lease_settlements where lease_id in (:leases)", p,
                "Contract settlements were made on it.");
        add(out, "nocRequests", "select count(*) from noc_requests where lease_id in (:leases)", p,
                "NOC requests were raised on its contracts.");
        add(out, "contractHistory", """
                select (select count(*) from lease_addenda where lease_id in (:leases))
                     + (select count(*) from lease_assignments where lease_id in (:leases))
                     + (select count(*) from recognition_entries where lease_id in (:leases))
                     + (select count(*) from rent_segments where lease_id in (:leases))
                     + (select count(*) from renewal_opportunities where lease_id in (:leases))
                """, p, "Its contracts have addenda, assignments, renewals or revenue recognition.");
        add(out, "penalties", """
                select count(*) from penalty_assessments where tenant_id = :t
                  and (property_id = :p or lease_id in (:leases))
                """, p, "Penalties were assessed on it.");
        add(out, "badDebts", """
                select count(*) from bad_debt_write_offs where tenant_id = :t
                  and (property_id = :p or lease_id in (:leases))
                """, p, "Bad debts were written off on it.");
        add(out, "apOpeningItems", "select count(*) from ap_opening_items where tenant_id = :t and property_id = :p", p,
                "Supplier opening balances name it.");
        add(out, "maintenanceTickets", """
                select count(*) from maintenance_tickets where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                """, p, "Maintenance tickets were raised on it.");
        add(out, "meetings", """
                select count(*) from meetings where tenant_id = :t
                  and (property_id = :p or unit_id in (:units) or lease_id in (:leases))
                """, p, "Meetings were booked on it.");
        add(out, "bookings", """
                select count(*) from booking_requests where tenant_id = :t
                  and (property_id = :p or unit_id in (:units))
                """, p, "Amenity or parking bookings were requested on it.");
        add(out, "gatePasses", """
                select count(*) from gate_passes where tenant_id = :t
                  and (property_id = :p or unit_id in (:units))
                """, p, "Gate passes were issued for it.");
        add(out, "gateVisitors", "select count(*) from gate_visitor_profiles where tenant_id = :t and property_id = :p", p,
                "Gate visitor records name it.");
        return out;
    }

    /**
     * This property's accounts that something other than its own deletable rows
     * still points at. Draft contracts' lines and the property's own mappings and
     * bank-leaf links go with the delete; everything else keeps the account.
     */
    private static final String ACCOUNTS_IN_USE = """
            select count(*) from accounts a where a.tenant_id = :t and a.id in (:accounts) and (
                 exists (select 1 from accounts c where c.parent_id = a.id and c.id not in (:accounts))
              or exists (select 1 from cheques x where x.debit_account_id = a.id
                                                    and not (x.status = 'DRAFT' and x.lease_id in (:drafts)))
              or exists (select 1 from issued_cheques x where x.bank_account_id = a.id)
              or exists (select 1 from lease_lines x where x.credit_account_id = a.id and x.lease_id not in (:drafts))
              or exists (select 1 from lease_settlement_deductions x where x.account_id = a.id)
              or exists (select 1 from lease_settlements x where x.refund_bank_account_id = a.id)
              or exists (select 1 from leases x where (x.income_account_id = a.id or x.receivable_account_id = a.id)
                                                  and x.id not in (:drafts))
              or exists (select 1 from payment_runs x where x.payment_account_id = a.id)
              or exists (select 1 from penalty_assessments x where x.income_account_id = a.id)
              or exists (select 1 from property_account_mappings x where x.account_id = a.id and x.property_id <> :p)
              or exists (select 1 from property_account_template_rows x where x.parent_account_id = a.id)
              or exists (select 1 from rent_segments x where x.deferral_account_id = a.id or x.income_account_id = a.id)
              or exists (select 1 from tenant_default_account_mappings x where x.account_id = a.id)
              or exists (select 1 from tenant_gateway_configs x where x.settlement_account_id = a.id)
              or exists (select 1 from voucher_lines x where x.account_id = a.id)
              or exists (select 1 from vouchers x where x.payment_account_id = a.id)
              or exists (select 1 from parking_spots x where x.income_account_id = a.id and x.property_id <> :p)
              or exists (select 1 from property_amenities x where x.income_account_id = a.id and x.property_id <> :p))
            """;

    /**
     * Active amenities whose every scope row names a building being deleted: with those
     * rows gone ("no scope rows = all towers") they would open to the whole property.
     */
    static final String AMENITY_ONLY_HERE = """
            a.tenant_id = :t and a.active
              and exists (select 1 from amenity_building_scopes s where s.amenity_id = a.id and s.building_id in (:buildings))
              and not exists (select 1 from amenity_building_scopes s where s.amenity_id = a.id
                              and s.building_id not in (:buildings))
            """;

    /** The same for parking bays and their tower scopes. */
    static final String BAY_ONLY_HERE = """
            b.tenant_id = :t and b.active
              and exists (select 1 from parking_spot_building_scopes s where s.parking_spot_id = b.id
                          and s.building_id in (:buildings))
              and not exists (select 1 from parking_spot_building_scopes s where s.parking_spot_id = b.id
                              and s.building_id not in (:buildings))
            """;

    private void add(List<Blocker> out, String key, String sql, MapSqlParameterSource p, String reason) {
        long n = count(sql, p);
        if (n > 0) out.add(new Blocker(key, n, reason));
    }

    private static String refusal(Kind kind, Target t, List<Blocker> blockers) {
        StringBuilder sb = new StringBuilder("Can't delete ").append(t.nameEn).append(": ");
        for (int i = 0; i < blockers.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(blockers.get(i).count()).append(' ').append(blockers.get(i).key());
        }
        return sb.append(". You can archive the ").append(kind == Kind.PROPERTY ? "property" : "building")
                .append(" instead.").toString();
    }

    private static String table(Kind kind) {
        return kind == Kind.PROPERTY ? "properties" : "buildings";
    }

    // ---------------------------------------------------------------- audit

    private void audit(Target t, String action, Collection<Count> counts) {
        Map<String, Long> m = new LinkedHashMap<>();
        counts.forEach(c -> m.put(c.key(), c.count()));
        String json;
        try {
            json = JSON.writeValueAsString(m);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("""
                insert into portfolio_audit_log
                  (id, tenant_id, entity_type, entity_id, entity_name, action, counts, performed_by, performed_by_role, performed_at)
                values (:id, :t, :type, :entity, :name, :action, cast(:counts as jsonb), :by, :role, now())
                """, new MapSqlParameterSource()
                .addValue("id", UUID.randomUUID())
                .addValue("t", t.tenantId)
                .addValue("type", t.kind.name())
                .addValue("entity", t.id)
                .addValue("name", t.nameEn)
                .addValue("action", action)
                .addValue("counts", json)
                .addValue("by", CallerIdentity.callerId())
                .addValue("role", CallerIdentity.callerRole()));
    }
}
