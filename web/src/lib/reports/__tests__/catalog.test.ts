import { describe, expect, it } from "vitest";
import ar from "../../../../messages/ar.json";
import en from "../../../../messages/en.json";
import { HELP_PAGE_MAP } from "../../help";
import { buildAccountingNav } from "../../nav/accountingNav";
import { DASHBOARD_ROUTES } from "../../nav/routeRegistry";
import { PERMISSIONS } from "../../rbac";
import { REPORT_CATALOG, catalogNavItem, catalogNavItems, visibleReports } from "../catalog";

describe("report catalog", () => {
    it("every entry has a real permission, a registered route with the same gate and a help entry", () => {
        for (const e of REPORT_CATALOG) {
            expect(PERMISSIONS[e.permission], e.key).toBeDefined();
            const route = DASHBOARD_ROUTES.find(r => r.path === e.href);
            expect(route?.allow, e.key).toBe(e.permission);
            expect(HELP_PAGE_MAP[e.href], e.key).toBeDefined();
        }
        expect(DASHBOARD_ROUTES.find(r => r.path === "/dashboard/reports")?.allow).toBe("canViewReportsHub");
        expect(HELP_PAGE_MAP["/dashboard/reports"]).toBeDefined();
    });

    it("the hub admits exactly the roles that can open some report", () => {
        const roles = new Set(REPORT_CATALOG.flatMap(e => PERMISSIONS[e.permission]));
        expect(new Set(PERMISSIONS.canViewReportsHub)).toEqual(roles);
    });

    it("filters by role", () => {
        expect(visibleReports("PROPERTY_MANAGER").map(e => e.key)).toEqual(["lease-dump", "rent-roll", "non-renewal", "property-pl", "property-statement", "balance-sheet", "payables-aging"]);
        expect(visibleReports("ACCOUNTANT").map(e => e.key)).toEqual(expect.arrayContaining([
            "tenant-ledger", "tenant-outstanding", "ar-ageing", "unit-receivables", "cheque-bounces", "advances-paid"]));
        expect(visibleReports("RENTER")).toEqual([]);
        expect(visibleReports(undefined)).toEqual([]);
    });

    it("drives the Accounting nav's report items, each exactly once under its heading", () => {
        const nav = buildAccountingNav("TENANT_ADMIN", { booksLive: true });
        const ids = (g: string) => nav.find(x => x.id === g)!.items.map(i => i.id);
        expect(ids("receivable")).toEqual(expect.arrayContaining(["tenant-outstanding", "ar-ageing", "unit-receivables", "cheque-bounces", "tenant-ledger"]));
        expect(ids("payable")).toEqual(expect.arrayContaining(["advances-paid", "supplier-ledger"]));
        expect(ids("generalLedger")).toEqual(expect.arrayContaining(["general-ledger"]));
        expect(ids("reports")).toEqual(["reports-hub", "lease-dump", "rent-roll", "non-renewal", "trial-balance", "company-pl", "property-pl", "property-statement", "balance-sheet", "vat-return"]);
        const all = nav.flatMap(g => g.items.map(i => i.id));
        for (const e of REPORT_CATALOG.filter(r => r.nav)) {
            expect(all.filter(id => id === e.key), e.key).toHaveLength(1);
            expect(ids(e.nav!.group), e.key).toContain(e.key);
        }
        expect(catalogNavItems("reports").map(i => i.testId))
            .toEqual(["sidebar-lease-dump", "sidebar-rent-roll", "sidebar-non-renewal", "sidebar-trial-balance", "sidebar-company-pl", "sidebar-property-pl", "sidebar-property-statement", "sidebar-balance-sheet", "sidebar-vat-return"]);
        expect(() => catalogNavItem("payables-aging")).toThrow();
    });

    it("has unique keys, and a title and description in both catalogs", () => {
        expect(new Set(REPORT_CATALOG.map(e => e.key)).size).toBe(REPORT_CATALOG.length);
        const has = (cat: unknown, ns: string, key: string) =>
            typeof (cat as Record<string, Record<string, unknown>>)[ns]?.[key] === "string";
        for (const e of REPORT_CATALOG) {
            for (const [name, cat] of [["en", en], ["ar", ar]] as const) {
                expect(has(cat, e.title.ns, e.title.key), `${name} ${e.key} title`).toBe(true);
                expect(has(cat, "Reports", e.descKey), `${name} ${e.key} description`).toBe(true);
            }
        }
    });
});
