"use client";

import { useCallback, useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { Check, Loader2, Undo2 } from "lucide-react";
import { cn } from "@/lib/utils";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { ApiError } from "@/lib/api/facilities";
import {
    HANDOVER_STAGES, handoverApi, handoverErrorCode,
    type ContractHandover, type HandoverStage,
} from "@/lib/api/handover";

/** Refusal codes with their own message; anything else shows the generic one. */
const KNOWN_CODES = new Set([
    "HANDOVER_CHECKLIST_INCOMPLETE", "HANDOVER_RETURN_NOTE_REQUIRED", "HANDOVER_OUT_OF_ORDER",
    "HANDOVER_NOTHING_TO_RETURN", "HANDOVER_NOT_POSTED", "HANDOVER_CHECKLIST_UNKNOWN_ITEM",
    "HANDOVER_ITEM_REQUIRED", "HANDOVER_TICKED_AND_NOT_APPLICABLE",
]);

/** History entries no person made, each with its own translated line (ContractHandover.systemNotes). */
const SYSTEM_NOTES = new Set(["FILED_BEFORE_TRACKING"]);

/** The server's answer, or a throw: a body of another shape must not take the whole contract page down. */
function validView(v: ContractHandover): ContractHandover {
    if (!v || typeof v.stage !== "string" || !Array.isArray(v.checklist) || !Array.isArray(v.history)) {
        throw new Error("Unexpected contract file status");
    }
    return v;
}

function fmtDateTime(iso: string | null | undefined, locale: string): string {
    if (!iso) return "—";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString(locale === "ar" ? "ar-AE" : "en-GB", { dateStyle: "medium", timeStyle: "short" });
}

/**
 * Where this contract's paper file is between leasing and accounts (client item B1):
 * the stage, the holding team's checklist for the next move, the expected cheque count,
 * the next action, a return-with-note for accounts, and every move with who and when.
 * Staff only; the server decides again on every move.
 */
export default function ContractHandoverPanel({ leaseId, role }: { leaseId: string; role: UserRole | undefined }) {
    const t = useTranslations("ContractHandover");
    const locale = useLocale();
    const canSubmit = hasPermission(role, "canSubmitContractHandover");
    const canProcess = hasPermission(role, "canProcessContractHandover");

    const [data, setData] = useState<ContractHandover | null>(null);
    const [loading, setLoading] = useState(true);
    const [loadError, setLoadError] = useState(false);
    const [ticked, setTicked] = useState<Set<string>>(new Set());
    /** Optional items marked "Not applicable" (client meeting 7 Dec 2026: the third-party declaration). */
    const [notApplicable, setNotApplicable] = useState<Set<string>>(new Set());
    const [note, setNote] = useState("");
    const [returning, setReturning] = useState(false);
    const [returnNote, setReturnNote] = useState("");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    const show = (next: ContractHandover) => {
        setData(next);
        setTicked(new Set());
        setNotApplicable(new Set());
        setNote("");
        setReturning(false);
        setReturnNote("");
    };

    const load = useCallback(async () => {
        setLoading(true);
        setLoadError(false);
        try {
            show(validView(await handoverApi.get(leaseId)));
        } catch {
            setLoadError(true);
        } finally {
            setLoading(false);
        }
    }, [leaseId]);

    useEffect(() => { void load(); }, [load]);

    const failed = async (err: unknown) => {
        if (err instanceof ApiError && err.status === 409) {
            setError(t("errors.conflict"));
            try { show(validView(await handoverApi.get(leaseId))); } catch { setLoadError(true); }
            return;
        }
        const code = handoverErrorCode(err);
        setError(code && KNOWN_CODES.has(code) ? t(`errors.${code}`) : t("errors.moveFailed"));
    };

    if (loading && !data) return <p className="text-xs text-muted p-4">{t("loading")}</p>;
    if (loadError || !data) {
        return (
            <div className="flex items-center gap-3 p-4">
                <p role="alert" className="text-xs text-error">{t("errors.loadFailed")}</p>
                <button type="button" onClick={() => void load()} className="rounded border border-border px-2 py-1 text-xs hover:bg-input/40">
                    {t("retry")}
                </button>
            </div>
        );
    }

    const actsNow = data.team === "LEASING" ? canSubmit : canProcess;
    const next = data.nextStage;
    const optional = new Set(data.optionalItems ?? []);
    const allTicked = data.checklist.every(item => ticked.has(item) || notApplicable.has(item));
    const currentIndex = HANDOVER_STAGES.indexOf(data.stage);

    const advance = async () => {
        if (!next || next === "WITH_LEASING") return;
        setBusy(true);
        setError(null);
        try {
            show(validView(await handoverApi.advance(leaseId, next, {
                fromStage: data.stage, checkedItems: [...ticked], note: note.trim() || null,
                ...(notApplicable.size > 0 ? { notApplicableItems: [...notApplicable] } : {}),
            })));
        } catch (err) {
            await failed(err);
        } finally {
            setBusy(false);
        }
    };

    const sendBack = async () => {
        if (!returnNote.trim()) {
            setError(t("errors.HANDOVER_RETURN_NOTE_REQUIRED"));
            return;
        }
        setBusy(true);
        setError(null);
        try {
            show(validView(await handoverApi.returnFile(leaseId, { fromStage: data.stage, note: returnNote.trim() })));
        } catch (err) {
            await failed(err);
        } finally {
            setBusy(false);
        }
    };

    const flip = (set: Set<string>, item: string) => {
        const copy = new Set(set);
        if (copy.has(item)) copy.delete(item); else copy.add(item);
        return copy;
    };
    // An item is ticked or not applicable, never both: choosing one clears the other.
    const toggle = (item: string) => {
        setTicked(prev => flip(prev, item));
        setNotApplicable(prev => { const copy = new Set(prev); copy.delete(item); return copy; });
    };
    const toggleNotApplicable = (item: string) => {
        setNotApplicable(prev => flip(prev, item));
        setTicked(prev => { const copy = new Set(prev); copy.delete(item); return copy; });
    };

    const stageLabel = (s: HandoverStage) => t(`stage.${s}`);

    return (
        <div className="bg-surface rounded-xl border border-border overflow-hidden" data-testid="handover-panel">
            <div className="px-5 py-4 space-y-4">
                <ol className="flex flex-wrap items-center gap-2" aria-label={t("stagesLabel")}>
                    {HANDOVER_STAGES.map((s, i) => (
                        <li key={s} data-testid={`handover-step-${s}`} aria-current={s === data.stage ? "step" : undefined}
                            className={cn("flex items-center gap-1.5 rounded-full border px-3 py-1 text-[11px] font-semibold",
                                i < currentIndex && "border-success/40 bg-success/10 text-success",
                                i === currentIndex && "border-primary bg-primary text-primary-foreground",
                                i > currentIndex && "border-border text-muted")}>
                            {i < currentIndex && <Check size={11} aria-hidden />}
                            {stageLabel(s)}
                        </li>
                    ))}
                </ol>

                <div className="flex flex-wrap gap-x-6 gap-y-1 text-xs">
                    <p data-testid="handover-held-by">
                        <span className="text-muted">{t("heldBy")}: </span>
                        <span className="font-semibold">{t(`team.${data.team}`)}</span>
                        {data.stageSince && <span className="text-muted"> · {t("since", { date: fmtDateTime(data.stageSince, locale) })}</span>}
                    </p>
                    <p data-testid="handover-expected-cheques">
                        <span className="text-muted">{t("expectedCheques")}: </span>
                        <span className="font-semibold tabular-nums">{data.expectedChequeCount}</span>
                        {data.otherInstalmentCount > 0 && (
                            <span className="text-muted"> · {t("otherInstalments", { count: data.otherInstalmentCount })}</span>
                        )}
                    </p>
                </div>

                {next ? (
                    <div className="rounded-lg border border-border bg-input/30 p-3 space-y-3" data-testid="handover-next">
                        <p className="text-xs font-semibold">
                            {t("nextAction")}: {t(`action.${next}`)}
                            {!actsNow && <span className="ms-2 font-normal text-muted">({t("waitingFor", { team: t(`team.${data.team}`) })})</span>}
                        </p>
                        <ul className="space-y-1.5">
                            {data.checklist.map(item => (
                                <li key={item} className={optional.has(item) ? "flex flex-wrap items-start gap-x-4 gap-y-1" : undefined}>
                                    <label className={cn("flex items-start gap-2 text-xs", actsNow ? "cursor-pointer" : "text-muted")}>
                                        <input type="checkbox" checked={ticked.has(item)} disabled={!actsNow || busy}
                                            onChange={() => toggle(item)} data-testid={`handover-check-${item}`}
                                            className="mt-0.5 accent-[var(--primary)]" />
                                        <span>{t(`checklist.${item}`)}
                                            {item === "CHEQUE_COUNT_MATCHES" && (
                                                <span className="text-muted"> ({t("expectedCount", { count: data.expectedChequeCount })})</span>
                                            )}
                                        </span>
                                    </label>
                                    {optional.has(item) && (
                                        <label className={cn("flex items-center gap-1.5 text-xs", actsNow ? "cursor-pointer" : "text-muted")}>
                                            <input type="checkbox" checked={notApplicable.has(item)} disabled={!actsNow || busy}
                                                onChange={() => toggleNotApplicable(item)} data-testid={`handover-na-${item}`}
                                                className="accent-[var(--primary)]" />
                                            <span>{t("notApplicable")}</span>
                                        </label>
                                    )}
                                </li>
                            ))}
                        </ul>
                        {actsNow && (
                            <>
                                <input type="text" value={note} onChange={e => setNote(e.target.value)} maxLength={1000}
                                    placeholder={t("notePlaceholder")} aria-label={t("notePlaceholder")} data-testid="handover-note"
                                    className="w-full border border-border rounded-lg bg-surface px-3 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none" />
                                <div className="flex flex-wrap items-center gap-2">
                                    <button type="button" onClick={() => void advance()} disabled={!allTicked || busy}
                                        data-testid="handover-advance"
                                        className="flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 text-xs font-semibold text-primary-foreground disabled:opacity-50 disabled:cursor-not-allowed">
                                        {busy && <Loader2 size={12} className="animate-spin" aria-hidden />}
                                        {t(`action.${next}`)}
                                    </button>
                                    {!allTicked && <span className="text-[11px] text-muted">{t("tickAll")}</span>}
                                </div>
                            </>
                        )}
                    </div>
                ) : (
                    <p className="text-xs text-muted" data-testid="handover-done">{t("filedDone")}</p>
                )}

                {data.previousStage && canProcess && (
                    returning ? (
                        <div className="rounded-lg border border-warning/40 bg-warning/5 p-3 space-y-2" data-testid="handover-return-form">
                            <label className="block text-xs font-semibold" htmlFor={`handover-return-${leaseId}`}>
                                {t("returnNote", { stage: stageLabel(data.previousStage) })}
                            </label>
                            <textarea id={`handover-return-${leaseId}`} value={returnNote} onChange={e => setReturnNote(e.target.value)}
                                maxLength={1000} rows={2} placeholder={t("returnNotePlaceholder")} data-testid="handover-return-note"
                                className="w-full border border-border rounded-lg bg-surface px-3 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none" />
                            <div className="flex items-center gap-2">
                                <button type="button" onClick={() => void sendBack()} disabled={busy || !returnNote.trim()}
                                    data-testid="handover-return-confirm"
                                    className="rounded-lg bg-warning px-3 py-1.5 text-xs font-semibold text-white disabled:opacity-50">
                                    {t("confirmReturn")}
                                </button>
                                <button type="button" onClick={() => { setReturning(false); setReturnNote(""); }}
                                    className="rounded-lg border border-border px-3 py-1.5 text-xs">
                                    {t("cancel")}
                                </button>
                            </div>
                        </div>
                    ) : (
                        <button type="button" onClick={() => { setReturning(true); setError(null); }} data-testid="handover-return"
                            className="flex items-center gap-1.5 text-xs font-semibold text-warning hover:underline">
                            <Undo2 size={12} className="rtl:-scale-x-100" aria-hidden />
                            {t("returnTo", { stage: stageLabel(data.previousStage) })}
                        </button>
                    )
                )}

                {error && <p role="alert" className="text-xs text-error" data-testid="handover-error">{error}</p>}

                <div>
                    <h3 className="text-[11px] font-semibold uppercase tracking-wider text-muted mb-2">{t("history")}</h3>
                    {data.history.length === 0 ? (
                        <p className="text-xs text-muted" data-testid="handover-no-history">{t("noHistory")}</p>
                    ) : (
                        <ul className="space-y-2" data-testid="handover-history">
                            {[...data.history].reverse().map(e => {
                                const system = e.systemNote && SYSTEM_NOTES.has(e.systemNote) ? e.systemNote : null;
                                return (
                                <li key={e.id} className={cn("border-s-2 ps-3", e.action === "RETURN" ? "border-warning" : "border-primary")}>
                                    <p className="text-xs font-medium" data-testid={system ? "handover-system-note" : undefined}>
                                        {system
                                            ? t(`systemNotes.${system}`)
                                            : e.action === "RETURN"
                                                ? t("historyReturned", { stage: stageLabel(e.toStage) })
                                                : t("historyMoved", { stage: stageLabel(e.toStage) })}
                                    </p>
                                    <p className="text-[11px] text-muted">
                                        {system ? fmtDateTime(e.movedAt, locale) : `${e.movedByName ?? t("unknownUser")} · ${fmtDateTime(e.movedAt, locale)}`}
                                    </p>
                                    {e.notApplicableItems && e.notApplicableItems.length > 0 && (
                                        <p className="text-[11px] text-muted" data-testid="handover-history-na">
                                            {t("historyNotApplicable", { items: e.notApplicableItems.map(i => t(`checklist.${i}`)).join(", ") })}
                                        </p>
                                    )}
                                    {e.note && <p className="text-xs whitespace-pre-wrap mt-0.5">{e.note}</p>}
                                </li>
                                );
                            })}
                        </ul>
                    )}
                </div>
            </div>
        </div>
    );
}
