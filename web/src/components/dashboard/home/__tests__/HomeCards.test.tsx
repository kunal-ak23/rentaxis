import { cleanup, render, screen, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import ar from "../../../../../messages/ar.json";
import en from "../../../../../messages/en.json";
import type { DashboardActivity, DashboardVacancy, NonRenewalBuildings } from "@/lib/api/portfolioDashboard";
import { activityStamp } from "@/lib/dashboard/portfolio";
import { vacancyAxis } from "../VacancyCard";

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));

import VacancyCard from "../VacancyCard";
import NonRenewalCard from "../NonRenewalCard";
import DailyActivitiesCard from "../DailyActivitiesCard";

afterEach(() => cleanup());

const text = (el: HTMLElement) => (el.textContent ?? "").replace(/[⁨⁩]/g, "").replace(/ /g, " ");

function inLocale(node: React.ReactNode, locale: "en" | "ar" = "en") {
    return render(<NextIntlClientProvider locale={locale} messages={locale === "ar" ? ar : en}>{node}</NextIntlClientProvider>);
}

const VACANCY: DashboardVacancy = {
    totalUnits: 1082, occupiedUnits: 1016, vacantUnits: 54, reservedUnits: 12, maintenanceUnits: 0, vacancyRate: 4.9907,
    buildings: [
        { propertyId: "a", nameEn: "Tower A", nameAr: "البرج أ", totalUnits: 48, occupiedUnits: 47, vacantUnits: 1, reservedUnits: 0, maintenanceUnits: 0, vacancyRate: 2.0833 },
        { propertyId: "b", nameEn: "Tower B", nameAr: null, totalUnits: 20, occupiedUnits: 20, vacantUnits: 0, reservedUnits: 0, maintenanceUnits: 0, vacancyRate: 0 },
        { propertyId: "c", nameEn: "Tower C", nameAr: null, totalUnits: 25, occupiedUnits: 23, vacantUnits: 2, reservedUnits: 0, maintenanceUnits: 0, vacancyRate: 8 },
    ],
};

const NON_RENEWALS: NonRenewalBuildings = {
    months: 3, from: "2026-12-15", to: "2027-03-15",
    buildings: [
        { propertyId: "a", nameEn: "Tower A", nameAr: "البرج أ", totalUnits: 22, nonRenewalUnits: 3, percent: 13.636, holdoverUnits: 0, lastEnd: "2027-03-01", monthsAhead: 3 },
        { propertyId: "c", nameEn: "Tower C", nameAr: null, totalUnits: 24, nonRenewalUnits: 1, percent: 4.1667, holdoverUnits: 0, lastEnd: "2027-01-01", monthsAhead: 1 },
        { propertyId: "d", nameEn: "Tower D", nameAr: null, totalUnits: 10, nonRenewalUnits: 1, percent: 10, holdoverUnits: 1, lastEnd: null, monthsAhead: 0 },
        { propertyId: "e", nameEn: "Tower E", nameAr: null, totalUnits: 10, nonRenewalUnits: 2, percent: 20, holdoverUnits: 1, lastEnd: "2027-01-10", monthsAhead: 1 },
    ],
};

function activity(over: Partial<DashboardActivity>): DashboardActivity {
    return {
        leaseId: "l1", at: "2026-12-15T06:45:00Z", userId: "u1", userName: "Test User", type: "RENEWAL", contractNo: "TA-1",
        unitNumber: "101", propertyId: "a", propertyNameEn: "Tower A", propertyNameAr: "البرج أ", tenantNameEn: "Test Tenant",
        tenantNameAr: null, ...over,
    };
}

describe("Building-wise Vacancy", () => {
    it("shows the overall vacancy in the donut, the legend counts and a labelled bar per building", () => {
        inLocale(<VacancyCard data={VACANCY} />);
        const card = screen.getByTestId("home-vacancy");
        expect(within(card).getByRole("heading", { level: 2 })).toHaveTextContent("Building-wise Vacancy");
        expect(text(screen.getByTestId("home-vacancy-rate"))).toBe("5.0%");
        expect(text(screen.getByTestId("legend-occupied"))).toBe("1,016");
        expect(text(screen.getByTestId("legend-vacant"))).toBe("54");
        expect(text(screen.getByTestId("legend-reserved"))).toBe("12");
        // Maintenance is drawn only when there is some.
        expect(screen.queryByTestId("legend-maintenance")).toBeNull();
        const bars = within(screen.getByTestId("home-vacancy-bars")).getAllByRole("listitem");
        expect(bars.map(b => text(b))).toEqual(["2.1%Tower A", "0.0%Tower B", "8.0%Tower C"]);
        expect(screen.getByTestId("home-vacancy-help")).toHaveTextContent(/vacant units out of all units/);
    });

    it("lists maintenance when there is some, says so when there are no units, and when it failed", () => {
        const { unmount } = inLocale(<VacancyCard data={{ ...VACANCY, maintenanceUnits: 3 }} />);
        expect(text(screen.getByTestId("legend-maintenance"))).toBe("3");
        unmount();
        const r2 = inLocale(<VacancyCard data={{ ...VACANCY, totalUnits: 0, buildings: [] }} />);
        expect(screen.getByTestId("home-vacancy-empty")).toBeInTheDocument();
        r2.unmount();
        inLocale(<VacancyCard data="failed" />);
        expect(screen.getByRole("alert")).toHaveTextContent("Couldn't load this card.");
    });
});

describe("Non Renewal Buildings", () => {
    it("tabulates building, total, non-renewal units, share and how far ahead they end", () => {
        inLocale(<NonRenewalCard data={NON_RENEWALS} canOpenReport />);
        const rows = within(screen.getByTestId("home-non-renewal-table")).getAllByRole("row");
        expect(rows.map(r => within(r).getAllByRole(r.querySelector("th") ? "columnheader" : "cell").map(c => text(c)))).toEqual([
            ["Building", "Total Units", "Non-Renewal Units", "%", "Remarks"],
            ["Tower A", "22", "3", "13.6%", "Expiring in next 3 months"],
            ["Tower C", "24", "1", "4.2%", "Expiring in next 1 month"],
            // A holdover is already past its end; a building with both says both.
            ["Tower D", "10", "1", "10.0%", "Holdover"],
            ["Tower E", "10", "2", "20.0%", "Holdover · Expiring in next 1 month"],
        ]);
        expect(screen.getByTestId("home-non-renewal-report")).toHaveAttribute("href", "/dashboard/finance/reports/non-renewal");
        expect(screen.getByTestId("home-non-renewal-help")).toHaveTextContent(/leaves in the next 3 months/);
        expect(screen.getByTestId("home-non-renewal-help")).toHaveTextContent(/no renewal drafted or posted/);
    });

    it("says when no building has a non-renewal unit, and hides the report link from a role without it", () => {
        inLocale(<NonRenewalCard data={{ ...NON_RENEWALS, buildings: [] }} canOpenReport={false} />);
        expect(screen.getByTestId("home-non-renewal-empty")).toHaveTextContent("No non-renewal units in the next 3 months");
        expect(screen.queryByTestId("home-non-renewal-report")).toBeNull();
    });
});

describe("Daily Activities", () => {
    it("shows the date in Dubai time as dd-MMM-yyyy hh:mm a, the user, the activity and its details", () => {
        inLocale(<DailyActivitiesCard rows={[
            activity({}),
            activity({ leaseId: "l2", type: "NEW_CONTRACT", at: "2026-12-14T12:20:00Z", userName: null, unitNumber: "7" }),
        ]} />);
        const rows = within(screen.getByTestId("home-activities-table")).getAllByRole("row").slice(1);
        expect(within(rows[0]).getAllByRole("cell").map(c => text(c))).toEqual([
            "15-Dec-2026 10:45 AM", "Test User", "Contract Renewal", "Renewal processed for Unit 101 – Tower A",
        ]);
        expect(within(rows[1]).getAllByRole("cell").map(c => text(c))).toEqual([
            "14-Dec-2026 04:20 PM", "—", "New Contract", "New contract: Unit 7 – Tower A",
        ]);
        expect(within(rows[0]).getByRole("link")).toHaveAttribute("href", "/dashboard/leases/l1");
        expect(screen.getByTestId("home-activities-all")).toHaveAttribute("href", "/dashboard/activities");
    });

    it("says when there is nothing yet", () => {
        inLocale(<DailyActivitiesCard rows={[]} />);
        expect(screen.getByTestId("home-activities-empty")).toHaveTextContent("No new contracts or renewals yet");
    });
});

describe("vacancyAxis", () => {
    it("steps in whole numbers, four to the top, so every label is exact", () => {
        expect(vacancyAxis([2.08, 0, 8])).toEqual({ top: 8, ticks: [8, 6, 4, 2, 0] });
        expect(vacancyAxis([0])).toEqual({ top: 4, ticks: [4, 3, 2, 1, 0] });
        expect(vacancyAxis([33.3])).toEqual({ top: 40, ticks: [40, 30, 20, 10, 0] });
        expect(vacancyAxis([100])).toEqual({ top: 100, ticks: [100, 75, 50, 25, 0] });
        expect(vacancyAxis([])).toEqual({ top: 4, ticks: [4, 3, 2, 1, 0] });
    });
});

describe("activityStamp", () => {
    it("formats in the business zone with a 12-hour clock", () => {
        expect(activityStamp("2026-12-15T06:45:00Z", "en")).toBe("15-Dec-2026 10:45 AM");
        expect(activityStamp("2026-12-14T20:00:00Z", "en")).toBe("15-Dec-2026 12:00 AM");
        expect(activityStamp("2026-12-15T08:05:00Z", "en")).toBe("15-Dec-2026 12:05 PM");
        expect(activityStamp("2026-12-15T06:45:00Z", "ar")).toMatch(/^15-ديسمبر-2026 10:45 ص$/);
    });
});

describe("Home cards in Arabic", () => {
    it("words every card in Arabic, keeps figures left-to-right and uses logical spacing only", () => {
        const { container } = inLocale(<>
            <VacancyCard data={VACANCY} />
            <NonRenewalCard data={NON_RENEWALS} canOpenReport />
            <DailyActivitiesCard rows={[activity({})]} />
        </>, "ar");
        expect(screen.getByTestId("home-vacancy")).toHaveTextContent(ar.HomeCards.vacancyTitle);
        expect(screen.getByTestId("home-non-renewal")).toHaveTextContent(ar.HomeCards.nonRenewalTitle);
        expect(screen.getByTestId("home-activities")).toHaveTextContent(ar.HomeCards.activitiesTitle);
        expect(screen.getByTestId("home-non-renewal-table")).toHaveTextContent("البرج أ");
        expect(screen.getByTestId("home-non-renewal-table")).toHaveTextContent("ينتهي خلال الأشهر 3 القادمة");
        expect(screen.getByTestId("home-activities-table")).toHaveTextContent("تم تجديد الوحدة 101 – البرج أ");
        expect(screen.getByTestId("home-vacancy-rate").querySelector("bdi[dir='ltr']")).not.toBeNull();
        const html = container.innerHTML;
        for (const physical of [/\bml-\d/, /\bmr-\d/, /\bpl-\d/, /\bpr-\d/, /\btext-left\b/, /\btext-right\b/, /\bleft-\d/, /\bright-\d/]) {
            expect(html, String(physical)).not.toMatch(physical);
        }
        for (const english of ["Occupied", "Vacant", "Remarks", "Daily Activities", "View all", "Contract Renewal", "Expiring"]) {
            expect(container.textContent).not.toContain(english);
        }
    });
});
