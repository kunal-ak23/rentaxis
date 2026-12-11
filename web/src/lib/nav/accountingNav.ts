// src/lib/nav/accountingNav.ts
import type { FiscalSettings } from "../api/ledger";
import { hasPermission, type Permission, type UserRole } from "../rbac";
import { catalogNavItem, catalogNavItems } from "../reports/catalog";
import { buildCollectionsTabs } from "./collectionsModel";
import type { Label } from "./types";

export type AccountingGroupId =
    | "receivable" | "payable" | "masters" | "generalLedger" | "reports" | "yearEnd" | "setup";
export interface AccountingItem { id: string; href: string; label: Label; testId: string; crossLink?: boolean }
export interface AccountingGroup { id: AccountingGroupId; label: Label; items: AccountingItem[]; defaultOpen: boolean }

type ItemDef = AccountingItem & { allow: Permission };
const F = "/dashboard/finance";
const item = (id: string, href: string, ns: string, key: string, testId: string, allow: Permission, crossLink = false): ItemDef =>
    ({ id, href, label: { ns, key }, testId, allow, ...(crossLink ? { crossLink } : {}) });

/** Cheques and penalties live in Collections; the Accounting menu links there. */
function collectionsHref(id: "all" | "penalties" | "post-dated"): string {
    const tabs = buildCollectionsTabs("SUPER_ADMIN");
    return tabs.find(t => t.id === id)!.href;
}

/**
 * The Accounting area, arranged the way the client's accountant listed it
 * (5 Dec 2026): Accounts Receivable, Accounts Payable, Masters, General
 * Ledger, Reports, then Year End Closing and One-time setup. Every page the
 * menu linked before is still here, under the same gate, so no role gains or
 * loses a page except where `rbacParity.test.ts` says why.
 *
 * Not listed, because there is no page to link to yet: a tenant credit note,
 * a petty cash voucher and multiple-invoice booking (another PR builds them).
 * The report items come from the report catalog (lib/reports/catalog.ts), so
 * the nav and the Reports hub list the same pages under the same gates.
 */
const GROUPS: { id: AccountingGroupId; key: string; items: ItemDef[] }[] = [
    { id: "receivable", key: "groupReceivable", items: [
        // Vouchers
        item("cash-receipt", `${collectionsHref("all")}&receive=1`, "AccountingNav", "cashReceipt", "sidebar-cash-receipt", "canManageCheques", true),
        item("cheque-registers", collectionsHref("all"), "AccountingNav", "pdcReceipt", "sidebar-cheques-register", "canManageCheques", true),
        item("debit-note", `${F}/vouchers/debit-note`, "AccountingNav", "debitNote", "sidebar-debit-note", "canManageVouchers"),
        // A credit to a tenant on a contract (TenantCreditNoteController: the voucher roles).
        item("tenant-credit-note", `${F}/vouchers/tenant-credit-note`, "AccountingNav", "tenantCreditNote", "sidebar-tenant-credit-note", "canManageVouchers"),
        item("penalties", collectionsHref("penalties"), "AccountingNav", "penalties", "sidebar-penalties", "canProposePenalties", true),
        // Reports, in the accountant's order
        catalogNavItem("tenant-outstanding"),
        catalogNavItem("ar-ageing"),
        catalogNavItem("unit-receivables"),
        catalogNavItem("cheque-bounces"),
        item("upcoming-pdcs", collectionsHref("post-dated"), "AccountingNav", "upcomingPdcs", "sidebar-upcoming-pdcs", "canManageCheques", true),
        catalogNavItem("tenant-ledger"),
    ] },
    { id: "payable", key: "groupPayable", items: [
        // Vouchers
        item("purchase-invoice", `${F}/vouchers/purchase-invoice`, "AccountingNav", "invoiceBooking", "sidebar-purchase-invoice", "canManageVouchers"),
        item("payment-voucher", `${F}/vouchers/payment`, "AccountingNav", "paymentVoucher", "sidebar-payment-voucher", "canManageVouchers"),
        item("credit-note", `${F}/vouchers/credit-note`, "AccountingNav", "supplierCreditNote", "sidebar-credit-note", "canManageVouchers"),
        item("vouchers", `${F}/vouchers`, "AccountingNav", "receiptPaymentVouchers", "sidebar-vouchers", "canManageVouchers"),
        item("payment-runs", `${F}/payables/payment-runs`, "Payables", "paymentRuns", "sidebar-payables-runs", "canManagePayables"),
        item("issued-cheques", `${F}/payables/issued-cheques`, "Payables", "issuedCheques", "sidebar-payables-issued-cheques", "canManagePayables"),
        item("opening-items", `${F}/payables/opening-items`, "Payables", "openingItems", "sidebar-payables-opening", "canManagePayables"),
        // Reports
        item("aging", `${F}/payables/aging`, "AccountingNav", "apAgeing", "sidebar-payables-aging", "canViewPayablesAging"),
        ...catalogNavItems("payable"),
    ] },
    { id: "masters", key: "groupMasters", items: [
        item("vendors", `${F}/vendors`, "AccountingNav", "supplierMaster", "sidebar-vendors", "canManageVendors"),
        // The same tenants list as Leasing › Tenants; the accountant reads it (RenterController's GETs admit the role).
        item("customers", "/dashboard/renters", "AccountingNav", "customerMaster", "sidebar-customer-master", "canViewLeases", true),
    ] },
    { id: "generalLedger", key: "groupGeneralLedger", items: [
        item("accounts", `${F}/accounts`, "MasterData", "chartOfAccounts", "sidebar-accounts", "canAccessFinance"),
        item("journals", `${F}/journals`, "Ledger", "journals", "sidebar-journals", "canAccessFinance"),
        catalogNavItem("general-ledger"),
        item("opening-balances", `${F}/opening-balances`, "Cutover", "openingBalances", "sidebar-opening-balances", "canManageOpeningBalances"),
        item("recognition", `${F}/recognition`, "AccountingNav", "revenueRecognition", "sidebar-recognition", "canRunRecognition"),
        // The accountant's "Revenue recurring reconciliation", beside the recognition run it checks.
        catalogNavItem("revenue-recognition"),
        item("bank-accounts", `${F}/bank-accounts`, "BankAccounts", "title", "sidebar-bank-accounts", "canViewBankAccounts"),
        item("bank-reconciliation", `${F}/bank-reconciliation`, "BankRec", "sidebar", "sidebar-bank-reconciliation", "canReconcileBank"),
    ] },
    { id: "reports", key: "groupReports", items: [
        item("reports-hub", "/dashboard/reports", "AccountingNav", "reportsHub", "sidebar-reports-hub", "canViewReportsHub"),
        ...catalogNavItems("reports"),
    ] },
    { id: "yearEnd", key: "groupYearEnd", items: [
        item("fiscal", `${F}/fiscal`, "Ledger", "fiscal", "sidebar-fiscal", "canManageAccountSetup"),
    ] },
    { id: "setup", key: "groupSetup", items: [
        item("account-template", `${F}/account-template`, "Ledger", "accountTemplate", "sidebar-account-template", "canManageAccountSetup"),
        item("charge-types", `${F}/charge-types`, "Ledger", "chargeTypes", "sidebar-charge-types", "canManageAccountSetup"),
        item("import-batches", `${F}/import-batches`, "Cutover", "importBatches", "sidebar-import-batches", "canManageImportBatches"),
        item("reconciliation", `${F}/reconciliation`, "AccountingNav", "cutoverReconciliation", "sidebar-reconciliation", "canManageOpeningBalances"),
    ] },
];

export function buildAccountingNav(role: UserRole | undefined, opts: { booksLive: boolean }): AccountingGroup[] {
    return GROUPS
        .map(g => ({
            id: g.id,
            label: { ns: "AccountingNav", key: g.key },
            items: g.items.filter(i => hasPermission(role, i.allow))
                .map(({ id, href, label, testId, crossLink }) => ({ id, href, label, testId, ...(crossLink ? { crossLink } : {}) })),
            defaultOpen: g.id === "setup" && !opts.booksLive,
        }))
        .filter(g => g.items.some(i => !i.crossLink));
}

/** Where the Accounting entry lands: Journal Voucher, else the Property Profit Report, else the first own page. */
export function accountingHome(role: UserRole | undefined): string | null {
    const own = buildAccountingNav(role, { booksLive: true }).flatMap(g => g.items).filter(i => !i.crossLink);
    return (own.find(i => i.id === "journals") ?? own.find(i => i.id === "property-pl") ?? own[0])?.href ?? null;
}

/** The books are live once the period lock reaches the cut-over (books-start) date. */
export function isBooksLive(fs: Pick<FiscalSettings, "booksStartDate" | "booksLockedThrough"> | null): boolean {
    if (!fs?.booksStartDate || !fs.booksLockedThrough) return false;
    return fs.booksLockedThrough >= fs.booksStartDate;
}
