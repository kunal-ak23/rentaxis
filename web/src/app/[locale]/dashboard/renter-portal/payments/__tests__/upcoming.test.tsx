import { cleanup, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import type { RenterCheque } from "@/lib/api/leasing";

/**
 * Client demo feedback (27 Nov) on the tenant's My payments screen:
 * an "Upcoming payments" list (coming instalments not yet paid or cleared,
 * soonest first, the next one highlighted), payment names from the row's
 * narration instead of "Cheque 5", and every amount in AED, never "$".
 */

const api = vi.hoisted(() => ({ myPayments: vi.fn() }));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, onlinePayApi: { ...m.onlinePayApi, ...api } };
});

import RenterPaymentsPage from "../page";

function row(over: Partial<RenterCheque> = {}): RenterCheque {
    return {
        id: "c1", leaseId: "l1", installmentNumber: 1, dueDate: "2027-06-01",
        amount: 12500, status: "REGISTERED", mode: "PDC", chequeNumber: "CHQ-1",
        bankName: "ENBD", narration: null, propertyName: "Sample Vista", unitIdentifier: "A-204",
        renterName: "Tenant", due: false, overdue: false, daysOverdue: 0, gracePeriodDays: 5,
        penaltyOutstanding: 0, payable: 12500, payableOnline: false, onlineEnabled: false, penaltyAssessmentId: null,
        failureReason: null, clearedAt: null, statusChangedAt: null,
        ...over,
    };
}

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <RenterPaymentsPage />
        </NextIntlClientProvider>,
    );
}

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

const MIXED = [
    // Out of order on purpose: the list must sort soonest first.
    row({ id: "rent3", installmentNumber: 3, dueDate: "2027-09-01", chequeNumber: "000103", narration: "Rent 3 of 4" }),
    row({ id: "rent2", installmentNumber: 2, dueDate: "2027-06-01", chequeNumber: "000102", narration: "Rent 2 of 4" }),
    row({ id: "parking", installmentNumber: 5, dueDate: "2027-07-15", mode: "TRANSFER", chequeNumber: null,
        narration: "Parking fee", amount: 1500, payable: 1500 }),
    row({ id: "online", installmentNumber: 6, dueDate: "2027-08-01", mode: "ONLINE", chequeNumber: null,
        status: "ONLINE_PENDING", narration: null, amount: 900, payable: 900 }),
    // Owed now: listed under Due now, not repeated as upcoming.
    row({ id: "due", installmentNumber: 1, dueDate: "2026-11-01", due: true, chequeNumber: "000101",
        narration: "Rent 1 of 4" }),
    // Not upcoming: cleared, at the bank, bounced.
    row({ id: "cleared", installmentNumber: 7, dueDate: "2026-01-01", status: "CLEARED", narration: "Security deposit",
        payable: 0 }),
    row({ id: "deposited", installmentNumber: 8, dueDate: "2026-10-01", status: "DEPOSITED", payable: 0 }),
    row({ id: "bounced", installmentNumber: 9, dueDate: "2026-09-01", status: "BOUNCED", payable: 0 }),
];

const NOTHING_DUE = MIXED.filter(r => r.id !== "due");

describe("RenterPaymentsPage — upcoming payments", () => {
    it("lists only coming unpaid instalments, soonest first, with the next one highlighted", async () => {
        api.myPayments.mockResolvedValue(NOTHING_DUE);
        renderPage();

        const section = await screen.findByTestId("upcoming-payments");
        expect(within(section).getByText("Upcoming payments")).toBeInTheDocument();
        const ids = within(section).getAllByTestId(/^upcoming-row-/).map(el => el.getAttribute("data-testid"));
        expect(ids).toEqual(["upcoming-row-rent2", "upcoming-row-parking", "upcoming-row-online", "upcoming-row-rent3"]);

        const next = screen.getByTestId("upcoming-row-rent2");
        expect(next).toHaveAttribute("data-next", "true");
        expect(within(next).getByText("Next")).toBeInTheDocument();
        expect(screen.getByTestId("upcoming-row-rent3")).not.toHaveAttribute("data-next");
    });

    it("does not badge an upcoming row as Next while something is due now", async () => {
        api.myPayments.mockResolvedValue(MIXED);
        renderPage();
        const section = await screen.findByTestId("upcoming-payments");
        expect(screen.getByTestId("due-row-due")).toBeInTheDocument();
        expect(screen.getByTestId("upcoming-row-rent2")).not.toHaveAttribute("data-next");
        expect(within(section).queryByText("Next")).not.toBeInTheDocument();
    });

    it("never lists a past-dated row the server flags due, even with nothing payable", async () => {
        api.myPayments.mockResolvedValue([
            row({ id: "zero", dueDate: "2026-10-01", due: true, payable: 0 }),
            row({ id: "future", dueDate: "2027-10-01" }),
        ]);
        renderPage();
        await screen.findByTestId("upcoming-row-future");
        expect(screen.queryByTestId("upcoming-row-zero")).not.toBeInTheDocument();
    });

    it("shows due date, narration, AED amount, mode, cheque number, contract/unit and status on each row", async () => {
        api.myPayments.mockResolvedValue(MIXED);
        renderPage();

        const rent2 = await screen.findByTestId("upcoming-row-rent2");
        expect(within(rent2).getByText("01/06/2027")).toBeInTheDocument();
        expect(within(rent2).getByText("Rent 2 of 4")).toBeInTheDocument();
        expect(within(rent2).getByText(/AED\s*12,500\.00/)).toBeInTheDocument();
        expect(within(rent2).getByText("Post-Dated Cheque")).toBeInTheDocument();
        expect(within(rent2).getByText("000102")).toBeInTheDocument();
        expect(within(rent2).getByText("Sample Vista - A-204")).toBeInTheDocument();
        expect(within(rent2).getByText("Scheduled")).toBeInTheDocument();

        const parking = screen.getByTestId("upcoming-row-parking");
        expect(within(parking).getByText("Parking fee")).toBeInTheDocument();
        expect(within(parking).getByText("Bank Transfer")).toBeInTheDocument();
        expect(within(parking).getByText("—")).toBeInTheDocument();

        // No narration: an online row falls back to "Payment N" (it is not a cheque),
        // and an online checkout in progress says so.
        const online = screen.getByTestId("upcoming-row-online");
        expect(within(online).getByText("Payment 6")).toBeInTheDocument();
        expect(within(online).queryByText("Cheque 6")).not.toBeInTheDocument();
        expect(within(online).getByText("Payment In Progress")).toBeInTheDocument();
    });

    it("hides the section when nothing is coming", async () => {
        api.myPayments.mockResolvedValue([
            row({ id: "due", due: true, dueDate: "2026-11-01" }),
            row({ id: "cleared", status: "CLEARED", dueDate: "2026-01-01", payable: 0 }),
        ]);
        renderPage();
        await waitFor(() => expect(screen.getByTestId("due-row-due")).toBeInTheDocument());
        expect(screen.queryByTestId("upcoming-payments")).not.toBeInTheDocument();
    });
});

describe("RenterPaymentsPage — payment names", () => {
    it("names due, next-due and history rows by narration, falling back to the numbered label", async () => {
        api.myPayments.mockResolvedValue([
            row({ id: "due", installmentNumber: 1, dueDate: "2026-11-01", due: true, narration: "Rent 1 of 4" }),
            row({ id: "due-blank", installmentNumber: 4, dueDate: "2026-11-05", due: true, narration: "   " }),
            row({ id: "due-cash", installmentNumber: 5, dueDate: "2026-11-06", due: true, mode: "CASH", narration: null }),
            row({ id: "cleared", installmentNumber: 2, dueDate: "2026-01-01", status: "CLEARED",
                narration: "Security deposit", payable: 0 }),
        ]);
        renderPage();

        const due = await screen.findByTestId("due-row-due");
        expect(within(due).getByText("Rent 1 of 4")).toBeInTheDocument();
        expect(within(screen.getByTestId("due-row-due-blank")).getByText("Cheque 4")).toBeInTheDocument();
        expect(within(screen.getByTestId("due-row-due-cash")).getByText("Payment 5")).toBeInTheDocument();
        expect(within(screen.getByTestId("history-row-cleared")).getByText("Security deposit")).toBeInTheDocument();
        // The next-due card names it too.
        expect(screen.getByText(/Rent 1 of 4 · CHQ-1/)).toBeInTheDocument();
        expect(screen.queryByText("Cheque 1")).not.toBeInTheDocument();
    });
});

describe("RenterPaymentsPage — currency", () => {
    it("never renders a dollar sign or dollar icon; every amount is AED", async () => {
        api.myPayments.mockResolvedValue(MIXED);
        const { container } = renderPage();
        await screen.findByTestId("upcoming-payments");

        expect(container.textContent).not.toContain("$");
        expect(container.textContent).not.toMatch(/USD/);
        expect(container.querySelector(".lucide-dollar-sign, .lucide-circle-dollar-sign")).toBeNull();
        // The Due now total and the next-due card carry the currency too.
        expect(within(screen.getByTestId("amount-due-total")).getByText(/AED\s*12,500\.00/)).toBeInTheDocument();
    });
});
