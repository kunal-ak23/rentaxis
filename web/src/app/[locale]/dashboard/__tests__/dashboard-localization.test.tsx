import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import * as fs from "node:fs";
import * as path from "node:path";

import ar from "../../../../../messages/ar.json";
import en from "../../../../../messages/en.json";

vi.mock("next-auth/react", () => ({
    useSession: () => ({ data: { user: { name: "Tutorial Admin", role: "TENANT_ADMIN" } } }),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("@/components/dashboard/FollowUpsWidget", () => ({ default: () => null }));

import DashboardPage from "../page";

/**
 * The dashboard home is the first screen anyone sees after signing in, and it
 * had no useTranslations call at all — every label was an English literal, even
 * though a Dashboard namespace with 24 translated keys already existed and sat
 * unused.
 */

const SUMMARY = {
    totalProperties: 1,
    totalUnits: 3,
    occupiedUnits: 0,
    vacantUnits: 3,
    occupancyRate: 0,
    activeLeases: 0,
    draftLeases: 3,
    expiringLeases: 0,
    overdueAmount: 0,
    collectedAmount: 0,
    pendingThisMonthAmount: 0,
    totalRentRevenue: 0,
    dueThisMonth: 3667,
    collectedAgainstDueThisMonth: 0,
    collectedArrears: 139550,
    collectedAdvance: 0,
    recentActivity: [],
};

const PROPERTIES = [{ id: "p1", nameEn: "Tower One", nameAr: "البرج الأول", code: "T1", buildings: 0, totalUnits: 3,
    occupiedUnits: 1, reservedUnits: 1, vacantUnits: 1, maintenanceUnits: 0, occupancyRate: 33.3, expiringIn30Days: 0,
    expiringIn90Days: 1, dueThisMonth: 5000, collectedThisMonth: 2500, dueLastMonth: 5000, collectedLastMonth: 5000,
    pendingThisMonth: 2500, overdueAmount: 1200 }];
const UNITS = {
    content: [
        { unitId: "u1", unitNumber: "101", buildingId: null, buildingNameEn: null, buildingNameAr: null, floor: "1", status: "OCCUPIED",
          contractId: "l1", tenantNameEn: "Sara", tenantNameAr: "سارة", contractStart: "2026-01-01", contractEnd: "2026-12-31",
          monthlyRent: 5000, note: "EXPIRING", noteDate: "2026-12-31" },
        { unitId: "u2", unitNumber: "102", buildingId: null, buildingNameEn: null, buildingNameAr: null, floor: "1", status: "VACANT",
          contractId: null, tenantNameEn: null, tenantNameAr: null, contractStart: null, contractEnd: null, monthlyRent: null,
          note: "READY_TO_LEASE", noteDate: null },
        { unitId: "u3", unitNumber: "103", buildingId: null, buildingNameEn: null, buildingNameAr: null, floor: "1", status: "RESERVED",
          contractId: "l3", tenantNameEn: "Omar", tenantNameAr: null, contractStart: "2027-01-01", contractEnd: "2027-12-31",
          monthlyRent: 4000, note: "BOOKING", noteDate: "2027-01-01" },
    ],
    page: 0, size: 10, totalElements: 3, totalPages: 1, floors: ["1"], buildings: [],
    statusCounts: { OCCUPIED: 1, RESERVED: 1, VACANT: 1, MAINTENANCE: 0 },
};

// Home's lower cards (client request, 15 Dec 2026).
const VACANCY = {
    totalUnits: 3, occupiedUnits: 1, vacantUnits: 1, reservedUnits: 1, maintenanceUnits: 0, vacancyRate: 33.3,
    buildings: [{ propertyId: "p1", nameEn: "Tower A", nameAr: "البرج أ", totalUnits: 3, occupiedUnits: 1, vacantUnits: 1,
        reservedUnits: 1, maintenanceUnits: 0, vacancyRate: 33.3 }],
};
const NON_RENEWALS = {
    months: 3, from: "2026-12-15", to: "2027-03-15",
    buildings: [{ propertyId: "p1", nameEn: "Tower A", nameAr: "البرج أ", totalUnits: 3, nonRenewalUnits: 1, percent: 33.3,
        holdoverUnits: 0, lastEnd: "2027-01-31", monthsAhead: 2 }],
};
const ACTIVITIES = {
    content: [{ leaseId: "l1", at: "2026-12-15T06:45:00Z", userId: "u1", userName: "Test User", type: "RENEWAL",
        contractNo: "TA-1", unitNumber: "101", propertyId: "p1", propertyNameEn: "Tower A", propertyNameAr: "البرج أ",
        tenantNameEn: "Test Tenant", tenantNameAr: null }],
    page: 0, size: 10, totalElements: 1, totalPages: 1,
};

beforeEach(() => {
    // Home's tab is in the URL; a test that opens Leasing must not leave the next one there.
    window.history.replaceState(null, "", "/");
    global.fetch = vi.fn(async (url: unknown) => {
        const u = String(url);
        if (u.includes("monthly")) return { ok: true, json: async () => [] } as Response;
        if (u.includes("/leases/paged")) return { ok: true, json: async () => ({ content: [], totalElements: 2, totalPages: 1, number: 0, size: 1 }) } as Response;
        if (u.includes("/dashboard/summary")) return { ok: true, json: async () => SUMMARY } as Response;
        if (u.includes("/units?")) return { ok: true, json: async () => UNITS } as Response;
        if (u.includes("/dashboard/properties")) return { ok: true, json: async () => PROPERTIES } as Response;
        if (u.includes("/dashboard/vacancy")) return { ok: true, json: async () => VACANCY } as Response;
        if (u.includes("/dashboard/non-renewals")) return { ok: true, json: async () => NON_RENEWALS } as Response;
        if (u.includes("/dashboard/activities")) return { ok: true, json: async () => ACTIVITIES } as Response;
        return { ok: true, json: async () => [] } as Response;
    }) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.clearAllMocks();
});

function renderAr() {
    return render(
        <NextIntlClientProvider locale="ar" messages={ar}>
            <DashboardPage />
        </NextIntlClientProvider>,
    );
}

describe("dashboard home localization", () => {
    it("renders its cards and totals in Arabic", async () => {
        renderAr();

        await waitFor(() =>
            expect(screen.getByText(ar.Dashboard.collectedAgainstDues)).toBeInTheDocument(),
        );
        expect(screen.getByText(ar.Dashboard.pendingThisMonth)).toBeInTheDocument();
        // Spec §1a/§6: the pipeline, "Needs you now" and Unit Status replaced the portfolio snapshot.
        expect(await screen.findByText(ar.Today.pipelineTitle)).toBeInTheDocument();
        expect(screen.getByText(ar.Today.title)).toBeInTheDocument();
        expect(screen.getByTestId("kpi-unit-status")).toHaveTextContent(ar.Today.unitStatus);
        expect(await screen.findByTestId("portfolio-buildings")).toHaveTextContent(ar.Portfolio.ourBuildings);
        expect(screen.getByText(ar.Dashboard.portfolioTitle)).toBeInTheDocument();
        // Home opens with the tiles only; a tile opens its units.
        fireEvent.click(await screen.findByTestId("building-tile-p1"));
        expect(await screen.findByTestId("portfolio-unit-row-u1")).toHaveTextContent(ar.Portfolio.status.OCCUPIED);
        expect(await screen.findByTestId("home-vacancy")).toHaveTextContent(ar.HomeCards.vacancyTitle);
        // Home's tabs (16 Dec 2026): non-renewals and the day's contracts moved to Leasing & renewals.
        fireEvent.click(screen.getByTestId("home-tab-leasing"));
        expect(screen.getByTestId("home-tab-leasing")).toHaveTextContent(ar.HomeTabs.tab.leasing);
        expect(await screen.findByTestId("home-non-renewal-table")).toHaveTextContent("البرج أ");
        expect(await screen.findByTestId("home-activities-table")).toHaveTextContent(ar.HomeCards.typeRenewal);
        expect(screen.getByText(ar.Dashboard.newLease)).toBeInTheDocument();
    });

    it("leaves no English card label on the Arabic page", async () => {
        const { container } = renderAr();
        await waitFor(() =>
            expect(screen.getByText(ar.Dashboard.collectedAgainstDues)).toBeInTheDocument(),
        );
        fireEvent.click(await screen.findByTestId("building-tile-p1"));
        await screen.findByTestId("portfolio-unit-row-u3");
        const brief = container.textContent ?? "";
        fireEvent.click(screen.getByTestId("home-tab-leasing"));
        await screen.findByTestId("home-activities-table");
        const text = brief + (container.textContent ?? "");

        for (const literal of [
            "Collected against this month", "arrears collected", "Pending this month", "Portfolio snapshot",
            "Current totals", "Draft leases", "Vacant units", "New lease", "Export",
            "Recent activity", "Requires follow-up",
            // The two summary widgets, previously stubbed out of this test and
            // therefore the last English text left on the Arabic dashboard.
            "Overdue payments", "Cheques to deposit", "View all",
            // PR 3's Home blocks.
            "Contract pipeline", "Needs you now", "Unit Status", "Settlement due", "Draft contracts to post",
            "Nothing needs you right now", "No properties yet", "Occupied", "Vacant",
            // The buildings section (client request, Dec 2026).
            "Our Buildings", "Unit Details", "Key insights", "Ready to let", "Booking", "Reserved", "Filters",
            "Monthly collection", "Building overview", "Showing", "Portfolio Dashboard", "Performance", "vs last month",
            // Home's lower cards (15 Dec 2026).
            "Building-wise Vacancy", "Non Renewal Buildings", "Daily Activities", "Remarks", "Expiring in next",
            "Contract Renewal", "Renewal processed", "View All", "View report", "Holdover",
            // Home's tabs (16 Dec 2026).
            "Brief", "Leasing & renewals", "Cheque returns", "Collections & units", "Renewals due in",
            "Renewal activity", "Could not load",
        ]) {
            expect(text, `"${literal}" should not appear on the Arabic dashboard`).not.toContain(literal);
        }
    });

    it("greets by time of day rather than always saying good morning", async () => {
        // The greeting was the literal "Good morning, {name}" at every hour, so
        // an afternoon demo opened on "Good morning".
        vi.useFakeTimers({ shouldAdvanceTime: true });
        vi.setSystemTime(new Date("2026-09-10T15:30:00"));

        renderAr();
        await waitFor(() =>
            expect(screen.getByText(ar.Dashboard.collectedAgainstDues)).toBeInTheDocument(),
        );

        const afternoon = ar.Dashboard.greetingAfternoon.replace("{name}", "Tutorial");
        const morning = ar.Dashboard.greetingMorning.replace("{name}", "Tutorial");
        expect(screen.getByText(afternoon)).toBeInTheDocument();
        expect(screen.queryByText(morning)).toBeNull();
    });

    it("has a genuinely different Arabic string for every key the page calls", () => {
        const source = fs.readFileSync(path.join(__dirname, "..", "page.tsx"), "utf8");
        const keys = [...new Set([...source.matchAll(/\bt\("([^"]+)"/g)].map((m) => m[1]))];
        expect(keys.length).toBeGreaterThan(15);

        const arNs = ar.Dashboard as Record<string, string>;
        const enNs = en.Dashboard as Record<string, string>;
        const todayKeys = [...new Set([...source.matchAll(/\btToday\("([^"]+)"/g)].map((m) => m[1]))];
        const arToday = ar.Today as Record<string, string>;
        expect(todayKeys.length).toBeGreaterThan(2);
        expect(todayKeys.filter((k) => !(k in arToday) || arToday[k] === (en.Today as Record<string, string>)[k])).toEqual([]);

        // A key that is missing renders as its own key path; a key whose Arabic
        // value is still the English text renders English. Parity alone sees
        // neither.
        expect(keys.filter((k) => !(k in arNs)), "keys absent from ar.json").toEqual([]);
        expect(keys.filter((k) => arNs[k] === enNs[k]), "keys still holding English").toEqual([]);
    });
});
