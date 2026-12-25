import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => <a href={href} {...rest}>{children}</a> }));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "ACCOUNTANT" } } }) }));

const returned = vi.hoisted(() => vi.fn());
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, chequeApi: { ...m.chequeApi, returned } };
});

import ReturnReplacePanel from "../ReturnReplacePanel";
import type { Cheque } from "@/lib/api/leasing";

/**
 * S16-14: `ChequeService.requireOurs` refuses Replace outright for a cheque
 * banked by the previous owner before an acquisition — the button must not
 * be offered on a row that carries the flag (even though, in practice, such a
 * row is never BOUNCED — `markSettledBeforeAcquisition` sets CLEARED — this
 * is the defensive mirror of that server rule).
 */
function cheque(over: Partial<Cheque> & { id: string; seqNo: number }): Cheque {
    return {
        leaseId: "l1", propertyId: "p1", unitId: "u1", renterId: "r1",
        propertyName: "Sample Heights", unitIdentifier: "204", renterName: "Sample Renter One",
        postingDate: "2026-01-01", chequeNumber: "000101", chequeDate: "2026-06-01",
        payeeBank: "ENBD", payerName: "Sample Renter One", debitAccountId: null, debitAccountName: null,
        narration: null, mode: "PDC", status: "BOUNCED", failureReason: null,
        replacesId: null, replacedById: null, imageUrl: null, depositedAt: null, clearedAt: null,
        bouncedAt: null, returnedAt: null, pdrJournalId: null, crtJournalId: null, cbrJournalId: null,
        penaltyAssessmentId: null, due: false, overdue: false, daysOverdue: 0, ledgerSettled: false,
        amount: 1000,
        ...over,
    };
}

const page = (content: Cheque[]) => ({ content, totalElements: content.length, totalPages: 1, number: 0, size: 25 });

afterEach(() => { cleanup(); returned.mockReset(); });

describe("ReturnReplacePanel", () => {
    it("offers Replace on an ordinary bounced row", async () => {
        returned.mockResolvedValue(page([cheque({ id: "c1", seqNo: 1 })]));
        render(<ReturnReplacePanel />);
        expect(await screen.findByTestId("cheque-row-action-replace-c1")).toBeInTheDocument();
    });

    it("reads the open returned-cheque queue, not every row that ever bounced (tutorial 40)", async () => {
        returned.mockResolvedValue(page([cheque({ id: "c1", seqNo: 1 })]));
        render(<ReturnReplacePanel propertyId="p9" />);
        await screen.findByTestId("cheque-row-c1");
        expect(returned).toHaveBeenCalledWith({ propertyId: "p9", status: "OPEN", page: 0, size: 25 });
    });

    it("withholds Replace for a cheque settled before the acquisition", async () => {
        returned.mockResolvedValue(page([cheque({ id: "c2", seqNo: 2, settledBeforeAcquisition: true })]));
        render(<ReturnReplacePanel />);
        await screen.findByTestId("cheque-row-c2");
        expect(screen.queryByTestId("cheque-row-action-replace-c2")).not.toBeInTheDocument();
    });

    it("holds Replace back while a write-off is pending approval (PR #397 R1-P3-1)", async () => {
        returned.mockResolvedValue(page([cheque({ id: "c3", seqNo: 3, writeOffPending: true })]));
        render(<ReturnReplacePanel />);
        const replace = await screen.findByTestId("cheque-row-action-replace-c3");
        expect(replace).toBeDisabled();
        expect(screen.getByTestId("cheque-write-off-pending-c3")).toHaveTextContent("A write-off is pending approval");
    });

    it("shows what is still owed, with the face value beside it (PR #397 R1-P3-2)", async () => {
        returned.mockResolvedValue(page([
            cheque({ id: "c4", seqNo: 4, amount: 12750, openAmount: 7510.27 }),
            cheque({ id: "c5", seqNo: 5, amount: 1000, openAmount: 1000 }),
        ]));
        render(<ReturnReplacePanel />);
        expect(await screen.findByTestId("cheque-row-owed-c4")).toHaveTextContent("7,510.27");
        expect(screen.getByTestId("cheque-row-face-c4")).toHaveTextContent("of 12,750.00");
        expect(screen.queryByTestId("cheque-row-face-c5")).not.toBeInTheDocument();
    });

    describe("history: Open / Settled / All (client, 23 Dec 2026)", () => {
        const settledByCheque = cheque({
            id: "s1", seqNo: 6, status: "REPLACED", amount: 12750, bouncedAt: "2026-02-01",
            returnOutcome: {
                settled: true, how: "REPLACED", settledOn: "2026-02-05", outstanding: 0, receiptNumbers: [],
                replacements: [{ id: "r1", chequeNumber: "000777", mode: "PDC", status: "REGISTERED", date: "2026-02-05", receiptNumber: null }],
            },
        });
        const settledByReceipt = cheque({
            id: "s2", seqNo: 7, status: "BOUNCED", amount: 3000, openAmount: 0,
            returnOutcome: { settled: true, how: "RECEIPT", settledOn: null, outstanding: 0, replacements: [], receiptNumbers: ["RR-26/3", "RR-26/4"] },
        });
        const open = cheque({
            id: "o1", seqNo: 8, amount: 12750, openAmount: 12750,
            returnOutcome: { settled: false, how: null, settledOn: null, outstanding: 12750, replacements: [], receiptNumbers: [] },
        });

        it("asks for the view chosen, from the first page", async () => {
            returned.mockResolvedValue(page([open]));
            render(<ReturnReplacePanel />);
            await screen.findByTestId("cheque-row-o1");
            expect(returned).toHaveBeenLastCalledWith({ propertyId: undefined, status: "OPEN", page: 0, size: 25 });
            fireEvent.change(screen.getByTestId("return-replace-status-filter"), { target: { value: "SETTLED" } });
            await waitFor(() => expect(returned).toHaveBeenLastCalledWith({ propertyId: undefined, status: "SETTLED", page: 0, size: 25 }));
            fireEvent.change(screen.getByTestId("return-replace-status-filter"), { target: { value: "ALL" } });
            await waitFor(() => expect(returned).toHaveBeenLastCalledWith({ propertyId: undefined, status: "ALL", page: 0, size: 25 }));
        });

        it("shows how a settled return was closed, owes nothing and offers no replace", async () => {
            returned.mockResolvedValue(page([settledByCheque, settledByReceipt, open]));
            render(<ReturnReplacePanel />);
            expect(await screen.findByTestId("cheque-row-settled-how-s1")).toHaveTextContent("Replaced by cheque 000777 on 05/02/2026");
            expect(screen.getByTestId("cheque-row-return-status-s1")).toHaveTextContent("Settled");
            expect(screen.getByTestId("cheque-row-owed-s1")).toHaveTextContent("0.00");
            expect(screen.getByTestId("cheque-row-face-s1")).toHaveTextContent("of 12,750.00");
            expect(screen.queryByTestId("cheque-row-action-replace-s1")).not.toBeInTheDocument();

            expect(screen.getByTestId("cheque-row-settled-how-s2")).toHaveTextContent("Paid by receipt RR-26/3, RR-26/4");
            expect(screen.getByTestId("cheque-row-settled-how-s2")).not.toHaveTextContent(" on ");
            expect(screen.queryByTestId("cheque-row-action-replace-s2")).not.toBeInTheDocument();

            expect(screen.getByTestId("cheque-row-return-status-o1")).toHaveTextContent("Open");
            expect(screen.queryByTestId("cheque-row-settled-how-o1")).not.toBeInTheDocument();
            expect(screen.getByTestId("cheque-row-action-replace-o1")).toBeEnabled();
        });

        it("says a cash replacement is pending and a replacement that bounced settled nothing (review r1)", async () => {
            const pending = cheque({
                id: "p1", seqNo: 9, status: "REPLACED", amount: 3000,
                returnOutcome: {
                    settled: true, how: "REPLACED_PENDING", settledOn: "2026-05-03", outstanding: 0, receiptNumbers: [],
                    replacements: [{ id: "r2", chequeNumber: null, mode: "CASH", status: "REGISTERED", date: "2026-05-03", receiptNumber: null, bounced: false }],
                },
            });
            const bouncedAgain = cheque({
                id: "p2", seqNo: 10, status: "REPLACED", amount: 3000,
                returnOutcome: {
                    settled: true, how: "REPLACEMENT_BOUNCED", settledOn: null, outstanding: 0, receiptNumbers: [],
                    replacements: [{ id: "r3", chequeNumber: "000888", mode: "PDC", status: "BOUNCED", date: "2026-08-03", receiptNumber: null, bounced: true }],
                },
            });
            returned.mockResolvedValue(page([pending, bouncedAgain]));
            render(<ReturnReplacePanel />);
            expect(await screen.findByTestId("cheque-row-settled-how-p1")).toHaveTextContent("Replaced by Cash, pending");
            expect(screen.getByTestId("cheque-row-settled-how-p1")).not.toHaveTextContent("cheque —");
            expect(screen.getByTestId("cheque-row-settled-how-p2")).toHaveTextContent("Replaced; the replacement bounced");
            expect(screen.getByTestId("cheque-row-settled-how-p2")).not.toHaveTextContent("000888");
        });

        it("shows a saved received-back date read-only on a written-off or transferred row (review r1)", async () => {
            const settled = { settled: true, outstanding: 0, settledOn: null, replacements: [], receiptNumbers: [] };
            returned.mockResolvedValue(page([
                cheque({ id: "w1", seqNo: 11, status: "CANCELLED", receivedBackOn: "2026-03-04", returnOutcome: { ...settled, how: "WRITTEN_OFF" } }),
                cheque({ id: "t1", seqNo: 12, status: "TRANSFERRED", returnOutcome: { ...settled, how: "TRANSFERRED" } }),
            ]));
            render(<ReturnReplacePanel />);
            expect(await screen.findByTestId("cheque-received-back-readonly-w1")).toHaveTextContent("04/03/2026");
            expect(screen.getByTestId("cheque-received-back-readonly-t1")).toHaveTextContent("—");
            expect(screen.queryByTestId("cheque-received-back-w1")).not.toBeInTheDocument();
            expect(screen.queryByTestId("cheque-received-back-t1")).not.toBeInTheDocument();
        });

        it("puts the received-back date on open and settled rows alike", async () => {
            returned.mockResolvedValue(page([{ ...settledByCheque, receivedBackOn: "2026-02-03" }, open]));
            render(<ReturnReplacePanel />);
            expect(await screen.findByTestId("cheque-received-back-s1")).toHaveValue("2026-02-03");
            expect(screen.getByTestId("cheque-received-back-s1")).toHaveAttribute("min", "2026-02-01");
            expect(screen.getByTestId("cheque-received-back-o1")).toHaveValue("");
        });
    });
});
