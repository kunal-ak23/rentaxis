"use client";

import { useCallback, useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, CheckCircle2, Download, FileCheck2, ShieldCheck, Loader2, RefreshCw, XCircle } from "lucide-react";
import { hasRole, type UserRole } from "@/lib/rbac";
import { formatCurrency, formatDate } from "@/lib/format";

/** "7,510.27": the figure the server puts in a blocker's {amount} argument, without the currency. */
/** A typed reason is quoted mid-sentence; close it before the next sentence unless it already ends a sentence. */
const endStop = (reason: string | null | undefined) => (reason && !/[.!?؟。]\s*$/.test(reason) ? "." : "");
const plainAmount = (n: number) => n.toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { saveResponse } from "@/lib/download";
import {
    blockersOf, errorCodeOf, nocApi, NOC_REASONS, NOC_ROLES,
    type NocBlocker, type NocEligibility, type NocReason, type NocRequest,
} from "@/lib/api/noc";

/**
 * The contract's No Objection Certificate (final settlement brief, 4 Dec 2026).
 *
 * Before anyone asks: the server's eligibility gate — nothing owed on the contract and
 * no cheque pending — either clear (offer "Request NOC") or an alert listing what
 * blocks it, with amounts. Then the request goes to a checker and an approver, each a
 * different person: the buttons show only for the roles that may take the step, and
 * never to the person who took the step before. Approval issues the certificate; it
 * downloads from here. The server asks the gate again at every step and refuses with
 * the same list, which is shown in place.
 */
export default function NocPanel({ leaseId, userRole, userId }: {
    leaseId: string;
    userRole: UserRole | undefined;
    userId: string | undefined;
}) {
    const t = useTranslations("Noc");
    const locale = useLocale();
    const [state, setState] = useState<NocEligibility | null>(null);
    const [history, setHistory] = useState<NocRequest[]>([]);
    const [loadError, setLoadError] = useState(false);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const [refusal, setRefusal] = useState<NocBlocker[]>([]);
    const [form, setForm] = useState<{ reason: NocReason; moveOutDate: string; notes: string } | null>(null);
    const [rejecting, setRejecting] = useState(false);
    const [rejectReason, setRejectReason] = useState("");
    const [revoking, setRevoking] = useState(false);
    const [revokeReason, setRevokeReason] = useState("");

    const load = useCallback(async () => {
        try {
            const [e, h] = await Promise.all([nocApi.eligibility(leaseId), nocApi.forLease(leaseId)]);
            if (!e || !Array.isArray(e.blockers)) throw new Error("Unexpected NOC eligibility");
            setState(e);
            setHistory(Array.isArray(h) ? h : []);
            setLoadError(false);
        } catch {
            setLoadError(true);
        }
    }, [leaseId]);

    useEffect(() => { void load(); }, [load]);

    const run = async (step: () => Promise<unknown>) => {
        setBusy(true);
        setError(null);
        setRefusal([]);
        try {
            await step();
            setForm(null);
            setRejecting(false);
            setRejectReason("");
            setRevoking(false);
            setRevokeReason("");
        } catch (e) {
            const blockers = blockersOf(e);
            if (blockers.length > 0) {
                setRefusal(blockers);
            } else {
                const code = errorCodeOf(e)?.replace(/^noc\./, "");
                setError(code && t.has(`errors.${code}`) ? t(`errors.${code}`) : t("actionFailed"));
            }
        } finally {
            setBusy(false);
            await load();
        }
    };

    if (loadError) {
        return <p data-testid="noc-load-error" className="text-xs text-muted">{t("loadFailed")}</p>;
    }
    if (!state) {
        return <div className="flex items-center gap-2 text-xs text-muted"><Loader2 size={14} className="animate-spin" /></div>;
    }

    const current = state.current;
    const canRequest = hasRole(userRole, [...NOC_ROLES.request]);
    const canCheck = hasRole(userRole, [...NOC_ROLES.check]);
    const canApprove = hasRole(userRole, [...NOC_ROLES.approve]);
    const canRevoke = hasRole(userRole, [...NOC_ROLES.revoke]);
    // The newest request that ended without a NOC standing: rejected, or issued and revoked.
    const lastClosed = !current ? history.find(h => h.status === "REJECTED" || h.status === "REVOKED") ?? null : null;
    const name = (n: string | null) => n ?? t("someone");
    const when = (iso: string | null) => fmtIsoDate(iso, locale);

    const blockerText = (b: NocBlocker) => {
        const key = `blockers.${b.code}`;
        return t.has(key) ? t(key, b.args as Record<string, string | number>) : b.message;
    };

    const blockerList = (list: NocBlocker[], testId: string) => (
        <ul data-testid={testId} className="mt-2 space-y-1.5 text-xs text-foreground">
            {list.map(b => (
                <li key={b.code} data-testid={`noc-blocker-${b.code}`}>
                    <span className="font-medium">{blockerText(b)}</span>
                    {b.items.length > 0 && (
                        <ul className="mt-1 space-y-0.5 ps-4 text-muted">
                            {b.items.map(i => (
                                <li key={i.id ?? `redacted-${b.code}`}>
                                    {b.code === "OTHER_CONTRACTS" && i.redactedCount ? (
                                        // Contracts in buildings the caller does not manage: how many, nothing more.
                                        <span data-testid="noc-other-elsewhere">{t("otherElsewhere", { count: i.redactedCount })}</span>
                                    ) : b.code === "OTHER_CONTRACTS" ? (
                                        // Another contract of the renter: name it, then say why it blocks.
                                        <span data-testid="noc-other-contract">
                                            <bdi dir="ltr">{i.reference}</bdi>{": "}
                                            {[i.balanceUnknown ? t("otherBalanceUnknown") : null,
                                                i.amount != null ? t("blockers.BALANCE_OUTSTANDING", { amount: plainAmount(i.amount) }) : null,
                                                i.bounced ? t("blockers.BOUNCED_CHEQUES", { count: i.bounced }) : null]
                                                .filter(Boolean).join("; ")}
                                        </span>
                                    ) : (
                                        <bdi dir="ltr">
                                            {[i.reference, i.date ? formatDate(i.date) : null,
                                                i.amount != null ? formatCurrency(i.amount) : null]
                                                .filter(Boolean).join(" · ")}
                                        </bdi>
                                    )}
                                </li>
                            ))}
                        </ul>
                    )}
                </li>
            ))}
        </ul>
    );

    const trail = (r: NocRequest) => (
        <ul className="space-y-0.5 text-[11px] text-muted" data-testid="noc-trail">
            <li>{t("trailRequested", { name: name(r.requestedByName), date: when(r.requestedAt) })}</li>
            {r.checkedAt && <li>{t("trailChecked", { name: name(r.checkedByName), date: when(r.checkedAt) })}</li>}
            {r.approvedAt && <li>{t("trailApproved", { name: name(r.approvedByName), date: when(r.approvedAt) })}</li>}
        </ul>
    );

    const button = "inline-flex items-center gap-2 rounded-xl px-3 py-1.5 text-xs font-semibold disabled:opacity-50 cursor-pointer";

    const rejectBox = (r: NocRequest) => rejecting ? (
        <div className="space-y-2" data-testid="noc-reject-form">
            <label className="block text-[11px] font-medium text-muted" htmlFor="noc-reject-reason">{t("rejectReason")}</label>
            <textarea id="noc-reject-reason" value={rejectReason} onChange={e => setRejectReason(e.target.value)} rows={2}
                className="w-full rounded-lg border border-border bg-surface px-3 py-1.5 text-xs text-foreground" />
            <div className="flex flex-wrap gap-2">
                <button type="button" disabled={busy || !rejectReason.trim()} data-testid="noc-reject-confirm"
                    onClick={() => run(() => nocApi.reject(r.id, rejectReason.trim()))}
                    className={`${button} bg-error text-white`}>{t("confirmReject")}</button>
                <button type="button" onClick={() => { setRejecting(false); setRejectReason(""); }}
                    className={`${button} border border-border text-foreground`}>{t("cancel")}</button>
            </div>
        </div>
    ) : (
        <button type="button" disabled={busy} data-testid="noc-reject" onClick={() => setRejecting(true)}
            className={`${button} border border-error text-error`}>
            <XCircle size={14} /> {t("reject")}
        </button>
    );

    const revokeBox = (r: NocRequest) => revoking ? (
        <div className="w-full space-y-2" data-testid="noc-revoke-form">
            <label className="block text-[11px] font-medium text-muted" htmlFor="noc-revoke-reason">{t("revokeReason")}</label>
            <textarea id="noc-revoke-reason" value={revokeReason} onChange={e => setRevokeReason(e.target.value)} rows={2}
                className="w-full rounded-lg border border-border bg-surface px-3 py-1.5 text-xs text-foreground" />
            <p className="text-[11px] text-muted">{t("revokeHint")}</p>
            <div className="flex flex-wrap gap-2">
                <button type="button" disabled={busy || !revokeReason.trim()} data-testid="noc-revoke-confirm"
                    onClick={() => run(() => nocApi.revoke(r.id, revokeReason.trim()))}
                    className={`${button} bg-error text-white`}>{t("confirmRevoke")}</button>
                <button type="button" onClick={() => { setRevoking(false); setRevokeReason(""); }}
                    className={`${button} border border-border text-foreground`}>{t("cancel")}</button>
            </div>
        </div>
    ) : (
        <button type="button" disabled={busy} data-testid="noc-revoke" onClick={() => setRevoking(true)}
            className={`${button} border border-error text-error`}>
            <XCircle size={14} /> {t("revoke")}
        </button>
    );

    let body: React.ReactNode;
    if (current?.status === "APPROVED") {
        body = (
            <div className="space-y-2" data-testid="noc-issued">
                <p className="flex items-center gap-2 text-sm font-medium text-foreground">
                    <FileCheck2 size={16} className="shrink-0 text-success" />
                    {t("issuedOn", { number: current.nocNumber ?? "", date: when(current.issuedOn) })}
                </p>
                {trail(current)}
                <div className="flex flex-wrap items-start gap-2">
                    <button type="button" data-testid="noc-download" disabled={busy}
                        onClick={async () => {
                            setError(null);
                            try {
                                const res = await fetch(nocApi.certificateUrl(current.id));
                                if (!res.ok) throw new Error(String(res.status));
                                await saveResponse(res, `${(current.nocNumber ?? "NOC").replace(/[^A-Za-z0-9-]/g, "-")}.pdf`);
                            } catch {
                                setError(t("actionFailed"));
                            }
                        }}
                        className={`${button} bg-primary text-white`}>
                        <Download size={14} /> {t("download")}
                    </button>
                    <button type="button" data-testid="noc-security-letter" disabled={busy}
                        onClick={async () => {
                            setError(null);
                            try {
                                const res = await fetch(nocApi.securityLetterUrl(current.id));
                                if (!res.ok) throw new Error(String(res.status));
                                await saveResponse(res, `${(current.nocNumber ?? "NOC").replace(/[^A-Za-z0-9-]/g, "-")}-security-letter.pdf`);
                            } catch {
                                setError(t("actionFailed"));
                            }
                        }}
                        className={`${button} border border-primary text-primary`}>
                        <ShieldCheck size={14} /> {t("securityLetter")}
                    </button>
                    {canRevoke && revokeBox(current)}
                </div>
            </div>
        );
    } else if (current) {
        const mine = current.status === "REQUESTED"
            ? userId === current.requestedBy
            : userId === current.requestedBy || userId === current.checkedBy;
        const mayAct = current.status === "REQUESTED" ? canCheck : canApprove;
        body = (
            <div className="space-y-3" data-testid={`noc-${current.status.toLowerCase()}`}>
                <p className="text-sm font-medium text-foreground">
                    {current.status === "REQUESTED" ? t("waitingCheck") : t("waitingApproval")}
                    {" "}<span className="text-xs text-muted">({t(`reasons.${current.reason}`)})</span>
                </p>
                {trail(current)}
                {!state.eligible && (
                    <div className="rounded-lg border border-warning/40 bg-warning/5 p-3">
                        <p className="flex items-center gap-2 text-xs font-semibold text-foreground">
                            <AlertTriangle size={14} className="shrink-0 text-warning" /> {t("blockedTitle")}
                        </p>
                        {blockerList(state.blockers, "noc-blockers")}
                    </div>
                )}
                {mayAct && mine && <p className="text-xs text-muted" data-testid="noc-not-yours">{t("notYours")}</p>}
                {mayAct && !mine && (
                    <div className="flex flex-wrap items-start gap-2">
                        {current.status === "REQUESTED" ? (
                            <button type="button" disabled={busy || !state.eligible} data-testid="noc-check"
                                onClick={() => run(() => nocApi.check(current.id))}
                                className={`${button} bg-primary text-white`}>
                                {busy ? <Loader2 size={14} className="animate-spin" /> : <CheckCircle2 size={14} />} {t("check")}
                            </button>
                        ) : (
                            <button type="button" disabled={busy || !state.eligible} data-testid="noc-approve"
                                onClick={() => run(() => nocApi.approve(current.id))}
                                className={`${button} bg-primary text-white`}>
                                {busy ? <Loader2 size={14} className="animate-spin" /> : <FileCheck2 size={14} />} {t("approve")}
                            </button>
                        )}
                        {rejectBox(current)}
                    </div>
                )}
            </div>
        );
    } else {
        const credit = state.receivableBalance != null && state.receivableBalance < 0 ? -state.receivableBalance : null;
        body = (
            <div className="space-y-3">
                {lastClosed?.status === "REJECTED" && (
                    <p className="text-xs text-muted" data-testid="noc-last-rejected">
                        {t("rejectedNote", { name: name(lastClosed.rejectedByName), date: when(lastClosed.rejectedAt),
                            reason: lastClosed.rejectionReason ?? "" })}{endStop(lastClosed.rejectionReason)}
                        {" "}{t("requestAgain")}
                    </p>
                )}
                {lastClosed?.status === "REVOKED" && (
                    <p className="text-xs text-muted" data-testid="noc-last-revoked">
                        {t("revokedNote", { number: lastClosed.nocNumber ?? "", name: name(lastClosed.revokedByName ?? null),
                            date: when(lastClosed.revokedAt ?? null), reason: lastClosed.revocationReason ?? "" })}{endStop(lastClosed.revocationReason)}
                        {" "}{t("requestAgain")}
                    </p>
                )}
                {state.eligible ? (
                    <p className="flex items-center gap-2 text-sm text-foreground" data-testid="noc-eligible">
                        <CheckCircle2 size={16} className="shrink-0 text-success" /> {t("eligible")}
                    </p>
                ) : (
                    <div role="alert" data-testid="noc-blocked" className="rounded-lg border border-warning/40 bg-warning/5 p-3">
                        <p className="flex items-center gap-2 text-xs font-semibold text-foreground">
                            <AlertTriangle size={14} className="shrink-0 text-warning" /> {t("blockedTitle")}
                        </p>
                        <p className="mt-1 text-[11px] text-muted">{t("blockedIntro")}</p>
                        {blockerList(state.blockers, "noc-blockers")}
                    </div>
                )}
                {credit != null && credit > 0 && (
                    <p className="text-[11px] text-muted" data-testid="noc-credit">{t("creditNote", { amount: formatCurrency(credit) })}</p>
                )}
                <div className="flex flex-wrap gap-2">
                    {state.eligible && canRequest && !form && (
                        <button type="button" data-testid="noc-request"
                            onClick={() => setForm({ reason: state.suggestedReason, moveOutDate: state.suggestedMoveOutDate ?? "", notes: "" })}
                            className={`${button} bg-primary text-white`}>
                            <FileCheck2 size={14} /> {t("request")}
                        </button>
                    )}
                    {!state.eligible && (
                        <button type="button" data-testid="noc-refresh" onClick={() => void load()}
                            className={`${button} border border-border text-foreground`}>
                            <RefreshCw size={14} /> {t("refresh")}
                        </button>
                    )}
                </div>
                {form && (
                    <form data-testid="noc-request-form" className="space-y-2 rounded-lg border border-border p-3"
                        onSubmit={e => {
                            e.preventDefault();
                            void run(() => nocApi.request(leaseId, {
                                reason: form.reason, moveOutDate: form.moveOutDate || null, notes: form.notes.trim() || null,
                            }));
                        }}>
                        <p className="text-xs font-semibold text-foreground">{t("requestTitle")}</p>
                        <div className="grid gap-2 sm:grid-cols-2">
                            <label className="block text-[11px] text-muted">
                                {t("reason")}
                                <select value={form.reason} data-testid="noc-reason"
                                    onChange={e => setForm({ ...form, reason: e.target.value as NocReason })}
                                    className="mt-1 block w-full rounded-lg border border-border bg-surface px-2 py-1.5 text-xs text-foreground">
                                    {NOC_REASONS.map(r => <option key={r} value={r}>{t(`reasons.${r}`)}</option>)}
                                </select>
                            </label>
                            <label className="block text-[11px] text-muted">
                                {form.reason === "TERMINATION" ? t("terminationDate") : t("moveOutDate")}
                                <input type="date" value={form.moveOutDate} data-testid="noc-move-out"
                                    onChange={e => setForm({ ...form, moveOutDate: e.target.value })}
                                    className="mt-1 block w-full rounded-lg border border-border bg-surface px-2 py-1.5 text-xs text-foreground" />
                            </label>
                        </div>
                        <label className="block text-[11px] text-muted">
                            {t("notes")}
                            <textarea value={form.notes} rows={2} onChange={e => setForm({ ...form, notes: e.target.value })}
                                className="mt-1 block w-full rounded-lg border border-border bg-surface px-2 py-1.5 text-xs text-foreground" />
                        </label>
                        <div className="flex flex-wrap gap-2">
                            <button type="submit" disabled={busy} data-testid="noc-submit" className={`${button} bg-primary text-white`}>
                                {busy && <Loader2 size={14} className="animate-spin" />} {t("submit")}
                            </button>
                            <button type="button" onClick={() => setForm(null)} className={`${button} border border-border text-foreground`}>
                                {t("cancel")}
                            </button>
                        </div>
                    </form>
                )}
            </div>
        );
    }

    return (
        <div data-testid="noc-panel" className="space-y-3">
            {body}
            {refusal.length > 0 && (
                <div role="alert" data-testid="noc-refusal" className="rounded-lg border border-error/40 bg-error/5 p-3">
                    <p className="text-xs font-semibold text-error">{t("blockedTitle")}</p>
                    {blockerList(refusal, "noc-refusal-blockers")}
                </div>
            )}
            {error && <p role="alert" data-testid="noc-error" className="text-xs text-error">{error}</p>}
        </div>
    );
}
