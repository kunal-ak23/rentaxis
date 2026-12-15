import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import ar from "../../../../../messages/ar.json";
import en from "../../../../../messages/en.json";
import type { PortfolioProperty, PortfolioUnitRow, PortfolioUnitsPage } from "@/lib/api/portfolioDashboard";

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));
vi.mock("@/lib/businessDate", () => ({ businessTodayIso: () => "2026-12-14" }));

import PortfolioSection from "../PortfolioSection";

function property(i: number, over: Partial<PortfolioProperty> = {}): PortfolioProperty {
    return {
        id: `p${i}`, nameEn: `Building ${i}`, nameAr: `المبنى ${i}`, code: `B${i}`, buildings: 0, totalUnits: 50,
        occupiedUnits: 46, reservedUnits: 0, vacantUnits: 4, maintenanceUnits: 0, occupancyRate: 92,
        expiringIn30Days: 1, expiringIn90Days: 2, dueThisMonth: 57000, collectedThisMonth: 52000, dueLastMonth: 57000,
        collectedLastMonth: 48000, pendingThisMonth: 5000, overdueAmount: 13500, ...over,
    };
}

function unit(n: number, over: Partial<PortfolioUnitRow> = {}): PortfolioUnitRow {
    return {
        unitId: `u${n}`, unitNumber: `${100 + n}`, buildingId: null, buildingNameEn: null, buildingNameAr: null, floor: "1",
        status: "OCCUPIED", contractId: `l${n}`, tenantNameEn: `Tenant ${n}`, tenantNameAr: null, contractStart: "2026-01-01",
        contractEnd: "2027-01-31", monthlyRent: 4500, note: null, noteDate: null, ...over,
    };
}

/** The units endpoint over 12 units of the picked property, honouring page/size/status/floor. */
let calls: string[] = [];
const ALL = [
    unit(1),
    unit(2, { note: "RENEWAL_BOOKED", noteDate: "2027-02-01" }),
    unit(3, { note: "NEXT_CONTRACT", noteDate: "2027-02-01" }),
    unit(4, { note: "LEAVING", noteDate: "2027-01-15" }),
    ...Array.from({ length: 5 }, (_, i) => unit(i + 5)),
    unit(10, { status: "VACANT", contractId: null, tenantNameEn: null, contractEnd: null, monthlyRent: null, note: "READY_TO_LEASE", floor: "2", unitNumber: "201" }),
    unit(11, { status: "RESERVED", tenantNameEn: "Booked", note: "BOOKING", noteDate: "2027-01-01", floor: "2", unitNumber: "202" }),
    unit(12, { note: "EXPIRING", noteDate: "2026-12-24", floor: "2", unitNumber: "203" }),
];

beforeEach(() => {
    calls = [];
    window.localStorage.clear();
    global.fetch = vi.fn(async (u: RequestInfo | URL) => {
        const url = new URL(String(u), "http://x");
        calls.push(String(u));
        const q = url.searchParams;
        const rows = ALL.filter(r => (!q.get("status") || r.status === q.get("status")) && (!q.get("floor") || r.floor === q.get("floor")));
        const page = Number(q.get("page") ?? 0);
        const size = Number(q.get("size") ?? 10);
        const body: PortfolioUnitsPage = {
            content: rows.slice(page * size, page * size + size), page, size, totalElements: rows.length,
            totalPages: Math.ceil(rows.length / size), floors: ["1", "2"], buildings: [],
            statusCounts: { OCCUPIED: 10, RESERVED: 1, VACANT: 1, MAINTENANCE: 0 },
        };
        return { ok: true, status: 200, json: async () => body } as Response;
    }) as unknown as typeof fetch;
});
afterEach(() => cleanup());

function renderSection(properties: PortfolioProperty[], locale: "en" | "ar" = "en", canOpenProperty = true) {
    return render(
        <NextIntlClientProvider locale={locale} messages={locale === "ar" ? ar : en}>
            <PortfolioSection properties={properties} canOpenProperty={canOpenProperty} onRefresh={() => {}} />
        </NextIntlClientProvider>,
    );
}

/** Home opens with the tiles only (client mockup, 15 Dec 2026); a tile opens its building's units. */
function renderOpen(properties: PortfolioProperty[], locale: "en" | "ar" = "en", canOpenProperty = true) {
    const r = renderSection(properties, locale, canOpenProperty);
    fireEvent.click(screen.getByTestId(`building-tile-${properties[0].id}`));
    return r;
}

const text = (el: HTMLElement) => (el.textContent ?? "").replace(/[⁨⁩]/g, "").replace(/ /g, " ");

describe("PortfolioSection — building tiles", () => {
    it("shows one tile per building with its units and occupancy under a dark bar, none open", () => {
        renderSection([property(1), property(2, { occupancyRate: 61.6, totalUnits: 20 })]);
        const tiles = within(screen.getByTestId("portfolio-tiles")).getAllByRole("button");
        expect(tiles).toHaveLength(2);
        expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "false");
        expect(screen.getByTestId("building-tile-p2")).toHaveAttribute("aria-expanded", "false");
        expect(screen.getByTestId("building-tile-p2")).toHaveTextContent("62% occupied");
        expect(screen.getByTestId("building-tile-p2")).toHaveTextContent("20 units");
        expect(text(screen.getByRole("heading", { level: 2 }))).toBe("Our Buildings (2)");
        expect(screen.getByTestId("portfolio-view-all")).toHaveAttribute("href", "/dashboard/properties");
        // Five to a row on a desktop, as the mockup.
        expect(screen.getByTestId("portfolio-tiles").className).toContain("xl:grid-cols-5");
        expect(document.getElementById("unit-status")).toBe(screen.getByTestId("portfolio-buildings"));
        // Home opens short: no unit details and no units read until a tile is clicked.
        expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
        expect(calls).toEqual([]);
    });

    it("a tile opens that building's units; clicking it again, or Close, closes them", async () => {
        renderSection([property(1), property(2)]);
        fireEvent.click(screen.getByTestId("building-tile-p2"));
        expect(screen.getByTestId("building-tile-p2")).toHaveAttribute("aria-pressed", "true");
        expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "false");
        await waitFor(() => expect(calls.at(-1)).toBe("/api/proxy/v1/dashboard/properties/p2/units?page=0&size=10"));
        expect(screen.getByRole("heading", { name: "Building 2 – Unit Details" })).toBeInTheDocument();
        // The building select and the tiles are one choice.
        expect(screen.getByTestId("portfolio-filter-building")).toHaveValue("p2");
        fireEvent.change(screen.getByTestId("portfolio-filter-building"), { target: { value: "p1" } });
        expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "true");
        fireEvent.click(screen.getByTestId("building-tile-p1"));
        expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
        fireEvent.click(screen.getByTestId("building-tile-p2"));
        fireEvent.click(screen.getByTestId("portfolio-close"));
        expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
    });

    it("leaves View All out for a role that cannot open the property pages", () => {
        renderSection([property(1)], "en", false);
        expect(screen.queryByTestId("portfolio-view-all")).toBeNull();
    });

    it("opens the first building's units when the sidebar's Unit Status brings the user here", async () => {
        window.history.replaceState(null, "", "#unit-status");
        try {
            renderSection([property(1), property(2)]);
            expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "true");
            await waitFor(() => expect(calls.at(-1)).toContain("/dashboard/properties/p1/units"));
            // Closed again, it stays closed.
            fireEvent.click(screen.getByTestId("portfolio-close"));
            expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
        } finally {
            window.history.replaceState(null, "", window.location.pathname);
        }
    });

    // Plain anchors stand in for the sidebar's Next Link (the href is all the section reads).
    const UNIT_STATUS_LINK = "/dashboard#unit-status";
    const OTHER_PAGE_LINK = "/dashboard/properties#unit-status";

    it("opens the first building when the sidebar's Unit Status is clicked on Home itself (pushState, no hashchange)", async () => {
        window.history.replaceState(null, "", "/dashboard");
        try {
            render(
                <NextIntlClientProvider locale="en" messages={en}>
                    {/* As a Next Link: the click is handled in script and the hash pushed, so no hashchange fires. */}
                    <a href={UNIT_STATUS_LINK} data-testid="sidebar-unit-status"
                        onClick={e => { e.preventDefault(); window.history.pushState(null, "", "/dashboard#unit-status"); }}>
                        Unit Status
                    </a>
                    <PortfolioSection properties={[property(1), property(2)]} canOpenProperty onRefresh={() => {}} />
                </NextIntlClientProvider>,
            );
            expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
            fireEvent.click(screen.getByTestId("sidebar-unit-status"));
            expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "true");
            await waitFor(() => expect(calls.at(-1)).toContain("/dashboard/properties/p1/units"));
            // Closed, then the link clicked again: open again.
            fireEvent.click(screen.getByTestId("portfolio-close"));
            expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
            fireEvent.click(screen.getByTestId("sidebar-unit-status"));
            expect(screen.getByTestId("building-tile-p1")).toHaveAttribute("aria-pressed", "true");
            // A modified click (a new tab) is not an arrival here.
            fireEvent.click(screen.getByTestId("portfolio-close"));
            fireEvent.click(screen.getByTestId("sidebar-unit-status"), { ctrlKey: true });
            expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
        } finally {
            window.history.replaceState(null, "", "/");
        }
    });

    it("leaves the tiles closed for a click on a link elsewhere", () => {
        window.history.replaceState(null, "", "/dashboard");
        try {
            render(
                <NextIntlClientProvider locale="en" messages={en}>
                    <a href={OTHER_PAGE_LINK} data-testid="other" onClick={e => e.preventDefault()}>x</a>
                    <PortfolioSection properties={[property(1)]} canOpenProperty onRefresh={() => {}} />
                </NextIntlClientProvider>,
            );
            fireEvent.click(screen.getByTestId("other"));
            expect(screen.queryByTestId("portfolio-open-building")).toBeNull();
        } finally {
            window.history.replaceState(null, "", "/");
        }
    });

    it("offers a search box only past 30 buildings, and it narrows the tiles", () => {
        const { unmount } = renderSection(Array.from({ length: 30 }, (_, i) => property(i + 1)));
        expect(screen.queryByTestId("portfolio-search")).toBeNull();
        unmount();
        renderSection(Array.from({ length: 31 }, (_, i) => property(i + 1)));
        fireEvent.change(screen.getByTestId("portfolio-search"), { target: { value: "Building 3" } });
        const shown = within(screen.getByTestId("portfolio-tiles")).getAllByRole("button").map(b => b.getAttribute("data-testid"));
        expect(shown).toEqual(["building-tile-p3", "building-tile-p30", "building-tile-p31"]);
        fireEvent.change(screen.getByTestId("portfolio-search"), { target: { value: "nothing like it" } });
        expect(screen.getByTestId("portfolio-search-empty")).toBeInTheDocument();
    });
});

describe("PortfolioSection — unit details", () => {
    it("tabulates the units with status pills, notes and the contract link", async () => {
        renderOpen([property(1)]);
        const occupied = await screen.findByTestId("portfolio-unit-row-u1");
        expect(occupied).toHaveAttribute("data-status", "OCCUPIED");
        expect(text(occupied)).toContain("Tenant 1");
        expect(text(occupied)).toContain("4,500.00");
        expect(screen.getByTestId("portfolio-unit-contract-u1")).toHaveAttribute("href", "/dashboard/leases/l1");
        expect(screen.getByTestId("portfolio-unit-status-u1")).toHaveTextContent("Occupied");
        expect(text(screen.getByTestId("portfolio-band"))).toContain("Total units50");
        expect(text(screen.getByTestId("portfolio-showing"))).toBe("Showing 1–10 of 12 units");
    });

    it("filters by floor and status, from page one", async () => {
        renderOpen([property(1)]);
        await screen.findByTestId("portfolio-unit-row-u1");
        fireEvent.click(screen.getByTestId("portfolio-next"));
        await waitFor(() => expect(calls.at(-1)).toContain("page=1"));
        fireEvent.change(screen.getByTestId("portfolio-filter-floor"), { target: { value: "2" } });
        await waitFor(() => expect(calls.at(-1)).toBe("/api/proxy/v1/dashboard/properties/p1/units?floor=2&page=0&size=10"));
        fireEvent.change(screen.getByTestId("portfolio-filter-status"), { target: { value: "VACANT" } });
        await waitFor(() => expect(calls.at(-1)).toBe("/api/proxy/v1/dashboard/properties/p1/units?floor=2&status=VACANT&page=0&size=10"));
        const row = await screen.findByTestId("portfolio-unit-row-u10");
        expect(text(row)).toContain("Ready to let");
        expect(screen.queryByTestId("portfolio-unit-row-u11")).toBeNull();
        expect(text(screen.getByTestId("portfolio-showing"))).toBe("Showing 1–1 of 1 units");
    });

    it("calls a booking a renewal only when it renews the current contract", async () => {
        renderOpen([property(1)]);
        await screen.findByTestId("portfolio-unit-row-u1");
        expect(text(screen.getByTestId("portfolio-unit-row-u2"))).toContain("Renewal from 01/02/2027");
        expect(text(screen.getByTestId("portfolio-unit-row-u3"))).toContain("Next contract from 01/02/2027");
        expect(text(screen.getByTestId("portfolio-unit-row-u3"))).not.toContain("Renewal");
    });

    it("marks a tenancy on its way out (notice given or terminated) as leaving, in amber", async () => {
        renderOpen([property(1)]);
        const row = await screen.findByTestId("portfolio-unit-row-u4");
        expect(text(row)).toContain("Leaving on 15/01/2027");
        const note = within(row).getByText((_, el) => el?.tagName === "TD" && text(el as HTMLElement) === "Leaving on 15/01/2027");
        expect(note.className).toContain("amber");
    });

    it("Refresh goes back to page one", async () => {
        renderOpen([property(1)]);
        await screen.findByTestId("portfolio-unit-row-u1");
        fireEvent.click(screen.getByTestId("portfolio-next"));
        await screen.findByTestId("portfolio-unit-row-u11");
        fireEvent.click(screen.getByTestId("portfolio-refresh"));
        await waitFor(() => expect(calls.at(-1)).toBe("/api/proxy/v1/dashboard/properties/p1/units?page=0&size=10"));
        await screen.findByTestId("portfolio-unit-row-u1");
        expect(text(screen.getByTestId("portfolio-showing"))).toBe("Showing 1–10 of 12 units");
    });

    it("pages forward and back", async () => {
        renderOpen([property(1)]);
        await screen.findByTestId("portfolio-unit-row-u1");
        expect(screen.getByTestId("portfolio-prev")).toBeDisabled();
        fireEvent.click(screen.getByTestId("portfolio-next"));
        const reserved = await screen.findByTestId("portfolio-unit-row-u11");
        expect(text(reserved)).toContain("Booking · starts 01/01/2027");
        expect(text(screen.getByTestId("portfolio-unit-row-u12"))).toContain("Ends in 10 days");
        expect(text(screen.getByTestId("portfolio-showing"))).toBe("Showing 11–12 of 12 units");
        expect(screen.getByTestId("portfolio-next")).toBeDisabled();
        fireEvent.click(screen.getByTestId("portfolio-prev"));
        await screen.findByTestId("portfolio-unit-row-u1");
    });

    it("states the building's key insights and the month's collection", async () => {
        renderOpen([property(1)]);
        await screen.findByTestId("portfolio-unit-row-u1");
        expect(text(screen.getByTestId("portfolio-insight-collection"))).toBe("Collection up 8.3% vs last month");
        expect(text(screen.getByTestId("portfolio-insight-expiring"))).toBe("2 contracts expiring in the next 90 days");
        expect(text(screen.getByTestId("portfolio-insight-vacant"))).toBe("4 units vacant (8% of total)");
        expect(text(screen.getByTestId("portfolio-insight-overdue"))).toBe("AED 13,500 overdue, please follow up");
        expect(within(screen.getByTestId("portfolio-insight-overdue")).getByRole("link"))
            .toHaveAttribute("href", "/dashboard/collections?tab=overdue&propertyId=p1");
        expect(text(screen.getByTestId("portfolio-collection"))).toContain("AED 52,000 / AED 57,000");
        expect(text(screen.getByTestId("portfolio-collection"))).toContain("91% collected");
        expect(screen.getByTestId("portfolio-view-report")).toHaveAttribute("href", "/dashboard/properties/p1");
    });

    it("hides View full report from a role that cannot open the property", async () => {
        renderOpen([property(1)], "en", false);
        await screen.findByTestId("portfolio-unit-row-u1");
        expect(screen.queryByTestId("portfolio-view-report")).toBeNull();
    });
});

describe("PortfolioSection — Arabic (RTL)", () => {
    it("renders in Arabic with numbers isolated left-to-right and logical spacing only", async () => {
        const { container } = renderOpen([property(1)], "ar");
        const row = await screen.findByTestId("portfolio-unit-row-u1");
        expect(screen.getByTestId("building-tile-p1")).toHaveTextContent("المبنى 1");
        expect(screen.getByTestId("building-tile-p1")).toHaveTextContent(ar.Portfolio.occupiedPct.replace("{percent}", "92"));
        expect(screen.getByTestId("portfolio-unit-status-u1")).toHaveTextContent(ar.Portfolio.status.OCCUPIED);
        expect(screen.getByRole("heading", { name: ar.Portfolio.unitDetails.replace("{name}", "المبنى 1") })).toBeInTheDocument();
        expect(row.querySelector("bdi[dir='ltr']")?.textContent).toBe("101");
        expect(screen.getByTestId("portfolio-insights")).toHaveTextContent(ar.Portfolio.keyInsights);
        const html = container.innerHTML;
        for (const physical of [/\bml-\d/, /\bmr-\d/, /\bpl-\d/, /\bpr-\d/, /\btext-left\b/, /\btext-right\b/, /\bleft-\d/, /\bright-\d/]) {
            expect(html, String(physical)).not.toMatch(physical);
        }
        expect(screen.getByTestId("portfolio-view-all")).toHaveTextContent(ar.Portfolio.viewAll);
        for (const english of ["Occupied", "Vacant", "Key insights", "Unit Details", "Showing", "Filters", "Our Buildings", "View All", "Close"]) {
            expect(container.textContent).not.toContain(english);
        }
    });
});
