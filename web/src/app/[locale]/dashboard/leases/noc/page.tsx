"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, Download, ExternalLink, ShieldCheck } from "lucide-react";
import { useSession } from "next-auth/react";
import { Link } from "@/i18n/routing";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { Pagination } from "@/components/ui/Pagination";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { saveResponse } from "@/lib/download";
import { nocApi, NOC_STATUSES, type NocPage, type NocStatus } from "@/lib/api/noc";
import { cn } from "@/lib/utils";

const select = "bg-surface border border-border rounded-lg px-3 py-2 text-xs text-foreground cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none";

const STATUS_TONE: Record<NocStatus, string> = {
    REQUESTED: "bg-[var(--sand-100)] text-foreground",
    CHECKED: "bg-primary/10 text-primary",
    APPROVED: "bg-success/10 text-success",
    REJECTED: "bg-error/10 text-error",
    REVOKED: "bg-error/10 text-error",
};

/**
 * NOC requests (final settlement brief, 4 Dec 2026): every request for a no objection
 * certificate, filtered by state and property, newest first. Reached from the Leasing
 * section of the side panel; each row opens the contract's NOC panel, where the check,
 * approval and download happen. A property manager sees their own buildings only (the
 * server scopes the list).
 */
export default function NocRequestsPage() {
    const t = useTranslations("Noc");
    const tNav = useTranslations("Navigation");
    const locale = useLocale();
    const { data: session } = useSession();
    const role = session?.user?.role as UserRole | undefined;
    const canView = hasPermission(role, "canViewLeases");
    const properties = useNameLookup("properties", canView);
    const [status, setStatus] = useState<NocStatus | "">("REQUESTED");
    const [propertyId, setPropertyId] = useState("");
    const [page, setPage] = useState(1);
    const [size, setSize] = useState(25);
    const [data, setData] = useState<NocPage | null>(null);
    const [failed, setFailed] = useState(false);
    const [downloadFailed, setDownloadFailed] = useState(false);

    useEffect(() => {
        if (!canView) return;
        let alive = true;
        nocApi.list({ status, propertyId: propertyId || undefined, page: page - 1, size })
            .then(next => { if (alive) { setData(next); setFailed(false); } })
            .catch(() => { if (alive) setFailed(true); });
        return () => { alive = false; };
    }, [status, propertyId, page, size, canView]);

    const download = async (id: string, number: string | null, letter = false) => {
        setDownloadFailed(false);
        const res = await fetch(letter ? nocApi.securityLetterUrl(id) : nocApi.certificateUrl(id)).catch(() => null);
        if (!res?.ok) { setDownloadFailed(true); return; }
        const base = (number ?? "NOC").replace(/[^A-Za-z0-9-]/g, "-");
        await saveResponse(res, letter ? `${base}-security-letter.pdf` : `${base}.pdf`);
    };

    return (
        <div className="space-y-4 p-4 md:p-6" data-testid="noc-requests-page">
            <div className="flex items-start justify-between gap-3">
                <div>
                    <Link href="/dashboard/leases" className="mb-2 inline-flex items-center gap-1 text-xs text-muted hover:text-foreground">
                        <ArrowLeft size={14} className="rtl:rotate-180" /> {tNav("tenancyContracts")}
                    </Link>
                    <h1 className="text-lg font-semibold text-foreground">{t("listTitle")}</h1>
                    <p className="mt-1 max-w-3xl text-xs text-muted">{t("listSubtitle")}</p>
                </div>
            </div>

            <div className="flex flex-wrap items-end gap-3">
                <label className="text-[11px] text-muted">
                    <span className="mb-1 block">{t("filterStatus")}</span>
                    <select className={select} value={status} data-testid="noc-filter-status"
                        onChange={e => { setStatus(e.target.value as NocStatus | ""); setPage(1); }}>
                        <option value="">{t("all")}</option>
                        {NOC_STATUSES.map(s => <option key={s} value={s}>{t(`status.${s}`)}</option>)}
                    </select>
                </label>
                <label className="text-[11px] text-muted">
                    <span className="mb-1 block">{t("filterProperty")}</span>
                    <select className={select} value={propertyId} data-testid="noc-filter-property"
                        onChange={e => { setPropertyId(e.target.value); setPage(1); }}>
                        <option value="">{t("allProperties")}</option>
                        {properties.options.map(o => <option key={o.id} value={o.id}>{o.label}</option>)}
                    </select>
                </label>
            </div>

            {failed && <p role="alert" className="text-xs text-error">{t("loadFailed")}</p>}
            {downloadFailed && <p role="alert" data-testid="noc-download-failed" className="text-xs text-error">{t("actionFailed")}</p>}

            <div className="overflow-x-auto rounded-xl border border-border bg-surface">
                <table className="w-full text-start text-xs" data-testid="noc-table">
                    <thead className="bg-[var(--sand-50)] text-[11px] uppercase tracking-wider text-muted">
                        <tr>
                            <th className="px-3 py-2 text-start font-semibold">{t("colContract")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colTenant")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colProperty")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colReason")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colStatus")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colRequested")}</th>
                            <th className="px-3 py-2 text-start font-semibold">{t("colNumber")}</th>
                            <th className="px-3 py-2 text-end font-semibold">{t("colActions")}</th>
                        </tr>
                    </thead>
                    <tbody>
                        {data && data.content.length === 0 && (
                            <tr><td colSpan={8} className="px-3 py-6 text-center text-muted" data-testid="noc-empty">{t("empty")}</td></tr>
                        )}
                        {data?.content.map(r => (
                            <tr key={r.id} className="border-t border-border" data-testid="noc-row">
                                <td className="px-3 py-2 font-medium text-foreground"><bdi>{r.contractNumber ?? "—"}</bdi></td>
                                <td className="px-3 py-2">{(locale === "ar" && r.renterNameAr) || r.renterName || "—"}</td>
                                <td className="px-3 py-2">{[r.propertyName, r.unitNumber].filter(Boolean).join(" · ")}</td>
                                <td className="px-3 py-2">{t(`reasons.${r.reason}`)}</td>
                                <td className="px-3 py-2">
                                    <span className={cn("rounded-full px-2 py-0.5 text-[11px] font-semibold", STATUS_TONE[r.status])}>
                                        {t(`status.${r.status}`)}
                                    </span>
                                </td>
                                <td className="px-3 py-2 text-muted">{fmtIsoDate(r.requestedAt, locale)}</td>
                                <td className="px-3 py-2"><bdi>{r.nocNumber ?? "—"}</bdi></td>
                                <td className="px-3 py-2">
                                    <div className="flex items-center justify-end gap-2">
                                        {r.status === "APPROVED" && (
                                            <button type="button" onClick={() => void download(r.id, r.nocNumber)}
                                                aria-label={t("download")} className="p-1 text-primary hover:text-primary/80 cursor-pointer">
                                                <Download size={14} />
                                            </button>
                                        )}
                                        {r.status === "APPROVED" && (
                                            <button type="button" data-testid="noc-security-letter"
                                                onClick={() => void download(r.id, r.nocNumber, true)}
                                                aria-label={t("securityLetter")} title={t("securityLetter")}
                                                className="p-1 text-primary hover:text-primary/80 cursor-pointer">
                                                <ShieldCheck size={14} />
                                            </button>
                                        )}
                                        <Link href={`/dashboard/leases/${r.leaseId}?tab=noc`} data-testid="noc-open"
                                            className="inline-flex items-center gap-1 text-primary hover:underline">
                                            {t("open")} <ExternalLink size={12} className="rtl:-scale-x-100" />
                                        </Link>
                                    </div>
                                </td>
                            </tr>
                        ))}
                    </tbody>
                </table>
            </div>
            {data && (
                <Pagination currentPage={page} totalItems={data.totalElements} itemsPerPage={size}
                    onPageChange={setPage} onItemsPerPageChange={n => { setSize(n); setPage(1); }} />
            )}
        </div>
    );
}
