import { describe, expect, it } from "vitest";
import {
    TYPEABLE_MODES,
    chequeRowErrors,
    chequeRowIsValid,
    chequeRowsAreValid,
    chequeRowsErrors,
    accountIsValid,
    micrMissing,
    micrRequiredErrors,
    newChequeRowsAreValid,
    newChequeRowsErrors,
    normalizeMicr,
    routingIsValid,
} from "../chequeRowRules";

/**
 * The client mirror of `ChequeRowRules.validateRow`, exercised as a pure
 * function the way `registerActionsFor` is — one table of cases per Java
 * branch, so a screen that routes its submit gate through this cannot offer a
 * row the server refuses.
 */
describe("chequeRowErrors", () => {
    it("accepts a complete PDC row", () => {
        expect(
            chequeRowErrors({ mode: "PDC", amount: 1000, chequeDate: "2026-06-01", chequeNumber: "000101" }),
        ).toEqual([]);
        expect(chequeRowIsValid({ mode: "PDC", amount: 1000, chequeDate: "2026-06-01" })).toBe(true);
    });

    it("refuses ONLINE on every user-facing door (ChequeRowRules.java:130-135)", () => {
        expect(chequeRowErrors({ mode: "ONLINE", amount: 1000, chequeDate: "2026-06-01" })).toContainEqual({
            code: "onlineNotTyped",
        });
        expect(TYPEABLE_MODES).toEqual(["PDC", "CASH", "TRANSFER"]);
    });

    it("refuses a zero or negative amount (:137-139)", () => {
        expect(chequeRowErrors({ mode: "PDC", amount: 0, chequeDate: "2026-06-01" })).toContainEqual({
            code: "amountPositive",
        });
        expect(chequeRowErrors({ mode: "PDC", amount: -1, chequeDate: "2026-06-01" })).toContainEqual({
            code: "amountPositive",
        });
        expect(chequeRowErrors({ mode: "PDC", chequeDate: "2026-06-01" })).toContainEqual({ code: "amountPositive" });
    });

    it("requires chequeDate for EVERY mode, not only PDC (:140-144)", () => {
        expect(chequeRowErrors({ mode: "PDC", amount: 10 })).toContainEqual({ code: "pdcDateRequired" });
        expect(chequeRowErrors({ mode: "CASH", amount: 10 })).toContainEqual({ code: "receiptDateRequired" });
        expect(chequeRowErrors({ mode: "TRANSFER", amount: 10, chequeDate: "" })).toContainEqual({
            code: "receiptDateRequired",
        });
    });

    it("treats a missing mode as PDC, exactly as the server does (:129)", () => {
        expect(chequeRowErrors({ amount: 10 })).toContainEqual({ code: "pdcDateRequired" });
    });

    it("refuses a cheque number on a non-PDC row (:147-151)", () => {
        expect(
            chequeRowErrors({ mode: "CASH", amount: 10, chequeDate: "2026-06-01", chequeNumber: "000101" }),
        ).toContainEqual({ code: "numberOnlyOnPdc" });
        // Blank is not a number — `blankToNull` (:159).
        expect(chequeRowErrors({ mode: "CASH", amount: 10, chequeDate: "2026-06-01", chequeNumber: "  " })).toEqual([]);
    });

    it("refuses a number already taken on the lease (:152-155)", () => {
        expect(
            chequeRowErrors({ mode: "PDC", amount: 10, chequeDate: "2026-06-01", chequeNumber: "000101" }, ["000101"]),
        ).toContainEqual({ code: "numberTaken", number: "000101" });
    });
});

describe("chequeRowsErrors", () => {
    it("collides two rows of the same payload on one number, like the shared seenNumbers set", () => {
        const rows = [
            { mode: "PDC" as const, amount: 10, chequeDate: "2026-06-01", chequeNumber: "000101" },
            { mode: "PDC" as const, amount: 10, chequeDate: "2026-07-01", chequeNumber: "000101" },
        ];
        const errors = chequeRowsErrors(rows);
        expect(errors[0]).toEqual([]);
        expect(errors[1]).toContainEqual({ code: "numberTaken", number: "000101" });
        expect(chequeRowsAreValid(rows)).toBe(false);
    });

    it("passes a payload whose numbers are distinct and unheld", () => {
        const rows = [
            { mode: "PDC" as const, amount: 10, chequeDate: "2026-06-01", chequeNumber: "000101" },
            { mode: "CASH" as const, amount: 10, chequeDate: "2026-07-01" },
        ];
        expect(chequeRowsAreValid(rows)).toBe(true);
    });

    it("refuses an empty payload — the server requires at least one row", () => {
        expect(chequeRowsAreValid([])).toBe(false);
    });
});

/** Changeset 210: the client mirror of `ChequeMicr` (routing 9 digits, account 6 to 23). */
describe("cheque MICR fields", () => {
    it("normalises separators away and keeps leading zeros", () => {
        expect(normalizeMicr(" 033-020 010 ")).toBe("033020010");
        expect(normalizeMicr("  ")).toBeNull();
    });

    it("takes a routing number of exactly nine digits", () => {
        expect(routingIsValid("033020010")).toBe(true);
        expect(routingIsValid("03302001")).toBe(false);
        expect(routingIsValid("0330200101")).toBe(false);
        expect(routingIsValid("03302001A")).toBe(false);
    });

    it("takes an account number of six to twenty-three digits", () => {
        expect(accountIsValid("012345")).toBe(true);
        expect(accountIsValid("01234")).toBe(false);
        expect(accountIsValid("1".repeat(23))).toBe(true);
        expect(accountIsValid("1".repeat(24))).toBe(false);
    });

    it("flags a malformed value on a PDC row only, and a missing pair only on a PDC row", () => {
        expect(chequeRowErrors({ mode: "PDC", amount: 1000, chequeDate: "2026-06-01", routingNumber: "123" })
            .map(e => e.code)).toContain("routingInvalid");
        expect(chequeRowErrors({ mode: "PDC", amount: 1000, chequeDate: "2026-06-01", draweeAccountNo: "12" })
            .map(e => e.code)).toContain("accountInvalid");
        expect(chequeRowErrors({ mode: "CASH", amount: 1000, chequeDate: "2026-06-01", routingNumber: "123" }))
            .toEqual([]);
        expect(micrMissing({ mode: "PDC", amount: 1000, chequeDate: "2026-06-01", routingNumber: "033020010" }))
            .toBe(true);
        expect(micrMissing({ mode: "CASH", amount: 1000, chequeDate: "2026-06-01" })).toBe(false);
    });

    it("asks for both numbers on a new cheque that registers at once, never on cash (9 Dec ruling)", () => {
        const pdc = { mode: "PDC" as const, amount: 1000, chequeDate: "2026-06-01", chequeNumber: "100001" };
        expect(micrRequiredErrors(pdc).map(e => e.code)).toEqual(["routingRequired", "accountRequired"]);
        expect(micrRequiredErrors({ ...pdc, routingNumber: "033020010", draweeAccountNo: "0190000000001" })).toEqual([]);
        expect(micrRequiredErrors({ mode: "CASH", amount: 1000, chequeDate: "2026-06-01" })).toEqual([]);
        expect(newChequeRowsAreValid([pdc])).toBe(false);
        expect(chequeRowsAreValid([pdc])).toBe(true);
        expect(newChequeRowsAreValid([{ ...pdc, routingNumber: "033020010", draweeAccountNo: "0190000000001" }])).toBe(true);
        expect(newChequeRowsErrors([{ ...pdc, routingNumber: "123" }]).map(es => es.map(e => e.code)))
            .toEqual([["routingInvalid", "accountRequired"]]);
    });
});
