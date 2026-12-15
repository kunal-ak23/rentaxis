"use client";

import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, CalendarDays } from "lucide-react";
import { Link } from "@/i18n/routing";
import type { DashboardActivity } from "@/lib/api/portfolioDashboard";
import { activityStamp, propertyName } from "@/lib/dashboard/portfolio";
import SectionCard, { barLinkClass, tableClass, tdClass, thClass } from "./SectionCard";

/** "New contract: Unit 101 – Tower A" / "Renewal processed for Unit 101 – Tower A". */
export function activityDetails(a: DashboardActivity, locale: string,
    t: (key: string, values?: Record<string, string>) => string): string {
    const values = { unit: a.unitNumber ?? "—", building: propertyName({ nameEn: a.propertyNameEn, nameAr: a.propertyNameAr }, locale) };
    return a.type === "RENEWAL" ? t("detailsRenewal", values) : t("detailsNew", values);
}

/** The table both Home's card and the full list draw. */
export function ActivityTable({ rows, testId }: { rows: DashboardActivity[]; testId: string }) {
    const t = useTranslations("HomeCards");
    const locale = useLocale();
    return (
        <table className={tableClass} data-testid={testId}>
            <thead>
                <tr>
                    <th className={thClass}>{t("colDate")}</th>
                    <th className={thClass}>{t("colUser")}</th>
                    <th className={thClass}>{t("colActivity")}</th>
                    <th className={thClass}>{t("colDetails")}</th>
                </tr>
            </thead>
            <tbody>
                {rows.map(a => (
                    <tr key={a.leaseId} data-testid={`activity-row-${a.leaseId}`}>
                        <td className={`${tdClass} whitespace-nowrap`}><bdi dir="ltr">{activityStamp(a.at, locale)}</bdi></td>
                        <td className={tdClass}>{a.userName ?? t("unknownUser")}</td>
                        <td className={tdClass}>{t(a.type === "RENEWAL" ? "typeRenewal" : "typeNew")}</td>
                        <td className={tdClass}>
                            <Link href={`/dashboard/leases/${a.leaseId}`} className="hover:underline">
                                {activityDetails(a, locale, t)}
                            </Link>
                        </td>
                    </tr>
                ))}
            </tbody>
        </table>
    );
}

/**
 * "Daily Activities" (client, 15 Dec 2026: "daily activities shud be renewal basis, and new
 * contract basis"): the ten latest contracts posted, new or renewal, with who posted them and
 * when (`GET /dashboard/activities`), and the way to the full list.
 */
export default function DailyActivitiesCard({ rows }: { rows: DashboardActivity[] | null | "failed" }) {
    const t = useTranslations("HomeCards");
    const locale = useLocale();
    const Arrow = locale === "ar" ? ArrowLeft : ArrowRight;
    return (
        <SectionCard testId="home-activities" icon={CalendarDays} title={t("activitiesTitle")} help={t("activitiesHelp")}
            bodyClassName="p-0"
            action={
                <Link href="/dashboard/activities" className={barLinkClass} data-testid="home-activities-all">
                    {t("viewAll")} <Arrow size={13} aria-hidden />
                </Link>
            }>
            {rows === "failed" ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" role="alert">{t("loadFailed")}</p>
            ) : !rows ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center">{t("loading")}</p>
            ) : rows.length === 0 ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" data-testid="home-activities-empty">{t("noActivities")}</p>
            ) : (
                <div className="overflow-x-auto">
                    <ActivityTable rows={rows} testId="home-activities-table" />
                </div>
            )}
        </SectionCard>
    );
}
