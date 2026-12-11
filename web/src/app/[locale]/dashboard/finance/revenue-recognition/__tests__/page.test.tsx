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
import Page from "../page";
import { grid } from "@/components/reports/__tests__/grid.fixture";
import { summaryReportsApi } from "@/lib/api/reports";

const role = vi.hoisted(() => ({ current: "ACCOUNTANT" }));
const realFetch = global.fetch;
afterEach(() => { cleanup(); global.fetch = realFetch; role.current = "ACCOUNTANT"; localStorage.clear(); });

const tie = (over: Record<string, unknown> = {}) => ({
    from: "2026-11-01", to: "2026-11-30", expectedThrough: "2026-11-30", contracts: 3, flagged: 0,
    recognisedInPeriod: 15600, glIncomeInPeriod: 15600, incomeDifference: 0, incomeTies: true,
    deferredAtEnd: 130200, glDeferredAtEnd: 130200, deferredDifference: 0, deferredTies: true, applicable: true,
    otherIncomeInPeriod: 0, incomeInPeriod: 15600,
    buildings: [
        { propertyId: "p1", building: "Sample Tower (ST)", contracts: 2, recognisedInPeriod: 9600, glIncomeInPeriod: 9600,
            incomeDifference: 0, incomeTies: true, deferredAtEnd: 69200, glDeferredAtEnd: 69200, deferredDifference: 0,
            deferredTies: true, otherIncomeInPeriod: 0, incomeInPeriod: 9600 },
        { propertyId: "p2", building: "Second Court (SC)", contracts: 1, recognisedInPeriod: 6000, glIncomeInPeriod: 6040,
            incomeDifference: -40, incomeTies: false, deferredAtEnd: 61000, glDeferredAtEnd: 61000, deferredDifference: 0,
            deferredTies: true, otherIncomeInPeriod: 0, incomeInPeriod: 6000 },
    ],
    ...over,
});

function serve(tieOut: Record<string, unknown>, calls: string[]) {
    global.fetch = vi.fn(async (url: RequestInfo | URL) => {
        const u = String(url);
        calls.push(u);
        const body = u.includes("/tie-out") ? tieOut : grid;
        return new Response(JSON.stringify(body), { status: 200, headers: { "Content-Type": "application/json" } });
    }) as typeof fetch;
}

describe("Revenue recognition reconciliation", () => {
    it("shows both tie-outs to the general ledger above the table", async () => {
        const calls: string[] = [];
        serve(tie(), calls);
        render(<Page />);
        expect(screen.getByRole("heading", { level: 1, name: "Revenue recognition reconciliation" })).toBeInTheDocument();
        await waitFor(() => expect(screen.getByTestId("rr-tie-income-status")).toHaveTextContent("Ties to GL: yes"));
        expect(screen.getByTestId("rr-tie-income-report")).toHaveTextContent("15,600.00");
        expect(screen.getByTestId("rr-tie-income-gl")).toHaveTextContent("15,600.00");
        expect(screen.getByTestId("rr-tie-deferred-status")).toHaveTextContent("Ties to GL: yes");
        expect(screen.getByTestId("rr-tie-deferred-gl")).toHaveTextContent("130,200.00");
        expect(screen.getByTestId("rr-flagged")).toHaveTextContent("No contract differs from the per-day rule");
        expect(screen.getByTestId("rr-expected-through")).toHaveTextContent("30/11/2026");
        await waitFor(() => expect(screen.getAllByTestId("grid-row").length).toBeGreaterThan(0));
        expect(calls.find(c => c.includes("/tie-out"))).toMatch(
            /^\/api\/proxy\/v1\/finance\/reports\/revenue-recognition\/tie-out\?from=\d{4}-\d{2}-01&to=\d{4}-\d{2}-\d{2}&lang=en$/);
        expect(calls.find(c => !c.includes("/tie-out"))).toMatch(
            /^\/api\/proxy\/v1\/finance\/reports\/revenue-recognition\?from=\d{4}-\d{2}-01&to=\d{4}-\d{2}-\d{2}&page=0&lang=en$/);
    });

    it("names the difference when a total does not tie, and the contracts that differ", async () => {
        serve(tie({ incomeTies: false, incomeDifference: -40, glIncomeInPeriod: 15640, flagged: 2 }), []);
        render(<Page />);
        await waitFor(() => expect(screen.getByTestId("rr-tie-income-status")).toHaveTextContent("Ties to GL: difference -40.00"));
        expect(screen.getByTestId("rr-tie-deferred-status")).toHaveTextContent("Ties to GL: yes");
        expect(screen.getByTestId("rr-flagged")).toHaveTextContent("2 contracts differ from the per-day rule");
    });

    it("sends the building and the contract search with Apply, and sets the tie-out aside while searching", async () => {
        const calls: string[] = [];
        serve(tie(), calls);
        render(<Page />);
        await waitFor(() => expect(screen.getByTestId("rr-tie-income")).toBeInTheDocument());
        serve(tie({ applicable: false }), calls);
        fireEvent.change(screen.getByLabelText("Property"), { target: { value: "p1" } });
        fireEvent.change(screen.getByLabelText("Contract, tenant or unit"), { target: { value: " TWR/12 " } });
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(screen.getByTestId("rr-tie-not-applicable")).toBeInTheDocument());
        const last = calls.filter(c => c.includes("/tie-out")).at(-1)!;
        expect(last).toContain("propertyId=p1");
        expect(last).toContain("search=TWR%2F12");
        expect(calls.filter(c => !c.includes("/tie-out")).at(-1)).toContain("search=TWR%2F12");
        expect(summaryReportsApi.fileUrl("revenue-recognition", "xlsx", { from: "2026-11-01", to: "2026-11-30", search: "x" }, "en", ["building"]))
            .toBe("/api/proxy/v1/finance/reports/revenue-recognition.xlsx?from=2026-11-01&to=2026-11-30&search=x&hide=building&lang=en");
    });

    it("applies the picked calendar year in one click", async () => {
        const calls: string[] = [];
        serve(tie(), calls);
        render(<Page />);
        await waitFor(() => expect(screen.getByTestId("rr-tie-income")).toBeInTheDocument());
        expect(screen.getByRole("button", { name: "Calendar year" })).toBeInTheDocument();
        fireEvent.change(screen.getByLabelText("Year"), { target: { value: "2025" } });
        fireEvent.click(screen.getByTestId("summary-calendar-year"));
        await waitFor(() => expect(calls.filter(c => !c.includes("/tie-out")).at(-1)).toContain("from=2025-01-01&to=2025-12-31"));
        expect(calls.filter(c => c.includes("/tie-out")).at(-1)).toContain("from=2025-01-01&to=2025-12-31");
        expect(screen.getByLabelText("From")).toHaveValue("2025-01-01");
        expect(screen.getByLabelText("To")).toHaveValue("2025-12-31");
    });

    it("groups by building: sends groupBy and lists each building's tie-outs", async () => {
        const calls: string[] = [];
        serve(tie(), calls);
        render(<Page />);
        await waitFor(() => expect(screen.getByTestId("rr-tie-income")).toBeInTheDocument());
        expect(screen.queryByTestId("rr-building-ties")).toBeNull();
        fireEvent.click(screen.getByLabelText("Group by building"));
        fireEvent.click(screen.getByTestId("summary-apply"));
        await waitFor(() => expect(screen.getByTestId("rr-building-ties")).toBeInTheDocument());
        expect(calls.filter(c => !c.includes("/tie-out")).at(-1)).toContain("groupBy=building");
        expect(screen.getByTestId("rr-building-tie-p1")).toHaveTextContent("Sample Tower (ST)");
        expect(screen.getByTestId("rr-building-tie-p1")).toHaveTextContent("69,200.00");
        expect(screen.getByTestId("rr-building-tie-p2")).toHaveTextContent("Ties to GL: difference -40.00");
        expect(summaryReportsApi.fileUrl("revenue-recognition", "xlsx", { from: "2026-01-01", to: "2026-12-31", groupBy: "building" }, "en"))
            .toBe("/api/proxy/v1/finance/reports/revenue-recognition.xlsx?from=2026-01-01&to=2026-12-31&groupBy=building&lang=en");
        expect(screen.getByTestId("rr-tie-deferred")).toHaveTextContent("RRA (rent received in advance)");
    });

    it("compares recognition plus other income with the GL and says how much is other income", async () => {
        serve(tie({ recognisedInPeriod: 15600, otherIncomeInPeriod: 1500, incomeInPeriod: 17100, glIncomeInPeriod: 17100 }), []);
        render(<Page />);
        await waitFor(() => expect(screen.getByTestId("rr-tie-income-report")).toHaveTextContent("17,100.00"));
        expect(screen.getByTestId("rr-tie-income-gl")).toHaveTextContent("17,100.00");
        expect(screen.getByTestId("rr-tie-income-note")).toHaveTextContent("1,500.00");
        expect(screen.getByTestId("rr-info-note")).toHaveTextContent("for information");
    });

    it("refuses a property manager and asks the server nothing", () => {
        role.current = "PROPERTY_MANAGER";
        global.fetch = vi.fn() as typeof fetch;
        render(<Page />);
        expect(global.fetch).not.toHaveBeenCalled();
        expect(screen.queryByTestId("rr-tie-out")).toBeNull();
    });
});
