import { cleanup, render, screen } from "@testing-library/react";
import { ApiError } from "@/lib/api/facilities";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../../messages/en.json";
import type { LeaseDetail, SettlementResponse, SettlementStatement } from "@/lib/api/leasing";

/**
 * Vacating SOP (changeset 234): a line an approved move-out case placed on the draft
 * settlement is read-only on the grid (the server refuses an edit too); the case's own
 * lines are changed by reopening the case. A hand-added line next to it stays editable.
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

function statement(depositCarriedTo: SettlementStatement["depositCarriedTo"]): SettlementStatement {
    return {
        asOf: "2026-07-05", earnedRent: 70000, receivedTotal: 60000, receivableBalance: 10000,
        depositsHeld: 0, penaltiesOutstanding: 0, deductions: [], additions: [],
        totalDeductions: 0, totalAdditions: 0, netRefund: -10000, unrecognisedEntries: 0,
        depositCarriedTo,
    } as SettlementStatement;
}

beforeEach(() => {
    role = "ACCOUNTANT";
    api.lease.mockResolvedValue(LEASE);
    api.get.mockRejectedValue(new ApiError(404, "none"));
    api.fiscal.mockResolvedValue({ fiscalYearStartMonth: 1, booksStartDate: null, booksLockedThrough: null });
    api.badDebts.mockResolvedValue([]);
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("Move-out case lines on a draft settlement", () => {
    it("are read-only and say where they came from; other lines stay editable", async () => {
        api.statement.mockResolvedValue(statement(null));
        api.get.mockResolvedValue(finalStored({
            status: "DRAFT", settledAt: null, journalId: null, journalNumber: null,
            deductions: [
                { id: "d1", type: "DEDUCTION", category: "EARLY_TERMINATION_FEE", additionCategory: null,
                    description: "Early termination penalty", amount: 3000, autoCalculated: true,
                    accountId: null, accountName: null, attachments: [], vatAmount: 0, moveOutCaseId: "case-1" },
                { id: "d2", type: "DEDUCTION", category: "CLEANING", additionCategory: null,
                    description: "Cleaning", amount: 200, autoCalculated: false,
                    accountId: null, accountName: null, attachments: [], vatAmount: 0, moveOutCaseId: null },
            ],
        } as unknown as Partial<SettlementResponse>));
        renderPage();
        expect(await screen.findByTestId("settlement-moveout-0")).toHaveTextContent(en.Settlement.fromMoveOutCase);
        expect(screen.queryByTestId("settlement-amount-0")).toBeNull();
        expect(screen.queryByTestId("settlement-remove-0")).toBeNull();
        expect(screen.getByTestId("settlement-amount-1")).toBeInTheDocument();
        expect(screen.getByTestId("settlement-remove-1")).toBeInTheDocument();
    });
});
