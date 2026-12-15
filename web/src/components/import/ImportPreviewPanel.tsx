"use client";

import { useMemo, useState } from "react";
import { useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, Loader2, X } from "lucide-react";
import { cn } from "@/lib/utils";
import { Pagination } from "@/components/ui/Pagination";
import {
    PREVIEW_ACTIONS,
    PREVIEW_KINDS,
    type PreviewAction,
    type PreviewPlan,
    type PreviewRow,
} from "@/lib/api/importPreview";

/**
 * The dry run's screen (ruling 10 Dec 2026), shared by the three imports: summary
 * cards per kind (Create / Reuse / Skip / Error), the per-row table filterable by
 * action, and Approve / Cancel. Errors block Approve; warnings do not.
 *
 * Direction-neutral: logical spacing (`ms-`/`me-`, `text-start`) only, so it reads
 * the same way round in Arabic.
 */

const ACTION_STYLE: Record<PreviewAction, string> = {
    CREATE: "bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
    REUSE: "bg-sky-500/10 text-sky-700 dark:text-sky-300",
    SKIP: "bg-zinc-500/10 text-muted",
    ERROR: "bg-red-500/10 text-red-700 dark:text-red-300",
};

const PAGE_SIZE = 25;

export type ImportPreviewPanelProps = {
    plan: PreviewPlan;
    fileName?: string | null;
    approving?: boolean;
    /** A refusal or failure to show above the buttons (already in the viewer's language). */
    error?: string | null;
    onApprove: () => void;
    onCancel: () => void;
};

export function ImportPreviewPanel({ plan, fileName, approving = false, error, onApprove, onCancel }: ImportPreviewPanelProps) {
    const t = useTranslations("ImportPreview");
    const [filter, setFilter] = useState<PreviewAction | "ALL">("ALL");
    const [page, setPage] = useState(0);

    // Ruling on #528 (Q4): a kind with nothing in it gets no card.
    const kinds = PREVIEW_KINDS.filter(k => {
        const c = plan.summary[k];
        return !!c && c.create + c.reuse + c.skip + c.error > 0;
    });
    const rows = useMemo(
        () => (filter === "ALL" ? plan.rows : plan.rows.filter(r => r.action === filter)),
        [plan.rows, filter],
    );
    const actionCount = (a: PreviewAction) => plan.rows.filter(r => r.action === a).length;
    const visible = rows.slice(page * PAGE_SIZE, page * PAGE_SIZE + PAGE_SIZE);
    const fileLevel = plan.errors.filter(e => e.row == null);

    return (
        <div data-testid="import-preview" className="space-y-4" data-can-approve={plan.canApprove}>
            <div className="flex flex-wrap items-baseline justify-between gap-2">
                <h3 className="text-sm font-bold text-foreground">{t("title")}</h3>
                {fileName && <span className="text-xs text-muted truncate max-w-[60%]">{fileName}</span>}
            </div>
            <p className="text-xs text-muted">{t("intro")}</p>
            {(actionCount("REUSE") > 0 || plan.warningCount > 0) && (
                // 15 Dec 2026: a reused row is not a duplicate and a warning is not an error.
                <p className="text-xs text-sky-700 dark:text-sky-300" data-testid="import-preview-reuse-hint">{t("reuseHint")}</p>
            )}

            <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-4 gap-2" data-testid="import-preview-summary">
                {kinds.map(k => {
                    const c = plan.summary[k]!;
                    return (
                        <div key={k} data-testid={`preview-card-${k}`} className="rounded-lg border border-border bg-surface p-3">
                            <div className="text-xs font-bold text-foreground mb-1">{t(`kind.${k}`)}</div>
                            <dl className="grid grid-cols-2 gap-x-2 text-[11px] text-muted">
                                <dt>{t("action.CREATE")}</dt><dd className="text-end font-semibold text-foreground" data-testid={`preview-${k}-create`}>{c.create}</dd>
                                <dt>{t("action.REUSE")}</dt><dd className="text-end font-semibold text-foreground" data-testid={`preview-${k}-reuse`}>{c.reuse}</dd>
                                <dt>{t("action.SKIP")}</dt><dd className="text-end font-semibold text-foreground" data-testid={`preview-${k}-skip`}>{c.skip}</dd>
                                <dt>{t("action.ERROR")}</dt>
                                <dd className={cn("text-end font-semibold", c.error > 0 ? "text-red-600" : "text-foreground")} data-testid={`preview-${k}-error`}>{c.error}</dd>
                            </dl>
                        </div>
                    );
                })}
                {plan.warningCount > 0 && (
                    <div className="rounded-lg border border-border bg-surface p-3" data-testid="preview-card-warnings">
                        <div className="text-xs font-bold text-foreground mb-1">{t("warnings")}</div>
                        <div className="text-lg font-bold text-amber-600">{plan.warningCount}</div>
                    </div>
                )}
            </div>

            {fileLevel.length > 0 && (
                <ul className="rounded-lg border border-red-500/30 bg-red-500/5 p-3 text-xs text-red-700 dark:text-red-300 space-y-1" data-testid="import-preview-file-errors">
                    {fileLevel.map((e, i) => <li key={i}>{e.sheet ? `${e.sheet}: ` : ""}{e.message}</li>)}
                </ul>
            )}

            <div className="flex flex-wrap gap-2" role="tablist" aria-label={t("filterLabel")}>
                {(["ALL", ...PREVIEW_ACTIONS] as const).map(a => (
                    <button
                        key={a}
                        type="button"
                        role="tab"
                        aria-selected={filter === a}
                        data-testid={`preview-filter-${a}`}
                        onClick={() => { setFilter(a); setPage(0); }}
                        className={cn(
                            "px-3 py-1 rounded-full text-xs font-semibold border",
                            filter === a ? "bg-primary text-primary-foreground border-primary" : "border-border text-foreground",
                        )}
                    >
                        {a === "ALL" ? t("all", { count: plan.rows.length }) : `${t(`action.${a}`)} (${actionCount(a)})`}
                    </button>
                ))}
            </div>

            <div className="overflow-x-auto rounded-lg border border-border">
                <table className="w-full text-xs" data-testid="import-preview-rows">
                    <thead className="bg-input text-muted">
                        <tr>
                            <th className="text-start px-3 py-2 font-semibold">{t("col.where")}</th>
                            <th className="text-start px-3 py-2 font-semibold">{t("col.kind")}</th>
                            <th className="text-start px-3 py-2 font-semibold">{t("col.item")}</th>
                            <th className="text-start px-3 py-2 font-semibold">{t("col.action")}</th>
                            <th className="text-start px-3 py-2 font-semibold">{t("col.details")}</th>
                        </tr>
                    </thead>
                    <tbody>
                        {visible.length === 0 && (
                            <tr><td colSpan={5} className="px-3 py-6 text-center text-muted">{t("noRows")}</td></tr>
                        )}
                        {visible.map((r, i) => <PreviewTableRow key={`${r.sheet}-${r.row}-${r.kind}-${i}`} row={r} />)}
                    </tbody>
                </table>
            </div>
            {rows.length > PAGE_SIZE && (
                <Pagination currentPage={page + 1} totalItems={rows.length} itemsPerPage={PAGE_SIZE} onPageChange={p => setPage(p - 1)} />
            )}

            {!plan.canApprove && (
                <p className="flex items-center gap-2 text-xs text-red-700 dark:text-red-300" data-testid="import-preview-blocked">
                    <AlertTriangle size={14} className="shrink-0" />
                    {t("blocked", { count: plan.errorCount })}
                </p>
            )}
            {error && (
                <p className="text-xs text-red-700 dark:text-red-300" role="alert" data-testid="import-preview-error">{error}</p>
            )}

            <div className="flex flex-wrap justify-end gap-2">
                <button
                    type="button"
                    data-testid="import-preview-cancel"
                    onClick={onCancel}
                    disabled={approving}
                    className="border border-border px-4 py-2 rounded-lg text-xs font-bold flex items-center gap-2 text-foreground disabled:opacity-50"
                >
                    <X size={14} />
                    {t("cancel")}
                </button>
                <button
                    type="button"
                    data-testid="import-preview-approve"
                    onClick={onApprove}
                    disabled={!plan.canApprove || approving}
                    className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-bold flex items-center gap-2 disabled:opacity-50"
                >
                    {approving ? <Loader2 size={14} className="animate-spin" /> : <CheckCircle2 size={14} />}
                    {t("approve")}
                </button>
            </div>
        </div>
    );
}

function PreviewTableRow({ row }: { row: PreviewRow }) {
    const t = useTranslations("ImportPreview");
    return (
        <tr className="border-t border-border align-top" data-testid="import-preview-row" data-action={row.action} data-kind={row.kind}>
            <td className="px-3 py-2 text-muted whitespace-nowrap">
                {row.row != null ? t("sheetRow", { sheet: row.sheet, row: row.row }) : row.sheet}
            </td>
            <td className="px-3 py-2 whitespace-nowrap">{t(`kind.${row.kind}`)}</td>
            <td className="px-3 py-2 font-medium text-foreground" dir="auto">{row.label}</td>
            <td className="px-3 py-2">
                <span className={cn("inline-block rounded-full px-2 py-0.5 text-[11px] font-bold", ACTION_STYLE[row.action])}>
                    {t(`action.${row.action}`)}
                </span>
            </td>
            <td className="px-3 py-2 space-y-1">
                {row.reason && <div className="text-muted" dir="auto">{row.reason}</div>}
                {row.differences.length > 0 && (
                    <ul className="space-y-0.5" data-testid="import-preview-differences">
                        {row.differences.map(d => (
                            <li key={d.field} className={d.changed ? "text-blue-700 dark:text-blue-300" : "text-amber-700 dark:text-amber-300"}
                                data-changed={d.changed ? "true" : undefined}>
                                {d.changed
                                    ? t("differenceFilled", { field: d.field, sheet: d.sheetValue })
                                    : t(row.kind === "PARKING" ? "differenceBay" : "difference",
                                        { field: d.field, sheet: d.sheetValue, stored: d.storedValue })}
                            </li>
                        ))}
                    </ul>
                )}
                {row.errors.map((e, i) => <div key={`e${i}`} className="text-red-700 dark:text-red-300" dir="auto">{e}</div>)}
                {row.warnings.map((w, i) => <div key={`w${i}`} className="text-amber-700 dark:text-amber-300" dir="auto">{w}</div>)}
            </td>
        </tr>
    );
}
