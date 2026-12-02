import { describe, expect, it } from "vitest";
import { contractGraceError, defaultTermEnd, presetTermEnd } from "@/components/leases/leaseMath";

/** Client meeting 1 Dec 2026: duration buttons and the contract grace period's rules. */
describe("presetTermEnd", () => {
    it("45 days is inclusive: the 45th day, start + 44", () => {
        expect(presetTermEnd("2027-01-01", "45d")).toBe("2027-02-14");
        expect(presetTermEnd("2027-12-20", "45d")).toBe("2028-02-02");
    });

    it("months end the day before the anniversary, as the 1-year default does", () => {
        expect(presetTermEnd("2027-02-01", "1y")).toBe("2028-01-31");
        expect(presetTermEnd("2027-02-01", "1y")).toBe(defaultTermEnd("2027-02-01"));
        expect(presetTermEnd("2027-01-01", "3m")).toBe("2027-03-31");
        expect(presetTermEnd("2027-01-15", "6m")).toBe("2027-07-14");
    });

    it("a month-end start ends on the target month's last day", () => {
        // 31 Jan + 3 months: April has no 31st, so the term ends on 30 April.
        expect(presetTermEnd("2027-01-31", "3m")).toBe("2027-04-30");
        expect(presetTermEnd("2027-08-31", "6m")).toBe("2028-02-29");
        expect(presetTermEnd("2028-02-29", "1y")).toBe("2029-02-28");
        expect(presetTermEnd("2027-03-31", "6m")).toBe("2027-09-30");
    });

    it("no start, no end", () => {
        expect(presetTermEnd("", "3m")).toBe("");
        expect(presetTermEnd("not-a-date", "45d")).toBe("");
    });
});

describe("contractGraceError", () => {
    const S = "2027-01-01";
    const E = "2028-01-31";
    it("no grace is fine; a grace inside the term is fine", () => {
        expect(contractGraceError(S, E, "", "")).toBeNull();
        expect(contractGraceError(S, E, "2028-01-01", "2028-01-31")).toBeNull();
        expect(contractGraceError(S, E, S, S)).toBeNull();
    });
    it("one date alone", () => {
        expect(contractGraceError(S, E, "2028-01-01", "")).toBe("graceBothDates");
        expect(contractGraceError(S, E, "", "2028-01-31")).toBe("graceBothDates");
    });
    it("start after end", () => {
        expect(contractGraceError(S, E, "2028-01-31", "2028-01-01")).toBe("graceOrder");
    });
    it("outside the term", () => {
        expect(contractGraceError(S, E, "2026-12-31", "2027-01-31")).toBe("graceOutsideTerm");
        expect(contractGraceError(S, E, "2028-01-01", "2028-02-01")).toBe("graceOutsideTerm");
        expect(contractGraceError("", "", "2028-01-01", "2028-01-31")).toBe("graceOutsideTerm");
    });
});
