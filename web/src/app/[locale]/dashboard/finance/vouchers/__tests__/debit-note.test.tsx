import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
vi.mock("next-intl", async () => (await import("@/test/intlMock")).englishIntl());
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.current } } }) }));
vi.mock("next/link", () => ({
    default: ({ href, children }: { href: string; children: React.ReactNode }) => <a href={href}>{children}</a>,
}));
vi.mock("@/lib/api/leasing", () => ({ leaseApi: { paged: vi.fn() } }));
vi.mock("@/components/penalties/JournalVoucherDialog", () => ({
    default: (p: { leaseId: string; propertyId: string | null; vatLease: boolean; onPosted: () => void }) => (
        <div data-testid="jv-dialog" data-lease={p.leaseId} data-property={p.propertyId ?? ""} data-vat={String(p.vatLease)}>
            <button type="button" onClick={p.onPosted}>post</button>
        </div>
    ),
}));
import DebitNotePage from "../debit-note/page";
import { leaseApi } from "@/lib/api/leasing";

const role = vi.hoisted(() => ({ current: "ACCOUNTANT" }));
afterEach(() => { cleanup(); role.current = "ACCOUNTANT"; vi.mocked(leaseApi.paged).mockReset(); });

const lease = (id: string, status: string) => ({
    id, status, displayContractNumber: `C-${id}`, unitIdentifier: `U-${id}`, renterName: `Tenant ${id}`,
    propertyName: "Sample Tower", propertyId: "p1", rentVatApplicable: id === "a",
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

        fireEvent.click(screen.getByTestId("debit-note-pick-a"));
        const dialog = screen.getByTestId("jv-dialog");
        expect(dialog).toHaveAttribute("data-lease", "a");
        expect(dialog).toHaveAttribute("data-property", "p1");
        expect(dialog).toHaveAttribute("data-vat", "true");
        fireEvent.click(screen.getByText("post"));
        expect(screen.queryByTestId("jv-dialog")).toBeNull();
        expect(screen.getByTestId("debit-note-posted")).toHaveTextContent("C-a");
    });

    it("refuses a role that cannot post vouchers", () => {
        role.current = "PROPERTY_MANAGER";
        render(<DebitNotePage />);
        expect(screen.queryByTestId("debit-note-search")).toBeNull();
    });
});
