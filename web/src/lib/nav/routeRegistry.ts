// src/lib/nav/routeRegistry.ts
import { hasPermission, type Permission, type UserRole } from "../rbac";
import { buildCollectionsTabs } from "./collectionsModel";
import { buildSettingsSections } from "./settingsModel";

export type RouteAllow = "authenticated" | Permission | ((role: UserRole) => boolean);
export interface RouteEntry { path: string; allow: RouteAllow; flag?: "LISTINGS" | "MEETINGS" | "GATEPASS" | "RENTER_RATING" }

const r = (path: string, allow: RouteAllow, flag?: RouteEntry["flag"]): RouteEntry => ({ path, allow, ...(flag ? { flag } : {}) });
const D = "/dashboard";
const F = "/dashboard/finance";

/**
 * Since break round 1 (F8) the layout enforces these rules on every page, so
 * each entry must admit every role the page itself serves — not just the
 * roles its nav link is shown to. Tickets: staff read the paged list, a
 * maintenance-team TENANT_USER works their assigned tickets, a renter follows
 * their own (tickets/page.tsx S16-02/S16-03).
 */
const propertyReadAllow = (role: UserRole) => hasPermission(role, "canViewProperties") || role === "ACCOUNTANT";
const ticketsAllow = (role: UserRole) =>
    hasPermission(role, "canViewProperties") || role === "ACCOUNTANT" || role === "TENANT_USER" || role === "RENTER";

/**
 * Every live dashboard/superadmin page and who should be able to reach it —
 * the Playwright sweep's route list and the filesystem guard's source of
 * truth. A moved page is NOT listed here; it is a `from` in routeMap.ts.
 */
export const DASHBOARD_ROUTES: RouteEntry[] = [
    r(D, "authenticated"), r(`${D}/help`, "authenticated"), r(`${D}/help/[slug]`, "authenticated"), r(`${D}/help/videos`, "authenticated"),
    r(`${D}/notifications`, "authenticated"), r(`${D}/profile`, "authenticated"),
    // Home › Daily Activities › View all: GET /dashboard/activities admits the summary's roles.
    r(`${D}/activities`, "canViewDashboardSummary"),
    // ACCOUNTANT reads properties and renters (PropertyController / RenterController
    // GETs admit it); the pages render read-only for that role.
    r(`${D}/properties`, propertyReadAllow), r(`${D}/properties/[id]`, propertyReadAllow), r(`${D}/properties/[id]/units`, propertyReadAllow),
    r(`${D}/renters`, "canViewLeases"), r(`${D}/renters/[id]`, "canViewLeases"),
    r(`${D}/renter-ratings`, "canViewRenterRatings", "RENTER_RATING"),
    r(`${D}/leases`, "canViewLeases"), r(`${D}/leases/[id]`, "canViewLeases"), r(`${D}/leases/renewals`, "canViewLeases"), r(`${D}/leases/noc`, "canViewLeases"),
    r(`${D}/leases/handover`, "canViewLeases"),
    r(`${D}/leases/[id]/terminate`, "canPreviewTermination"), r(`${D}/leases/[id]/settlement`, "canViewSettlement"),
    r(`${D}/listings`, "canViewProperties", "LISTINGS"), r(`${D}/listings/[id]`, "canViewProperties", "LISTINGS"),
    r(`${D}/tickets`, ticketsAllow), r(`${D}/tickets/[id]`, ticketsAllow), r(`${D}/tickets/reports`, "canViewProperties"),
    // A renter books and follows their own meetings here (renter nav, renter portal links).
    r(`${D}/meetings`, "canCreateMeetings", "MEETINGS"), r(`${D}/meetings/[id]`, "canCreateMeetings", "MEETINGS"),
    // Role-gated only, like its nav link: the GATEPASS flag is not enforced (ruling 2026-09-25).
    r(`${D}/gatepass`, "canViewGatePassReport"),
    // The working gate-pass screens: role-gated only, like the report (ruling 2026-09-25).
    r(`${D}/gatepass/approvals`, "canApproveGatePasses"),
    r(`${D}/gatepass/gate`, "canWorkGate"),
    r(`${D}/gatepass/settings`, "canManageGatePolicy"),
    r(`${D}/renter-portal/gate-passes`, "canRequestGatePasses"),
    r(`${D}/bookings`, "canManageFacilities"), r(`${D}/promotions`, "canManagePromotions"),
    // The promoter's own portal: PROMOTER only (its endpoints are hasRole('PROMOTER')).
    r(`${D}/promoter`, "canUsePromoterPortal"),
    r(`${D}/promoter/developer`, "canUsePromoterPortal"),
    r(`${D}/staff`, "canAccessFinanceOps"),
    r(`${D}/settings`, role => buildSettingsSections(role).length > 0),
    r(`${F}/accounts`, "canAccessFinance"), r(`${F}/journals`, "canAccessFinance"), r(`${F}/journals/new`, "canPostJournals"),
    r(`${F}/journals/[id]`, "canAccessFinance"), r(`${F}/general-ledger`, "canAccessFinance"),
    r(`${F}/tenant-ledger`, "canAccessFinance"), r(`${F}/trial-balance`, "canAccessFinance"),
    r(`${F}/vouchers`, "canManageVouchers"), r(`${F}/vouchers/payment`, "canManageVouchers"),
    r(`${F}/vouchers/credit-note`, "canManageVouchers"), r(`${F}/vouchers/purchase-invoice`, "canManageVouchers"),
    r(`${F}/vouchers/purchase-invoice/batch`, "canManageVouchers"),
    // Debit note: picks a contract and posts the contract journal voucher (PenaltyAssessmentController: finance roles).
    r(`${F}/vouchers/debit-note`, "canManageVouchers"),
    // The accountant's receivables reports (FinanceRegister roles: SUPER_ADMIN, TENANT_ADMIN, ACCOUNTANT).
    r(`${F}/receivables/tenant-outstanding`, "canAccessFinance"), r(`${F}/receivables/ageing`, "canAccessFinance"),
    r(`${F}/receivables/unit-wise`, "canAccessFinance"), r(`${F}/receivables/cheque-bounces`, "canAccessFinance"),
    r(`${F}/payables/advances`, "canManagePayables"),
    r(`${F}/payables/supplier-ledger`, "canManagePayables"),
    // General Ledger › Revenue recognition reconciliation (RevenueRecognitionReportController: finance roles).
    r(`${F}/revenue-recognition`, "canAccessFinance"),
    // Lease Dump: LeaseDumpReportController admits the lease readers; a property manager is narrowed to their buildings.
    r(`${F}/reports/lease-dump`, "canViewLeases"),
    // Rent Roll: RentRollReportController admits the same lease readers; a property manager is narrowed to their buildings.
    r(`${F}/reports/rent-roll`, "canViewLeases"),
    // Non-renewal: NonRenewalReportController admits the Rent Roll's lease readers; a property manager is narrowed to their buildings.
    r(`${F}/reports/non-renewal`, "canViewLeases"),
    // Tenant credit note: picks a contract and posts an SCN (TenantCreditNoteController: the voucher roles).
    r(`${F}/vouchers/tenant-credit-note`, "canManageVouchers"),
    r(`${F}/import-batches`, "canManageImportBatches"),
    r(`${F}/opening-balances`, "canManageOpeningBalances"), r(`${F}/reconciliation`, "canManageOpeningBalances"),
    r(`${F}/recognition`, "canRunRecognition"),
    r(`${D}/collections`, role => buildCollectionsTabs(role).length > 0),
    r(`${F}/vendors`, "canManageVendors"), r(`${F}/vendors/[id]`, "canManageVendors"),
    r(`${F}/bank-accounts`, "canViewBankAccounts"),
    r(`${F}/bank-reconciliation`, "canReconcileBank"), r(`${F}/bank-reconciliation/[id]`, "canReconcileBank"),
    r(`${F}/bank-reconciliation/[id]/clearings`, "canReconcileBank"),
    r(`${F}/payables/aging`, "canViewPayablesAging"), r(`${F}/payables/opening-items`, "canManagePayables"),
    r(`${F}/payables/payment-runs`, "canManagePayables"), r(`${F}/payables/payment-runs/new`, "canManagePayables"),
    r(`${F}/payables/payment-runs/[id]`, "canManagePayables"), r(`${F}/payables/issued-cheques`, "canManagePayables"),
    r(`${F}/reports/property-pl`, "canViewPropertyReports"), r(`${F}/reports/property-statement`, "canViewPropertyReports"),
    r(`${F}/reports/balance-sheet`, "canViewPropertyReports"), r(`${F}/reports/company-pl`, "canViewCompanyReports"),
    r(`${F}/reports/vat-return`, "canViewVatReturn"),
    // The Reports hub: links to the pages above, for any role that can open one of them.
    r(`${D}/reports`, "canViewReportsHub"),
    r(`${F}/account-template`, "canManageAccountSetup"), r(`${F}/fiscal`, "canManageAccountSetup"), r(`${F}/charge-types`, "canManageAccountSetup"),
    r(`${D}/renter-portal`, "canViewRenterPortal"), r(`${D}/renter-portal/payments`, "canViewRenterPortal"),
    r(`${D}/renter-portal/penalties`, "canViewRenterPortal"), r(`${D}/renter-portal/facilities`, "canViewRenterPortal"),
    r(`${D}/renter-portal/renewals`, "canViewRenterPortal"), r(`${D}/renter-portal/renewal-intent`, "canViewRenterPortal"),
    r("/superadmin/tenants", "canManageTenants"), r("/superadmin/users", "canManageUsers"),
    r("/superadmin/api-keys", "canManageTenants"),
];

export function routeAllows(entry: RouteEntry, role: UserRole): boolean {
    if (entry.allow === "authenticated") return true;
    if (typeof entry.allow === "function") return entry.allow(role);
    return hasPermission(role, entry.allow);
}
