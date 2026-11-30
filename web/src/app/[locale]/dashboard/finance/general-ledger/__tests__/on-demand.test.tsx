// General Ledger loads on demand (client feedback 2026-09-25).
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
const query = { current: "" };
const general = vi.hoisted(() => vi.fn());
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(query.current) }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a> }));
vi.mock("@/components/finance/useNameLookup", () => ({ useNameLookup: () => ({ options: [{ id: "11111111-1111-4111-8111-111111111111", label: "Sample Vista" }], name: () => "", loading: false }) }));
const accounts = Array.from({ length: 101 }, (_, i) => ({ id: `a${i}`, code: `${1100 + i}`, name: `Acct ${i}`, alias: null, group: false, active: true, accountType: "ASSET", accountSubType: null, propertyId: null }));
vi.mock("@/components/finance/AccountPicker", async orig => {
    const m = await orig<typeof import("@/components/finance/AccountPicker")>();
    return { ...m, loadAccounts: () => Promise.resolve(accounts) };
});
vi.mock("@/lib/api/ledger", async orig => {
    const m = await orig<typeof import("@/lib/api/ledger")>();
    return { ...m, ledgerApi: { ...m.ledgerApi, accounts: { ...m.ledgerApi.accounts, list: () => Promise.resolve(accounts), pickable: () => Promise.resolve(accounts) }, ledger: { ...m.ledgerApi.ledger, general } } };
});
// Units and renters on the rows are named per id through the bounded /names calls.
const lookup = vi.hoisted(() => ({
    searchUnits: vi.fn(async () => []),
    searchRenters: vi.fn(async () => []),
    unitNames: vi.fn(async (ids: string[]) => ({ rows: ids.map(id => ({ id, unitNumber: `Unit-${id}`, propertyId: null, propertyName: null, propertyType: null, buildingId: null, buildingName: null, status: null })), failedIds: [] })),
    renterNames: vi.fn(async (ids: string[]) => ({ rows: ids.map(id => ({ id, nameEn: `Renter-${id}`, nameAr: `مستأجر-${id}`, phone: null, email: null })), failedIds: [] })),
}));
vi.mock("@/lib/api/lookup", () => ({ lookupApi: lookup }));
vi.mock("@/lib/download", () => ({ saveResponse: vi.fn() }));
import Page from "../page";
import { defaultLedgerRange } from "@/components/finance/LedgerFilters";

const ledger = { accountId: "a0", accountCode: "1100", accountName: "Acct 0", accountType: "ASSET", openingBalance: -1000,
    rows: [{ entryId: "e1", entryNumber: "JV-1", entryDate: "2026-01-02", docType: "JV", particular: "Rent", narration: "", debit: 400, credit: 0, balance: -600, propertyId: null, unitId: null, leaseId: null, renterId: null, chequeId: null }],
    totalDebit: 400, totalCredit: 0, closingBalance: -600, truncated: false };

async function pick(code: string) {
    const box = screen.getByPlaceholderText("Search account code or name");
    fireEvent.change(box, { target: { value: code } });
    fireEvent.click(await screen.findByRole("button", { name: new RegExp(`^${code}`) }));
}

beforeEach(() => { query.current = ""; window.localStorage.clear(); general.mockResolvedValue([ledger]); window.history.replaceState(null, "", "/en/dashboard/finance/general-ledger"); });
afterEach(() => { cleanup(); vi.clearAllMocks(); });

describe("General Ledger — on demand", () => {
    it("fetches nothing before an account is picked, and says why", async () => {
        render(<Page />);
        expect(await screen.findByTestId("ledger-pick-prompt")).toBeInTheDocument();
        expect(within(screen.getByTestId("ledger-pick-prompt")).getByRole("link")).toHaveAttribute("href", "/dashboard/finance/trial-balance");
        await new Promise(r => setTimeout(r, 20));
        expect(general).not.toHaveBeenCalled();
    });

    it("defaults to the last 12 months ending today", () => {
        expect(defaultLedgerRange(new Date(2026, 8, 25))).toEqual({ from: "2025-09-26", to: "2026-09-25" });
        expect(defaultLedgerRange(new Date(2026, 1, 28))).toEqual({ from: "2025-03-01", to: "2026-02-28" });
    });

    it("fetches the picked accounts with the default period, and keeps the picks and period in the URL", async () => {
        render(<Page />);
        await pick("1100");
        await pick("1101");
        expect(general).not.toHaveBeenCalled();
        fireEvent.click(screen.getByRole("button", { name: "Apply" }));
        const range = defaultLedgerRange();
        await waitFor(() => expect(general).toHaveBeenCalledWith(expect.objectContaining({ accountIds: ["a0", "a1"], from: range.from, to: range.to })));
        const url = new URL(window.location.href);
        expect(url.searchParams.get("accountIds")).toBe("a0,a1");
        expect(url.searchParams.get("from")).toBe(range.from);
        expect(url.searchParams.get("to")).toBe(range.to);
        // Brought forward, then the row, then the Sub Total, Dr/Cr suffixed.
        expect(await screen.findByTestId("ledger-bf-a0")).toHaveTextContent("1,000.00 Cr");
        expect(screen.getByTestId("ledger-subtotal-a0")).toHaveTextContent("600.00 Cr");
    });

    it("refuses a 101st account: Select all matches takes the first 100 and says so", async () => {
        render(<Page />);
        fireEvent.change(screen.getByPlaceholderText("Search account code or name"), { target: { value: "acct" } });
        fireEvent.click(await screen.findByTestId("ledger-select-all-matches"));
        expect(screen.getByTestId("ledger-accounts-picked")).toHaveTextContent("100 of 100 accounts");
        expect(screen.getByTestId("ledger-too-many-accounts")).toBeInTheDocument();
        fireEvent.click(screen.getByRole("button", { name: "Apply" }));
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(general.mock.calls[0][0].accountIds).toHaveLength(100);
        expect(general.mock.calls[0][0].accountIds).not.toContain("a100");
    });

    it("loads straight away from a bookmarked or drill-down URL", async () => {
        query.current = "accountIds=a3,a4&from=2026-01-01&to=2026-03-31&propertyId=11111111-1111-4111-8111-111111111111";
        render(<Page />);
        // The older one-property link is read as a one-item property list.
        await waitFor(() => expect(general).toHaveBeenCalledWith(expect.objectContaining({ accountIds: ["a3", "a4"], from: "2026-01-01", to: "2026-03-31", propertyIds: ["11111111-1111-4111-8111-111111111111"] })));
        expect(screen.queryByTestId("ledger-pick-prompt")).toBeNull();
    });

    // Break round 1 review: a malformed propertyId is no filter and leaves the URL, like the other lists.
    it("drops a malformed propertyId from the query it sends and from the URL", async () => {
        query.current = "accountIds=a3&from=2026-01-01&to=2026-03-31&propertyId=not-a-uuid";
        window.history.replaceState(null, "", `/en/dashboard/finance/general-ledger?${query.current}`);
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(general.mock.calls[0][0].propertyId).toBeUndefined();
        expect(general.mock.calls[0][0].propertyIds).toBeUndefined();
        await waitFor(() => expect(new URLSearchParams(window.location.search).has("propertyId")).toBe(false));
        expect(new URLSearchParams(window.location.search).get("accountIds")).toBe("a3");
    });

    it("caps a URL with more than 100 accounts to the first 100 and says so", async () => {
        query.current = `accountIds=${Array.from({ length: 101 }, (_, i) => `a${i}`).join(",")}`;
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(general.mock.calls[0][0].accountIds).toHaveLength(100);
        expect(screen.getByTestId("ledger-url-capped")).toHaveTextContent("This link named 101 accounts; the first 100 are shown.");
    });

    it("lets a P&L drill-down name every leaf of its cell", async () => {
        query.current = `effectiveProperty=true&propertyId=11111111-1111-4111-8111-111111111111&accountIds=${Array.from({ length: 105 }, (_, i) => `a${i % 21}x${i}`).join(",")}`;
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(general.mock.calls[0][0].accountIds).toHaveLength(105);
        expect(screen.queryByTestId("ledger-url-capped")).toBeNull();
    });

    it("exports from the server for the applied filter, leaving out hidden columns", async () => {
        query.current = "accountIds=a0,a1&propertyIds=11111111-1111-4111-8111-111111111111&hideReversed=1&from=2026-01-01&to=2026-03-31";
        render(<Page />);
        await screen.findByTestId("ledger-bf-a0");
        fireEvent.click(screen.getByTestId("column-picker"));
        fireEvent.click(screen.getByTestId("column-toggle-narration"));
        const fetchSpy = vi.fn(async () => new Response(new Blob(["x"]), { status: 200 }));
        vi.stubGlobal("fetch", fetchSpy);
        fireEvent.click(screen.getByRole("button", { name: "Export" }));
        fireEvent.click(await screen.findByRole("menuitem", { name: /Excel/ }));
        await waitFor(() => expect(fetchSpy).toHaveBeenCalled());
        const url = new URL(String((fetchSpy.mock.calls as unknown as [string][])[0][0]), "http://x");
        vi.unstubAllGlobals();
        expect(url.pathname).toBe("/api/proxy/v1/finance/ledger.xlsx");
        expect(url.searchParams.get("accountIds")).toBe("a0,a1");
        expect(url.searchParams.get("propertyIds")).toBe("11111111-1111-4111-8111-111111111111");
        expect(url.searchParams.get("hideReversed")).toBe("true");
        expect(url.searchParams.get("from")).toBe("2026-01-01");
        expect(url.searchParams.get("to")).toBe("2026-03-31");
        expect(url.searchParams.get("hide")).toBe("narration");
        expect(url.searchParams.get("lang")).toBe("en");
    });

    it("names the rows' unit and tenant in the table from the ids on screen only", async () => {
        query.current = "accountIds=a0";
        const named = { ...ledger, rows: [{ ...ledger.rows[0], unitId: "u7", renterId: "r7" }] };
        general.mockResolvedValue([named]);
        render(<Page />);
        await waitFor(() => expect(screen.getByText("Unit-u7")).toBeInTheDocument());
        // The EN Tenant cell is the plain English name, as the ledger has always printed it — not the picker's "English (Arabic)".
        await waitFor(() => expect(screen.getByText("Renter-r7")).toBeInTheDocument());
        expect(screen.getByText("Renter-r7").tagName).toBe("TD");
        expect(screen.getByText("Renter-r7").textContent).toBe("Renter-r7");
        expect(lookup.unitNames).toHaveBeenCalledTimes(1);
        expect(lookup.unitNames).toHaveBeenCalledWith(["u7"]);
        expect(lookup.renterNames).toHaveBeenCalledWith(["r7"]);
    });
});
