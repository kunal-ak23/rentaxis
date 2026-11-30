import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";

/**
 * Plan A4, the cheque register: Withdraw beside Clear and Bounce on a deposited
 * cheque (one row, or the ticked Deposited selection), Replace on a registered
 * cheque, the "Deposited on" window and the contract filter.
 */

const search = vi.hoisted(() => ({ value: "" }));
vi.mock("next/navigation", () => ({ useSearchParams: () => new URLSearchParams(search.value) }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "PROPERTY_MANAGER" } } }) }));
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a> }));
vi.mock("@/components/finance/useNameLookup", () => ({ useNameLookup: () => ({ options: [], name: () => "", loading: false }) }));
vi.mock("@/lib/api/bankRec", () => ({ bankRecApi: { chequeEvidence: vi.fn().mockResolvedValue([]) } }));
vi.mock("@/components/pickers/LeasePicker", () => ({
    LeasePicker: ({ value, onChange, testId }: { value: string; onChange: (id: string) => void; testId?: string }) => (
        <input data-testid={testId} value={value} onChange={e => onChange(e.target.value)} />
    ),
}));

const api = vi.hoisted(() => ({
    list: vi.fn(), summary: vi.fn(), aging: vi.fn(), withdraw: vi.fn(), withdrawBatch: vi.fn(),
}));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chequeApi: {
            ...m.chequeApi, list: api.list, summary: api.summary, aging: api.aging,
            withdraw: api.withdraw, withdrawBatch: api.withdrawBatch,
        },
    };
});

import ChequeRegisterPanel from "../ChequeRegisterPanel";
import type { Cheque } from "@/lib/api/leasing";

function cheque(over: Partial<Cheque> & { id: string; seqNo: number }): Cheque {
    return {
        leaseId: "l1", propertyId: "p1", unitId: "u1", renterId: "r1",
        propertyName: "Palm Ridge", unitIdentifier: "R-101", renterName: "Omar",
        postingDate: "2026-01-01", chequeNumber: "880102", chequeDate: "2026-09-01",
        payeeBank: "ENBD", payerName: "Omar", debitAccountId: null, debitAccountName: null,
        narration: null, mode: "PDC", status: "DEPOSITED", failureReason: null,
        replacesId: null, replacedById: null, imageUrl: null, depositedAt: "2026-09-06", clearedAt: null,
        bouncedAt: null, returnedAt: null, pdrJournalId: null, crtJournalId: null, cbrJournalId: null,
        penaltyAssessmentId: null, due: false, overdue: false, daysOverdue: 0, ledgerSettled: false,
        amount: 30000,
        ...over,
    };
}
const page = (content: Cheque[]) => ({ content, totalElements: content.length, totalPages: 1, number: 0, size: 25 });

function renderPanel(messages: typeof en = en, locale = "en") {
    api.summary.mockResolvedValue({});
    api.aging.mockResolvedValue({ buckets: [], totalCount: 0 });
    return render(
        <NextIntlClientProvider locale={locale} messages={messages}>
            <ChequeRegisterPanel />
        </NextIntlClientProvider>,
    );
}

afterEach(() => { cleanup(); vi.clearAllMocks(); search.value = ""; });

describe("ChequeRegisterPanel — withdraw (plan A4)", () => {
    it("offers Withdraw, Clear and Bounce on a deposited cheque, and Replace on a registered one", async () => {
        api.list.mockResolvedValue(page([
            cheque({ id: "d1", seqNo: 1 }),
            cheque({ id: "r1", seqNo: 2, status: "REGISTERED", depositedAt: null }),
            cheque({ id: "k1", seqNo: 3, status: "REGISTERED", depositedAt: null, mode: "CASH", chequeNumber: null }),
        ]));
        renderPanel();

        expect(await screen.findByTestId("cheque-row-action-withdraw-d1")).toHaveTextContent("Withdraw");
        expect(screen.getByTestId("cheque-row-action-clear-d1")).toBeInTheDocument();
        expect(screen.getByTestId("cheque-row-action-bounce-d1")).toBeInTheDocument();
        expect(screen.getByTestId("cheque-row-action-replace-r1")).toBeInTheDocument();
        // Cash is received at the counter: never deposited, never withdrawn.
        expect(screen.queryByTestId("cheque-row-action-deposit-k1")).toBeNull();
        expect(screen.queryByTestId("cheque-row-action-withdraw-k1")).toBeNull();
        expect(screen.queryByTestId("cheque-row-action-replace-k1")).toBeNull();
    });

    it("withdraws one cheque with a date and an optional reason", async () => {
        api.list.mockResolvedValue(page([cheque({ id: "d1", seqNo: 1 })]));
        api.withdraw.mockResolvedValue(cheque({ id: "d1", seqNo: 1, status: "REGISTERED" }));
        renderPanel();

        fireEvent.click(await screen.findByTestId("cheque-row-action-withdraw-d1"));
        expect(screen.getByText("Withdrawal Date")).toBeInTheDocument();
        expect(screen.getByText("Reason (optional)")).toBeInTheDocument();
        fireEvent.change(screen.getByTestId("cheque-action-date"), { target: { value: "2026-09-10" } });
        fireEvent.change(screen.getByLabelText("Reason (optional)"), { target: { value: "Tenant replacing it" } });
        fireEvent.click(screen.getByTestId("cheque-withdraw-confirm"));

        await waitFor(() => expect(api.withdraw).toHaveBeenCalledWith("d1", { date: "2026-09-10", notes: "Tenant replacing it" }));
        await waitFor(() => expect(api.list).toHaveBeenCalledTimes(2));
    });

    it("withdraws the ticked deposited cheques together", async () => {
        search.value = "status=DEPOSITED";
        api.list.mockResolvedValue(page([cheque({ id: "d1", seqNo: 1 }), cheque({ id: "d2", seqNo: 2, amount: 5000 })]));
        api.withdrawBatch.mockResolvedValue([]);
        renderPanel();

        fireEvent.click(await screen.findByTestId("clear-batch-select-d1"));
        fireEvent.click(screen.getByTestId("clear-batch-select-d2"));
        fireEvent.click(screen.getByTestId("withdraw-batch-open"));
        expect(screen.getByTestId("withdraw-batch-total")).toHaveTextContent("2 deposited cheques selected");
        fireEvent.change(screen.getByTestId("withdraw-batch-reason"), { target: { value: "Contract terminated" } });
        fireEvent.click(screen.getByTestId("withdraw-batch-confirm"));

        await waitFor(() => expect(api.withdrawBatch).toHaveBeenCalledWith(expect.objectContaining({
            chequeIds: ["d1", "d2"], reason: "Contract terminated",
        })));
    });

    it("says when a registered cheque was withdrawn and by whom", async () => {
        api.list.mockResolvedValue(page([cheque({
            id: "r1", seqNo: 1, status: "REGISTERED", depositedAt: null,
            withdrawnAt: "2026-09-08", withdrawnByName: "Sara", withdrawalReason: "Account closed",
        })]));
        renderPanel();
        const note = await screen.findByTestId("cheque-withdrawn-r1");
        expect(note).toHaveTextContent("Withdrawn");
        expect(note).toHaveTextContent("Sara");
        expect(note).toHaveAttribute("title", "Account closed");
    });

    it("labels the action in Arabic", async () => {
        api.list.mockResolvedValue(page([cheque({ id: "d1", seqNo: 1 })]));
        renderPanel(ar as typeof en, "ar");
        expect(await screen.findByTestId("cheque-row-action-withdraw-d1")).toHaveTextContent("سحب");
    });
});

describe("ChequeRegisterPanel — deposited-on and contract filters (plan A4)", () => {
    it("sends the deposited-on window and the contract, beside the cheque-date range", async () => {
        api.list.mockResolvedValue(page([]));
        renderPanel();
        await waitFor(() => expect(api.list).toHaveBeenCalledTimes(1));

        fireEvent.change(screen.getByTestId("cheque-deposited-from"), { target: { value: "2026-11-29" } });
        fireEvent.change(screen.getByTestId("cheque-deposited-to"), { target: { value: "2026-11-29" } });
        fireEvent.change(screen.getByTestId("cheque-contract-filter"), { target: { value: "0f2d6c1e-1b7a-4a59-9a43-6c1d2b0e7f11" } });
        fireEvent.click(screen.getByTestId("cheque-filter-apply"));

        await waitFor(() => expect(api.list).toHaveBeenLastCalledWith(expect.objectContaining({
            depositedFrom: "2026-11-29", depositedTo: "2026-11-29",
            leaseId: "0f2d6c1e-1b7a-4a59-9a43-6c1d2b0e7f11",
        })));
        expect(window.location.search).toContain("depositedFrom=2026-11-29");
        expect(window.location.search).toContain("contractId=0f2d6c1e-1b7a-4a59-9a43-6c1d2b0e7f11");
    });

    it("opens on the filters in its URL", async () => {
        search.value = "depositedFrom=2026-11-29&depositedTo=2026-11-29";
        api.list.mockResolvedValue(page([]));
        renderPanel();
        await waitFor(() => expect(api.list).toHaveBeenCalledWith(expect.objectContaining({
            depositedFrom: "2026-11-29", depositedTo: "2026-11-29",
        })));
    });
});
