import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import type { ChargeType, LeaseDetail } from "@/lib/api/leasing";

vi.mock("@/components/finance/AccountPicker", () => ({ default: () => <div data-testid="account-picker" /> }));
vi.mock("@/components/finance/SettlementAccountPicker", () => ({ default: () => <div /> }));
vi.mock("@/components/leases/LeaseLinesGrid", () => ({ default: () => <div data-testid="lines-grid" /> }));
vi.mock("@/components/leases/leaseMath", async orig => {
    const m = await orig<typeof import("@/components/leases/leaseMath")>();
    return { ...m, linesAreValid: () => true, totalsOf: () => ({ gross: 6000, discount: 0, net: 6000, vat: 0, inclVat: 6000 }) };
});
const addCharge = vi.fn();
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, leaseApi: { ...m.leaseApi, addCharge: (...a: unknown[]) => addCharge(...a) } };
});

import AddChargeDialog, { defaultEffectiveFrom } from "../AddChargeDialog";

const LEASE = { id: "lease-1", propertyId: "p1", startDate: "2026-10-02", endDate: "2027-10-01" } as unknown as LeaseDetail;
const CHARGE_TYPES: ChargeType[] = [];

function renderDialog(onAdded = vi.fn()) {
    render(
        <NextIntlClientProvider locale="en" messages={en}>
            <AddChargeDialog open lease={LEASE} chargeTypes={CHARGE_TYPES} onClose={() => {}} onAdded={onAdded} />
        </NextIntlClientProvider>,
    );
    return onAdded;
}

afterEach(() => { cleanup(); addCharge.mockReset(); });


/** Client ruling 9 Dec 2026: a cheque that registers at once carries its MICR line's two numbers. */
function typeMicr(row = 1) {
    fireEvent.change(screen.getByLabelText(`Routing no. ${row}`), { target: { value: "302620122" } });
    fireEvent.change(screen.getByLabelText(`Account no. ${row}`), { target: { value: "0101234567001" } });
}

describe("AddChargeDialog", () => {
    it("stays disabled until an effective date inside the tenancy is chosen and the cheques cover the charge", () => {
        renderDialog();
        const confirm = screen.getByTestId("add-charge-confirm");
        expect(confirm).toBeDisabled();

        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-02-15" } });
        expect(confirm).toBeDisabled(); // default cheque row is 0, lines charge 6,000

        fireEvent.change(screen.getByLabelText("Amount 1"), { target: { value: "6000" } });
        expect(screen.getByTestId("add-charge-match")).toHaveAttribute("data-match", "true");
        // The cheque registers with the addendum, so it needs its MICR pair now, and says so.
        expect(confirm).toBeDisabled();
        expect(screen.getByTestId("add-charge-cheque-row-errors")).toHaveTextContent(
            "Row 1: type the routing number from the cheque’s MICR line (9 digits)");
        expect(screen.getByLabelText("Routing no. 1")).toHaveAttribute("dir", "ltr");
        typeMicr();
        expect(screen.queryByTestId("add-charge-cheque-row-errors")).toBeNull();
        expect(confirm).not.toBeDisabled();

        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-10-02" } });
        expect(confirm).toBeDisabled(); // after the lease end
    });

    it("posts the addendum with a blank Ejari sent as null", async () => {
        addCharge.mockResolvedValue({ addendum: { addendumNumber: "ADD-27/1" }, posting: {} });
        const onAdded = renderDialog();
        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-02-15" } });
        fireEvent.change(screen.getByLabelText("Amount 1"), { target: { value: "6000" } });
        typeMicr();
        fireEvent.click(screen.getByTestId("add-charge-confirm"));

        await waitFor(() => expect(onAdded).toHaveBeenCalled());
        expect(addCharge).toHaveBeenCalledWith("lease-1", expect.objectContaining({
            effectiveFrom: "2027-02-15", ejariNumber: null,
            cheques: [expect.objectContaining({ routingNumber: "302620122", draweeAccountNo: "0101234567001" })],
        }));
    });

    /** Client ask 14 Dec 2026: the charge usually starts today, and the date picker said nothing when it refused one. */
    it("starts the effective date today when today is inside the term, and says which dates it takes", () => {
        expect(defaultEffectiveFrom(LEASE, "2026-12-15")).toBe("2026-12-15");
        expect(defaultEffectiveFrom(LEASE, "2026-10-02")).toBe("2026-10-02");
        expect(defaultEffectiveFrom(LEASE, "2027-10-01")).toBe("2027-10-01");
        expect(defaultEffectiveFrom(LEASE, "2026-10-01")).toBe("");
        expect(defaultEffectiveFrom(LEASE, "2027-10-02")).toBe("");

        renderDialog();
        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-10-02" } });
        const note = screen.getByTestId("add-charge-effective-from-note");
        expect(note).toHaveTextContent("Effective from must be within the contract term");
        expect(note).toHaveClass("text-error");
        expect(screen.getByTestId("add-charge-effective-from")).toHaveAttribute("aria-invalid", "true");
        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "" } });
        expect(note).toHaveTextContent("Pick the date the charge starts");
    });

    /** Client ask 14 Dec 2026: a 6,000 charge paid by a 14,000 cheque, once the difference is confirmed. */
    it("allows cheques that differ from the charge once the user confirms the difference", async () => {
        addCharge.mockResolvedValue({ addendum: { addendumNumber: "ADD-27/1" }, posting: {} });
        const onAdded = renderDialog();
        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-02-15" } });
        fireEvent.change(screen.getByLabelText("Amount 1"), { target: { value: "14000" } });
        typeMicr();
        const confirm = screen.getByTestId("add-charge-confirm");
        expect(screen.getByTestId("add-charge-mismatch-text")).toHaveTextContent(
            "The cheques total 14,000.00, which is 8,000.00 more than the charge of 6,000.00. The extra 8,000.00 stays on the tenant's account as a credit");
        expect(confirm).toBeDisabled();

        fireEvent.click(screen.getByTestId("add-charge-mismatch-ack"));
        expect(confirm).not.toBeDisabled();
        // Any edit to the cheques needs confirming again, even one that keeps the difference (review r1 M5).
        fireEvent.change(screen.getByLabelText("Payee Bank 1"), { target: { value: "Mashreq" } });
        expect(confirm).toBeDisabled();
        expect(screen.getByTestId("add-charge-mismatch-ack")).not.toBeChecked();
        fireEvent.click(screen.getByTestId("add-charge-mismatch-ack"));
        expect(confirm).not.toBeDisabled();
        // A different difference needs confirming again.
        fireEvent.change(screen.getByLabelText("Amount 1"), { target: { value: "5000" } });
        expect(confirm).toBeDisabled();
        expect(screen.getByTestId("add-charge-mismatch-ack")).not.toBeChecked();
        expect(screen.getByTestId("add-charge-mismatch-text")).toHaveTextContent("1,000.00 less than the charge");
        fireEvent.click(screen.getByTestId("add-charge-mismatch-ack"));
        fireEvent.click(confirm);

        await waitFor(() => expect(onAdded).toHaveBeenCalled());
        expect(addCharge).toHaveBeenCalledWith("lease-1", expect.objectContaining({ acceptChequeMismatch: true }));
    });

    it("sends no confirmation when the cheques match the charge", async () => {
        addCharge.mockResolvedValue({ addendum: { addendumNumber: "ADD-27/1" }, posting: {} });
        renderDialog();
        fireEvent.change(screen.getByTestId("add-charge-effective-from"), { target: { value: "2027-02-15" } });
        fireEvent.change(screen.getByLabelText("Amount 1"), { target: { value: "6000" } });
        typeMicr();
        expect(screen.queryByTestId("add-charge-mismatch")).toBeNull();
        fireEvent.click(screen.getByTestId("add-charge-confirm"));
        await waitFor(() => expect(addCharge).toHaveBeenCalled());
        expect(addCharge.mock.calls[0][1].acceptChequeMismatch).toBe(false);
    });

    /** Client ask 14 Dec 2026: the first cheque's bank details fill the next ones, which stay editable. */
    it("fills a later cheque's bank, routing and account from the first", () => {
        renderDialog();
        fireEvent.click(screen.getByTestId("add-charge-add-cheque"));
        fireEvent.change(screen.getByLabelText("Payee Bank 1"), { target: { value: "Emirates NBD" } });
        typeMicr(1);
        expect(screen.getByLabelText("Payee Bank 2")).toHaveValue("Emirates NBD");
        expect(screen.getByLabelText("Routing no. 2")).toHaveValue("302620122");
        expect(screen.getByLabelText("Account no. 2")).toHaveValue("0101234567001");

        fireEvent.change(screen.getByLabelText("Account no. 2"), { target: { value: "5550001112" } });
        fireEvent.change(screen.getByLabelText("Account no. 1"), { target: { value: "0101234567002" } });
        expect(screen.getByLabelText("Account no. 2")).toHaveValue("5550001112");
        // A cheque added now starts with the first row's details.
        fireEvent.click(screen.getByTestId("add-charge-add-cheque"));
        expect(screen.getByLabelText("Account no. 3")).toHaveValue("0101234567002");
    });

    it("offers the renter's last-used bank details and fills them in on request", async () => {
        const fetchMock = vi.fn(async () => ({
            ok: true, status: 200,
            json: async () => ({ payeeBank: "Mashreq", routingNumber: "033120017", draweeAccountNo: "1987654321", chequeDate: "2026-11-01" }),
        }) as unknown as Response);
        vi.stubGlobal("fetch", fetchMock);
        try {
            renderDialog();
            const use = await screen.findByTestId("add-charge-last-bank-use");
            expect(fetchMock).toHaveBeenCalledWith("/api/proxy/v1/cheques/lease/lease-1/last-bank-details", expect.anything());
            expect(screen.getByTestId("add-charge-last-bank")).toHaveTextContent("Mashreq");
            fireEvent.click(use);
            expect(screen.getByLabelText("Payee Bank 1")).toHaveValue("Mashreq");
            expect(screen.getByLabelText("Routing no. 1")).toHaveValue("033120017");
            expect(screen.getByLabelText("Account no. 1")).toHaveValue("1987654321");
            // Offered only while nothing is typed.
            expect(screen.queryByTestId("add-charge-last-bank")).toBeNull();
        } finally {
            vi.unstubAllGlobals();
        }
    });
});
