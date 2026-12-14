"use client";

import { useLocale, useTranslations } from "next-intl";
import {
    AlertTriangle, ArrowRight, CalendarClock, ChevronLeft, ChevronRight, DoorOpen, KeyRound,
    Loader2, TrendingDown, TrendingUp, Wallet,
} from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { formatCurrencyCompact } from "@/lib/format";
import { fmtAmount } from "@/lib/api/ledger";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { isolate } from "@/components/dashboard/activityText";
import { businessTodayIso } from "@/lib/businessDate";
import type { PortfolioProperty, PortfolioUnitRow, PortfolioUnitsPage, UnitOccupancy } from "@/lib/api/portfolioDashboard";
import { buildingInsights, propertyName, type Insight } from "@/lib/dashboard/portfolio";

export const PILL: Record<UnitOccupancy, string> = {
    OCCUPIED: "bg-[var(--green-100)] text-[var(--green-600)]",
    RESERVED: "bg-[var(--amber-100)] text-[var(--amber-600)]",
    VACANT: "bg-[var(--ink-100)] text-[var(--ink-600)]",
    MAINTENANCE: "bg-[var(--red-100)] text-[var(--red-600)]",
};
const SLICE: Record<UnitOccupancy, string> = {
    OCCUPIED: "var(--green-600)",
    RESERVED: "var(--gold-500)",
    MAINTENANCE: "var(--red-600)",
    VACANT: "var(--ink-200)",
};

const money = (v: number) => formatCurrencyCompact(v);

/** Whole days from `from` to `to` (ISO dates), by calendar date. */
function daysBetween(from: string, to: string): number {
    const [a, b] = [from, to].map(d => Date.UTC(+d.slice(0, 4), +d.slice(5, 7) - 1, +d.slice(8, 10)));
    return Math.round((b - a) / 86400000);
}

function Donut({ counts, centre, caption }: { counts: Record<UnitOccupancy, number>; centre: string; caption: string }) {
    const total = Object.values(counts).reduce((a, b) => a + b, 0);
    const r = 42;
    const c = 2 * Math.PI * r;
    let offset = 0;
    const order: UnitOccupancy[] = ["OCCUPIED", "RESERVED", "MAINTENANCE", "VACANT"];
    return (
        <div className="relative w-[132px] h-[132px] shrink-0">
            <svg viewBox="0 0 100 100" className="w-full h-full -rotate-90" aria-hidden>
                <circle cx="50" cy="50" r={r} fill="none" stroke="var(--ink-100)" strokeWidth="11" />
                {total > 0 && order.map(s => {
                    const len = (counts[s] / total) * c;
                    if (len <= 0) return null;
                    const el = (
                        <circle key={s} cx="50" cy="50" r={r} fill="none" stroke={SLICE[s]} strokeWidth="11"
                            strokeDasharray={`${len} ${c - len}`} strokeDashoffset={-offset} />
                    );
                    offset += len;
                    return el;
                })}
            </svg>
            <div className="absolute inset-0 grid place-items-center text-center">
                <div>
                    <div className="font-serif text-[24px] font-semibold leading-none text-foreground"><bdi dir="ltr">{centre}</bdi></div>
                    <div className="text-[11px] text-[var(--ink-500)] mt-1">{caption}</div>
                </div>
            </div>
        </div>
    );
}

const TONE: Record<Insight["tone"], string> = {
    good: "bg-[var(--green-100)] text-[var(--green-600)]",
    bad: "bg-[var(--red-100)] text-[var(--red-600)]",
    warn: "bg-[var(--amber-100)] text-[var(--amber-600)]",
    neutral: "bg-[var(--ink-100)] text-[var(--ink-600)]",
};
const INSIGHT_ICON: Record<Insight["id"], typeof Wallet> = {
    collection: Wallet, expiring: CalendarClock, vacant: DoorOpen, reserved: KeyRound, overdue: AlertTriangle,
};

/**
 * The selected building's unit details: the headline band, an occupancy donut
 * and the month's collection, the paged unit table, and key insights.
 */
export default function BuildingDetails({ property: p, units, failed, hasTowers, canOpenProperty, onPage }: {
    property: PortfolioProperty;
    units: PortfolioUnitsPage | null;
    failed: boolean;
    hasTowers: boolean;
    canOpenProperty: boolean;
    onPage: (page: number) => void;
}) {
    const t = useTranslations("Portfolio");
    const locale = useLocale();
    const name = propertyName(p, locale);
    const counts: Record<UnitOccupancy, number> = {
        OCCUPIED: p.occupiedUnits, RESERVED: p.reservedUnits, MAINTENANCE: p.maintenanceUnits, VACANT: p.vacantUnits,
    };
    const collectedPct = p.dueThisMonth > 0 ? Math.round((p.collectedThisMonth / p.dueThisMonth) * 100) : null;
    const insights = buildingInsights(p);
    const today = businessTodayIso();

    const insightText = (i: Insight) => {
        const values: Record<string, string | number> = { ...i.values };
        if ("amount" in i.values) values.amount = isolate(money(i.values.amount));
        if ("percent" in i.values) values.percent = isolate(i.values.percent);
        return t(i.key, values);
    };

    const noteText = (row: PortfolioUnitRow): string => {
        switch (row.note) {
            case "READY_TO_LEASE": return t("note.READY_TO_LEASE");
            case "UNDER_MAINTENANCE": return t("note.UNDER_MAINTENANCE");
            case "BOOKING": return row.noteDate ? t("note.BOOKING", { date: isolate(fmtIsoDate(row.noteDate, locale)) }) : t("note.BOOKING_UNDATED");
            case "RENEWAL_BOOKED": return t("note.RENEWAL_BOOKED", { date: isolate(fmtIsoDate(row.noteDate, locale)) });
            case "NEXT_CONTRACT": return t("note.NEXT_CONTRACT", { date: isolate(fmtIsoDate(row.noteDate, locale)) });
            case "LEAVING": return row.noteDate ? t("note.LEAVING", { date: isolate(fmtIsoDate(row.noteDate, locale)) }) : "";
            case "EXPIRING": return row.noteDate ? t("note.EXPIRING", { days: Math.max(0, daysBetween(today, row.noteDate)) }) : "";
            default: return "";
        }
    };

    const from = units && units.totalElements > 0 ? units.page * units.size + 1 : 0;
    const to = units ? Math.min(units.totalElements, (units.page + 1) * units.size) : 0;
    const card = "bg-surface border border-border rounded-[var(--radius-lg)] shadow-[var(--shadow-sm)]";

    return (
        <section data-testid="portfolio-unit-details" aria-labelledby="portfolio-details-title" className="flex flex-col gap-4">
            <div className="rounded-[var(--radius-lg)] bg-[var(--ink-900)] text-white px-5 py-3.5 flex flex-wrap items-center justify-between gap-x-6 gap-y-2 shadow-[var(--shadow)]">
                <h2 id="portfolio-details-title" className="font-serif text-[18px] font-semibold text-white! m-0 min-w-0 truncate">
                    {t("unitDetails", { name })}
                </h2>
                <dl className="flex flex-wrap items-center gap-x-5 gap-y-1 text-[12.5px]" data-testid="portfolio-band">
                    {([["totalUnits", p.totalUnits], ["occupied", p.occupiedUnits], ["vacant", p.vacantUnits], ["reserved", p.reservedUnits]] as const).map(([k, v], i) => (
                        <div key={k} className={cn("flex items-baseline gap-1.5", i > 0 && "sm:border-s sm:border-white/20 sm:ps-5")}>
                            <dt className="text-white/65">{t(k)}</dt>
                            <dd className="font-semibold text-[var(--gold-400)] tabular-nums"><bdi dir="ltr">{v}</bdi></dd>
                        </div>
                    ))}
                </dl>
            </div>

            <div className="grid gap-4 lg:grid-cols-[280px_minmax(0,1fr)] min-[1500px]:grid-cols-[270px_minmax(0,1fr)_290px] items-start">
                {/* (a) Overview and the month's collection */}
                <div className="flex flex-col gap-4">
                    <div className={cn(card, "p-4")} data-testid="portfolio-overview">
                        <h3 className="text-[13px] font-semibold text-foreground mb-3">{t("overview")}</h3>
                        <div className="flex items-center gap-4">
                            <Donut counts={counts} centre={`${Math.round(p.occupancyRate)}%`} caption={t("status.OCCUPIED")} />
                            <ul className="flex-1 min-w-0 space-y-2 text-[12px]">
                                {(["OCCUPIED", "VACANT", "RESERVED", "MAINTENANCE"] as UnitOccupancy[])
                                    .filter(s => s !== "MAINTENANCE" || counts[s] > 0)
                                    .map(s => (
                                        <li key={s} className="flex items-center justify-between gap-2" data-testid={`portfolio-legend-${s.toLowerCase()}`}>
                                            <span className="flex items-center gap-1.5 min-w-0">
                                                <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ background: SLICE[s] }} aria-hidden />
                                                <span className="truncate text-[var(--ink-600)]">{t(`status.${s}`)}</span>
                                            </span>
                                            <span className="font-semibold tabular-nums text-foreground"><bdi dir="ltr">{counts[s]}</bdi></span>
                                        </li>
                                    ))}
                            </ul>
                        </div>
                    </div>
                    <div className={cn(card, "p-4")} data-testid="portfolio-collection">
                        <h3 className="text-[13px] font-semibold text-foreground mb-2">{t("monthlyCollection")}</h3>
                        <p className="text-[18px] font-semibold text-foreground">
                            <bdi dir="ltr">{money(p.collectedThisMonth)}</bdi>
                            <span className="text-[13px] font-medium text-[var(--ink-500)]"> / <bdi dir="ltr">{money(p.dueThisMonth)}</bdi></span>
                        </p>
                        <div className="h-2 mt-2.5 rounded-full bg-[var(--ink-100)] overflow-hidden" aria-hidden>
                            <div className="h-full rounded-full bg-[var(--green-600)]" style={{ width: `${Math.min(100, collectedPct ?? 0)}%` }} />
                        </div>
                        <div className="flex items-center justify-between mt-2 text-[11.5px] text-[var(--ink-500)]">
                            <span>{collectedPct == null ? t("nothingDue") : t("collectedPct", { percent: isolate(collectedPct) })}</span>
                            {p.pendingThisMonth > 0 && <span>{t("pendingLine", { amount: isolate(money(p.pendingThisMonth)) })}</span>}
                        </div>
                    </div>
                </div>

                {/* (b) The unit table */}
                <div className={cn(card, "min-w-0 overflow-hidden")} data-testid="portfolio-unit-table">
                    {failed ? (
                        <p className="p-6 text-[13px] text-error" data-testid="portfolio-units-failed">{t("loadFailed")}</p>
                    ) : !units ? (
                        <div className="flex items-center gap-2 py-16 justify-center text-[13px] text-[var(--ink-500)]"><Loader2 size={15} className="animate-spin" />{t("loading")}</div>
                    ) : (
                        <>
                            <div className="overflow-x-auto thinscroll">
                                <table className="w-full min-w-[720px] text-[12.5px]">
                                    <thead>
                                        <tr className="bg-[var(--sand-50)] text-[var(--ink-500)] text-[11px] uppercase tracking-wider">
                                            <th className="text-start font-semibold px-4 py-2.5">{t("col.unit")}</th>
                                            {hasTowers && <th className="text-start font-semibold px-3 py-2.5">{t("col.tower")}</th>}
                                            <th className="text-start font-semibold px-3 py-2.5">{t("col.floor")}</th>
                                            <th className="text-start font-semibold px-3 py-2.5">{t("col.status")}</th>
                                            <th className="text-start font-semibold px-3 py-2.5">{t("col.tenant")}</th>
                                            <th className="text-start font-semibold px-3 py-2.5">{t("col.expiry")}</th>
                                            <th className="text-end font-semibold px-3 py-2.5">{t("col.rent")}</th>
                                            <th className="text-start font-semibold px-4 py-2.5">{t("col.notes")}</th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        {units.content.length === 0 ? (
                                            <tr><td colSpan={hasTowers ? 8 : 7} className="px-4 py-10 text-center text-[var(--ink-500)]" data-testid="portfolio-units-empty">{t("noUnits")}</td></tr>
                                        ) : units.content.map(row => {
                                            const tenant = (locale === "ar" ? row.tenantNameAr || row.tenantNameEn : row.tenantNameEn || row.tenantNameAr) ?? null;
                                            return (
                                                <tr key={row.unitId} data-testid={`portfolio-unit-row-${row.unitId}`} data-status={row.status}
                                                    className="border-t border-border hover:bg-[var(--sand-50)]/70">
                                                    <td className="px-4 py-2.5 font-semibold text-foreground whitespace-nowrap">
                                                        {row.contractId ? (
                                                            <Link href={`/dashboard/leases/${row.contractId}`} className="hover:text-[var(--gold-700)] hover:underline" data-testid={`portfolio-unit-contract-${row.unitId}`}>
                                                                <bdi dir="ltr">{row.unitNumber}</bdi>
                                                            </Link>
                                                        ) : <bdi dir="ltr">{row.unitNumber}</bdi>}
                                                    </td>
                                                    {hasTowers && <td className="px-3 py-2.5 text-[var(--ink-600)] whitespace-nowrap">{row.buildingId ? propertyName({ nameEn: row.buildingNameEn, nameAr: row.buildingNameAr }, locale) : "—"}</td>}
                                                    <td className="px-3 py-2.5 text-[var(--ink-600)]"><bdi dir="ltr">{row.floor || "—"}</bdi></td>
                                                    <td className="px-3 py-2.5">
                                                        <span className={cn("pill", PILL[row.status])} data-testid={`portfolio-unit-status-${row.unitId}`}>
                                                            <span className="dot" aria-hidden />{t(`status.${row.status}`)}
                                                        </span>
                                                    </td>
                                                    <td className="px-3 py-2.5 text-foreground max-w-[200px] truncate" title={tenant ?? undefined}>{tenant ?? <span className="text-[var(--ink-400)]">—</span>}</td>
                                                    <td className="px-3 py-2.5 text-[var(--ink-600)] whitespace-nowrap"><bdi dir="ltr">{row.contractEnd ? fmtIsoDate(row.contractEnd, locale) : "—"}</bdi></td>
                                                    <td className="px-3 py-2.5 text-end tabular-nums text-foreground whitespace-nowrap"><bdi dir="ltr">{row.monthlyRent != null ? fmtAmount(row.monthlyRent) : "—"}</bdi></td>
                                                    <td className={cn("px-4 py-2.5 whitespace-nowrap text-[12px]",
                                                        row.note === "EXPIRING" || row.note === "LEAVING" ? "text-[var(--amber-600)] font-medium"
                                                            : row.note === "READY_TO_LEASE" ? "text-[var(--green-600)]" : "text-[var(--ink-500)]")}>
                                                        {noteText(row)}
                                                    </td>
                                                </tr>
                                            );
                                        })}
                                    </tbody>
                                </table>
                            </div>
                            <div className="flex flex-wrap items-center justify-between gap-2 px-4 py-3 border-t border-border text-[12px] text-[var(--ink-500)]">
                                <span data-testid="portfolio-showing">{t("showing", { from: isolate(from), to: isolate(to), total: isolate(units.totalElements) })}</span>
                                {units.totalPages > 1 && (
                                    <nav className="flex items-center gap-1.5" aria-label={t("pagination")}>
                                        <button type="button" data-testid="portfolio-prev" disabled={units.page <= 0} onClick={() => onPage(units.page - 1)}
                                            className="inline-flex items-center gap-1 h-8 px-2.5 rounded-[var(--radius-sm)] border border-border bg-surface hover:bg-[var(--sand-50)] disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer">
                                            <ChevronLeft size={14} className="rtl:rotate-180" aria-hidden /> {t("prev")}
                                        </button>
                                        <span className="px-2 tabular-nums" data-testid="portfolio-page">{t("pageOf", { page: isolate(units.page + 1), pages: isolate(units.totalPages) })}</span>
                                        <button type="button" data-testid="portfolio-next" disabled={units.page + 1 >= units.totalPages} onClick={() => onPage(units.page + 1)}
                                            className="inline-flex items-center gap-1 h-8 px-2.5 rounded-[var(--radius-sm)] border border-border bg-surface hover:bg-[var(--sand-50)] disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer">
                                            {t("next")} <ChevronRight size={14} className="rtl:rotate-180" aria-hidden />
                                        </button>
                                    </nav>
                                )}
                            </div>
                        </>
                    )}
                </div>

                {/* (c) Key insights */}
                <div className={cn(card, "p-4 lg:col-span-2 min-[1500px]:col-span-1")} data-testid="portfolio-insights">
                    <h3 className="text-[13px] font-semibold text-foreground mb-3">{t("keyInsights")}</h3>
                    <ul className="grid gap-2.5 sm:grid-cols-2 min-[1500px]:grid-cols-1">
                        {insights.map(i => {
                            const Icon = i.id === "collection" ? (i.tone === "bad" ? TrendingDown : i.tone === "good" ? TrendingUp : Wallet) : INSIGHT_ICON[i.id];
                            const body = <span className="text-[12.5px] leading-snug text-foreground">{insightText(i)}</span>;
                            return (
                                <li key={i.id} data-testid={`portfolio-insight-${i.id}`} className="flex items-start gap-2.5">
                                    <span className={cn("shrink-0 grid place-items-center w-7 h-7 rounded-full", TONE[i.tone])} aria-hidden><Icon size={14} /></span>
                                    {i.id === "overdue" && i.tone === "bad" ? (
                                        <Link href={`/dashboard/collections?tab=overdue&propertyId=${p.id}`} className="pt-1 hover:underline">{body}</Link>
                                    ) : <span className="pt-1">{body}</span>}
                                </li>
                            );
                        })}
                    </ul>
                    {canOpenProperty && (
                        <Link href={`/dashboard/properties/${p.id}`} data-testid="portfolio-view-report"
                            className="mt-4 w-full inline-flex items-center justify-center gap-2 h-9 rounded-[var(--radius)] border border-[var(--ink-900)] text-[var(--ink-900)] text-[12.5px] font-semibold hover:bg-[var(--ink-900)] hover:text-white transition-colors">
                            {t("viewReport")} <ArrowRight size={13} className="rtl:rotate-180" aria-hidden />
                        </Link>
                    )}
                </div>
            </div>
        </section>
    );
}

