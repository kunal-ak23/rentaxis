"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { AlertCircle, CheckCircle2, Download, FileSpreadsheet, Loader2, ShieldCheck, Sparkles, Upload, X } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { importErrorText, type CodedMessage } from "@/lib/importErrorText";

/**
 * "Have your own file? Let AI format it" — inside the Add to Portfolio dialog.
 *
 * Any spreadsheet goes up; the server asks AI for a mapping, applies it to every row
 * and answers with the portfolio template filled in. Nothing is imported here: the
 * user downloads the workbook, checks the yellow cells, and uploads it through the
 * ordinary import above. "Validate now" runs that import's own validation as a dry run.
 *
 * `target="cutover"` (Finance > Import Batches): a previous owner's building-handover
 * ("cut-off") file becomes the cut-over workbook, posted as an acquisition on the
 * cut-off date. The server does the accounting (contract lines, replaced cheques,
 * what the previous owner collected); the cut-over upload on that page is itself a
 * dry run, so there is no "Validate now" here. An optional cut-off date overrides the
 * one the file states. On the portfolio target, a file that looks like a cut-off sheet
 * gets a pointer to the cut-over page instead.
 */

const BASE = "/api/proxy/v1/import/portfolio/ai-format";
const ACCEPT = ".xlsx,.xls,.csv,.docx,.pdf";
const MAX_BYTES = 5 * 1024 * 1024;
const NOTES_SHOWN = 20;
const ERRORS_SHOWN = 50;

export type AiFormatNote = { type: string; sheet: string | null; row: number | null; column: string | null; detail: string };

export type AiFormatResult = {
    fileName: string;
    workbookBase64: string;
    rowsPerSheet: Record<string, number>;
    flaggedCells: number;
    noteCount: number;
    notes: AiFormatNote[];
    assumptions: string[];
    cutoverSuggested?: boolean;
    cutoffDate?: string;
};

export type AiFormatTarget = "portfolio" | "cutover";

type ValidationRow = { sheet: string; row: number | null; field: string | null } & CodedMessage;
type ValidationResult = { valid: boolean; errors: ValidationRow[]; warnings: ValidationRow[] };

function base64ToBlob(b64: string): Blob {
    const bin = atob(b64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    return new Blob([bytes], { type: "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" });
}

/** Longest server detail shown; the sentence that matters is at the start. */
const DETAIL_MAX = 500;

/** The server's error codes, each with its own EN/AR sentence under AiImportFormat.errors. */
const ERROR_KEYS = {
    "aiFormat.badFile": "errors.badFile",
    "aiFormat.unmappable": "errors.unmappable",
    "aiFormat.aiFailed": "errors.aiFailed",
    "aiFormat.busy": "errors.busy",
    "aiFormat.notConfigured": "notConfigured",
} as const;

type PanelError = { message: string; detail: string | null };
/** `detailCode`: the detail sentence's own code (e.g. `import.workbookUnreadable`), translated under ImportErrors. */
type ServerError = { code: string | null; detail: string | null; detailCode: string | null };

/**
 * The response's code and its sentence. The sentence may quote the model (why it could
 * not map the file), so it is only ever shown as a labelled detail, as plain text.
 */
async function readError(res: Response): Promise<ServerError> {
    try {
        const body = await res.json();
        const code = typeof body?.code === "string" ? body.code : null;
        const raw = typeof body?.error === "string" ? body.error.trim() : "";
        const detail = raw ? (raw.length > DETAIL_MAX ? `${raw.slice(0, DETAIL_MAX)}…` : raw) : null;
        const detailCode = typeof body?.detailCode === "string" ? body.detailCode : null;
        return { code, detail, detailCode };
    } catch {
        return { code: null, detail: null, detailCode: null };
    }
}

export function AiFormatPanel({ target = "portfolio" }: { target?: AiFormatTarget }) {
    const t = useTranslations("AiImportFormat");
    const cutover = target === "cutover";
    const endpoint = cutover ? `${BASE}/cutover` : BASE;
    const [cutoffDate, setCutoffDate] = useState("");
    const tImportErr = useTranslations("ImportErrors");
    const [available, setAvailable] = useState<boolean | null>(null);
    const [open, setOpen] = useState(false);
    const [file, setFile] = useState<File | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<PanelError | null>(null);
    const [result, setResult] = useState<AiFormatResult | null>(null);
    const [validating, setValidating] = useState(false);
    const [validation, setValidation] = useState<ValidationResult | null>(null);

    useEffect(() => {
        let cancelled = false;
        fetch(`${endpoint}/status`)
            .then(async (res) => {
                if (cancelled) return;
                if (!res.ok) { setAvailable(false); return; }
                const body = await res.json().catch(() => null);
                setAvailable(body?.available === true);
            })
            .catch(() => { if (!cancelled) setAvailable(false); });
        return () => { cancelled = true; };
    }, [endpoint]);

    const reset = () => {
        setFile(null);
        setError(null);
        setResult(null);
        setValidation(null);
        setBusy(false);
        setValidating(false);
    };

    const pick = (f: File | undefined | null) => {
        setError(null);
        if (!f) return;
        if (f.size > MAX_BYTES) { setError({ message: t("tooLarge"), detail: null }); return; }
        setFile(f);
    };

    const failure = async (res: Response): Promise<PanelError> => {
        const { code, detail: raw, detailCode } = await readError(res);
        // A sentence with its own code (the upload guard's) in the viewer's language; else as sent.
        const detail = raw && detailCode ? importErrorText(tImportErr, { message: raw, code: detailCode }) : raw;
        const key = code && code in ERROR_KEYS ? ERROR_KEYS[code as keyof typeof ERROR_KEYS] : null;
        if (key) return { message: t(key), detail: key === "notConfigured" ? null : detail };
        if (res.status === 503) return { message: t("notConfigured"), detail: null };
        return { message: t("failed", { status: res.status }), detail };
    };

    const format = async () => {
        if (!file) return;
        setBusy(true);
        setError(null);
        setResult(null);
        setValidation(null);
        try {
            const form = new FormData();
            form.append("file", file);
            if (cutover && cutoffDate) form.append("cutoffDate", cutoffDate);
            const res = await fetch(endpoint, { method: "POST", body: form });
            if (!res.ok) {
                setError(await failure(res));
                return;
            }
            setResult(await res.json());
        } catch {
            setError({ message: t("networkError"), detail: null });
        } finally {
            setBusy(false);
        }
    };

    const download = () => {
        if (!result) return;
        const url = URL.createObjectURL(base64ToBlob(result.workbookBase64));
        const a = document.createElement("a");
        a.href = url;
        a.download = result.fileName;
        a.click();
        URL.revokeObjectURL(url);
    };

    const validate = async () => {
        if (!result) return;
        setValidating(true);
        setValidation(null);
        setError(null);
        try {
            const form = new FormData();
            form.append("file", new File([base64ToBlob(result.workbookBase64)], result.fileName));
            const res = await fetch(`${BASE}/validate`, { method: "POST", body: form });
            if (!res.ok) {
                setError(await failure(res));
                return;
            }
            setValidation(await res.json());
        } catch {
            setError({ message: t("networkError"), detail: null });
        } finally {
            setValidating(false);
        }
    };

    if (available === null) return null;

    if (!open) {
        return (
            <div className="mt-6 rounded-xl border border-border bg-surface px-4 py-3 flex items-center justify-between gap-3" data-testid="ai-format-teaser">
                <div className="flex items-center gap-2 text-xs">
                    <Sparkles size={14} className="text-primary shrink-0" />
                    <span className="font-semibold text-foreground">{t(cutover ? "cutover.teaser" : "teaser")}</span>
                </div>
                <button
                    type="button"
                    data-testid="ai-format-open"
                    disabled={!available}
                    title={available ? undefined : t("notConfigured")}
                    onClick={() => setOpen(true)}
                    className={cn(
                        "cursor-pointer shrink-0 px-4 py-2 rounded-lg text-xs font-bold border border-primary/30 text-primary hover:bg-primary/10 transition-colors focus:ring-2 focus:ring-primary/30 focus:outline-none",
                        !available && "opacity-50 cursor-not-allowed hover:bg-transparent"
                    )}
                >
                    {t("open")}
                </button>
                {!available && <span className="sr-only" data-testid="ai-format-unavailable">{t("notConfigured")}</span>}
            </div>
        );
    }

    return (
        <div className="mt-6 rounded-xl border border-primary/30 bg-primary/5 p-5 relative" data-testid="ai-format-panel">
            <button type="button" onClick={() => { reset(); setOpen(false); }} aria-label={t("close")}
                className="cursor-pointer absolute end-3 top-3 p-1.5 text-muted hover:text-foreground rounded-lg focus:ring-2 focus:ring-primary/30 focus:outline-none">
                <X size={14} />
            </button>
            <div className="flex items-center gap-2 mb-1">
                <Sparkles size={16} className="text-primary" />
                <h3 className="text-sm font-bold">{t(cutover ? "cutover.title" : "title")}</h3>
            </div>
            <p className="text-xs text-muted mb-4">{t(cutover ? "cutover.intro" : "intro")}</p>

            {!result && (
                <>
                    <label className={cn(
                        "block border-2 border-dashed rounded-xl p-6 text-center transition-colors cursor-pointer",
                        file ? "border-primary/40 bg-surface" : "border-border hover:border-primary/30"
                    )}>
                        {file ? (
                            <span className="inline-flex items-center gap-2 text-sm font-semibold">
                                <FileSpreadsheet size={16} className="text-primary" />
                                <bdi>{file.name}</bdi>
                            </span>
                        ) : (
                            <span className="flex flex-col items-center gap-2">
                                <Upload size={22} className="text-muted" />
                                <span className="text-xs text-muted font-medium">{t("choose")}</span>
                                <span className="text-[10px] text-muted/70">{t("accepted")}</span>
                            </span>
                        )}
                        <input type="file" accept={ACCEPT} className="hidden" data-testid="ai-format-file"
                            onChange={(e) => pick(e.target.files?.[0])} />
                    </label>

                    {cutover && (
                        <label className="mt-4 flex flex-wrap items-center gap-2 text-xs">
                            <span className="font-semibold">{t("cutover.cutoffDate")}</span>
                            <input type="date" value={cutoffDate} data-testid="ai-format-cutoff-date"
                                onChange={(e) => setCutoffDate(e.target.value)}
                                className="border border-border rounded-lg px-2 py-1 bg-surface text-foreground" />
                            <span className="text-muted">{t("cutover.cutoffDateHint")}</span>
                        </label>
                    )}

                    <div className="flex justify-end mt-4">
                        <button type="button" data-testid="ai-format-submit" onClick={format} disabled={!file || busy}
                            className={cn(
                                "cursor-pointer px-6 py-2.5 bg-primary text-primary-foreground rounded-xl text-xs font-bold flex items-center gap-2 focus:ring-2 focus:ring-primary/30 focus:outline-none",
                                (!file || busy) && "opacity-50 cursor-not-allowed"
                            )}>
                            {busy ? <><Loader2 size={14} className="animate-spin" /> {t("working")}</> : <><Sparkles size={14} /> {t("format")}</>}
                        </button>
                    </div>
                    {busy && <p className="text-[11px] text-muted mt-2 text-end" role="status">{t("workingHint")}</p>}
                </>
            )}

            {error && (
                <div className="mt-4 flex items-start gap-2 bg-error/10 border border-error/30 text-error rounded-xl px-4 py-3 text-xs font-medium" role="alert" data-testid="ai-format-error">
                    <AlertCircle size={14} className="shrink-0 mt-0.5" />
                    <div className="min-w-0">
                        <p data-testid="ai-format-error-message">{error.message}</p>
                        {error.detail && (
                            <p className="mt-1 font-normal text-foreground/80 break-words" data-testid="ai-format-error-detail">
                                <span className="font-semibold">{t("errorDetail")}</span>{" "}
                                <bdi>{error.detail}</bdi>
                            </p>
                        )}
                    </div>
                </div>
            )}

            {result && (
                <div data-testid="ai-format-result">
                    <div className="flex items-start gap-2 bg-warning/10 border border-warning/30 rounded-xl px-4 py-3 text-xs mb-4">
                        <AlertCircle size={14} className="shrink-0 mt-0.5 text-warning" />
                        <span>{cutover
                            ? t("cutover.reviewWarning", { date: result.cutoffDate ?? "" })
                            : t("reviewWarning")}</span>
                    </div>

                    {!cutover && result.cutoverSuggested && (
                        <div className="flex items-start gap-2 bg-primary/10 border border-primary/30 rounded-xl px-4 py-3 text-xs mb-4" data-testid="ai-format-cutover-hint">
                            <AlertCircle size={14} className="shrink-0 mt-0.5 text-primary" />
                            <span>
                                {t("cutoverHint")}{" "}
                                <Link href="/dashboard/finance/import-batches" className="font-semibold text-primary underline">{t("cutoverHintLink")}</Link>
                            </span>
                        </div>
                    )}

                    <h4 className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-2">{t("rowsPerSheet")}</h4>
                    <table className="w-full text-xs mb-3">
                        <tbody>
                            {Object.entries(result.rowsPerSheet).map(([sheet, count]) => (
                                <tr key={sheet} className="border-b border-border/50">
                                    <td className="py-1.5 text-start">{sheet}</td>
                                    <td className="py-1.5 text-end font-mono" data-testid={`ai-format-count-${sheet}`}>{count}</td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                    {result.flaggedCells > 0 && (
                        <p className="text-xs mb-3"><span className="inline-block w-3 h-3 align-middle me-1.5 bg-yellow-300 border border-yellow-500 rounded-sm" />{t("flagged", { count: result.flaggedCells })}</p>
                    )}

                    {result.assumptions.length > 0 && (
                        <div className="mb-3">
                            <h4 className="text-xs font-semibold mb-1">{t("assumptions")}</h4>
                            <ul className="list-disc ps-5 text-xs space-y-0.5">
                                {result.assumptions.map((a, i) => <li key={i}>{a}</li>)}
                            </ul>
                        </div>
                    )}

                    {result.notes.length > 0 && (
                        <details className="mb-4">
                            <summary className="text-xs font-semibold cursor-pointer">{t("notes", { count: result.noteCount })}</summary>
                            <ul className="mt-2 space-y-1 max-h-48 overflow-y-auto">
                                {result.notes.slice(0, NOTES_SHOWN).map((n, i) => (
                                    <li key={i} className="text-[11px] bg-surface border border-border rounded-lg px-3 py-1.5">
                                        <span className="font-mono text-muted me-2">{n.type}</span>
                                        {n.sheet && <span className="font-semibold me-1"><bdi>{n.sheet}</bdi>{n.row != null ? ` ${n.row}` : ""}{n.column ? ` · ${n.column}` : ""}:</span>}
                                        <bdi>{n.detail}</bdi>
                                    </li>
                                ))}
                            </ul>
                            {result.noteCount > NOTES_SHOWN && (
                                <p className="text-[11px] text-muted mt-1">{t("moreNotes", { count: result.noteCount - NOTES_SHOWN })}</p>
                            )}
                        </details>
                    )}

                    <div className="flex flex-wrap justify-end gap-3">
                        <button type="button" onClick={reset} className="cursor-pointer px-4 py-2.5 text-xs font-bold text-muted rounded-lg focus:ring-2 focus:ring-primary/30 focus:outline-none">{t("another")}</button>
                        {!cutover && <button type="button" data-testid="ai-format-validate" onClick={validate} disabled={validating}
                            className={cn("cursor-pointer px-4 py-2.5 border border-primary/30 text-primary rounded-xl text-xs font-bold flex items-center gap-2 focus:ring-2 focus:ring-primary/30 focus:outline-none", validating && "opacity-50 cursor-not-allowed")}>
                            {validating ? <Loader2 size={14} className="animate-spin" /> : <ShieldCheck size={14} />}
                            {validating ? t("validating") : t("validate")}
                        </button>}
                        <button type="button" data-testid="ai-format-download" onClick={download}
                            className="cursor-pointer px-5 py-2.5 bg-primary text-primary-foreground rounded-xl text-xs font-bold flex items-center gap-2 focus:ring-2 focus:ring-primary/30 focus:outline-none">
                            <Download size={14} /> {t("download")}
                        </button>
                    </div>

                    {validation && (
                        <div className="mt-4" data-testid="ai-format-validation">
                            {validation.valid ? (
                                <div className="flex items-start gap-2 bg-success/10 border border-success/30 text-success rounded-xl px-4 py-3 text-xs font-medium">
                                    <CheckCircle2 size={14} className="shrink-0 mt-0.5" />
                                    <span>{t("valid")}</span>
                                </div>
                            ) : (
                                <div className="bg-error/5 border border-error/20 rounded-xl px-4 py-3">
                                    <p className="text-xs font-semibold text-error mb-2">{t("invalid", { count: validation.errors.length })}</p>
                                    <ul className="space-y-1 max-h-56 overflow-y-auto">
                                        {validation.errors.slice(0, ERRORS_SHOWN).map((e, i) => (
                                            <li key={i} className="text-[11px]">
                                                <span className="font-semibold me-1"><bdi>{e.sheet}</bdi>{e.row != null ? ` ${e.row}` : ""}{e.field ? ` · ${e.field}` : ""}:</span>
                                                <bdi>{importErrorText(tImportErr, e)}</bdi>
                                            </li>
                                        ))}
                                    </ul>
                                    {validation.errors.length > ERRORS_SHOWN && (
                                        <p className="text-[11px] text-muted mt-1">{t("moreErrors", { count: validation.errors.length - ERRORS_SHOWN })}</p>
                                    )}
                                </div>
                            )}
                            {validation.warnings.length > 0 && (
                                <p className="text-[11px] text-muted mt-2">{t("warnings", { count: validation.warnings.length })}</p>
                            )}
                        </div>
                    )}
                </div>
            )}
        </div>
    );
}
