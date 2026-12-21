import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.current } } }) }));
vi.mock("next/link", () => ({
    default: ({ href, children }: { href: string; children: React.ReactNode }) => <a href={href}>{children}</a>,
}));
vi.mock("@/lib/api/leasing", () => ({ leaseApi: { paged: vi.fn(), get: vi.fn() } }));
vi.mock("@/lib/api/ledger", () => ({ ledgerApi: { journals: { get: vi.fn(async () => ({ entryNumber: "DRN-26/7" })) } } }));
vi.mock("@/components/penalties/JournalVoucherDialog", () => ({
    default: (p: { leaseId: string; propertyId: string | null; vatLease: boolean; onPosted: (p: { journalId: string }) => void }) => (
        <div data-testid="jv-dialog" data-lease={p.leaseId} data-property={p.propertyId ?? ""} data-vat={String(p.vatLease)}>
            <button type="button" onClick={() => p.onPosted({ journalId: "j1" })}>post</button>
        </div>
    ),
}));
import DebitNotePage from "../debit-note/page";
import { leaseApi } from "@/lib/api/leasing";

const role = vi.hoisted(() => ({ current: "ACCOUNTANT" }));
afterEach(() => { cleanup(); role.current = "ACCOUNTANT"; vi.mocked(leaseApi.paged).mockReset(); vi.mocked(leaseApi.get).mockReset(); });

const lease = (id: string, status: string) => ({
    id, status, displayContractNumber: `C-${id}`, unitIdentifier: `U-${id}`, renterName: `Tenant ${id}`,
    propertyName: "Sample Tower", propertyId: "p1", rentVatApplicable: false, lines: [],
});

describe("Debit note page", () => {
    it("offers only contracts that take charges and opens the contract's journal voucher dialog", async () => {
        vi.mocked(leaseApi.paged).mockResolvedValue({ content: [lease("a", "ACTIVE"), lease("b", "DRAFT")] } as never);
        render(<DebitNotePage />);
        fireEvent.change(screen.getByTestId("debit-note-search"), { target: { value: "Tenant" } });
        await waitFor(() => expect(screen.getByTestId("debit-note-pick-a")).toBeInTheDocument());
        expect(screen.queryByTestId("debit-note-pick-b")).toBeNull();
        expect(screen.getByTestId("debit-note-skipped")).toBeInTheDocument();
        expect(leaseApi.paged).toHaveBeenCalledWith({ search: "Tenant", size: 20 });

        // The search page carries no lines; the contract is read in full, and its VAT RENT line makes it a VAT lease.
        vi.mocked(leaseApi.get).mockResolvedValue({ ...lease("a", "ACTIVE"),
            lines: [{ vatApplicable: true, behaviour: "RENT" }] } as never);
        fireEvent.click(screen.getByTestId("debit-note-pick-a"));
        const dialog = await screen.findByTestId("jv-dialog");
        expect(leaseApi.get).toHaveBeenCalledWith("a");
        expect(dialog).toHaveAttribute("data-lease", "a");
        expect(dialog).toHaveAttribute("data-property", "p1");
        expect(dialog).toHaveAttribute("data-vat", "true");
        fireEvent.click(screen.getByText("post"));
        expect(screen.queryByTestId("jv-dialog")).toBeNull();
        expect(screen.getByTestId("debit-note-posted")).toHaveTextContent("C-a");
        await waitFor(() => expect(screen.getByTestId("debit-note-posted")).toHaveTextContent("DRN-26/7"));
    });

    it("refuses a role that cannot post vouchers", () => {
        role.current = "PROPERTY_MANAGER";
        render(<DebitNotePage />);
        expect(screen.queryByTestId("debit-note-search")).toBeNull();
    });

    it("is not a VAT lease for VAT on a fee only, and says so when the contract cannot be read", async () => {
        vi.mocked(leaseApi.paged).mockResolvedValue({ content: [lease("a", "ACTIVE")] } as never);
        vi.mocked(leaseApi.get).mockResolvedValueOnce({ ...lease("a", "ACTIVE"),
            lines: [{ vatApplicable: true, behaviour: "FEE" }, { vatApplicable: false, behaviour: "RENT" }] } as never);
        render(<DebitNotePage />);
        fireEvent.change(screen.getByTestId("debit-note-search"), { target: { value: "Tenant" } });
        fireEvent.click(await screen.findByTestId("debit-note-pick-a"));
        expect(await screen.findByTestId("jv-dialog")).toHaveAttribute("data-vat", "false");
        fireEvent.click(screen.getByText("post"));

        vi.mocked(leaseApi.get).mockRejectedValueOnce(new Error("boom"));
        fireEvent.click(screen.getByTestId("debit-note-pick-a"));
        expect(await screen.findByTestId("debit-note-open-failed")).toBeInTheDocument();
        expect(screen.queryByTestId("jv-dialog")).toBeNull();
    });
});
