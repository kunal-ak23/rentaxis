// src/lib/nav/__tests__/rbacParity.test.ts
import { describe, expect, it } from "vitest";
import type { UserRole } from "../../rbac";
import { buildNav, flattenNav } from "../navModel";
import { canonicalHref } from "../routeMap";
import { LEGACY_NAV } from "./legacyNav.fixture";

/** Always in the top header for every signed-in user (Help moved there from the sidebar). */
const HEADER = ["/dashboard/help", "/dashboard/notifications", "/dashboard/profile"];

/** Destinations that are new, each justified by a page the role could already reach. */
const NEW_DESTINATIONS: Record<string, string> = {
    "/dashboard/settings?section=organisation": "/dashboard/settings?section=payments",
    "/dashboard/collections?tab=due": "/dashboard/finance/cheques",
    "/dashboard/collections?tab=overdue": "/dashboard/finance/cheques",
    // Journal Entries › Credit Note: the page was already one click away on Vouchers (same canManageVouchers gate).
    "/dashboard/finance/vouchers/credit-note": "/dashboard/finance/vouchers",
    // Receivables › Tenant credit note: a voucher page under the same canManageVouchers gate as Vouchers.
    "/dashboard/finance/vouchers/tenant-credit-note": "/dashboard/finance/vouchers",
    // SUPER_ADMIN keeps /superadmin/users too; Settings › Users & staff embeds that same component.
    "/dashboard/settings?section=users": "/superadmin/users",
    // Promoter API keys: a super-admin-only page beside Users, behind the same gate as Organisations (canManageTenants).
    "/superadmin/api-keys": "/superadmin/tenants",
    // Tutorial 19: the Accountant reads Bank Accounts (BankAccountController's GETs) — the
    // accounts their bank reconciliation already works on; edit stays the admin's.
    "/dashboard/finance/bank-accounts": "/dashboard/finance/bank-reconciliation",
    // Scale #16/#17: the renewal season queue works the same contracts as the list, under its gate (canViewLeases).
    "/dashboard/leases/renewals": "/dashboard/leases",
    // Final settlement brief (4 Dec 2026): NOC requests are the contracts' NOC panels in one list, under the same gate.
    "/dashboard/leases/noc": "/dashboard/leases",
    // Client item B1: contract files by handover stage, the same posted contracts as the list, under its gate (canViewLeases).
    "/dashboard/leases/handover": "/dashboard/leases",
    // Premium tenant ratings (flag RENTER_RATING, staff roles): a portfolio view of the tenants the role already reads.
    "/dashboard/renter-ratings": "/dashboard/renters",
    // The Reports hub lists pages the role already had (canViewReportsHub = the union of the catalog's gates).
    "/dashboard/reports": "/dashboard/finance/reports/property-pl",
    // The accountant's list (5 Dec 2026). The voucher forms were one click away on Vouchers (same canManageVouchers gate);
    // the debit note posts the contract journal voucher the finance roles already post from the contract page.
    "/dashboard/finance/vouchers/purchase-invoice": "/dashboard/finance/vouchers",
    "/dashboard/finance/vouchers/payment": "/dashboard/finance/vouchers",
    "/dashboard/finance/vouchers/debit-note": "/dashboard/finance/vouchers",
    // Cash receipt opens the cheque register's own "Cash receipt" dialog; Upcoming PDCs is the Post-dated pill.
    "/dashboard/collections?receive=1&tab=all": "/dashboard/finance/cheques",
    // The receivables reports read the same ledger as the Tenant Ledger, under its gate (canAccessFinance).
    "/dashboard/finance/receivables/tenant-outstanding": "/dashboard/finance/tenant-ledger",
    "/dashboard/finance/receivables/ageing": "/dashboard/finance/tenant-ledger",
    "/dashboard/finance/receivables/unit-wise": "/dashboard/finance/tenant-ledger",
    "/dashboard/finance/receivables/cheque-bounces": "/dashboard/finance/tenant-ledger",
    // Lease Dump lists the contracts the Contracts list already shows, under its gate (canViewLeases); a manager is narrowed server-side.
    "/dashboard/finance/reports/lease-dump": "/dashboard/leases",
    // Rent Roll lists the occupied units and their contracts, under the same gate (canViewLeases).
    "/dashboard/finance/reports/rent-roll": "/dashboard/leases",
    "/dashboard/finance/reports/non-renewal": "/dashboard/leases",
    // Advance Paid lists the advances the payables aging and the vendor pages already show (canManagePayables).
    "/dashboard/finance/payables/advances": "/dashboard/finance/payables/payment-runs",
    // Supplier Ledger reads one vendor's payable leaf, which the vendor page's statement already prints (canManagePayables).
    "/dashboard/finance/payables/supplier-ledger": "/dashboard/finance/payables/payment-runs",
    // Revenue recognition reconciliation reads the rental income and advance rent leaves the General Ledger shows,
    // under its gate (canAccessFinance).
    "/dashboard/finance/revenue-recognition": "/dashboard/finance/general-ledger",
    // Masters › Customer master: the tenants list the accountant reads (RenterController GETs, route canViewLeases).
    "/dashboard/renters": "/dashboard/leases",
};

/**
 * A tenant admin's "Users" link used to open /superadmin/users; the same
 * component now lives in Settings › Users & staff. Same screen, same gate
 * (canManageUsers), so the two are one destination for parity.
 */
function canonical(href: string, role: UserRole): string {
    if (href === "/superadmin/users" && role !== "SUPER_ADMIN") return canonicalHref("/dashboard/settings?section=users");
    return canonicalHref(href);
}

/**
 * Destinations a role deliberately no longer has. Break-it R3 portal3 F10: the
 * renter's Home linked to the staff dashboard (/dashboard), whose summary calls
 * refuse a renter; it now opens the renter home, which they already had.
 */
const REMOVED: Partial<Record<UserRole, string[]>> = {
    RENTER: ["/dashboard"],
    // Bug 25: a guard's Home is the gate desk; the staff dashboard refuses a guard.
    SECURITY_GUARD: ["/dashboard"],
};

/**
 * Bug 25 (tutorial 25): the gate-pass web screens are new destinations, each
 * opened to exactly the roles its endpoints admit (see rbac.ts's gate-pass keys).
 * None of them follows the GATEPASS flag (ruling 2026-09-25, as the report).
 */
const GATEPASS_SCREENS: Partial<Record<UserRole, string[]>> = {
    SUPER_ADMIN: ["/dashboard/gatepass/approvals", "/dashboard/gatepass/settings"],
    TENANT_ADMIN: ["/dashboard/gatepass/approvals", "/dashboard/gatepass/settings"],
    PROPERTY_MANAGER: ["/dashboard/gatepass/approvals", "/dashboard/gatepass/settings"],
    RENTER: ["/dashboard/renter-portal/gate-passes"],
    SECURITY_GUARD: ["/dashboard/gatepass/gate", "/dashboard/gatepass/approvals"],
};
// Role-gated only, like the report (ruling 2026-09-25): the same set with every flag off.
const GATEPASS_UNFLAGGED = GATEPASS_SCREENS;
/**
 * PROMOTER is a new role with no legacy sidebar, so everything it reaches is new:
 * the promoter portal (plus the header's help, notifications and profile, which
 * every role has). Nothing else.
 */
const NEW_ROLE_SCREENS: Partial<Record<UserRole, string[]>> = {
    PROMOTER: ["/dashboard/promoter"],
};
/**
 * Tenant ratings entry follows canViewRenterRatings (the endpoints' own role set), not the operations
 * gate, so the accountant, who has no Tenants/Properties entry, reaches it too (flag RENTER_RATING).
 */
const RATING_SCREENS: Partial<Record<UserRole, string[]>> = {
    ACCOUNTANT: ["/dashboard/renter-ratings"],
};
const kept = (role: UserRole) => (h: string) => !(REMOVED[role] ?? []).includes(h);

const pathOnly = (h: string) => h.split("?")[0];
const HUBS = new Set(["/dashboard/settings", "/dashboard/collections"]);

function reachable(role: UserRole, isEnabled: (f: string) => boolean = () => true): Set<string> {
    const rail = buildNav({ role, isEnabled, tenantSlug: "acme", booksLive: false });
    return new Set([...flattenNav(rail), ...HEADER].map(h => canonical(h.split("#")[0], role)));
}

const ROLES = Object.keys(LEGACY_NAV) as UserRole[];

describe("RBAC parity — every role reaches exactly what it reached before", () => {
    it.each(ROLES)("%s loses nothing", role => {
        const before = new Set([...LEGACY_NAV[role], ...HEADER].map(h => canonical(h, role)));
        const after = reachable(role);
        expect([...before].filter(kept(role)).filter(h => !after.has(h))).toEqual([]);
    });

    it.each(ROLES)("%s gains nothing", role => {
        const before = new Set([...LEGACY_NAV[role], ...HEADER].map(h => canonical(h, role)));
        const beforePaths = new Set([...before].map(pathOnly));
        const gained = [...reachable(role)].filter(h => {
            if (before.has(h)) return false;
            if ((GATEPASS_SCREENS[role] ?? []).includes(h)) return false;
            if ((NEW_ROLE_SCREENS[role] ?? []).includes(h)) return false;
            if ((RATING_SCREENS[role] ?? []).includes(h)) return false;
            const why = NEW_DESTINATIONS[h];
            if (why && before.has(canonical(why, role))) return false;
            // A saved view is a filter on a page the role already had (not a hub, where the query IS the page).
            if (!HUBS.has(pathOnly(h)) && beforePaths.has(pathOnly(h))) return false;
            return true;
        });
        expect(gained).toEqual([]);
    });
});

/**
 * PR #363 R1 (P3): the same parity with every tenant feature flag OFF. The old
 * sidebar gated Listings (and the renter's marketplace link) on LISTINGS and
 * Meetings on MEETINGS; Gate pass was role-only and stays so.
 */
const FLAG_GATED = new Set(["/dashboard/listings", "/dashboard/meetings", "/marketplace/acme"]);

describe("RBAC parity with every feature flag off", () => {
    it.each(ROLES)("%s reaches the same destinations as the old sidebar did", role => {
        const before = new Set([...LEGACY_NAV[role].filter(h => !FLAG_GATED.has(h)), ...HEADER].map(h => canonical(h, role)));
        const after = reachable(role, () => false);
        expect([...before].filter(kept(role)).filter(h => !after.has(h)), "lost").toEqual([]);
        const beforePaths = new Set([...before].map(pathOnly));
        const gained = [...after].filter(h => {
            if (before.has(h)) return false;
            if ((GATEPASS_UNFLAGGED[role] ?? []).includes(h)) return false;
            if ((NEW_ROLE_SCREENS[role] ?? []).includes(h)) return false;
            const why = NEW_DESTINATIONS[h];
            if (why && before.has(canonical(why, role))) return false;
            // Same rule as above: a saved view filters a page the role already had (PR 3's Leasing views).
            return !(!HUBS.has(pathOnly(h)) && beforePaths.has(pathOnly(h)));
        });
        expect(gained, "gained").toEqual([]);
    });
});
