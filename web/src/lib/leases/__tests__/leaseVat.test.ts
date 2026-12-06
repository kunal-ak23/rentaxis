import { describe, expect, it } from "vitest";
import { isVatLease } from "../leaseVat";

describe("isVatLease (LeaseVat.isVatLease)", () => {
    it("is the header flag, or a RENT line marked VAT", () => {
        expect(isVatLease({ rentVatApplicable: true, lines: [] })).toBe(true);
        expect(isVatLease({ rentVatApplicable: false, lines: [{ vatApplicable: true, behaviour: "RENT" }] })).toBe(true);
        expect(isVatLease({ rentVatApplicable: null, lines: null })).toBe(false);
    });

    it("is not a VAT lease for VAT on another charge only", () => {
        expect(isVatLease({ rentVatApplicable: false, lines: [
            { vatApplicable: true, behaviour: "FEE" },
            { vatApplicable: false, behaviour: "RENT" },
        ] })).toBe(false);
    });
});
