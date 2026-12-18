import type { BriefRow, FollowUpCode } from "@/lib/api/homeTabs";

/** Home's tabs, in order; Brief is the default and has no `?tab=` in the URL. */
export const HOME_TABS = ["brief", "leasing", "cheques"] as const;
export type HomeTab = (typeof HOME_TABS)[number];

export function parseHomeTab(value: string | null | undefined): HomeTab {
    return (HOME_TABS as readonly string[]).includes(value ?? "") ? (value as HomeTab) : "brief";
}

/**
 * The vacancy status bands (client mock-up, 17 Dec 2026), lowest first: a building is in the first band whose
 * `below` its vacancy % is under. Excellent < 6%, Healthy 6-9%, Normal 9-12%, Attention 12% and over.
 */
export const VACANCY_BANDS = [
    { status: "EXCELLENT", below: 6 },
    { status: "HEALTHY", below: 9 },
    { status: "NORMAL", below: 12 },
    { status: "ATTENTION", below: Infinity },
] as const;
export type VacancyStatus = (typeof VACANCY_BANDS)[number]["status"];

/**
 * The band of a vacancy rate, read at the one decimal the page shows (pct1), so 11.95% (shown "12.0%") is
 * Attention, not Normal.
 */
export function vacancyStatus(vacancyRate: number): VacancyStatus {
    const shown = Math.round(vacancyRate * 10) / 10;
    return VACANCY_BANDS.find(b => shown < b.below)!.status;
}

/**
 * How urgent a building's renewal notices are (mock-up section 6A): an expired contract still on the books needs
 * immediate action; otherwise the nearest pending contract in the notice window sets it, by days left to its end
 * (the window closes 93 days before the end).
 */
export const NOTICE_URGENCY = { highWithinDays: 96, actionWithinDays: 103 } as const;
export type NoticeStatus = "IMMEDIATE" | "HIGH" | "ACTION_NEEDED" | "FOLLOW_UP";

export function noticeStatus(row: Pick<BriefRow, "expiredContracts" | "noticeNearestDays">): NoticeStatus {
    if (row.expiredContracts > 0) return "IMMEDIATE";
    const days = row.noticeNearestDays;
    if (days != null && days <= NOTICE_URGENCY.highWithinDays) return "HIGH";
    if (days != null && days <= NOTICE_URGENCY.actionWithinDays) return "ACTION_NEEDED";
    return "FOLLOW_UP";
}

/** A follow-up status's tone in a table: legal in red, resolved in green, a promise or work in progress in amber. */
export function followUpTone(code: FollowUpCode | null | undefined): string {
    switch (code) {
        case "LEGAL_CASE":
        case "LEGAL_NOTICE":
            return "text-[var(--red-600)]";
        case "RESOLVED":
            return "text-[var(--green-600)]";
        case "PROMISE_TO_PAY":
        case "IN_PROGRESS":
            return "text-[var(--amber-600)]";
        default:
            return "text-[var(--ink-700)]";
    }
}

/** Change in percentage points, one decimal; null when there is nothing to compare with. */
export function pointsChange(current: number, previous: number | null | undefined): number | null {
    if (previous == null || Number.isNaN(previous)) return null;
    return Math.round((current - previous) * 10) / 10;
}

/** The Jan 1 to Dec 31 of a year, ISO. */
export function yearRange(year: number): { from: string; to: string } {
    return { from: `${year}-01-01`, to: `${year}-12-31` };
}
