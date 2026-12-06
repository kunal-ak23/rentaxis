"use client";

import { Suspense, useEffect, useState } from "react";
import { useSearchParams } from "next/navigation";
import { useLocale, useTranslations } from "next-intl";
import { Search } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { Pagination } from "@/components/ui/Pagination";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { HANDOVER_STAGES, handoverApi, type HandoverRow, type HandoverStage } from "@/lib/api/handover";

const SEARCH_DEBOUNCE_MS = 300;
const select = "max-w-[14rem] bg-surface border border-border rounded-lg px-3 py-2 text-xs text-foreground cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none";

const STAGE_TONE: Record<HandoverStage, string> = {
    WITH_LEASING: "bg-warning/10 text-warning",
    SUBMITTED_TO_ACCOUNTS: "bg-info/10 text-info",
    VERIFIED_BY_ACCOUNTS: "bg-info/10 text-info",
    CHEQUES_SENT_TO_BANK: "bg-success/10 text-success",
    FILED: "bg-input text-muted",
};

function parseStage(v: string | null): HandoverStage | "" {
    if (v === "ALL") return "";
    return (HANDOVER_STAGES as readonly string[]).includes(v ?? "") ? (v as HandoverStage) : "WITH_LEASING";
}

export default function ContractFilesPage() {
    return (
        <Suspense fallback={null}>
            <ContractFiles />
        </Suspense>
    );
}

/**
 * Contract files by handover stage (client item B1): where each posted contract's paper file
 * is between leasing and accounts. Opens on "With leasing", so accounts see what leasing still
 * holds. Oldest posting first, as the server sorts it.
 */
function ContractFiles() {
    const t = useTranslations("ContractHandover");
    const locale = useLocale();
    const searchParams = useSearchParams();
    const properties = useNameLookup("properties");

    const [stage, setStage] = useState<HandoverStage | "">(() => parseStage(searchParams?.get("stage") ?? null));
    const [propertyId, setPropertyId] = useState("");
    const [searchText, setSearchText] = useState("");
    const [q, setQ] = useState("");
    const [page, setPage] = useState(1);
    const [size, setSize] = useState(25);
    // The answer for one set of filters; loading is "the answer on screen is not for these filters".
    const [result, setResult] = useState<{ key: string; rows: HandoverRow[]; total: number; failed: boolean } | null>(null);

    useEffect(() => {
        if (searchText === q) return;
        const id = setTimeout(() => { setQ(searchText); setPage(1); }, SEARCH_DEBOUNCE_MS);
        return () => clearTimeout(id);
    }, [searchText, q]);

    const params = { stage: stage || undefined, propertyId: propertyId || undefined, q: q || undefined, page: page - 1, size };
    const key = JSON.stringify(params);
    useEffect(() => {
        let cancelled = false;
        handoverApi.list(JSON.parse(key))
            .then(data => { if (!cancelled) setResult({ key, rows: data.content ?? [], total: data.totalElements ?? 0, failed: false }); })
            .catch(() => { if (!cancelled) setResult({ key, rows: [], total: 0, failed: true }); });
        return () => { cancelled = true; };
    }, [key]);

    const loading = result?.key !== key;
    const rows = result?.rows ?? [];
    const total = result?.total ?? 0;
    const error = !loading && result?.failed ? t("loadError") : null;

    const pick = (s: HandoverStage | "") => { setStage(s); setPage(1); };
    const chip = (value: HandoverStage | "", label: string) => (
        <button key={value || "ALL"} type="button" onClick={() => pick(value)} aria-pressed={stage === value}
            data-testid={`handover-stage-${value || "ALL"}`}
            className={cn("px-3 py-1.5 rounded-full text-xs font-medium border transition-colors",
                stage === value ? "bg-primary text-primary-foreground border-primary" : "bg-surface border-border text-[var(--ink-600)] hover:border-primary")}>
            {label}
        </button>
    );
    const empty = !loading && !error && total === 0;
    const nameIn = (en: string | null, ar: string | null) => (locale === "ar" ? ar || en : en) ?? "—";

    return (
        <div className="space-y-4" data-testid="contract-files-page">
            <div>
                <h1 className="mb-0 font-serif text-[26px] font-semibold tracking-tight">{t("pageTitle")}</h1>
                <p className="text-sm text-muted">{t("pageSubtitle")}</p>
            </div>

            <div className="flex flex-wrap items-center gap-2" role="group" aria-label={t("filterStage")}>
                {HANDOVER_STAGES.map(s => chip(s, t(`stage.${s}`)))}
                {chip("", t("allStages"))}
            </div>

            <div className="flex flex-wrap items-center gap-2">
                <select aria-label={t("property")} data-testid="handover-property-filter" value={propertyId}
                    onChange={e => { setPropertyId(e.target.value); setPage(1); }} className={select}>
                    <option value="">{t("allProperties")}</option>
                    {properties.options.map(o => <option key={o.id} value={o.id}>{o.label}</option>)}
                </select>
                <div className="relative">
                    <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted pointer-events-none" />
                    <input type="search" value={searchText} onChange={e => setSearchText(e.target.value)} placeholder={t("search")}
                        aria-label={t("search")} data-testid="handover-search"
                        className="w-72 max-w-full bg-surface border border-border rounded-lg ps-9 pe-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none" />
                </div>
            </div>
            {error && <p className="text-xs text-error" role="alert">{error}</p>}

            <section className="bg-surface border border-border rounded-[var(--radius-lg)] overflow-hidden">
                <div className="overflow-x-auto">
                    <table className="w-full text-xs" data-testid="handover-table">
                        <thead className="bg-input text-muted text-[10px] uppercase tracking-wider">
                            <tr>
                                <th className="p-2 text-start">{t("colContract")}</th>
                                <th className="p-2 text-start">{t("colTenant")}</th>
                                <th className="p-2 text-start">{t("colUnit")}</th>
                                <th className="p-2 text-start">{t("colProperty")}</th>
                                <th className="p-2 text-start">{t("colTerm")}</th>
                                <th className="p-2 text-start">{t("colStage")}</th>
                                <th className="p-2 text-start">{t("colSince")}</th>
                            </tr>
                        </thead>
                        <tbody className="divide-y divide-border">
                            {loading && rows.length === 0 && <tr><td colSpan={7} className="p-6 text-center text-muted">{t("loading")}</td></tr>}
                            {empty && <tr><td colSpan={7} className="p-6 text-center text-muted" data-testid="handover-empty">{t("noMatch")}</td></tr>}
                            {rows.map(r => (
                                <tr key={r.leaseId} data-testid={`handover-row-${r.leaseId}`}>
                                    <td className="p-2 font-medium">
                                        <Link href={`/dashboard/leases/${r.leaseId}?tab=handover`} className="text-primary hover:underline">
                                            {r.contractNumber ?? t("noNumber")}
                                        </Link>
                                    </td>
                                    <td className="p-2">{nameIn(r.renterName, r.renterNameAr)}</td>
                                    <td className="p-2">{r.unitNumber ?? "—"}</td>
                                    <td className="p-2">{nameIn(r.propertyName, r.propertyNameAr)}</td>
                                    <td className="p-2 whitespace-nowrap">{fmtIsoDate(r.startDate, locale)} – {fmtIsoDate(r.endDate, locale)}</td>
                                    <td className="p-2">
                                        <span className={cn("px-2 py-0.5 rounded-md text-[10px] font-semibold whitespace-nowrap", STAGE_TONE[r.stage])}>
                                            {t(`stage.${r.stage}`)}
                                        </span>
                                    </td>
                                    <td className="p-2 whitespace-nowrap">{fmtIsoDate(r.stageSince ?? r.postedAt, locale)}</td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
                {total > 0 && (
                    <div className="p-3 border-t border-border">
                        <Pagination currentPage={page} totalItems={total} itemsPerPage={size} onPageChange={setPage}
                            onItemsPerPageChange={n => { setSize(n); setPage(1); }} itemsPerPageOptions={[25, 50, 100]} />
                    </div>
                )}
            </section>
        </div>
    );
}
