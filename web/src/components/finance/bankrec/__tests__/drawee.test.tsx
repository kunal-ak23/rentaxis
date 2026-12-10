import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";
import ar from "../../../../../messages/ar.json";
import en from "../../../../../messages/en.json";

/**
 * The drawee account in bank reconciliation (changeset 208): the mapping wizard maps
 * its column, the workspace offers each deposited cheque a credit clears and posts it,
 * the line dialog says when a cheque is drawn on another account, and the "Bank GL
 * balance vs statement balance" card, in English and Arabic.
 */

vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));
vi.mock("next/navigation", () => ({ useParams: () => ({ id: "ba-1" }) }));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
    useRouter: () => ({ push: vi.fn() }),
}));

import { StatementImportDialog, fieldsFor, guessColumns } from "../StatementImportDialog";
import { BankReconciliationWorkspace } from "../BankReconciliationWorkspace";
import { LineActionDialog } from "../LineActionDialog";
import type { StatementLine } from "@/lib/api/bankRec";

type Route = { match: string; method?: string; body: unknown; status?: number };
let calls: { method: string; url: string; body: unknown }[] = [];

function stubFetch(routes: Route[]) {
    calls = [];
    vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
        const u = String(url);
        const method = init?.method ?? "GET";
        const body = init?.body instanceof FormData ? Object.fromEntries(init.body.entries())
            : init?.body ? JSON.parse(String(init.body)) : undefined;
        calls.push({ method, url: u, body });
        const r = routes.find(x => u.includes(x.match) && (!x.method || x.method === method));
        return new Response(JSON.stringify(r ? r.body : []), { status: r?.status ?? 200, headers: { "Content-Type": "application/json" } });
    }));
}

function renderIn(locale: "en" | "ar", ui: React.ReactElement) {
    return render(
        <NextIntlClientProvider locale={locale} messages={locale === "ar" ? ar : en}>
            <div dir={locale === "ar" ? "rtl" : "ltr"}>{ui}</div>
        </NextIntlClientProvider>,
    );
}

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

const line = (id: string, description: string, amount: number, extra: Partial<StatementLine> = {}): StatementLine => ({
    id, seq: 1, txnDate: "2026-09-02", valueDate: null, description, reference: null, chequeNo: null, amount,
    runningBalance: null, matchId: null, matchStatus: null, ...extra,
});

const HEADER = ["Date", "Narration", "Cheque No", "Drawee Account", "Debit", "Credit", "Balance"];

describe("the mapping wizard", () => {
    it("guesses and offers the drawee account column, and asks for the narration pattern only without one", async () => {
        expect(guessColumns(HEADER)).toMatchObject({ chequeNo: "Cheque No", draweeAccount: "Drawee Account" });
        expect(fieldsFor("SPLIT")).toContain("draweeAccount");
        expect(fieldsFor("SIGNED")).toContain("draweeAccount");
        const result = {
            status: "PROFILE_REQUIRED", reason: null, grid: [HEADER, ["02/09/2026", "CLG CHQ 100200", "100200", "0111222333", "", "20,000.00", "20,000.00"]],
            sheetNames: [], sheetName: null, fileKind: "CSV", missingColumns: [], errors: [], warnings: [], linesRead: 0, linesNew: 0,
            linesDuplicate: 0, firstDate: null, lastDate: null, openingBalance: null, closingBalance: null, order: null, rows: [],
            importId: null, csvDelimiter: ",",
        };
        stubFetch([{ match: "/imports", body: result }, { match: "/profile", body: null, status: 204 }]);
        renderIn("en", <StatementImportDialog bankAccountId="ba-1" bankName="EI" onClose={() => {}} onImported={() => {}} />);
        fireEvent.change(screen.getByTestId("import-file"), { target: { files: [new File(["x"], "s.csv")] } });
        const select = await screen.findByTestId("map-draweeAccount");
        expect(select).toHaveValue("Drawee Account");
        expect(within(screen.getByTestId("map-columns")).getByText(en.BankRec.field_draweeAccount)).toBeInTheDocument();
        // Mapped from a column: no pattern to type.
        expect(screen.queryByTestId("map-drawee-pattern")).toBeNull();
        fireEvent.change(select, { target: { value: "" } });
        expect(await screen.findByTestId("map-drawee-pattern")).toBeInTheDocument();
    });
});

const WS = {
    bankAccountId: "ba-1", leaves: [{ id: "leaf-m", code: "A-02-02-001", name: "EI Marina", propertyId: "p1" }], needsLeaf: false,
    statementLines: [
        line("la", "CLG CHQ 100200 RENTER A", 20000, { chequeNo: "100200", draweeAccountNo: "0111222333" }),
        line("lb", "CLG CHQ 100200 RENTER B", 20000, { chequeNo: "100200", draweeAccountNo: "0444-555666" }),
    ],
    bookItems: [], matches: [], openingItems: [], reconciledThrough: null,
    clearSuggestions: [
        { statementLineId: "la", chequeIds: ["ca"], chequeLabels: ["100200 Renter A"], amount: 20000, method: "CHEQUE_DRAWEE", confidence: "HIGH" },
        { statementLineId: "lb", chequeIds: ["cb"], chequeLabels: ["100200 Renter B"], amount: 20000, method: "CHEQUE_DRAWEE", confidence: "HIGH" },
    ],
};

const GL = {
    bankAccountId: "ba-1", asOf: "2026-09-03", from: "2026-09-02", statementBalance: 39947.5, glBalance: 40000, difference: -52.5,
    unmatchedLines: [{ kind: "STATEMENT", id: "lc", date: "2026-09-03", document: null, narration: "RETURNED CHQ CHARGES",
        chequeNo: null, amount: -52.5, withoutEvidence: false }],
    unmatchedLinesTotal: -52.5, unmatchedBookItems: [], unmatchedBookTotal: 0, unexplained: 0,
};

describe("the workspace", () => {
    it("lists each credit's deposited cheque, posts one clearing, then all HIGH ones", async () => {
        stubFetch([
            { match: "/workspace", body: WS },
            { match: "/gl-summary", body: GL },
            { method: "POST", match: "/lines/actions/clear-cheques", body: { matchId: "m", journalEntryIds: ["e"], entryNumbers: ["CRT-26/7"] } },
            { method: "POST", match: "/clear-suggested", body: { posted: 2, entryNumbers: ["CRT-26/7", "CRT-26/8"] } },
        ]);
        renderIn("en", <BankReconciliationWorkspace bankAccountId="ba-1" />);
        const row = await screen.findByTestId("clear-suggestion-1");
        expect(row).toHaveTextContent("100200 Renter A");
        expect(row).toHaveTextContent(en.BankRec.clearMethod_CHEQUE_DRAWEE);
        expect(screen.getByTestId("clear-suggestion-2")).toHaveTextContent("100200 Renter B");
        // The statement row shows the drawee account the bank printed, and its suggestion badge.
        expect(within(screen.getByTestId("sl-CLG CHQ 100200 RENTER B")).getByTestId("sl-drawee-lb")).toHaveTextContent("0444-555666");
        expect(within(screen.getByTestId("sl-CLG CHQ 100200 RENTER B")).getByTestId("clear-badge-2")).toBeInTheDocument();

        fireEvent.click(screen.getByTestId("post-clearing-2"));
        await waitFor(() => expect(calls.some(c => c.url.includes("/lines/actions/clear-cheques"))).toBe(true));
        expect(calls.find(c => c.url.includes("/clear-cheques"))!.body).toEqual({ statementLineIds: ["lb"], chequeIds: ["cb"] });
        expect(await screen.findByTestId("ws-notice")).toHaveTextContent("CRT-26/7");

        expect(screen.getByTestId("post-high-clearings")).toHaveTextContent("(2)");
        fireEvent.click(screen.getByTestId("post-high-clearings"));
        await waitFor(() => expect(calls.some(c => c.url.includes("/clear-suggested"))).toBe(true));
        expect(calls.find(c => c.url.includes("/clear-suggested"))!.url).toContain("confidence=HIGH");
        await waitFor(() => expect(screen.getByTestId("ws-notice")).toHaveTextContent("2 clearings posted CRT-26/7, CRT-26/8"));
    });

    it("shows the bank GL against the statement, the difference and the unmatched line, in Arabic too", async () => {
        stubFetch([{ match: "/workspace", body: WS }, { match: "/gl-summary", body: GL }]);
        renderIn("ar", <BankReconciliationWorkspace bankAccountId="ba-1" />);
        const card = await screen.findByTestId("gl-summary");
        await waitFor(() => expect(within(card).getByTestId("gl-difference")).toHaveTextContent("-52.50"));
        expect(card).toHaveTextContent(ar.BankRec.glTitle);
        expect(within(card).getByTestId("gl-statement")).toHaveTextContent("39,947.50");
        expect(within(card).getByTestId("gl-gl")).toHaveTextContent("40,000.00");
        expect(within(card).getByTestId("gl-explained")).toHaveTextContent(ar.BankRec.glExplained);
        fireEvent.click(within(card).getByTestId("gl-toggle-items"));
        expect(within(card).getByTestId("gl-item-lc")).toHaveTextContent("RETURNED CHQ CHARGES");
        // Amounts stay LTR inside the RTL page.
        expect(within(card).getByTestId("gl-difference")).toHaveAttribute("dir", "ltr");
        // No raw keys reach the Arabic page.
        expect(document.body.textContent).not.toMatch(/BankRec\./);
    });
});

describe("the clear dialog", () => {
    it("says which cheque is drawn on another account and pre-selects only the one the server chose", async () => {
        stubFetch([{ match: "/candidates", body: { statementLineId: "la", receive: [], present: [], suspenseBalance: 0,
            bankTrnSet: true, leaves: [], clear: [
                { id: "ca", kind: "CHEQUE", label: "100200 Renter A", amount: 20000, date: "2026-09-01", chequeNo: "100200",
                  propertyId: "p1", status: "DEPOSITED", preselected: true, draweeAccountNo: "0111222333", drawee: "SAME" },
                { id: "cb", kind: "CHEQUE", label: "100200 Renter B", amount: 20000, date: "2026-09-01", chequeNo: "100200",
                  propertyId: "p1", status: "DEPOSITED", preselected: false, draweeAccountNo: "0444555666", drawee: "DIFFERENT" },
            ] } }]);
        renderIn("en", <LineActionDialog lines={[line("la", "CLG CHQ 100200 RENTER A", 20000, { chequeNo: "100200", draweeAccountNo: "0111222333" })]}
                                          initial="clear" onClose={() => {}} onDone={() => {}} />);
        expect(await screen.findByTestId("cand-drawee-cb")).toHaveTextContent(en.BankRec.drawee_DIFFERENT);
        expect(screen.getByTestId("cand-drawee-ca")).toHaveTextContent(en.BankRec.drawee_SAME);
        const boxes = screen.getAllByTestId("cand-100200") as HTMLInputElement[];
        await waitFor(() => expect(boxes.map(b => b.checked)).toEqual([true, false]));
    });
});
