import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import type { Cheque, LeaseDetail, LeaseStatus } from "@/lib/api/leasing";

/**
 * PR #509: the General tab's "rent revised" note on a renewal. A full-year renewal
 * keeps the term figures as before; an extension states the change between annual
 * rents (the server's renewalAnnual* fields), never a year's rent against six months'.
 */

const push = vi.fn();
let role = "ACCOUNTANT";

vi.mock("next/navigation", () => ({
    useParams: () => ({ id: "lease-1" }),
    useSearchParams: () => new URLSearchParams(),
}));
vi.mock("@/i18n/routing", () => ({
    useRouter: () => ({ push }),
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role } } }) }));
vi.mock("@/components/finance/AccountPicker", () => ({ default: () => <div data-testid="account-picker" /> }));
vi.mock("@/components/leases/LeaseInteractionsPanel", () => ({ default: () => null }));
vi.mock("@/components/leases/LeaseAssignmentCard", () => ({ default: () => <div data-testid="assignment-card" /> }));
vi.mock("@/components/leases/BadDebtCard", () => ({ default: () => <div data-testid="bad-debt-card" /> }));

const api = vi.hoisted(() => ({
    get: vi.fn(),
    cheques: vi.fn(),
    notice: vi.fn(),
    settlement: vi.fn(),
}));

vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: { ...m.chargeTypeApi, list: vi.fn(async () => []) },
        penaltyApi: {
            ...m.penaltyApi,
            list: vi.fn(async () => ({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 25 })),
        },
        leaseApi: { ...m.leaseApi, get: api.get, cheques: api.cheques },
        terminationApi: { ...m.terminationApi, notice: api.notice },
        settlementApi: { ...m.settlementApi, get: api.settlement },
    };
});

import LeaseDetailPage from "../page";

function lease(status: LeaseStatus): LeaseDetail {
    return {
        id: "lease-1", unitId: "u1", renterId: "r1", unitIdentifier: "A-101", renterName: "Omar Siddiqui",
        startDate: "2026-01-01", endDate: "2026-12-31", status,
        rentAmount: 60000, depositAmount: null, ejariNumber: null, paymentTerms: 4,
        installmentDistribution: "LAST_LARGER", paymentMethod: "CHEQUE", depositPaymentMethod: "CHEQUE",
        paymentReferenceNumber: null, propertyId: "p1", propertyName: "Desert Rose Gardens", propertyCode: "DRG",
        hasContract: false, contractNumber: null, displayContractNumber: "TCO-26/15",
        agreementDate: null, rentVatApplicable: true, contractDate: "2026-01-01", totalDays: 365,
        gracePeriodDays: 5, firstDueDate: "2026-01-01", renterAcceptedAt: null,
        renewedFromLeaseId: null, chainId: "chain-1", receivableAccountId: null, incomeAccountId: null,
        postingJournalId: "j-tco", postedAt: "2026-01-01T00:00:00Z", contractValue: 60000,
        terminatedOn: null, terminationJournalId: null, terminationNotes: null,
        lines: [],
    };
}

const CHEQUES: Cheque[] = [];

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseDetailPage />
        </NextIntlClientProvider>,
    );
}

function onLease(status: LeaseStatus, over: Partial<LeaseDetail> = {}) {
    api.get.mockImplementation(async () => ({ ...lease(status), ...over }));
}

beforeEach(() => {
    role = "ACCOUNTANT";
    onLease("ACTIVE");
    api.cheques.mockImplementation(async () => CHEQUES);
    api.settlement.mockRejectedValue(new Error("no settlement"));
    api.notice.mockImplementation(async () => lease("NOTICE_GIVEN"));
    push.mockClear();
    global.fetch = vi.fn(async () => ({ ok: true, status: 200, json: async () => [] })) as unknown as typeof fetch;
});

afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

const RENT = { behaviour: "RENT", grossAmount: 45000, discountAmount: 0, addendumId: null } as unknown as LeaseDetail["lines"][number];

describe("contract General tab — rent revised", () => {
    it("states an extension's change between annual rents", async () => {
        onLease("ACTIVE", {
            renewedFromLeaseId: "lease-0", startDate: "2027-01-01", endDate: "2027-06-30", lines: [RENT],
            renewalPreviousRent: 85000, renewalChangePercent: -47.059,
            renewalAnnual: true, renewalAnnualFrom: 85000, renewalAnnualTo: 90745.86, renewalAnnualPercent: 6.76,
        });
        renderPage();
        const note = await screen.findByTestId("lease-renewal-revised");
        expect(note).toHaveTextContent("Annual rent revised from 85,000.00 to 90,745.86 (+6.76%)");
        expect(note).toHaveAttribute("data-annual", "true");
        expect(note.textContent).not.toContain("-47");
        expect(screen.getAllByTestId("lease-renewal-revised")).toHaveLength(1);
    });

    it("keeps a full-year renewal's term figures as before", async () => {
        onLease("ACTIVE", {
            renewedFromLeaseId: "lease-0", lines: [{ ...RENT, grossAmount: 63000 }],
            renewalPreviousRent: 60000, renewalChangePercent: 5, renewalAnnual: null,
        });
        renderPage();
        const note = await screen.findByTestId("lease-renewal-revised");
        expect(note).toHaveTextContent("Rent revised from 60,000.00 to 63,000.00 (+5.00%)");
        expect(note.textContent).not.toContain("Annual");
    });
});

/** PR #509 add-on: the "Contract No." headings carry the number, as the header badge does; a draft shows the label. */
describe("contract headings — the contract number", () => {
    it("follows the label on the General card and the Attachments header", async () => {
        onLease("ACTIVE", { displayContractNumber: "TCO-26/15" });
        renderPage();
        expect(await screen.findByRole("heading", { name: "Contract No. TCO-26/15" })).toBeInTheDocument();
        fireEvent.click(screen.getByTestId("lease-tab-documents"));
        expect(await screen.findByTestId("lease-documents-contract-heading")).toHaveTextContent("Contract No.TCO-26/15");
    });

    it("is the label alone on a draft with no number", async () => {
        onLease("DRAFT", { displayContractNumber: null, postingJournalId: null, postedAt: null });
        renderPage();
        expect(await screen.findByRole("heading", { name: "Contract No." })).toBeInTheDocument();
    });
});
