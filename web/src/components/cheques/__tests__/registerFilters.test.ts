import { describe, expect, it } from "vitest";
import { EMPTY_REGISTER_FILTERS, filtersFromQuery, queryWithFilters } from "../registerFilters";

describe("register filters <-> URL (#85)", () => {
    // Break round 1: a malformed property id in the URL is no filter.
    it("reads a malformed propertyId as no property filter", () => {
        expect(filtersFromQuery(new URLSearchParams("propertyId=not-a-uuid&status=BOUNCED")).propertyId).toBe("");
    });

    it("reads every filter from the query", () => {
        expect(filtersFromQuery(new URLSearchParams(
            "status=BOUNCED&mode=PDC&propertyId=b394c93d-94d8-40e2-91b6-0740febaf250&from=2026-01-01&to=2026-03-31&search=700102"
            + "&depositedFrom=2026-11-29&depositedTo=2026-11-29&contractId=0f2d6c1e-1b7a-4a59-9a43-6c1d2b0e7f11",
        ))).toEqual({
            status: "BOUNCED", mode: "PDC", propertyId: "b394c93d-94d8-40e2-91b6-0740febaf250", from: "2026-01-01", to: "2026-03-31",
            depositedFrom: "2026-11-29", depositedTo: "2026-11-29", contractId: "0f2d6c1e-1b7a-4a59-9a43-6c1d2b0e7f11", search: "700102",
        });
    });

    it("drops a deposited-on date that is not ISO and a contract id that is not a UUID (plan A4)", () => {
        const f = filtersFromQuery(new URLSearchParams("depositedFrom=29/11/2026&contractId=not-an-id"));
        expect(f.depositedFrom).toBe("");
        expect(f.contractId).toBe("");
    });

    it("writes the deposited-on window and the contract back, leaving the cash-receipt leaseId alone (plan A4)", () => {
        const q = queryWithFilters("?leaseId=l1", {
            ...EMPTY_REGISTER_FILTERS, depositedFrom: "2026-11-29", depositedTo: "2026-11-29", contractId: "c-1",
        });
        const params = new URLSearchParams(q);
        expect(params.get("depositedFrom")).toBe("2026-11-29");
        expect(params.get("depositedTo")).toBe("2026-11-29");
        expect(params.get("contractId")).toBe("c-1");
        expect(params.get("leaseId")).toBe("l1");
    });

    it("drops what the register cannot ask for: DRAFT, unknown modes, non-ISO dates", () => {
        expect(filtersFromQuery(new URLSearchParams("status=DRAFT&mode=CRYPTO&from=01/01/2026"))).toEqual(EMPTY_REGISTER_FILTERS);
    });

    it("accepts a lower-case status from a hand-typed link", () => {
        expect(filtersFromQuery(new URLSearchParams("status=bounced")).status).toBe("BOUNCED");
    });

    it("is empty with no query", () => {
        expect(filtersFromQuery(null)).toEqual(EMPTY_REGISTER_FILTERS);
    });

    it("writes the filters back, dropping cleared ones and keeping non-filter params", () => {
        const q = queryWithFilters("?leaseId=l1&status=BOUNCED&mode=PDC",
            { ...EMPTY_REGISTER_FILTERS, status: "DEPOSITED", from: "2026-06-01" });
        const params = new URLSearchParams(q);
        expect(params.get("leaseId")).toBe("l1");
        expect(params.get("status")).toBe("DEPOSITED");
        expect(params.get("from")).toBe("2026-06-01");
        expect(params.has("mode")).toBe(false);
    });

    it("gives an empty string when nothing is left", () => {
        expect(queryWithFilters("?status=BOUNCED", EMPTY_REGISTER_FILTERS)).toBe("");
    });
});
