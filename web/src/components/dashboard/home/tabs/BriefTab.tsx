"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import {
    ArrowLeft, ArrowRight, BellRing, Building2, CalendarClock, DoorOpen, FileWarning, Home, ListChecks, PieChart, Receipt,
} from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { formatCurrencyCompact, formatDate } from "@/lib/format";
import { isAbortError } from "@/lib/api/abort";
import { fetchBrief, type BriefRow, type DashboardBrief } from "@/lib/api/homeTabs";
import { monthLabel, pct1, percentChange, propertyName } from "@/lib/dashboard/portfolio";
import { followUpTone, noticeStatus, pointsChange, vacancyStatus } from "@/lib/dashboard/brief";
import SectionCard, { barLinkClass, tableClass, tdClass, thClass } from "../SectionCard";
import { BuildingCell, CardState, KpiCard, num, signed } from "./shared";

const VACANCY_TONE = {
    EXCELLENT: "text-[var(--green-600)]",
    HEALTHY: "text-[var(--teal-600)]",
    NORMAL: "text-[var(--ink-700)]",
    ATTENTION: "text-[var(--amber-600)]",
} as const;

const NOTICE_TONE = {
    IMMEDIATE: "text-[var(--red-600)]",
    HIGH: "text-[var(--red-600)]",
    ACTION_NEEDED: "text-[var(--amber-600)]",
    FOLLOW_UP: "text-[var(--ink-700)]",
} as const;

const totalTr = "font-semibold bg-[var(--sand-100)]/60";

/**
 * Home › Brief (client mock-up, 17 Dec 2026): headline figures against the first of the month, then six sections,
 * one row per building: units, vacancy, renewals / expired / legal, cheque returns, today's contracts, renewal
 * notices. Everything is `GET /dashboard/brief`, one read.
 */
export default function BriefTab({ canOpenProperty, canOpenCheques, canOpenActivities }: {
    canOpenProperty: boolean;
    canOpenCheques: boolean;
    canOpenActivities: boolean;
}) {
    const t = useTranslations("HomeTabs");
    const locale = useLocale();
    const Arrow = locale === "ar" ? ArrowLeft : ArrowRight;
    const [data, setData] = useState<DashboardBrief | null | "failed">(null);

    useEffect(() => {
        const ctl = new AbortController();
        fetchBrief(ctl.signal).then(setData).catch(err => { if (!isAbortError(err)) setData("failed"); });
        return () => ctl.abort();
    }, []);

    if (data === null || data === "failed") {
        return (
            <section data-testid="brief-pending" className="bg-surface border border-border rounded-[var(--radius-lg)]">
                <CardState state={data === null ? "loading" : "failed"} testId="brief-state" />
            </section>
        );
    }

    const k = data.kpis;
    const since = formatDate(data.monthStart);
    const name = (r: BriefRow) => propertyName(r, locale);
    const rows = data.buildings;
    const tot = data.totals;
    const noBuildings = rows.length === 0;
    const building = (r: BriefRow) => (
        <BuildingCell id={r.propertyId} nameEn={r.nameEn} nameAr={r.nameAr} locale={locale} canOpen={canOpenProperty} />
    );
    const occupiedDelta = signed(percentChange(k.occupiedUnits, k.occupiedAtMonthStart), "%");
    const vacancyDelta = signed(pointsChange(k.vacancyRate, k.vacancyRateAtMonthStart), "%");
    const chequeDelta = signed(percentChange(k.chequeOutstanding, k.chequeOutstandingAtMonthStart), "%");
    const maxUnits = Math.max(1, ...rows.map(r => r.totalUnits));
    const chequeRows = rows.filter(r => r.chequeReturnsOpen > 0);
    const dailyRows = rows.filter(r => r.renewalsPostedToday + r.newContractsToday + r.draftsOpenToday > 0);
    const noticeRows = rows.filter(r => r.noticesDue > 0 || r.expiredContracts > 0);
    const upcomingRows = rows.filter(r => r.upcomingNotices > 0);
    const actions = (r: BriefRow) => r.renewalsPendingTotal + r.expiredContracts + r.legalCases;

    return (
        <div className="flex flex-col gap-4" data-testid="brief">
            <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3" data-testid="brief-kpis">
                <KpiCard testId="brief-kpi-units" icon={Building2} label={t("kpiUnits")}
                    value={<>{num(k.totalUnits)} <span className="text-[13px] font-sans font-medium text-[var(--ink-500)]">{t("units")}</span></>}
                    sub={t("buildingsCount", { count: k.buildings })} />
                <KpiCard testId="brief-kpi-occupied" icon={Home} tone="green" label={t("kpiOccupied")}
                    value={num(k.occupiedUnits)}
                    sub={t("occupancyLine", { rate: pct1(k.occupancyRate) })}
                    delta={occupiedDelta && { ...occupiedDelta, title: t("vsMonthStart", { date: since }) }} deltaGood="up" />
                <KpiCard testId="brief-kpi-vacant" icon={DoorOpen} tone="amber" label={t("kpiVacant")}
                    value={num(k.vacantUnits)}
                    sub={t("vacancyLine", { rate: pct1(k.vacancyRate) })}
                    delta={vacancyDelta && { ...vacancyDelta, title: t("vsMonthStartPoints", { date: since }) }} deltaGood="down" />
                <KpiCard testId="brief-kpi-cheques" icon={Receipt} tone="red" label={t("kpiCheques")}
                    value={<bdi dir="ltr">{formatCurrencyCompact(k.chequeOutstanding)}</bdi>}
                    sub={t("returnedCount", { count: k.chequeOutstandingCount })}
                    delta={chequeDelta && { ...chequeDelta, title: t("vsMonthStart", { date: since }) }} deltaGood="down" />
            </div>

            <div className="grid gap-4 xl:grid-cols-2">
                {/* 1. Buildings & unit status: the table, then a bar per building (side by side only on very wide screens). */}
                <SectionCard testId="brief-units" icon={Building2} title={t("s1Title")} bodyClassName="p-0">
                    {noBuildings ? <CardState state="empty" empty={t("noBuildings")} /> : (
                        <div className="grid gap-0 2xl:grid-cols-[minmax(0,1fr)_minmax(0,1fr)]">
                            <div className="overflow-x-auto">
                                <table className={tableClass} data-testid="brief-units-table">
                                    <thead><tr>
                                        <th className={thClass}>{t("colBuilding")}</th>
                                        <th className={thClass}>{t("colTotalUnits")}</th>
                                        <th className={thClass}>{t("colOccupied")}</th>
                                        <th className={thClass}>{t("colVacant")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {rows.map(r => (
                                            <tr key={r.propertyId}>
                                                {building(r)}
                                                <td className={tdClass}>{num(r.totalUnits)}</td>
                                                <td className={tdClass}>{num(r.occupiedUnits)}</td>
                                                <td className={tdClass}>{num(r.vacantUnits)}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            </div>
                            <figure className="p-3 m-0 border-t border-border 2xl:border-t-0" aria-label={t("s1Chart")}>
                                <div className="flex gap-3 text-[11px] text-[var(--ink-600)] mb-2" aria-hidden>
                                    <span className="inline-flex items-center gap-1"><span className="w-2.5 h-2.5 rounded-sm bg-[var(--green-600)]" />{t("colOccupied")}</span>
                                    <span className="inline-flex items-center gap-1"><span className="w-2.5 h-2.5 rounded-sm bg-[var(--amber-600)]" />{t("colVacant")}</span>
                                    <span className="inline-flex items-center gap-1"><span className="w-2.5 h-2.5 rounded-sm bg-[var(--sand-200)]" />{t("s1ChartOther")}</span>
                                </div>
                                {/* One row per building: occupied and vacant stacked, the bar's full length being its total
                                    units. Names sit beside the bar so they are never cut to "S…". */}
                                <div className="grid gap-1.5" data-testid="brief-units-chart">
                                    {rows.map(r => {
                                        const pct = (v: number) => `${(v / maxUnits) * 100}%`;
                                        const other = Math.max(0, r.totalUnits - r.occupiedUnits - r.vacantUnits);
                                        return (
                                            <div key={r.propertyId} className="grid grid-cols-[minmax(0,9rem)_minmax(0,1fr)_2.5rem] items-center gap-2 text-[11px]"
                                                title={`${name(r)}: ${r.totalUnits} / ${r.occupiedUnits} / ${r.vacantUnits}`}>
                                                <span className="truncate text-[var(--ink-600)]">{name(r)}</span>
                                                <span className="flex h-3 rounded-sm bg-[var(--sand-100)] overflow-hidden">
                                                    <span className="h-full bg-[var(--green-600)]" style={{ width: pct(r.occupiedUnits) }} />
                                                    <span className="h-full bg-[var(--amber-600)]" style={{ width: pct(r.vacantUnits) }} />
                                                    <span className="h-full bg-[var(--sand-200)]" style={{ width: pct(other) }} />
                                                </span>
                                                <span className="text-end tabular-nums text-[var(--ink-700)]">{num(r.totalUnits)}</span>
                                            </div>
                                        );
                                    })}
                                </div>
                            </figure>
                        </div>
                    )}
                </SectionCard>

                {/* 2. Building-wise vacancy summary, with the status band of each. */}
                <SectionCard testId="brief-vacancy" icon={PieChart} title={t("s2Title")} help={t("s2Help")} bodyClassName="p-0">
                    {noBuildings ? <CardState state="empty" empty={t("noBuildings")} /> : (
                        <div className="overflow-x-auto">
                            <table className={tableClass} data-testid="brief-vacancy-table">
                                <thead><tr>
                                    <th className={thClass}>{t("colBuilding")}</th>
                                    <th className={thClass}>{t("colTotalUnits")}</th>
                                    <th className={thClass}>{t("colVacantUnits")}</th>
                                    <th className={thClass}>{t("colVacancy")}</th>
                                    <th className={thClass}>{t("colStatus")}</th>
                                </tr></thead>
                                <tbody>
                                    {rows.map(r => {
                                        const st = vacancyStatus(r.vacancyRate);
                                        return (
                                            <tr key={r.propertyId}>
                                                {building(r)}
                                                <td className={tdClass}>{num(r.totalUnits)}</td>
                                                <td className={tdClass}>{num(r.vacantUnits)}</td>
                                                <td className={tdClass}><bdi dir="ltr">{pct1(r.vacancyRate)}</bdi></td>
                                                <td className={cn(tdClass, "font-semibold", VACANCY_TONE[st])} data-testid={`vacancy-status-${r.propertyId}`}>{t(`vacancyStatus.${st}`)}</td>
                                            </tr>
                                        );
                                    })}
                                    <tr className={totalTr}>
                                        <td className={tdClass}>{t("total")}</td>
                                        <td className={tdClass}>{num(tot.totalUnits)}</td>
                                        <td className={tdClass}>{num(tot.vacantUnits)}</td>
                                        <td className={tdClass}><bdi dir="ltr">{pct1(tot.vacancyRate)}</bdi></td>
                                        <td className={tdClass}>—</td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>
                    )}
                </SectionCard>

                {/* 3. Renewals pending (by the month they end), expired contracts and legal cases. */}
                <SectionCard testId="brief-actions" icon={FileWarning} title={t("s3Title")} help={t("s3Help")} bodyClassName="p-0">
                    {noBuildings ? <CardState state="empty" empty={t("noBuildings")} /> : (
                        <div className="overflow-x-auto">
                            <table className={tableClass} data-testid="brief-actions-table">
                                <thead><tr>
                                    <th className={thClass}>{t("colBuilding")}</th>
                                    {data.months.map(m => <th key={m} className={thClass} title={t("renewalPendingIn", { month: monthLabel(m, locale) })}>{monthLabel(m, locale)}</th>)}
                                    <th className={thClass}>{t("colRenewalPending")}</th>
                                    <th className={thClass}>{t("colExpired")}</th>
                                    <th className={thClass}>{t("colLegal")}</th>
                                    <th className={thClass}>{t("colTotalActions")}</th>
                                </tr></thead>
                                <tbody>
                                    {rows.map(r => (
                                        <tr key={r.propertyId} data-testid={`brief-actions-row-${r.propertyId}`}>
                                            {building(r)}
                                            {r.renewalsPending.map((n, i) => <td key={i} className={cn(tdClass, "text-[var(--ink-600)]")}>{num(n)}</td>)}
                                            <td className={tdClass}>{num(r.renewalsPendingTotal)}</td>
                                            <td className={tdClass}>{num(r.expiredContracts)}</td>
                                            <td className={tdClass}>{num(r.legalCases)}</td>
                                            <td className={cn(tdClass, "font-semibold")}>{num(actions(r))}</td>
                                        </tr>
                                    ))}
                                    <tr className={totalTr} data-testid="brief-actions-total">
                                        <td className={tdClass}>{t("total")}</td>
                                        {tot.renewalsPending.map((n, i) => <td key={i} className={tdClass}>{num(n)}</td>)}
                                        <td className={tdClass}>{num(tot.renewalsPendingTotal)}</td>
                                        <td className={tdClass}>{num(tot.expiredContracts)}</td>
                                        <td className={tdClass}>{num(tot.legalCases)}</td>
                                        <td className={tdClass}>{num(actions(tot))}</td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>
                    )}
                </SectionCard>

                {/* 4. Returned cheques outstanding, with the most urgent follow-up status of each building. */}
                <SectionCard testId="brief-cheques" icon={Receipt} title={t("s4Title")} help={t("s4Help")} bodyClassName="p-0"
                    action={canOpenCheques ? (
                        <Link href="/dashboard/collections?tab=returned" className={barLinkClass} data-testid="brief-cheques-link">
                            {t("viewReturned")} <Arrow size={13} aria-hidden />
                        </Link>
                    ) : undefined}>
                    {chequeRows.length === 0 ? <CardState state="empty" empty={t("noChequeReturns")} testId="brief-cheques-empty" /> : (
                        <div className="overflow-x-auto">
                            <table className={tableClass} data-testid="brief-cheques-table">
                                <thead><tr>
                                    <th className={thClass}>{t("colBuilding")}</th>
                                    <th className={thClass}>{t("colReturnedCheques")}</th>
                                    <th className={thClass}>{t("colOutstanding")}</th>
                                    <th className={thClass}>{t("colStatus")}</th>
                                </tr></thead>
                                <tbody>
                                    {chequeRows.map(r => (
                                        <tr key={r.propertyId}>
                                            {building(r)}
                                            <td className={tdClass}>{num(r.chequeReturnsOpen)}</td>
                                            <td className={tdClass}><bdi dir="ltr">{formatCurrencyCompact(r.chequeOutstanding)}</bdi></td>
                                            <td className={cn(tdClass, "font-semibold", followUpTone(r.chequeStatus))} data-testid={`cheque-status-${r.propertyId}`}>
                                                {r.chequeStatus ? t(`followUpStatus.${r.chequeStatus}`) : "—"}
                                            </td>
                                        </tr>
                                    ))}
                                    <tr className={totalTr}>
                                        <td className={tdClass}>{t("total")}</td>
                                        <td className={tdClass}>{num(tot.chequeReturnsOpen)}</td>
                                        <td className={tdClass}><bdi dir="ltr">{formatCurrencyCompact(tot.chequeOutstanding)}</bdi></td>
                                        <td className={tdClass}>{t("activeCount", { count: tot.chequeReturnsOpen })}</td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>
                    )}
                </SectionCard>

                {/* 5. Today's contracts: renewals and new contracts posted, drafts still open. */}
                <SectionCard testId="brief-daily" icon={ListChecks} title={t("s5Title", { date: formatDate(data.today) })} help={t("s5Help")} bodyClassName="p-0"
                    action={canOpenActivities ? (
                        <Link href="/dashboard/activities" className={barLinkClass} data-testid="brief-daily-link">
                            {t("viewAll")} <Arrow size={13} aria-hidden />
                        </Link>
                    ) : undefined}>
                    {dailyRows.length === 0 ? <CardState state="empty" empty={t("noActivityToday")} testId="brief-daily-empty" /> : (
                        <div className="overflow-x-auto">
                            <table className={tableClass} data-testid="brief-daily-table">
                                <thead><tr>
                                    <th className={thClass}>{t("colBuilding")}</th>
                                    <th className={thClass}>{t("colRenewalsClosed")}</th>
                                    <th className={thClass}>{t("colNewContracts")}</th>
                                    <th className={thClass}>{t("colStatus")}</th>
                                </tr></thead>
                                <tbody>
                                    {dailyRows.map(r => (
                                        <tr key={r.propertyId}>
                                            {building(r)}
                                            <td className={tdClass}>{num(r.renewalsPostedToday)}</td>
                                            <td className={tdClass}>{num(r.newContractsToday)}</td>
                                            <td className={cn(tdClass, r.draftsOpenToday > 0 ? "text-[var(--amber-600)]" : "text-[var(--green-600)]")}>
                                                {r.draftsOpenToday > 0 ? t("draftsOpen", { count: r.draftsOpenToday }) : t("completed")}
                                            </td>
                                        </tr>
                                    ))}
                                    <tr className={totalTr}>
                                        <td className={tdClass}>{t("totalToday")}</td>
                                        <td className={tdClass}>{num(tot.renewalsPostedToday)}</td>
                                        <td className={tdClass}>{num(tot.newContractsToday)}</td>
                                        <td className={tdClass}>{tot.draftsOpenToday > 0 ? t("draftsOpen", { count: tot.draftsOpenToday }) : t("completed")}</td>
                                    </tr>
                                </tbody>
                            </table>
                        </div>
                    )}
                </SectionCard>

                {/* 6. Renewal notices: due now (and expired contracts), and the pipeline. */}
                <SectionCard testId="brief-notices" icon={BellRing} title={t("s6Title")} help={t("s6Help", { from: data.noticeFromDays, to: data.noticeToDays })} bodyClassName="p-0">
                    <div className="grid gap-0 divide-y 2xl:divide-y-0 2xl:grid-cols-2 2xl:divide-x 2xl:rtl:divide-x-reverse divide-border">
                        <div>
                            <h3 className="m-0 px-3 py-1.5 text-[12px] font-semibold text-[var(--ink-700)]">{t("s6aTitle", { from: data.noticeToDays, to: data.noticeFromDays })}</h3>
                            {noticeRows.length === 0 ? <CardState state="empty" empty={t("noNoticesDue")} testId="brief-notices-empty" /> : (
                                <table className={tableClass} data-testid="brief-notices-table">
                                    <thead><tr>
                                        <th className={thClass}>{t("colBuilding")}</th>
                                        <th className={thClass}><bdi dir="ltr">{data.noticeToDays}-{data.noticeFromDays}</bdi> {t("days")}</th>
                                        <th className={thClass}>{t("colExpired")}</th>
                                        <th className={thClass}>{t("colStatus")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {noticeRows.map(r => {
                                            const st = noticeStatus(r);
                                            return (
                                                <tr key={r.propertyId}>
                                                    {building(r)}
                                                    <td className={tdClass}>{num(r.noticesDue)}</td>
                                                    <td className={tdClass}>{num(r.expiredContracts)}</td>
                                                    <td className={cn(tdClass, "font-semibold", NOTICE_TONE[st])} data-testid={`notice-status-${r.propertyId}`}>{t(`noticeStatus.${st}`)}</td>
                                                </tr>
                                            );
                                        })}
                                        <tr className={totalTr}>
                                            <td className={tdClass}>{t("total")}</td>
                                            <td className={tdClass}>{num(tot.noticesDue)}</td>
                                            <td className={tdClass}>{num(tot.expiredContracts)}</td>
                                            <td className={tdClass}>{t("noticesCount", { count: tot.noticesDue + tot.expiredContracts })}</td>
                                        </tr>
                                    </tbody>
                                </table>
                            )}
                        </div>
                        <div>
                            <h3 className="m-0 px-3 py-1.5 text-[12px] font-semibold text-[var(--ink-700)]">{t("s6bTitle", { days: data.upcomingDays })}</h3>
                            {upcomingRows.length === 0 ? <CardState state="empty" empty={t("noUpcomingNotices")} testId="brief-upcoming-empty" /> : (
                                <table className={tableClass} data-testid="brief-upcoming-table">
                                    <thead><tr>
                                        <th className={thClass}>{t("colBuilding")}</th>
                                        <th className={thClass}>{t("colUpcoming")}</th>
                                        <th className={thClass}>{t("colTargetRange")}</th>
                                        <th className={thClass}>{t("colStatus")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {upcomingRows.map(r => (
                                            <tr key={r.propertyId}>
                                                {building(r)}
                                                <td className={tdClass}>{t("noticesCount", { count: r.upcomingNotices })}</td>
                                                <td className={tdClass}><bdi dir="ltr">{formatDate(r.upcomingFrom)} – {formatDate(r.upcomingTo)}</bdi></td>
                                                <td className={cn(tdClass, "text-[var(--green-600)]")}>{t("onTrack")}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            )}
                        </div>
                    </div>
                    <p className="m-0 px-3 py-1.5 text-[11px] text-[var(--ink-500)] border-t border-border flex items-center gap-1">
                        <CalendarClock size={12} aria-hidden /> {t("noNoticeRecord")}
                    </p>
                </SectionCard>
            </div>
        </div>
    );
}
