import { describe, expect, it } from "vitest";
import { forfeitableOf, forfeitedOf, netRefundOf, type SettlementRow } from "../settlementMath";
import type { SettlementStatement } from "@/lib/api/leasing";

/** Client answer #15, mirroring TerminationSettlementIT: deductions first, then the forfeit. */
const statement = {
    receivableBalance: -5239.73, depositsHeld: 3000, forfeitAllowed: true, vatRate: 0, vatableCategories: [],
} as unknown as SettlementStatement;
const fee = (amount: number): SettlementRow => ({ key: 1, type: "DEDUCTION", category: "EARLY_TERMINATION_FEE",
    description: "", amount, accountId: null, autoCalculated: false, attachments: [], vatAmount: 0 });

describe("deposit forfeit", () => {
    it("is what the deductions leave of the deposit", () => {
        expect(forfeitableOf(statement, [fee(6000)])).toBe(2239.73);
        expect(forfeitedOf(2239.73, true, true, null)).toBe(2239.73);
        expect(forfeitedOf(2239.73, true, true, 1000)).toBe(1000);
        expect(round(netRefundOf(statement, [fee(6000)], true) - 1000)).toBe(1239.73);
    });

    it("never takes rent paid ahead, nor anything once the deductions eat the deposit", () => {
        expect(forfeitableOf(statement, [])).toBe(3000);
        expect(forfeitableOf(statement, [fee(9000)])).toBe(0);
    });

    it("needs the deposit applied and a termination", () => {
        expect(forfeitedOf(2239.73, true, false, null)).toBe(0);
        expect(forfeitableOf({ ...statement, forfeitAllowed: false }, [fee(6000)])).toBe(0);
    });
});

function round(n: number) { return Math.round(n * 100) / 100; }
