import { describe, expect, it } from "vitest";
import { addMonths, buildingInsights, monthOptions, pendingSeries, percentChange, share } from "../portfolio";
import type { PortfolioProperty } from "@/lib/api/portfolioDashboard";

const P: PortfolioProperty = {
    id: "p1", nameEn: "Tower One", nameAr: null, code: "T1", buildings: 0, totalUnits: 50, occupiedUnits: 46,
    reservedUnits: 0, vacantUnits: 4, maintenanceUnits: 0, occupancyRate: 92, expiringIn30Days: 1, expiringIn90Days: 3,
    dueThisMonth: 57000, collectedThisMonth: 52000, dueLastMonth: 57000, collectedLastMonth: 48000, pendingThisMonth: 5000,
    overdueAmount: 13500,
};

describe("portfolio helpers", () => {
    it("moves months across a year boundary", () => {
        expect(addMonths("2026-01", -1)).toBe("2025-12");
        expect(addMonths("2026-12", 1)).toBe("2027-01");
        expect(addMonths("2026-12", -13)).toBe("2025-11");
    });

    it("offers three months ahead and eleven back, newest first", () => {
        const months = monthOptions("2026-12");
        expect(months).toHaveLength(15);
        expect(months[0]).toBe("2027-03");
        expect(months[3]).toBe("2026-12");
        expect(months[14]).toBe("2026-01");
    });

    it("compares with the month before only when there is something to compare with", () => {
        expect(percentChange(52000, 48000)).toBe(8.3);
        expect(percentChange(40000, 50000)).toBe(-20);
        expect(percentChange(100, 0)).toBeNull();
        expect(share(4, 50)).toBe(8);
        expect(share(1, 0)).toBe(0);
    });
});

describe("buildingInsights", () => {
    it("reads collection up, contracts expiring, vacancy and overdue", () => {
        const byId = Object.fromEntries(buildingInsights(P).map(i => [i.id, i]));
        expect(byId.collection).toMatchObject({ key: "insightCollectionUp", values: { percent: 8.3 }, tone: "good" });
        expect(byId.expiring).toMatchObject({ key: "insightExpiring", values: { count: 3 }, tone: "warn" });
        expect(byId.vacant).toMatchObject({ key: "insightVacant", values: { count: 4, percent: 8 } });
        expect(byId.overdue).toMatchObject({ key: "insightOverdue", values: { amount: 13500 }, tone: "bad" });
        expect(byId.reserved).toBeUndefined();
    });

    it("says collection is down, names reservations, and has nothing overdue", () => {
        const byId = Object.fromEntries(buildingInsights({ ...P, collectedThisMonth: 24000, reservedUnits: 2, overdueAmount: 0 }).map(i => [i.id, i]));
        expect(byId.collection).toMatchObject({ key: "insightCollectionDown", values: { percent: 50 }, tone: "bad" });
        expect(byId.reserved).toMatchObject({ values: { count: 2 } });
        expect(byId.overdue).toMatchObject({ key: "insightNothingOverdue", tone: "good" });
    });

    it("does not divide by an empty previous month", () => {
        expect(buildingInsights({ ...P, collectedLastMonth: 0 })[0]).toMatchObject({ key: "insightCollectedNoPrevious" });
        expect(buildingInsights({ ...P, collectedLastMonth: 0, collectedThisMonth: 0 })[0]).toMatchObject({ key: "insightNoCollections" });
    });

    it("plots pending on the card's basis, not expected minus collected", () => {
        // A month with a bounced row: expected 10,000, collected 4,000, still to clear 2,000.
        expect(pendingSeries([
            { expected: 10000, collected: 4000, pending: 2000 } as { pending?: number },
            { pending: 0 },
            {},
        ])).toEqual([2000, 0, 0]);
    });
});
