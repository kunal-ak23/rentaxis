import { cleanup, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../../messages/en.json";
import type { LeaseDetail, SettlementResponse, SettlementStatement, TerminationFigures } from "@/lib/api/leasing";

/**
 * Review #550: a terminated contract's "how the balance is made up" card. Once the
 * settlement is FINALIZED it shows the figures frozen with the row — the live
 * statement moves after the STL (the tenant's account and the deposit go to zero).
 * A settlement finalised before the figures were stored shows no card.
 */

let role = "ACCOUNTANT";

vi.mock("next/navigation", () => ({ useParams: () => ({ id: "lease-1", locale: "en" }) }));
vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push: vi.fn() }),
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role } } }) }));
vi.mock("@/components/finance/AccountPicker", () => ({ default: () => null }));

const api = vi.hoisted(() => ({
    lease: vi.fn(), statement: vi.fn(), get: vi.fn(), fiscal: vi.fn(), badDebts: vi.fn(),
}));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        leaseApi: { ...m.leaseApi, get: api.lease },
        settlementApi: { ...m.settlementApi, statement: api.statement, get: api.get },
    };
});
vi.mock("@/lib/api/ledger", async orig => {
    const m = await orig<typeof import("@/lib/api/ledger")>();
    return { ...m, ledgerApi: { ...m.ledgerApi, fiscal: { ...m.ledgerApi.fiscal, get: api.fiscal } } };
});
vi.mock("@/lib/api/badDebts", async orig => {
    const m = await orig<typeof import("@/lib/api/badDebts")>();
    return { ...m, badDebtsApi: { ...m.badDebtsApi, forLease: api.badDebts } };
});

import SettlementPage from "../page";

const LEASE = {
    id: "lease-1", unitId: "u1", renterId: "r1", unitIdentifier: "204", renterName: "Sample Renter One",
    startDate: "2026-01-01", endDate: "2026-12-31", status: "TERMINATED", propertyId: "p1",
    rentAmount: 120000, depositAmount: 10000, terminatedOn: "2026-06-30", lines: [],
} as unknown as LeaseDetail;

function finalStored(over: Partial<SettlementResponse> = {}): SettlementResponse {
    return {
        id: "s1", leaseId: "lease-1", depositAmount: 10000,
        totalDeductions: 0, totalAdditions: 0, refundAmount: 0,
        notes: null, status: "FINALIZED", settledBy: null, settledByName: "Aisha",
        settledAt: "2026-07-05T09:00:00Z", createdAt: "2026-07-01T00:00:00Z", settlementDate: "2026-07-05",
        earnedRent: 70000, receivedTotal: 60000, receivableBalance: 10000,
        depositsHeld: 0, penaltiesOutstanding: 0, balanceDue: 10000, refundBankAccountId: null,
        journalId: "j9", journalNumber: "STL/2026/0004", collectionChequeId: null,
        deductions: [],
        ...over,
    } as SettlementResponse;
}

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <SettlementPage />
        </NextIntlClientProvider>,
    );
}

/** The client's 31 Dec case, as finalised (TerminationSettlementFiguresIT pins the server side). */
const FROZEN: TerminationFigures = {
    terminationDate: "2026-12-31", termDays: 365, daysOccupied: 31,
    contractRent: 60000, earnedToTermination: 5095.89, advanceReversed: 54904.11,
    feesReversed: 0, vatCharged: 0, vatReversed: 0,
    pdcsReturned: 45000, pdcsReturnedCount: 3, charges: 4500, collected: 19500, stillHeld: 0,
    adjustments: 0, tenantAccount: -9904.11, depositHeld: 3000,
};

/** What the live statement says after the STL zeroed the account and the deposit. */
const LIVE_AFTER_STL: TerminationFigures = { ...FROZEN, adjustments: 9904.11, tenantAccount: 0, depositHeld: 0 };

function statementWith(figures: TerminationFigures | null): SettlementStatement {
    return {
        asOf: "2027-01-05", earnedRent: 5095.89, receivedTotal: 19500, receivableBalance: 0,
        depositsHeld: 0, penaltiesOutstanding: 0, deductions: [], additions: [],
        totalDeductions: 0, totalAdditions: 0, netRefund: 0, unrecognisedEntries: 0,
        terminationFigures: figures,
    } as SettlementStatement;
}

beforeEach(() => {
    role = "ACCOUNTANT";
    api.lease.mockResolvedValue(LEASE);
    api.fiscal.mockResolvedValue({ fiscalYearStartMonth: 1, booksStartDate: null, booksLockedThrough: null });
    api.badDebts.mockResolvedValue([]);
    api.statement.mockResolvedValue(statementWith(LIVE_AFTER_STL));
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("Termination figures on the settlement page (review #550)", () => {
    it("a FINALIZED settlement shows the figures it was finalised with, not the live ones", async () => {
        api.get.mockResolvedValue(finalStored({ terminationFigures: FROZEN }));
        renderPage();
        const account = await screen.findByTestId("tf-tenant-account");
        expect(account).toHaveTextContent("9,904.11");
        expect(account.parentElement!).toHaveTextContent(en.Settlement.figuresRefundable);
        expect(screen.getByTestId("tf-charges")).toHaveTextContent("+ 4,500.00");
        expect(screen.getByTestId("tf-deposit")).toHaveTextContent("3,000.00");
        expect(screen.getByTestId("tf-net")).toHaveTextContent("12,904.11");
        expect(screen.queryByTestId("tf-adjustments")).toBeNull();
    });

    it("a settlement finalised before the figures were stored shows no card", async () => {
        api.get.mockResolvedValue(finalStored({ terminationFigures: null }));
        renderPage();
        await screen.findByTestId("settlement-deposits-held");
        await waitFor(() => expect(api.statement).toHaveBeenCalled());
        expect(screen.queryByTestId("settlement-termination-figures")).toBeNull();
    });

    it("a draft shows the live statement's figures", async () => {
        api.get.mockResolvedValue(finalStored({ status: "DRAFT", terminationFigures: null }));
        api.statement.mockResolvedValue(statementWith(FROZEN));
        renderPage();
        expect(await screen.findByTestId("tf-tenant-account")).toHaveTextContent("9,904.11");
    });
});
