import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../../../../../messages/en.json";

const role = vi.hoisted(() => ({ value: "ACCOUNTANT" }));
const paged = vi.hoisted(() => vi.fn());
vi.mock("next-auth/react", () => ({ useSession: () => ({ data: { user: { role: role.value } } }) }));
vi.mock("@/i18n/routing", () => ({ Link: ({ href, children }: { href: string; children: React.ReactNode }) => <a href={href}>{children}</a> }));
vi.mock("@/components/finance/CreditNoteDialog", () => ({
    default: ({ leaseId, vatLease, onPosted }: { leaseId: string; vatLease: boolean; onPosted: (cn: unknown) => void }) => (
        <button type="button" data-testid="dialog" data-lease={leaseId} data-vat={String(vatLease)}
                onClick={() => onPosted({ journalId: "j1", entryNumber: "SCN-26/4" })}>dialog</button>
    ),
}));
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, leaseApi: { ...m.leaseApi, paged } };
});

import TenantCreditNotePage from "../page";

const lease = (id: string, status: string, postedAt: string | null, extra: object = {}) => ({
    id, status, postedAt, displayContractNumber: `C-${id}`, unitIdentifier: "A-101", renterName: "Sample Tenant",
    propertyId: "p1", propertyName: "Sample Tower", rentVatApplicable: false, lines: [], ...extra });

afterEach(() => { cleanup(); vi.clearAllMocks(); role.value = "ACCOUNTANT"; });

describe("Tenant credit note page", () => {
    it("lists only posted, creditable contracts, says how many it left out, and opens the dialog", async () => {
        paged.mockResolvedValue({ content: [
            lease("1", "ACTIVE", "2026-09-20T00:00:00Z", { lines: [{ vatApplicable: true, behaviour: "RENT" }] }),
            lease("2", "DRAFT", null),
            lease("3", "TERMINATED", "2026-09-20T00:00:00Z"),
        ] });
        render(<NextIntlClientProvider locale="en" messages={en}><TenantCreditNotePage /></NextIntlClientProvider>);
        fireEvent.change(screen.getByTestId("credit-note-search"), { target: { value: "A-101" } });
        await screen.findByTestId("credit-note-pick-1");
        expect(paged).toHaveBeenCalledWith({ search: "A-101", size: 20 });
        expect(screen.getByTestId("credit-note-pick-1")).toBeTruthy();
        expect(screen.queryByTestId("credit-note-pick-2")).toBeNull();
        expect(screen.queryByTestId("credit-note-pick-3")).toBeNull();
        expect(screen.getByTestId("credit-note-skipped").textContent).toContain("2 contracts");
        fireEvent.click(screen.getByTestId("credit-note-pick-1"));
        const dialog = screen.getByTestId("dialog");
        expect(dialog.getAttribute("data-lease")).toBe("1");
        // VAT on a rent line makes it a VAT contract, as LeaseVat.isVatLease.
        expect(dialog.getAttribute("data-vat")).toBe("true");
        fireEvent.click(dialog);
        expect((await screen.findByTestId("credit-note-posted")).textContent).toContain("SCN-26/4");
    });

    it("says when the search fails rather than showing no contracts", async () => {
        paged.mockRejectedValue(new Error("down"));
        render(<NextIntlClientProvider locale="en" messages={en}><TenantCreditNotePage /></NextIntlClientProvider>);
        fireEvent.change(screen.getByTestId("credit-note-search"), { target: { value: "A-1" } });
        await waitFor(() => expect(screen.getByRole("alert").textContent).toContain(en.CreditNote.searchFailed));
    });

    it("refuses a property manager", () => {
        role.value = "PROPERTY_MANAGER";
        render(<NextIntlClientProvider locale="en" messages={en}><TenantCreditNotePage /></NextIntlClientProvider>);
        expect(screen.getByText(en.CreditNote.notAllowed)).toBeTruthy();
        expect(screen.queryByTestId("credit-note-search")).toBeNull();
    });
});
