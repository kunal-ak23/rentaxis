"use client";

import { useCallback, useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, FileUp, Loader2, Printer } from "lucide-react";
import { hasRole, type UserRole } from "@/lib/rbac";
import { formatCurrency } from "@/lib/format";
import { saveResponse } from "@/lib/download";
import { fmtIsoDate, todayIso } from "@/components/leases/leaseMath";
import { errorCodeOf } from "@/lib/api/noc";
import {
    CLEARANCE_KINDS, MOVE_OUT_KINDS, MOVE_OUT_ROLES, moveOutApi, NOTICE_CHANNELS,
    type ClearanceDocumentKind, type MoveOutCase, type MoveOutCaseRequest, type MoveOutKind,
    type MoveOutPenaltyBasis, type NoticeChannel,
} from "@/lib/api/moveOut";

type Form = {
    kind: MoveOutKind;
    noticeDate: string;
    noticeChannel: NoticeChannel;
    requestedMoveOutDate: string;
    penaltyOption: MoveOutPenaltyBasis;
    /** "" = the standard figure. */
    appliedPenalty: string;
    penaltyOverrideReason: string;
    appliedPullout: string;
    pulloutOverrideReason: string;
    notes: string;
};

const num = (s: string): number | null => (s.trim() === "" || isNaN(Number(s)) ? null : Number(s));

export function requestOf(f: Form): MoveOutCaseRequest {
    return {
        kind: f.kind,
        noticeDate: f.noticeDate,
        noticeChannel: f.noticeChannel,
        requestedMoveOutDate: f.requestedMoveOutDate,
        penaltyOption: f.kind === "EARLY_TERMINATION" ? f.penaltyOption : null,
        appliedPenalty: num(f.appliedPenalty),
        penaltyOverrideReason: f.penaltyOverrideReason.trim() || null,
        appliedPullout: f.kind === "EARLY_TERMINATION" ? num(f.appliedPullout) : null,
        pulloutOverrideReason: f.pulloutOverrideReason.trim() || null,
        notes: f.notes.trim() || null,
    };
}

/** A figure that differs from the standard one needs a reason (the SOP's rule, enforced by the server too). */
export function needsReason(applied: string, standard: number | undefined, reason: string): boolean {
    const n = num(applied);
    return n !== null && standard !== undefined && Math.abs(n - standard) >= 0.005 && reason.trim() === "";
}

/**
 * The tenant vacating SOP on a contract: record the notice (renewal notice reply,
 * application, phone or e-mail) and the move-out request, see the standard penalty the
 * server computes (short notice on a normal vacating, option A/B months' rent and the
 * cheque pull-out charge on an early termination), change it with a reason, submit to
 * accounts, who approve it onto the settlement. Clearance documents upload here; the
 * tenant move-out ledger prints from here.
 */
export default function MoveOutPanel({ leaseId, endDate, userRole, userId }: {
    leaseId: string;
    endDate: string | null;
    userRole: UserRole | undefined;
    userId: string | undefined;
}) {
    const t = useTranslations("MoveOut");
    const locale = useLocale();
    const [current, setCurrent] = useState<MoveOutCase | null>(null);
    const [loaded, setLoaded] = useState(false);
    const [loadError, setLoadError] = useState(false);
    const [form, setForm] = useState<Form | null>(null);
    const [preview, setPreview] = useState<MoveOutCase | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [rejecting, setRejecting] = useState(false);
    const [cancelling, setCancelling] = useState(false);
    const [cancelReason, setCancelReason] = useState("");
    const [rejectReason, setRejectReason] = useState("");
    const [docKind, setDocKind] = useState<ClearanceDocumentKind>("DEWA_CLEARANCE");

    const canRequest = hasRole(userRole, [...MOVE_OUT_ROLES.request]);
    const canDecide = hasRole(userRole, [...MOVE_OUT_ROLES.accounts]);

    const load = useCallback(async () => {
        try {
            setCurrent(await moveOutApi.current(leaseId));
            setLoadError(false);
        } catch {
            setLoadError(true);
        } finally {
            setLoaded(true);
        }
    }, [leaseId]);

    useEffect(() => { if (canRequest) void load(); }, [load, canRequest]);

    // The standard figures for the answers so far, priced by the server.
    useEffect(() => {
        if (!form || !form.noticeDate || !form.requestedMoveOutDate) return;
        let cancelled = false;
        const timer = setTimeout(() => {
            moveOutApi.preview(leaseId, requestOf(form))
                .then(p => { if (!cancelled) { setPreview(p); setError(null); } })
                .catch(e => { if (!cancelled) { setPreview(null); setError(message(e)); } });
        }, 300);
        return () => { cancelled = true; clearTimeout(timer); };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [leaseId, form?.kind, form?.noticeDate, form?.requestedMoveOutDate, form?.penaltyOption, form?.noticeChannel]);

    const message = (e: unknown) => {
        const code = errorCodeOf(e)?.replace(/^(moveOut|settlement)\./, "");
        return code && t.has(`errors.${code}`) ? t(`errors.${code}`) : t("actionFailed");
    };

    const run = async (step: () => Promise<unknown>, after?: () => void) => {
        setBusy(true);
        setError(null);
        try {
            await step();
            after?.();
        } catch (e) {
            setError(message(e));
        } finally {
            setBusy(false);
            await load();
        }
    };

    const startForm = (c: MoveOutCase | null) => {
        setPreview(null);
        setForm(c ? {
            kind: c.kind, noticeDate: c.noticeDate, noticeChannel: c.noticeChannel,
            requestedMoveOutDate: c.requestedMoveOutDate,
            penaltyOption: c.penaltyBasis === "OPTION_B" ? "OPTION_B" : "OPTION_A",
            appliedPenalty: c.appliedPenalty !== c.standardPenalty ? String(c.appliedPenalty) : "",
            penaltyOverrideReason: c.penaltyOverrideReason ?? "",
            appliedPullout: c.appliedPullout !== c.standardPullout ? String(c.appliedPullout) : "",
            pulloutOverrideReason: c.pulloutOverrideReason ?? "",
            notes: c.notes ?? "",
        } : {
            kind: "NORMAL_VACATING", noticeDate: todayIso(), noticeChannel: "RENEWAL_NOTICE",
            requestedMoveOutDate: endDate ?? todayIso(), penaltyOption: "OPTION_A",
            appliedPenalty: "", penaltyOverrideReason: "", appliedPullout: "", pulloutOverrideReason: "", notes: "",
        });
    };

    // The case API is staff-only (MoveOutController); other roles see nothing here.
    if (!canRequest) return null;
    if (loadError) return <p data-testid="moveout-load-error" className="text-xs text-muted">{t("loadFailed")}</p>;
    if (!loaded) return <div className="flex items-center gap-2 text-xs text-muted"><Loader2 size={14} className="animate-spin" /></div>;

    const button = "inline-flex items-center gap-2 rounded-xl px-3 py-1.5 text-xs font-semibold disabled:opacity-50 cursor-pointer";
    const input = "w-full rounded-lg border border-border bg-surface px-3 py-1.5 text-xs text-foreground";
    const label = "block text-[10px] font-semibold uppercase tracking-wider text-muted mb-1";
    const money = (n: number | null | undefined) => formatCurrency(n ?? 0);
    const day = (iso: string | null | undefined) => fmtIsoDate(iso ?? null, locale);
    const live = current && current.status !== "CANCELLED" ? current : null;

    // ---------------------------------------------------------------- the form

    if (form) {
        const p = preview;
        const penaltyReasonMissing = needsReason(form.appliedPenalty, p?.standardPenalty, form.penaltyOverrideReason);
        const pulloutReasonMissing = form.kind === "EARLY_TERMINATION"
            && needsReason(form.appliedPullout, p?.standardPullout, form.pulloutOverrideReason);
        const set = (patch: Partial<Form>) => setForm({ ...form, ...patch });
        const save = () => run(
            () => live?.id ? moveOutApi.update(live.id, requestOf(form)) : moveOutApi.create(leaseId, requestOf(form)),
            () => { setForm(null); setPreview(null); });
        return (
            <div className="space-y-3" data-testid="moveout-form">
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                    <div>
                        <label className={label} htmlFor="moveout-kind">{t("kind")}</label>
                        <select id="moveout-kind" data-testid="moveout-kind" className={input} value={form.kind}
                            onChange={e => set({ kind: e.target.value as MoveOutKind })}>
                            {MOVE_OUT_KINDS.map(k => <option key={k} value={k}>{t(`kinds.${k}`)}</option>)}
                        </select>
                    </div>
                    <div>
                        <label className={label} htmlFor="moveout-channel">{t("channel")}</label>
                        <select id="moveout-channel" data-testid="moveout-channel" className={input} value={form.noticeChannel}
                            onChange={e => set({ noticeChannel: e.target.value as NoticeChannel })}>
                            {NOTICE_CHANNELS.map(c => <option key={c} value={c}>{t(`channels.${c}`)}</option>)}
                        </select>
                    </div>
                    <div>
                        <label className={label} htmlFor="moveout-notice">{t("noticeDate")}</label>
                        <input id="moveout-notice" data-testid="moveout-notice" type="date" className={input}
                            value={form.noticeDate} max={todayIso()} onChange={e => set({ noticeDate: e.target.value })} />
                    </div>
                    <div>
                        <label className={label} htmlFor="moveout-date">{t("requestedDate")}</label>
                        <input id="moveout-date" data-testid="moveout-date" type="date" className={input}
                            value={form.requestedMoveOutDate} onChange={e => set({ requestedMoveOutDate: e.target.value })} />
                    </div>
                    {form.kind === "EARLY_TERMINATION" && (
                        <div>
                            <label className={label} htmlFor="moveout-option">{t("option")}</label>
                            <select id="moveout-option" data-testid="moveout-option" className={input} value={form.penaltyOption}
                                onChange={e => set({ penaltyOption: e.target.value as MoveOutPenaltyBasis })}>
                                <option value="OPTION_A">{t("optionA")}</option>
                                <option value="OPTION_B">{t("optionB")}</option>
                            </select>
                        </div>
                    )}
                </div>

                {p && (
                    <div className="rounded-xl border border-border bg-background/50 p-3 space-y-2 text-xs" data-testid="moveout-preview">
                        <p>{form.kind === "EARLY_TERMINATION"
                            ? t("daysInformed", { days: p.daysNotified })
                            : t("daysNotified", { days: p.daysNotified, threshold: p.thresholdDays ?? 0 })}</p>
                        <p data-testid="moveout-standard-penalty" className="font-semibold">
                            {p.penaltyBasis === "NONE" ? t("noPenalty")
                                : p.penaltyBasis === "SHORT_NOTICE"
                                    ? t("standardShortNotice", { days: p.penaltyDays ?? 0, rate: (p.dayRate ?? 0).toFixed(2), amount: money(p.standardPenalty) })
                                    : t("standardMonths", { months: p.penaltyMonths ?? 0, monthly: money(p.monthlyRent), amount: money(p.standardPenalty) })}
                        </p>
                        <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                            <div>
                                <label className={label} htmlFor="moveout-penalty">{t("appliedPenalty")}</label>
                                <input id="moveout-penalty" data-testid="moveout-penalty" type="number" min="0" step="0.01"
                                    inputMode="decimal" className={input} placeholder={String(p.standardPenalty)}
                                    value={form.appliedPenalty} onChange={e => set({ appliedPenalty: e.target.value })} />
                            </div>
                            <div>
                                <label className={label} htmlFor="moveout-penalty-reason">{t("reason")}</label>
                                <input id="moveout-penalty-reason" data-testid="moveout-penalty-reason" className={input}
                                    value={form.penaltyOverrideReason} aria-invalid={penaltyReasonMissing}
                                    onChange={e => set({ penaltyOverrideReason: e.target.value })} />
                                {penaltyReasonMissing && <p className="text-[10px] text-error mt-1" data-testid="moveout-penalty-reason-needed">{t("reasonNeeded")}</p>}
                            </div>
                        </div>
                        {form.kind === "EARLY_TERMINATION" && (
                            <>
                                <p data-testid="moveout-standard-pullout">
                                    {t("standardPullout", { count: p.pdcsReturned, fee: money(p.pulloutFeeEach), amount: money(p.standardPullout) })}
                                </p>
                                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                                    <div>
                                        <label className={label} htmlFor="moveout-pullout">{t("appliedPullout")}</label>
                                        <input id="moveout-pullout" data-testid="moveout-pullout" type="number" min="0" step="0.01"
                                            inputMode="decimal" className={input} placeholder={String(p.standardPullout)}
                                            value={form.appliedPullout} onChange={e => set({ appliedPullout: e.target.value })} />
                                    </div>
                                    <div>
                                        <label className={label} htmlFor="moveout-pullout-reason">{t("reason")}</label>
                                        <input id="moveout-pullout-reason" data-testid="moveout-pullout-reason" className={input}
                                            value={form.pulloutOverrideReason} aria-invalid={pulloutReasonMissing}
                                            onChange={e => set({ pulloutOverrideReason: e.target.value })} />
                                        {pulloutReasonMissing && <p className="text-[10px] text-error mt-1">{t("reasonNeeded")}</p>}
                                    </div>
                                </div>
                            </>
                        )}
                    </div>
                )}

                <div>
                    <label className={label} htmlFor="moveout-notes">{t("notes")}</label>
                    <textarea id="moveout-notes" rows={2} className={input} value={form.notes}
                        onChange={e => set({ notes: e.target.value })} />
                </div>
                {error && <p className="text-xs text-error" data-testid="moveout-error">{error}</p>}
                <div className="flex flex-wrap gap-2">
                    <button type="button" data-testid="moveout-save" className={`${button} bg-primary text-white`}
                        disabled={busy || !p || penaltyReasonMissing || pulloutReasonMissing} onClick={save}>
                        {busy && <Loader2 size={14} className="animate-spin" />} {t("save")}
                    </button>
                    <button type="button" className={`${button} border border-border text-foreground`} disabled={busy}
                        onClick={() => { setForm(null); setPreview(null); setError(null); }}>{t("cancelEdit")}</button>
                </div>
            </div>
        );
    }

    // ---------------------------------------------------------------- no case yet

    if (!live) {
        return (
            <div className="space-y-2" data-testid="moveout-empty">
                <p className="text-xs text-muted">{t("none")}</p>
                {canRequest && (
                    <button type="button" data-testid="moveout-start" className={`${button} bg-primary text-white`}
                        onClick={() => startForm(null)}>{t("start")}</button>
                )}
            </div>
        );
    }

    // ---------------------------------------------------------------- the case

    const c = live;
    const editable = c.status === "DRAFT" || c.status === "REJECTED";
    const net = c.tenantNetTotal;
    const row = (k: string, v: React.ReactNode, testId?: string) => (
        <div className="flex justify-between gap-3 py-1 border-b border-border/50 last:border-0">
            <dt className="text-muted">{k}</dt>
            <dd className="text-foreground text-end tabular-nums" data-testid={testId}>{v}</dd>
        </div>
    );
    const changed = (applied: number, standard: number) => Math.abs(applied - standard) >= 0.005;
    // Maker-checker: whoever recorded, ever changed or submitted the figures does not approve them.
    const submitter = !!userId && c.submittedBy === userId;
    const involved = !!userId && (c.createdBy === userId || c.lastEditedBy === userId || submitter
        || (c.editorIds ?? []).includes(userId));
    // A draft or sent-back case: the requester roles. A submitted one: accounts not involved in it.
    const mayCancel = (editable && canRequest) || (c.status === "SUBMITTED" && canDecide && !involved);

    return (
        <div className="space-y-3 text-xs" data-testid="moveout-case">
            <div className="flex flex-wrap items-center gap-2">
                <span className="font-semibold text-foreground">{t(`kinds.${c.kind}`)}</span>
                <span data-testid="moveout-status" className="px-2 py-0.5 rounded-lg text-[10px] font-semibold bg-primary/10 text-primary">
                    {t(`statuses.${c.status ?? "DRAFT"}`)}
                </span>
            </div>
            <dl>
                {row(t("building"), c.propertyName ?? "—")}
                {row(t("tenant"), (locale === "ar" && c.renterNameAr) ? c.renterNameAr : (c.renterName ?? "—"))}
                {row(t("unit"), c.unitNumber ?? "—")}
                {row(t("noticeDate"), `${day(c.noticeDate)} · ${t(`channels.${c.noticeChannel}`)}`)}
                {row(t("requestedDate"), day(c.requestedMoveOutDate))}
                {row(t("expiry"), day(c.expiryDate))}
                {row(t("rent"), `${money(c.contractRent)} · ${t("perMonth", { amount: money(c.monthlyRent) })}`)}
                {row(c.kind === "EARLY_TERMINATION" ? t("daysInformedLabel") : t("daysNotifiedLabel"), c.daysNotified, "moveout-days")}
                {row(t("standardPenalty"), money(c.standardPenalty), "moveout-case-standard")}
                {row(t("appliedPenalty"), money(c.appliedPenalty), "moveout-case-applied")}
                {c.kind === "EARLY_TERMINATION" && row(t("pullout"),
                    `${money(c.appliedPullout)} (${t("pulloutBasis", { count: c.pdcsReturned, fee: money(c.pulloutFeeEach) })})`)}
                {row(t("tenantNet"), net == null ? "—"
                    : `${money(Math.abs(net))} ${net > 0 ? t("debit") : net < 0 ? t("credit") : ""}`, "moveout-net")}
                {row(t("pdcsHeld"), `${c.pdcsHeldCount} · ${money(c.pdcsHeldAmount)}`, "moveout-pdcs")}
            </dl>
            {changed(c.appliedPenalty, c.standardPenalty) && c.penaltyOverrideReason && (
                <p className="text-muted" data-testid="moveout-penalty-reason-shown">
                    {t("changedBecause", { standard: money(c.standardPenalty), reason: c.penaltyOverrideReason })}
                </p>
            )}
            {changed(c.appliedPullout, c.standardPullout) && c.pulloutOverrideReason && (
                <p className="text-muted">{t("pulloutChangedBecause", { standard: money(c.standardPullout), reason: c.pulloutOverrideReason })}</p>
            )}
            {c.status === "REJECTED" && c.rejectionReason && (
                <p className="text-warning" data-testid="moveout-rejected">{t("sentBack", { reason: c.rejectionReason, name: c.rejectedByName ?? t("someone") })}</p>
            )}
            {c.status === "APPROVED" && (
                <p className="text-success flex items-center gap-1.5" data-testid="moveout-approved">
                    <CheckCircle2 size={14} /> {t("approvedNote", { name: c.approvedByName ?? t("someone") })}
                </p>
            )}

            {/* NOC: the gate's own answer. */}
            <div className={`rounded-xl border p-2.5 ${c.nocBlockers.length === 0 ? "border-success/30 bg-success/5" : "border-warning/30 bg-warning/5"}`}>
                {c.nocBlockers.length === 0
                    ? <p className="text-success" data-testid="moveout-noc-clear">{t("nocClear")}</p>
                    : (
                        <>
                            <p className="flex items-center gap-1.5 text-warning font-semibold"><AlertTriangle size={14} /> {t("nocBlocked")}</p>
                            <ul className="mt-1 ps-4 list-disc text-muted" data-testid="moveout-noc-blockers">
                                {c.nocBlockers.map(b => <li key={b.code}>{t.has(`nocBlockers.${b.code}`) ? t(`nocBlockers.${b.code}`) : b.message}</li>)}
                            </ul>
                        </>
                    )}
            </div>

            {/* Clearance documents (SOP step C2–C3). */}
            <div className="space-y-1.5" data-testid="moveout-documents">
                <p className="font-semibold text-foreground">{t("documents")}</p>
                <ul className="space-y-1">
                    {CLEARANCE_KINDS.map(k => {
                        const docs = c.documents.filter(d => d.kind === k);
                        const required = k !== "OTHER";
                        return (
                            <li key={k} className="flex flex-wrap items-center gap-2" data-testid={`moveout-doc-${k}`}>
                                {docs.length > 0
                                    ? <CheckCircle2 size={14} className="text-success shrink-0" />
                                    : required ? <AlertTriangle size={14} className="text-warning shrink-0" /> : <span className="w-3.5" />}
                                <span>{t(`docKinds.${k}`)}</span>
                                {docs.map(d => (
                                    <a key={d.id} href={moveOutApi.documentUrl(d.id)} className="text-primary hover:underline">{d.name}</a>
                                ))}
                            </li>
                        );
                    })}
                </ul>
                {c.missingDocuments.length > 0 && (
                    <p className={c.documentsRequired ? "text-error" : "text-warning"} data-testid="moveout-docs-missing">
                        {c.documentsRequired ? t("docsRequired") : t("docsWarning")}
                    </p>
                )}
                {canRequest && (
                    <div className="flex flex-wrap items-center gap-2">
                        <select aria-label={t("documentKind")} className={`${input} w-auto`} value={docKind}
                            onChange={e => setDocKind(e.target.value as ClearanceDocumentKind)}>
                            {CLEARANCE_KINDS.map(k => <option key={k} value={k}>{t(`docKinds.${k}`)}</option>)}
                        </select>
                        <label className={`${button} border border-border text-foreground`}>
                            <FileUp size={14} /> {t("upload")}
                            <input type="file" className="hidden" data-testid="moveout-upload" disabled={busy}
                                accept="application/pdf,image/*"
                                onChange={e => {
                                    const file = e.target.files?.[0];
                                    e.target.value = "";
                                    if (file && c.id) void run(() => moveOutApi.upload(c.id!, docKind, file, file.name));
                                }} />
                        </label>
                    </div>
                )}
            </div>

            {error && <p className="text-error" data-testid="moveout-error">{error}</p>}

            <div className="flex flex-wrap gap-2">
                {c.id && (
                    <button type="button" data-testid="moveout-print" disabled={busy}
                        className={`${button} border border-border text-foreground`}
                        onClick={async () => {
                            setError(null);
                            try {
                                const res = await fetch(moveOutApi.ledgerUrl(c.id!));
                                if (!res.ok) throw new Error(String(res.status));
                                await saveResponse(res, "move-out-ledger.pdf");
                            } catch {
                                setError(t("actionFailed"));
                            }
                        }}>
                        <Printer size={14} /> {t("printLedger")}
                    </button>
                )}
                {editable && canRequest && (
                    <>
                        <button type="button" data-testid="moveout-edit" className={`${button} border border-border text-foreground`}
                            disabled={busy} onClick={() => startForm(c)}>{t("edit")}</button>
                        <button type="button" data-testid="moveout-submit" className={`${button} bg-primary text-white`}
                            disabled={busy} onClick={() => run(() => moveOutApi.submit(c.id!))}>{t("submit")}</button>
                    </>
                )}
                {c.status === "SUBMITTED" && canDecide && !involved && (
                    <button type="button" data-testid="moveout-approve" className={`${button} bg-primary text-white`}
                        disabled={busy} onClick={() => run(() => moveOutApi.approve(c.id!))}>{t("approve")}</button>
                )}
                {c.status === "SUBMITTED" && canDecide && !submitter && (
                    <button type="button" data-testid="moveout-reject" className={`${button} border border-border text-foreground`}
                        disabled={busy} onClick={() => setRejecting(true)}>{t("reject")}</button>
                )}
                {c.status === "SUBMITTED" && canDecide && involved && (
                    <p className="text-muted" data-testid="moveout-other-approver">{t("otherApprover")}</p>
                )}
                {c.status === "APPROVED" && canDecide && (
                    <button type="button" data-testid="moveout-reopen" className={`${button} border border-border text-foreground`}
                        disabled={busy} onClick={() => run(() => moveOutApi.reopen(c.id!))}>{t("reopen")}</button>
                )}
                {mayCancel && (
                    <button type="button" data-testid="moveout-cancel" className={`${button} border border-border text-error`}
                        disabled={busy} onClick={() => setCancelling(true)}>{t("cancelCase")}</button>
                )}
            </div>
            {cancelling && (
                <div className="space-y-2" data-testid="moveout-cancel-form">
                    <input className={input} value={cancelReason} placeholder={t("cancelReason")}
                        aria-label={t("cancelReason")} data-testid="moveout-cancel-reason"
                        onChange={e => setCancelReason(e.target.value)} />
                    <div className="flex gap-2">
                        <button type="button" data-testid="moveout-cancel-confirm" className={`${button} bg-primary text-white`}
                            disabled={busy || !cancelReason.trim()}
                            onClick={() => run(() => moveOutApi.cancel(c.id!, cancelReason.trim()),
                                () => { setCancelling(false); setCancelReason(""); })}>
                            {t("cancelCase")}
                        </button>
                        <button type="button" className={`${button} border border-border text-foreground`}
                            onClick={() => setCancelling(false)}>{t("cancelEdit")}</button>
                    </div>
                </div>
            )}
            {rejecting && (
                <div className="space-y-2" data-testid="moveout-reject-form">
                    <input className={input} value={rejectReason} placeholder={t("rejectReason")}
                        onChange={e => setRejectReason(e.target.value)} />
                    <div className="flex gap-2">
                        <button type="button" className={`${button} bg-primary text-white`} disabled={busy || !rejectReason.trim()}
                            onClick={() => run(() => moveOutApi.reject(c.id!, rejectReason.trim()),
                                () => { setRejecting(false); setRejectReason(""); })}>
                            {t("sendBack")}
                        </button>
                        <button type="button" className={`${button} border border-border text-foreground`}
                            onClick={() => setRejecting(false)}>{t("cancelEdit")}</button>
                    </div>
                </div>
            )}
        </div>
    );
}
