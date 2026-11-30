// Tenant Ledger by tenant (client feedback of 27 Nov): the page opens on it, it reads the tenant-statement
// endpoint, shows Posted then the List of PDCs, lets the viewer hide columns (remembered in this browser) and
// leaves the hidden columns out of the exports.
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
const query = { current: "" };
const ledgerGet = vi.hoisted(() => vi.fn());
const statementGet = vi.hoisted(() => vi.fn());
const accounts = vi.hoisted(() => vi.fn());
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(query.current) }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a> }));
vi.mock("@/components/finance/useNameLookup", () => ({
    useNameLookup: () => ({ options: [{ id: "p1", label: "Sample Tower" }], name: (id: string | null | undefined) => (id === "p1" ? "Sample Tower" : ""), loading: false }),
}));
vi.mock("@/lib/api/lookup", () => ({
    lookupApi: {
        searchUnits: vi.fn(async () => []),
        unitNames: vi.fn(async () => ({ rows: [], failedIds: [] })),
        searchRenters: vi.fn(async () => []),
        renterNames: vi.fn(async () => ({ rows: [{ id: "r1", nameEn: "Tenant A", nameAr: null, phone: null, email: null }], failedIds: [] })),
    },
}));
vi.mock("@/lib/api/reports", async orig => {
    const m = await orig<typeof import("@/lib/api/reports")>();
    return {
        ...m,
        reportsApi: {
            ...m.reportsApi,
            tenantLedger: { ...m.reportsApi.tenantLedger, get: ledgerGet, accounts },
            tenantStatement: { ...m.reportsApi.tenantStatement, get: statementGet },
        },
    };
});
vi.mock("@/lib/download", () => ({ saveResponse: vi.fn() }));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, leaseApi: { ...m.leaseApi, get: vi.fn(async (id: string) => ({ id, unitIdentifier: "101", propertyName: "Sample Tower", renterName: "Tenant A" })) } };
});
vi.mock("@/components/finance/AccountPicker", () => ({ default: () => null, loadAccounts: async () => [] }));
import Page from "../page";
import { TENANT_COLUMNS_KEY } from "../_components/ReceivableView";
import type { GridItem, ReportGrid } from "@/lib/api/reports";

function item(type: GridItem["type"], level: number, over: Partial<GridItem> = {}): GridItem {
    return { type, level, band: null, label: null, continued: false, carriedForward: false, cells: {}, style: "PLAIN", refs: {}, ...over };
}

const statement: ReportGrid = {
    meta: { reportKey: "tenant-statement", title: "Tenant Ledger", orgName: "Sample Org", lines: [], generated: "", lang: "en" },
    columns: [
        { key: "docDate", label: "Doc Date", kind: "DATE", hidden: false, link: null },
        { key: "docNo", label: "Doc No", kind: "ID_TEXT", hidden: false, link: "journal" },
        { key: "particular", label: "Particular", kind: "TEXT", hidden: false, link: null },
        { key: "debit", label: "Debit", kind: "MONEY", hidden: false, link: null },
        { key: "credit", label: "Credit", kind: "MONEY", hidden: false, link: null },
        { key: "balance", label: "Balance", kind: "BALANCE", hidden: false, link: null },
        { key: "unit", label: "Unit", kind: "ID_TEXT", hidden: false, link: null },
        { key: "chqNo", label: "Chq No", kind: "ID_TEXT", hidden: false, link: null },
        { key: "chequeDate", label: "Cheque Date", kind: "DATE", hidden: false, link: null },
        { key: "payeeBank", label: "Payee Bank", kind: "TEXT", hidden: false, link: null },
        { key: "clearedDate", label: "Cleared Date", kind: "DATE", hidden: false, link: null },
        { key: "postedBy", label: "Posted by", kind: "TEXT", hidden: false, link: null },
    ],
    items: [
        item("band", 1, { band: "PARTY", label: "Tenant Name : Tenant A" }),
        item("band", 2, { band: "GROUP", label: "Posted" }),
        item("opening", 2, { label: "Balance brought forward", cells: { balance: "0.00" } }),
        item("row", 2, { cells: { docDate: "2026-09-16", docNo: "TCO-26/1", particular: "Parking Fee", debit: "1200.00", balance: "1200.00", unit: "101 (TWR)", postedBy: "Accountant One" } }),
        item("row", 2, { cells: { docDate: "2026-09-16", docNo: "TCO-26/1", particular: "Rent", debit: "6000.00", balance: "7200.00", unit: "201 (CRT)", postedBy: "Accountant One" } }),
        item("subtotal", 2, { label: "Sub Total", cells: { debit: "7200.00", balance: "7200.00" } }),
        item("band", 2, { band: "GROUP", label: "List of PDCs - Receipts" }),
        item("row", 2, { cells: { docDate: "2026-09-16", docNo: "PDR-26/2", particular: "Rent - 1st", credit: "3000.00", balance: "-3000.00", chqNo: "000303", chequeDate: "2027-02-02", postedBy: "Accountant One" } }),
        item("subtotal", 2, { label: "Sub Total (PDCs)", cells: { credit: "3000.00", balance: "-3000.00" } }),
        item("subtotal", 1, { label: "Total (balance + PDCs)", cells: { debit: "7200.00", credit: "3000.00", balance: "4200.00" } }),
        item("total", 0, { label: "REPORT TOTAL", cells: { debit: "7200.00", credit: "3000.00", balance: "4200.00" } }),
    ],
    page: { page: 0, pageCount: 1, pageRows: 200, totalRows: 3, totalGroups: 1, firstGroup: 0, lastGroup: 0, truncated: false, continuesOnNextPage: false },
};

function at(search: string) {
    query.current = search;
    window.history.replaceState(null, "", `/en/dashboard/finance/tenant-ledger${search ? `?${search}` : ""}`);
}
const headers = () => screen.getAllByRole("columnheader").map(h => h.textContent);

beforeEach(() => {
    window.localStorage.clear();
    statementGet.mockResolvedValue(statement);
    accounts.mockResolvedValue([]);
});
afterEach(() => { cleanup(); vi.clearAllMocks(); });

describe("Tenant Ledger — by tenant (PACT RevenU)", () => {
    it("opens on the by-tenant layout and runs the contract's ledger from the contract link", async () => {
        at("view=tenant&renterId=r1&leaseId=l1");
        render(<Page />);
        expect(screen.getByRole("button", { name: "By tenant (PACT)" })).toHaveAttribute("aria-pressed", "true");
        await waitFor(() => expect(statementGet).toHaveBeenCalledWith(
            expect.objectContaining({ renterId: "r1", leaseId: "l1" }), 0, "en", expect.anything()));
        expect(ledgerGet).not.toHaveBeenCalled();
        expect(await screen.findByText("List of PDCs - Receipts")).toBeInTheDocument();
        expect(screen.getByText("Posted")).toBeInTheDocument();
        expect(screen.getByText("Total (balance + PDCs)")).toBeInTheDocument();
        expect(headers()).toEqual(["Doc Date", "Doc No", "Particular", "Debit", "Credit", "Balance", "Unit", "Chq No",
            "Cheque Date", "Payee Bank", "Cleared Date", "Posted by"]);
        expect(screen.getAllByText("Accountant One")).toHaveLength(3);
        // "101 (TWR)" is isolated left-to-right, so an Arabic page does not print "(TWR) 101".
        expect(screen.getByText("101 (TWR)").closest("bdi")).toHaveAttribute("dir", "ltr");
        expect(screen.getByText("201 (CRT)")).toBeInTheDocument();
    });

    it("is the default view when the URL names none", async () => {
        at("");
        render(<Page />);
        expect(screen.getByRole("button", { name: "By tenant (PACT)" })).toHaveAttribute("aria-pressed", "true");
        expect(await screen.findByText("Pick a tenant, a property or an account to run the ledger")).toBeInTheDocument();
        expect(statementGet).not.toHaveBeenCalled();
    });

    it("hides a column, remembers it and leaves it out of the export", async () => {
        at("view=tenant&renterId=r1");
        const { unmount } = render(<Page />);
        await screen.findByText("List of PDCs - Receipts");
        fireEvent.click(screen.getByTestId("column-picker"));
        const panel = screen.getByTestId("column-picker-panel");
        // The figures the totals are made of cannot be hidden.
        expect(within(panel).queryByText("Debit")).toBeNull();
        fireEvent.click(screen.getByTestId("column-toggle-postedBy"));
        expect(headers()).not.toContain("Posted by");
        expect(screen.queryByText("Accountant One")).toBeNull();
        expect(JSON.parse(window.localStorage.getItem(TENANT_COLUMNS_KEY) ?? "[]")).toEqual(["postedBy"]);

        // The export URLs carry the hidden column.
        const fetchSpy = vi.fn(async () => new Response(new Blob(["x"]), { status: 200 }));
        vi.stubGlobal("fetch", fetchSpy);
        fireEvent.click(screen.getByRole("button", { name: "Export" }));
        fireEvent.click(await screen.findByRole("menuitem", { name: /Excel/ }));
        await waitFor(() => expect(fetchSpy).toHaveBeenCalled());
        const calls = fetchSpy.mock.calls as unknown as [string][];
        expect(String(calls[0][0])).toContain("/finance/reports/tenant-statement.xlsx");
        expect(String(calls[0][0])).toContain("hide=postedBy");
        vi.unstubAllGlobals();

        // Remembered in this browser.
        unmount();
        render(<Page />);
        await screen.findByText("List of PDCs - Receipts");
        expect(headers()).not.toContain("Posted by");
    });

    it("still offers PACT's by-account view", async () => {
        at("view=receivable&renterId=r1");
        ledgerGet.mockResolvedValue({ ...statement, items: [], page: { ...statement.page, totalGroups: 0, lastGroup: -1 } });
        render(<Page />);
        await waitFor(() => expect(ledgerGet).toHaveBeenCalled());
        expect(statementGet).not.toHaveBeenCalled();
        expect(screen.queryByTestId("column-picker")).toBeNull();
    });
});
