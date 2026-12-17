import { describe, expect, it } from "vitest";
import { advanceOf, allocateOldestFirst, isDue, paymentOrder, tickedTotal } from "@/lib/finance/vendorPayment";

/** The vendor-first payment voucher (16 Dec meeting): which invoices are due, their order, and the fill. */

const item = (key: string, invoiceDate: string, open: number, docDate = invoiceDate, invoiceNumber = key) =>
    ({ key, invoiceDate, docDate, invoiceNumber, open });

describe("isDue", () => {
    it("is due when the invoice date plus the vendor's terms is on or before the voucher date", () => {
        // 1 Aug + 30 days = 31 Aug.
        expect(isDue("2026-08-01", 30, "2026-08-31")).toBe(true);
        expect(isDue("2026-08-01", 30, "2026-09-15")).toBe(true);
        expect(isDue("2026-08-01", 30, "2026-08-30")).toBe(false);
    });

    it("reads missing terms as the 30-day default and zero terms as due on the invoice date", () => {
        expect(isDue("2026-08-01", null, "2026-08-31")).toBe(true);
        expect(isDue("2026-08-01", undefined, "2026-08-30")).toBe(false);
        expect(isDue("2026-08-01", 0, "2026-08-01")).toBe(true);
    });

    it("uses the invoice's own due date when it has one, before the vendor's terms (review r1)", () => {
        // Typed due date 05/08, well before 01/08 + 30.
        expect(isDue("2026-08-01", 30, "2026-08-10", "2026-08-05")).toBe(true);
        // Typed due date 30/09, after 01/08 + 30: not due on 15/09 even though the terms say so.
        expect(isDue("2026-08-01", 30, "2026-09-15", "2026-09-30")).toBe(false);
        expect(isDue("2026-08-01", 30, "2026-09-15", null)).toBe(true);
    });

    it("orders by the invoice's own due date too", () => {
        const items = [item("terms", "2026-08-01", 1), { ...item("own", "2026-08-10", 1), ownDueDate: "2026-08-12" }];
        // As of 15/08: "own" is due (12/08), "terms" is not (31/08).
        expect(paymentOrder(items, 30, "2026-08-15").map(i => i.key)).toEqual(["own", "terms"]);
    });

    it("is never due without both dates", () => {
        expect(isDue("", 30, "2026-08-31")).toBe(false);
        expect(isDue("2026-08-01", 30, "")).toBe(false);
    });
});

describe("paymentOrder", () => {
    it("puts due invoices first, then the oldest first", () => {
        const items = [
            item("late-new", "2026-09-10", 100),
            item("due-new", "2026-08-10", 100),
            item("due-old", "2026-07-01", 100),
            item("late-old", "2026-09-01", 100),
        ];
        // As of 15 Sep with 30-day terms: invoices dated on or before 16 Aug are due.
        expect(paymentOrder(items, 30, "2026-09-15").map(i => i.key))
            .toEqual(["due-old", "due-new", "late-old", "late-new"]);
    });

    it("breaks a tie on the invoice date by the GL date, then the invoice number", () => {
        const items = [item("b", "2026-08-01", 1, "2026-08-05", "INV-2"), item("a", "2026-08-01", 1, "2026-08-05", "INV-1"),
            item("c", "2026-08-01", 1, "2026-08-02", "INV-9")];
        expect(paymentOrder(items, 30, "2026-08-02").map(i => i.key)).toEqual(["c", "a", "b"]);
    });
});

describe("tickedTotal", () => {
    it("adds the open amounts of the ticked invoices in fils", () => {
        const items = [item("a", "2026-08-01", 0.1), item("b", "2026-08-02", 0.2), item("c", "2026-08-03", 5)];
        expect(tickedTotal(items, ["a", "b"])).toBe(0.3);
        expect(tickedTotal(items, [])).toBe(0);
    });
});

describe("allocateOldestFirst", () => {
    const items = [
        item("new", "2026-08-20", 7000),
        item("old", "2026-08-01", 4550),
        item("unticked", "2026-07-01", 999),
    ];

    it("settles every ticked invoice when the amount is their total", () => {
        expect(allocateOldestFirst(items, ["new", "old"], 11550)).toEqual({ old: 4550, new: 7000 });
    });

    it("fills a short payment oldest first and leaves the rest of the newest open", () => {
        // Ticked 11,550, cheque 10,000: the old invoice in full, 5,450 of the new one.
        expect(allocateOldestFirst(items, ["new", "old"], 10000)).toEqual({ old: 4550, new: 5450 });
        expect(allocateOldestFirst(items, ["new", "old"], 3000)).toEqual({ old: 3000 });
    });

    it("never allocates more than an invoice's open amount, nor to an unticked one", () => {
        expect(allocateOldestFirst(items, ["old"], 12000)).toEqual({ old: 4550 });
        expect(allocateOldestFirst(items, [], 12000)).toEqual({});
        expect(allocateOldestFirst(items, ["old"], 0)).toEqual({});
    });

    it("does not lose a fil to floating point", () => {
        const odd = [item("x", "2026-08-01", 0.1), item("y", "2026-08-02", 0.2)];
        expect(allocateOldestFirst(odd, ["x", "y"], 0.3)).toEqual({ x: 0.1, y: 0.2 });
    });
});

describe("advanceOf", () => {
    it("is what the payment leaves after the allocations, never negative", () => {
        expect(advanceOf(12000, 11550)).toBe(450);
        expect(advanceOf(10000, 10000)).toBe(0);
        expect(advanceOf(100, 200)).toBe(0);
        expect(advanceOf(0.3, 0.1)).toBe(0.2);
    });
});
