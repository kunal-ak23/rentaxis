// src/lib/reports/catalog.ts
import { hasPermission, type Permission, type UserRole } from "../rbac";
import type { Label } from "../nav/types";

export type ReportFileFormat = "xlsx" | "pdf" | "csv";
export type ReportGroup = "registers" | "final";
/** The Accounting nav group a report sits in (the accountant's headings, 5 Dec 2026). */
export type ReportNavGroup = "receivable" | "payable" | "generalLedger" | "reports";

/**
 * One report the product can run. The Reports hub lists these; the Accounting
 * nav takes its report items from the entries with a `nav`
 * slot. `permission` is the page's own gate — the same key its route entry in
 * routeRegistry.ts carries (catalog.test.ts holds the two together).
 */
export interface ReportEntry {
    key: string;
    group: ReportGroup;
    title: Label;
    /** A key in the `Reports` namespace. */
    descKey: string;
    href: string;
    permission: Permission;
    /** The file formats the page exports. */
    formats: ReportFileFormat[];
    /** A property manager sees only their assigned properties on it (narrowed server-side). */
    pmScoped: boolean;
    /** Where the entry sits in the Accounting nav (`key` is the item id), or null when the nav lists it by hand. */
    nav: { group: ReportNavGroup; testId: string } | null;
}

const F = "/dashboard/finance";

const entry = (
    key: string, group: ReportGroup, title: Label, descKey: string, href: string, permission: Permission,
    formats: ReportFileFormat[], pmScoped: boolean, nav: ReportEntry["nav"],
): ReportEntry => ({ key, group, title, descKey, href, permission, formats, pmScoped, nav });

/** Every report, in the Accounting nav's order. */
export const REPORT_CATALOG: ReportEntry[] = [
    // Accounts Receivable
    entry("tenant-outstanding", "registers", { ns: "Reports", key: "tenantOutstanding" }, "descTenantOutstanding", `${F}/receivables/tenant-outstanding`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "receivable", testId: "sidebar-tenant-outstanding" }),
    entry("ar-ageing", "registers", { ns: "Reports", key: "arAgeing" }, "descArAgeing", `${F}/receivables/ageing`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "receivable", testId: "sidebar-ar-ageing" }),
    entry("unit-receivables", "registers", { ns: "Reports", key: "unitReceivables" }, "descUnitReceivables", `${F}/receivables/unit-wise`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "receivable", testId: "sidebar-unit-receivables" }),
    entry("cheque-bounces", "registers", { ns: "Reports", key: "chequeBounces" }, "descChequeBounces", `${F}/receivables/cheque-bounces`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "receivable", testId: "sidebar-cheque-bounces" }),
    entry("tenant-ledger", "registers", { ns: "Ledger", key: "tenantLedger" }, "descTenantLedger", `${F}/tenant-ledger`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "receivable", testId: "sidebar-tenant-ledger" }),
    // Accounts Payable
    entry("advances-paid", "registers", { ns: "Reports", key: "advancesPaid" }, "descAdvancesPaid", `${F}/payables/advances`,
        "canManagePayables", ["xlsx", "pdf", "csv"], false, { group: "payable", testId: "sidebar-advances-paid" }),
    // One supplier's payable ledger over a period (client request, Dec 2026); ties to the AP aging's balance.
    entry("supplier-ledger", "registers", { ns: "Reports", key: "supplierLedger" }, "descSupplierLedger", `${F}/payables/supplier-ledger`,
        "canManagePayables", ["xlsx", "pdf", "csv"], false, { group: "payable", testId: "sidebar-supplier-ledger" }),
    // General Ledger
    entry("general-ledger", "registers", { ns: "Ledger", key: "generalLedger" }, "descGeneralLedger", `${F}/general-ledger`,
        "canAccessFinance", ["csv"], false, { group: "generalLedger", testId: "sidebar-general-ledger" }),
    // The accountant's "Revenue recurring reconciliation": per contract, recognised and deferred against the GL.
    entry("revenue-recognition", "registers", { ns: "Reports", key: "revenueRecognition" }, "descRevenueRecognition", `${F}/revenue-recognition`,
        "canAccessFinance", ["xlsx", "pdf", "csv"], false, { group: "generalLedger", testId: "sidebar-revenue-recognition" }),
    // Reports
    // Every contract ever created, one row each (client accountant, 9 Dec 2026). A property manager sees their own buildings.
    entry("lease-dump", "registers", { ns: "Reports", key: "leaseDump" }, "descLeaseDump", `${F}/reports/lease-dump`,
        "canViewLeases", ["xlsx", "csv"], true, { group: "reports", testId: "sidebar-lease-dump" }),
    // One row per occupied unit on a day (client accountant, 14 Dec 2026). A property manager sees their own buildings.
    entry("rent-roll", "registers", { ns: "Reports", key: "rentRoll" }, "descRentRoll", `${F}/reports/rent-roll`,
        "canViewLeases", ["xlsx", "pdf", "csv"], true, { group: "reports", testId: "sidebar-rent-roll" }),
    // Contracts not being renewed, building-wise and month-wise (the client, 15 Dec 2026). A property manager sees their own buildings.
    entry("non-renewal", "registers", { ns: "Reports", key: "nonRenewal" }, "descNonRenewal", `${F}/reports/non-renewal`,
        "canViewLeases", ["xlsx", "pdf", "csv"], true, { group: "reports", testId: "sidebar-non-renewal" }),
    entry("trial-balance", "registers", { ns: "Ledger", key: "trialBalance" }, "descTrialBalance", `${F}/trial-balance`,
        "canAccessFinance", ["csv"], false, { group: "reports", testId: "sidebar-trial-balance" }),
    entry("company-pl", "final", { ns: "PropertyReports", key: "companyPl" }, "descCompanyPl", `${F}/reports/company-pl`,
        "canViewCompanyReports", ["pdf", "csv"], false, { group: "reports", testId: "sidebar-company-pl" }),
    entry("property-pl", "final", { ns: "PropertyReports", key: "propertyPl" }, "descPropertyPl", `${F}/reports/property-pl`,
        "canViewPropertyReports", ["pdf", "csv"], true, { group: "reports", testId: "sidebar-property-pl" }),
    entry("property-statement", "final", { ns: "PropertyReports", key: "propertyStatement" }, "descPropertyStatement", `${F}/reports/property-statement`,
        "canViewPropertyReports", ["pdf", "csv"], true, { group: "reports", testId: "sidebar-property-statement" }),
    entry("balance-sheet", "final", { ns: "PropertyReports", key: "balanceSheet" }, "descBalanceSheet", `${F}/reports/balance-sheet`,
        "canViewPropertyReports", ["pdf", "csv"], true, { group: "reports", testId: "sidebar-balance-sheet" }),
    entry("vat-return", "final", { ns: "PropertyReports", key: "vatReturn" }, "descVatReturn", `${F}/reports/vat-return`,
        "canViewVatReturn", ["pdf", "csv"], false, { group: "reports", testId: "sidebar-vat-return" }),
    // No nav item of its own: the Accounting nav lists the payables aging by hand, beside the other AP pages.
    entry("payables-aging", "final", { ns: "Payables", key: "aging" }, "descPayablesAging", `${F}/payables/aging`,
        "canViewPayablesAging", ["csv"], true, null),
];

/** The reports a role can open, in catalog order. */
export function visibleReports(role: UserRole | undefined): ReportEntry[] {
    return REPORT_CATALOG.filter(e => hasPermission(role, e.permission));
}

/** The Accounting nav items for one group, unfiltered — the nav filters by `allow`. */
export function catalogNavItems(group: ReportNavGroup): { id: string; href: string; label: Label; testId: string; allow: Permission }[] {
    return REPORT_CATALOG.flatMap(e => e.nav?.group === group
        ? [{ id: e.key, href: e.href, label: e.title, testId: e.nav.testId, allow: e.permission }]
        : []);
}

/** One catalog report as an Accounting nav item, for a group that interleaves reports with other pages. */
export function catalogNavItem(key: string): { id: string; href: string; label: Label; testId: string; allow: Permission } {
    const e = REPORT_CATALOG.find(r => r.key === key);
    if (!e?.nav) throw new Error(`No nav entry for report ${key}`);
    return { id: e.key, href: e.href, label: e.title, testId: e.nav.testId, allow: e.permission };
}
