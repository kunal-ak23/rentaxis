// General Ledger filters from the client's 27 Nov feedback (PACT "General Ledger (LS)"):
// account search with Select all matches and Clear, several properties at once, the unit
// filter, Hide reversed pairs, and column show/hide remembered in this browser.
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
const query = { current: "" };
const general = vi.hoisted(() => vi.fn());
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(query.current) }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a> }));
const P1 = "11111111-1111-4111-8111-111111111111";
const P2 = "22222222-2222-4222-8222-222222222222";
const P3 = "33333333-3333-4333-8333-333333333333";
vi.mock("@/components/finance/useNameLookup", () => ({
    useNameLookup: () => ({ options: [{ id: P1, label: "Sample Vista" }, { id: P2, label: "Sample Heights" }, { id: P3, label: "Sample Court" }], name: () => "", loading: false }),
}));
const acct = (id: string, code: string, name: string, propertyId: string | null, extra: object = {}) =>
    ({ id, code, name, alias: null, group: false, active: true, accountType: "LIABILITY", accountSubType: null, propertyId, ...extra });
const accounts = [
    acct("adv1", "2101", "Advance Rent - Sample Vista", P1),
    acct("adv2", "2102", "Advance Rent - Sample Heights", P2),
    acct("adv3", "2103", "Advance Rent - Sample Court", P3),
    acct("advOld", "2199", "Advance Rent - closed", P1, { active: false }),
    acct("advGroup", "2100", "Advance Rent", null, { group: true }),
    acct("inc1", "4101", "Rental Income - Sample Vista", P1),
];
vi.mock("@/components/finance/AccountPicker", async orig => {
    const m = await orig<typeof import("@/components/finance/AccountPicker")>();
    return { ...m, loadAccounts: () => Promise.resolve(accounts) };
});
vi.mock("@/lib/api/ledger", async orig => {
    const m = await orig<typeof import("@/lib/api/ledger")>();
    return { ...m, ledgerApi: { ...m.ledgerApi, accounts: { ...m.ledgerApi.accounts, list: () => Promise.resolve(accounts), pickable: () => Promise.resolve(accounts) }, ledger: { ...m.ledgerApi.ledger, general } } };
});
const lookup = vi.hoisted(() => ({
    searchUnits: vi.fn(async () => []),
    searchRenters: vi.fn(async () => []),
    unitNames: vi.fn(async () => ({ rows: [], failedIds: [] })),
    renterNames: vi.fn(async () => ({ rows: [], failedIds: [] })),
}));
vi.mock("@/lib/api/lookup", () => ({ lookupApi: lookup }));
import Page from "../page";
import { GL_COLUMNS_KEY, propertiesFromUrl } from "@/lib/finance/generalLedgerUrl";
import { matchingAccounts } from "@/components/finance/AccountMatchPicker";
import type { Account } from "@/lib/api/ledger";

const ledger = { accountId: "adv1", accountCode: "2101", accountName: "Advance Rent - Sample Vista", accountType: "LIABILITY", openingBalance: 0,
    rows: [{ entryId: "e1", entryNumber: "TCO-1", entryDate: "2026-01-02", docType: "TCO", particular: "Rent Receivable", narration: "Contract", debit: 0, credit: 400, balance: -400, propertyId: null, unitId: null, leaseId: null, renterId: null, chequeId: null }],
    totalDebit: 0, totalCredit: 400, closingBalance: -400, truncated: false };

const search = (text: string) => fireEvent.change(screen.getByPlaceholderText("Search account code or name"), { target: { value: text } });
const chips = () => screen.queryAllByRole("button", { name: /^Remove/ }).map(b => b.getAttribute("aria-label"));
const apply = () => fireEvent.click(screen.getByRole("button", { name: "Apply" }));
const lastQuery = () => general.mock.calls[general.mock.calls.length - 1][0];

beforeEach(() => {
    query.current = "";
    window.localStorage.clear();
    general.mockResolvedValue([ledger]);
    window.history.replaceState(null, "", "/en/dashboard/finance/general-ledger");
});
afterEach(() => { cleanup(); vi.clearAllMocks(); });

describe("General Ledger — account search", () => {
    it("Select all matches ticks every matching account across buildings in one go", async () => {
        render(<Page />);
        search("advance rent");
        const all = await screen.findByTestId("ledger-select-all-matches");
        // Postable, active accounts only: the group and the closed account are not offered.
        expect(all).toHaveTextContent("Select all 3 matches");
        fireEvent.click(all);
        expect(chips()).toHaveLength(3);
        expect(screen.getByTestId("ledger-accounts-picked")).toHaveTextContent("3 of 100 accounts");
        apply();
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(lastQuery().accountIds).toEqual(["adv1", "adv2", "adv3"]);
        expect(new URL(window.location.href).searchParams.get("accountIds")).toBe("adv1,adv2,adv3");
    });

    it("matches only the ticked properties' accounts", async () => {
        render(<Page />);
        fireEvent.click(screen.getByLabelText("Property"));
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P1}`));
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P2}`));
        search("advance rent");
        fireEvent.click(await screen.findByTestId("ledger-select-all-matches"));
        expect(chips()).toHaveLength(2);
        apply();
        await waitFor(() => expect(general).toHaveBeenCalled());
        expect(lastQuery()).toEqual(expect.objectContaining({ accountIds: ["adv1", "adv2"], propertyIds: [P1, P2] }));
        expect(new URL(window.location.href).searchParams.get("propertyIds")).toBe(`${P1},${P2}`);
    });

    it("leaves accounts already picked out of the matches, and clears the whole pick in one click", async () => {
        query.current = "accountIds=adv1,inc1";
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalledTimes(1));
        search("advance rent");
        expect(await screen.findByTestId("ledger-select-all-matches")).toHaveTextContent("Select all 2 matches");
        search("");
        fireEvent.click(screen.getByTestId("ledger-clear-accounts"));
        expect(chips()).toHaveLength(0);
        apply();
        expect(await screen.findByTestId("ledger-pick-prompt")).toBeInTheDocument();
        expect(new URL(window.location.href).searchParams.has("accountIds")).toBe(false);
    });

    it("matchingAccounts needs every word and keeps organisation-wide accounts under a property filter", () => {
        const list = [...accounts, acct("orgAdv", "2000", "Rent advance (org)", null)] as Account[];
        expect(matchingAccounts(list, "advance rent", [P2]).map(a => a.id)).toEqual(["orgAdv", "adv2"]);
        expect(matchingAccounts(list, "  ", []).length).toBe(0);
        expect(matchingAccounts(list, "2101", []).map(a => a.id)).toEqual(["adv1"]);
    });
});

describe("General Ledger — properties, unit and reversed pairs", () => {
    it("reads one-property and several-property links alike", () => {
        expect(propertiesFromUrl(new URLSearchParams(`propertyId=${P1}&propertyIds=${P2},${P1},bad`))).toEqual([P1, P2]);
        expect(propertiesFromUrl(new URLSearchParams(""))).toEqual([]);
    });

    it("scopes the unit search to the property when exactly one is ticked, and searches all of them otherwise", async () => {
        query.current = `accountIds=adv1&propertyIds=${P1}`;
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalled());
        fireEvent.click(screen.getByTestId("ledger-unit-filter"));
        await waitFor(() => expect(lookup.searchUnits).toHaveBeenLastCalledWith(expect.objectContaining({ propertyId: P1 })));
        fireEvent.click(screen.getByLabelText("Property"));
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P2}`));
        expect(screen.getByTestId("ledger-property-filter")).toHaveTextContent("2 properties");
        const unit = screen.getByTestId("ledger-unit-filter");
        if (unit.getAttribute("aria-expanded") === "true") fireEvent.click(unit);
        fireEvent.click(unit);
        await waitFor(() => expect(lookup.searchUnits).toHaveBeenLastCalledWith(expect.objectContaining({ propertyId: undefined })));
    });

    it("ticking every property is All properties: no property filter is sent", async () => {
        query.current = "accountIds=adv1";
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalledTimes(1));
        fireEvent.click(screen.getByTestId("ledger-property-filter"));
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P1}`));
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P2}`));
        expect(screen.getByTestId("ledger-property-filter")).toHaveTextContent("2 properties");
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P3}`));
        expect(screen.getByTestId("ledger-property-filter")).toHaveTextContent("All properties");
        fireEvent.click(screen.getByTestId(`ledger-property-option-${P1}`));
        fireEvent.click(screen.getByTestId("ledger-property-clear"));
        fireEvent.click(screen.getByTestId("ledger-property-select-all"));
        expect(screen.getByTestId("ledger-property-filter")).toHaveTextContent("All properties");
        apply();
        await waitFor(() => expect(general).toHaveBeenCalledTimes(2));
        expect(lastQuery().propertyIds).toBeUndefined();
        expect(new URL(window.location.href).searchParams.has("propertyIds")).toBe(false);
    });

    it("offers only the ticked properties' units when several are ticked", async () => {
        lookup.searchUnits.mockResolvedValue([
            { id: "u1", unitNumber: "V-1", propertyId: P1, propertyName: "Sample Vista", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
            { id: "u2", unitNumber: "H-1", propertyId: P2, propertyName: "Sample Heights", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
            { id: "u3", unitNumber: "C-1", propertyId: P3, propertyName: "Sample Court", propertyType: "RESIDENTIAL", buildingId: null, buildingName: null, status: "VACANT" },
        ] as never);
        query.current = `accountIds=adv1&propertyIds=${P1},${P2}`;
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalled());
        fireEvent.click(screen.getByTestId("ledger-unit-filter"));
        expect(await screen.findByText("V-1")).toBeInTheDocument();
        expect(screen.getByText("H-1")).toBeInTheDocument();
        expect(screen.queryByText("C-1")).toBeNull();
    });

    it("names the accounts the server did not load at its row limit, instead of showing them empty", async () => {
        query.current = "accountIds=adv1,adv2";
        general.mockResolvedValue([ledger, { ...ledger, accountId: "adv2", accountCode: "2102", accountName: "Advance Rent - Sample Heights",
            rows: [], totalCredit: 0, closingBalance: 0, truncated: true, notLoaded: true }]);
        render(<Page />);
        expect(await screen.findByTestId("ledger-accounts-not-loaded")).toHaveTextContent(
            "1 account was not loaded because the report reached its row limit: 2102 Advance Rent - Sample Heights.");
        expect(screen.getByTestId("ledger-bf-adv1")).toBeInTheDocument();
        expect(screen.queryByTestId("ledger-bf-adv2")).toBeNull();
    });

    it("sends Hide reversed pairs and keeps it in the URL", async () => {
        query.current = "accountIds=adv1";
        render(<Page />);
        await waitFor(() => expect(general).toHaveBeenCalledTimes(1));
        expect(lastQuery().hideReversed).toBeUndefined();
        fireEvent.click(screen.getByTestId("ledger-hide-reversed"));
        apply();
        await waitFor(() => expect(general).toHaveBeenCalledTimes(2));
        expect(lastQuery().hideReversed).toBe(true);
        expect(new URL(window.location.href).searchParams.get("hideReversed")).toBe("1");
    });
});

describe("General Ledger — columns", () => {
    const headers = () => screen.getAllByRole("columnheader").map(h => h.textContent);

    it("hides a column, remembers it in this browser, and never offers Doc Date, Debit or Credit", async () => {
        query.current = "accountIds=adv1";
        const { unmount } = render(<Page />);
        await screen.findByTestId("ledger-bf-adv1");
        expect(headers()).toContain("Narration");
        fireEvent.click(screen.getByTestId("column-picker"));
        const panel = screen.getByTestId("column-picker-panel");
        expect(within(panel).queryByText("Debit")).toBeNull();
        expect(within(panel).queryByText("Doc Date")).toBeNull();
        fireEvent.click(screen.getByTestId("column-toggle-narration"));
        fireEvent.click(screen.getByTestId("column-toggle-balance"));
        expect(headers()).not.toContain("Narration");
        expect(headers()).not.toContain("Balance");
        expect(screen.queryByText("Contract")).toBeNull();
        // The Sub Total row still lines up: its label spans Doc Date, Doc No and Particular.
        expect(screen.getByTestId("ledger-subtotal-adv1").querySelectorAll("td")[0]).toHaveAttribute("colspan", "3");
        expect(JSON.parse(window.localStorage.getItem(GL_COLUMNS_KEY) ?? "[]")).toEqual(["narration", "balance"]);
        unmount();
        render(<Page />);
        await screen.findByTestId("ledger-bf-adv1");
        expect(headers()).not.toContain("Narration");
    });
});
