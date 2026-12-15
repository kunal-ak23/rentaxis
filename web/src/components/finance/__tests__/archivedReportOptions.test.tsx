import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("@/components/finance/AccountPicker", async orig => {
    const m = await orig<typeof import("@/components/finance/AccountPicker")>();
    return { ...m, default: () => <div data-testid="account-picker" />, loadAccounts: () => Promise.resolve([]) };
});

import { invalidateNames, useNameLookup } from "../useNameLookup";
import LedgerFilters from "../LedgerFilters";
import PnlControls from "../reports/PnlControls";

/**
 * Changeset 227: an archived property drops out of the pickers that create or edit
 * something (`options`), and stays in the report and ledger filters
 * (`reportOptions`), last and marked "Archived", so its history can still be run.
 */

const rows = [
    { property: { id: "p-live", nameEn: "Test Property", nameAr: "عقار تجريبي", archivedAt: null } },
    { property: { id: "p-old", nameEn: "Tower A", nameAr: null, archivedAt: "2026-12-01T00:00:00Z" } },
];

beforeEach(() => {
    invalidateNames();
    global.fetch = vi.fn(async (input: RequestInfo | URL) => {
        const url = String(input);
        const body = url.startsWith("/api/proxy/v1/properties") ? rows : [];
        return { ok: true, status: 200, json: async () => body } as unknown as Response;
    }) as unknown as typeof fetch;
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

function Probe() {
    const l = useNameLookup("properties");
    return (
        <div>
            <p data-testid="options">{l.options.map(o => o.label).join("|")}</p>
            <p data-testid="report">{l.reportOptions.map(o => `${o.label}${o.archived ? "*" : ""}`).join("|")}</p>
            <p data-testid="name">{l.name("p-old")}</p>
        </div>
    );
}

const optionTexts = (select: HTMLElement) => Array.from(select.querySelectorAll("option")).map(o => o.textContent ?? "");

describe("archived properties in report filters", () => {
    it("the lookup keeps archived properties out of options and in reportOptions, last and flagged", async () => {
        render(<Probe />);
        await waitFor(() => expect(screen.getByTestId("report")).toHaveTextContent("Test Property|Tower A*"));
        expect(screen.getByTestId("options")).toHaveTextContent(/^Test Property$/);
        expect(screen.getByTestId("name")).toHaveTextContent("Tower A");
        expect((global.fetch as unknown as ReturnType<typeof vi.fn>).mock.calls[0][0])
            .toBe("/api/proxy/v1/properties?includeArchived=true");
    });

    it("the ledger's property filter offers the archived property, marked", async () => {
        render(<LedgerFilters value={{ from: "2026-01-01", to: "2026-06-30" }} onChange={() => {}} onApply={() => {}}
            showProperty />);
        await waitFor(() => {
            const select = screen.getAllByRole("combobox").find(s => optionTexts(s).includes("Test Property"));
            expect(select && optionTexts(select)).toContain("Tower A (Archived)");
        });
    });

    it("the P&L property pick lists the archived property with a badge and keeps it in the summary", async () => {
        const onApply = vi.fn();
        render(<PnlControls initial={{ kind: "month", from: "2026-09-01", to: "2026-09-30", propertyIds: [],
            compare: "PREVIOUS", allocate: "NONE" }} scoped={false} busy={false} onApply={onApply} />);
        const archivedBox = await screen.findByText("Tower A");
        expect(screen.getByTestId("archived-badge")).toHaveTextContent("Archived");
        fireEvent.click(archivedBox.closest("label")!.querySelector("input")!);
        expect(screen.getByTestId("property-multiselect").querySelector("summary"))
            .toHaveTextContent("Tower A (Archived)");
        fireEvent.click(screen.getByText("Apply"));
        expect(onApply).toHaveBeenCalledWith(expect.objectContaining({ propertyIds: ["p-old"] }));
    });
});
