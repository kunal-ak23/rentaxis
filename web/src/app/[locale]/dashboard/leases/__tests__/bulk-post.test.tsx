import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";
import type { LeaseDetail } from "@/lib/api/leasing";

/**
 * Posting a batch of drafts from the list.
 *
 * Three at a time (scale #23), every row's outcome reported in the order
 * selected; a post that loses a lock race is retried once, and one refusal
 * must not stop the rest from being attempted.
 * "3 of 7 posted" with no word on which three is not an answer an accountant
 * can act on.
 */

const push = vi.fn();
let role = "ACCOUNTANT";

vi.mock("@/i18n/routing", () => ({
    Link: ({ href, children, ...rest }: { href: string; children: React.ReactNode }) => (
        <a href={href} {...rest}>{children}</a>
    ),
    useRouter: () => ({ push }),
}));
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role } } }) }));
vi.mock("../LeaseWizard", () => ({ default: () => null }));
vi.mock("@/components/ui/Pagination", () => ({ Pagination: () => null }));

const api = vi.hoisted(() => ({ paged: vi.fn(), post: vi.fn(), statsByLeases: vi.fn() }));

vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return {
        ...m,
        leaseApi: { ...m.leaseApi, paged: api.paged, post: api.post },
        chequeApi: { ...m.chequeApi, statsByLeases: api.statsByLeases },
    };
});

import LeasesPage from "../page";

function lease(over: Partial<LeaseDetail> & { id: string }): LeaseDetail {
    return {
        unitId: "u1", renterId: "r1", unitIdentifier: "A-101", renterName: "Sample Renter One",
        startDate: "2026-01-01", endDate: "2026-12-31", status: "DRAFT",
        rentAmount: null, depositAmount: null, ejariNumber: null, paymentTerms: 4,
        installmentDistribution: "LAST_LARGER", paymentMethod: "CHEQUE", depositPaymentMethod: "CHEQUE",
        paymentReferenceNumber: null, propertyId: "p1", propertyName: "Sample Heights", propertyCode: "SMH",
        hasContract: false, contractNumber: null, displayContractNumber: null,
        agreementDate: null, rentVatApplicable: true, contractDate: "2026-01-01", totalDays: 365,
        gracePeriodDays: 0, firstDueDate: null, renterAcceptedAt: null,
        renewedFromLeaseId: null, chainId: "chain-aaaaaaaa", receivableAccountId: null,
        incomeAccountId: null, postingJournalId: null, postedAt: null, contractValue: 60000,
    terminatedOn: null, terminationJournalId: null, terminationNotes: null,
        lines: [],
        ...over,
    };
}

// Owner, 7 Dec 2026: what posts is a renewal draft (the season's bulk post) or a contract
// whose contract has been generated (PENDING_SIGNATURE); a hand-drafted DRAFT (l5) does not.
const ROWS = [
    lease({ id: "l1", unitIdentifier: "A-101", renewedFromLeaseId: "l0" }),
    lease({ id: "l2", unitIdentifier: "A-102", status: "PENDING_SIGNATURE", hasContract: true }),
    lease({ id: "l3", unitIdentifier: "A-103", status: "ACTIVE" }),
    lease({ id: "l4", unitIdentifier: "A-104", status: "RENEWED", renewedFromLeaseId: "l0" }),
    lease({ id: "l5", unitIdentifier: "A-105" }),
];

function renderPage() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeasesPage />
        </NextIntlClientProvider>,
    );
}

beforeEach(() => {
    // The list keeps its filters in the URL, and jsdom keeps the URL between tests.
    window.history.replaceState(null, "", "/");
    role = "ACCOUNTANT";
    // A real server, filtering by `status` when the list sends it — so a test
    // that flips the filter and finds one row proves the param made the round
    // trip, not that a client-side `.filter()` ran on the page it already had.
    api.paged.mockImplementation(async (q: { status?: string } = {}) => {
        const content = q.status ? ROWS.filter(l => l.status === q.status) : ROWS;
        return { content, totalElements: content.length, totalPages: 1, number: 0, size: 25 };
    });
    api.statsByLeases.mockImplementation(async () => []);
    api.post.mockReset();
    push.mockClear();
    global.fetch = vi.fn(async () => ({ ok: true, status: 200, json: async () => [] })) as unknown as typeof fetch;
});

afterEach(cleanup);

describe("Leases list — renter acceptance (#79)", () => {
    it("badges a PENDING_SIGNATURE lease the renter has accepted, and no other", async () => {
        const rows = [
            lease({ id: "p1", unitIdentifier: "A-201", status: "PENDING_SIGNATURE", renterAcceptedAt: "2026-09-20T08:00:00Z" }),
            lease({ id: "p2", unitIdentifier: "A-202", status: "PENDING_SIGNATURE", renterAcceptedAt: null }),
        ];
        api.paged.mockImplementation(async () => ({ content: rows, totalElements: 2, totalPages: 1, number: 0, size: 25 }));
        renderPage();
        const row = await screen.findByTestId("lease-row-p1");
        expect(row).toHaveTextContent("Accepted by tenant 20/09/2026");
        expect(screen.getByTestId("lease-row-p2")).not.toHaveTextContent("Accepted by tenant");
    });
});

describe("Leases list — bulk post", () => {
    it("posts several drafts at once, never more than three, and lists outcomes in the order selected", async () => {
        const many = Array.from({ length: 7 }, (_, i) => lease({ id: `d${i}`, unitIdentifier: `B-${i}`, status: "PENDING_SIGNATURE" }));
        api.paged.mockImplementation(async () => ({ content: many, totalElements: 7, totalPages: 1, number: 0, size: 25 }));
        let inFlight = 0, peak = 0;
        api.post.mockImplementation(async (id: string) => {
            inFlight++; peak = Math.max(peak, inFlight);
            // Later rows answer first, so completion order differs from selection order.
            await new Promise(r => setTimeout(r, 30 - Number(id.slice(1)) * 3));
            inFlight--;
            return { lease: many[0], tcoJournalId: "j", tcoEntryNumber: `TCO-${id}`, cheques: [] };
        });
        renderPage();
        for (let i = 0; i < 7; i++) fireEvent.click(await screen.findByTestId(`bulk-post-select-d${i}`));
        fireEvent.click(screen.getByTestId("bulk-post"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument());
        expect(peak).toBe(3);
        expect(api.post).toHaveBeenCalledTimes(7);
        const order = [...screen.getByTestId("bulk-post-results").querySelectorAll("[data-testid^='bulk-post-result-']")].map(e => e.getAttribute("data-testid"));
        expect(order).toEqual(many.map(l => `bulk-post-result-${l.id}`));
    });

    it("retries a contended post once, then lists it as failed and carries on; Retry failed sends only the failures again", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        const calls: string[] = [];
        let secondRun = false;
        api.post.mockImplementation(async (id: string) => {
            calls.push(id);
            if (id === "l2" && !secondRun) throw new ApiError(500, "Internal error", '{"message":"could not obtain lock on row"}');
            return { lease: ROWS[0], tcoJournalId: "j", tcoEntryNumber: `TCO-${id}`, cheques: [] };
        });
        renderPage();
        fireEvent.click(await screen.findByTestId("bulk-post-select-l1"));
        fireEvent.click(screen.getByTestId("bulk-post-select-l2"));
        fireEvent.click(screen.getByTestId("bulk-post"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument(), { timeout: 5000 });
        // l2: first try + one retry, then failed with its message; l1 posted.
        expect(calls.filter(c => c === "l2")).toHaveLength(2);
        expect(screen.getByTestId("bulk-post-result-l1")).toHaveAttribute("data-ok", "true");
        expect(screen.getByTestId("bulk-post-result-l2")).toHaveAttribute("data-ok", "false");
        expect(screen.getByTestId("bulk-post-result-l2")).toHaveTextContent("Internal error");

        secondRun = true;
        calls.length = 0;
        fireEvent.click(screen.getByTestId("bulk-post-retry-failed"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-result-l2")).toHaveAttribute("data-ok", "true"), { timeout: 5000 });
        expect(calls).toEqual(["l2"]);
        expect(screen.getByTestId("bulk-post-result-l1")).toHaveAttribute("data-ok", "true");
        expect(screen.queryByTestId("bulk-post-retry-failed")).toBeNull();
    });

    it("break-it R2 F2: sends each draft's version from its list row; a lease.changed 409 is reported, never retried", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        const rows = [lease({ id: "v1", unitIdentifier: "C-1", version: 4, status: "PENDING_SIGNATURE" }), lease({ id: "v2", unitIdentifier: "C-2", version: 9, status: "PENDING_SIGNATURE" })];
        api.paged.mockImplementation(async () => ({ content: rows, totalElements: 2, totalPages: 1, number: 0, size: 25 }));
        api.post.mockImplementation(async (id: string) => {
            if (id === "v2") {
                throw new ApiError(409, "This contract changed since you opened it — review it again",
                    '{"error":true,"status":409,"code":"lease.changed","message":"This contract changed since you opened it — review it again"}');
            }
            return { lease: rows[0], tcoJournalId: "j", tcoEntryNumber: `TCO-${id}`, cheques: [] };
        });
        renderPage();
        fireEvent.click(await screen.findByTestId("bulk-post-select-v1"));
        fireEvent.click(screen.getByTestId("bulk-post-select-v2"));
        fireEvent.click(screen.getByTestId("bulk-post"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument());
        expect(api.post).toHaveBeenCalledWith("v1", 4);
        expect(api.post).toHaveBeenCalledWith("v2", 9);
        expect(api.post).toHaveBeenCalledTimes(2);
        expect(screen.getByTestId("bulk-post-result-v2")).toHaveTextContent("This contract changed since you opened it — review it again.");
        expect(screen.getByTestId("bulk-post-result-v2")).toHaveAttribute("data-changed", "true");
        // Nothing a retry could fix: no Retry failed.
        expect(screen.queryByTestId("bulk-post-retry-failed")).toBeNull();
    });

    it("review A M5: Retry failed leaves lease.changed rows alone and keeps the version the user selected", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        let reads = 0;
        // The list is re-read after each run; by then both drafts show a newer version.
        api.paged.mockImplementation(async () => {
            reads++;
            const bump = reads > 1 ? 1 : 0;
            const rows = [lease({ id: "v1", unitIdentifier: "C-1", version: 4 + bump, status: "PENDING_SIGNATURE" }),
                lease({ id: "v2", unitIdentifier: "C-2", version: 9 + bump, status: "PENDING_SIGNATURE" })];
            return { content: rows, totalElements: 2, totalPages: 1, number: 0, size: 25 };
        });
        let secondRun = false;
        api.post.mockImplementation(async (id: string) => {
            if (id === "v2") {
                throw new ApiError(409, "This contract changed since you opened it — review it again",
                    '{"error":true,"status":409,"code":"lease.changed","message":"This contract changed since you opened it — review it again"}');
            }
            if (!secondRun) throw new ApiError(500, "Internal error", '{"message":"could not obtain lock on row"}');
            return { lease: ROWS[0], tcoJournalId: "j", tcoEntryNumber: `TCO-${id}`, cheques: [] };
        });
        renderPage();
        fireEvent.click(await screen.findByTestId("bulk-post-select-v1"));
        fireEvent.click(screen.getByTestId("bulk-post-select-v2"));
        fireEvent.click(screen.getByTestId("bulk-post"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument(), { timeout: 5000 });
        expect(screen.getByTestId("bulk-post-result-v1")).toHaveAttribute("data-ok", "false");
        expect(screen.getByTestId("bulk-post-result-v2")).toHaveAttribute("data-changed", "true");

        secondRun = true;
        api.post.mockClear();
        fireEvent.click(screen.getByTestId("bulk-post-retry-failed"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-result-v1")).toHaveAttribute("data-ok", "true"), { timeout: 5000 });
        expect(api.post.mock.calls).toEqual([["v1", 4]]);
        expect(screen.getByTestId("bulk-post-result-v2")).toHaveAttribute("data-changed", "true");
        expect(screen.queryByTestId("bulk-post-retry-failed")).toBeNull();
    });

    it("does not retry a refusal on the merits (400)", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        api.post.mockRejectedValue(new ApiError(400, "credit account 400100 is inactive."));
        renderPage();
        fireEvent.click(await screen.findByTestId("bulk-post-select-l1"));
        fireEvent.click(screen.getByTestId("bulk-post"));
        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument());
        expect(api.post).toHaveBeenCalledTimes(1);
    });

    it("posts each selected draft and lists every outcome", async () => {
        api.post
            .mockResolvedValueOnce({ lease: ROWS[0], tcoJournalId: "j1", tcoEntryNumber: "TCO-26/15", cheques: [] })
            .mockRejectedValueOnce(
                new (await import("@/lib/api/leasing")).ApiError(400, "Line 2 (ADMIN_FEE): credit account 400100 is inactive."),
            );

        renderPage();
        fireEvent.click(await screen.findByTestId("bulk-post-select-l1"));
        fireEvent.click(screen.getByTestId("bulk-post-select-l2"));
        fireEvent.click(screen.getByTestId("bulk-post"));

        await waitFor(() => expect(screen.getByTestId("bulk-post-results")).toBeInTheDocument());
        expect(api.post).toHaveBeenNthCalledWith(1, "l1", undefined);
        expect(api.post).toHaveBeenNthCalledWith(2, "l2", undefined);

        const ok = screen.getByTestId("bulk-post-result-l1");
        expect(ok).toHaveAttribute("data-ok", "true");
        expect(ok).toHaveTextContent("Posted as TCO-26/15");

        const failed = screen.getByTestId("bulk-post-result-l2");
        expect(failed).toHaveAttribute("data-ok", "false");
        expect(failed).toHaveTextContent("credit account 400100 is inactive.");
    });

    it("offers a checkbox only on postable contracts, and none at all without the permission", async () => {
        renderPage();
        await screen.findByTestId("bulk-post-select-l1");
        expect(screen.getByTestId("bulk-post-select-l2")).toBeInTheDocument();
        // ACTIVE and RENEWED rows are not postable, so they carry no checkbox.
        expect(screen.queryByTestId("bulk-post-select-l3")).not.toBeInTheDocument();
        expect(screen.queryByTestId("bulk-post-select-l4")).not.toBeInTheDocument();
        // Owner, 7 Dec 2026: nor does a hand-drafted DRAFT — its contract is generated first.
        expect(screen.queryByTestId("bulk-post-select-l5")).not.toBeInTheDocument();

        cleanup();
        role = "PROPERTY_MANAGER";
        renderPage();
        await screen.findByTestId("lease-row-l1");
        expect(screen.queryByTestId("bulk-post-select-l1")).not.toBeInTheDocument();
        expect(screen.queryByTestId("bulk-post")).not.toBeInTheDocument();
    });

    it("sends the status filter to the server, RENEWED among the choices, and shows the chain", async () => {
        renderPage();
        await screen.findByTestId("lease-row-l1");
        expect(screen.getAllByTestId(/^lease-row-/)).toHaveLength(ROWS.length);

        fireEvent.change(screen.getByTestId("lease-status-filter"), { target: { value: "RENEWED" } });

        // The filter is a fetch, not a re-slice of the page already on screen —
        // GET /leases/paged took the status itself (LeaseController, since b70f770b).
        await waitFor(() => expect(api.paged).toHaveBeenLastCalledWith(expect.objectContaining({ status: "RENEWED" })));
        const rows = await screen.findAllByTestId(/^lease-row-/);
        expect(rows).toHaveLength(1);
        expect(rows[0]).toHaveAttribute("data-testid", "lease-row-l4");
        // QA-20: the chain id moved to the Type cell's tooltip.
        expect(rows[0].querySelector('[data-testid="lease-kind"]')?.getAttribute("title")).toBe("chain-aaaaaaaa");
        expect(rows[0]).toHaveTextContent("Renewed");
    });

    it("clears the filter back to an unfiltered fetch", async () => {
        renderPage();
        await screen.findByTestId("lease-row-l1");

        fireEvent.change(screen.getByTestId("lease-status-filter"), { target: { value: "RENEWED" } });
        await waitFor(() => expect(screen.getAllByTestId(/^lease-row-/)).toHaveLength(1));

        fireEvent.change(screen.getByTestId("lease-status-filter"), { target: { value: "" } });
        await waitFor(() => expect(api.paged).toHaveBeenLastCalledWith(expect.objectContaining({ status: undefined })));
        expect(await screen.findAllByTestId(/^lease-row-/)).toHaveLength(ROWS.length);
    });
});
