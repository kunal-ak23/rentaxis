import { describe, expect, it } from "vitest";
import type { RenterCheque } from "@/lib/api/leasing";
import { paymentLabel, upcomingPayments } from "../paymentLabel";

const fallback = (n: number) => `Cheque ${n}`;

function row(over: Partial<RenterCheque>): RenterCheque {
    return { id: "x", installmentNumber: 1, dueDate: "2027-01-01", status: "REGISTERED", narration: null,
        ...over } as RenterCheque;
}

describe("paymentLabel", () => {
    it("uses the narration, trimmed", () => {
        expect(paymentLabel({ narration: "  Rent 3 of 4 ", installmentNumber: 3 }, fallback)).toBe("Rent 3 of 4");
    });
    it("falls back to the numbered label when the narration is empty or missing", () => {
        expect(paymentLabel({ narration: null, installmentNumber: 5 }, fallback)).toBe("Cheque 5");
        expect(paymentLabel({ narration: "   ", installmentNumber: 6 }, fallback)).toBe("Cheque 6");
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
        ];
        expect(upcomingPayments(rows, r => r.id === "owed").map(r => r.id)).toEqual(["a1", "a2", "b"]);
    });
});
