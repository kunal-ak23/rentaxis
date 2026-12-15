package com.datagami.rentaxis.core.service.portfolio;

import java.util.Map;

import static java.util.Map.entry;

/**
 * Every column that points at a property, a building or a unit, and what a safe
 * delete ({@link PortfolioDeletionService}) does with the rows behind it.
 *
 * <p>{@code PortfolioDeletionGraphIT} reads the live schema (every foreign key to
 * {@code properties}/{@code buildings}/{@code units}, and every column named
 * {@code *property_id}/{@code *building_id}/{@code *unit_id}) and fails when a
 * column is missing here or listed here but gone. A new table that names a
 * property therefore cannot ship until someone decides whether a delete removes
 * it, detaches it or is blocked by it.</p>
 */
public final class PortfolioDeletionGraph {

    private PortfolioDeletionGraph() {
    }

    public enum Handling {
        /** Hard-deleted by the service, in dependency order. */
        DELETE,
        /** Removed by the database's ON DELETE CASCADE when its parent goes. */
        CASCADE,
        /** Kept; the pointer is set null (by the service or by an ON DELETE SET NULL). */
        DETACH,
        /** Accounting or history: any row stops the delete (Archive instead). */
        BLOCK
    }

    /** {@code table.column} to its handling, with the reason. */
    public static final Map<String, Rule> RULES = Map.ofEntries(
            // The tree itself.
            entry("buildings.property_id", new Rule(Handling.DELETE, "the property's buildings")),
            entry("units.property_id", new Rule(Handling.DELETE, "the property's units")),
            entry("units.building_id", new Rule(Handling.DELETE, "the building's units")),
            // Contracts: drafts go (LeaseService.deleteDraftLease), anything else blocks.
            entry("leases.unit_id", new Rule(Handling.BLOCK, "non-DRAFT contracts block; DRAFT ones are deleted with their children")),
            // Set-up of the property.
            entry("parking_spots.property_id", new Rule(Handling.DELETE, "parking bays")),
            entry("parking_spots.attached_unit_id", new Rule(Handling.DETACH, "ON DELETE SET NULL: a bay outlives a deleted building's unit")),
            entry("parking_spot_building_scopes.building_id", new Rule(Handling.CASCADE, "bay-to-tower scope rows; a bay scoped only to a deleted tower is deactivated first")),
            entry("property_amenities.property_id", new Rule(Handling.DELETE, "amenities / facilities")),
            entry("amenity_building_scopes.building_id", new Rule(Handling.CASCADE, "amenity-to-tower scope rows; an amenity scoped only to a deleted tower is deactivated first")),
            entry("unit_listings.unit_id", new Rule(Handling.DELETE, "marketplace listings (media, amenities, interests cascade)")),
            entry("property_contacts.property_id", new Rule(Handling.DELETE, "property contacts")),
            entry("property_geo.property_id", new Rule(Handling.CASCADE, "map pin")),
            entry("rent_collection_settings.property_id", new Rule(Handling.DELETE, "per-property rent settings")),
            entry("rental_index_rates.property_id", new Rule(Handling.CASCADE, "rental index rates")),
            entry("rental_index_rates.building_id", new Rule(Handling.CASCADE, "rental index rates")),
            entry("rental_index_rates.source_unit_id", new Rule(Handling.DETACH, "ON DELETE SET NULL")),
            entry("gate_access_policies.property_id", new Rule(Handling.CASCADE, "gate access policy")),
            entry("gate_access_policies.building_id", new Rule(Handling.CASCADE, "gate access policy")),
            entry("guard_property_assignments.property_id", new Rule(Handling.CASCADE, "guard assignment")),
            entry("user_property_assignments.property_id", new Rule(Handling.CASCADE, "manager assignment")),
            entry("promoter_property.property_id", new Rule(Handling.CASCADE, "promoter assignment")),
            entry("promo_ad_properties.property_id", new Rule(Handling.CASCADE, "promotion targeting")),
            entry("gate_visitor_unit_registrations.unit_id", new Rule(Handling.CASCADE, "visitor-to-unit registration")),
            // Per-property accounts: unposted and unused ones are deleted (mappings first).
            entry("property_account_mappings.property_id", new Rule(Handling.DELETE, "AccountRole mappings, before their accounts")),
            entry("accounts.property_id", new Rule(Handling.DELETE, "per-property accounts; posted or in-use ones block")),
            // Kept rows that only name the target.
            entry("staff.property_id", new Rule(Handling.DETACH, "staff stay, unassigned")),
            entry("bank_accounts.property_id", new Rule(Handling.DETACH, "the bank account stays, organisation-wide")),
            entry("import_previews.property_id", new Rule(Handling.DETACH, "a staged import keeps its rows")),
            entry("import_previews.building_id", new Rule(Handling.DETACH, "a staged import keeps its rows")),
            entry("gate_visitor_profiles.last_unit_id", new Rule(Handling.DETACH, "no FK; a building's visitor keeps the profile")),
            // Accounting and history.
            entry("journal_entries.property_id", new Rule(Handling.BLOCK, "ledger")),
            entry("journal_entries.unit_id", new Rule(Handling.BLOCK, "ledger")),
            entry("journal_lines.property_id", new Rule(Handling.BLOCK, "ledger")),
            entry("journal_lines.unit_id", new Rule(Handling.BLOCK, "ledger")),
            entry("cheques.property_id", new Rule(Handling.BLOCK, "cheques other than a draft contract's DRAFT rows")),
            entry("cheques.unit_id", new Rule(Handling.BLOCK, "cheques other than a draft contract's DRAFT rows")),
            entry("tax_invoices.property_id", new Rule(Handling.BLOCK, "tax invoices")),
            entry("tax_invoices.unit_id", new Rule(Handling.BLOCK, "tax invoices")),
            entry("vat_tax_points.property_id", new Rule(Handling.BLOCK, "VAT")),
            entry("vat_tax_points.unit_id", new Rule(Handling.BLOCK, "VAT")),
            entry("vouchers.property_id", new Rule(Handling.BLOCK, "vouchers")),
            entry("vouchers.unit_id", new Rule(Handling.BLOCK, "vouchers")),
            entry("voucher_lines.property_id", new Rule(Handling.BLOCK, "vouchers")),
            entry("voucher_lines.unit_id", new Rule(Handling.BLOCK, "vouchers")),
            entry("voucher_line_splits.property_id", new Rule(Handling.BLOCK, "vouchers")),
            entry("penalty_assessments.property_id", new Rule(Handling.BLOCK, "penalties")),
            entry("bad_debt_write_offs.property_id", new Rule(Handling.BLOCK, "bad debts")),
            entry("ap_opening_items.property_id", new Rule(Handling.BLOCK, "supplier opening balances")),
            entry("maintenance_tickets.property_id", new Rule(Handling.BLOCK, "maintenance history")),
            entry("maintenance_tickets.unit_id", new Rule(Handling.BLOCK, "maintenance history")),
            entry("meetings.property_id", new Rule(Handling.BLOCK, "meeting history")),
            entry("meetings.unit_id", new Rule(Handling.BLOCK, "meeting history")),
            entry("booking_requests.property_id", new Rule(Handling.BLOCK, "booking history")),
            entry("booking_requests.unit_id", new Rule(Handling.BLOCK, "booking history")),
            entry("gate_passes.property_id", new Rule(Handling.BLOCK, "gate history")),
            entry("gate_passes.unit_id", new Rule(Handling.BLOCK, "gate history")),
            entry("gate_visitor_profiles.property_id", new Rule(Handling.BLOCK, "gate history"))
    );

    public record Rule(Handling handling, String why) {
    }
}
