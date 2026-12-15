import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";
import ar from "../../../../../messages/ar.json";
import en from "../../../../../messages/en.json";

/**
 * Statement first (client meeting 14 Dec 2026): the review screen shows each
 * statement credit beside the deposited cheque it is proposed to clear; the
 * user approves in bulk or rejects; an ambiguous row clears only the cheque
 * the user chooses. Synthetic data.
 */

vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));
vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a>,
    useRouter: () => ({ push: vi.fn() }),
}));

import { ClearingReview } from "../ClearingReview";
import type { ClearReview, ClearReviewCheque, ClearReviewRow, StatementLine } from "@/lib/api/bankRec";

type Route = { match: string; method?: string; body: unknown; status?: number };
let calls: { method: string; url: string; body: unknown }[] = [];

function stubFetch(routes: Route[]) {
    calls = [];
    vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
        const u = String(url);
        const method = init?.method ?? "GET";
        const body = init?.body ? JSON.parse(String(init.body)) : undefined;
        calls.push({ method, url: u, body });
        const r = routes.find(x => u.includes(x.match) && (!x.method || x.method === method));
        return new Response(JSON.stringify(r ? r.body : {}), { status: r?.status ?? 200, headers: { "Content-Type": "application/json" } });
    }));
}

function renderIn(locale: "en" | "ar") {
    return render(
        <NextIntlClientProvider locale={locale} messages={locale === "ar" ? ar : en}>
            <div dir={locale === "ar" ? "rtl" : "ltr"}><ClearingReview bankAccountId="ba-1" /></div>
        </NextIntlClientProvider>,
    );
}

afterEach(() => { cleanup(); vi.unstubAllGlobals(); });

const line = (id: string, description: string, amount: number, chequeNo: string | null): StatementLine => ({
    id, seq: 1, txnDate: "2026-09-15", valueDate: "2026-09-16", description, reference: null, chequeNo, amount,
    runningBalance: null, matchId: null, matchStatus: null, draweeAccountNo: null,
});

const cheque = (id: string, no: string, payer: string, amount: number, extra: Partial<ClearReviewCheque> = {}): ClearReviewCheque => ({
    id, chequeNo: no, amount, chequeDate: "2026-09-01", depositedAt: "2026-09-01", windowEnds: "2026-10-01", payer,
    unit: "U-1", property: "Palm Court", bank: null, routingNumber: null, draweeAccountNo: null, drawee: null,
    routingInText: false, bankInText: false, inWindow: true, ...extra,
});

const row = (l: StatementLine, confidence: ClearReviewRow["confidence"], candidates: ClearReviewCheque[], proposed: string[],
             method: ClearReviewRow["method"] = "CHEQUE", reasons: string[] = []): ClearReviewRow =>
    ({ line: l, method, confidence, reasons, candidates, proposedChequeIds: proposed });

const REVIEW: ClearReview = {
    bankAccountId: "ba-1", profileSaved: true, chequeNoColumnMapped: true, windowDays: 30,
    rows: [
        row(line("l1", "CLG CHQ 11", 20000, "11"), "HIGH", [cheque("c1", "000011", "Renter A", 20000)], ["c1"]),
        row(line("l2", "CLG CHQ 12 RTG 803320111", 8000, "12"), "MEDIUM",
            [cheque("c2", "000012", "Renter B", 8000, { routingNumber: "803320111", routingInText: true }),
             cheque("c3", "000012", "Renter C", 8000)], ["c2"], "CHEQUE_ROUTING", ["severalSameNumber"]),
        row(line("l3", "CLG CHQ 10", 5000, "10"), "AMBIGUOUS",
            [cheque("c4", "000010", "Renter D", 5000), cheque("c5", "000010", "Renter E", 5000)], [], "CHEQUE", ["severalSameNumber"]),
    ],
    rejected: [line("l9", "CLG CHQ 99", 700, "99")],
};

describe("the cheque clearing review", () => {
    it("shows statement and books side by side, selects the high rows, and approves them with a chosen ambiguous cheque", async () => {
        stubFetch([
            { match: "/clear-review/approve", method: "POST", body: { posted: 2, entryNumbers: ["CRT-1", "CRT-2"] } },
            { match: "/clear-review", body: REVIEW },
        ]);
        renderIn("en");
        expect(await screen.findByTestId("review-row-l1")).toHaveTextContent("CLG CHQ 11");
        expect(screen.getByTestId("review-row-l1")).toHaveTextContent("Renter A");
        expect(screen.getByTestId("review-confidence-l2")).toHaveTextContent(en.BankRec.confidence_MEDIUM);
        expect(screen.getByTestId("review-row-l2")).toHaveTextContent(en.BankRec.clearMethod_CHEQUE_ROUTING);
        // A proposed row shows its pick only; an ambiguous one every candidate, to choose from.
        expect(screen.queryByTestId("review-cheque-c3")).toBeNull();
        expect(screen.getByTestId("review-choose-l3")).toHaveTextContent(en.BankRec.reviewChoose);
        expect(screen.getByTestId("review-cheque-c4")).toBeInTheDocument();
        expect(screen.getByTestId("review-cheque-c5")).toBeInTheDocument();
        expect(screen.getByTestId("review-window")).toHaveTextContent("30");

        // "Select every high-confidence row" ticks only the HIGH one.
        fireEvent.click(screen.getByTestId("review-select-high"));
        expect(screen.getByTestId("review-select-l1")).toBeChecked();
        expect(screen.getByTestId("review-select-l2")).not.toBeChecked();
        expect(screen.getByTestId("review-select-l3")).not.toBeChecked();
        expect(screen.getByTestId("review-approve")).toHaveTextContent("(1)");
        // Ticking the ambiguous row alone does not make it approvable: no cheque is chosen.
        fireEvent.click(screen.getByTestId("review-select-l3"));
        expect(screen.getByTestId("review-approve")).toHaveTextContent("(1)");
        fireEvent.click(screen.getByTestId("review-candidate-l3-c5"));
        expect(screen.getByTestId("review-approve")).toHaveTextContent("(2)");

        fireEvent.click(screen.getByTestId("review-approve"));
        await waitFor(() => expect(calls.some(c => c.url.includes("/clear-review/approve"))).toBe(true));
        const approve = calls.find(c => c.url.includes("/clear-review/approve"))!;
        expect(approve.url).toContain("/api/proxy/v1/finance/bank-reconciliation/bank-accounts/ba-1/clear-review/approve");
        expect(approve.body).toEqual({ items: [
            { statementLineId: "l1", chequeIds: ["c1"] },
            { statementLineId: "l3", chequeIds: ["c5"] },
        ] });
        expect(await screen.findByTestId("review-notice")).toHaveTextContent("2 cheques cleared: CRT-1, CRT-2");
    });

    it("rejects the ticked rows and restores a rejected line", async () => {
        stubFetch([
            { match: "/clear-review/reject", method: "POST", body: { rejected: 1 } },
            { match: "/clear-review/restore", method: "POST", body: { restored: 1 } },
            { match: "/clear-review", body: REVIEW },
        ]);
        renderIn("en");
        fireEvent.click(await screen.findByTestId("review-select-l3"));
        fireEvent.click(screen.getByTestId("review-reject"));
        await waitFor(() => expect(calls.some(c => c.url.includes("/clear-review/reject"))).toBe(true));
        expect(calls.find(c => c.url.includes("/clear-review/reject"))!.body).toEqual({ statementLineIds: ["l3"] });
        expect(await screen.findByTestId("review-notice")).toHaveTextContent("1 line rejected");

        expect(screen.getByTestId("review-rejected")).toHaveTextContent("CLG CHQ 99");
        fireEvent.click(screen.getByTestId("restore-l9"));
        await waitFor(() => expect(calls.some(c => c.url.includes("/clear-review/restore"))).toBe(true));
        expect(calls.find(c => c.url.includes("/clear-review/restore"))!.body).toEqual({ statementLineIds: ["l9"] });
    });

    it("says so when the column mapping has no cheque-number column, and shows a coded refusal in Arabic", async () => {
        stubFetch([
            { match: "/clear-review/approve", method: "POST", status: 400,
              body: { message: "A row is no longer proposed", code: "bankrec.proposalGone", args: {} } },
            { match: "/clear-review", body: { ...REVIEW, chequeNoColumnMapped: false } },
        ]);
        renderIn("ar");
        expect(await screen.findByTestId("review-no-cheque-column")).toHaveTextContent(ar.BankRec.reviewNoChequeColumn);
        expect(screen.getByText(ar.BankRec.reviewTitle)).toBeInTheDocument();
        expect(screen.getByTestId("review-confidence-l3")).toHaveTextContent(ar.BankRec.confidence_AMBIGUOUS);
        fireEvent.click(screen.getByTestId("review-select-high"));
        fireEvent.click(screen.getByTestId("review-approve"));
        expect(await screen.findByTestId("review-error")).toHaveTextContent(ar.BankRec.errors.bankrec.proposalGone);
    });

    it("offers no choice on an ambiguous deposit-day group: it is matched by hand (PR #546 review M-1)", async () => {
        const group = row(line("l7", "INWARD CLEARING", 15000, null), "AMBIGUOUS",
            [cheque("c7", "000010", "Renter F", 5000), cheque("c8", "000020", "Renter G", 10000)], [], "GROUP",
            ["noChequeNo", "chequeOnTwoLines"]);
        stubFetch([{ match: "/clear-review", body: { ...REVIEW, rows: [group], rejected: [] } }]);
        renderIn("en");
        expect(await screen.findByTestId("review-choose-l7")).toHaveTextContent(en.BankRec.reviewGroupManual);
        expect(screen.queryByTestId("review-candidate-l7-c7")).toBeNull();
        expect(screen.getByTestId("review-cheque-c7")).toBeInTheDocument();
        expect(screen.getByTestId("review-cheque-c8")).toBeInTheDocument();
        // Tickable for a rejection, never approvable.
        fireEvent.click(screen.getByTestId("review-select-l7"));
        expect(screen.getByTestId("review-approve")).toBeDisabled();
        expect(screen.getByTestId("review-reject")).toBeEnabled();
    });

    it("says when nothing is waiting", async () => {
        stubFetch([{ match: "/clear-review", body: { ...REVIEW, rows: [], rejected: [] } }]);
        renderIn("en");
        expect(await screen.findByTestId("review-empty")).toHaveTextContent(en.BankRec.reviewEmpty);
        expect(screen.getByTestId("review-approve")).toBeDisabled();
    });
});
