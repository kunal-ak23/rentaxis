"use client";

import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, RefreshCcw } from "lucide-react";
import { Link } from "@/i18n/routing";
import type { NonRenewalBuilding, NonRenewalBuildings } from "@/lib/api/portfolioDashboard";
import { pct1, propertyName } from "@/lib/dashboard/portfolio";
import SectionCard, { barLinkClass, tableClass, tdClass, thClass } from "./SectionCard";

const NUM = new Intl.NumberFormat("en-US");

/**
 * "Non Renewal Buildings" (client mockup, 15 Dec 2026): the buildings with at least one
 * non-renewal unit whose contract leaves in the next three months, or is held over past its end
 * (`GET /dashboard/non-renewals`, backend NonRenewalRule), with the share of the building and how
 * far ahead the last one leaves ("Holdover" for one already past its end).
 */
export default function NonRenewalCard({ data, canOpenReport }: { data: NonRenewalBuildings | null | "failed"; canOpenReport: boolean }) {
    const t = useTranslations("HomeCards");
    const locale = useLocale();
    const Arrow = locale === "ar" ? ArrowLeft : ArrowRight;
    // A holdover has already passed its end date; the others say how far ahead the last one leaves.
    const remark = (b: NonRenewalBuilding) => [
        b.holdoverUnits > 0 ? t("holdover") : null,
        b.nonRenewalUnits > b.holdoverUnits && b.monthsAhead > 0 ? t("expiringInNext", { months: b.monthsAhead }) : null,
    ].filter(Boolean).join(" · ");
    return (
        <SectionCard testId="home-non-renewal" icon={RefreshCcw} title={t("nonRenewalTitle")}
            help={t("nonRenewalHelp", { months: data && data !== "failed" ? data.months : 3 })} bodyClassName="p-0"
            action={canOpenReport ? (
                <Link href="/dashboard/finance/reports/non-renewal" className={barLinkClass} data-testid="home-non-renewal-report">
                    {t("viewReport")} <Arrow size={13} aria-hidden />
                </Link>
            ) : undefined}>
            {data === "failed" ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" role="alert">{t("loadFailed")}</p>
            ) : !data ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center">{t("loading")}</p>
            ) : data.buildings.length === 0 ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" data-testid="home-non-renewal-empty">
                    {t("noNonRenewals", { months: data.months })}
                </p>
            ) : (
                <div className="overflow-x-auto max-h-[232px] overflow-y-auto thinscroll">
                    <table className={tableClass} data-testid="home-non-renewal-table">
                        <thead className="sticky top-0">
                            <tr>
                                <th className={thClass}>{t("colBuilding")}</th>
                                <th className={thClass}>{t("colTotalUnits")}</th>
                                <th className={thClass}>{t("colNonRenewalUnits")}</th>
                                <th className={thClass}>{t("colPercent")}</th>
                                <th className={thClass}>{t("colRemarks")}</th>
                            </tr>
                        </thead>
                        <tbody>
                            {data.buildings.map(b => (
                                <tr key={b.propertyId} data-testid={`non-renewal-row-${b.propertyId}`}>
                                    <td className={tdClass}>{propertyName(b, locale)}</td>
                                    <td className={tdClass}><bdi dir="ltr">{NUM.format(b.totalUnits)}</bdi></td>
                                    <td className={tdClass}><bdi dir="ltr">{NUM.format(b.nonRenewalUnits)}</bdi></td>
                                    <td className={tdClass}><bdi dir="ltr">{pct1(b.percent)}</bdi></td>
                                    <td className={tdClass}>{remark(b)}</td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}
        </SectionCard>
    );
}
