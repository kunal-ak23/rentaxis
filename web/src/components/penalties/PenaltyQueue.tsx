"use client";

import { MoneyTextInput, moneyTextInvalid } from "@/components/ui/NumberInput";
import { moneyValueOrNull } from "@/lib/money";
import { useCallback, useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { Loader2 } from "lucide-react";
import { cn } from "@/lib/utils";
import { fmtAmount } from "@/lib/api/ledger";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { fmtIsoDate, todayIso } from "@/components/leases/leaseMath";
import LeaseDialog from "@/components/leases/LeaseDialog";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import { isBeyondManualPostingWindow, maxManualPostingDateIso } from "@/lib/businessDate";
import { formatDate } from "@/lib/format";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { Pagination } from "@/components/ui/Pagination";
import {
    ApiError,
    penaltyApi,
    type PenaltyAssessment,
    type PenaltyAssessmentStatus,
} from "@/lib/api/leasing";

/**
 * The penalty worklist's own row set and gating, shared by the finance-wide
 * queue (`finance/penalties/page.tsx`) and one contract's own tab
 * (`LeasePenaltiesTab`) — one table over `PenaltyAssessmentController`'s
 * state machine rather than two screens quietly disagreeing about what a row
 * can do.
 *
 * Mirrors `PenaltyAssessmentController`: Approve and Waive are offered on
 * PROPOSED, Reverse on APPROVED, nothing on WAIVED or REVERSED — and all
 * three are `canApprovePenalties` (SA/TA/ACCOUNTANT), narrower than who may
 * merely see the queue.
 */

// PR #361 R2: charges taken by a bad-debt write-off are listed too.
const TAB_ORDER: PenaltyAssessmentStatus[] = ["PROPOSED", "APPROVED", "WAIVED", "REVERSED", "WRITTEN_OFF"];

const th = "text-start px-3 py-2 text-[10px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const td = "px-3 py-2 text-xs";
const dialogField =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const dialogLabel = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type DecisionAction = "approve" | "waive" | "reverse" | "reduce";

type Props = {
    userRole: UserRole | undefined;
    /** Scope to one contract's own penalties — the lease tab's use. */
    leaseId?: string;
    propertyId?: string;
    /** Initial tab; defaults to the worklist's own PROPOSED. */
    status?: PenaltyAssessmentStatus;
};

export default function PenaltyQueue({ userRole, leaseId, propertyId, status }: Props) {
    const t = useTranslations("Cheques");
    const tm = useTranslations("MoneyInput");
    const tCommon = useTranslations("Common");
    const tl = useTranslations("Leasing");
    const tLedger = useTranslations("Ledger");
    const locale = useLocale();

    const canDecide = hasPermission(userRole, "canApprovePenalties");

    const [tab, setTab] = useState<PenaltyAssessmentStatus>(status ?? "PROPOSED");
    const [rows, setRows] = useState<PenaltyAssessment[]>([]);
    // Paged on the server (scale spec #10): the old single read of 200 rows
    // silently hid a longer backlog.
    const [pageIndex, setPageIndex] = useState(0);
    const [size, setSize] = useState(25);
    const [total, setTotal] = useState(0);
    const [loading, setLoading] = useState(true);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [actionError, setActionError] = useState<string | null>(null);
    const [busyId, setBusyId] = useState<string | null>(null);

    const [decision, setDecision] = useState<{ action: DecisionAction; row: PenaltyAssessment } | null>(null);
    const [decisionDate, setDecisionDate] = useState(todayIso());
    const [decisionNote, setDecisionNote] = useState("");
    /** F14-28: the reduce dialog's new amount, as typed. */
    const [reduceAmount, setReduceAmount] = useState("");

    const load = useCallback(async () => {
        setLoading(true);
        setLoadError(null);
        try {
            const page = await penaltyApi.list({ leaseId, propertyId, status: tab, page: pageIndex, size });
            const content = page.content ?? [];
            // A decision can empty the last page; step back rather than show an empty page.
            if (content.length === 0 && pageIndex > 0 && (page.totalElements ?? 0) > 0) {
                setPageIndex(Math.max(0, Math.ceil((page.totalElements ?? 0) / size) - 1));
                return;
            }
            setRows(content);
            setTotal(page.totalElements ?? content.length);
        } catch (e) {
            setRows([]);
            setTotal(0);
            setLoadError(e instanceof ApiError ? e.message : tl("journalsFailed"));
        } finally {
            setLoading(false);
        }
    }, [leaseId, propertyId, tab, pageIndex, size, tl]);

    useEffect(() => {
        load();
    }, [load]);

    const openDecision = (action: DecisionAction, row: PenaltyAssessment) => {
        setDecisionDate(todayIso());
        setDecisionNote("");
        setReduceAmount("");
        setActionError(null);
        setDecision({ action, row });
    };

    // Break-it round 1 (money) F1: the shared money parse (3 decimals / "1,5" are no amount).
    const reduceAmountNumber = moneyValueOrNull(reduceAmount) ?? Number.NaN;
    // Server rule (F14-28): 0 < amount < the current amount.
    const reduceAmountValid = decision?.action === "reduce"
        && reduceAmount !== ""
        && reduceAmountNumber > 0
        && reduceAmountNumber < decision.row.amount;

    const confirmDecision = async () => {
        if (!decision) return;
        const { action, row } = decision;
        setBusyId(row.id);
        setActionError(null);
        try {
            // Break-it R2 money2 F5: the amount this dialog showed; a proposal reduced
            // in another tab since is refused (409 penalty.changed), not charged.
            if (action === "approve") await penaltyApi.approve(row.id, decisionDate, row.amount);
            else if (action === "waive") await penaltyApi.waive(row.id, decisionNote || undefined);
            else if (action === "reduce") await penaltyApi.reduce(row.id, reduceAmountNumber, decisionNote.trim());
            else await penaltyApi.reverse(row.id, { date: decisionDate, note: decisionNote.trim() });
            setDecision(null);
            await load();
        } catch (e) {
            if (e instanceof ApiError && codedOf(e).code === "penalty.changed") {
                // Show the amount it has now; never retry the old one.
                setDecision(null);
                await load();
                setActionError(t("penaltyChanged"));
                return;
            }
            setActionError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("actionFailed"));
        } finally {
            setBusyId(null);
        }
    };

    // Break-it R2 money2 F1/F2: approval is a manual posting date — at most a year ahead.
    const approveDateTooFar = decision?.action === "approve" && isBeyondManualPostingWindow(decisionDate);

    const dialogTitle = decision
        ? `${t(decision.action)} — ${decision.row.renterName || decision.row.chequeNumber || ""} · ${fmtAmount(decision.row.amount)}`
        : "";

    return (
        <div data-testid="penalty-queue">
            <div className="flex items-center gap-1 p-1 bg-input/60 rounded-xl border border-border mb-4 w-fit">
                {TAB_ORDER.map(s => (
                    <button
                        key={s}
                        type="button"
                        data-testid={`penalty-tab-${s}`}
                        onClick={() => { setTab(s); setPageIndex(0); }}
                        className={cn(
                            "px-3 py-1.5 rounded-lg text-[11px] font-semibold transition-colors cursor-pointer focus:outline-none focus:ring-2 focus:ring-primary/30",
                            tab === s
                                ? "bg-surface text-foreground shadow-sm border border-border"
                                : "text-muted hover:text-foreground",
                        )}
                    >
                        {t(`penaltyStatus.${s}`)}
                    </button>
                ))}
            </div>

            {loadError && <LoadErrorBanner message={loadError} onRetry={load} />}
            {actionError && (
                <p className="mb-3 text-[11px] text-error" data-testid="penalty-error">
                    {actionError}
                </p>
            )}

            {loading ? (
                <div className="flex justify-center py-8">
                    <Loader2 size={16} className="animate-spin text-muted" />
                </div>
            ) : (
                <div className="bg-surface border border-border rounded-xl overflow-hidden shadow-sm">
                    <div className="overflow-x-auto">
                        <table className="w-full min-w-[1040px]">
                            <thead>
                                <tr className="bg-input/50">
                                    <th className={th}>{t("tenant")}</th>
                                    <th className={th}>{tLedger("propertyFilter")}</th>
                                    <th className={th}>{tl("chequeNo")}</th>
                                    <th className={th}>{t("failureReason")}</th>
                                    <th className={th}>{t("overstayBasis")}</th>
                                    <th className={`${th} text-end`}>{tl("amount")}</th>
                                    <th className={th}>{t("proposedAt")}</th>
                                    <th className={th}>{tl("actions")}</th>
                                </tr>
                            </thead>
                            <tbody>
                                {rows.map((p, i) => (
                                    <tr key={p.id} data-testid={`penalty-row-${i}`} className="border-t border-border hover:bg-input/20">
                                        <td className={td}>{p.renterName || "—"}</td>
                                        <td className={`${td} text-muted`}>{p.propertyName || "—"}</td>
                                        <td className={td}>{p.chequeNumber || "—"}</td>
                                        <td className={td}>
                                            {t(`reason.${p.reason}`)}
                                            {/*
                                              * F14-31: a server-generated row (a bounce or a late
                                              * clearing raised automatically) carries a translation
                                              * code and args instead of free text, so it reads in the
                                              * viewer's own language; `failureReason` in those args is
                                              * itself a code, read through the failure-reason labels.
                                              * A row a human proposed keeps its free-text description
                                              * (`LeasePenaltiesTab` collects it and posts it as
                                              * `description`) — the approver is the only person who
                                              * acts on this row, and used to be the one person never
                                              * shown why it exists.
                                              */}
                                            {p.descriptionCode ? (
                                                <span
                                                    className="block text-[11px] text-muted mt-0.5"
                                                    data-testid={`penalty-description-${i}`}
                                                >
                                                    {/* PR #400 review P3-4: a return with no recorded reason reads "Returned cheque". */}
                                                    {t(p.descriptionCode === "chequeReturned"
                                                        && !(p.descriptionArgs?.failureReason && t.has(`failureReasons.${p.descriptionArgs.failureReason}`))
                                                        ? "penaltyDescription.chequeReturnedNoReason"
                                                        : `penaltyDescription.${p.descriptionCode}`, {
                                                        ...p.descriptionArgs,
                                                        ...(p.descriptionArgs?.failureReason && t.has(`failureReasons.${p.descriptionArgs.failureReason}`)
                                                            ? { failureReason: t(`failureReasons.${p.descriptionArgs.failureReason}`) }
                                                            : {}),
                                                    })}
                                                </span>
                                            ) : p.description && (
                                                <span
                                                    className="block text-[11px] text-muted mt-0.5"
                                                    data-testid={`penalty-description-${i}`}
                                                >
                                                    {p.description}
                                                </span>
                                            )}
                                            {p.incidentDate && (
                                                <span className="block text-[10px] text-muted mt-0.5" data-testid={`penalty-incident-${i}`}>
                                                    {tl("penaltyIncidentDate")}: {fmtIsoDate(p.incidentDate, locale)}
                                                </span>
                                            )}
                                        </td>
                                        <td className={`${td} text-[11px]`} data-testid={`penalty-basis-${i}`}>
                                            {/* Client answer #14: which rent an overstay was priced from, and any change. */}
                                            {p.overstayBasis ? (
                                                <>
                                                    {p.overstayBasis.rent != null && (
                                                        <span className="block">
                                                            {t("overstayBasisRent", {
                                                                rent: fmtAmount(p.overstayBasis.rent),
                                                                from: p.overstayBasis.rentFrom ? fmtIsoDate(p.overstayBasis.rentFrom, locale) : "—",
                                                                to: p.overstayBasis.rentTo ? fmtIsoDate(p.overstayBasis.rentTo, locale) : "—",
                                                            })}
                                                        </span>
                                                    )}
                                                    <span className="block text-muted">
                                                        {t("overstayBasisCalc", {
                                                            rate: fmtAmount(p.overstayBasis.dayRate ?? 0),
                                                            days: p.overstayBasis.days ?? 0,
                                                            computed: fmtAmount(p.overstayBasis.computedAmount),
                                                        })}
                                                    </span>
                                                    {p.overstayBasis.overrideReason && (
                                                        <span className="block text-warning" data-testid={`penalty-basis-changed-${i}`}>
                                                            {t("overstayChanged", {
                                                                computed: fmtAmount(p.overstayBasis.computedAmount),
                                                                reason: p.overstayBasis.overrideReason,
                                                            })}
                                                        </span>
                                                    )}
                                                </>
                                            ) : <span className="text-muted">—</span>}
                                        </td>
                                        <td className={`${td} text-end tabular-nums font-semibold`}>
                                            {fmtAmount(p.amount)}
                                            {vatOf(p) > 0 && (
                                                <span className="block text-[10px] font-normal text-muted" data-testid={`penalty-vat-${i}`}>
                                                    {t("plusVat", { amount: fmtAmount(vatOf(p)) })}
                                                </span>
                                            )}
                                            {p.proposedAmount != null && (
                                                <span className="block text-[10px] font-normal text-muted" data-testid={`penalty-reduced-from-${i}`}>
                                                    {t("reducedFrom", { amount: fmtAmount(p.proposedAmount) })}
                                                </span>
                                            )}
                                        </td>
                                        <td className={`${td} text-muted`}>
                                            {p.proposedAt ? fmtIsoDate(p.proposedAt, locale) : "—"}
                                        </td>
                                        <td className={td}>
                                            <div className="flex items-center gap-1.5">
                                                {canDecide && p.status === "PROPOSED" && (
                                                    <>
                                                        <button
                                                            type="button"
                                                            data-testid={`penalty-approve-${i}`}
                                                            disabled={busyId === p.id}
                                                            onClick={() => openDecision("approve", p)}
                                                            className="px-2 py-1 rounded-md text-[10px] font-bold bg-success/10 text-success hover:bg-success/20 cursor-pointer disabled:opacity-50"
                                                        >
                                                            {t("approve")}
                                                        </button>
                                                        <button
                                                            type="button"
                                                            data-testid={`penalty-waive-${i}`}
                                                            disabled={busyId === p.id}
                                                            onClick={() => openDecision("waive", p)}
                                                            className="px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border cursor-pointer disabled:opacity-50"
                                                        >
                                                            {t("waive")}
                                                        </button>
                                                        <button
                                                            type="button"
                                                            data-testid={`penalty-reduce-${i}`}
                                                            disabled={busyId === p.id}
                                                            onClick={() => openDecision("reduce", p)}
                                                            className="px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border cursor-pointer disabled:opacity-50"
                                                        >
                                                            {t("reduce")}
                                                        </button>
                                                    </>
                                                )}
                                                {canDecide && p.status === "APPROVED" && (
                                                    <button
                                                        type="button"
                                                        data-testid={`penalty-reverse-${i}`}
                                                        disabled={busyId === p.id}
                                                        onClick={() => openDecision("reverse", p)}
                                                        className="px-2 py-1 rounded-md text-[10px] font-bold bg-error/10 text-error hover:bg-error/20 cursor-pointer disabled:opacity-50"
                                                    >
                                                        {t("reverse")}
                                                    </button>
                                                )}
                                            </div>
                                        </td>
                                    </tr>
                                ))}
                                {rows.length === 0 && (
                                    <tr>
                                        <td className={`${td} text-muted text-center py-6`} colSpan={8}>
                                            {t("noPenaltiesQueue")}
                                        </td>
                                    </tr>
                                )}
                            </tbody>
                        </table>
                    </div>
                    {total > 0 && (
                        <div className="px-3" data-testid="penalty-pagination">
                            <Pagination
                                currentPage={pageIndex + 1}
                                totalItems={total}
                                itemsPerPage={size}
                                onPageChange={p => setPageIndex(p - 1)}
                                onItemsPerPageChange={n => { setSize(n); setPageIndex(0); }}
                            />
                        </div>
                    )}
                </div>
            )}

            <LeaseDialog
                open={!!decision}
                title={dialogTitle}
                onClose={() => setDecision(null)}
                onConfirm={confirmDecision}
                confirmText={decision ? t(decision.action) : ""}
                cancelText={tl("cancel")}
                confirmDisabled={
                    approveDateTooFar
                    || (decision?.action === "waive" && !decisionNote.trim())
                    // F14-28: the server now requires a note on Reverse.
                    || (decision?.action === "reverse" && !decisionNote.trim())
                    || (decision?.action === "reduce" && (!reduceAmountValid || !decisionNote.trim()))
                }
                busy={busyId === decision?.row.id}
                destructive={decision?.action === "reverse"}
                confirmTestId={decision ? `penalty-${decision.action}-confirm` : "penalty-decision-confirm"}
            >
                <div className="space-y-3">
                    {/* A refusal reads inside the dialog that caused it, not behind it. */}
                    {actionError && (
                        <p role="alert" className="text-[11px] text-error" data-testid="penalty-dialog-error">{actionError}</p>
                    )}
                    {decision?.action === "approve" && (
                        // F15-18: what approval charges the renter, VAT included, before it is approved.
                        <dl className="grid grid-cols-3 gap-2 text-xs bg-input/60 rounded-lg px-3 py-2" data-testid="penalty-approve-breakdown">
                            <div><dt className="text-muted">{t("breakdownNet")}</dt><dd className="tabular-nums font-semibold"><bdi dir="ltr">{fmtAmount(decision.row.amount)}</bdi></dd></div>
                            <div><dt className="text-muted">{t("breakdownVat")}</dt><dd className="tabular-nums font-semibold"><bdi dir="ltr">{fmtAmount(vatOf(decision.row))}</bdi></dd></div>
                            <div><dt className="text-muted">{t("breakdownGross")}</dt><dd className="tabular-nums font-semibold"><bdi dir="ltr">{fmtAmount(decision.row.amount + vatOf(decision.row))}</bdi></dd></div>
                        </dl>
                    )}
                    {(decision?.action === "approve" || decision?.action === "reverse") && (
                        <div>
                            <label className={dialogLabel} htmlFor="penalty-decision-date">
                                {t("decisionDate")}
                            </label>
                            <input
                                id="penalty-decision-date"
                                data-testid="penalty-decision-date"
                                type="date"
                                className={dialogField}
                                value={decisionDate}
                                max={decision?.action === "approve" ? maxManualPostingDateIso() : undefined}
                                aria-invalid={approveDateTooFar}
                                onChange={e => setDecisionDate(e.target.value)}
                            />
                            {approveDateTooFar && (
                                <p role="alert" className="text-[10px] text-error mt-1" data-testid="penalty-decision-date-error">
                                    {tm("dateTooFar", { max: formatDate(maxManualPostingDateIso()) })}
                                </p>
                            )}
                        </div>
                    )}
                    {decision?.action === "reduce" && (
                        <div>
                            <label className={dialogLabel} htmlFor="penalty-reduce-amount">
                                {t("newAmount")}
                            </label>
                            <MoneyTextInput
                                id="penalty-reduce-amount"
                                data-testid="penalty-reduce-amount"
                                className={dialogField}
                                value={reduceAmount}
                                onChange={setReduceAmount}
                            />
                            {reduceAmount !== "" && !reduceAmountValid && !moneyTextInvalid(reduceAmount) && (
                                <p className="text-[10px] text-error mt-1" data-testid="penalty-reduce-amount-error">
                                    {t("reduceAmountInvalid", { amount: fmtAmount(decision.row.amount) })}
                                </p>
                            )}
                        </div>
                    )}
                    {(decision?.action === "waive" || decision?.action === "reverse" || decision?.action === "reduce") && (
                        <div>
                            <label className={dialogLabel} htmlFor="penalty-decision-note">
                                {t("decisionNote")}
                                {(decision?.action === "reverse" || decision?.action === "reduce") ? " *" : ""}
                            </label>
                            <input
                                id="penalty-decision-note"
                                data-testid="penalty-decision-note"
                                className={dialogField}
                                value={decisionNote}
                                onChange={e => setDecisionNote(e.target.value)}
                            />
                            {(decision?.action === "reverse" || decision?.action === "reduce") && !decisionNote.trim() && (
                                <p className="text-[10px] text-muted mt-1" data-testid="penalty-decision-note-hint">
                                    {t("decisionNoteRequired")}
                                </p>
                            )}
                        </div>
                    )}
                </div>
            </LeaseDialog>
        </div>
    );
}

/** F15-18: the VAT a charge carries — posted once approved, else what approval will add. */
function vatOf(p: PenaltyAssessment): number {
    return p.expectedVat ?? p.vatAmount ?? 0;
}
