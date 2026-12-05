import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../../../messages/en.json";
import type { ChargeType, LeaseDetail, LeaseLine } from "@/lib/api/leasing";

/**
 * Client meeting 1 Dec 2026, in the draft editor: the contract's grace period and
 * its addendum clause, and the duration buttons. The "grace before overdue" days
 * left the form; a draft that set its own keeps it on save (an inherited one is
 * still sent as null).
 */

vi.mock("@/components/finance/AccountPicker", () => ({ default: () => <div data-testid="account-picker" /> }));

const updateDraft = vi.fn();
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, leaseApi: { ...m.leaseApi, updateDraft: (...a: unknown[]) => updateDraft(...a) } };
});

import LeaseMetadataEditor from "../LeaseMetadataEditor";

const CHARGE_TYPES: ChargeType[] = [{
    id: "ct-rent", code: "RENT", nameEn: "Rent", nameAr: null, role: "ADVANCE_RENT",
    behaviour: "RENT", vatApplicableDefault: false, active: true, displayOrder: 1,
}];

const LINE: LeaseLine = {
    id: "line-1", seqNo: 1, chargeTypeId: "ct-rent", chargeTypeCode: "RENT", chargeTypeName: "Rent",
    behaviour: "RENT", creditAccountId: "acc-1", creditAccountCode: "2100", creditAccountName: "Advance rent",
    grossAmount: 65000, discountAmount: 0, netAmount: 65000, narration: null, vatApplicable: false,
    periodStart: null, periodEnd: null, addendumId: null,
};

function renderEditor(over: Partial<LeaseDetail> = {}) {
    const lease = {
        id: "lease-1", unitId: "u1", renterId: "r1", propertyId: "p1", status: "DRAFT",
        startDate: "2027-01-01", endDate: "2028-01-31", rentVatApplicable: false, lines: [LINE],
        gracePeriodDays: 3, gracePeriodOverridden: false,
        ...over,
    } as unknown as LeaseDetail;
    render(
        <NextIntlClientProvider locale="en" messages={en}>
            <LeaseMetadataEditor lease={lease} chargeTypes={CHARGE_TYPES} />
        </NextIntlClientProvider>,
    );
    fireEvent.click(screen.getByText("Edit draft"));
}

async function saved() {
    fireEvent.click(screen.getByTestId("lease-draft-save"));
    await waitFor(() => expect(updateDraft).toHaveBeenCalled());
    return updateDraft.mock.calls[0][1];
}

afterEach(() => {
    cleanup();
    updateDraft.mockReset();
});

describe("draft editor: contract grace period", () => {
    it("shows the saved grace, and sends it back with the clause", async () => {
        updateDraft.mockResolvedValue({});
        renderEditor({ graceStartDate: "2028-01-01", graceEndDate: "2028-01-31", graceClauseInAddendum: true });
        expect(screen.queryByTestId("grace-days-input")).toBeNull();
        expect((screen.getByTestId("edit-grace-start") as HTMLInputElement).value).toBe("2028-01-01");
        expect((screen.getByTestId("edit-grace-clause") as HTMLInputElement).checked).toBe(true);

        const body = await saved();
        expect(body.graceStartDate).toBe("2028-01-01");
        expect(body.graceEndDate).toBe("2028-01-31");
        expect(body.graceClauseInAddendum).toBe(true);
        // Inherited grace before overdue stays inherited.
        expect(body.gracePeriodDays).toBeNull();
    });

    it("keeps a grace before overdue that was set on this contract", async () => {
        updateDraft.mockResolvedValue({});
        renderEditor({ gracePeriodDays: 10, gracePeriodOverridden: true });
        const body = await saved();
        expect(body.gracePeriodDays).toBe(10);
        expect(body.graceStartDate).toBeNull();
        expect(body.graceClauseInAddendum).toBe(false);
    });

    it("refuses to save a grace outside the term", async () => {
        renderEditor();
        fireEvent.change(screen.getByTestId("edit-grace-start"), { target: { value: "2028-01-15" } });
        fireEvent.change(screen.getByTestId("edit-grace-end"), { target: { value: "2028-02-15" } });
        fireEvent.click(screen.getByTestId("lease-draft-save"));
        expect(await screen.findByTestId("edit-errors")).toHaveTextContent("inside the contract's start and end dates");
        expect(updateDraft).not.toHaveBeenCalled();
    });

    it("the clause tick box waits for both dates", () => {
        renderEditor();
        expect(screen.getByTestId("edit-grace-clause")).toBeDisabled();
        fireEvent.change(screen.getByTestId("edit-grace-start"), { target: { value: "2028-01-01" } });
        expect(screen.getByTestId("edit-grace-clause")).toBeDisabled();
        fireEvent.change(screen.getByTestId("edit-grace-end"), { target: { value: "2028-01-31" } });
        expect(screen.getByTestId("edit-grace-clause")).not.toBeDisabled();
    });
});

describe("draft editor: term in months (Anil, 5 Dec 2026)", () => {
    it("typing the months sets the end date from the start date", () => {
        renderEditor({ startDate: "2027-01-31" });
        const end = () => (screen.getByTestId("edit-end-date") as HTMLInputElement).value;
        const months = screen.getByTestId("edit-term-months");
        fireEvent.change(months, { target: { value: "3" } });
        expect(end()).toBe("2027-04-30");
        expect((screen.getByTestId("edit-term-total-days") as HTMLInputElement).value).toBe("90");
        fireEvent.change(months, { target: { value: "6" } });
        expect(end()).toBe("2027-07-30");
        fireEvent.change(months, { target: { value: "12" } });
        expect(end()).toBe("2028-01-30");
    });
});
