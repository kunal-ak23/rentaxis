import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../../messages/en.json";
import type { Cheque, LeaseDetail, PostLeaseDryRunResponse } from "@/lib/api/leasing";

/**
 * Posting is the act that turns a contract into journals, so the button is
 * gated twice over: by the role, and by the server's own dry run.
 *
 * A PROPERTY_MANAGER may run a building and work the cheque register but may
 * not post — LeaseController's `POST /{id}/post` is
 * hasAnyRole('SUPER_ADMIN','TENANT_ADMIN','ACCOUNTANT') — so they must not see
 * the button at all. They see instead what the state actually is: saved as a
 * draft, waiting on an accountant.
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

// Owner, 7 Dec 2026: a hand-drafted contract posts from PENDING_SIGNATURE (its contract
// generated); the DRAFT case is the "Generate contract first" describe below.
const DRAFT: LeaseDetail = {
    id: "lease-1", version: 6, unitId: "u1", renterId: "r1", unitIdentifier: "A-101", renterName: "Sample Renter One",
    startDate: "2026-01-01", endDate: "2026-12-31", status: "PENDING_SIGNATURE",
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

const CHEQUES: Cheque[] = [];


// `vi.mock`'s factory is hoisted above every const in this file, so the spies
// it closes over have to be hoisted with it.
const api = vi.hoisted(() => ({
    dryRun: null as unknown as PostLeaseDryRunResponse,
    dryRunPost: vi.fn(),
    post: vi.fn(),
    get: vi.fn(),
    cheques: vi.fn(),
}));

vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        chargeTypeApi: { ...m.chargeTypeApi, list: vi.fn(async () => []) },
        penaltyApi: { ...m.penaltyApi, list: vi.fn(async () => ({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 25 })) },
        leaseApi: {
            ...m.leaseApi,
            get: api.get,
            cheques: api.cheques,
            dryRunPost: api.dryRunPost,
            post: api.post,
        },
    };
});

import LeaseDetailPage from "../page";

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseDetailPage />
        </NextIntlClientProvider>,
    );
}

function setDryRun(next: PostLeaseDryRunResponse) {
    api.dryRun = next;
}

beforeEach(() => {
    role = "ACCOUNTANT";
    setDryRun({
        ok: true, errors: [], contractValue: 60000, contractValueInclVat: 63000,
        chequeTotal: 63000, depositCarriedForward: 0, journals: { tco: 1, tcoLines: 2, pdr: 4 },
    });
    api.get.mockImplementation(async () => DRAFT);
    api.cheques.mockImplementation(async () => CHEQUES);
    api.dryRunPost.mockImplementation(async () => api.dryRun);
    api.post.mockImplementation(async () => ({
        lease: { ...DRAFT, status: "ACTIVE" as const }, tcoJournalId: "j1",
        tcoEntryNumber: "TCO-26/15", cheques: [],
    }));
    push.mockClear();
    global.fetch = vi.fn(async () => ({ ok: true, status: 200, json: async () => [] })) as unknown as typeof fetch;
});

afterEach(cleanup);

describe("Post gate on a contract awaiting signature", () => {
    it("shows Post to an ACCOUNTANT", async () => {
        renderPage();
        expect(await screen.findByTestId("lease-post")).toBeInTheDocument();
        expect(screen.queryByTestId("lease-needs-accountant")).not.toBeInTheDocument();
    });

    it("hides Post from a PROPERTY_MANAGER and says who has to do it", async () => {
        role = "PROPERTY_MANAGER";
        renderPage();
        expect(await screen.findByTestId("lease-needs-accountant")).toHaveTextContent(
            "Saved as a draft — an accountant must post it.",
        );
        expect(screen.queryByTestId("lease-post")).not.toBeInTheDocument();
    });

    it("keeps the dialog's Post disabled until the server's dry run comes back clean", async () => {
        const failing: PostLeaseDryRunResponse = {
            ok: false,
            errors: [
                "Line 2 (ADMIN_FEE): credit account 400100 is inactive.",
                "Cheques total 27,400.00 but contract value is 63,000.00.",
                "Cannot post on 2026-01-01: books are locked through 2026-03-31.",
            ],
            contractValue: 60000, contractValueInclVat: 63000, chequeTotal: 27400,
            depositCarriedForward: 0, journals: { tco: 1, tcoLines: 2, pdr: 2 },
        };
        setDryRun(failing);
        renderPage();
        fireEvent.click(await screen.findByTestId("lease-post"));

        await waitFor(() => expect(screen.getByTestId("post-dry-run-errors")).toBeInTheDocument());
        expect(screen.getByTestId("post-lease-confirm")).toBeDisabled();

        // Every error, not just the first — otherwise one round of corrections
        // becomes three.
        const shown = screen.getAllByRole("listitem").map(li => li.textContent);
        for (const e of failing.errors) expect(shown).toContain(e);

        fireEvent.click(screen.getByTestId("post-lease-confirm"));
        expect(api.post).not.toHaveBeenCalled();
    });

    it("enables Post and calls the endpoint once the dry run says ok", async () => {
        renderPage();
        fireEvent.click(await screen.findByTestId("lease-post"));

        await waitFor(() => expect(screen.getByTestId("post-dry-run-ok")).toBeInTheDocument());
        expect(screen.getByTestId("post-journals")).toHaveTextContent("One contract entry with 2 lines, and 4 post-dated cheque entries");
        expect(screen.getByTestId("post-cheque-total")).toHaveTextContent("63,000.00");

        const confirm = screen.getByTestId("post-lease-confirm");
        expect(confirm).toBeEnabled();
        fireEvent.click(confirm);
        // Break-it R2 F2: with the version the dialog priced.
        await waitFor(() => expect(api.post).toHaveBeenCalledWith("lease-1", 6));
        await waitFor(() => expect(screen.getByTestId("lease-banner")).toHaveTextContent("Posted as TCO-26/15"));
    });

    it("shows the post's own notices alongside the banner", async () => {
        api.post.mockImplementation(async () => ({
            lease: { ...DRAFT, status: "ACTIVE" as const }, tcoJournalId: "j1", tcoEntryNumber: "TCO-26/15",
            cheques: [], notices: ["A fee on this lease is also charged on its predecessor; both stay on the books."],
        }));
        renderPage();
        fireEvent.click(await screen.findByTestId("lease-post"));
        await waitFor(() => expect(screen.getByTestId("post-dry-run-ok")).toBeInTheDocument());
        fireEvent.click(screen.getByTestId("post-lease-confirm"));
        await waitFor(() => expect(screen.getByTestId("lease-notices")).toHaveTextContent("also charged on its predecessor"));
    });
});

/** Owner, 7 Dec 2026: Draft → Generate contract → Pending Signature → Post → Active. */
describe("a hand-drafted DRAFT: Generate contract first", () => {
    const HAND_DRAFT: LeaseDetail = { ...DRAFT, status: "DRAFT", displayContractNumber: null };

    it("offers no Post on a hand-drafted draft, to an accountant or an admin", async () => {
        api.get.mockImplementation(async () => HAND_DRAFT);
        renderPage();
        await screen.findByTestId("lease-actions");
        expect(screen.queryByTestId("lease-post")).not.toBeInTheDocument();
        expect(screen.queryByTestId("lease-generate-contract")).not.toBeInTheDocument();
        cleanup();
        role = "TENANT_ADMIN";
        renderPage();
        expect(await screen.findByTestId("lease-generate-contract")).toHaveTextContent(en.MasterData.generateContract);
        expect(screen.queryByTestId("lease-post")).not.toBeInTheDocument();
    });

    it("sends Generate contract to the Cheques tab, with the reason, while there is no cheque grid", async () => {
        role = "TENANT_ADMIN";
        api.get.mockImplementation(async () => HAND_DRAFT);
        renderPage();
        fireEvent.click(await screen.findByTestId("lease-generate-contract"));
        expect(await screen.findByText(en.Common.errors.lease.contractNeedsGrid)).toBeInTheDocument();
        expect(window.location.search).toContain("tab=payments");
        // No preview was asked for: nothing would be generated without a grid.
        expect(global.fetch).not.toHaveBeenCalledWith(expect.stringContaining("generate-contract"), expect.anything());
    });

    it("still offers Post on a renewal draft (posted from DRAFT by the server)", async () => {
        api.get.mockImplementation(async () => ({ ...HAND_DRAFT, renewedFromLeaseId: "lease-0" }));
        renderPage();
        expect(await screen.findByTestId("lease-post")).toBeInTheDocument();
    });
});
