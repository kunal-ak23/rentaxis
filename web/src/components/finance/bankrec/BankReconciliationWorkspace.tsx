"use client";

import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, BadgeCheck, CheckCheck, Download, Link2, ListChecks, Lock, MoreHorizontal, RotateCcw, Sparkles, Undo2 } from "lucide-react";
import { Link } from "@/i18n/routing";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { ApiError } from "@/lib/api/facilities";
import { fmtAmount } from "@/lib/api/ledger";
import {
    bankRecApi,
    dmy,
    sumCents,
    type BookItem,
    type ClearSuggestion,
    type Match,
    type StatementLine,
    type Workspace,
} from "@/lib/api/bankRec";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { LineActionDialog, actionsFor } from "./LineActionDialog";
import { Modal } from "./Modal";
import { ReconciliationPanel } from "./ReconciliationPanel";
import { GlSummaryCard } from "./GlSummaryCard";
import { Money } from "./Money";
import { serverText } from "./serverText";
import { button, field, label, primary, small, td, th } from "./styles";

type State = "UNMATCHED" | "SUGGESTED" | "ALL";

/** Text or amount: "50,000" and "50000" both find 50,000.00. */
export function matchesQuery(q: string, text: (string | null | undefined)[], amount: number): boolean {
    const s = q.trim().toLowerCase();
    if (!s) return true;
    const n = Number(s.replace(/,/g, ""));
    if (!Number.isNaN(n) && Math.abs(Math.abs(amount) - Math.abs(n)) < 0.005) return true;
    return text.some(x => x && x.toLowerCase().includes(s));
}

/**
 * Two panes: statement lines on the start side (left in English, right in
 * Arabic — the grid follows the reading direction), book items on the end
 * side. Suggestions are tinted and share a badge with their pair; selecting
 * rows on both sides shows the Σ footer with Match.
 */
export function BankReconciliationWorkspace({ bankAccountId }: { bankAccountId: string }) {
    const t = useTranslations("BankRec");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const { data: session } = useSession();
    const allowed = hasPermission(session?.user?.role as UserRole | undefined, "canReconcileBank");

    const [from, setFrom] = useState("");
    const [to, setTo] = useState("");
    const [state, setState] = useState<State>("ALL");
    const [query, setQuery] = useState("");
    const [ws, setWs] = useState<Workspace | null>(null);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [notice, setNotice] = useState<string | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [busy, setBusy] = useState(false);
    const [selLines, setSelLines] = useState<Set<string>>(new Set());
    const [selItems, setSelItems] = useState<Set<string>>(new Set());
    const [selOpen, setSelOpen] = useState<Set<string>>(new Set());
    const [acting, setActing] = useState<StatementLine[] | null>(null);
    // Bumped after every workspace mutation (confirm/reject a suggestion, a
    // manual match, undo, a line action) so the ReconciliationPanel below —
    // which loads its own figures independently — re-fetches instead of going
    // stale until the page is reloaded (F14-47).
    const [recRefresh, setRecRefresh] = useState(0);

    const load = useCallback(async () => {
        setLoadError(null);
        try {
            setWs(await bankRecApi.workspace(bankAccountId, { from, to, state }));
            setSelLines(new Set());
            setSelItems(new Set());
            setSelOpen(new Set());
        } catch (err) {
            setLoadError(err instanceof ApiError ? serverText(t, err) : tCommon("loadFailed"));
        }
    }, [bankAccountId, from, to, state, t, tCommon]);

    useEffect(() => {
        if (allowed) load();
    }, [allowed, load]);

    const badge = useMemo(() => {
        const m = new Map<string, number>();
        ws?.matches.forEach((x, i) => m.set(x.id, i + 1));
        return m;
    }, [ws]);
    const matchById = useMemo(() => new Map((ws?.matches ?? []).map(m => [m.id, m])), [ws]);

    const lines = (ws?.statementLines ?? []).filter(l => matchesQuery(query, [l.description, l.reference, l.chequeNo], l.amount));
    const items = (ws?.bookItems ?? []).filter(i => matchesQuery(query, [i.narration, i.entryNumber, i.counterAccount, i.chequeNo], i.amount));
    const sumS = sumCents((ws?.statementLines ?? []).filter(l => selLines.has(l.id)).map(l => l.amount));
    const openingItems = (ws?.openingItems ?? []).filter(o => matchesQuery(query, [o.description, o.reference, o.chequeNo], o.amount));
    const sumB = sumCents([
        ...(ws?.bookItems ?? []).filter(i => selItems.has(i.journalLineId)).map(i => i.amount),
        ...(ws?.openingItems ?? []).filter(o => selOpen.has(o.id)).map(o => o.amount),
    ]);
    const bookSelected = selItems.size + selOpen.size;
    const selected = selLines.size + bookSelected;
    const oneSided = selLines.size === 0 || bookSelected === 0;
    const canMatch = selected >= 2 && (oneSided ? (selLines.size === 0 ? sumB : sumS) === 0 : sumS === sumB);
    const suggestions = (ws?.matches ?? []).filter(m => m.status === "SUGGESTED");
    const clears = ws?.clearSuggestions ?? [];
    const highClears = clears.filter(c => c.confidence === "HIGH");
    const clearByLine = useMemo(() => new Map((ws?.clearSuggestions ?? []).map((c, i) => [c.statementLineId, { c, n: i + 1 }])), [ws]);

    const act = async (fn: () => Promise<string | null>) => {
        setBusy(true);
        setError(null);
        setNotice(null);
        try {
            const msg = await fn();
            if (msg) setNotice(msg);
            await load();
            setRecRefresh(v => v + 1);
        } catch (err) {
            setError(serverText(t, err));
        } finally {
            setBusy(false);
        }
    };

    const toggle = (set: Set<string>, id: string, update: (s: Set<string>) => void) => {
        const n = new Set(set);
        if (n.has(id)) n.delete(id); else n.add(id);
        update(n);
    };

    if (!allowed) return <div className="p-6 text-sm text-muted">{t("accessDenied")}</div>;

    const rowTone = (status: string | null) =>
        status === "SUGGESTED" ? "bg-warning/10" : status === "CONFIRMED" ? "bg-success/5" : "";

    const Badge = ({ matchId }: { matchId: string | null }) => {
        if (!matchId) return null;
        const m = matchById.get(matchId);
        return (
            <span data-testid={`badge-${badge.get(matchId)}`} title={m ? t(`method_${m.method}`) : undefined}
                  className={`inline-block min-w-5 text-center px-1 rounded text-[10px] font-bold ${m?.status === "SUGGESTED" ? "bg-warning/30" : "bg-success/20"}`}>
                #{badge.get(matchId)}
            </span>
        );
    };

    const lineActions = (l: StatementLine) => {
        const inSel = selLines.has(l.id) && selLines.size > 1;
        const ls = inSel ? (ws?.statementLines ?? []).filter(x => selLines.has(x.id)) : [l];
        return actionsFor(ls).length > 0 ? ls : null;
    };

    return (
        <div className="p-4 md:p-6 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="flex items-center gap-2">
                    <Link href="/dashboard/finance/bank-reconciliation" className={small} aria-label={t("title")}><ArrowLeft size={12} className="rtl:rotate-180" /></Link>
                    <h1 className="text-xl font-bold tracking-tight">{t("title")}</h1>
                </div>
                <div className="flex flex-wrap gap-2">
                    <button type="button" className={button} disabled={busy || !!ws?.needsLeaf} data-testid="auto-match"
                            onClick={() => act(async () => {
                                const r = await bankRecApi.autoMatch(bankAccountId, { from, to });
                                return `${t("autoMatched", { count: r.proposed })} · ${t("clearsSuggested", { count: r.clearSuggested ?? 0 })}`;
                            })}><Sparkles size={13} />{t("autoMatch")}</button>
                    <button type="button" className={button} disabled={busy || suggestions.length === 0} data-testid="confirm-high"
                            onClick={() => act(async () => {
                                const r = await bankRecApi.confirmAll(bankAccountId, { from, to });
                                return t("confirmedCount", { count: r.confirmed });
                            })}><CheckCheck size={13} />{t("confirmAllHigh")}</button>
                    <button type="button" className={button} disabled={busy || highClears.length === 0} data-testid="post-high-clearings"
                            onClick={() => act(async () => {
                                const r = await bankRecApi.clearSuggested(bankAccountId, { from, to, confidence: "HIGH" });
                                return t("clearingsPosted", { count: r.posted, numbers: r.entryNumbers.join(", ") });
                            })}><BadgeCheck size={13} />{t("postHighClearings", { count: highClears.length })}</button>
                    <Link className={button} href={`/dashboard/finance/bank-reconciliation/${bankAccountId}/clearings`} data-testid="open-clear-review">
                        <ListChecks size={13} />{t("reviewOpen")}
                    </Link>
                    <a className={button} href={bankRecApi.linesCsvUrl(bankAccountId, { from, to, lang: locale })} download><Download size={13} />{t("exportCsv")}</a>
                </div>
            </div>

            <form className="flex flex-wrap items-end gap-3" onSubmit={e => { e.preventDefault(); load(); }}>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("from")}</span>
                    <input type="date" className={field} value={from} onChange={e => setFrom(e.target.value)} data-testid="ws-from" /></label>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("to")}</span>
                    <input type="date" className={field} value={to} onChange={e => setTo(e.target.value)} data-testid="ws-to" /></label>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("state")}</span>
                    <select className={field} value={state} onChange={e => setState(e.target.value as State)} data-testid="ws-state">
                        {(["UNMATCHED", "SUGGESTED", "ALL"] as State[]).map(s => <option key={s} value={s}>{t(`state_${s}`)}</option>)}
                    </select></label>
                <label className="text-xs flex-1 min-w-40"><span className={`${label} block mb-1`}>{t("search")}</span>
                    <input className={`${field} w-full`} value={query} onChange={e => setQuery(e.target.value)} data-testid="ws-search" /></label>
            </form>

            <GlSummaryCard bankAccountId={bankAccountId} refreshKey={recRefresh} />
            <ReconciliationPanel bankAccountId={bankAccountId} onChanged={load} refreshKey={recRefresh} />
            {ws?.reconciledThrough && (
                <div className="text-xs text-muted bg-input rounded-lg px-3 py-2 flex items-center gap-1" data-testid="ws-locked">
                    <Lock size={12} />{t("lockedThrough", { date: dmy(ws.reconciledThrough) })}
                </div>
            )}

            {loadError && <LoadErrorBanner message={loadError} onRetry={load} />}
            {ws?.needsLeaf && <div className="text-xs text-warning bg-warning/10 rounded-lg px-3 py-2">{t("needsLeaf")}</div>}
            {notice && <div className="text-xs text-success bg-success/10 rounded-lg px-3 py-2" data-testid="ws-notice">{notice}</div>}
            {error && <div role="alert" className="text-xs text-error bg-error/10 rounded-lg px-3 py-2" data-testid="ws-error">{error}</div>}

            {suggestions.length > 0 && (
                <div className="bg-surface border border-border rounded-xl p-3 space-y-1" data-testid="suggestions">
                    <div className={label}>{t("suggested")}</div>
                    {suggestions.map(m => <SuggestionRow key={m.id} m={m} n={badge.get(m.id) ?? 0} busy={busy}
                        onConfirm={() => act(async () => { await bankRecApi.confirm(m.id); return null; })}
                        onReject={() => act(async () => { await bankRecApi.undo(m.id, { reason: "Rejected" }); return null; })} />)}
                </div>
            )}

            {clears.length > 0 && (
                <div className="bg-surface border border-border rounded-xl p-3 space-y-1" data-testid="clear-suggestions">
                    <div className={label}>{t("clearSuggestionsTitle")}</div>
                    <p className="text-[11px] text-muted">{t("clearSuggestionsHint")}</p>
                    {clears.map((c, i) => <ClearRow key={c.statementLineId} c={c} n={i + 1} busy={busy}
                        line={(ws?.statementLines ?? []).find(l => l.id === c.statementLineId)}
                        onPost={() => act(async () => {
                            const r = await bankRecApi.clearCheques([c.statementLineId], c.chequeIds);
                            return t("posted", { numbers: r.entryNumbers.join(", ") });
                        })} />)}
                </div>
            )}

            {/* F14-05: side by side only from a 1700-px window; below it the two panes stack, so the
                statement pane gets the full width instead of ~560 px at a 1568-px window. */}
            <div className="grid grid-cols-1 min-[1700px]:grid-cols-2 gap-4" data-testid="panes">
                <section className="bg-surface border border-border rounded-xl overflow-x-auto" data-testid="pane-statement">
                    <h2 className="px-3 pt-3 text-sm font-bold">{t("statement")}</h2>
                    {/* F14-05: compact cells, long text cut (full text on hover), the value date only when it
                        differs, so Amount and the actions fit a half-width pane; the actions column also sticks
                        to the inline end (the left edge in Arabic) when the pane does scroll. */}
                    <table className="w-full table-fixed">
                        <thead><tr>
                            <th className={`${thS} w-6`} /><th className={`${thS} w-20`}>{t("date")}</th>
                            <th className={thS}>{t("description")}</th>
                            <th className={`${thS} w-24`}><span className="block truncate" title={t("reference")}>{t("reference")}</span></th>
                            <th className={`${thS} w-24`}><span className="block truncate" title={t("chequeNo")}>{t("chequeNo")}</span></th>
                            <th className={`${thS} w-24 text-end`}>{t("amount")}</th>
                            <th className={`${thS} w-10 ${stickyEnd}`}><span className="sr-only">{t("actions")}</span></th>
                        </tr></thead>
                        <tbody className="divide-y divide-border">
                            {lines.map(l => (
                                <tr key={l.id} className={rowTone(l.matchStatus ?? (clearByLine.has(l.id) ? "SUGGESTED" : null))} data-testid={`sl-${l.description}`}>
                                    <td className={tdS}>
                                        {!l.matchId && clearByLine.has(l.id) && (
                                            <span data-testid={`clear-badge-${clearByLine.get(l.id)!.n}`} title={t("clearSuggestionsTitle")}
                                                  className="inline-block min-w-5 text-center px-1 rounded text-[10px] font-bold bg-warning/30 me-1">
                                                C{clearByLine.get(l.id)!.n}
                                            </span>
                                        )}
                                        {l.matchId ? <Badge matchId={l.matchId} /> : (
                                            <input type="checkbox" aria-label={l.description} checked={selLines.has(l.id)} data-testid={`sel-sl-${l.description}`}
                                                   onChange={() => toggle(selLines, l.id, setSelLines)} />
                                        )}
                                    </td>
                                    <td className={tdS}>
                                        <bdi dir="ltr" className="whitespace-nowrap">{dmy(l.txnDate)}</bdi>
                                        {l.valueDate && l.valueDate !== l.txnDate && (
                                            <span className="block text-[10px] text-muted" title={t("valueDate")} data-testid={`vd-${l.id}`}>
                                                {t("valueDate")} <bdi dir="ltr">{dmy(l.valueDate)}</bdi>
                                            </span>
                                        )}
                                    </td>
                                    <td className={tdS}><span className="block truncate" title={l.description}>{l.description}</span></td>
                                    <td className={tdS}><span className="block truncate" title={l.reference ?? undefined}>{l.reference ?? ""}</span></td>
                                    <td className={tdS}>
                                        <span className="block truncate" title={l.chequeNo ?? undefined}>{l.chequeNo ?? ""}</span>
                                        {l.draweeAccountNo && (
                                            <span className="block truncate text-[10px] text-muted" title={`${t("draweeAccount")} ${l.draweeAccountNo}`}
                                                  data-testid={`sl-drawee-${l.id}`}>
                                                {t("draweeAccount")} <bdi dir="ltr">{l.draweeAccountNo}</bdi>
                                            </span>
                                        )}
                                    </td>
                                    <td className={`${tdS} text-end whitespace-nowrap`}><Money v={l.amount} /></td>
                                    <td className={`${tdS} text-end whitespace-nowrap ${stickyEnd}`} data-testid={`sl-actions-${l.id}`}>
                                        {/* F14-05: one menu button per row, whatever the row offers. */}
                                        <RowMenu lineId={l.id} description={l.description} busy={busy}
                                            m={l.matchStatus === "CONFIRMED" ? matchById.get(l.matchId!) : undefined}
                                            onActions={lineActions(l) ? () => setActing(lineActions(l)) : null}
                                            onUndo={(reverse, on) => act(async () => {
                                                await bankRecApi.undo(l.matchId!, reverse ? { reverseCreated: true, reverseOn: on } : {});
                                                return null;
                                            })} />
                                    </td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </section>
                <section className="bg-surface border border-border rounded-xl overflow-x-auto" data-testid="pane-books">
                    <h2 className="px-3 pt-3 text-sm font-bold">{t("books")}</h2>
                    <table className="w-full">
                        <thead><tr>
                            <th className={th} /><th className={th}>{t("date")}</th><th className={th}>{t("docNumber")}</th>
                            <th className={th}>{t("narration")}</th><th className={th}>{t("counterAccount")}</th>
                            <th className={`${th} text-end`}>{t("amount")}</th>
                        </tr></thead>
                        <tbody className="divide-y divide-border">
                            {items.map(i => (
                                <tr key={i.journalLineId} className={rowTone(i.matchStatus)} data-testid={`bi-${i.entryNumber}`}>
                                    <td className={td}>
                                        {i.matchId ? <Badge matchId={i.matchId} /> : (
                                            <input type="checkbox" aria-label={i.entryNumber} checked={selItems.has(i.journalLineId)}
                                                   data-testid={`sel-bi-${i.entryNumber}`} onChange={() => toggle(selItems, i.journalLineId, setSelItems)} />
                                        )}
                                    </td>
                                    <td className={td}><bdi dir="ltr">{dmy(i.entryDate)}</bdi></td>
                                    <td className={td}>{i.entryNumber}</td>
                                    <td className={td}>{i.narration ?? ""}</td>
                                    <td className={td}>{i.counterAccount ?? ""}</td>
                                    <td className={`${td} text-end`}><BookAmount i={i} /></td>
                                </tr>
                            ))}
                            {openingItems.map(o => (
                                <tr key={o.id} className={rowTone(o.matchStatus)} data-testid={`oi-${o.description}`}>
                                    <td className={td}>
                                        {o.matchId ? <Badge matchId={o.matchId} /> : (
                                            <input type="checkbox" aria-label={o.description} checked={selOpen.has(o.id)}
                                                   data-testid={`sel-oi-${o.description}`} onChange={() => toggle(selOpen, o.id, setSelOpen)} />
                                        )}
                                    </td>
                                    <td className={td}><bdi dir="ltr">{dmy(o.itemDate)}</bdi></td>
                                    <td className={td}><span className="px-1.5 rounded bg-input text-[10px]">{t("openingItem")}</span></td>
                                    <td className={td}>{o.description}</td>
                                    <td className={td}>{o.chequeNo ?? ""}</td>
                                    <td className={`${td} text-end`}><Money v={o.amount} /></td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </section>
            </div>

            {/* F14-05: z-10, above the statement pane's sticky Actions column
                (z-[1]) — the footer must never sit under it. */}
            <div className="sticky bottom-0 z-10 bg-surface border border-border rounded-xl px-4 py-3 flex flex-wrap items-center gap-4 text-xs" data-testid="sigma-footer">
                <span>{t("sumStatement")}: <Money v={sumS / 100} strong testId="sum-statement" /></span>
                <span>{t("sumBook")}: <Money v={sumB / 100} strong testId="sum-book" /></span>
                <span>{t("difference")}: <Money v={(sumS - sumB) / 100} strong testId="sum-difference" /></span>
                <span className="flex-1 text-muted">{selected === 0 ? t("selectToMatch") : ""}</span>
                <button type="button" className={primary} disabled={busy || !canMatch} data-testid="match"
                        onClick={() => act(async () => {
                            await bankRecApi.match({ statementLineIds: [...selLines], journalLineIds: [...selItems],
                                ...(selOpen.size ? { openingItemIds: [...selOpen] } : {}) });
                            return null;
                        })}><Link2 size={13} />{t("match")}</button>
            </div>

            {acting && (
                <LineActionDialog lines={acting} onClose={() => setActing(null)}
                                  onDone={r => { setActing(null); setNotice(t("posted", { numbers: r.entryNumbers.join(", ") })); load(); setRecRefresh(v => v + 1); }} />
            )}
        </div>
    );
}

/** The statement pane's tighter cells (F14-05). */
const thS = th.replace("px-3", "px-2");
const tdS = td.replace("px-3", "px-2");

/** The actions cell: pinned to the inline end (right in English, left in Arabic) with the pane's own background. */
const stickyEnd = "sticky end-0 bg-surface z-[1] shadow-[inset_1px_0_0_var(--color-border)] rtl:shadow-[inset_-1px_0_0_var(--color-border)]";

function BookAmount({ i }: { i: BookItem }) {
    return <Money v={i.amount} />;
}

function SuggestionRow({ m, n, busy, onConfirm, onReject }: {
    m: Match; n: number; busy: boolean; onConfirm: () => void; onReject: () => void;
}) {
    const t = useTranslations("BankRec");
    return (
        <div className="flex flex-wrap items-center gap-2 text-xs" data-testid={`suggestion-${n}`}>
            <span className="font-bold">#{n}</span>
            <span>{t(`method_${m.method}`)}</span>
            {m.confidence && <span className="text-muted">{t(`confidence_${m.confidence}`)}</span>}
            <bdi dir="ltr" className="tabular-nums">{fmtAmount(m.statementLineIds.length ? m.statementTotal : m.bookTotal)}</bdi>
            <button type="button" className={small} disabled={busy} onClick={onConfirm} data-testid={`confirm-${n}`}>{t("confirm")}</button>
            <button type="button" className={small} disabled={busy} onClick={onReject} data-testid={`reject-${n}`}>{t("reject")}</button>
        </div>
    );
}

/** A deposited cheque (or one deposit day's cheques) a credit line clears, with its posting button (changeset 208). */
function ClearRow({ c, n, line, busy, onPost }: {
    c: ClearSuggestion; n: number; line: StatementLine | undefined; busy: boolean; onPost: () => void;
}) {
    const t = useTranslations("BankRec");
    return (
        <div className="flex flex-wrap items-center gap-2 text-xs" data-testid={`clear-suggestion-${n}`}>
            <span className="font-bold">C{n}</span>
            <span className="text-muted">{line ? <bdi dir="ltr">{dmy(line.txnDate)}</bdi> : null}</span>
            <span>{line?.description}</span>
            <ArrowRight size={11} className="rtl:rotate-180" aria-hidden />
            <span className="font-semibold" data-testid={`clear-cheques-${n}`}>{c.chequeLabels.join(", ")}</span>
            <span className="text-muted">{t(`clearMethod_${c.method}`)}</span>
            <span className={`px-1.5 rounded text-[10px] ${c.confidence === "HIGH" ? "bg-success/15 text-success" : "bg-warning/20"}`}
                  data-testid={`clear-confidence-${n}`}>{t(`confidence_${c.confidence}`)}</span>
            <bdi dir="ltr" className="tabular-nums">{fmtAmount(c.amount)}</bdi>
            <button type="button" className={small} disabled={busy} onClick={onPost} data-testid={`post-clearing-${n}`}>{t("postClearing")}</button>
        </div>
    );
}

/**
 * F14-05: a statement row's actions behind one button — undo, undo and reverse
 * (only where the server can do it: a BNK or a BPC; PR #353 review), and the
 * create/record actions. The menu is positioned against the viewport so the
 * pane's sideways scroller can never clip it; undo-and-reverse asks for the
 * reversal date first (the entry's own date while its period is open, else today).
 */
function RowMenu({ lineId, description, m, busy, onActions, onUndo }: {
    lineId: string; description: string; m: Match | undefined; busy: boolean;
    onActions: (() => void) | null; onUndo: (reverse: boolean, on?: string) => void;
}) {
    const t = useTranslations("BankRec");
    const [pos, setPos] = useState<{ top: number; bottom: number; start: number; up: boolean } | null>(null);
    const [asking, setAsking] = useState(false);
    const [on, setOn] = useState(m?.reverseOnDefault ?? "");
    const buttonRef = useRef<HTMLButtonElement>(null);
    const menuRef = useRef<HTMLDivElement>(null);
    const rtl = typeof document !== "undefined" && document.documentElement.dir === "rtl";

    const isOpen = !!pos;
    const items = () => Array.from(menuRef.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:not(:disabled)') ?? []);

    /** Closes the menu; `refocus` returns focus to the trigger (keyboard close, or an item chosen). */
    const close = useCallback((refocus: boolean) => {
        setPos(null);
        if (refocus) buttonRef.current?.focus();
    }, []);

    // PR #357 R1 P2-4: focus moves into the menu when it opens, and it flips upward
    // when there is no room below the trigger (the last rows of a tall pane).
    useLayoutEffect(() => {
        if (!isOpen) return;
        const menu = menuRef.current;
        if (menu && pos && !pos.up && pos.top + menu.offsetHeight > window.innerHeight) {
            setPos({ ...pos, up: true });
            return;
        }
        items()[0]?.focus();
        // Only when it opens, not on every re-position.
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [isOpen, pos?.up]);

    useEffect(() => {
        if (!isOpen) return;
        const onMouseDown = (e: MouseEvent) => {
            const target = e.target as Node;
            if (menuRef.current?.contains(target) || buttonRef.current?.contains(target)) return;
            close(false);
        };
        // A scroll inside the menu is the user reading it; only the page or pane moving closes it.
        const onScroll = (e: Event) => {
            if (menuRef.current && e.target instanceof Node && menuRef.current.contains(e.target)) return;
            close(false);
        };
        const onResize = () => close(false);
        document.addEventListener("mousedown", onMouseDown);
        window.addEventListener("scroll", onScroll, true);
        window.addEventListener("resize", onResize);
        return () => {
            document.removeEventListener("mousedown", onMouseDown);
            window.removeEventListener("scroll", onScroll, true);
            window.removeEventListener("resize", onResize);
        };
    }, [isOpen, close]);

    const onMenuKeyDown = (e: React.KeyboardEvent<HTMLDivElement>) => {
        const list = items();
        const at = list.indexOf(document.activeElement as HTMLButtonElement);
        switch (e.key) {
            case "ArrowDown": e.preventDefault(); list[(at + 1) % list.length]?.focus(); break;
            case "ArrowUp": e.preventDefault(); list[(at - 1 + list.length) % list.length]?.focus(); break;
            case "Home": e.preventDefault(); list[0]?.focus(); break;
            case "End": e.preventDefault(); list[list.length - 1]?.focus(); break;
            case "Escape": e.preventDefault(); close(true); break;
            // Tab leaves the menu from its trigger: focus goes back there and the browser's
            // own Tab then moves on to the next control in the row, as it did before.
            case "Tab": close(true); break;
        }
    };

    if (!m && !onActions) return null;
    const open = () => {
        const r = buttonRef.current?.getBoundingClientRect();
        // The menu's inline end lines up with the button's (its left edge in Arabic).
        setPos(r ? { top: r.bottom + 4, bottom: window.innerHeight - r.top + 4, start: rtl ? r.left : window.innerWidth - r.right, up: false }
                 : { top: 0, bottom: 0, start: 0, up: false });
    };
    const choose = (fn: () => void) => { close(true); fn(); };
    const item = "w-full flex items-center gap-2 px-3 py-2 text-xs text-start hover:bg-input cursor-pointer disabled:opacity-50";
    return (
        <>
            <button ref={buttonRef} type="button" className={small} aria-label={t("actions")} aria-haspopup="menu"
                    aria-expanded={isOpen} aria-controls={isOpen ? `row-menu-list-${lineId}` : undefined}
                    data-testid={`row-menu-${lineId}`} onClick={() => (pos ? close(false) : open())}
                    onKeyDown={e => { if (e.key === "ArrowDown" && !pos) { e.preventDefault(); open(); } }}>
                <MoreHorizontal size={12} />
            </button>
            {/* Portalled: inside the sticky cell the menu would be caught in the cell's own
                stacking context and painted under the next row's sticky cell. Focus is managed
                instead (R1 P2-4): it moves in on open, arrows move within, Escape/Tab return it. */}
            {pos && createPortal(
                <div ref={menuRef} role="menu" id={`row-menu-list-${lineId}`} data-testid={`row-menu-list-${lineId}`}
                     aria-label={t("actions")} onKeyDown={onMenuKeyDown}
                     className="fixed z-50 min-w-48 max-w-80 whitespace-normal bg-surface border border-border rounded-lg shadow-lg py-1"
                     style={{ ...(pos.up ? { bottom: pos.bottom } : { top: pos.top }), ...(rtl ? { left: pos.start } : { right: pos.start }) }}>
                    {m && (
                        <button type="button" role="menuitem" className={item} disabled={busy} data-testid={`undo-${m.id}`}
                                tabIndex={-1} onClick={() => choose(() => onUndo(false))}>
                            <Undo2 size={12} />{t("undo")}
                        </button>
                    )}
                    {m?.reverseOnDefault && (
                        <button type="button" role="menuitem" className={item} disabled={busy} data-testid={`undo-reverse-${m.id}`}
                                title={t("undoReverse")}
                                tabIndex={-1} onClick={() => choose(() => { setOn(m.reverseOnDefault ?? ""); setAsking(true); })}>
                            <RotateCcw size={12} />{t("undoReverse")}
                        </button>
                    )}
                    {onActions && (
                        <button type="button" role="menuitem" className={item} disabled={busy} data-testid={`act-${description}`}
                                tabIndex={-1} onClick={() => choose(onActions)}>
                            <MoreHorizontal size={12} />{t("lineActions")}
                        </button>
                    )}
                </div>,
                document.body,
            )}
            {asking && m && (
                <Modal title={t("undoReverse")} onClose={() => setAsking(false)} testId={`reverse-confirm-${m.id}`}>
                    <div className="flex flex-wrap items-end gap-2 text-xs whitespace-normal text-start">
                        <label><span className={`${label} block mb-1`}>{t("reverseOn")}</span>
                            <input type="date" className={field} value={on} onChange={e => setOn(e.target.value)} data-testid="reverse-on" /></label>
                        <button type="button" className={primary} disabled={busy || !on} data-testid="reverse-go"
                                onClick={() => { setAsking(false); onUndo(true, on); }}>{t("reverseConfirm")}</button>
                        <button type="button" className={button} onClick={() => setAsking(false)}>{t("cancel")}</button>
                    </div>
                </Modal>
            )}
        </>
    );
}
