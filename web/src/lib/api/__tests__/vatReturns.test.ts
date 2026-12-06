import { describe, expect, it } from "vitest";
import { quarterEnd, quarterOf } from "../vatReturns";

/** The page's "is this a filing period" agrees with VatReturnService.isPeriod: any 1st of a month to three months later less a day. */
describe("quarterOf", () => {
    it("takes any first of a month to three months later less a day", () => {
        expect(quarterOf({ from: "2026-04-01", to: "2026-06-30" })).toBe("2026-04-01");
        expect(quarterOf({ from: "2026-02-01", to: "2026-04-30" })).toBe("2026-02-01");
        expect(quarterOf({ from: "2026-12-01", to: "2027-02-28" })).toBe("2026-12-01");
    });

    it("refuses anything else", () => {
        expect(quarterOf({ from: "2026-04-02", to: "2026-07-01" })).toBeNull();
        expect(quarterOf({ from: "2026-04-01", to: "2026-06-29" })).toBeNull();
        expect(quarterOf({ from: "2026-04-01", to: "2026-07-31" })).toBeNull();
    });

    it("ends a period on the right day across month lengths", () => {
        expect(quarterEnd("2026-11-01")).toBe("2027-01-31");
        expect(quarterEnd("2027-12-01")).toBe("2028-02-29");
    });
});
