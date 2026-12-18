import { describe, expect, it } from "vitest";
import { VACANCY_BANDS, noticeStatus, parseHomeTab, pointsChange, vacancyStatus } from "../brief";
import { pct1 } from "../portfolio";

describe("Home Brief rules", () => {
    it("bands vacancy at 6, 9 and 12 percent, from one constant", () => {
        expect(VACANCY_BANDS.map(b => b.below)).toEqual([6, 9, 12, Infinity]);
        expect(vacancyStatus(0)).toBe("EXCELLENT");
        expect(vacancyStatus(5.9)).toBe("EXCELLENT");
        expect(vacancyStatus(6)).toBe("HEALTHY");
        expect(vacancyStatus(8.94)).toBe("HEALTHY");
        expect(vacancyStatus(8.99)).toBe("NORMAL"); // shown "9.0%"
        expect(vacancyStatus(9)).toBe("NORMAL");
        expect(vacancyStatus(11.9)).toBe("NORMAL");
        expect(vacancyStatus(12)).toBe("ATTENTION");
        expect(vacancyStatus(40)).toBe("ATTENTION");
    });

    it("bands the rate as shown, to one decimal (PR #562 review)", () => {
        expect(pct1(11.95)).toBe("12.0%");
        expect(vacancyStatus(11.95)).toBe("ATTENTION");
        expect(vacancyStatus(11.94)).toBe("NORMAL");
        expect(vacancyStatus(5.96)).toBe("HEALTHY");
        expect(vacancyStatus(5.94)).toBe("EXCELLENT");
    });

    it("ranks notice urgency: expired first, then the nearest contract in the window", () => {
        expect(noticeStatus({ expiredContracts: 1, noticeNearestDays: 110 })).toBe("IMMEDIATE");
        expect(noticeStatus({ expiredContracts: 0, noticeNearestDays: 93 })).toBe("HIGH");
        expect(noticeStatus({ expiredContracts: 0, noticeNearestDays: 96 })).toBe("HIGH");
        expect(noticeStatus({ expiredContracts: 0, noticeNearestDays: 97 })).toBe("ACTION_NEEDED");
        expect(noticeStatus({ expiredContracts: 0, noticeNearestDays: 104 })).toBe("FOLLOW_UP");
        expect(noticeStatus({ expiredContracts: 0, noticeNearestDays: null })).toBe("FOLLOW_UP");
    });

    it("reads the tab from the URL, Brief otherwise", () => {
        expect(parseHomeTab("leasing")).toBe("leasing");
        expect(parseHomeTab("cheques")).toBe("cheques");
        expect(parseHomeTab("nope")).toBe("brief");
        expect(parseHomeTab(null)).toBe("brief");
    });

    it("gives a change in points, or nothing to compare with", () => {
        expect(pointsChange(13.3, 16.7)).toBe(-3.4);
        expect(pointsChange(5, null)).toBeNull();
    });
});
