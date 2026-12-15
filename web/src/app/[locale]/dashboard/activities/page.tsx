"use client";

import { useEffect, useState } from "react";
import { useSession } from "next-auth/react";
import { useTranslations } from "next-intl";
import { CalendarDays, Filter } from "lucide-react";
import { Pagination } from "@/components/ui/Pagination";
import SectionCard from "@/components/dashboard/home/SectionCard";
import { ActivityTable } from "@/components/dashboard/home/DailyActivitiesCard";
import { isAbortError } from "@/lib/api/abort";
import {
    ACTIVITY_TYPES, fetchActivities, type ActivityQuery, type ActivityType, type DashboardActivityPage,
} from "@/lib/api/portfolioDashboard";
import { hasPermission, type UserRole } from "@/lib/rbac";

const PAGE_SIZE = 25;

/**
 * Home › Daily Activities › View all: every new contract and renewal as it was posted,
 * newest first, paged, narrowed by the day it was posted and by type
 * (`GET /dashboard/activities`, the Home card's source).
 */
export default function ActivitiesPage() {
    const t = useTranslations("HomeCards");
    const { data: session } = useSession();
    const role = session?.user?.role as UserRole | undefined;
    const allowed = !role || hasPermission(role, "canViewDashboardSummary");
    const [draft, setDraft] = useState<ActivityQuery>({});
    const [applied, setApplied] = useState<ActivityQuery>({});
    const [page, setPage] = useState(0);
    const [size, setSize] = useState(PAGE_SIZE);
    const [result, setResult] = useState<{ key: string; data: DashboardActivityPage | null; failed: boolean } | null>(null);
    const key = JSON.stringify([applied, page, size]);

    useEffect(() => {
        if (!allowed) return;
        const ctrl = new AbortController();
        fetchActivities({ ...applied, page, size }, ctrl.signal).then(
            data => { if (!ctrl.signal.aborted) setResult({ key, data, failed: false }); },
            err => { if (!isAbortError(err) && !ctrl.signal.aborted) setResult({ key, data: null, failed: true }); },
        );
        return () => ctrl.abort();
    }, [allowed, applied, page, size, key]);

    const current = result?.key === key ? result : null;
    const field = "bg-surface border border-border rounded-[var(--radius)] px-2.5 py-1 text-[12.5px] text-foreground focus:ring-2 focus:ring-[var(--gold-500)]/30 focus:outline-none";
    const label = "block text-[11px] font-medium text-[var(--ink-500)] mb-0.5";

    if (!allowed) {
        return <p className="p-6 text-[13px] text-[var(--ink-500)]" data-testid="activities-denied">{t("notAllowed")}</p>;
    }

    return (
        <div className="flex flex-col gap-3" data-testid="activities-page">
            <h1 className="font-serif text-[22px] font-semibold tracking-tight m-0">{t("activitiesTitle")}</h1>
            <form className="flex flex-wrap items-end gap-3 bg-surface border border-border rounded-[var(--radius-lg)] px-3.5 py-2.5"
                onSubmit={e => { e.preventDefault(); setApplied(draft); setPage(0); }} data-testid="activities-filters">
                <label className="block">
                    <span className={label}>{t("from")}</span>
                    <input type="date" className={field} data-testid="activities-from" value={draft.from ?? ""}
                        onChange={e => setDraft({ ...draft, from: e.target.value || undefined })} />
                </label>
                <label className="block">
                    <span className={label}>{t("to")}</span>
                    <input type="date" className={field} data-testid="activities-to" value={draft.to ?? ""}
                        onChange={e => setDraft({ ...draft, to: e.target.value || undefined })} />
                </label>
                <label className="block">
                    <span className={label}>{t("type")}</span>
                    <select className={field} data-testid="activities-type" value={draft.type ?? ""}
                        onChange={e => setDraft({ ...draft, type: (e.target.value || undefined) as ActivityType | undefined })}>
                        <option value="">{t("allTypes")}</option>
                        {ACTIVITY_TYPES.map(k => <option key={k} value={k}>{t(k === "RENEWAL" ? "typeRenewal" : "typeNew")}</option>)}
                    </select>
                </label>
                <button type="submit" data-testid="activities-apply"
                    className="inline-flex items-center gap-1.5 h-7 px-3 rounded-[var(--radius)] bg-[var(--ink-900)] text-white text-[12px] font-semibold cursor-pointer">
                    <Filter size={12} aria-hidden /> {t("apply")}
                </button>
            </form>
            <SectionCard testId="activities-list" icon={CalendarDays} title={t("activitiesTitle")} help={t("activitiesHelp")} bodyClassName="p-0">
                {!current ? (
                    <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center">{t("loading")}</p>
                ) : current.failed || !current.data ? (
                    <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" role="alert">{t("loadFailed")}</p>
                ) : current.data.content.length === 0 ? (
                    <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" data-testid="activities-empty">{t("noActivities")}</p>
                ) : (
                    <div className="overflow-x-auto">
                        <ActivityTable rows={current.data.content} testId="activities-table" />
                    </div>
                )}
            </SectionCard>
            {current?.data && (
                <Pagination currentPage={page + 1} totalItems={current.data.totalElements} itemsPerPage={size}
                    onPageChange={p => setPage(p - 1)} onItemsPerPageChange={n => { setSize(n); setPage(0); }} />
            )}
        </div>
    );
}
