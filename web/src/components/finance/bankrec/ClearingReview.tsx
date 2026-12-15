"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { useSession } from "next-auth/react";
import { useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, CheckCheck, RotateCcw, X } from "lucide-react";
import { Link } from "@/i18n/routing";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { ApiError } from "@/lib/api/facilities";
import { fmtAmount } from "@/lib/api/ledger";
import { bankRecApi, dmy, type ClearReview, type ClearReviewCheque, type ClearReviewRow } from "@/lib/api/bankRec";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { Money } from "./Money";
import { serverText } from "./serverText";
import { button, field, label, primary, small, td, th } from "./styles";

/**
 * Statement first (client meeting 14 Dec 2026): after the statement is
 * imported, each credit line is shown beside the DEPOSITED cheque it is
 * proposed to clear. The user approves rows in bulk (every high-confidence row
 * with one tick, others one by one) or rejects them. An ambiguous row names no
 * cheque: it is approved only once the user chooses one (a ticked ambiguous
 * row without a choice can still be rejected). Approving clears
 * each cheque on its line's date through the same path as a manual clear.
 */
export function ClearingReview({ bankAccountId }: { bankAccountId: string }) {
    const t = useTranslations("BankRec");
    const tCommon = useTranslations("Common");
    const { data: session } = useSession();
    const allowed = hasPermission(session?.user?.role as UserRole | undefined, "canReconcileBank");

    const [from, setFrom] = useState("");
    const [to, setTo] = useState("");
    const [review, setReview] = useState<ClearReview | null>(null);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [notice, setNotice] = useState<string | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [busy, setBusy] = useState(false);
    const [selected, setSelected] = useState<Set<string>>(new Set());
    // An ambiguous row's chosen cheque, by statement line.
    const [chosen, setChosen] = useState<Map<string, string>>(new Map());

    const load = useCallback(async () => {
        setLoadError(null);
        try {
            setReview(await bankRecApi.clearReview(bankAccountId, { from, to }));
            setSelected(new Set());
            setChosen(new Map());
        } catch (err) {
            setLoadError(err instanceof ApiError ? serverText(t, err) : tCommon("loadFailed"));
        }
    }, [bankAccountId, from, to, t, tCommon]);

    useEffect(() => {
        if (allowed) load();
    }, [allowed, load]);

    const rows = useMemo(() => review?.rows ?? [], [review]);
    const chequesOf = useCallback((r: ClearReviewRow): string[] => {
        if (r.proposedChequeIds.length > 0) return r.proposedChequeIds;
        const c = chosen.get(r.line.id);
        return c ? [c] : [];
    }, [chosen]);
    const high = rows.filter(r => r.confidence === "HIGH");
    const allHigh = high.length > 0 && high.every(r => selected.has(r.line.id));
    const approvable = rows.filter(r => selected.has(r.line.id) && chequesOf(r).length > 0);

    if (!allowed) return <div className="p-6 text-sm text-muted">{t("accessDenied")}</div>;

    const act = async (fn: () => Promise<string | null>) => {
        setBusy(true);
        setError(null);
        setNotice(null);
        try {
            const msg = await fn();
            await load();
            if (msg) setNotice(msg);
        } catch (err) {
            setError(serverText(t, err));
        } finally {
            setBusy(false);
        }
    };

    const toggle = (id: string) => {
        const n = new Set(selected);
        if (n.has(id)) n.delete(id); else n.add(id);
        setSelected(n);
    };

    const toggleHigh = () => {
        const n = new Set(selected);
        high.forEach(r => (allHigh ? n.delete(r.line.id) : n.add(r.line.id)));
        setSelected(n);
    };

    const choose = (lineId: string, chequeId: string) => {
        setChosen(new Map(chosen).set(lineId, chequeId));
        setSelected(new Set(selected).add(lineId));
    };

    return (
        <div className="p-4 md:p-6 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex items-center gap-2">
                    <Link href={`/dashboard/finance/bank-reconciliation/${bankAccountId}`} className={small} aria-label={t("title")}>
                        <ArrowLeft size={12} className="rtl:rotate-180" />
                    </Link>
                    <h1 className="text-xl font-bold tracking-tight">{t("reviewTitle")}</h1>
                </div>
                <div className="flex flex-wrap gap-2">
                    <button type="button" className={button} disabled={busy || selected.size === 0} data-testid="review-reject"
                            onClick={() => act(async () => {
                                const r = await bankRecApi.rejectClearings(bankAccountId, [...selected]);
                                return t("reviewRejectedNotice", { count: r.rejected });
                            })}><X size={13} />{t("reviewReject", { count: selected.size })}</button>
                    <button type="button" className={primary} disabled={busy || approvable.length === 0} data-testid="review-approve"
                            onClick={() => act(async () => {
                                const r = await bankRecApi.approveClearings(bankAccountId,
                                    approvable.map(x => ({ statementLineId: x.line.id, chequeIds: chequesOf(x) })));
                                return t("reviewApproved", { count: r.posted, numbers: r.entryNumbers.join(", ") });
                            })}><CheckCheck size={13} />{t("reviewApprove", { count: approvable.length })}</button>
                </div>
            </div>
            <p className="text-xs text-muted">{t("reviewHint")}</p>
            {review && <p className="text-xs text-muted" data-testid="review-window">{t("reviewWindow", { days: review.windowDays })}</p>}

            <form className="flex flex-wrap items-end gap-3" onSubmit={e => { e.preventDefault(); load(); }}>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("from")}</span>
                    <input type="date" className={field} value={from} onChange={e => setFrom(e.target.value)} data-testid="review-from" /></label>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("to")}</span>
                    <input type="date" className={field} value={to} onChange={e => setTo(e.target.value)} data-testid="review-to" /></label>
            </form>

            {loadError && <LoadErrorBanner message={loadError} onRetry={load} />}
            {review && !review.profileSaved && (
                <div className="text-xs text-warning bg-warning/10 rounded-lg px-3 py-2" data-testid="review-no-profile">{t("reviewNoProfile")}</div>
            )}
            {review && review.profileSaved && !review.chequeNoColumnMapped && (
                <div className="text-xs text-warning bg-warning/10 rounded-lg px-3 py-2" data-testid="review-no-cheque-column">{t("reviewNoChequeColumn")}</div>
            )}
            {notice && <div className="text-xs text-success bg-success/10 rounded-lg px-3 py-2" data-testid="review-notice">{notice}</div>}
            {error && <div role="alert" className="text-xs text-error bg-error/10 rounded-lg px-3 py-2" data-testid="review-error">{error}</div>}

            <section className="bg-surface border border-border rounded-xl overflow-x-auto" data-testid="review-table">
                {review && rows.length === 0 ? (
                    <p className="p-6 text-center text-sm text-muted" data-testid="review-empty">{t("reviewEmpty")}</p>
                ) : (
                    <table className="w-full">
                        <thead><tr>
                            <th className={`${th} w-8`}>
                                <input type="checkbox" aria-label={t("reviewSelectHigh")} title={t("reviewSelectHigh")}
                                       checked={allHigh} disabled={high.length === 0} onChange={toggleHigh} data-testid="review-select-high" />
                            </th>
                            <th className={th}>{t("reviewStatementSide")}</th>
                            <th className={`${th} w-4`} aria-hidden />
                            <th className={th}>{t("reviewBooksSide")}</th>
                            <th className={th}>{t("reviewMatch")}</th>
                        </tr></thead>
                        <tbody className="divide-y divide-border">
                            {rows.map(r => (
                                <ReviewRow key={r.line.id} r={r} checked={selected.has(r.line.id)} busy={busy} chosen={chosen.get(r.line.id)}
                                           onToggle={() => toggle(r.line.id)} onChoose={c => choose(r.line.id, c)} />
                            ))}
                        </tbody>
                    </table>
                )}
            </section>

            {review && review.rejected.length > 0 && (
                <section className="bg-surface border border-border rounded-xl p-3 space-y-1" data-testid="review-rejected">
                    <div className={label}>{t("reviewRejectedTitle")}</div>
                    {review.rejected.map(l => (
                        <div key={l.id} className="flex flex-wrap items-center gap-2 text-xs" data-testid={`rejected-${l.id}`}>
                            <bdi dir="ltr" className="text-muted">{dmy(l.valueDate ?? l.txnDate)}</bdi>
                            <span>{l.description}</span>
                            <Money v={l.amount} />
                            <button type="button" className={small} disabled={busy} data-testid={`restore-${l.id}`}
                                    onClick={() => act(async () => { await bankRecApi.restoreClearings(bankAccountId, [l.id]); return null; })}>
                                <RotateCcw size={11} />{t("reviewRestore")}
                            </button>
                        </div>
                    ))}
                </section>
            )}
        </div>
    );
}

function ReviewRow({ r, checked, chosen, busy, onToggle, onChoose }: {
    r: ClearReviewRow; checked: boolean; chosen: string | undefined; busy: boolean;
    onToggle: () => void; onChoose: (chequeId: string) => void;
}) {
    const t = useTranslations("BankRec");
    const l = r.line;
    const date = l.valueDate ?? l.txnDate;
    const ambiguous = r.proposedChequeIds.length === 0;
    // PR #546 review M-1: an ambiguous deposit-day total cannot be one radio choice; it is matched by hand.
    const manual = ambiguous && r.method === "GROUP";
    const shown = ambiguous ? r.candidates : r.candidates.filter(c => r.proposedChequeIds.includes(c.id));
    const tone = r.confidence === "HIGH" ? "bg-success/15 text-success" : r.confidence === "MEDIUM" ? "bg-warning/20" : "bg-error/10 text-error";
    return (
        <tr className="align-top" data-testid={`review-row-${l.id}`}>
            <td className={td}>
                <input type="checkbox" checked={checked} disabled={busy} onChange={onToggle}
                       aria-label={t("reviewSelectRow", { date: dmy(date), amount: fmtAmount(l.amount) })} data-testid={`review-select-${l.id}`} />
            </td>
            <td className={td}>
                <div className="flex flex-wrap items-baseline gap-x-2">
                    <bdi dir="ltr" className="whitespace-nowrap">{dmy(date)}</bdi>
                    <Money v={l.amount} strong />
                </div>
                <div className="truncate max-w-72" title={l.description}>{l.description}</div>
                {(l.chequeNo || l.draweeAccountNo) && (
                    <div className="text-[10px] text-muted">
                        {l.chequeNo && <span className="me-2">{t("chequeNo")} <bdi dir="ltr">{l.chequeNo}</bdi></span>}
                        {l.draweeAccountNo && <span>{t("draweeAccount")} <bdi dir="ltr">{l.draweeAccountNo}</bdi></span>}
                    </div>
                )}
            </td>
            <td className={`${td} text-muted`}><ArrowRight size={12} className="rtl:rotate-180 mt-1" aria-hidden /></td>
            <td className={td}>
                {ambiguous && (
                    <div className="text-[11px] text-error mb-1" data-testid={`review-choose-${l.id}`}>
                        {t(manual ? "reviewGroupManual" : "reviewChoose")}
                    </div>
                )}
                <div className="space-y-1.5">
                    {shown.map(c => ambiguous && !manual ? (
                        <label key={c.id} className="flex items-start gap-2 cursor-pointer">
                            <input type="radio" name={`choose-${l.id}`} checked={chosen === c.id} disabled={busy}
                                   onChange={() => onChoose(c.id)} data-testid={`review-candidate-${l.id}-${c.id}`}
                                   aria-label={t("reviewChooseCheque", { label: [c.chequeNo, c.payer].filter(Boolean).join(" ") })} />
                            <ChequeCard c={c} />
                        </label>
                    ) : <ChequeCard key={c.id} c={c} />)}
                </div>
            </td>
            <td className={td}>
                <span className={`inline-block px-1.5 rounded text-[10px] font-bold ${tone}`} data-testid={`review-confidence-${l.id}`}>
                    {t(`confidence_${r.confidence}`)}
                </span>
                <div className="text-[11px] mt-1">{t(`clearMethod_${r.method}`)}</div>
                {r.reasons.map(x => (
                    <div key={x} className="text-[10px] text-muted" data-testid={`review-reason-${l.id}-${x}`}>
                        {t.has(`reason_${x}`) ? t(`reason_${x}`) : x}
                    </div>
                ))}
            </td>
        </tr>
    );
}

function ChequeCard({ c }: { c: ClearReviewCheque }) {
    const t = useTranslations("BankRec");
    const where = [c.unit, c.property].filter(Boolean).join(" · ");
    return (
        <div className="text-xs" data-testid={`review-cheque-${c.id}`}>
            <div className="flex flex-wrap items-baseline gap-x-2">
                <span className="font-semibold"><bdi dir="ltr">{c.chequeNo ?? "—"}</bdi></span>
                <span>{c.payer ?? ""}</span>
                <Money v={c.amount} />
            </div>
            {where && <div className="text-[10px] text-muted">{where}</div>}
            <div className="text-[10px] text-muted flex flex-wrap gap-x-2">
                {c.chequeDate && <span>{t("reviewChequeDate", { date: dmy(c.chequeDate) })}</span>}
                <span>{t("reviewDeposited", { date: dmy(c.depositedAt) })}</span>
                <span className={c.inWindow ? "" : "text-warning"}>{t("reviewWindowEnds", { date: dmy(c.windowEnds) })}</span>
            </div>
            {(c.bank || c.routingNumber || c.draweeAccountNo) && (
                <div className="text-[10px] text-muted flex flex-wrap gap-x-2">
                    {c.bank && <span className={c.bankInText ? "text-success" : ""}>{c.bank}{c.bankInText ? ` (${t("reviewInText")})` : ""}</span>}
                    {c.routingNumber && (
                        <span className={c.routingInText ? "text-success" : ""}>
                            {t("reviewRouting", { value: c.routingNumber })}{c.routingInText ? ` (${t("reviewInText")})` : ""}
                        </span>
                    )}
                    {c.draweeAccountNo && (
                        <span className={c.drawee === "SAME" ? "text-success" : c.drawee === "DIFFERENT" ? "text-error" : ""}>
                            {t("draweeAccount")} <bdi dir="ltr">{c.draweeAccountNo}</bdi>
                            {c.drawee === "SAME" ? ` (${t("reviewDraweeSame")})` : c.drawee === "DIFFERENT" ? ` (${t("reviewDraweeDifferent")})` : ""}
                        </span>
                    )}
                </div>
            )}
        </div>
    );
}
