import { describe, expect, it } from "vitest";
import type { RenterCheque } from "@/lib/api/leasing";
import { paymentLabel, upcomingPayments } from "../paymentLabel";

const fallback = { cheque: (n: number) => `Cheque ${n}`, payment: (n: number) => `Payment ${n}` };

function row(over: Partial<RenterCheque>): RenterCheque {
    return { id: "x", installmentNumber: 1, dueDate: "2027-01-01", status: "REGISTERED", narration: null, due: false,
        ...over } as RenterCheque;
}

describe("paymentLabel", () => {
    it("uses the narration, trimmed", () => {
        expect(paymentLabel({ narration: "  Rent - 1st Installment ", installmentNumber: 3, mode: "PDC" }, fallback))
            .toBe("Rent - 1st Installment");
    });
    it("falls back to Cheque N for a PDC row when the narration is empty or missing", () => {
        expect(paymentLabel({ narration: null, installmentNumber: 5, mode: "PDC" }, fallback)).toBe("Cheque 5");
        expect(paymentLabel({ narration: "   ", installmentNumber: 6, mode: "PDC" }, fallback)).toBe("Cheque 6");
    });
    it("falls back to Payment N for transfer, cash and online rows", () => {
        expect(paymentLabel({ narration: null, installmentNumber: 2, mode: "TRANSFER" }, fallback)).toBe("Payment 2");
        expect(paymentLabel({ narration: "", installmentNumber: 3, mode: "CASH" }, fallback)).toBe("Payment 3");
        expect(paymentLabel({ narration: null, installmentNumber: 4, mode: "ONLINE" }, fallback)).toBe("Payment 4");
    });
});

describe("upcomingPayments", () => {
    it("keeps registered and online-pending rows not owed now, soonest first, instalment breaking ties", () => {
        const rows = [
            row({ id: "b", dueDate: "2027-03-01", installmentNumber: 3 }),
            row({ id: "a2", dueDate: "2027-02-01", installmentNumber: 2 }),
            row({ id: "a1", dueDate: "2027-02-01", installmentNumber: 1, status: "ONLINE_PENDING" }),
            row({ id: "owed", dueDate: "2026-01-01" }),
            row({ id: "cleared", status: "CLEARED" }),
            row({ id: "dep", status: "DEPOSITED" }),
            row({ id: "bounced", status: "BOUNCED" }),
            // Past-dated, flagged due, nothing payable: not owed now, but not upcoming either.
            row({ id: "zero-due", dueDate: "2026-10-01", due: true }),
        ];
        expect(upcomingPayments(rows, r => r.id === "owed").map(r => r.id)).toEqual(["a1", "a2", "b"]);
    });
});
