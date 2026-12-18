"use client";

import { useMemo, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, Download, Loader2, X } from "lucide-react";
import { cn } from "@/lib/utils";
import { Pagination } from "@/components/ui/Pagination";
import { importErrorText } from "@/lib/importErrorText";
import {
    NOT_ADDED_CODE,
    NOT_ADDED_PREFIX,
    PREVIEW_ACTIONS,
    PREVIEW_KINDS,
    downloadNotAddedRows,
    partialCounts,
    sheetRowGroups,
    type PreviewAction,
    type PreviewIssue,
    type PreviewPlan,
    type PreviewRow,
} from "@/lib/api/importPreview";

/**
 * The dry run's screen (ruling 10 Dec 2026), shared by the three imports: summary
 * cards per kind (Create / Reuse / Skip / Error), the per-row table filterable by
 * action, and Approve / Cancel. Errors block Approve; warnings do not.
 *
 * Partial mode (`plan.partial`, portfolio workbook, 15 Dec 2026): the preview is the
 * dry run. Two panels at the top say what will be added and what will not (and why);
 * error rows no longer block Approve, which imports only the rows that will be added.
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
    /** Partial mode: the preview whose not-added rows "Download these rows" fetches. */
    previewId?: string | null;
    onApprove: () => void;
    onCancel: () => void;
};

export function ImportPreviewPanel({ plan, fileName, approving = false, error, previewId, onApprove, onCancel }: ImportPreviewPanelProps) {
    const t = useTranslations("ImportPreview");
    const partial = plan.partial === true;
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
    // Owner, 18 Dec 2026: the file uploaded again moves on existing cheques' status.
    const statusChanges = plan.rows.filter(isStatusChange).length;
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

            {statusChanges > 0 && (
                <p className="text-xs font-semibold text-blue-700 dark:text-blue-300" data-testid="import-preview-status-changes">
                    {t("statusChanges", { count: statusChanges })}
                </p>
            )}

            {partial && <PartialPanels plan={plan} previewId={previewId ?? null} />}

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
                    {partial ? t("nothingToImport") : t("blocked", { count: plan.errorCount })}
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
                    {partial ? t("approvePartial", partialCounts(plan)) : t("approve")}
                </button>
            </div>
        </div>
    );
}

/** A row-level error the server also sent coded in `plan.errors`, in the viewer's language. */
function useIssueText(plan: PreviewPlan) {
    const tErr = useTranslations("ImportErrors");
    const coded = useMemo(() => {
        const m = new Map<string, PreviewIssue>();
        for (const e of plan.errors) if (e.code && e.row != null) m.set(`${e.sheet}|${e.row}|${e.message}`, e);
        return m;
    }, [plan.errors]);
    return (row: PreviewRow, message: string) => {
        const issue = coded.get(`${row.sheet}|${row.row}|${message}`);
        return {
            text: issue ? importErrorText(tErr, issue) : message,
            dependent: issue?.code === NOT_ADDED_CODE || message.startsWith(NOT_ADDED_PREFIX),
        };
    };
}

/** Partial mode: "Will be added" and "Will not be added (fix and re-upload)", side by side. */
function PartialPanels({ plan, previewId }: { plan: PreviewPlan; previewId: string | null }) {
    const t = useTranslations("ImportPreview");
    const locale = useLocale();
    const issueText = useIssueText(plan);
    const [downloading, setDownloading] = useState(false);
    const [downloadError, setDownloadError] = useState<string | null>(null);

    // #555 review, important #1: counted in sheet rows, not plan rows (a Units row is a
    // BUILDING and a UNIT), and a row that is not added is in that panel only.
    const groups = sheetRowGroups(plan);
    const added = groups.filter(g => g.outcome === "ADD").flatMap(g => g.rows);
    const adding = PREVIEW_KINDS.flatMap(k => {
        const create = added.filter(r => r.kind === k && r.action === "CREATE").length;
        const reuse = added.filter(r => r.kind === k && r.action === "REUSE").length;
        return create + reuse > 0 ? [{ kind: k, create, reuse }] : [];
    });
    const { add } = partialCounts(plan);
    const already = groups.filter(g => g.outcome === "ALREADY").length;
    const empty = groups.filter(g => g.outcome === "NOTHING").length;
    const notAdded = groups.filter(g => g.outcome === "NOT_ADDED").map(g => {
        // The row the sheet row is about: the most specific kind (a UNIT over its BUILDING).
        const main = [...g.rows].sort((a, b) => PREVIEW_KINDS.indexOf(b.kind) - PREVIEW_KINDS.indexOf(a.kind))[0];
        const errors = [...new Set(g.rows.flatMap(r => r.errors))];
        return { ...main, errors };
    });

    const download = async () => {
        if (!previewId || downloading) return;
        setDownloading(true);
        setDownloadError(null);
        try {
            await downloadNotAddedRows(previewId, locale);
        } catch {
            setDownloadError(t("downloadFailed"));
        } finally {
            setDownloading(false);
        }
    };

    return (
        <div className="grid grid-cols-1 md:grid-cols-2 gap-3" data-testid="import-preview-partial">
            <section className="rounded-lg border border-emerald-500/30 bg-emerald-500/5 p-3 space-y-2" data-testid="import-preview-will-add">
                <h4 className="flex items-center gap-2 text-sm font-bold text-emerald-700 dark:text-emerald-300">
                    <CheckCircle2 size={16} className="shrink-0" />
                    {t("willBeAdded")}
                </h4>
                {adding.length === 0 ? (
                    <p className="text-xs text-muted">{t("willBeAddedNone")}</p>
                ) : (
                    <ul className="space-y-1 text-xs">
                        {adding.map(a => (
                            <li key={a.kind} className="flex items-baseline justify-between gap-2" data-testid={`will-add-${a.kind}`}>
                                <span className="font-semibold text-foreground">{t(`kind.${a.kind}`)}</span>
                                <span className="text-muted text-end">{t("willBeAddedCounts", { create: a.create, reuse: a.reuse })}</span>
                            </li>
                        ))}
                    </ul>
                )}
                <p className="border-t border-emerald-500/20 pt-2 text-xs font-bold text-foreground" data-testid="import-preview-will-add-total">
                    {t("willBeAddedTotal", { count: add })}
                </p>
                {already > 0 && (
                    <p className="text-[11px] text-muted" data-testid="import-preview-already">{t("alreadyInSystem", { count: already })}</p>
                )}
                {empty > 0 && (
                    <p className="text-[11px] text-muted" data-testid="import-preview-empty-rows">{t("emptyRows", { count: empty })}</p>
                )}
            </section>

            <section className="rounded-lg border border-amber-500/40 bg-amber-500/5 p-3 space-y-2" data-testid="import-preview-will-not-add">
                <div className="flex flex-wrap items-center justify-between gap-2">
                    <h4 className="flex items-center gap-2 text-sm font-bold text-amber-700 dark:text-amber-300">
                        <AlertTriangle size={16} className="shrink-0" />
                        {t("willNotBeAdded")}
                    </h4>
                    {notAdded.length > 0 && previewId && (
                        <button
                            type="button"
                            data-testid="import-preview-download-not-added"
                            onClick={download}
                            disabled={downloading}
                            className="border border-amber-500/40 px-3 py-1 rounded-lg text-xs font-bold flex items-center gap-1.5 text-amber-700 dark:text-amber-300 disabled:opacity-50"
                        >
                            {downloading ? <Loader2 size={12} className="animate-spin" /> : <Download size={12} />}
                            {t("downloadNotAdded")}
                        </button>
                    )}
                </div>
                <p className="text-xs font-bold text-foreground" data-testid="import-preview-not-added-count">
                    {t("willNotBeAddedCount", { count: notAdded.length })}
                </p>
                {notAdded.length > 0 && (
                    <>
                        <ul className="max-h-64 overflow-y-auto space-y-1.5 text-xs">
                            {notAdded.map((r, i) => {
                                const lines = r.errors.map(e => issueText(r, e));
                                const dependent = lines.length > 0 && lines.every(l => l.dependent);
                                return (
                                    <li key={`${r.sheet}-${r.row}-${r.kind}-${i}`} data-testid="import-preview-not-added-row"
                                        data-dependent={dependent ? "true" : undefined}
                                        className={cn("rounded-md border px-2 py-1.5",
                                            dependent ? "border-border bg-surface/50 opacity-80" : "border-amber-500/30 bg-surface")}>
                                        <div className="flex flex-wrap items-baseline gap-x-2">
                                            <span className="text-[11px] text-muted whitespace-nowrap">
                                                {r.row != null ? t("sheetRow", { sheet: r.sheet, row: r.row }) : r.sheet}
                                            </span>
                                            <span className="font-semibold text-foreground" dir="auto">{r.label}</span>
                                        </div>
                                        {lines.map((l, j) => (
                                            <div key={j} dir="auto"
                                                className={l.dependent ? "text-muted" : "text-red-700 dark:text-red-300"}>{l.text}</div>
                                        ))}
                                    </li>
                                );
                            })}
                        </ul>
                        {notAdded.some(r => r.errors.some(e => issueText(r, e).dependent)) && (
                            <p className="text-[11px] text-muted" data-testid="import-preview-dependent-hint">{t("dependentHint")}</p>
                        )}
                    </>
                )}
                {downloadError && (
                    <p className="text-xs text-red-700 dark:text-red-300" role="alert" data-testid="import-preview-download-error">{downloadError}</p>
                )}
            </section>
        </div>
    );
}

/** A cheque of a contract already in the system whose status the file moves on (owner, 18 Dec 2026). */
function isStatusChange(row: PreviewRow): boolean {
    return row.kind === "CHEQUE" && row.action === "REUSE"
        && row.differences.some(d => d.changed && d.field === "Status");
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
                                {d.changed && row.kind === "CHEQUE" && d.field === "Status"
                                    ? t("differenceStatus", { stored: d.storedValue, sheet: d.sheetValue })
                                    : d.changed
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
