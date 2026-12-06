"use client";

import { useCallback, useEffect, useState } from "react";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, Download, FileText, Lock, Receipt, ShieldCheck, Unlock } from "lucide-react";
import VatReturnView from "@/components/finance/vat/VatReturnView";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import { isAbortError } from "@/lib/api/abort";
import { ApiError } from "@/lib/api/facilities";
import { fmtAmount } from "@/lib/api/ledger";
import { formatDate } from "@/lib/format";
import { lastQuarterStart, MIN_OVERRIDE_REASON, quarterEnd, quarterOf, vatReturnsApi, type VatFiling, type VatRange, type VatReturn } from "@/lib/api/vatReturns";
import { hasPermission, type UserRole } from "@/lib/rbac";

const input = "px-3 py-2 rounded-lg border border-border bg-background text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none";
const button = "flex items-center gap-1.5 px-4 py-2 rounded-lg bg-surface text-foreground border border-border text-xs font-bold hover:bg-input transition-all focus:ring-2 focus:ring-primary/20 focus:outline-none";

/**
 * Finance → Reports → VAT return (#55): a quarter in the FTA VAT 201 layout, the
 * documents behind each box, and marking the quarter filed — which locks VAT
 * dated in it; later corrections are dated in an open quarter.
 *
 * Any from/to range can be read too (the quarter picker is a shortcut that sets
 * both). A range that is exactly a quarter is that quarter's return; any other is
 * status RANGE: computed live, never filed. The PDF, CSV and box drill-down use
 * the same range.
 */
export default function VatReturnPage() {
    const t = useTranslations("VatReturn");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const allowed = hasPermission(userRole, "canViewVatReturn");
    const canFile = hasPermission(userRole, "canFileVatReturn");

    const [range, setRange] = useState<VatRange>(() => {
        const start = lastQuarterStart();
        return { from: start, to: quarterEnd(start) };
    });
    // The quarter the range is exactly, or null for a free range. Filing is per quarter.
    const quarter = quarterOf(range);
    const periodStart = quarter ?? range.from;
    const rangeError = !range.from || !range.to ? t("rangeRequired") : range.from > range.to ? t("rangeOrder") : null;
    const [data, setData] = useState<VatReturn | null>(null);
    const [filings, setFilings] = useState<VatFiling[]>([]);
    const [loading, setLoading] = useState(true);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [actionError, setActionError] = useState<string | null>(null);
    const [reference, setReference] = useState("");
    const [busy, setBusy] = useState(false);
    const [confirm, setConfirm] = useState<"file" | "reopen" | null>(null);
    const [reopenReason, setReopenReason] = useState("");
    // PR #369 R1 P2-1: filing with an output difference needs a reason; the difference shown is the one acknowledged.
    const [overrideReason, setOverrideReason] = useState("");

    // Tutorial 41: a quarter picked before the previous quarter's return arrived showed that
    // older answer under the new label. Only the latest load may set the page's state.
    const beginLoad = useLatestRequest();
    const load = useCallback(async (r0: VatRange) => {
        const { signal, isCurrent } = beginLoad();
        setLoading(true);
        setLoadError(null);
        // PR #395 R1-P3: a different quarter never shows the previous one's status, check or reference while it loads.
        setData(prev => (prev && (prev.periodStart !== r0.from || prev.periodEnd !== r0.to) ? null : prev));
        const q = quarterOf(r0);
        try {
            const [r, f] = await Promise.all([q ? vatReturnsApi.get(q, signal) : vatReturnsApi.getRange(r0, signal),
                vatReturnsApi.filings(signal)]);
            if (!isCurrent()) return;
            setData(r);
            setFilings(f);
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            setData(null);
            setLoadError(err instanceof ApiError ? serverText(tCommon, err) || err.message : tCommon("loadFailed"));
        } finally {
            if (isCurrent()) setLoading(false);
        }
    }, [tCommon, beginLoad]);

    useEffect(() => {
        if (!allowed) { setLoading(false); return; }
        // From after to (or a cleared date): nothing is asked; the range error says why.
        if (rangeError) { beginLoad(); setData(null); setLoading(false); return; }
        load({ from: range.from, to: range.to });
    }, [allowed, range.from, range.to, rangeError, load, beginLoad]);

    // PR #395 R1-P3: what was typed for one quarter (reference, difference reason) and its error never carry to another.
    useEffect(() => {
        setReference("");
        setOverrideReason("");
        setActionError(null);
    }, [range.from, range.to]);

    const act = async (fn: () => Promise<unknown>) => {
        setBusy(true);
        setActionError(null);
        try {
            await fn();
            setConfirm(null);
            setReopenReason("");
            setOverrideReason("");
            await load(range);
        } catch (err) {
            setActionError(err instanceof ApiError ? serverText(tCommon, err) || err.message : tCommon("loadFailed"));
            // #369 R1-P3-2: the output check moved (or failed since the page loaded) — reload the
            // return so the difference shown, and the reason field, are the server's now.
            if (codedOf(err).code?.startsWith("vat.outputCheck")) {
                setConfirm(null);
                await load(range);
            }
        } finally {
            setBusy(false);
        }
    };

    /** What the filing recorded about the output check: acknowledged difference, tied, or not recorded. */
    const outputAtFiling = (r: { status: string; outputDifference?: number | null; outputOverrideReason?: string | null }) => {
        if (r.status !== "FILED") return null;
        if (r.outputOverrideReason) {
            return t("acknowledged", { amount: fmtAmount(r.outputDifference ?? 0), reason: r.outputOverrideReason });
        }
        if (r.outputDifference == null) return t("notRecorded");
        return t("tiedAtFiling");
    };

    if (userRole && !allowed) {
        return (
            <div className="max-w-4xl">
                <div className="bg-surface rounded-xl p-12 shadow-sm border border-border text-center">
                    <ShieldCheck size={48} className="mx-auto text-muted mb-4" />
                    <p className="text-sm text-muted">{t("accessDenied")}</p>
                </div>
            </div>
        );
    }

    // Quarters: the last eight calendar quarters, newest first.
    const quarters = Array.from({ length: 8 }, (_, i) => {
        const now = new Date();
        const d = new Date(now.getFullYear(), Math.floor(now.getMonth() / 3) * 3 - 3 * i, 1);
        return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-01`;
    });
    if (quarter && !quarters.includes(quarter)) quarters.push(quarter);
    const exportRange: string | VatRange = quarter ?? range;

    return (
        <div>
            <div className="flex items-start justify-between gap-4 mb-6 flex-wrap">
                <div>
                    <h1 className="text-xl font-bold text-foreground tracking-tight mb-1 flex items-center gap-2">
                        <Receipt size={20} className="text-primary" />
                        {t("title")}
                    </h1>
                    <p className="text-xs text-muted font-medium">{t("desc")}</p>
                </div>
                {data && (
                    <div className="flex flex-wrap items-center gap-2">
                        <a className={button} data-testid="vat-pdf-en" href={vatReturnsApi.pdfUrl(exportRange, "en")} target="_blank" rel="noopener noreferrer"><FileText size={13} />{t("pdfEn")}</a>
                        <a className={button} data-testid="vat-pdf-ar" href={vatReturnsApi.pdfUrl(exportRange, "ar")} target="_blank" rel="noopener noreferrer"><FileText size={13} />{t("pdfAr")}</a>
                        <a className={button} data-testid="vat-csv" href={vatReturnsApi.csvUrl(exportRange, locale)}><Download size={13} />{t("csv")}</a>
                    </div>
                )}
            </div>

            <div className="flex flex-wrap items-end gap-3 mb-5 bg-surface border border-border rounded-xl p-4">
                <label className="flex flex-col gap-1 text-[11px] font-semibold text-muted">
                    {t("quarter")}
                    <select className={input} value={quarter ?? ""} data-testid="vat-quarter"
                            onChange={e => { if (e.target.value) setRange({ from: e.target.value, to: quarterEnd(e.target.value) }); }}>
                        {!quarter && <option value="">{t("customRange")}</option>}
                        {quarters.map(q => <option key={q} value={q}>{formatDate(q)}</option>)}
                    </select>
                </label>
                <label className="flex flex-col gap-1 text-[11px] font-semibold text-muted">
                    {t("from")}
                    <input type="date" className={input} value={range.from} data-testid="vat-from"
                           onChange={e => setRange(r => ({ ...r, from: e.target.value }))} />
                </label>
                <label className="flex flex-col gap-1 text-[11px] font-semibold text-muted">
                    {t("to")}
                    <input type="date" className={input} value={range.to} data-testid="vat-to"
                           onChange={e => setRange(r => ({ ...r, to: e.target.value }))} />
                </label>
                {rangeError && <p role="alert" className="text-xs text-error self-center" data-testid="vat-range-error">{rangeError}</p>}
                {data && !loading && (
                    <span data-testid="vat-status"
                          className={`flex items-center gap-1 px-3 py-1.5 rounded-lg text-xs font-semibold border ${
                              data.status === "FILED" ? "bg-success/10 text-success border-success/30" : "bg-input text-muted border-border"}`}>
                        {data.status === "FILED" ? <Lock size={13} /> : <Unlock size={13} />}
                        {t(`status${data.status}`)}
                        {data.filedAt && <> · <bdi dir="ltr">{formatDate(data.filedAt.slice(0, 10))}</bdi></>}
                        {data.filedByName && <> · {t("filedBy", { name: data.filedByName })}</>}
                        {data.filingReference && <> · <bdi dir="ltr">{data.filingReference}</bdi></>}
                        {outputAtFiling(data) && <> · <span data-testid="vat-output-at-filing">{outputAtFiling(data)}</span></>}
                    </span>
                )}
                {data?.outputCheck && !loading && (
                    <span data-testid="vat-check"
                          className={`flex items-center gap-1 px-3 py-1.5 rounded-lg text-xs font-semibold border ${
                              data.outputCheck.ok ? "bg-success/10 text-success border-success/30" : "bg-error/10 text-error border-error/30"}`}>
                        {data.outputCheck.ok ? <CheckCircle2 size={13} /> : <AlertTriangle size={13} />}
                        {data.outputCheck.ok ? t("checkOk") : t("checkDiff", { amount: fmtAmount(data.outputCheck.difference) })}
                    </span>
                )}
            </div>

            {loadError && <LoadErrorBanner message={loadError} onRetry={() => load(range)} />}

            {loading ? (
                <div className="space-y-3 animate-pulse">{[1, 2, 3].map(i => <div key={i} className="bg-input rounded-xl h-12" />)}</div>
            ) : data ? (
                <>
                    <VatReturnView data={data} locale={locale} />
                    {data.commercialWithoutVat !== 0 && (
                        <p className="mt-3 text-xs text-warning" data-testid="vat-commercial">
                            {t("commercialWithoutVat", { amount: fmtAmount(data.commercialWithoutVat) })}
                        </p>
                    )}
                    {!!data.inputVatOther && (
                        <p className="mt-2 text-xs text-warning" data-testid="vat-input-other">
                            {t("inputVatOther", { amount: fmtAmount(data.inputVatOther) })}
                        </p>
                    )}
                    {!!data.inputVatOnExempt && (
                        <p className="mt-2 text-xs text-warning" data-testid="vat-input-exempt">
                            {t("inputVatOnExempt", { amount: fmtAmount(data.inputVatOnExempt) })}
                        </p>
                    )}
                    <p className="mt-3 text-xs text-muted">{data.status === "RANGE" ? t("rangeNote") : t("lockNote")}</p>

                    {canFile && data.status !== "FILED" && data.status !== "RANGE" && data.reasonRequired && data.outputCheck && (
                        <div className="mt-5 bg-error/5 border border-error/30 rounded-xl p-4" data-testid="vat-override">
                            <p className="text-xs font-semibold text-error flex items-center gap-1">
                                <AlertTriangle size={13} />{t("reasonTitle", { amount: fmtAmount(data.outputCheck.difference) })}
                            </p>
                            <p className="text-xs text-muted mt-1">
                                {t("reasonHelp", { amount: fmtAmount(data.outputCheck.difference), min: MIN_OVERRIDE_REASON })}
                            </p>
                            <label className="flex flex-col gap-1 text-[11px] font-semibold text-muted mt-3">
                                {t("reasonLabel")}
                                <textarea className={`${input} w-full`} rows={2} value={overrideReason} data-testid="vat-override-reason"
                                          onChange={e => setOverrideReason(e.target.value)} />
                            </label>
                        </div>
                    )}
                    {canFile && data.status !== "FILED" && data.status !== "RANGE" && (
                        <div className="mt-5 flex flex-wrap items-end gap-3 bg-surface border border-border rounded-xl p-4">
                            <label className="flex flex-col gap-1 text-[11px] font-semibold text-muted">
                                {t("reference")}
                                <input className={input} value={reference} onChange={e => setReference(e.target.value)} data-testid="vat-reference" />
                            </label>
                            <button type="button" data-testid="vat-file"
                                    disabled={busy || !data.canFile || (!!data.reasonRequired && overrideReason.trim().length < MIN_OVERRIDE_REASON)}
                                    onClick={() => setConfirm("file")}
                                    className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold disabled:opacity-50">
                                <Lock size={13} />{t("markFiled")}
                            </button>
                            {!data.canFile && data.cannotFileReason && (
                                <span className="text-xs text-muted">{serverText(tCommon, { code: data.cannotFileReason, message: "" })}</span>
                            )}
                        </div>
                    )}
                    {canFile && data.status === "FILED" && data.id && (
                        <button type="button" disabled={busy} data-testid="vat-reopen" className={`${button} mt-5`}
                                onClick={() => setConfirm("reopen")}>
                            <Unlock size={13} />{t("reopen")}
                        </button>
                    )}
                    {actionError && <p className="mt-2 text-xs text-error" data-testid="vat-error">{actionError}</p>}
                    {/* PR #361 R1: the app's dialog; re-opening asks for its reason in the dialog. */}
                    <ConfirmDialog
                        isOpen={confirm !== null}
                        onClose={() => setConfirm(null)}
                        isLoading={busy}
                        isDestructive={confirm === "reopen"}
                        title={confirm === "reopen" ? t("reopen") : t("markFiled")}
                        description={confirm === "reopen" ? t("reopenPrompt") : t("fileConfirm")}
                        confirmText={confirm === "reopen" ? t("reopen") : t("markFiled")}
                        cancelText={t("cancel")}
                        confirmTestId="vat-confirm"
                        confirmDisabled={confirm === "reopen" && !reopenReason.trim()}
                        onConfirm={() => {
                            if (confirm === "file") act(() => data.reasonRequired && data.outputCheck
                                ? vatReturnsApi.file(periodStart, reference, overrideReason.trim(), data.outputCheck.difference)
                                : vatReturnsApi.file(periodStart, reference));
                            if (confirm === "reopen" && data.id) act(() => vatReturnsApi.reopen(data.id!, reopenReason.trim()));
                        }}
                    >
                        {confirm === "reopen" && (
                            <textarea className={`${input} w-full`} rows={3} value={reopenReason} data-testid="vat-reopen-reason"
                                      placeholder={t("reopenReason")} onChange={e => setReopenReason(e.target.value)} />
                        )}
                    </ConfirmDialog>
                </>
            ) : null}

            {filings.length > 0 && (
                <div className="mt-8">
                    <h2 className="text-sm font-bold mb-2">{t("history")}</h2>
                    <ul className="text-xs space-y-1" data-testid="vat-history">
                        {filings.map(f => (
                            <li key={f.id}>
                                <bdi dir="ltr">{formatDate(f.periodStart)} – {formatDate(f.periodEnd)}</bdi> · {t(`status${f.status}`)}
                                {f.filedAt && <> · <bdi dir="ltr">{formatDate(f.filedAt.slice(0, 10))}</bdi></>}
                                {f.filedByName && <> · {t("filedBy", { name: f.filedByName })}</>}
                                {f.netVat != null && <> · <bdi dir="ltr">{fmtAmount(f.netVat)}</bdi></>}
                                {outputAtFiling(f) && <> · {outputAtFiling(f)}</>}
                                {f.reopenReason && <> · {f.reopenReason}</>}
                            </li>
                        ))}
                    </ul>
                </div>
            )}
        </div>
    );
}
