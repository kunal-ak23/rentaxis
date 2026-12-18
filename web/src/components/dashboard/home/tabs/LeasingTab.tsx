"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { BellRing, Building2, CalendarCheck, ClipboardList, RefreshCcw, UserCheck, Users } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { formatDate } from "@/lib/format";
import { isAbortError } from "@/lib/api/abort";
import { businessTodayIso } from "@/lib/businessDate";
import {
    fetchRenewalActivity, fetchRenewals, type DashboardRenewalActivity, type DashboardRenewals, type RenewalCounts,
} from "@/lib/api/homeTabs";
import { activityStamp, propertyName } from "@/lib/dashboard/portfolio";
import SectionCard, { tableClass, tdClass, thClass } from "../SectionCard";
import { BuildingCell, CardState, KpiCard, num } from "./shared";

const field = "bg-surface border border-border rounded-[var(--radius)] px-2 h-8 text-[12px] focus:outline-none focus:ring-2 focus:ring-[var(--gold-500)]/30";

function CountCells({ c }: { c: RenewalCounts }) {
    return (
        <>
            <td className={tdClass}>{num(c.total)}</td>
            <td className={cn(tdClass, "text-[var(--green-600)]")}>{num(c.renewed)}</td>
            <td className={tdClass}>{num(c.drafted)}</td>
            <td className={cn(tdClass, "text-[var(--red-600)]")}>{num(c.notRenewing)}</td>
            <td className={cn(tdClass, "font-semibold")}>{num(c.pending)}</td>
            <td className={tdClass}>{num(c.pendingNotice)}</td>
        </>
    );
}

/**
 * Home › Leasing & renewals (client meeting, 16 Dec 2026): the contracts ending in the next 100 days by where their
 * renewal stands, per property manager and per building; the renewal notices pending (no notice record yet: "no
 * renewal drafted" stands in); and who drafted and who posted the renewals of a period.
 */
export default function LeasingTab({ canOpenProperty }: { canOpenProperty: boolean }) {
    const t = useTranslations("HomeTabs");
    const locale = useLocale();
    const today = businessTodayIso();
    const [data, setData] = useState<DashboardRenewals | null | "failed">(null);
    const [from, setFrom] = useState(`${today.slice(0, 7)}-01`);
    const [to, setTo] = useState(today);
    // Each answer is kept with the period it is for, so a new period reads as loading until its own answer lands
    // (and an unfinished period, to before from, keeps the last answer on screen).
    const [answer, setAnswer] = useState<{ key: string; value: DashboardRenewalActivity | "failed" } | null>(null);
    const period = `${from}|${to}`;
    const validPeriod = !!from && !!to && to >= from;
    const activity = answer && (answer.key === period || !validPeriod) ? answer.value : null;

    useEffect(() => {
        const ctl = new AbortController();
        fetchRenewals(ctl.signal).then(setData).catch(err => { if (!isAbortError(err)) setData("failed"); });
        return () => ctl.abort();
    }, []);

    useEffect(() => {
        if (!validPeriod) return;
        const ctl = new AbortController();
        fetchRenewalActivity(from, to, ctl.signal)
            .then(value => setAnswer({ key: period, value }))
            .catch(err => { if (!isAbortError(err)) setAnswer({ key: period, value: "failed" }); });
        return () => ctl.abort();
    }, [from, to, period, validPeriod]);

    const head = (
        <>
            <th className={thClass}>{t("colTotalDue")}</th>
            <th className={thClass}>{t("colRenewed")}</th>
            <th className={thClass}>{t("colDrafted")}</th>
            <th className={thClass}>{t("colNotRenewing")}</th>
            <th className={thClass}>{t("colPending")}</th>
            <th className={thClass}>{t("colPendingNotice")}</th>
        </>
    );

    return (
        <div className="flex flex-col gap-4" data-testid="leasing">
            {data === null || data === "failed" ? (
                <section className="bg-surface border border-border rounded-[var(--radius-lg)]">
                    <CardState state={data === null ? "loading" : "failed"} testId="leasing-state" />
                </section>
            ) : (
                <>
                    <div className="grid grid-cols-2 lg:grid-cols-5 gap-3" data-testid="leasing-kpis">
                        <KpiCard testId="leasing-kpi-due" icon={CalendarCheck} label={t("dueInDays", { days: data.days })} value={num(data.totals.total)}
                            sub={`${formatDate(data.from)} – ${formatDate(data.to)}`} />
                        <KpiCard testId="leasing-kpi-renewed" icon={RefreshCcw} tone="green" label={t("colRenewed")} value={num(data.totals.renewed)}
                            sub={t("draftedLine", { count: data.totals.drafted })} />
                        <KpiCard testId="leasing-kpi-not-renewing" icon={Users} tone="red" label={t("colNotRenewing")} value={num(data.totals.notRenewing)} />
                        <KpiCard testId="leasing-kpi-pending" icon={ClipboardList} tone="amber" label={t("colPending")} value={num(data.totals.pending)} />
                        <KpiCard testId="leasing-kpi-notices" icon={BellRing} tone="amber" label={t("pendingNoticesLabel")} value={num(data.totals.pendingNotice)}
                            sub={t("pendingNoticesSub", { from: formatDate(data.noticeFrom), to: formatDate(data.noticeTo) })} />
                    </div>

                    <SectionCard testId="leasing-managers" icon={UserCheck} title={t("byManagerTitle", { days: data.days })} help={t("byManagerHelp")} bodyClassName="p-0">
                        {data.managers.length === 0 ? <CardState state="empty" empty={t("noRenewalsDue", { days: data.days })} testId="leasing-managers-empty" /> : (
                            <div className="overflow-x-auto">
                                <table className={tableClass} data-testid="leasing-managers-table">
                                    <thead>
                                        <tr><th className={thClass}>{t("colManager")}</th>{head}</tr>
                                    </thead>
                                    <tbody>
                                        {data.managers.map(m => (
                                            <tr key={m.userId ?? "none"} data-testid={`manager-row-${m.userId ?? "none"}`}>
                                                <td className={cn(tdClass, "font-medium")}>{m.userId ? (m.name ?? "—") : t("unassigned")}</td>
                                                <CountCells c={m.counts} />
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            </div>
                        )}
                    </SectionCard>

                    <SectionCard testId="leasing-buildings" icon={Building2} title={t("byBuildingTitle", { days: data.days })} bodyClassName="p-0">
                        {data.buildings.length === 0 ? <CardState state="empty" empty={t("noRenewalsDue", { days: data.days })} testId="leasing-buildings-empty" /> : (
                            <div className="overflow-x-auto">
                                <table className={tableClass} data-testid="leasing-buildings-table">
                                    <thead>
                                        <tr><th className={thClass}>{t("colBuilding")}</th>{head}</tr>
                                    </thead>
                                    <tbody>
                                        {data.buildings.map(b => (
                                            <tr key={b.propertyId}>
                                                <BuildingCell id={b.propertyId} nameEn={b.nameEn} nameAr={b.nameAr} locale={locale} canOpen={canOpenProperty} />
                                                <CountCells c={b.counts} />
                                            </tr>
                                        ))}
                                        <tr className="font-semibold bg-[var(--sand-100)]/60">
                                            <td className={tdClass}>{t("total")}</td>
                                            <CountCells c={data.totals} />
                                        </tr>
                                    </tbody>
                                </table>
                            </div>
                        )}
                        <p className="m-0 px-3 py-1.5 text-[11px] text-[var(--ink-500)] border-t border-border">{t("noNoticeRecord")}</p>
                    </SectionCard>
                </>
            )}

            <SectionCard testId="leasing-activity" icon={ClipboardList} title={t("activityTitle")} help={t("activityHelp")} bodyClassName="p-0">
                <div className="flex flex-wrap items-end gap-2 px-3 py-2 border-b border-border">
                    <label className="flex flex-col text-[11px] text-[var(--ink-600)] gap-0.5">
                        {t("from")}
                        <input type="date" value={from} max={to} onChange={e => setFrom(e.target.value)} className={field} data-testid="leasing-activity-from" />
                    </label>
                    <label className="flex flex-col text-[11px] text-[var(--ink-600)] gap-0.5">
                        {t("to")}
                        <input type="date" value={to} min={from} onChange={e => setTo(e.target.value)} className={field} data-testid="leasing-activity-to" />
                    </label>
                </div>
                {activity === null || activity === "failed" ? <CardState state={activity === null ? "loading" : "failed"} /> : (
                    activity.items.length === 0 && activity.users.length === 0 ? (
                        <CardState state="empty" empty={t("noRenewalActivity")} testId="leasing-activity-empty" />
                    ) : (
                        <div className="grid gap-0 lg:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]">
                            <div className="overflow-x-auto">
                                <table className={tableClass} data-testid="leasing-activity-users">
                                    <thead><tr>
                                        <th className={thClass}>{t("colUser")}</th>
                                        <th className={thClass}>{t("colDraftedBy")}</th>
                                        <th className={thClass}>{t("colPostedBy")}</th>
                                        <th className={thClass}>{t("colMarkedNotRenewing")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {activity.users.map(u => (
                                            <tr key={u.userId ?? "none"}>
                                                <td className={cn(tdClass, "font-medium")}>{u.name ?? "—"}</td>
                                                <td className={tdClass}>{num(u.drafted)}</td>
                                                <td className={tdClass}>{num(u.posted)}</td>
                                                <td className={tdClass}>{num(u.markedNotRenewing)}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                            </div>
                            <div className="overflow-x-auto max-h-[320px] overflow-y-auto thinscroll">
                                <table className={tableClass} data-testid="leasing-activity-items">
                                    <thead className="sticky top-0"><tr>
                                        <th className={thClass}>{t("colContract")}</th>
                                        <th className={thClass}>{t("colBuilding")}</th>
                                        <th className={thClass}>{t("colDraftedBy")}</th>
                                        <th className={thClass}>{t("colPostedBy")}</th>
                                    </tr></thead>
                                    <tbody>
                                        {activity.items.map(i => (
                                            <tr key={i.leaseId}>
                                                <td className={tdClass}>
                                                    <Link href={`/dashboard/leases/${i.leaseId}`} className="hover:underline"><bdi dir="ltr">{i.contractNo ?? "—"}</bdi></Link>
                                                    {i.unitNumber && <span className="text-[var(--ink-500)]"> · <bdi dir="ltr">{i.unitNumber}</bdi></span>}
                                                </td>
                                                <td className={tdClass}>{propertyName({ nameEn: i.propertyNameEn, nameAr: i.propertyNameAr }, locale)}</td>
                                                <td className={tdClass}>{i.draftedByName ?? "—"}{i.draftedAt && <div className="text-[10.5px] text-[var(--ink-500)]">{activityStamp(i.draftedAt, locale)}</div>}</td>
                                                <td className={tdClass}>{i.postedAt ? (<>{i.postedByName ?? "—"}<div className="text-[10.5px] text-[var(--ink-500)]">{activityStamp(i.postedAt, locale)}</div></>) : <span className="text-[var(--amber-600)]">{t("notPostedYet")}</span>}</td>
                                            </tr>
                                        ))}
                                    </tbody>
                                </table>
                                {activity.truncated && <p className="m-0 px-3 py-1.5 text-[11px] text-[var(--ink-500)]">{t("truncated", { count: activity.items.length })}</p>}
                            </div>
                        </div>
                    )
                )}
                <p className="m-0 px-3 py-1.5 text-[11px] text-[var(--ink-500)] border-t border-border">{t("activityGap")}</p>
            </SectionCard>
        </div>
    );
}
