import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";

import { DeletePortfolioDialog } from "../DeletePortfolioDialog";

/**
 * Safe delete: the dialog asks delete-check first. Nothing blocking: it lists what
 * goes and the typed name enables the delete. Blockers: it lists them and offers
 * Archive. A 409 on the delete (something gained history meanwhile) switches to the
 * blocked view.
 */

type Call = { url: string; method: string };

function mockApi(handlers: Record<string, (method: string) => { status: number; body: unknown }>) {
    const calls: Call[] = [];
    global.fetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
        const url = String(input);
        const method = init?.method ?? "GET";
        calls.push({ url, method });
        const key = Object.keys(handlers).find(k => url.endsWith(k) && (handlers[k](method).status !== -1));
        const r = key ? handlers[key](method) : { status: 404, body: {} };
        return { ok: r.status >= 200 && r.status < 300, status: r.status, json: async () => r.body } as unknown as Response;
    }) as unknown as typeof fetch;
    return calls;
}

const deletable = {
    entityType: "PROPERTY", id: "p1", nameEn: "Test Property", nameAr: "عقار تجريبي", archivedAt: null, canDelete: true,
    removes: [{ key: "buildings", count: 1 }, { key: "units", count: 12 }, { key: "parkingBays", count: 3 }],
    blockers: [],
};
const blocked = {
    ...deletable, canDelete: false, removes: [],
    blockers: [
        { key: "contracts", count: 6, reason: "Contracts…" },
        { key: "journalLines", count: 240, reason: "Ledger…" },
    ],
};

function renderDialog(props: Partial<React.ComponentProps<typeof DeletePortfolioDialog>> = {}, locale: "en" | "ar" = "en") {
    const onDeleted = vi.fn();
    const onToast = vi.fn();
    const onArchivedChange = vi.fn();
    const onClose = vi.fn();
    render(
        <NextIntlClientProvider locale={locale} messages={locale === "en" ? en : ar}>
            <DeletePortfolioDialog kind="property" id="p1" displayName="Test Property" open
                onClose={onClose} onDeleted={onDeleted} onToast={onToast} onArchivedChange={onArchivedChange} {...props} />
        </NextIntlClientProvider>,
    );
    return { onDeleted, onToast, onArchivedChange, onClose };
}

afterEach(() => { cleanup(); vi.restoreAllMocks(); });

describe("DeletePortfolioDialog", () => {
    it("lists what would be removed and enables Delete only once the name is typed", async () => {
        const calls = mockApi({
            "/v1/properties/p1/delete-check": () => ({ status: 200, body: deletable }),
            "/v1/properties/p1": (m) => m === "DELETE"
                ? { status: 200, body: { entityType: "PROPERTY", id: "p1", nameEn: "Test Property", removed: deletable.removes } }
                : { status: -1, body: null },
        });
        const { onDeleted, onToast } = renderDialog();
        expect(await screen.findByText("12 units")).toBeInTheDocument();
        expect(screen.getByText("1 building")).toBeInTheDocument();
        expect(screen.getByText("3 parking bays")).toBeInTheDocument();
        const confirm = screen.getByTestId("portfolio-delete-confirm");
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByTestId("portfolio-delete-name"), { target: { value: "Test" } });
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByTestId("portfolio-delete-name"), { target: { value: "  Test Property " } });
        expect(confirm).toBeEnabled();
        fireEvent.click(confirm);
        await waitFor(() => expect(onDeleted).toHaveBeenCalled());
        expect(calls.some(c => c.method === "DELETE" && c.url === "/api/proxy/v1/properties/p1")).toBe(true);
        expect(onToast).toHaveBeenCalledWith("Test Property was deleted.", "success");
    });

    it("shows the blockers and offers Archive, which needs no typing", async () => {
        const calls = mockApi({
            "/v1/properties/p1/delete-check": () => ({ status: 200, body: blocked }),
            "/v1/properties/p1/archive": () => ({ status: 200, body: { ...blocked, archivedAt: "2026-12-15T10:00:00Z" } }),
        });
        const { onArchivedChange, onToast } = renderDialog();
        expect(await screen.findByText("6 contracts that were sent or posted")).toBeInTheDocument();
        expect(screen.getByText("240 journal lines")).toBeInTheDocument();
        expect(screen.getByText(/You can archive it instead/)).toBeInTheDocument();
        expect(screen.queryByTestId("portfolio-delete-name")).not.toBeInTheDocument();
        const confirm = screen.getByTestId("portfolio-delete-confirm");
        expect(confirm).toHaveTextContent("Archive");
        fireEvent.click(confirm);
        await waitFor(() => expect(onArchivedChange).toHaveBeenCalledWith("2026-12-15T10:00:00Z"));
        expect(calls.some(c => c.method === "POST" && c.url.endsWith("/v1/properties/p1/archive"))).toBe(true);
        expect(calls.some(c => c.method === "DELETE")).toBe(false);
        expect(onToast).toHaveBeenCalledWith("Test Property was archived.", "success");
    });

    it("an archived, blocked property offers Unarchive", async () => {
        const calls = mockApi({
            "/v1/buildings/b1/delete-check": () => ({ status: 200, body: { ...blocked, entityType: "BUILDING", id: "b1", nameEn: "Tower A", archivedAt: "2026-12-01T00:00:00Z" } }),
            "/v1/buildings/b1/unarchive": () => ({ status: 200, body: { ...blocked, entityType: "BUILDING", id: "b1", nameEn: "Tower A", archivedAt: null } }),
        });
        const { onArchivedChange } = renderDialog({ kind: "building", id: "b1", displayName: "Tower A" });
        const confirm = await screen.findByTestId("portfolio-delete-confirm");
        await waitFor(() => expect(confirm).toHaveTextContent("Unarchive"));
        fireEvent.click(confirm);
        await waitFor(() => expect(onArchivedChange).toHaveBeenCalledWith(null));
        expect(calls.some(c => c.method === "POST" && c.url.endsWith("/v1/buildings/b1/unarchive"))).toBe(true);
    });

    it("a 409 on delete switches to the blocked view with the server's blockers", async () => {
        mockApi({
            "/v1/properties/p1/delete-check": () => ({ status: 200, body: deletable }),
            "/v1/properties/p1": (m) => m === "DELETE"
                ? { status: 409, body: { status: 409, code: "property.deleteBlocked", message: "Can't delete", blockers: [{ key: "cheques", count: 2, reason: "Cheques…" }], archiveAvailable: true } }
                : { status: -1, body: null },
        });
        const { onDeleted } = renderDialog();
        fireEvent.change(await screen.findByTestId("portfolio-delete-name"), { target: { value: "Test Property" } });
        fireEvent.click(screen.getByTestId("portfolio-delete-confirm"));
        expect(await screen.findByText("2 cheques")).toBeInTheDocument();
        expect(screen.getByTestId("portfolio-delete-blocked")).toBeInTheDocument();
        expect(screen.getByTestId("portfolio-delete-confirm")).toHaveTextContent("Archive");
        expect(onDeleted).not.toHaveBeenCalled();
    });

    it("an archive refused for live contracts says how many", async () => {
        mockApi({
            "/v1/properties/p1/delete-check": () => ({ status: 200, body: blocked }),
            "/v1/properties/p1/archive": () => ({ status: 400, body: { status: 400, code: "property.archiveBlocked", message: "x", args: { count: 3 } } }),
        });
        renderDialog();
        fireEvent.click(await screen.findByText("Archive"));
        expect(await screen.findByTestId("portfolio-delete-error")).toHaveTextContent("3 live or draft contracts still use it");
    });

    it("a deletable row offers Archive too", async () => {
        const calls = mockApi({
            "/v1/properties/p1/delete-check": () => ({ status: 200, body: deletable }),
            "/v1/properties/p1/archive": () => ({ status: 200, body: { ...deletable, archivedAt: "2026-12-15T10:00:00Z" } }),
        });
        const { onArchivedChange } = renderDialog();
        fireEvent.click(await screen.findByTestId("portfolio-archive-instead"));
        await waitFor(() => expect(onArchivedChange).toHaveBeenCalledWith("2026-12-15T10:00:00Z"));
        expect(calls.some(c => c.method === "POST" && c.url.endsWith("/v1/properties/p1/archive"))).toBe(true);
        expect(calls.some(c => c.method === "DELETE")).toBe(false);
    });

    it("draft or live contracts: Archive is not offered, and the dialog says why", async () => {
        const archiveBlockers = [{ key: "draftContracts", count: 2 }];
        mockApi({ "/v1/properties/p1/delete-check": () => ({ status: 200, body: { ...deletable, archiveBlockers } }) });
        renderDialog();
        expect(await screen.findByText("2 draft contracts: delete them first")).toBeInTheDocument();
        expect(screen.queryByTestId("portfolio-archive-instead")).not.toBeInTheDocument();
        cleanup();

        mockApi({ "/v1/properties/p1/delete-check": () => ({ status: 200, body: { ...blocked,
            archiveBlockers: [{ key: "liveContracts", count: 1 }] } }) });
        renderDialog();
        expect(await screen.findByText("1 live contract: terminate or close it")).toBeInTheDocument();
        expect(screen.getByTestId("portfolio-delete-confirm")).toBeDisabled();
    });

    it("says which amenities and bays a tower delete deactivates", async () => {
        mockApi({ "/v1/buildings/b1/delete-check": () => ({ status: 200, body: { ...deletable, entityType: "BUILDING", id: "b1",
            nameEn: "Tower A", removes: [{ key: "amenitiesDeactivated", count: 2 }, { key: "parkingBaysDeactivated", count: 1 }] } }) });
        renderDialog({ kind: "building", id: "b1", displayName: "Tower A" });
        expect(await screen.findByText("2 amenities scoped only to this tower will be deactivated")).toBeInTheDocument();
        expect(screen.getByText("1 parking bay scoped only to this tower will be deactivated")).toBeInTheDocument();
    });

    it("in Arabic the name to type is the Arabic name", async () => {
        mockApi({ "/v1/properties/p1/delete-check": () => ({ status: 200, body: deletable }) });
        renderDialog({ displayName: "عقار تجريبي" }, "ar");
        const confirm = await screen.findByTestId("portfolio-delete-confirm");
        fireEvent.change(await screen.findByTestId("portfolio-delete-name"), { target: { value: "Test Property" } });
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByTestId("portfolio-delete-name"), { target: { value: "عقار تجريبي" } });
        expect(confirm).toBeEnabled();
    });

    it("reads in Arabic", async () => {
        mockApi({ "/v1/properties/p1/delete-check": () => ({ status: 200, body: deletable }) });
        renderDialog({}, "ar");
        expect(await screen.findByText(/^(12|١٢) وحدات$/)).toBeInTheDocument();
        expect(screen.getByTestId("portfolio-delete-confirm")).toHaveTextContent("حذف نهائي");
    });
});
