import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import type { Cheque, LeaseDetail } from "@/lib/api/leasing";

/**
 * Review #536 r1 M2: while a contract waits for accounts (client answer #2) its money is locked
 * on the server (CONTRACT_WITH_ACCOUNTS), so the page offers none of the editors that would
 * only be refused: the metadata editor, the rent-free periods, the editable cheque grid, Save
 * cheques and the cheque scan. Returned to leasing, they are back.
 */

vi.mock("next/navigation", () => ({
    useParams: () => ({ id: "lease-1" }),
    useSearchParams: () => new URLSearchParams(),
}));
vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push: vi.fn() }),
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: "TENANT_ADMIN" } } }) }));
vi.mock("@/components/finance/AccountPicker", () => ({ default: () => <div data-testid="account-picker" /> }));
vi.mock("@/components/leases/LeaseInteractionsPanel", () => ({ default: () => null }));

const DRAFT: LeaseDetail = {
    id: "lease-1", unitId: "u1", renterId: "r1", unitIdentifier: "A-101", renterName: "Sample Renter One",
    startDate: "2026-01-01", endDate: "2026-12-31", status: "DRAFT",
    rentAmount: null, depositAmount: null, ejariNumber: null, paymentTerms: 4,
    installmentDistribution: "LAST_LARGER", paymentMethod: "CHEQUE", depositPaymentMethod: "CHEQUE",
    paymentReferenceNumber: null, propertyId: "p1", propertyName: "Sample Heights", propertyCode: "SMH",
    hasContract: false, contractNumber: null, displayContractNumber: "TCO-26/15",
    agreementDate: null, rentVatApplicable: true, contractDate: "2026-01-01", totalDays: 365,
    gracePeriodDays: 5, firstDueDate: "2026-01-01", renterAcceptedAt: null,
    renewedFromLeaseId: null, chainId: "chain-1", receivableAccountId: null, incomeAccountId: null,
    postingJournalId: null, postedAt: null, contractValue: 60000,
    terminatedOn: null, terminationJournalId: null, terminationNotes: null,
    lines: [{
        id: "ln1", seqNo: 1, chargeTypeId: "ct-rent", chargeTypeCode: "RENT", chargeTypeName: "Rent",
        behaviour: "RENT", creditAccountId: "acc-1", creditAccountCode: "210100", creditAccountName: "Advance Rent",
        grossAmount: 60000, discountAmount: 0, netAmount: 60000, narration: null,
        vatApplicable: true, periodStart: null, periodEnd: null,
    }],
};

function draftCheque(over: Partial<Cheque>): Cheque {
    return {
        id: "c1", leaseId: "lease-1", propertyId: "p1", unitId: "u1", renterId: "r1",
        propertyName: "Sample Heights", unitIdentifier: "A-101", renterName: "Sample Renter One",
        seqNo: 1, postingDate: "2026-01-01", chequeNumber: "000101", chequeDate: "2026-01-01",
        payeeBank: "ENBD", payerName: null, debitAccountId: "acc-1", debitAccountName: "Bank",
        amount: 63000, narration: null, mode: "PDC", status: "DRAFT",
        failureReason: null, replacesId: null, replacedById: null, imageUrl: null,
        depositedAt: null, clearedAt: null, bouncedAt: null, returnedAt: null,
        pdrJournalId: null, crtJournalId: null, cbrJournalId: null, penaltyAssessmentId: null,
        due: false, overdue: false, daysOverdue: 0, ledgerSettled: false,
        ...over,
    };
}

const api = vi.hoisted(() => ({ get: vi.fn(), cheques: vi.fn(), saveCheques: vi.fn(), review: vi.fn() }));

vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: { ...m.chargeTypeApi, list: vi.fn(async () => []) },
        penaltyApi: { ...m.penaltyApi, list: vi.fn(async () => ({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 25 })) },
        leaseApi: { ...m.leaseApi, get: api.get, cheques: api.cheques, saveCheques: api.saveCheques },
    };
});
vi.mock("@/lib/api/accountsReview", async orig => {
    const m = await orig<typeof import("@/lib/api/accountsReview")>();
    return { ...m, accountsReviewApi: { ...m.accountsReviewApi, get: api.review } };
});

import LeaseDetailPage from "../page";

function review(waiting: boolean) {
    return {
        leaseId: "lease-1", status: "DRAFT", approvalRequired: true, waitingForAccounts: waiting,
        submittedAt: waiting ? "2026-12-11T10:00:00Z" : null, submittedByName: "Sample Leasing",
        returnedAt: waiting ? null : "2026-12-11T11:00:00Z", returnedByName: waiting ? null : "Sample Accounts",
        returnReason: waiting ? null : "Cheque 2 is dated a Friday", returnedByTenant: false,
        approvedAt: null, approvedByName: null, version: 3,
    };
}

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseDetailPage />
        </NextIntlClientProvider>,
    );
}

beforeEach(() => {
    api.cheques.mockImplementation(async () => [draftCheque({})]);
    global.fetch = vi.fn(async () => ({ ok: true, status: 200, json: async () => [] })) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("a contract waiting for accounts offers no editors", () => {
    it("hides the metadata editor, Save cheques and the scan while accounts hold it", async () => {
        api.get.mockImplementation(async () => ({ ...DRAFT, version: 3, waitingForAccounts: true }));
        api.review.mockImplementation(async () => review(true));
        renderPage();
        expect(await screen.findByTestId("lease-waiting-for-accounts")).toBeInTheDocument();
        expect(document.getElementById("lease-metadata-editor")).toBeNull();
        fireEvent.click(await screen.findByTestId("lease-tab-payments"));
        await waitFor(() => expect(api.cheques).toHaveBeenCalled());
        await screen.findByText("000101");
        expect(screen.queryByTestId("lease-save-cheques")).not.toBeInTheDocument();
        expect(screen.queryByTestId("lease-scan-cheques")).not.toBeInTheDocument();
    });

    it("offers them again once accounts return it to leasing", async () => {
        api.get.mockImplementation(async () => ({ ...DRAFT, version: 3, waitingForAccounts: false }));
        api.review.mockImplementation(async () => review(false));
        renderPage();
        expect(await screen.findByTestId("accounts-review-returned")).toBeInTheDocument();
        await waitFor(() => expect(document.getElementById("lease-metadata-editor")).not.toBeNull());
        fireEvent.click(await screen.findByTestId("lease-tab-payments"));
        await waitFor(() => expect(screen.getByTestId("lease-save-cheques")).toBeEnabled());
    });
});
