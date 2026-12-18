import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../messages/en.json";
import ar from "../../../../../messages/ar.json";

/**
 * Home in three tabs (client meeting and mock-up, 16-17 Dec 2026): Brief (default), Leasing & renewals, Cheque
 * returns. The tab is in the URL; the existing Home widgets stay reachable (Brief keeps the KPI row, the tiles and the
 * performance block; Leasing takes the non-renewal and daily-activity cards).
 */

const session = vi.hoisted(() => ({ role: "TENANT_ADMIN" }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { name: "Test Admin", role: session.role } }, status: "authenticated" }) }));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
vi.mock("@/components/dashboard/TodayList", () => ({ default: () => null }));
vi.mock("@/components/dashboard/portfolio/PortfolioSection", () => ({
    default: () => <section id="unit-status" data-testid="portfolio-buildings" />,
}));
vi.mock("@/lib/businessDate", () => ({ businessTodayIso: () => "2026-12-17" }));
import DashboardPage from "../page";

const SUMMARY = {
    totalProperties: 2, totalUnits: 150, occupiedUnits: 130, reservedUnits: 0, vacantUnits: 20, occupancyRate: 86.7,
    activeLeases: 130, draftLeases: 0, expiringLeases: 3, overdueAmount: 0, collectedAmount: 0, pendingThisMonthAmount: 0,
    totalRentRevenue: 0, dueThisMonth: 0, collectedAgainstDueThisMonth: 0, collectedArrears: 0, collectedAdvance: 0, recentActivity: [],
};

const row = (over: Record<string, unknown>) => ({
    propertyId: "pa", nameEn: "Tower A", nameAr: "البرج أ", totalUnits: 100, occupiedUnits: 95, vacantUnits: 5,
    reservedUnits: 0, maintenanceUnits: 0, vacancyRate: 5, renewalsPending: [1, 2, 0, 1], renewalsPendingTotal: 4,
    expiredContracts: 1, legalCases: 1, chequeReturnsOpen: 2, chequeOutstanding: 35000, chequeStatus: "LEGAL_NOTICE",
    chequeOpening: 0, chequeCollected: 0, renewalsPostedToday: 2, newContractsToday: 1, draftsOpenToday: 0,
    noticesDue: 2, noticeNearestDays: 95, upcomingNotices: 3, upcomingFrom: "2026-12-30", upcomingTo: "2027-03-01",
    ...over,
});

const BRIEF = {
    today: "2026-12-17", monthStart: "2026-12-01", months: ["2026-12", "2027-01", "2027-02", "2027-03"],
    noticeFromDays: 93, noticeToDays: 110, upcomingDays: 105,
    kpis: { buildings: 2, totalUnits: 150, occupiedUnits: 130, occupancyRate: 86.7, vacantUnits: 20, vacancyRate: 13.3,
        occupiedAtMonthStart: 125, occupancyRateAtMonthStart: 83.3, vacantAtMonthStart: 25, vacancyRateAtMonthStart: 16.7,
        chequeOutstanding: 50000, chequeOutstandingCount: 3, chequeOutstandingAtMonthStart: 40000, chequeOutstandingCountAtMonthStart: 2 },
    buildings: [
        row({}),
        row({ propertyId: "pb", nameEn: "Tower B", nameAr: "البرج ب", totalUnits: 50, occupiedUnits: 35, vacantUnits: 15,
            vacancyRate: 30, expiredContracts: 0, legalCases: 0, chequeReturnsOpen: 1, chequeOutstanding: 15000,
            chequeStatus: "PENDING", renewalsPostedToday: 0, newContractsToday: 0, draftsOpenToday: 0, noticesDue: 0,
            noticeNearestDays: null, upcomingNotices: 0, upcomingFrom: null, upcomingTo: null }),
    ],
    totals: row({ propertyId: null, nameEn: null, nameAr: null, totalUnits: 150, vacantUnits: 20, vacancyRate: 13.3,
        chequeReturnsOpen: 3, chequeOutstanding: 50000 }),
};

const counts = (total: number, renewed: number, drafted: number, notRenewing: number, pending: number, pendingNotice: number) =>
    ({ total, renewed, drafted, notRenewing, pending, pendingNotice });
const RENEWALS = {
    days: 100, from: "2026-12-17", to: "2027-03-27", noticeFrom: "2027-03-20", noticeTo: "2027-04-06",
    totals: counts(6, 1, 1, 1, 3, 1),
    managers: [{ userId: "u1", name: "Test Manager", counts: counts(5, 1, 1, 1, 2, 1) }, { userId: null, name: null, counts: counts(1, 0, 0, 0, 1, 0) }],
    buildings: [{ propertyId: "pa", nameEn: "Tower A", nameAr: null, counts: counts(5, 1, 1, 1, 2, 1) }],
};
const ACTIVITY = {
    from: "2026-12-01", to: "2026-12-17", truncated: false,
    users: [{ userId: "u2", name: "Test Drafter", drafted: 1, posted: 0, markedNotRenewing: 1 }],
    items: [{ leaseId: "l1", renewedFromLeaseId: "l0", status: "DRAFT", contractNo: "TWA-12", unitNumber: "101", propertyId: "pa",
        propertyNameEn: "Tower A", propertyNameAr: null, draftedAt: "2026-12-10T08:00:00Z", draftedBy: "u2", draftedByName: "Test Drafter",
        postedAt: null, postedBy: null, postedByName: null }],
};
const bucket = (count: number, amount: number) => ({ count, amount });
const figures = (over: Record<string, unknown> = {}) => ({
    openingCount: 1, openingAmount: 12000, returnedCount: 2, returnedAmount: 18000, collectedAmount: 5000,
    outstandingCount: 3, outstandingAmount: 25000, legalCases: 1, status: "LEGAL_NOTICE",
    ageing: { d0to30: bucket(1, 6000), d31to60: bucket(1, 12000), d61to90: bucket(0, 0), d90plus: bucket(1, 7000) }, ...over,
});
const CHEQUES = {
    from: "2026-01-01", to: "2026-12-31", asOf: "2026-12-17", totals: figures(),
    buildings: [{ propertyId: "pb", nameEn: "Tower B", nameAr: null, figures: figures({ status: "PROMISE_TO_PAY", legalCases: 0 }) }],
    byStatus: [{ status: "LEGAL_NOTICE", count: 1, amount: 6000 }, { status: "PENDING", count: 2, amount: 19000 }],
};

const bodies = vi.hoisted(() => ({ brief: null as unknown, cheques: null as unknown, briefFails: false }));
let urls: string[] = [];

beforeEach(() => {
    urls = [];
    session.role = "TENANT_ADMIN";
    bodies.brief = BRIEF;
    bodies.cheques = CHEQUES;
    bodies.briefFails = false;
    window.history.replaceState(null, "", "/en/dashboard");
    global.fetch = vi.fn(async (u: RequestInfo | URL) => {
        const url = String(u);
        urls.push(url);
        const json = (body: unknown) => ({ ok: true, status: 200, json: async () => body }) as Response;
        if (url.includes("/dashboard/brief")) {
            return bodies.briefFails ? ({ ok: false, status: 500, json: async () => ({}) } as Response) : json(bodies.brief);
        }
        if (url.includes("/dashboard/renewal-activity")) return json(ACTIVITY);
        if (url.includes("/dashboard/renewals")) return json(RENEWALS);
        if (url.includes("/dashboard/cheque-returns")) return json(bodies.cheques);
        if (url.includes("/dashboard/non-renewals")) return json({ months: 3, from: "2026-12-17", to: "2027-03-17", buildings: [] });
        if (url.includes("/dashboard/activities")) return json({ content: [], page: 0, size: 10, totalElements: 0, totalPages: 0 });
        if (url.includes("/dashboard/vacancy")) return json({ totalUnits: 0, occupiedUnits: 0, vacantUnits: 0, reservedUnits: 0, maintenanceUnits: 0, vacancyRate: 0, buildings: [] });
        if (url.includes("/dashboard/properties")) return json([{ id: "pa", nameEn: "Tower A", nameAr: null, totalUnits: 100 }]);
        if (url.includes("monthly")) return json([]);
        if (url.includes("/leases/paged")) return json({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 1 });
        return json(SUMMARY);
    }) as unknown as typeof fetch;
});
afterEach(cleanup);

const renderHome = (messages: typeof en = en, locale = "en") =>
    render(<NextIntlClientProvider locale={locale} messages={messages}><DashboardPage /></NextIntlClientProvider>);

describe("Home tabs", () => {
    it("opens on Brief: the mock-up's KPI cards and six sections, with the older widgets still below", async () => {
        renderHome();
        const brief = await screen.findByTestId("brief");
        expect(screen.getByTestId("home-tab-brief")).toHaveAttribute("aria-selected", "true");
        expect(within(screen.getByTestId("brief-kpi-units")).getByText("150")).toBeInTheDocument();
        expect(screen.getByTestId("brief-kpi-units")).toHaveTextContent("2 buildings");
        expect(screen.getByTestId("brief-kpi-occupied")).toHaveTextContent("Occupancy: 86.7%");
        // 125 to 130 occupied since the first: +4.0%; vacancy 16.7% to 13.3%: -3.4 points; returns 40,000 to 50,000: +25%.
        expect(screen.getByTestId("brief-kpi-occupied-delta")).toHaveTextContent("+4.0%");
        expect(screen.getByTestId("brief-kpi-vacant-delta")).toHaveTextContent("-3.4%");
        expect(screen.getByTestId("brief-kpi-cheques-delta")).toHaveTextContent("+25.0%");
        expect(screen.getByTestId("brief-kpi-cheques")).toHaveTextContent("3 returned cheques");

        // 2. Vacancy bands: 5% Excellent, 30% Attention.
        expect(screen.getByTestId("vacancy-status-pa")).toHaveTextContent("Excellent");
        expect(screen.getByTestId("vacancy-status-pb")).toHaveTextContent("Attention");
        // 3. Renewal pending by month, expired, legal and the total of actions (4 + 1 + 1).
        const a = screen.getByTestId("brief-actions-row-pa");
        expect(a).toHaveTextContent("6");
        expect(within(screen.getByTestId("brief-actions-table")).getAllByRole("columnheader")).toHaveLength(9);
        // 4. Cheque returns with the most urgent follow-up status.
        expect(screen.getByTestId("cheque-status-pa")).toHaveTextContent("Legal notice");
        expect(screen.getByTestId("cheque-status-pb")).toHaveTextContent("Pending");
        expect(screen.getByTestId("brief-cheques-link")).toHaveAttribute("href", "/dashboard/collections?tab=returned");
        // 5. Only buildings with something today. 6. Notice urgency: an expired contract needs immediate action.
        expect(within(screen.getByTestId("brief-daily-table")).queryByText("Tower B")).toBeNull();
        expect(screen.getByTestId("notice-status-pa")).toHaveTextContent("Immediate action");
        expect(within(screen.getByTestId("brief-upcoming-table")).getByText("3 notices")).toBeInTheDocument();
        for (const link of within(brief).getAllByTestId("building-link-pa")) expect(link).toHaveAttribute("href", "/dashboard/properties/pa");

        // The older Home stays reachable on Brief.
        expect(screen.getByTestId("home-kpis")).toBeInTheDocument();
        expect(await screen.findByTestId("portfolio-buildings")).toBeInTheDocument();
        expect(screen.getByTestId("home-vacancy")).toBeInTheDocument();
        expect(screen.getByTestId("home-performance")).toBeInTheDocument();
        expect(screen.queryByTestId("leasing")).toBeNull();
    });

    it("switches to Leasing & renewals, puts it in the URL, and carries the non-renewal and daily-activity cards", async () => {
        renderHome();
        await screen.findByTestId("brief");
        fireEvent.click(screen.getByTestId("home-tab-leasing"));
        expect(window.location.search).toBe("?tab=leasing");
        expect(await screen.findByTestId("leasing-managers-table")).toBeInTheDocument();
        expect(screen.getByTestId("home-tab-leasing")).toHaveAttribute("aria-selected", "true");
        expect(screen.queryByTestId("brief")).toBeNull();
        expect(screen.getByTestId("manager-row-u1")).toHaveTextContent("Test Manager");
        expect(screen.getByTestId("manager-row-none")).toHaveTextContent("Unassigned");
        expect(screen.getByTestId("leasing-kpi-notices")).toHaveTextContent("1");
        expect(await screen.findByTestId("leasing-activity-items")).toHaveTextContent("Not posted yet");
        expect(screen.getByTestId("leasing-activity-users")).toHaveTextContent("Test Drafter");
        expect(urls.some(u => u.includes("/dashboard/renewal-activity?from=2026-12-01&to=2026-12-17"))).toBe(true);
        expect(screen.getByTestId("home-non-renewal")).toBeInTheDocument();
        expect(screen.getByTestId("home-activities")).toBeInTheDocument();

        fireEvent.click(screen.getByTestId("home-tab-brief"));
        expect(window.location.search).toBe("");
        expect(await screen.findByTestId("brief")).toBeInTheDocument();
    });

    it("opens Cheque returns from the URL: the year's figures, ageing, status and buildings", async () => {
        window.history.replaceState(null, "", "/en/dashboard?tab=cheques");
        renderHome();
        expect(await screen.findByTestId("cr-ageing-table")).toBeInTheDocument();
        expect(urls.some(u => u.includes("/dashboard/cheque-returns?from=2026-01-01&to=2026-12-31"))).toBe(true);
        expect(screen.getByTestId("cr-kpi-collected")).toHaveTextContent("5,000");
        expect(screen.getByTestId("cr-age-d90plus")).toHaveTextContent("7,000");
        expect(screen.getByTestId("cr-status-table")).toHaveTextContent("Legal notice");
        expect(screen.getByTestId("cr-row-pb")).toHaveTextContent("Promise to pay");
        expect(screen.getByTestId("cheque-returns-link-buildings")).toHaveAttribute("href", "/dashboard/collections?tab=returned");

        fireEvent.change(screen.getByTestId("cheque-returns-year"), { target: { value: "2025" } });
        await screen.findByTestId("cr-ageing-table");
        expect(urls.some(u => u.includes("from=2025-01-01&to=2025-12-31"))).toBe(true);
    });

    it("says so when there is nothing: no buildings, no returns", async () => {
        bodies.brief = { ...BRIEF, buildings: [], totals: row({ propertyId: null }) };
        bodies.cheques = { ...CHEQUES, buildings: [], byStatus: [] };
        renderHome();
        expect(await screen.findByTestId("brief-cheques-empty")).toHaveTextContent(en.HomeTabs.noChequeReturns);
        expect(screen.getByTestId("brief-daily-empty")).toHaveTextContent(en.HomeTabs.noActivityToday);
        expect(screen.getByTestId("brief-notices-empty")).toBeInTheDocument();
        fireEvent.click(screen.getByTestId("home-tab-cheques"));
        expect(await screen.findByTestId("cr-status-empty")).toHaveTextContent(en.HomeTabs.noOutstandingReturns);
        expect(screen.getByTestId("cr-buildings-empty")).toBeInTheDocument();
    });

    it("keeps the rest of Home when the Brief read fails", async () => {
        bodies.briefFails = true;
        renderHome();
        await waitFor(() => expect(screen.getByTestId("brief-state")).toHaveTextContent(en.HomeTabs.loadFailed));
        expect(screen.getByTestId("home-kpis")).toBeInTheDocument();
    });

    it("reads in Arabic", async () => {
        renderHome(ar as typeof en, "ar");
        await screen.findByTestId("brief");
        expect(screen.getByTestId("home-tab-leasing")).toHaveTextContent(ar.HomeTabs.tab.leasing);
        expect(screen.getByTestId("vacancy-status-pb")).toHaveTextContent(ar.HomeTabs.vacancyStatus.ATTENTION);
        expect(screen.getByTestId("cheque-status-pa")).toHaveTextContent(ar.HomeTabs.followUpStatus.LEGAL_NOTICE);
    });
});
