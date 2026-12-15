import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";

/**
 * Safe delete (changeset 227): archived properties are left out of the list unless
 * "Show archived" is on; then the list asks for ?includeArchived=true and badges them.
 */

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }) }));
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams() }));

import PropertiesPage from "../page";

function row(id: string, nameEn: string, archivedAt: string | null = null) {
    return {
        property: { id, nameEn, nameAr: "", emirate: "DUBAI", address: null, makaniNumber: "1", type: "RESIDENTIAL", fixedExpenses: 0, archivedAt },
        propertyCount: 1, revenueAtCapacity: 1000, actualRevenue: 800, vacancies: 0, assignedManagers: [],
    };
}

const json = (body: unknown) => ({ ok: true, status: 200, json: async () => body }) as unknown as Response;

afterEach(() => {
    cleanup();
    vi.restoreAllMocks();
    window.history.replaceState(null, "", "/");
});

describe("Properties list — Show archived", () => {
    it("asks for archived properties only when the toggle is on, and badges them", async () => {
        window.history.replaceState(null, "", "/en/dashboard/properties");
        const urls: string[] = [];
        global.fetch = vi.fn(async (input: RequestInfo | URL) => {
            const url = String(input);
            urls.push(url);
            return json(url.includes("includeArchived=true")
                ? [row("p1", "Test Property"), row("p2", "Tower A", "2026-12-15T10:00:00Z")]
                : [row("p1", "Test Property")]);
        }) as unknown as typeof fetch;

        render(<NextIntlClientProvider locale="en" messages={en}><PropertiesPage /></NextIntlClientProvider>);
        await screen.findByText("Test Property");
        expect(urls).toContain("/api/proxy/v1/properties");
        expect(screen.queryByText("Tower A")).toBeNull();
        expect(screen.queryByTestId("property-archived-badge")).toBeNull();

        fireEvent.click(screen.getByTestId("properties-show-archived"));
        await screen.findByText("Tower A");
        expect(urls).toContain("/api/proxy/v1/properties?includeArchived=true");
        expect(screen.getAllByTestId("property-archived-badge")).toHaveLength(1);
        expect(screen.getByTestId("property-archived-badge")).toHaveTextContent(en.SafeDelete.archived);
        await waitFor(() => expect(window.location.search).toContain("archived=1"));
    });
});
