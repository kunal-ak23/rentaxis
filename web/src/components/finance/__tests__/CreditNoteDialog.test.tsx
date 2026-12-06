import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";

/**
 * "Credit note" on a contract: an income account of the contract's property, an
 * amount and a reason are required; VAT defaults to the contract's and is not
 * offered on a contract without VAT. One confirm posts it.
 */

vi.mock("@/components/finance/AccountPicker", () => ({
    default: ({ onChange, accountType, propertyId }: { onChange: (id: string) => void; accountType?: string; propertyId?: string | null }) => (
        <button type="button" data-testid="pick-account" data-type={accountType} data-property={propertyId ?? ""} onClick={() => onChange("acc-rent")}>pick</button>
    ),
}));

const post = vi.hoisted(() => vi.fn());
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, creditNoteApi: { post } };
});

import CreditNoteDialog from "../CreditNoteDialog";

afterEach(() => { cleanup(); vi.clearAllMocks(); });

function renderDialog(vatLease: boolean, onPosted = vi.fn()) {
    render(
        <NextIntlClientProvider locale="en" messages={en}>
            <CreditNoteDialog open leaseId="lease-1" propertyId="p1" vatLease={vatLease} onClose={vi.fn()} onPosted={onPosted} />
        </NextIntlClientProvider>,
    );
    return onPosted;
}

describe("CreditNoteDialog", () => {
    it("offers the property's income accounts and needs account, amount and reason", () => {
        renderDialog(true);
        expect(screen.getByTestId("pick-account")).toHaveAttribute("data-type", "INCOME");
        expect(screen.getByTestId("pick-account")).toHaveAttribute("data-property", "p1");
        const confirm = screen.getByTestId("credit-note-confirm");
        expect(confirm).toBeDisabled();
        fireEvent.click(screen.getByTestId("pick-account"));
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "1000" } });
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "   " } });
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "Lift outage" } });
        expect(confirm).toBeEnabled();
        // VAT on by default on a VAT contract: 1,000 + 50.
        expect(screen.getByTestId("credit-note-total").textContent).toBe("1,050.00");
        // Grouped like the register, not "200000.00".
        fireEvent.change(screen.getByLabelText(en.CreditNote.vat), { target: { value: "no" } });
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "200000" } });
        expect(screen.getByTestId("credit-note-total").textContent).toBe("200,000.00");
    });

    it("posts with VAT on a VAT contract and hands back the credit note", async () => {
        const cn = { journalId: "j1", entryNumber: "SCN-26/1" };
        post.mockResolvedValue(cn);
        const onPosted = renderDialog(true);
        fireEvent.click(screen.getByTestId("pick-account"));
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "1000" } });
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "  Lift outage  " } });
        fireEvent.click(screen.getByTestId("credit-note-confirm"));
        await waitFor(() => expect(onPosted).toHaveBeenCalledWith(cn));
        expect(post).toHaveBeenCalledWith("lease-1", expect.objectContaining({
            accountId: "acc-rent", amount: 1000, narration: "Lift outage", vatable: true }));
    });

    it("never offers VAT on a contract without it", async () => {
        post.mockResolvedValue({ journalId: "j1", entryNumber: "SCN-26/2" });
        renderDialog(false);
        const vat = screen.getByTestId("credit-note-vat") as HTMLSelectElement;
        expect(vat).toBeDisabled();
        expect([...vat.options].map(o => o.value)).toEqual(["no"]);
        fireEvent.click(screen.getByTestId("pick-account"));
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "200" } });
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "Goodwill" } });
        fireEvent.click(screen.getByTestId("credit-note-confirm"));
        await waitFor(() => expect(post).toHaveBeenCalledWith("lease-1", expect.objectContaining({ vatable: false })));
    });

    it("shows the server's refusal in the user's words", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        post.mockRejectedValue(new ApiError(400, "x", JSON.stringify({ code: "creditNote.beforeContract",
            args: { contractDate: "2026-09-16" }, message: "x" })));
        renderDialog(true);
        fireEvent.click(screen.getByTestId("pick-account"));
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "10" } });
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "Goodwill" } });
        fireEvent.click(screen.getByTestId("credit-note-confirm"));
        expect((await screen.findByTestId("credit-note-error")).textContent).toContain("before the contract (2026-09-16)");
    });

    it("names a cut-over contract when it refuses VAT on one", async () => {
        const { ApiError } = await import("@/lib/api/leasing");
        post.mockRejectedValue(new ApiError(400, "x", JSON.stringify({ code: "creditNote.vatCutOver", args: {}, message: "x" })));
        renderDialog(true);
        fireEvent.click(screen.getByTestId("pick-account"));
        fireEvent.change(screen.getByLabelText(en.CreditNote.amount), { target: { value: "10" } });
        fireEvent.change(screen.getByLabelText(en.CreditNote.narration), { target: { value: "Goodwill" } });
        fireEvent.click(screen.getByTestId("credit-note-confirm"));
        expect((await screen.findByTestId("credit-note-error")).textContent).toBe(en.Common.errors.creditNote.vatCutOver);
    });
});
