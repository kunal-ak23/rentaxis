import { describe, expect, it } from "vitest";
import { applyWithBankPrefill, bankDetailsFrom, fillEmptyBankDetails, noBankDetailsTyped } from "../bankPrefill";

type Row = { key: number; mode?: string | null; payeeBank?: string | null; routingNumber?: string | null; draweeAccountNo?: string | null; status?: string };

const rows = (): Row[] => [
    { key: 0, mode: "PDC" },
    { key: 1, mode: "PDC" },
    { key: 2, mode: "PDC" },
];

describe("applyWithBankPrefill (client ask 14 Dec 2026)", () => {
    it("fills the cheques after the first with what is typed on the first", () => {
        let g = applyWithBankPrefill(rows(), 0, { payeeBank: "Emirates NBD" });
        g = applyWithBankPrefill(g, 0, { routingNumber: "302620122" });
        g = applyWithBankPrefill(g, 0, { draweeAccountNo: "0101234567001" });
        for (const r of g) {
            expect(r).toMatchObject({ payeeBank: "Emirates NBD", routingNumber: "302620122", draweeAccountNo: "0101234567001" });
        }
    });

    it("follows the first row while it is retyped, character by character", () => {
        let g = applyWithBankPrefill(rows(), 0, { routingNumber: "3" });
        g = applyWithBankPrefill(g, 0, { routingNumber: "30" });
        g = applyWithBankPrefill(g, 0, { routingNumber: "302" });
        expect(g.map(r => r.routingNumber)).toEqual(["302", "302", "302"]);
    });

    it("keeps a later row the user changed (one renter in ten pays some cheques from another account)", () => {
        let g = applyWithBankPrefill(rows(), 0, { draweeAccountNo: "111111111" });
        g = applyWithBankPrefill(g, 2, { draweeAccountNo: "999999999" });
        g = applyWithBankPrefill(g, 0, { draweeAccountNo: "222222222" });
        expect(g.map(r => r.draweeAccountNo)).toEqual(["222222222", "222222222", "999999999"]);
    });

    it("does not fill from any row but the first", () => {
        const g = applyWithBankPrefill(rows(), 1, { payeeBank: "Mashreq" });
        expect(g.map(r => r.payeeBank ?? null)).toEqual([null, "Mashreq", null]);
    });

    it("leaves cash and transfer rows, and rows the caller says may not be filled, alone", () => {
        const g = applyWithBankPrefill(
            [{ key: 0, mode: "PDC" }, { key: 1, mode: "CASH" }, { key: 2, mode: "PDC", status: "REGISTERED" }, { key: 3, mode: null }] as Row[],
            0, { routingNumber: "302620122" }, r => r.status !== "REGISTERED");
        expect(g.map(r => r.routingNumber ?? null)).toEqual(["302620122", null, null, "302620122"]);
    });

    it("leaves the other fields of the edited row as they were", () => {
        const g = applyWithBankPrefill<Row>([{ key: 0, mode: "PDC", payeeBank: "ADCB" }, { key: 1, mode: "PDC" }], 0, { routingNumber: "1" });
        expect(g[0]).toEqual({ key: 0, mode: "PDC", payeeBank: "ADCB", routingNumber: "1" });
        expect(g[1].payeeBank).toBeUndefined();
    });
});

describe("bankDetailsFrom", () => {
    it("gives a new cheque row the first row's details, and a cash row none", () => {
        const first = { mode: "PDC", payeeBank: "ADCB", routingNumber: "302620122", draweeAccountNo: "" };
        expect(bankDetailsFrom(first)).toEqual({ payeeBank: "ADCB", routingNumber: "302620122" });
        expect(bankDetailsFrom(first, { mode: "CASH" })).toEqual({});
        expect(bankDetailsFrom(undefined)).toEqual({});
    });
});

describe("the renter's last-used details", () => {
    const last = { payeeBank: "Mashreq", routingNumber: "033120017", draweeAccountNo: "1987654321" };

    it("are offered only while no cheque row has bank details typed", () => {
        expect(noBankDetailsTyped(rows())).toBe(true);
        expect(noBankDetailsTyped([{ key: 0, mode: "CASH", payeeBank: "x" }, { key: 1, mode: "PDC" }] as Row[])).toBe(true);
        expect(noBankDetailsTyped([{ key: 0, mode: "PDC", routingNumber: "3" }] as Row[])).toBe(false);
    });

    it("fill the empty fields of every cheque row and keep what is typed", () => {
        const g = fillEmptyBankDetails([{ key: 0, mode: "PDC", payeeBank: "ADCB" }, { key: 1, mode: "CASH" }, { key: 2 }], last);
        expect(g[0]).toMatchObject({ payeeBank: "ADCB", routingNumber: "033120017", draweeAccountNo: "1987654321" });
        expect(g[1]).toEqual({ key: 1, mode: "CASH" });
        expect(g[2]).toMatchObject(last);
    });
});
