import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";
import { ApiError } from "@/lib/api/facilities";

const leaseApi = vi.hoisted(() => ({ dryRunPost: vi.fn(), post: vi.fn() }));
vi.mock("@/lib/api/leasing", async (orig) => {
    const real = await orig<typeof import("@/lib/api/leasing")>();
    return { ...real, leaseApi: { ...real.leaseApi, ...leaseApi } };
});

import PostLeaseDialog from "../PostLeaseDialog";
import type { LeaseDetail } from "@/lib/api/leasing";

const DRY = {
    ok: true, errors: [], contractValue: 53000, contractValueInclVat: 53000, chequeTotal: 51000,
    depositCarriedForward: 0, journals: { tco: 1, tcoLines: 4, pdr: 4 },
    notices: ["Cheque grid totals 51,000.00 but the amount to collect is 53,000.00 (2,000.00 short)."],
    chequeMismatch: { amountToCollect: 53000, chequeTotal: 51000, difference: -2000 },
};
const mismatchError = (direction: "short" | "over") => new ApiError(400,
    "Cheque grid totals 51,000.00 but the amount to collect is 53,000.00.",
    JSON.stringify({
        error: true, status: 400, code: "lease.chequeMismatch",
        message: "Cheque grid totals 51,000.00 but the amount to collect is 53,000.00.",
        args: { amountToCollect: "53,000.00", chequeTotal: "51,000.00", difference: "2,000.00", direction },
    }));
const LEASE = { id: "D", version: 3, displayContractNumber: null } as unknown as LeaseDetail;

/**
 * Client ask (16 Dec 2026): a contract whose cheques differ from its total is not
 * refused outright. The post's coded refusal opens "Do you still want to post?" with
 * the figures; "Post anyway" sends the post again with acceptChequeMismatch.
 */
describe("PostLeaseDialog — cheques that differ from the contract", () => {
    afterEach(() => { cleanup(); vi.resetAllMocks(); });

    function renderDialog(messages: typeof en = en, locale = "en", onPosted = vi.fn()) {
        render(
            <NextIntlClientProvider locale={locale} messages={messages}>
                <PostLeaseDialog open lease={LEASE} onClose={() => {}} onPosted={onPosted} />
            </NextIntlClientProvider>,
        );
        return { onPosted };
    }

    it("asks with the figures, and Post anyway re-sends with the flag", async () => {
        leaseApi.dryRunPost.mockResolvedValue(DRY);
        leaseApi.post.mockRejectedValueOnce(mismatchError("short")).mockResolvedValueOnce({ tcoEntryNumber: "TCO-1" });
        const { onPosted } = renderDialog();
        await screen.findByTestId("post-dry-run-ok");
        fireEvent.click(screen.getByTestId("post-lease-confirm"));

        await screen.findByTestId("post-mismatch");
        expect(leaseApi.post).toHaveBeenCalledWith("D", 3);
        expect(screen.getByTestId("post-mismatch-contract")).toHaveTextContent("53,000.00");
        expect(screen.getByTestId("post-mismatch-cheques")).toHaveTextContent("51,000.00");
        expect(screen.getByTestId("post-mismatch-difference")).toHaveTextContent("2,000.00");
        expect(screen.getByText("Do you still want to post?")).toBeInTheDocument();
        expect(screen.getByTestId("post-mismatch")).toHaveTextContent("stays outstanding");
        expect(screen.queryByTestId("post-error")).toBeNull();
        expect(onPosted).not.toHaveBeenCalled();

        fireEvent.click(screen.getByTestId("post-mismatch-confirm"));
        await waitFor(() => expect(onPosted).toHaveBeenCalled());
        expect(leaseApi.post).toHaveBeenLastCalledWith("D", 3, null, true);
    });

    it("Cancel closes the question and posts nothing", async () => {
        leaseApi.dryRunPost.mockResolvedValue(DRY);
        leaseApi.post.mockRejectedValueOnce(mismatchError("over"));
        const { onPosted } = renderDialog();
        await screen.findByTestId("post-dry-run-ok");
        fireEvent.click(screen.getByTestId("post-lease-confirm"));
        expect(await screen.findByTestId("post-mismatch")).toHaveTextContent("as a credit");

        // The question is the later dialog, so its Cancel is the last one.
        fireEvent.click(screen.getAllByRole("button", { name: en.Leasing.cancel }).at(-1)!);
        await waitFor(() => expect(screen.queryByTestId("post-mismatch")).toBeNull());
        expect(leaseApi.post).toHaveBeenCalledTimes(1);
        expect(onPosted).not.toHaveBeenCalled();
    });

    it("any other refusal is shown as before, with no question", async () => {
        leaseApi.dryRunPost.mockResolvedValue(DRY);
        leaseApi.post.mockRejectedValueOnce(new ApiError(400, "The lease has no contract date.",
            JSON.stringify({ error: true, status: 400, message: "The lease has no contract date." })));
        renderDialog();
        await screen.findByTestId("post-dry-run-ok");
        fireEvent.click(screen.getByTestId("post-lease-confirm"));
        expect(await screen.findByTestId("post-error")).toHaveTextContent("The lease has no contract date.");
        expect(screen.queryByTestId("post-mismatch")).toBeNull();
    });

    it("asks in Arabic", async () => {
        leaseApi.dryRunPost.mockResolvedValue(DRY);
        leaseApi.post.mockRejectedValueOnce(mismatchError("short"));
        renderDialog(ar as unknown as typeof en, "ar");
        await screen.findByTestId("post-dry-run-ok");
        fireEvent.click(screen.getByTestId("post-lease-confirm"));
        await screen.findByTestId("post-mismatch");
        expect(screen.getByText(ar.Leasing.postMismatchQuestion)).toBeInTheDocument();
        expect(screen.getByTestId("post-mismatch-confirm")).toHaveTextContent(ar.Leasing.postAnyway);
    });
});
