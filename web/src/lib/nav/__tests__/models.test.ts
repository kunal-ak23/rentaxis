// src/lib/nav/__tests__/models.test.ts
import { describe, expect, it } from "vitest";
import type { UserRole } from "../../rbac";
import { accountingHome, buildAccountingNav, isBooksLive } from "../accountingNav";
import { buildCollectionsTabs } from "../collectionsModel";
import { buildSettingsSections } from "../settingsModel";

const ROLES: UserRole[] = ["SUPER_ADMIN", "TENANT_ADMIN", "PROPERTY_MANAGER", "ACCOUNTANT", "TENANT_USER", "RENTER", "SECURITY_GUARD", "PROMOTER"];
const hrefs = (role: UserRole, booksLive = true) =>
    buildAccountingNav(role, { booksLive }).flatMap(g => g.items.map(i => i.href));

describe("buildAccountingNav", () => {
    it("groups a tenant admin's pages under the accountant's headings, in his order", () => {
        const groups = buildAccountingNav("TENANT_ADMIN", { booksLive: false });
        expect(groups.map(g => [g.id, g.items.map(i => i.id)])).toEqual([
            ["receivable", ["cash-receipt", "cheque-registers", "debit-note", "tenant-credit-note", "penalties",
                "tenant-outstanding", "ar-ageing", "unit-receivables", "cheque-bounces", "upcoming-pdcs", "tenant-ledger"]],
            ["payable", ["purchase-invoice", "payment-voucher", "credit-note", "vouchers", "payment-runs", "issued-cheques",
                "opening-items", "aging", "advances-paid", "supplier-ledger"]],
            ["masters", ["vendors", "customers"]],
            ["generalLedger", ["accounts", "journals", "general-ledger", "opening-balances", "recognition", "revenue-recognition", "bank-accounts",
                "bank-reconciliation"]],
            ["reports", ["reports-hub", "lease-dump", "rent-roll", "non-renewal", "trial-balance", "company-pl", "property-pl", "property-statement", "balance-sheet", "vat-return"]],
            ["yearEnd", ["fiscal"]],
            ["setup", ["account-template", "charge-types", "import-batches", "reconciliation"]],
        ]);
        expect(groups.map(g => g.label)).toEqual([
            "groupReceivable", "groupPayable", "groupMasters", "groupGeneralLedger", "groupReports", "groupYearEnd", "groupSetup",
        ].map(key => ({ ns: "AccountingNav", key })));
    });

    it("points each of the accountant's items at its page", () => {
        const byId = new Map(buildAccountingNav("TENANT_ADMIN", { booksLive: true }).flatMap(g => g.items).map(i => [i.id, i]));
        const F = "/dashboard/finance";
        expect(Object.fromEntries([...byId].map(([id, i]) => [id, i.href]))).toMatchObject({
            "cash-receipt": "/dashboard/collections?tab=all&receive=1",
            "cheque-registers": "/dashboard/collections?tab=all",
            "debit-note": `${F}/vouchers/debit-note`,
            "tenant-outstanding": `${F}/receivables/tenant-outstanding`,
            "ar-ageing": `${F}/receivables/ageing`,
            "unit-receivables": `${F}/receivables/unit-wise`,
            "cheque-bounces": `${F}/receivables/cheque-bounces`,
            "upcoming-pdcs": "/dashboard/collections?tab=post-dated",
            "tenant-ledger": `${F}/tenant-ledger`,
            "purchase-invoice": `${F}/vouchers/purchase-invoice`,
            "payment-voucher": `${F}/vouchers/payment`,
            "credit-note": `${F}/vouchers/credit-note`,
            "aging": `${F}/payables/aging`,
            "advances-paid": `${F}/payables/advances`,
            "supplier-ledger": `${F}/payables/supplier-ledger`,
            "vendors": `${F}/vendors`,
            "customers": "/dashboard/renters",
            "general-ledger": `${F}/general-ledger`,
            "trial-balance": `${F}/trial-balance`,
            "revenue-recognition": `${F}/revenue-recognition`,
        });
        // The accountant's "Revenue recurring reconciliation", beside the recognition run it checks.
        expect(byId.get("revenue-recognition")!.label).toEqual({ ns: "Reports", key: "revenueRecognition" });
        // The supplier credit note is named as such, and so is the tenant credit note (#511);
        // petty cash and multi-invoice booking are not built yet.
        expect(byId.get("credit-note")!.label).toEqual({ ns: "AccountingNav", key: "supplierCreditNote" });
        expect(byId.get("tenant-credit-note")!.label).toEqual({ ns: "AccountingNav", key: "tenantCreditNote" });
        expect(byId.get("tenant-credit-note")!.href).toBe(`${F}/vouchers/tenant-credit-note`);
        expect([...byId.keys()].filter(id => /petty|multi/.test(id))).toEqual([]);
    });

    it("keeps every page the Accounting menu linked before the regrouping", () => {
        const F = "/dashboard/finance";
        const before = [
            `${F}/accounts`, `${F}/opening-balances`, `${F}/vouchers`, `${F}/payables/payment-runs`, `${F}/payables/issued-cheques`,
            `${F}/journals`, `${F}/vouchers/credit-note`, `${F}/general-ledger`, `${F}/tenant-ledger`, `${F}/trial-balance`,
            "/dashboard/collections?tab=all", `${F}/payables/aging`, `${F}/payables/opening-items`, `${F}/vendors`,
            `${F}/recognition`, "/dashboard/collections?tab=penalties", `${F}/bank-accounts`, `${F}/bank-reconciliation`,
            "/dashboard/reports", `${F}/reports/balance-sheet`, `${F}/reports/company-pl`, `${F}/reports/property-pl`,
            `${F}/reports/property-statement`, `${F}/reports/vat-return`, `${F}/fiscal`, `${F}/account-template`,
            `${F}/charge-types`, `${F}/import-batches`, `${F}/reconciliation`,
        ];
        expect(before.filter(h => !hrefs("TENANT_ADMIN", false).includes(h))).toEqual([]);
        expect(before.filter(h => !hrefs("SUPER_ADMIN", false).includes(h))).toEqual([]);
    });

    it("offers an accountant NO link whose controller refuses the role", () => {
        const links = hrefs("ACCOUNTANT");
        expect(links).not.toContain("/dashboard/staff");
        expect(links).toEqual(expect.arrayContaining([
            // Tutorial 19: BankAccountController's GETs admit ACCOUNTANT (edit stays SA/TA).
            "/dashboard/finance/bank-accounts",
            "/dashboard/finance/payables/payment-runs",
            "/dashboard/finance/payables/issued-cheques",
            "/dashboard/finance/account-template",
            "/dashboard/finance/fiscal",
        ]));
    });

    it("offers a property manager the property reports, balance sheet, payables aging, the Lease Dump, the Rent Roll, the Non-renewal report and the Reports hub only", () => {
        const own = buildAccountingNav("PROPERTY_MANAGER", { booksLive: true })
            .flatMap(g => g.items).filter(i => !i.crossLink).map(i => i.href);
        expect(own.sort()).toEqual([
            "/dashboard/finance/payables/aging",
            "/dashboard/finance/reports/balance-sheet",
            "/dashboard/finance/reports/lease-dump",
            "/dashboard/finance/reports/non-renewal",
            "/dashboard/finance/reports/property-pl",
            "/dashboard/finance/reports/property-statement",
            "/dashboard/finance/reports/rent-roll",
            "/dashboard/reports",
        ]);
    });

    it("never yields an empty group", () => {
        for (const role of ROLES) {
            for (const booksLive of [true, false]) {
                for (const g of buildAccountingNav(role, { booksLive })) {
                    expect(g.items.length, `${role} ${g.id}`).toBeGreaterThan(0);
                }
            }
        }
    });

    it("never yields a group of cross-links alone", () => {
        for (const role of ROLES) {
            for (const g of buildAccountingNav(role, { booksLive: true })) {
                expect(g.items.some(i => !i.crossLink), `${role} ${g.id}`).toBe(true);
            }
        }
    });

    it("opens One-time setup until the books are live, then collapses it", () => {
        const setup = (live: boolean) => buildAccountingNav("TENANT_ADMIN", { booksLive: live }).find(g => g.id === "setup")!;
        expect(setup(false).defaultOpen).toBe(true);
        expect(setup(true).defaultOpen).toBe(false);
    });

    it("lands on Journal Voucher for finance roles and the Property Profit Report for a manager", () => {
        expect(accountingHome("TENANT_ADMIN")).toBe("/dashboard/finance/journals");
        expect(accountingHome("ACCOUNTANT")).toBe("/dashboard/finance/journals");
        expect(accountingHome("PROPERTY_MANAGER")).toBe("/dashboard/finance/reports/property-pl");
        expect(accountingHome("TENANT_USER")).toBeNull();
        expect(accountingHome("RENTER")).toBeNull();
        expect(accountingHome(undefined)).toBeNull();
    });
});

describe("isBooksLive", () => {
    it("is live once the lock date reaches the cut-over date", () => {
        expect(isBooksLive(null)).toBe(false);
        expect(isBooksLive({ booksStartDate: null, booksLockedThrough: null })).toBe(false);
        expect(isBooksLive({ booksStartDate: "2026-01-01", booksLockedThrough: null })).toBe(false);
        expect(isBooksLive({ booksStartDate: "2026-01-01", booksLockedThrough: "2025-12-31" })).toBe(false);
        expect(isBooksLive({ booksStartDate: "2026-01-01", booksLockedThrough: "2026-01-01" })).toBe(true);
    });
});

describe("buildCollectionsTabs", () => {
    it("gives cheque roles the cheque tabs and the penalty queue", () => {
        for (const role of ["TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER", "SUPER_ADMIN"] as UserRole[]) {
            expect(buildCollectionsTabs(role).map(t => t.id), role).toEqual(["deposit", "due", "overdue", "returned", "post-dated", "penalties", "all"]);
        }
    });
    it("points every tab at the hub", () => {
        expect(buildCollectionsTabs("TENANT_ADMIN").map(t => t.href)).toEqual(
            ["deposit", "due", "overdue", "returned", "post-dated", "penalties", "all"].map(id => `/dashboard/collections?tab=${id}`));
    });
    it("gives everyone else nothing", () => {
        for (const role of ["TENANT_USER", "RENTER", "SECURITY_GUARD"] as UserRole[]) {
            expect(buildCollectionsTabs(role), role).toEqual([]);
        }
        expect(buildCollectionsTabs(undefined)).toEqual([]);
    });
});

describe("buildSettingsSections", () => {
    it("gives a tenant admin all four sections", () => {
        expect(buildSettingsSections("TENANT_ADMIN").map(s => s.href)).toEqual([
            "/dashboard/settings?section=organisation",
            "/dashboard/settings?section=users",
            "/dashboard/settings?section=rent",
            "/dashboard/settings?section=payments",
        ]);
    });
    it("gives no other role a section", () => {
        for (const role of ["PROPERTY_MANAGER", "ACCOUNTANT", "TENANT_USER", "RENTER", "SECURITY_GUARD"] as UserRole[]) {
            expect(buildSettingsSections(role), role).toEqual([]);
        }
    });
});
