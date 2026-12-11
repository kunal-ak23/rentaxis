"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, Info, Loader2 } from "lucide-react";
import { revenueRecognitionApi, type RevenueBuildingTie, type RevenueTieOut, type SummaryQuery } from "@/lib/api/reports";
import { fmtReportDate } from "@/lib/reports/format";

/** Amounts print with Latin digits in both languages, like the grid's. */
const MONEY = new Intl.NumberFormat("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const money = (n: number | string) => MONEY.format(Number(n));

type Loaded = { key: string; tie: RevenueTieOut | null };

/**
 * The Revenue recognition reconciliation's tie-outs, above its table: Σ recognised in the period
 * against the rental income the general ledger moved, and Σ deferred at the period end against its
 * advance-rent balance, each with "Ties to GL: yes" or the difference. The server computes both
 * (RevenueRecognitionReportService.TieOut); nothing is added up here.
 */
export function RevenueTieOutPanel({ query, run }: { query: SummaryQuery; run: number }) {
    const t = useTranslations("Reports");
    const locale = useLocale();
    const key = JSON.stringify([query.from, query.to, query.propertyId, query.search, locale, run]);
    const [loaded, setLoaded] = useState<Loaded | null>(null);

    useEffect(() => {
        if (!query.from || !query.to) return;
        const ctrl = new AbortController();
        revenueRecognitionApi.tieOut(query, locale, ctrl.signal).then(
            tie => { if (!ctrl.signal.aborted) setLoaded({ key, tie }); },
            () => { if (!ctrl.signal.aborted) setLoaded({ key, tie: null }); },
        );
        return () => ctrl.abort();
        // `key` carries every field of `query` the request reads.
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [key]);

    const tie = loaded?.key === key ? loaded.tie : undefined;
    if (tie === undefined) {
        return (
            <div className="flex items-center gap-2 text-xs text-muted mb-6" data-testid="rr-tie-loading">
                <Loader2 size={14} className="animate-spin" aria-hidden />
                {t("rrTieLoading")}
            </div>
        );
    }
    // A failed tie-out leaves the table to report its own error.
    if (tie === null) return null;

    return (
        <section aria-label={t("rrTieTitle")} className="mb-6 space-y-3" data-testid="rr-tie-out">
            {tie.applicable ? (
                <div className="grid gap-3 md:grid-cols-2">
                    <TieCard testId="rr-tie-income" title={t("rrTieIncome")} report={tie.incomeInPeriod}
                        ledger={tie.glIncomeInPeriod} ties={tie.incomeTies} difference={tie.incomeDifference}
                        note={tie.otherIncomeInPeriod ? t("rrOtherIncome", { amount: money(tie.otherIncomeInPeriod) }) : undefined} />
                    <TieCard testId="rr-tie-deferred" title={t("rrTieDeferred")} report={tie.deferredAtEnd}
                        ledger={tie.glDeferredAtEnd} ties={tie.deferredTies} difference={tie.deferredDifference} />
                </div>
            ) : null}
            {tie.applicable && query.groupBy === "building" && tie.buildings.length > 0 && (
                <BuildingTies buildings={tie.buildings} />
            )}
            {tie.applicable ? null : (
                <p className="flex items-center gap-2 text-xs text-muted" data-testid="rr-tie-not-applicable">
                    <Info size={14} aria-hidden />
                    {t("rrTieNotApplicable")}
                </p>
            )}
            <div className="flex flex-wrap items-center gap-x-6 gap-y-1 text-xs">
                <span data-testid="rr-flagged"
                    className={`inline-flex items-center gap-1.5 font-semibold ${tie.flagged > 0 ? "text-amber-700 dark:text-amber-400" : "text-emerald-700 dark:text-emerald-400"}`}>
                    {tie.flagged > 0 ? <AlertTriangle size={14} aria-hidden /> : <CheckCircle2 size={14} aria-hidden />}
                    {t("rrFlagged", { count: tie.flagged })}
                </span>
                <span className="text-muted" data-testid="rr-expected-through">
                    {t("rrExpectedThrough", { date: fmtReportDate(tie.expectedThrough) })}
                </span>
            </div>
            <p className="text-xs text-muted" data-testid="rr-info-note">{t("rrInfoNote")}</p>
        </section>
    );

}

function TieCard({ testId, title, report, ledger, ties, difference, note }: {
    testId: string; title: string; report: number; ledger: number; ties: boolean; difference: number; note?: string;
}) {
    const t = useTranslations("Reports");
    return (
        <div data-testid={testId}
            className={`rounded-xl border p-4 bg-surface shadow-sm ${ties ? "border-emerald-300 dark:border-emerald-700" : "border-red-300 dark:border-red-700"}`}>
            <p className="text-[10px] font-semibold text-muted uppercase tracking-wider mb-2">{title}</p>
            <dl className="grid grid-cols-2 gap-2 text-sm">
                <div>
                    <dt className="text-xs text-muted">{t("rrReport")}</dt>
                    <dd className="font-semibold tabular-nums" dir="ltr" data-testid={`${testId}-report`}>{money(report)}</dd>
                </div>
                <div>
                    <dt className="text-xs text-muted">{t("rrLedger")}</dt>
                    <dd className="font-semibold tabular-nums" dir="ltr" data-testid={`${testId}-gl`}>{money(ledger)}</dd>
                </div>
            </dl>
            {note && <p className="mt-2 text-xs text-muted" data-testid={`${testId}-note`}>{note}</p>}
            <p data-testid={`${testId}-status`}
                className={`mt-3 inline-flex items-center gap-1.5 text-xs font-bold ${ties ? "text-emerald-700 dark:text-emerald-400" : "text-red-700 dark:text-red-400"}`}>
                {ties ? <CheckCircle2 size={14} aria-hidden /> : <AlertTriangle size={14} aria-hidden />}
                {ties ? t("rrTiesYes") : t("rrTiesNo", { amount: money(difference) })}
            </p>
        </div>
    );
}

/** The two tie-outs per building, one line each, when the table is grouped by building. */
function BuildingTies({ buildings }: { buildings: RevenueBuildingTie[] }) {
    const t = useTranslations("Reports");
    const th = "px-3 py-2 text-[10px] font-semibold text-muted uppercase tracking-wider";
    const num = "px-3 py-2 text-end tabular-nums";
    const status = (ties: boolean, difference: number) => (
        <span className={`inline-flex items-center gap-1 font-bold ${ties ? "text-emerald-700 dark:text-emerald-400" : "text-red-700 dark:text-red-400"}`}>
            {ties ? <CheckCircle2 size={12} aria-hidden /> : <AlertTriangle size={12} aria-hidden />}
            {ties ? t("rrTiesYes") : t("rrTiesNo", { amount: money(difference) })}
        </span>
    );
    return (
        <div className="rounded-xl border border-border bg-surface shadow-sm overflow-x-auto" data-testid="rr-building-ties">
            <table className="w-full text-xs">
                <caption className="text-start px-3 pt-3 text-[10px] font-semibold text-muted uppercase tracking-wider">
                    {t("rrBuildingTies")}
                </caption>
                <thead>
                    <tr className="border-b border-border">
                        <th scope="col" className={`${th} text-start`}>{t("rrBuilding")}</th>
                        <th scope="col" className={`${th} text-end`}>{t("rrRevenueReport")}</th>
                        <th scope="col" className={`${th} text-end`}>{t("rrRevenueGl")}</th>
                        <th scope="col" className={`${th} text-start`}>{t("rrRevenueTie")}</th>
                        <th scope="col" className={`${th} text-end`}>{t("rrRraReport")}</th>
                        <th scope="col" className={`${th} text-end`}>{t("rrRraGl")}</th>
                        <th scope="col" className={`${th} text-start`}>{t("rrRraTie")}</th>
                    </tr>
                </thead>
                <tbody>
                    {buildings.map(b => (
                        <tr key={b.propertyId ?? "none"} className="border-b border-border last:border-0"
                            data-testid={`rr-building-tie-${b.propertyId ?? "none"}`}>
                            <th scope="row" className="px-3 py-2 text-start font-medium">{b.building ?? t("rrNoBuilding")}</th>
                            <td className={num} dir="ltr">{money(b.incomeInPeriod)}</td>
                            <td className={num} dir="ltr">{money(b.glIncomeInPeriod)}</td>
                            <td className="px-3 py-2">{status(b.incomeTies, b.incomeDifference)}</td>
                            <td className={num} dir="ltr">{money(b.deferredAtEnd)}</td>
                            <td className={num} dir="ltr">{money(b.glDeferredAtEnd)}</td>
                            <td className="px-3 py-2">{status(b.deferredTies, b.deferredDifference)}</td>
                        </tr>
                    ))}
                </tbody>
            </table>
        </div>
    );
}

export default RevenueTieOutPanel;
