import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../messages/en.json";

const session = vi.hoisted(() => ({ role: "TENANT_ADMIN" }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { name: "Ops Manager", role: session.role } } }) }));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
vi.mock("@/components/dashboard/TodayList", () => ({ default: () => <div data-testid="today-list" /> }));
// The buildings section has its own tests (PortfolioSection.test.tsx); here it is a marker in the page order.
vi.mock("@/components/dashboard/portfolio/PortfolioSection", () => ({
    default: () => <section id="unit-status" data-testid="portfolio-buildings" />,
}));
vi.mock("@/lib/businessDate", () => ({ businessTodayIso: () => "2026-09-25" }));
import DashboardPage from "../page";

const SUMMARY = {
    totalProperties: 2, totalUnits: 10, occupiedUnits: 7, reservedUnits: 1, vacantUnits: 2, occupancyRate: 70,
    activeLeases: 8, draftLeases: 1, expiringLeases: 9, overdueAmount: 0, collectedAmount: 0, pendingThisMonthAmount: 0,
    totalRentRevenue: 0, dueThisMonth: 0, collectedAgainstDueThisMonth: 0, collectedArrears: 0, collectedAdvance: 0, recentActivity: [],
};
const TOTALS: Record<string, number> = { DRAFT: 3, ACTIVE: 8, NOTICE_GIVEN: 1, TERMINATED: 2, EXPIRED: 1 };
let pagedCalls: string[] = [];
const PROPERTIES_EMPTY = { on: false };
/** How many /dashboard/properties reads fail before one succeeds. */
const PROPERTIES_FAILURES = { left: 0 };
let propertiesCalls = 0;
const PROPERTIES = [{ id: "p1", nameEn: "Tower One", nameAr: null, code: "T1", buildings: 0, totalUnits: 10, occupiedUnits: 7,
    reservedUnits: 1, vacantUnits: 2, maintenanceUnits: 0, occupancyRate: 70, expiringIn30Days: 0, expiringIn90Days: 1,
    dueThisMonth: 0, collectedThisMonth: 0, dueLastMonth: 0, collectedLastMonth: 0, pendingThisMonth: 0, overdueAmount: 0 }];

beforeEach(() => {
    pagedCalls = [];
    session.role = "TENANT_ADMIN";
    PROPERTIES_EMPTY.on = false;
    PROPERTIES_FAILURES.left = 0;
    propertiesCalls = 0;
    global.fetch = vi.fn(async (u: RequestInfo | URL) => {
        const url = String(u);
        const json = (body: unknown) => ({ ok: true, status: 200, json: async () => body }) as Response;
        if (url.includes("/leases/paged")) {
            pagedCalls.push(url);
            const q = new URL(url, "http://x").searchParams;
            const status = q.get("status") ?? "";
            const content = status === "ACTIVE" && q.get("sort") === "endDate,asc"
                ? [{ id: "e1", startDate: "2025-10-15", endDate: "2026-10-14", unitIdentifier: "A-101", renterName: "Leaving" },
                   { id: "a1", startDate: "2026-01-01", endDate: "2026-12-31", unitIdentifier: "A-102", renterName: "Staying" }]
                : status === "DRAFT" ? [{ id: "d1", startDate: "2026-10-01", endDate: "2027-09-30", unitIdentifier: "B-1", renterName: "New" }] : [];
            return json({ content, totalElements: TOTALS[status] ?? 0, totalPages: 1, number: 0, size: 1 });
        }
        if (url.includes("monthly")) return json([]);
        if (url.includes("/dashboard/properties")) {
            propertiesCalls++;
            if (PROPERTIES_FAILURES.left > 0) {
                PROPERTIES_FAILURES.left--;
                return { ok: false, status: 500, json: async () => ({}) } as Response;
            }
            return json(PROPERTIES_EMPTY.on ? [] : PROPERTIES);
        }
        return json(SUMMARY);
    }) as unknown as typeof fetch;
});
afterEach(cleanup);

const renderHome = () => render(<NextIntlClientProvider locale="en" messages={en}><DashboardPage /></NextIntlClientProvider>);

describe("Home (spec §1a, §6)", () => {
    it("leads with the cards and the buildings, then keeps the pipeline, Needs you now and activity below (client request, Dec 2026)", async () => {
        renderHome();
        const pipeline = await screen.findByTestId("contract-pipeline");
        expect(screen.getByTestId("home-new-contract")).toHaveAttribute("href", "/dashboard/leases?new=1");
        expect(within(pipeline).getByTestId("pipeline-draft")).toHaveTextContent("3");
        expect(within(pipeline).getByTestId("pipeline-draft")).toHaveTextContent("Oldest: B-1 · New");
        expect(within(pipeline).getByTestId("pipeline-expiring")).toHaveTextContent("1");
        expect(within(pipeline).getByTestId("pipeline-settlement")).toHaveTextContent("3");
        expect(within(pipeline).getByTestId("pipeline-expiring-link")).toHaveAttribute("href", "/dashboard/leases?view=expiring");
        await screen.findByTestId("portfolio-buildings");
        const order = ["home-kpis", "kpi-unit-status", "portfolio-buildings", "home-performance", "contract-pipeline", "today-list", "recent-activity"]
            .map(id => screen.getByTestId(id));
        for (let i = 1; i < order.length; i++) {
            expect(order[i - 1].compareDocumentPosition(order[i]) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
        }
        // The expiring figure on Unit Status is the pipeline's, not the summary's older count.
        expect(screen.getByTestId("kpi-unit-status")).toHaveTextContent("7 occupied · 1 expiring · 2 vacant");
        // …and the greeting line says the same (the summary's own count is a 30-day one: 9 here).
        expect(screen.getByText("1 expiring contract")).toBeInTheDocument();
        expect(pagedCalls.every(u => /size=(1|50|100)\b/.test(u))).toBe(true);
    });

    it("#105 N3: reads Upcoming from the same bounded size the Contracts list uses (100), not 50", async () => {
        renderHome();
        await screen.findByTestId("contract-pipeline");
        const upcomingRead = pagedCalls.find(u => u.includes("status=ACTIVE") && u.includes("sort=startDate%2Cdesc"));
        expect(upcomingRead).toBeTruthy();
        expect(new URL(upcomingRead!, "http://x").searchParams.get("size")).toBe("100");
    });

    it("skips the pipeline and the buildings for a role that cannot read contracts or properties", async () => {
        // Sandbox role test M4: TENANT_USER is refused the summary too, so its Home
        // is the limited one — no tiles, no pipeline, no buildings, no lease reads.
        session.role = "TENANT_USER";
        renderHome();
        await screen.findByTestId("home-limited");
        expect(screen.queryByTestId("kpi-unit-status")).toBeNull();
        expect(screen.queryByTestId("contract-pipeline")).toBeNull();
        expect(screen.queryByTestId("portfolio-buildings")).toBeNull();
        expect(pagedCalls).toEqual([]);
    });

    it("shows an accountant the buildings too, anchoring Unit Status there (the endpoints admit the summary's roles)", async () => {
        session.role = "ACCOUNTANT";
        renderHome();
        await screen.findByTestId("portfolio-buildings");
        expect(document.getElementById("unit-status")).toBe(screen.getByTestId("portfolio-buildings"));
        expect(screen.getByTestId("kpi-unit-status")).not.toHaveAttribute("id");
    });

    it("anchors Unit Status on the tile when there are no buildings to show", async () => {
        PROPERTIES_EMPTY.on = true;
        renderHome();
        await screen.findByTestId("kpi-unit-status");
        await new Promise(r => setTimeout(r, 0));
        expect(screen.queryByTestId("portfolio-buildings")).toBeNull();
        expect(document.getElementById("unit-status")).toBe(screen.getByTestId("kpi-unit-status"));
    });

    it("says the buildings failed to load, with Retry, instead of dropping the section", async () => {
        PROPERTIES_FAILURES.left = 1;
        renderHome();
        const failed = await screen.findByTestId("portfolio-buildings-failed");
        expect(failed).toHaveTextContent("Couldn't load your buildings.");
        // Home › Unit Status still lands on the section.
        expect(document.getElementById("unit-status")).toBe(screen.getByTestId("portfolio-buildings"));
        expect(screen.getByTestId("kpi-unit-status")).not.toHaveAttribute("id");
        const before = propertiesCalls;
        fireEvent.click(screen.getByTestId("portfolio-buildings-retry"));
        await waitFor(() => expect(screen.queryByTestId("portfolio-buildings-failed")).toBeNull());
        expect(propertiesCalls).toBe(before + 1);
        expect(screen.getByTestId("portfolio-buildings")).toBeInTheDocument();
        expect(document.getElementById("unit-status")).toBe(screen.getByTestId("portfolio-buildings"));
    });
});
