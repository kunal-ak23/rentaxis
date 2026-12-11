import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import type { ChargeType, LeaseDetail, LeaseLine } from "@/lib/api/leasing";

/**
 * Client, 11 Dec 2026 (#3.1): a renewal charges the admin fee, with VAT, so the
 * dialog opens with a Renewal Fee row at the organisation's admin fee.
 */

vi.mock("@/components/leases/LeaseLinesGrid", () => ({ default: () => <div data-testid="lines-grid" /> }));

const renew = vi.fn();
const renewalPreview = vi.fn();
const defaults = vi.fn();
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, leaseApi: { ...m.leaseApi, renew: (...a: unknown[]) => renew(...a),
        renewalPreview: (...a: unknown[]) => renewalPreview(...a) },
        contractDefaultsApi: { ...m.contractDefaultsApi, get: () => defaults() } };
});

import RenewLeaseDialog from "../RenewLeaseDialog";

const rent: LeaseLine = {
    id: "line-1", seqNo: 1, chargeTypeId: "ct-rent", chargeTypeCode: "RENT", chargeTypeName: "Rent",
    behaviour: "RENT", creditAccountId: "acc-1", creditAccountCode: "2100", creditAccountName: "Advance rent",
    grossAmount: 48000, discountAmount: 0, netAmount: 48000, narration: null, vatApplicable: false,
    periodStart: "2024-10-01", periodEnd: "2025-09-30", addendumId: null,
};
const LEASE = {
    id: "lease-1", propertyId: "p1", startDate: "2024-10-01", endDate: "2025-09-30", lines: [rent],
} as unknown as LeaseDetail;

const WITH_FEE = [
    { id: "ct-rent", code: "RENT", behaviour: "RENT", active: true },
    { id: "ct-renewal", code: "RENEWAL_FEE", behaviour: "FEE", active: true, vatApplicableDefault: true, nameEn: "Renewal Fee" },
] as unknown as ChargeType[];

function renderDialog(chargeTypes: ChargeType[]) {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <RenewLeaseDialog open lease={LEASE} chargeTypes={chargeTypes} onClose={() => {}} onRenewed={() => {}} />
        </NextIntlClientProvider>,
    );
}

beforeEach(() => {
    renewalPreview.mockResolvedValue({ baseRent: 48000, newRent: 48000, changePercent: null, copiedLines: [],
        skippedOneOffLines: [], warnPercent: null, exceedsWarn: false });
});
afterEach(() => {
    cleanup();
    vi.clearAllMocks();
});

describe("RenewLeaseDialog: the admin fee from the organisation's default", () => {
    it("opens with a Renewal Fee row at the default, VAT as the charge type says, and sends it", async () => {
        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 1500 });
        renew.mockResolvedValue({ id: "lease-2" });
        renderDialog(WITH_FEE);
        const amount = await screen.findByTestId("renew-extra-amount-0") as HTMLInputElement;
        expect(amount.value).toBe("1500");
        expect((screen.getByTestId("renew-extra-type-0") as HTMLSelectElement).value).toBe("ct-renewal");
        fireEvent.click(screen.getByTestId("renew-lease-confirm"));
        await waitFor(() => expect(renew).toHaveBeenCalled());
        expect(renew.mock.calls[0][1].additionalLines).toEqual([
            { chargeTypeId: "ct-renewal", grossAmount: 1500, discountAmount: 0, vatApplicable: true },
        ]);
    });

    it("adds no row when the default is 0, or the catalogue has no Renewal Fee", async () => {
        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 0 });
        renderDialog(WITH_FEE);
        await waitFor(() => expect(defaults).toHaveBeenCalled());
        await new Promise(r => setTimeout(r, 0));
        expect(screen.queryAllByTestId("renew-extra-row")).toHaveLength(0);
        cleanup();

        defaults.mockResolvedValue({ depositPercent: 5, adminFee: 1500 });
        renderDialog(WITH_FEE.filter(c => c.code !== "RENEWAL_FEE"));
        await new Promise(r => setTimeout(r, 0));
        expect(screen.queryAllByTestId("renew-extra-row")).toHaveLength(0);
    });
});
