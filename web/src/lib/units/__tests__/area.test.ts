import { describe, expect, it } from "vitest";
import { asAreaUnit, formatArea, fromSqft, toSqft } from "../area";

const label = (u: "SQFT" | "SQM") => (u === "SQM" ? "sq m" : "sq ft");

describe("area units (changeset 209)", () => {
    it("stores square metres as square feet, to the 0.01 the API holds", () => {
        expect(toSqft(100, "SQM")).toBe(1076.39);
        expect(toSqft(75.55, "SQM")).toBe(813.21);
        expect(toSqft(850, "SQFT")).toBe(850);
    });

    it("shows a stored size back in the unit it was typed in", () => {
        expect(fromSqft(1076.39, "SQM")).toBe(100);
        expect(fromSqft(813.21, "SQM")).toBe(75.55);
        expect(fromSqft(850, "SQFT")).toBe(850);
    });

    it("formats with the translated unit; anything but SQM is square feet", () => {
        expect(formatArea(1076.39, "SQM", label)).toBe("100 sq m");
        expect(formatArea(1200, "SQFT", label)).toBe("1,200 sq ft");
        expect(formatArea(850, undefined, label)).toBe("850 sq ft");
        expect(formatArea(null, "SQM", label)).toBe("");
        expect(formatArea(0, "SQFT", label)).toBe("");
        expect(asAreaUnit("acres")).toBe("SQFT");
    });
});
