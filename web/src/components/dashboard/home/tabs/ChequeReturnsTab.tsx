"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, Banknote, Building2, Calendar, Clock, HandCoins, Hourglass, Receipt, Scale } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { formatCurrencyCompact, formatDate } from "@/lib/format";
import { isAbortError } from "@/lib/api/abort";
import { businessTodayIso } from "@/lib/businessDate";
import { fetchChequeReturns, type AgeBucket, type DashboardChequeReturns } from "@/lib/api/homeTabs";
import { followUpTone, yearRange } from "@/lib/dashboard/brief";
import SectionCard, { barLinkClass, tableClass, tdClass, thClass } from "../SectionCard";
import { BuildingCell, CardState, KpiCard, num } from "./shared";

const money = (v: number) => <bdi dir="ltr">{formatCurrencyCompact(v)}</bdi>;
const totalTr = "font-semibold bg-[var(--sand-100)]/60";

/**
 * Home › Cheque returns (client meeting, 16 Dec 2026): the returned cheques of a year (`GET /dashboard/cheque-returns`):
 * opening, returned, collected and outstanding, the outstanding by age from the bounce day, by follow-up status and
 * per building, with the way to the Returned list.
 */
export default function ChequeReturnsTab({ canOpenProperty, canOpenCheques }: { canOpenProperty: boolean; canOpenCheques: boolean }) {
    const t = useTranslations("HomeTabs");
    const locale = useLocale();
    const Arrow = locale === "ar" ? ArrowLeft : ArrowRight;
    const thisYear = Number(businessTodayIso().slice(0, 4));
    const [year, setYear] = useState(thisYear);
    // The answer is kept with its year, so another year reads as loading until its own answer lands.
    const [answer, setAnswer] = useState<{ year: number; value: DashboardChequeReturns | "failed" } | null>(null);
    const data = answer?.year === year ? answer.value : null;

    useEffect(() => {
        const ctl = new AbortController();
        const { from, to } = yearRange(year);
        fetchChequeReturns(from, to, ctl.signal)
            .then(value => setAnswer({ year, value }))
            .catch(err => { if (!isAbortError(err)) setAnswer({ year, value: "failed" }); });
        return () => ctl.abort();
    }, [year]);

    const returnedLink = (where: string) => canOpenCheques ? (
        <Link href="/dashboard/collections?tab=returned" className={barLinkClass} data-testid={`cheque-returns-link-${where}`}>
            {t("viewReturned")} <Arrow size={13} aria-hidden />
        </Link>
    ) : undefined;

    return (
        <div className="flex flex-col gap-4" data-testid="cheque-returns">
            <div className="flex flex-wrap items-center justify-between gap-2">
                <label className="relative flex items-center h-8 ps-3 pe-2 gap-1.5 text-[12.5px] font-medium border border-border rounded-[var(--radius)] bg-surface shadow-[var(--shadow-sm)]">
                    <Calendar size={14} className="text-[var(--gold-600)]" aria-hidden />
                    <span className="sr-only">{t("year")}</span>
                    <select data-testid="cheque-returns-year" value={year} onChange={e => setYear(Number(e.target.value))}
                        className="bg-transparent pe-1 text-[12.5px] font-semibold text-foreground focus:outline-none cursor-pointer">
                        {[0, 1, 2, 3, 4].map(d => <option key={d} value={thisYear - d}>{thisYear - d}</option>)}
                    </select>
                </label>
                {data && data !== "failed" && (
                    <span className="text-[11.5px] text-[var(--ink-500)]">{t("asOf", { date: formatDate(data.asOf) })}</span>
                )}
            </div>

            {data === null || data === "failed" ? (
                <section className="bg-surface border border-border rounded-[var(--radius-lg)]">
                    <CardState state={data === null ? "loading" : "failed"} testId="cheque-returns-state" />
                </section>
            ) : (
                <>
                    <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3" data-testid="cheque-returns-kpis">
                        <KpiCard testId="cr-kpi-opening" icon={Hourglass} label={t("opening")} value={money(data.totals.openingAmount)}
                            sub={t("openingSub", { count: data.totals.openingCount, date: formatDate(data.from) })} />
                        <KpiCard testId="cr-kpi-returned" icon={Receipt} tone="red" label={t("returnedInYear", { year })} value={money(data.totals.returnedAmount)}
                            sub={t("returnedCount", { count: data.totals.returnedCount })} />
                        <KpiCard testId="cr-kpi-collected" icon={HandCoins} tone="green" label={t("collected")} value={money(data.totals.collectedAmount)}
                            sub={t("collectedSub")} />
                        <KpiCard testId="cr-kpi-outstanding" icon={Banknote} tone="amber" label={t("outstanding")} value={money(data.totals.outstandingAmount)}
                            sub={t("outstandingSub", { count: data.totals.outstandingCount, legal: data.totals.legalCases })} />
                    </div>

                    <div className="grid gap-4 xl:grid-cols-2">
                        <SectionCard testId="cr-ageing" icon={Clock} title={t("ageingTitle")} help={t("ageingHelp")} bodyClassName="p-0">
                            <table className={tableClass} data-testid="cr-ageing-table">
                                <thead><tr>
                                    <th className={thClass}>{t("colAge")}</th>
                                    <th className={thClass}>{t("colCheques")}</th>
                                    <th className={thClass}>{t("colOutstanding")}</th>
                                </tr></thead>
                                <tbody>
                                    {([["d0to30", data.totals.ageing.d0to30], ["d31to60", data.totals.ageing.d31to60],
                                        ["d61to90", data.totals.ageing.d61to90], ["d90plus", data.totals.ageing.d90plus]] as [string, AgeBucket][]).map(([key, b]) => (
                                        <tr key={key} data-testid={`cr-age-${key}`}>
                                            <td className={tdClass}>{t(`age.${key}`)}</td>
                                            <td className={tdClass}>{num(b.count)}</td>
                                            <td className={tdClass}>{money(b.amount)}</td>
                                        </tr>
                                    ))}
                                    <tr className={totalTr}>
                                        <td className={tdClass}>{t("total")}</td>
                                        <td className={tdClass}>{num(data.totals.outstandingCount)}</td>
                                        <td className={tdClass}>{money(data.totals.outstandingAmount)}</td>
                                    </tr>
                                </tbody>
                            </table>
                        </SectionCard>

                        <SectionCard testId="cr-status" icon={Scale} title={t("byStatusTitle")} help={t("byStatusHelp")} bodyClassName="p-0" action={returnedLink("status")}>
                            {data.byStatus.length === 0 ? <CardState state="empty" empty={t("noOutstandingReturns")} testId="cr-status-empty" /> : (
                                <table className={tableClass} data-testid="cr-status-table">
                                    <thead><tr>
                                        <th className={thClass}>{t("colStatus")}</th>
                                        <th className={thClass}>{t("colCheques")}</th>
                                        <th className={thClass}>{t("colOutstanding")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {data.byStatus.map(s => (
                                            <tr key={s.status}>
                                                <td className={cn(tdClass, "font-semibold", followUpTone(s.status))}>{t(`followUpStatus.${s.status}`)}</td>
                                                <td className={tdClass}>{num(s.count)}</td>
                                                <td className={tdClass}>{money(s.amount)}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            )}
                        </SectionCard>
                    </div>

                    <SectionCard testId="cr-buildings" icon={Building2} title={t("crBuildingsTitle", { year })} bodyClassName="p-0" action={returnedLink("buildings")}>
                        {data.buildings.length === 0 ? <CardState state="empty" empty={t("noReturnsInYear", { year })} testId="cr-buildings-empty" /> : (
                            <div className="overflow-x-auto">
                                <table className={tableClass} data-testid="cr-buildings-table">
                                    <thead><tr>
                                        <th className={thClass}>{t("colBuilding")}</th>
                                        <th className={thClass}>{t("opening")}</th>
                                        <th className={thClass}>{t("colReturned")}</th>
                                        <th className={thClass}>{t("collected")}</th>
                                        <th className={thClass}>{t("outstanding")}</th>
                                        <th className={thClass}>{t("colOver90")}</th>
                                        <th className={thClass}>{t("colLegal")}</th>
                                        <th className={thClass}>{t("colStatus")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {data.buildings.map(b => (
                                            <tr key={b.propertyId} data-testid={`cr-row-${b.propertyId}`}>
                                                <BuildingCell id={b.propertyId} nameEn={b.nameEn} nameAr={b.nameAr} locale={locale} canOpen={canOpenProperty} />
                                                <td className={tdClass}>{money(b.figures.openingAmount)}</td>
                                                <td className={tdClass}>{money(b.figures.returnedAmount)} <span className="text-[var(--ink-500)]">({num(b.figures.returnedCount)})</span></td>
                                                <td className={tdClass}>{money(b.figures.collectedAmount)}</td>
                                                <td className={cn(tdClass, "font-semibold")}>{money(b.figures.outstandingAmount)} <span className="text-[var(--ink-500)] font-normal">({num(b.figures.outstandingCount)})</span></td>
                                                <td className={tdClass}>{money(b.figures.ageing.d90plus.amount)}</td>
                                                <td className={tdClass}>{num(b.figures.legalCases)}</td>
                                                <td className={cn(tdClass, "font-semibold", followUpTone(b.figures.status))}>
                                                    {b.figures.status ? t(`followUpStatus.${b.figures.status}`) : "—"}
                                                </td>
                                            </tr>
                                        ))}
                                        <tr className={totalTr}>
                                            <td className={tdClass}>{t("total")}</td>
                                            <td className={tdClass}>{money(data.totals.openingAmount)}</td>
                                            <td className={tdClass}>{money(data.totals.returnedAmount)} ({num(data.totals.returnedCount)})</td>
                                            <td className={tdClass}>{money(data.totals.collectedAmount)}</td>
                                            <td className={tdClass}>{money(data.totals.outstandingAmount)} ({num(data.totals.outstandingCount)})</td>
                                            <td className={tdClass}>{money(data.totals.ageing.d90plus.amount)}</td>
                                            <td className={tdClass}>{num(data.totals.legalCases)}</td>
                                            <td className={tdClass}>—</td>
                                        </tr>
                                    </tbody>
                                </table>
                            </div>
                        )}
                        <p className="m-0 px-3 py-1.5 text-[11px] text-[var(--ink-500)] border-t border-border">{t("rollForward")}</p>
                    </SectionCard>
                </>
            )}
        </div>
    );
}
