import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";

/**
 * Safe delete (changeset 227): admins get a Delete or archive action in the
 * property's danger zone and on each building card; everyone else does not. An
 * archived property is badged.
 */

const role = { current: "TENANT_ADMIN" };
const push = vi.fn();
vi.mock("next/navigation", () => ({
    useParams: () => ({ id: "p1" }),
    useRouter: () => ({ push, refresh: vi.fn(), back: vi.fn() }),
    usePathname: () => "/en/dashboard/properties/p1",
    useSearchParams: () => new URLSearchParams(),
}));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
    useRouter: () => ({ push: vi.fn() }),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.current, name: "U", tenantId: "t1" } } }) }));

import PropertyDetailPage from "../page";

const ok = (body: unknown) => ({ ok: true, status: 200, json: async () => body }) as unknown as Response;

function mockFetch(property: Record<string, unknown> = {}) {
    const calls: { url: string; method: string }[] = [];
    global.fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        const method = init?.method ?? "GET";
        calls.push({ url, method });
        if (url.endsWith("/v1/properties/p1") && method === "GET") {
            return ok({ id: "p1", nameEn: "Test Property", emirate: "DUBAI", type: "RESIDENTIAL", archivedAt: null, ...property });
        }
        if (url.endsWith("/v1/buildings/property/p1")) return ok([{ id: "b1", nameEn: "Tower A", floors: 10, archivedAt: null }]);
        if (url.endsWith("/v1/properties/p1/delete-check")) {
            return ok({ entityType: "PROPERTY", id: "p1", nameEn: "Test Property", nameAr: null, archivedAt: null, canDelete: true,
                removes: [{ key: "units", count: 2 }], blockers: [] });
        }
        if (url.endsWith("/v1/properties/p1") && method === "DELETE") {
            return ok({ entityType: "PROPERTY", id: "p1", nameEn: "Test Property", removed: [{ key: "units", count: 2 }] });
        }
        if (url.endsWith("/v1/buildings/b1/delete-check")) {
            return ok({ entityType: "BUILDING", id: "b1", nameEn: "Tower A", nameAr: null, archivedAt: null, canDelete: true,
                removes: [{ key: "units", count: 4 }], blockers: [] });
        }
        return ok([]);
    }) as unknown as typeof fetch;
    return calls;
}

const renderPage = () =>
    render(<NextIntlClientProvider locale="en" messages={en}><PropertyDetailPage /></NextIntlClientProvider>);

beforeEach(() => { role.current = "TENANT_ADMIN"; push.mockReset(); });
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

describe("property detail — safe delete actions", () => {
    it("an admin deletes the property after typing its name and lands on the list", async () => {
        const calls = mockFetch();
        renderPage();
        fireEvent.click(await screen.findByTestId("property-delete"));
        expect(await screen.findByText("2 units")).toBeInTheDocument();
        fireEvent.change(screen.getByTestId("portfolio-delete-name"), { target: { value: "Test Property" } });
        fireEvent.click(screen.getByTestId("portfolio-delete-confirm"));
        await waitFor(() => expect(push).toHaveBeenCalledWith("/dashboard/properties"));
        expect(calls.some(c => c.method === "DELETE" && c.url === "/api/proxy/v1/properties/p1")).toBe(true);
        expect(await screen.findByTestId("toast")).toHaveTextContent("Test Property was deleted.");
    });

    it.each(["PROPERTY_MANAGER", "ACCOUNTANT"])("%s sees no delete action and never calls delete-check", async (r) => {
        role.current = r;
        const calls = mockFetch();
        renderPage();
        expect(await screen.findAllByText("Test Property")).not.toHaveLength(0);
        expect(screen.queryByTestId("property-delete")).toBeNull();
        expect(screen.queryByTestId("property-danger-zone")).toBeNull();
        fireEvent.click(screen.getByText(en.MasterData.tabBuildings));
        await screen.findByText("Tower A");
        expect(screen.queryByTestId("building-delete-b1")).toBeNull();
        expect(calls.some(c => c.url.includes("delete-check"))).toBe(false);
    });

    it("an admin opens the building delete from its card", async () => {
        mockFetch();
        renderPage();
        await screen.findAllByText("Test Property");
        fireEvent.click(screen.getByText(en.MasterData.tabBuildings));
        fireEvent.click(await screen.findByTestId("building-delete-b1"));
        expect(await screen.findByText("4 units")).toBeInTheDocument();
        expect(screen.getByText(/Type Tower A to confirm/)).toBeInTheDocument();
    });

    it("an archived property is badged", async () => {
        mockFetch({ archivedAt: "2026-12-15T10:00:00Z" });
        renderPage();
        expect(await screen.findByTestId("property-archived-badge")).toHaveTextContent(en.SafeDelete.archived);
    });
});
