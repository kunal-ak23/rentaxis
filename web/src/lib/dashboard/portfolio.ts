import type { PortfolioProperty } from "@/lib/api/portfolioDashboard";

/** "2026-12" for a business-day ISO date. */
export const monthOf = (isoDay: string): string => isoDay.slice(0, 7);

/** `ym` moved by `delta` months ("2026-01", -1 → "2025-12"). */
export function addMonths(ym: string, delta: number): string {
    const [y, m] = ym.split("-").map(Number);
    const total = y * 12 + (m - 1) + delta;
    const ny = Math.floor(total / 12);
    const nm = (total % 12) + 1;
    return `${String(ny).padStart(4, "0")}-${String(nm).padStart(2, "0")}`;
}

/** The month picker's choices, newest first: `ahead` months after `current` down to `back` months before it. */
export function monthOptions(current: string, back = 11, ahead = 3): string[] {
    const out: string[] = [];
    for (let d = ahead; d >= -back; d--) out.push(addMonths(current, d));
    return out;
}

/** "Dec 2026" / "ديسمبر 2026" for a "2026-12" month. */
export function monthLabel(ym: string, locale: string): string {
    const [y, m] = ym.split("-").map(Number);
    return new Date(y, m - 1, 1).toLocaleDateString(locale === "ar" ? "ar-AE" : "en-GB", { month: "short", year: "numeric" });
}

/** Percentage change from `previous` to `current`, one decimal; null when there is nothing to compare with. */
export function percentChange(current: number, previous: number): number | null {
    if (!previous) return null;
    return Math.round(((current - previous) / previous) * 1000) / 10;
}

/**
 * The "Pending" card's sparkline: each month's rows still to clear (REGISTERED,
 * DEPOSITED, ONLINE_PENDING) — the card's own basis. Not expected − collected,
 * which counts bounced rows the card does not.
 */
export const pendingSeries = (points: { pending?: number }[]): number[] =>
    points.map(p => Math.max(0, p.pending ?? 0));

/** Whole-number share, 0 when the whole is 0. */
export const share = (part: number, whole: number): number => (whole > 0 ? Math.round((part / whole) * 100) : 0);

export const propertyName = (p: { nameEn: string | null; nameAr: string | null }, locale: string): string =>
    (locale === "ar" ? p.nameAr || p.nameEn : p.nameEn || p.nameAr) ?? "—";

/**
 * Key insights for one building (property). Each is a message key and its values;
 * the component words them, so the same list renders in either language.
 * Tone: "good" / "bad" / "warn" / "neutral" drives the icon colour.
 */
export type Insight = {
    id: "collection" | "expiring" | "vacant" | "reserved" | "overdue";
    key: string;
    values: Record<string, number>;
    tone: "good" | "bad" | "warn" | "neutral";
};

export function buildingInsights(p: PortfolioProperty): Insight[] {
    const out: Insight[] = [];
    const change = percentChange(p.collectedThisMonth, p.collectedLastMonth);
    if (change == null) {
        out.push(p.collectedThisMonth > 0
            ? { id: "collection", key: "insightCollectedNoPrevious", values: { amount: p.collectedThisMonth }, tone: "good" }
            : { id: "collection", key: "insightNoCollections", values: {}, tone: "neutral" });
    } else if (change >= 0) {
        out.push({ id: "collection", key: "insightCollectionUp", values: { percent: change }, tone: "good" });
    } else {
        out.push({ id: "collection", key: "insightCollectionDown", values: { percent: Math.abs(change) }, tone: "bad" });
    }
    out.push({ id: "expiring", key: "insightExpiring", values: { count: p.expiringIn90Days }, tone: p.expiringIn90Days > 0 ? "warn" : "neutral" });
    out.push({
        id: "vacant", key: "insightVacant",
        values: { count: p.vacantUnits, percent: share(p.vacantUnits, p.totalUnits) },
        tone: p.vacantUnits > 0 ? "warn" : "good",
    });
    if (p.reservedUnits > 0) out.push({ id: "reserved", key: "insightReserved", values: { count: p.reservedUnits }, tone: "neutral" });
    out.push(p.overdueAmount > 0
        ? { id: "overdue", key: "insightOverdue", values: { amount: p.overdueAmount }, tone: "bad" }
        : { id: "overdue", key: "insightNothingOverdue", values: {}, tone: "good" });
    return out;
}

const pad = (n: number) => String(n).padStart(2, "0");
const MONTHS_EN = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];

/**
 * "15-Dec-2026 10:45 AM" (the client's mockup, dd-MMM-yyyy hh:mm a) for an instant, in the business zone
 * (Asia/Dubai), whatever the viewer's own zone. Arabic takes Arabic month names and ص/م, digits stay Latin.
 */
export function activityStamp(iso: string, locale: string): string {
    const parts = new Intl.DateTimeFormat("en-GB", {
        timeZone: "Asia/Dubai", year: "numeric", month: "2-digit", day: "2-digit",
        hour: "2-digit", minute: "2-digit", hour12: false,
    }).formatToParts(new Date(iso));
    const get = (t: string) => Number(parts.find(p => p.type === t)?.value ?? 0);
    const h24 = get("hour") % 24;
    const h12 = h24 % 12 === 0 ? 12 : h24 % 12;
    const month = locale === "ar"
        ? new Date(Date.UTC(2000, get("month") - 1, 15)).toLocaleDateString("ar-AE", { month: "long", timeZone: "UTC" })
        : MONTHS_EN[get("month") - 1];
    const ampm = locale === "ar" ? (h24 < 12 ? "ص" : "م") : (h24 < 12 ? "AM" : "PM");
    return `${pad(get("day"))}-${month}-${get("year")} ${pad(h12)}:${pad(get("minute"))} ${ampm}`;
}

/** One decimal, e.g. 5.2 → "5.2%". */
export const pct1 = (v: number): string => `${(Math.round(v * 10) / 10).toFixed(1)}%`;
