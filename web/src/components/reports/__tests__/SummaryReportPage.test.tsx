import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(""), useRouter: () => ({ replace: vi.fn() }), usePathname: () => "/" }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.current } } }) }));
vi.mock("@/components/finance/useNameLookup", () => ({
    useNameLookup: () => ({ options: [{ id: "p1", label: "Sample Tower" }], name: () => null }),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
import SummaryReportPage, { readSummaryQuery, SUMMARY_REPORTS } from "../SummaryReportPage";
import { grid } from "./grid.fixture";

const role = vi.hoisted(() => ({ current: "ACCOUNTANT" }));
const realFetch = global.fetch;
afterEach(() => { cleanup(); global.fetch = realFetch; role.current = "ACCOUNTANT"; localStorage.clear(); });
import { summaryReportsApi } from "@/lib/api/reports";
import { REPORT_CATALOG } from "@/lib/reports/catalog";

describe("summary reports", () => {
    it("defaults a balance report to today and a period report to this month", () => {
        expect(readSummaryQuery(new URLSearchParams(""), { dates: "asOf" }, "2026-12-06")).toEqual({ asOf: "2026-12-06" });
        expect(readSummaryQuery(new URLSearchParams(""), { dates: "period" }, "2026-12-06"))
            .toEqual({ from: "2026-12-01", to: "2026-12-06" });
        expect(readSummaryQuery(new URLSearchParams("asOf=2026-10-31&propertyId=p1&onlyWithBalance=true"), { dates: "asOf" }, "2026-12-06"))
            .toEqual({ asOf: "2026-10-31", propertyId: "p1", onlyWithBalance: true });
    });

    it("asks the backend for the report, its filter and the hidden columns", () => {
        expect(summaryReportsApi.fileUrl("tenant-outstanding", "xlsx", { asOf: "2026-12-06", onlyWithBalance: true }, "ar", ["units"]))
            .toBe("/api/proxy/v1/finance/reports/tenant-outstanding.xlsx?asOf=2026-12-06&onlyWithBalance=true&hide=units&lang=ar");
        expect(summaryReportsApi.fileUrl("cheque-bounces", "csv", { from: "2026-12-01", to: "2026-12-06", propertyId: "" }, "en"))
            .toBe("/api/proxy/v1/finance/reports/cheque-bounces.csv?from=2026-12-01&to=2026-12-06&lang=en");
    });

    it("has a catalog entry, under a menu heading, for every summary report", () => {
        const backendKey: Record<string, string> = {
            "tenant-outstanding": "tenant-outstanding", "ar-ageing": "ar-ageing", "unit-receivables": "unit-receivables",
            "cheque-bounces": "cheque-bounces", "advances-paid": "advances-paid", "revenue-recognition": "revenue-recognition",
        };
        for (const key of Object.keys(SUMMARY_REPORTS)) {
            const entry = REPORT_CATALOG.find(r => r.key === backendKey[key]);
            expect(entry?.nav, key).toBeTruthy();
            expect(entry!.permission, key).toBe(SUMMARY_REPORTS[key as keyof typeof SUMMARY_REPORTS].permission);
        }
    });

    it("loads today's report at once, and Apply asks again with the bar's filter", async () => {
        const calls: string[] = [];
        global.fetch = vi.fn(async (url: RequestInfo | URL) => {
            calls.push(String(url));
            return new Response(JSON.stringify(grid), { status: 200, headers: { "Content-Type": "application/json" } });
        }) as typeof fetch;
        render(<SummaryReportPage report="tenant-outstanding" />);
        await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
        expect(calls[0]).toMatch(/^\/api\/proxy\/v1\/finance\/reports\/tenant-outstanding\?asOf=\d{4}-\d{2}-\d{2}&page=0&lang=en$/);

        fireEvent.change(screen.getByLabelText("Property"), { target: { value: "p1" } });
        fireEvent.click(screen.getByRole("checkbox"));
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(calls).toHaveLength(2));
        expect(calls[1]).toContain("propertyId=p1");
        expect(calls[1]).toContain("onlyWithBalance=true");
    });

    it("refuses a role without the report's permission, and asks the server nothing", () => {
        role.current = "PROPERTY_MANAGER";
        global.fetch = vi.fn() as typeof fetch;
        render(<SummaryReportPage report="advances-paid" />);
        expect(global.fetch).not.toHaveBeenCalled();
    });
});
