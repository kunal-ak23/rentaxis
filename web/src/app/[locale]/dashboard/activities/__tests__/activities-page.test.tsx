import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../../../messages/en.json";
import type { DashboardActivityPage } from "@/lib/api/portfolioDashboard";

const session = { role: "ACCOUNTANT" };
vi.mock("next-auth/react", () => ({
    useSession: () => ({ data: { user: { name: "Test User", role: session.role } }, status: "authenticated" }),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
}));

import ActivitiesPage from "../page";

let calls: string[] = [];
beforeEach(() => {
    calls = [];
    session.role = "ACCOUNTANT";
    global.fetch = vi.fn(async (u: RequestInfo | URL) => {
        calls.push(String(u));
        const body: DashboardActivityPage = {
            content: [{
                leaseId: "l1", at: "2026-12-15T06:45:00Z", userId: "u1", userName: "Test User", type: "NEW_CONTRACT",
                contractNo: "TA-1", unitNumber: "101", propertyId: "a", propertyNameEn: "Tower A", propertyNameAr: null,
                tenantNameEn: "Test Tenant", tenantNameAr: null,
            }],
            page: 0, size: 25, totalElements: 30, totalPages: 2,
        };
        return { ok: true, status: 200, json: async () => body } as Response;
    }) as unknown as typeof fetch;
});
afterEach(() => cleanup());

const renderPage = () => render(<NextIntlClientProvider locale="en" messages={en}><ActivitiesPage /></NextIntlClientProvider>);

describe("Daily Activities › View all", () => {
    it("lists the postings a page at a time, narrowed by day and type", async () => {
        renderPage();
        await screen.findByTestId("activity-row-l1");
        expect(calls[0]).toBe("/api/proxy/v1/dashboard/activities?page=0&size=25");
        fireEvent.change(screen.getByTestId("activities-from"), { target: { value: "2026-12-01" } });
        fireEvent.change(screen.getByTestId("activities-to"), { target: { value: "2026-12-15" } });
        fireEvent.change(screen.getByTestId("activities-type"), { target: { value: "RENEWAL" } });
        fireEvent.click(screen.getByTestId("activities-apply"));
        await waitFor(() => expect(calls.at(-1))
            .toBe("/api/proxy/v1/dashboard/activities?from=2026-12-01&to=2026-12-15&type=RENEWAL&page=0&size=25"));
        fireEvent.click(screen.getByRole("button", { name: "2" }));
        await waitFor(() => expect(calls.at(-1)).toContain("&page=1&size=25"));
    });

    it("is refused to a role without the dashboard's figures", () => {
        session.role = "TENANT_USER";
        renderPage();
        expect(screen.getByTestId("activities-denied")).toBeInTheDocument();
        expect(calls).toEqual([]);
    });
});
