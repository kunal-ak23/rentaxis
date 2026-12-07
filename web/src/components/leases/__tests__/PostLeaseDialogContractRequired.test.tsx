import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, render, screen } from "@testing-library/react";
import { NextIntlClientProvider } from "next-intl";

import en from "../../../../messages/en.json";
import ar from "../../../../messages/ar.json";

const leaseApi = vi.hoisted(() => ({ dryRunPost: vi.fn(), post: vi.fn() }));
vi.mock("@/lib/api/leasing", async (orig) => {
    const real = await orig<typeof import("@/lib/api/leasing")>();
    return { ...real, leaseApi: { ...real.leaseApi, ...leaseApi } };
});

import PostLeaseDialog from "../PostLeaseDialog";
import type { LeaseDetail } from "@/lib/api/leasing";

const DRY = {
    ok: false, errors: [], contractValue: 10000, contractValueInclVat: 10000, chequeTotal: 10000,
    depositCarriedForward: 0, journals: { tco: 1, tcoLines: 2, pdr: 2 }, notices: [], contractRequired: true,
};

/**
 * Owner, 7 Dec 2026: a hand-drafted DRAFT posts only once its contract is generated. The
 * dry run says so with `contractRequired` (not an entry in `errors`); the dialog names it
 * in the user's language and keeps Post disabled.
 */
describe("PostLeaseDialog on a contract still to be generated", () => {
    afterEach(() => { cleanup(); vi.clearAllMocks(); });

    it.each([["en", en], ["ar", ar]] as const)("says Generate the contract first (%s) and keeps Post disabled", async (locale, messages) => {
        leaseApi.dryRunPost.mockResolvedValue(DRY);
        render(
            <NextIntlClientProvider locale={locale} messages={messages}>
                <PostLeaseDialog open lease={{ id: "B", displayContractNumber: null } as unknown as LeaseDetail}
                                 onClose={() => {}} onPosted={() => {}} />
            </NextIntlClientProvider>,
        );
        expect(await screen.findByTestId("post-contract-required"))
            .toHaveTextContent(messages.Common.errors.lease.contractNotGenerated);
        expect((screen.getByTestId("post-lease-confirm") as HTMLButtonElement).disabled).toBe(true);
        expect(leaseApi.post).not.toHaveBeenCalled();
    });
});
