"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "./LeaseDialog";
import {
    ApiError,
    leaseApi,
    type IncomeFromOptions,
    type LeaseDetail,
    type PostLeaseDryRunResponse,
    type PostLeaseResponse,
    type TransferJournals,
} from "@/lib/api/leasing";
import { fmtAmount } from "@/lib/api/ledger";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import { formatDate } from "@/lib/format";
import { isLeaseChanged } from "@/lib/leases/leaseVersion";

/**
 * The review step in front of the Post button.
 *
 * It calls the server's own dry run rather than re-deciding anything here: the
 * same validation the real post runs, with nothing written. That matters
 * because the two cannot then disagree — a screen that approves a post the
 * server refuses is worse than no review at all.
 *
 * Every error comes back as its own string and every one of them is rendered.
 * Showing the first and hiding the rest turns one round of corrections into
 * four.
 */

/** The figures of a `lease.chequeMismatch` refusal, already formatted by the server. */
type ChequeMismatch = { amountToCollect: string; chequeTotal: string; difference: string; direction: "short" | "over" };

/** The refusal's args when it is the cheque-grid difference the user may confirm, else null. */
export function chequeMismatchOf(err: unknown): ChequeMismatch | null {
    const c = codedOf(err);
    if (c.code !== "lease.chequeMismatch" || !c.args) return null;
    const a = c.args;
    return {
        amountToCollect: String(a.amountToCollect ?? ""),
        chequeTotal: String(a.chequeTotal ?? ""),
        difference: String(a.difference ?? ""),
        direction: a.direction === "over" ? "over" : "short",
    };
}

type Props = {
    open: boolean;
    lease: LeaseDetail;
    onClose: () => void;
    onPosted: (res: PostLeaseResponse) => void;
    /**
     * Break-it R2 F2: the contract changed since this dialog loaded it (409
     * lease.changed). The page reloads the lease; the new version re-prices the
     * dialog, so the user reviews the new figures before posting them.
     */
    onStale?: () => void;
};

export default function PostLeaseDialog({ open, lease, onClose, onPosted, onStale }: Props) {
    const t = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const [dry, setDry] = useState<PostLeaseDryRunResponse | null>(null);
    const [loading, setLoading] = useState(false);
    const [posting, setPosting] = useState(false);
    const [error, setError] = useState<string | null>(null);
    // Break-it R2 F2: "this contract changed" outlives the re-pricing it triggers.
    const [stale, setStale] = useState<string | null>(null);
    // Back-dated contracts (client call, Nov 2026): the month income starts from.
    const backdated = isBackdated(lease);
    const [incomeFrom, setIncomeFrom] = useState<string | null>(null);
    const [income, setIncome] = useState<IncomeFromOptions | null>(null);
    // Client ask (16 Dec 2026): the cheques differ from the contract; "Do you still want to post?"
    const [mismatch, setMismatch] = useState<ChequeMismatch | null>(null);

    useEffect(() => {
        if (!open || !backdated) {
            setIncome(null);
            setIncomeFrom(null);
            return;
        }
        let cancelled = false;
        Promise.resolve()
            .then(() => leaseApi.incomeFrom(lease.id, incomeFrom))
            .then(res => {
                if (cancelled) return;
                setIncome(res);
                if (incomeFrom == null && res.backdated) setIncomeFrom(res.defaultFrom);
            })
            .catch((e: unknown) => {
                if (!cancelled) setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("postFailed"));
            });
        return () => {
            cancelled = true;
        };
    }, [open, backdated, lease.id, lease.version, incomeFrom, t, tCommon]);

    useEffect(() => {
        if (!open) {
            setDry(null);
            setError(null);
            setStale(null);
            setMismatch(null);
            return;
        }
        let cancelled = false;
        setLoading(true);
        setError(null);
        leaseApi
            .dryRunPost(lease.id)
            .then(res => {
                if (!cancelled) setDry(res);
            })
            .catch((e: unknown) => {
                if (!cancelled) setError(e instanceof ApiError ? e.message : t("postFailed"));
            })
            .finally(() => {
                if (!cancelled) setLoading(false);
            });
        return () => {
            cancelled = true;
        };
        // lease.version: a reload after a 409 lease.changed prices the contract again.
    }, [open, lease.id, lease.version, t]);

    const handlePost = async (acceptChequeMismatch = false) => {
        setPosting(true);
        setError(null);
        setStale(null);
        try {
            // Break-it R2 F2: the version these figures were priced on; the server refuses a newer contract.
            const from = income?.backdated ? incomeFrom : null;
            const res = acceptChequeMismatch
                ? await leaseApi.post(lease.id, lease.version, from, true)
                : from
                ? await leaseApi.post(lease.id, lease.version, from)
                : await leaseApi.post(lease.id, lease.version);
            setMismatch(null);
            onPosted(res);
        } catch (e) {
            setMismatch(null);
            const m = acceptChequeMismatch ? null : chequeMismatchOf(e);
            if (m) {
                // Not a dead end: show the figures and let the user confirm.
                setMismatch(m);
                return;
            }
            if (isLeaseChanged(e)) {
                setStale(serverText(tCommon, e) || (e as ApiError).message);
                onStale?.();
                return;
            }
            // F15-07: a coded refusal (e.g. a fee charged on both leases) in the user's language.
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("postFailed"));
        } finally {
            setPosting(false);
        }
    };

    const ok = !!dry?.ok;

    return (
        <>
        <LeaseDialog
            open={open}
            title={t("dryRunTitle")}
            onClose={onClose}
            onConfirm={() => handlePost()}
            confirmText={t("postLease")}
            cancelText={t("cancel")}
            // QA-22: a back-dated contract posts only once its income choice has loaded.
            confirmDisabled={!ok || (backdated && !income)}
            busy={posting || loading}
            confirmTestId="post-lease-confirm"
        >
            <div data-testid="post-dry-run" className="space-y-3 text-xs">
                <p className="text-muted">
                    {lease.displayContractNumber
                        ? t("postConfirmNumbered", { number: lease.displayContractNumber })
                        : t("postConfirmUnnumbered")}
                </p>

                {loading && <p className="text-muted">{t("dryRunLoading")}</p>}

                {dry && (
                    <>
                        <dl className="space-y-1.5 rounded-xl border border-border bg-input/30 px-3 py-2.5">
                            <Row label={t("contractValue")} value={fmtAmount(dry.contractValue)} />
                            <Row label={t("vat")} value={fmtAmount(dry.contractValueInclVat - dry.contractValue)} />
                            <Row label={t("contractValueInclVat")} value={fmtAmount(dry.contractValueInclVat)} />
                            {(dry.depositTotal ?? 0) > 0 && (
                                <Row label={t("depositHeldNotIncome")} value={fmtAmount(dry.depositTotal ?? 0)} testId="post-deposit-total" />
                            )}
                            <Row label={t("chequeTotal")} value={fmtAmount(dry.chequeTotal)} testId="post-cheque-total" />
                            {dry.depositCarriedForward > 0 && (
                                <Row label={t("depositCarriedForward")} value={fmtAmount(dry.depositCarriedForward)} />
                            )}
                            {!!dry.carriedCheques?.length && (
                                <Row label={t("carriedChequesTotal", { count: dry.carriedCheques.length })}
                                     value={fmtAmount(dry.carriedCheques.reduce((sum, c) => sum + c.amount, 0))} testId="post-carried-total" />
                            )}
                        </dl>
                        {/* F15-13: the carried instruments the post registers on this lease. */}
                        {!!dry.carriedCheques?.length && (
                            <ul className="space-y-0.5 text-muted" data-testid="post-carried-cheques">
                                {dry.carriedCheques.map(c => (
                                    <li key={`${c.seqNo}-${c.chequeNumber}`} className="flex gap-2">
                                        <span>{t("carriedCheque", { number: c.chequeNumber ?? String(c.seqNo) })}</span>
                                        <bdi dir="ltr">{formatDate(c.chequeDate)}</bdi>
                                        <span className="ms-auto tabular-nums"><bdi dir="ltr">{fmtAmount(c.amount)}</bdi></span>
                                    </li>
                                ))}
                            </ul>
                        )}
                        {/* #100-f: the transfer's own journal groups, in posting order. */}
                        {dry.journals.transfer && (
                            <TransferGroups groups={dry.journals.transfer} />
                        )}
                        <p className="text-muted" data-testid="post-journals">
                            {t("dryRunJournals", {
                                tco: dry.journals.tco,
                                tcoLines: dry.journals.tcoLines,
                                pdr: dry.journals.pdr,
                            })}
                        </p>
                        {income?.backdated && income.earliest && income.latest && (
                            <IncomeFromSection
                                options={income}
                                startDate={lease.startDate!}
                                value={incomeFrom}
                                onChange={setIncomeFrom}
                            />
                        )}
                        {!!dry.notices?.length && (
                            <ul data-testid="post-dry-run-notices" className="space-y-1 text-info list-disc ms-4">
                                {dry.notices.map((n, i) => (
                                    <li key={i}>{n}</li>
                                ))}
                            </ul>
                        )}
                        {ok ? (
                            <p className="text-success font-semibold" data-testid="post-dry-run-ok">
                                {t("dryRunOk")}
                            </p>
                        ) : (
                            <div>
                                <p className="text-error font-semibold mb-1">{t("dryRunErrors")}</p>
                                <ul data-testid="post-dry-run-errors" className="space-y-1 text-error list-disc ms-4">
                                    {dry.errors.map((e, i) => (
                                        <li key={i}>{e}</li>
                                    ))}
                                </ul>
                            </div>
                        )}
                    </>
                )}

                {(stale || error) && (
                    <p className="text-error" data-testid="post-error" role="alert">
                        {stale ?? error}
                    </p>
                )}
            </div>
        </LeaseDialog>
        {/* Client ask (16 Dec 2026): a grid that differs from the contract is confirmed, not refused. */}
        <LeaseDialog
            open={open && !!mismatch}
            title={t("postMismatchTitle")}
            onClose={() => setMismatch(null)}
            onConfirm={() => handlePost(true)}
            confirmText={t("postAnyway")}
            cancelText={t("cancel")}
            busy={posting}
            confirmTestId="post-mismatch-confirm"
        >
            {mismatch && (
                <div data-testid="post-mismatch" className="space-y-3 text-xs">
                    <dl className="space-y-1.5 rounded-xl border border-warning/40 bg-warning/5 px-3 py-2.5">
                        <Row label={t("postMismatchContractTotal")} value={mismatch.amountToCollect} testId="post-mismatch-contract" />
                        <Row label={t("postMismatchChequeTotal")} value={mismatch.chequeTotal} testId="post-mismatch-cheques" />
                        <Row label={t("postMismatchDifference")} value={mismatch.difference} testId="post-mismatch-difference" />
                    </dl>
                    <p>
                        {t(mismatch.direction === "over" ? "postMismatchOver" : "postMismatchShort", { diff: mismatch.difference })}
                    </p>
                    <p className="font-semibold">{t("postMismatchQuestion")}</p>
                </div>
            )}
        </LeaseDialog>
        </>
    );
}

/** The term started before the month of the contract date (the server decides; this only saves a call). */
export function isBackdated(lease: Pick<LeaseDetail, "startDate" | "contractDate">): boolean {
    if (!lease.contractDate || !lease.startDate) return false;
    return lease.startDate < `${lease.contractDate.slice(0, 7)}-01`;
}

function IncomeFromSection({ options, startDate, value, onChange }: {
    options: IncomeFromOptions;
    startDate: string;
    value: string | null;
    onChange: (v: string) => void;
}) {
    const t = useTranslations("Leasing");
    const label = (iso: string) => `${iso.slice(5, 7)}/${iso.slice(0, 4)}`;
    // Two choices (Kunal, 7 Nov 2026): one entry this month (the default), or each
    // month in its own month — as far back as the books are open. "Spread" asks
    // for the earliest open month; anything before it still folds.
    const oneEntry = options.defaultFrom!;
    const spreadFrom = options.earliest!;
    const canSpread = spreadFrom < oneEntry;
    const current = value ?? oneEntry;
    const choice = (id: "one" | "spread", month: string, text: string, disabled = false) => (
        <label className={`flex items-center gap-2 ${disabled ? "opacity-50" : "cursor-pointer"}`}>
            <input
                type="radio"
                name="post-income-from"
                data-testid={`post-income-from-${id}`}
                checked={current === month}
                disabled={disabled}
                onChange={() => onChange(month)}
            />
            <span>{text}</span>
        </label>
    );
    return (
        <div data-testid="post-income-from" className="space-y-1.5 rounded-xl border border-warning/40 bg-warning/5 px-3 py-2.5">
            <p className="font-semibold">{t("incomeFrom.title")}</p>
            <p className="text-muted">{t("incomeFrom.help")}</p>
            <div role="radiogroup" aria-label={t("incomeFrom.label")} className="space-y-1">
                {choice("one", oneEntry, t("incomeFrom.oneEntry", { month: label(oneEntry) }))}
                {choice("spread", canSpread ? spreadFrom : "", t("incomeFrom.spread"), !canSpread)}
            </div>
            {!canSpread && <p className="text-muted">{t("incomeFrom.spreadClosed")}</p>}
            {canSpread && spreadFrom > `${startDate.slice(0, 7)}-01` && (
                <p className="text-muted">{t("incomeFrom.spreadPartly", { month: label(spreadFrom) })}</p>
            )}
            {options.foldedMonths > 0 ? (
                <p data-testid="post-income-from-fold">
                    {t("incomeFrom.fold", {
                        months: options.foldedMonths,
                        amount: fmtAmount(options.foldedAmount),
                        date: formatDate(options.catchUpOn ?? ""),
                    })}
                </p>
            ) : (
                <p className="text-muted" data-testid="post-income-from-fold">{t("incomeFrom.noFold")}</p>
            )}
        </div>
    );
}

function TransferGroups({ groups }: { groups: TransferJournals }) {
    const t = useTranslations("Leasing");
    const moveDate = formatDate(groups.moveDate);
    const jvDate = formatDate(groups.balanceCarriedDate);
    return (
        <div data-testid="post-transfer-journals">
            <p className="text-muted font-semibold mb-1">{t("dryRunTransfer.title")}</p>
            <dl className="space-y-1.5 rounded-xl border border-border bg-input/30 px-3 py-2.5">
                {groups.pdrReversals > 0 && (
                    <Row label={t("dryRunTransfer.pdrReversals", { count: groups.pdrReversals, date: moveDate })}
                         value={fmtAmount(groups.pdrReversalTotal)} testId="post-transfer-pdr" />
                )}
                {groups.unearned > 0 && (
                    <Row label={t("dryRunTransfer.tcr", { date: moveDate })} value={fmtAmount(groups.unearned)} testId="post-transfer-tcr" />
                )}
                {groups.unearnedVat > 0 && (
                    <Row label={t("dryRunTransfer.tcrVat")} value={fmtAmount(groups.unearnedVat)} testId="post-transfer-tcr-vat" />
                )}
                {groups.balanceCarried !== 0 && (
                    <Row label={t(groups.balanceCarried < 0 ? "dryRunTransfer.balancePrepaid" : "dryRunTransfer.balanceOwed", { date: jvDate })}
                         value={fmtAmount(Math.abs(groups.balanceCarried))} testId="post-transfer-balance" />
                )}
                {groups.depositCarried > 0 && (
                    <Row label={t("dryRunTransfer.deposit")} value={fmtAmount(groups.depositCarried)} testId="post-transfer-deposit" />
                )}
            </dl>
        </div>
    );
}

function Row({ label, value, testId }: { label: string; value: string; testId?: string }) {
    return (
        <div className="flex items-center justify-between gap-3">
            <dt className="text-muted">{label}</dt>
            <dd className="font-semibold tabular-nums" data-testid={testId}>
                <bdi dir="ltr">{value}</bdi>
            </dd>
        </div>
    );
}
