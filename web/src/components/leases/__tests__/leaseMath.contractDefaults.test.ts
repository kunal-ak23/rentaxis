import { describe, expect, it } from "vitest";
import { annualRentOf, defaultDepositOf, NO_DEFAULTS_TRACK, withContractDefaults, blankLine, type LineRow } from "../leaseMath";
import type { ChargeType } from "@/lib/api/leasing";

const TYPES = [
    { id: "ct-rent", code: "RENT", behaviour: "RENT", vatApplicableDefault: false, active: true },
    { id: "ct-dep", code: "SECURITY_DEPOSIT", behaviour: "DEPOSIT", vatApplicableDefault: false, active: true },
    { id: "ct-fee", code: "ADMIN_FEE", behaviour: "FEE", vatApplicableDefault: true, active: true },
] as unknown as ChargeType[];

const rent = (a: number): LineRow => ({ ...blankLine(0), chargeTypeId: "ct-rent", grossAmount: a });

describe("annualRentOf (client, 11 Dec 2026)", () => {
    it("is the rent itself for a 12-month term, leap year or not", () => {
        expect(annualRentOf(60000, "2026-10-01", "2027-09-30")).toBe(60000);
        expect(annualRentOf(60000, "2027-03-01", "2028-02-29")).toBe(60000);
    });
    it("scales another whole-month term by 12 ÷ months", () => {
        expect(annualRentOf(30000, "2026-10-01", "2027-03-31")).toBe(60000);
        expect(annualRentOf(120000, "2026-10-01", "2028-09-30")).toBe(60000);
    });
    it("scales an odd-length term by 365 ÷ days", () => {
        // 45 days
        expect(annualRentOf(4500, "2026-10-01", "2026-11-14")).toBe(36500);
    });
    it("leaves a free grace period at the end of the term out", () => {
        expect(annualRentOf(60000, "2026-10-01", "2027-10-31", "2027-10-01", "2027-10-31")).toBe(60000);
        // without the grace, 13 months
        expect(annualRentOf(65000, "2026-10-01", "2027-10-31")).toBe(60000);
    });
    it("is 0 without a rent or dates", () => {
        expect(annualRentOf(0, "2026-10-01", "2027-09-30")).toBe(0);
        expect(annualRentOf(60000, "", "2027-09-30")).toBe(0);
    });
});

describe("defaultDepositOf", () => {
    it("is the percent of the annual rent to the fils", () => {
        expect(defaultDepositOf(60000, 5)).toBe(3000);
        expect(defaultDepositOf(55555.55, 5)).toBe(2777.78);
        expect(defaultDepositOf(60000, 0)).toBe(0);
    });
});

describe("withContractDefaults", () => {
    it("adds the deposit without VAT and the fee with its type's VAT", () => {
        const r = withContractDefaults([rent(60000)], TYPES, 3000, 1500, NO_DEFAULTS_TRACK);
        expect(r.rows.map(l => [l.chargeTypeId, l.grossAmount, l.vatApplicable])).toEqual([
            ["ct-rent", 60000, false], ["ct-dep", 3000, false], ["ct-fee", 1500, true],
        ]);
        expect(r.track.feeAdded).toBe(true);
    });

    it("takes the fee's VAT from the catalogue, ticked or not", () => {
        // ADMIN_FEE defaults to VAT (changeset 216); an organisation that turned it off keeps that.
        const off = TYPES.map(t => t.code === "ADMIN_FEE" ? { ...t, vatApplicableDefault: false } : t);
        const r = withContractDefaults([rent(60000)], off, 3000, 1500, NO_DEFAULTS_TRACK);
        expect(r.rows.find(l => l.chargeTypeId === "ct-fee")?.vatApplicable).toBe(false);
    });
    it("re-prices its own deposit and returns the same rows when nothing changes", () => {
        const a = withContractDefaults([rent(60000)], TYPES, 3000, 1500, NO_DEFAULTS_TRACK);
        const b = withContractDefaults(a.rows, TYPES, 3000, 1500, a.track);
        expect(b.rows).toBe(a.rows);
        const c = withContractDefaults(a.rows, TYPES, 4000, 1500, a.track);
        expect(c.rows[1].grossAmount).toBe(4000);
    });
    it("stops once the user edits, re-types or removes the deposit", () => {
        const a = withContractDefaults([rent(60000)], TYPES, 3000, 1500, NO_DEFAULTS_TRACK);
        const edited = a.rows.map(l => (l.chargeTypeId === "ct-dep" ? { ...l, grossAmount: 2500 } : l));
        const b = withContractDefaults(edited, TYPES, 4000, 1500, a.track);
        expect(b.track.depositManual).toBe(true);
        expect(b.rows[1].grossAmount).toBe(2500);

        const removed = a.rows.filter(l => l.chargeTypeId !== "ct-dep");
        const c = withContractDefaults(removed, TYPES, 4000, 1500, a.track);
        expect(c.rows.some(l => l.chargeTypeId === "ct-dep")).toBe(false);

        const retyped = a.rows.map(l => (l.chargeTypeId === "ct-dep" ? { ...l, chargeTypeId: "ct-fee" } : l));
        expect(withContractDefaults(retyped, TYPES, 4000, 1500, a.track).track.depositManual).toBe(true);
    });
    it("treats a deposit line already there as the user's", () => {
        const own: LineRow = { ...blankLine(1), chargeTypeId: "ct-dep", grossAmount: 1000 };
        const r = withContractDefaults([rent(60000), own], TYPES, 3000, 1500, NO_DEFAULTS_TRACK);
        expect(r.rows.filter(l => l.chargeTypeId === "ct-dep").map(l => l.grossAmount)).toEqual([1000]);
    });
    it("adds the fee once, and not when there is one or no ADMIN_FEE type", () => {
        const a = withContractDefaults([rent(60000)], TYPES, 3000, 1500, NO_DEFAULTS_TRACK);
        const noFee = a.rows.filter(l => l.chargeTypeId !== "ct-fee");
        expect(withContractDefaults(noFee, TYPES, 3000, 1500, a.track).rows).toBe(noFee);
        const noType = TYPES.filter(t => t.code !== "ADMIN_FEE");
        expect(withContractDefaults([rent(60000)], noType, 3000, 1500, NO_DEFAULTS_TRACK).rows).toHaveLength(2);
    });
});
