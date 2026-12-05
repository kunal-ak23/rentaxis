import { describe, expect, it } from "vitest";
import { contractGraceError, defaultTermEnd, monthsTermEnd, termMonths, termTotalDays } from "@/components/leases/leaseMath";

/** Anil, 5 Dec 2026: the term typed in months (replaces the duration buttons), and the contract grace period's rules. */
describe("monthsTermEnd", () => {
    it("ends the day before the anniversary, as the 12-month default does", () => {
        expect(monthsTermEnd("2027-02-01", 12)).toBe("2028-01-31");
        expect(monthsTermEnd("2027-02-01", 12)).toBe(defaultTermEnd("2027-02-01"));
        expect(monthsTermEnd("2027-01-01", 3)).toBe("2027-03-31");
        expect(monthsTermEnd("2027-01-15", 6)).toBe("2027-07-14");
    });

    it("13 and 14 months, as Sumesh types them", () => {
        expect(monthsTermEnd("2027-01-01", 13)).toBe("2028-01-31");
        expect(monthsTermEnd("2027-01-01", 14)).toBe("2028-02-29");
    });

    it("a month-end start ends on the target month's last day", () => {
        // 31 Jan + 3 months: April has no 31st, so the term ends on 30 April.
        expect(monthsTermEnd("2027-01-31", 3)).toBe("2027-04-30");
        expect(monthsTermEnd("2027-08-31", 6)).toBe("2028-02-29");
        expect(monthsTermEnd("2028-02-29", 12)).toBe("2029-02-28");
        expect(monthsTermEnd("2027-03-31", 6)).toBe("2027-09-30");
    });

    it("no start, or not a whole count from 1 to 120: no end", () => {
        expect(monthsTermEnd("", 3)).toBe("");
        expect(monthsTermEnd("not-a-date", 12)).toBe("");
        expect(monthsTermEnd("2027-01-01", 0)).toBe("");
        expect(monthsTermEnd("2027-01-01", 1.5)).toBe("");
        expect(monthsTermEnd("2027-01-01", 121)).toBe("");
        expect(monthsTermEnd("2027-01-01", 120)).toBe("2036-12-31");
    });
});

describe("termMonths", () => {
    it("reads back the months of a whole-month term", () => {
        for (const [start, n] of [["2027-01-01", 14], ["2027-01-31", 3], ["2028-02-29", 12], ["2027-08-31", 6], ["2027-01-15", 1]] as const) {
            expect(termMonths(start, monthsTermEnd(start, n))).toBe(n);
        }
    });

    it("null for a term that is not whole months, or without both dates", () => {
        expect(termMonths("2027-01-01", "2027-02-14")).toBeNull(); // 45 days
        expect(termMonths("2027-01-01", "")).toBeNull();
        expect(termMonths("", "2027-12-31")).toBeNull();
        expect(termMonths("2027-12-31", "2027-01-01")).toBeNull();
    });
});

describe("termTotalDays", () => {
    it("counts both ends", () => {
        expect(termTotalDays("2027-01-01", "2027-12-31")).toBe(365);
        expect(termTotalDays("2027-01-01", "2028-02-29")).toBe(425);
        expect(termTotalDays("2027-01-01", "2027-02-14")).toBe(45);
        expect(termTotalDays("2027-01-01", "2027-01-01")).toBe(1);
    });

    it("null without both dates or with the end before the start", () => {
        expect(termTotalDays("2027-01-01", "")).toBeNull();
        expect(termTotalDays("2027-01-02", "2027-01-01")).toBeNull();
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
