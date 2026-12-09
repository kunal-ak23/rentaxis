import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { NextIntlClientProvider } from "next-intl";
import en from "../../../../messages/en.json";
import RecordSettlementPaymentDialog from "../RecordSettlementPaymentDialog";
import type { Cheque } from "@/lib/api/leasing";

vi.mock("@/components/finance/SettlementAccountPicker", () => ({
    default: () => <div data-testid="account-picker" />,
}));

const recordPayment = vi.fn(async () => ({ id: "row-1" }) as unknown as Cheque);
vi.mock("@/lib/api/leasing", async orig => {
    const m = await orig<typeof import("@/lib/api/leasing")>();
    return { ...m, settlementApi: { ...m.settlementApi, recordPayment: (...a: unknown[]) => recordPayment(...(a as [])) } };
});

afterEach(() => {
    cleanup();
    recordPayment.mockClear();
});

function renderDialog() {
    return render(
        <NextIntlClientProvider locale="en" messages={en}>
            <RecordSettlementPaymentDialog open leaseId="l1" propertyId="p1" outstanding={2000} onClose={() => {}} onDone={() => {}} />
        </NextIntlClientProvider>,
    );
}

describe("RecordSettlementPaymentDialog — a cheque payment (client ruling 9 Dec 2026)", () => {
    it("needs the cheque number and both MICR numbers, and sends them", async () => {
        renderDialog();
        fireEvent.change(screen.getByTestId("settlement-payment-mode"), { target: { value: "PDC" } });
        fireEvent.change(screen.getByTestId("settlement-payment-cheque-no"), { target: { value: "200901" } });
        const confirm = screen.getByTestId("settlement-payment-confirm");
        expect(confirm).toBeDisabled();

        expect(screen.getByLabelText("Routing no.")).toHaveAttribute("dir", "ltr");
        fireEvent.change(screen.getByTestId("settlement-payment-routing"), { target: { value: "30262012" } });
        fireEvent.change(screen.getByTestId("settlement-payment-account"), { target: { value: "0101234567001" } });
        expect(confirm).toBeDisabled();
        fireEvent.change(screen.getByTestId("settlement-payment-routing"), { target: { value: "302620122" } });
        expect(confirm).toBeEnabled();

        fireEvent.click(confirm);
        await waitFor(() => expect(recordPayment).toHaveBeenCalled());
        expect(recordPayment).toHaveBeenCalledWith("l1", expect.objectContaining({
            mode: "PDC", chequeNumber: "200901", routingNumber: "302620122", accountNo: "0101234567001",
        }));
    });

    it("asks nothing of a transfer", async () => {
        renderDialog();
        expect(screen.queryByTestId("settlement-payment-routing")).toBeNull();
        fireEvent.click(screen.getByTestId("settlement-payment-confirm"));
        await waitFor(() => expect(recordPayment).toHaveBeenCalled());
        expect(recordPayment).toHaveBeenCalledWith("l1", expect.objectContaining({
            mode: "TRANSFER", routingNumber: null, accountNo: null,
        }));
    });
});
