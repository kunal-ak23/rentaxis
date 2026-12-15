"use client";

import { useCallback, useEffect, useMemo, useState } from "react";
import { useSearchParams } from "next/navigation";
import { useLocale, useTranslations } from "next-intl";
import { useSession } from "next-auth/react";
import { Banknote, Filter, Receipt, ShieldCheck } from "lucide-react";
import { Link } from "@/i18n/routing";
import { Pagination } from "@/components/ui/Pagination";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { optionText, reportOptionsOf } from "@/components/finance/reportOptions";
import ChequeStatusBadge from "@/components/cheques/ChequeStatusBadge";
import { daysSince, isAwaitingClearing, isStaleDeposit } from "@/components/cheques/depositedAge";
import ChequeActionDialog from "@/components/cheques/ChequeActionDialog";
import ScanChequesLauncher from "@/components/cheques/ScanChequesLauncher";
import ChequeScanLink from "@/components/cheques/ChequeScanLink";
import BounceFlow from "@/components/cheques/BounceFlow";
import ReplaceChequeDialog from "@/components/cheques/ReplaceChequeDialog";
import ReceiveCashDialog from "@/components/cheques/ReceiveCashDialog";
import { downloadChequeReceipt } from "@/components/cheques/receiptDownload";
import ClearBatchDialog from "@/components/cheques/ClearBatchDialog";
import WithdrawBatchDialog from "@/components/cheques/WithdrawBatchDialog";
import { LeasePicker } from "@/components/pickers/LeasePicker";
import UnappliedPaymentsTile from "@/components/cheques/UnappliedPaymentsTile";
import { registerActionsFor, type RegisterAction } from "@/components/cheques/registerActions";
import { chequeLabel } from "@/components/cheques/chequeLabel";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { fmtAmount, type Page } from "@/lib/api/ledger";
import {
    ApiError,
    chequeApi,
    type AgingReport,
    type Cheque,
    type ChequeMode,
    type ChequeStatus,
    type ChequeSummary,
} from "@/lib/api/leasing";
import {
    filtersFromQuery,
    queryWithFilters,
    REGISTER_MODES,
    REGISTER_STATUSES,
    type RegisterFilters,
} from "@/components/cheques/registerFilters";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { bankRecApi, type ChequeEvidence } from "@/lib/api/bankRec";

const field =
    "bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";
const th = "text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const td = "px-4 py-3 text-xs text-foreground";

// Draft rows never enter the register — the server never returns them, and
// offering DRAFT as a filter would let the operator ask for something the
// endpoint can never answer.
const STATUS_OPTIONS: ChequeStatus[] = REGISTER_STATUSES;
const MODE_OPTIONS: ChequeMode[] = REGISTER_MODES;

type Filters = RegisterFilters;

/** The dialog's own single-row action set — bounce, replace and receipt are handled separately. */
type SingleRowAction = Extract<RegisterAction, "deposit" | "receive" | "details" | "cancel" | "clear" | "releaseOnline" | "withdraw">;

/**
 * The cheque register (Cheque / Cash Collection › Cheque register). Embedded
 * in the hub it renders an h2 and drops the cross-links to the other cheque
 * views, which are the hub's own pills there. `?receive=1` opens the cash
 * receipt straight away (the contract's "Record payment" lands here).
 */
export default function ChequeRegisterPanel({ embedded = false }: { embedded?: boolean }) {
    const Heading = embedded ? "h2" : "h1";
    const t = useTranslations("Cheques");
    const tl = useTranslations("Leasing");
    const tLedger = useTranslations("Ledger");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const allowed = hasPermission(userRole, "canManageCheques");
    const canCancel = hasPermission(userRole, "canCancelCheques");

    const tSafe = useTranslations("SafeDelete");
    const properties = useNameLookup("properties", allowed);
    const searchParams = useSearchParams();

    // #85: the register opens on the filters in its URL (`?status=BOUNCED`), so a
    // link from the dashboard or a notification lands on the rows it promised.
    const [draft, setDraft] = useState<Filters>(() => filtersFromQuery(searchParams));
    const [applied, setApplied] = useState<Filters>(draft);
    const [page, setPage] = useState<Page<Cheque> | null>(null);
    const [pageIndex, setPageIndex] = useState(0);
    const [size, setSize] = useState(25);
    const [loading, setLoading] = useState(true);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [receiptError, setReceiptError] = useState<string | null>(null);

    const [summary, setSummary] = useState<ChequeSummary | null>(null);
    const [aging, setAging] = useState<AgingReport | null>(null);

    const [dialogAction, setDialogAction] = useState<{ action: SingleRowAction; cheque: Cheque } | null>(null);
    const [bounceTarget, setBounceTarget] = useState<Cheque | null>(null);
    const [replaceTarget, setReplaceTarget] = useState<Cheque | null>(null);
    // A row's own "Attach scan" (restored from the pre-v2 collect dialog's scanner).
    const [scanTarget, setScanTarget] = useState<Cheque | null>(null);
    // `?receive=1` (Accounting › Cash receipt) opens the cash receipt: on arrival, and again when the link is
    // followed while this tab is already open (the state is adjusted during render when the parameter appears).
    // The parameter is then taken out of the address bar, so the next click adds it afresh.
    const receiveAsked = searchParams?.get("receive") === "1";
    const [cashReceiptOpen, setCashReceiptOpen] = useState(receiveAsked);
    const [receiveSeen, setReceiveSeen] = useState(receiveAsked);
    if (receiveAsked !== receiveSeen) {
        setReceiveSeen(receiveAsked);
        if (receiveAsked) setCashReceiptOpen(true);
    }
    useEffect(() => {
        if (!receiveAsked || typeof window === "undefined") return;
        const url = new URL(window.location.href);
        url.searchParams.delete("receive");
        window.history.replaceState(window.history.state, "", url.pathname + url.search + url.hash);
    }, [receiveAsked]);

    // Batch clearing (#57): offered only while the register is filtered to
    // DEPOSITED, so every tickable row is one the server will accept. Keyed by
    // id so each tick carries its amount into the total. Every reload prunes
    // the selection to the deposited rows it returned (see `load`): a row
    // cleared or bounced from its own menu, or by a colleague, leaves the
    // list, and a tick the operator can no longer see or untick must not stay
    // in the count, the total or the batch the server would refuse whole.
    // Client meeting 14 Dec 2026: the unfiltered register offers it too, on its
    // deposited rows only (every other row's box is disabled), so selected
    // deposited cheques are cleared together without filtering first.
    const batchMode = applied.status === "DEPOSITED"
        || (!applied.status && (page?.content ?? []).some(c => c.status === "DEPOSITED"));
    const [selected, setSelected] = useState<Map<string, number>>(new Map());
    const [clearBatchOpen, setClearBatchOpen] = useState(false);
    // Plan A4: the same Deposited selection, pulled back from the bank together.
    const [withdrawBatchOpen, setWithdrawBatchOpen] = useState(false);
    const selectedIds = useMemo(() => [...selected.keys()], [selected]);
    const selectedTotal = useMemo(() => [...selected.values()].reduce((sum, a) => sum + a, 0), [selected]);

    // The Bank column (finance-ops spec §3): statement evidence for the cleared
    // rows on this page. Evidence only — clearing by hand stays as it is.
    const [evidence, setEvidence] = useState<Map<string, ChequeEvidence>>(new Map());
    useEffect(() => {
        const cleared = (page?.content ?? []).filter(c => c.status === "CLEARED").map(c => c.id);
        let alive = true;
        bankRecApi.chequeEvidence(cleared)
            .then(list => alive && setEvidence(new Map((Array.isArray(list) ? list : []).map(e => [e.chequeId, e]))))
            .catch(() => alive && setEvidence(new Map()));
        return () => {
            alive = false;
        };
    }, [page]);

    const load = useCallback(async () => {
        setLoading(true);
        setLoadError(null);
        try {
            const result = await chequeApi.list({
                status: applied.status || undefined,
                mode: applied.mode || undefined,
                propertyId: applied.propertyId || undefined,
                from: applied.from || undefined,
                to: applied.to || undefined,
                depositedFrom: applied.depositedFrom || undefined,
                depositedTo: applied.depositedTo || undefined,
                leaseId: applied.contractId || undefined,
                search: applied.search || undefined,
                page: pageIndex,
                size,
            });
            setPage(result);
            const visible = new Set(result.content.filter(c => c.status === "DEPOSITED").map(c => c.id));
            setSelected(prev => {
                if ([...prev.keys()].every(id => visible.has(id))) return prev;
                const next = new Map<string, number>();
                for (const [id, amount] of prev) if (visible.has(id)) next.set(id, amount);
                return next;
            });
        } catch (err) {
            setPage(null);
            setSelected(prev => (prev.size === 0 ? prev : new Map()));
            setLoadError(err instanceof ApiError ? err.message : tCommon("loadFailed"));
        } finally {
            setLoading(false);
        }
    }, [applied, pageIndex, size, tCommon]);

    const loadTiles = useCallback(async () => {
        try {
            const [s, a] = await Promise.all([
                chequeApi.summary(applied.propertyId || undefined),
                chequeApi.aging(applied.propertyId || undefined),
            ]);
            setSummary(s);
            setAging(a);
        } catch {
            setSummary(null);
            setAging(null);
        }
    }, [applied.propertyId]);

    useEffect(() => {
        if (!allowed) {
            setLoading(false);
            return;
        }
        load();
    }, [allowed, load]);

    useEffect(() => {
        if (!allowed) return;
        loadTiles();
    }, [allowed, loadTiles]);

    const apply = () => {
        setPageIndex(0);
        setApplied(draft);
        setSelected(new Map());
        // …and writes them back, so the filtered register is a URL that can be
        // copied, reloaded or sent. replaceState, not a navigation: nothing needs
        // to re-render beyond what setApplied already does.
        if (typeof window !== "undefined") {
            const next = window.location.pathname + queryWithFilters(window.location.search, draft);
            window.history.replaceState(window.history.state, "", next);
        }
    };

    const refresh = () => {
        load();
        loadTiles();
    };

    const openAction = (cheque: Cheque, action: RegisterAction) => {
        if (action === "receipt") {
            // QA-26: saved in place; a refusal shows in the banner instead of nothing.
            setReceiptError(null);
            void downloadChequeReceipt(cheque.id, t("receiptFailed")).then(problem => {
                if (problem) setReceiptError(problem);
            });
            return;
        }
        if (action === "bounce") {
            setBounceTarget(cheque);
            return;
        }
        if (action === "replace") {
            setReplaceTarget(cheque);
            return;
        }
        setDialogAction({ action: action as SingleRowAction, cheque });
    };

    if (userRole && !allowed) {
        return (
            <div className="max-w-4xl">
                <div className="bg-surface rounded-xl p-12 shadow-sm border border-border text-center">
                    <ShieldCheck size={48} className="mx-auto text-muted mb-4" />
                    <h2 className="text-lg font-bold text-foreground mb-2">{tLedger("accessDeniedTitle")}</h2>
                    <p className="text-sm text-muted">{t("accessDenied")}</p>
                </div>
            </div>
        );
    }

    const rows = page?.content ?? [];
    // Only deposited rows can be ticked (the unfiltered register shows others too).
    const tickable = rows.filter(c => c.status === "DEPOSITED");
    const allOnPageSelected = tickable.length > 0 && tickable.every(c => selected.has(c.id));
    const toggleOne = (c: Cheque) => {
        setSelected(prev => {
            const next = new Map(prev);
            if (next.has(c.id)) next.delete(c.id);
            else next.set(c.id, c.amount);
            return next;
        });
    };
    const toggleAllOnPage = () => {
        setSelected(prev => {
            const next = new Map(prev);
            if (allOnPageSelected) {
                for (const c of tickable) next.delete(c.id);
            } else {
                for (const c of tickable) next.set(c.id, c.amount);
            }
            return next;
        });
    };
    const summaryTiles = summary
        ? [
              { key: "registered", label: t("summary.registered"), count: summary.registeredCount, amount: summary.registeredAmount },
              { key: "deposited", label: t("summary.deposited"), count: summary.depositedCount, amount: summary.depositedAmount },
              { key: "clearedThisMonth", label: t("summary.clearedThisMonth"), count: null, amount: summary.clearedThisMonthAmount },
              { key: "bounced", label: t("summary.bounced"), count: summary.bouncedCount, amount: summary.bouncedAmount },
              { key: "due", label: t("summary.due"), count: summary.dueCount, amount: summary.dueAmount },
              { key: "overdue", label: t("summary.overdue"), count: summary.overdueCount, amount: summary.overdueAmount },
          ]
        : [];

    return (
        <div>
            <div className="flex items-start justify-between gap-4 mb-6">
                <div>
                    <Heading className="text-xl font-bold text-foreground tracking-tight mb-1 flex items-center gap-2">
                        <Receipt size={20} className="text-primary" />
                        {t("register")}
                    </Heading>
                </div>
                <div className="flex items-center gap-2">
                    {!embedded && (
                        <>
                            <Link
                                href="/dashboard/finance/cheques/collection"
                                className="px-3 py-2 rounded-lg text-xs font-semibold border border-border text-foreground hover:bg-input/40"
                            >
                                {t("collection")}
                            </Link>
                            <Link
                                href="/dashboard/finance/cheques/return-replace"
                                className="px-3 py-2 rounded-lg text-xs font-semibold border border-border text-foreground hover:bg-input/40"
                            >
                                {t("returnReplace")}
                            </Link>
                            <Link
                                href="/dashboard/finance/cheques/post-dated"
                                className="px-3 py-2 rounded-lg text-xs font-semibold border border-border text-foreground hover:bg-input/40"
                            >
                                {t("postDated")}
                            </Link>
                        </>
                    )}
                    <button
                        type="button"
                        data-testid="open-cash-receipt"
                        onClick={() => setCashReceiptOpen(true)}
                        className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold cursor-pointer"
                    >
                        <Banknote size={13} />
                        {t("cashReceipt")}
                    </button>
                </div>
            </div>

            {loadError && <LoadErrorBanner message={loadError} onRetry={refresh} />}
            {receiptError && (
                <p role="alert" data-testid="register-receipt-error" className="text-xs text-danger">{receiptError}</p>
            )}

            <UnappliedPaymentsTile visible={canCancel} />

            {summary && (
                <div
                    data-testid="cheque-summary-tiles"
                    className="bg-surface border border-border rounded-xl px-5 py-4 mb-4 grid grid-cols-2 md:grid-cols-6 gap-2"
                >
                    {summaryTiles.map((tile, i) => (
                        <div
                            key={tile.key}
                            data-testid={`cheque-summary-${tile.key}`}
                            className={i < summaryTiles.length - 1 ? "border-e border-border pe-2" : ""}
                        >
                            <div className="text-[10.5px] text-muted uppercase tracking-wider font-semibold">{tile.label}</div>
                            <div className="font-mono text-[16px] font-bold text-foreground tabular-nums">{fmtAmount(tile.amount)}</div>
                            {tile.count != null && <div className="text-[10.5px] text-muted">{tile.count}</div>}
                        </div>
                    ))}
                </div>
            )}

            {aging && aging.totalCount > 0 && (
                <div data-testid="cheque-aging-strip" className="bg-surface border border-border rounded-xl px-5 py-3 mb-6 flex flex-wrap items-center gap-4">
                    {aging.buckets.map(b => (
                        <div key={b.label} data-testid={`cheque-aging-${b.label}`} className="text-[11px]">
                            <span className="text-muted">{b.label}: </span>
                            <span className="font-semibold">{b.count}</span>
                            <span className="text-muted"> ({fmtAmount(b.amount)})</span>
                        </div>
                    ))}
                </div>
            )}

            <div className="bg-surface border border-border rounded-xl shadow-sm p-4 mb-6">
                <div className="flex flex-wrap items-end gap-4">
                    <div>
                        <label className={label} htmlFor="cq-search">{t("searchPlaceholder")}</label>
                        <input
                            id="cq-search"
                            data-testid="cheque-search"
                            className={`${field} min-w-[14rem]`}
                            placeholder={t("searchPlaceholder")}
                            value={draft.search}
                            onChange={ev => setDraft({ ...draft, search: ev.target.value })}
                        />
                    </div>
                    <div>
                        <label className={label} htmlFor="cq-status">{tLedger("status")}</label>
                        <select
                            id="cq-status"
                            data-testid="cheque-status-filter"
                            className={`${field} min-w-[10rem]`}
                            value={draft.status}
                            onChange={ev => setDraft({ ...draft, status: ev.target.value as ChequeStatus | "" })}
                        >
                            <option value="">{tl("allStatuses")}</option>
                            {STATUS_OPTIONS.map(s => (
                                <option key={s} value={s}>{t(`status.${s}`)}</option>
                            ))}
                        </select>
                    </div>
                    <div>
                        <label className={label} htmlFor="cq-mode">{tl("chequeMode")}</label>
                        <select
                            id="cq-mode"
                            data-testid="cheque-mode-filter"
                            className={`${field} min-w-[9rem]`}
                            value={draft.mode}
                            onChange={ev => setDraft({ ...draft, mode: ev.target.value as ChequeMode | "" })}
                        >
                            <option value="">{t("allModes")}</option>
                            {MODE_OPTIONS.map(m => (
                                <option key={m} value={m}>{tl(`mode.${m}`)}</option>
                            ))}
                        </select>
                    </div>
                    {/* Embedded in the hub, the hub's property filter (same `propertyId` in the URL) is the one shown (#104). */}
                    <div hidden={embedded}>
                        <label className={label} htmlFor="cq-property">{tLedger("propertyFilter")}</label>
                        <select
                            id="cq-property"
                            data-testid="cheque-property-filter"
                            className={`${field} min-w-[12rem]`}
                            value={draft.propertyId}
                            onChange={ev => setDraft({ ...draft, propertyId: ev.target.value })}
                        >
                            <option value="">{tLedger("selectProperty")}</option>
                            {reportOptionsOf(properties).map(p => (
                                <option key={p.id} value={p.id}>{optionText(p, tSafe("archived"))}</option>
                            ))}
                        </select>
                    </div>
                    <div>
                        <label className={label} htmlFor="cq-from">{tLedger("from")}</label>
                        <input id="cq-from" type="date" className={field} value={draft.from} onChange={ev => setDraft({ ...draft, from: ev.target.value })} />
                    </div>
                    <div>
                        <label className={label} htmlFor="cq-to">{tLedger("to")}</label>
                        <input id="cq-to" type="date" className={field} value={draft.to} onChange={ev => setDraft({ ...draft, to: ev.target.value })} />
                    </div>
                    {/* Plan A4: the day the cheque was banked, beside the date written on it. */}
                    <div>
                        <label className={label} htmlFor="cq-deposited-from">{t("depositedFrom")}</label>
                        <input
                            id="cq-deposited-from"
                            data-testid="cheque-deposited-from"
                            type="date"
                            className={field}
                            value={draft.depositedFrom}
                            onChange={ev => setDraft({ ...draft, depositedFrom: ev.target.value })}
                        />
                    </div>
                    <div>
                        <label className={label} htmlFor="cq-deposited-to">{t("depositedTo")}</label>
                        <input
                            id="cq-deposited-to"
                            data-testid="cheque-deposited-to"
                            type="date"
                            className={field}
                            value={draft.depositedTo}
                            onChange={ev => setDraft({ ...draft, depositedTo: ev.target.value })}
                        />
                    </div>
                    {/* Plan A4: one contract — searched by unit, tenant, property or Ejari. */}
                    <div className="min-w-[14rem]">
                        <label className={label} htmlFor="cq-contract">{t("contractFilter")}</label>
                        <LeasePicker
                            id="cq-contract"
                            testId="cheque-contract-filter"
                            value={draft.contractId}
                            placeholder={t("allContracts")}
                            onChange={id => setDraft({ ...draft, contractId: id })}
                        />
                    </div>
                    <button
                        type="button"
                        data-testid="cheque-filter-apply"
                        onClick={apply}
                        disabled={loading}
                        className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold cursor-pointer disabled:opacity-50"
                    >
                        <Filter size={13} />
                        {tLedger("apply")}
                    </button>
                </div>
            </div>

            {loading ? (
                <div className="space-y-3 animate-pulse">
                    {[1, 2, 3, 4, 5].map(i => (
                        <div key={i} className="bg-input rounded-xl h-14" />
                    ))}
                </div>
            ) : rows.length === 0 ? (
                <div className="text-center py-24 bg-background border border-dashed border-border rounded-xl flex flex-col items-center">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted shadow-sm mb-6">
                        <Receipt size={28} />
                    </div>
                    <h3 className="text-sm font-bold text-foreground mb-1">{t("noResults")}</h3>
                </div>
            ) : (
                <div className="bg-surface border border-border rounded-xl shadow-sm p-2">
                    {batchMode && (
                        <div className="flex flex-wrap items-center justify-end gap-4 px-3 py-2 border-b border-border">
                            <span className="text-xs text-muted" data-testid="clear-batch-selected-total">
                                {t("selectedTotal")}: <strong className="text-foreground">{fmtAmount(selectedTotal)}</strong> ({selectedIds.length})
                            </span>
                            <button
                                type="button"
                                data-testid="clear-batch-open"
                                disabled={selectedIds.length === 0}
                                onClick={() => setClearBatchOpen(true)}
                                className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold cursor-pointer disabled:opacity-50"
                            >
                                {t("clearBatch")} ({selectedIds.length})
                            </button>
                            <button
                                type="button"
                                data-testid="withdraw-batch-open"
                                disabled={selectedIds.length === 0 || rows.some(c => selected.has(c.id) && c.mode !== "PDC")}
                                onClick={() => setWithdrawBatchOpen(true)}
                                className="flex items-center gap-1.5 px-4 py-2 rounded-lg border border-border text-foreground text-xs font-bold cursor-pointer disabled:opacity-50"
                            >
                                {t("withdrawBatch")} ({selectedIds.length})
                            </button>
                        </div>
                    )}
                    <div className="overflow-x-auto">
                        <table className="w-full">
                            <thead className="border-b border-border">
                                <tr>
                                    {batchMode && (
                                        <th className={th}>
                                            <input
                                                type="checkbox"
                                                aria-label={t("selectAll")}
                                                data-testid="clear-batch-select-all"
                                                checked={allOnPageSelected}
                                                onChange={toggleAllOnPage}
                                            />
                                        </th>
                                    )}
                                    <th className={th}>{tl("chequeNo")}</th>
                                    <th className={th}>{tl("chequeDate")}</th>
                                    <th className={th}>{t("tenant")}</th>
                                    <th className={th}>{tl("unit")}</th>
                                    <th className={th}>{tLedger("propertyFilter")}</th>
                                    <th className={`${th} text-end`}>{tl("amount")}</th>
                                    <th className={th}>{tl("chequeMode")}</th>
                                    <th className={th}>{tLedger("status")}</th>
                                    <th className={th}>{t("bank")}</th>
                                    <th className={th}>{t("summary.due")}</th>
                                    <th className={th}>{tl("actions")}</th>
                                </tr>
                            </thead>
                            <tbody className="divide-y divide-border">
                                {rows.map(c => {
                                    const actions = registerActionsFor(c.status, c.mode, canCancel, undefined, c.ledgerSettled, c.settledBeforeAcquisition);
                                    return (
                                        <tr key={c.id} data-testid={`cheque-row-${c.id}`} className="hover:bg-input/60 transition-colors">
                                            {batchMode && (
                                                <td className={td}>
                                                    <input
                                                        type="checkbox"
                                                        aria-label={chequeLabel(c)}
                                                        data-testid={`clear-batch-select-${c.id}`}
                                                        checked={selected.has(c.id)}
                                                        disabled={c.status !== "DEPOSITED"}
                                                        onChange={() => toggleOne(c)}
                                                    />
                                                </td>
                                            )}
                                            {/*
                                              * See `chequeLabel` (shared with ChequeActionDialog's title, #43):
                                              * a numberless PDC row is a cheque still awaiting its number, so
                                              * `#seqNo` is a fair placeholder; a CASH/TRANSFER/ONLINE row has no
                                              * cheque number by nature, so show a dash — the Mode and narration
                                              * columns already say what the row is.
                                              */}
                                            <td className={`${td} font-semibold`}>
                                                {chequeLabel(c)}
                                                {/* Changeset 210: the MICR line's routing and account numbers. */}
                                                {c.mode === "PDC" && (c.routingNumber || c.draweeAccountNo) && (
                                                    <bdi
                                                        dir="ltr"
                                                        data-testid={`cheque-micr-${c.id}`}
                                                        title={`${tl("routingNo")} · ${tl("accountNo")}`}
                                                        className="block text-[10px] font-normal font-mono text-muted"
                                                    >
                                                        {c.routingNumber || "—"} · {c.draweeAccountNo || "—"}
                                                    </bdi>
                                                )}
                                            </td>
                                            <td className={`${td} tabular-nums`}>{fmtIsoDate(c.chequeDate ?? c.postingDate, locale)}</td>
                                            <td className={td}>{c.renterName || "—"}</td>
                                            <td className={td}>{c.unitIdentifier || "—"}</td>
                                            <td className={`${td} text-muted`}>{c.propertyName || "—"}</td>
                                            {/* PR #397 R1-P3-c: a partly settled returned cheque reads "X of Y", as on the Returned queue. */}
                                            <td className={`${td} text-end tabular-nums font-semibold`} data-testid={`cheque-row-amount-${c.id}`}>
                                                {c.status === "BOUNCED" && c.openAmount != null && c.amount != null && c.openAmount !== c.amount ? (
                                                    <>
                                                        <bdi dir="ltr">{fmtAmount(c.openAmount)}</bdi>
                                                        <div className="text-[10px] font-normal text-muted" data-testid={`cheque-row-face-${c.id}`}>
                                                            {t("owedOfFace", { face: fmtAmount(c.amount) })}
                                                        </div>
                                                    </>
                                                ) : fmtAmount(c.amount)}
                                            </td>
                                            <td className={td}>{tl(`mode.${c.mode}`)}</td>
                                            <td className={td}>
                                                <ChequeStatusBadge status={c.status} testId={`cheque-status-${c.id}`} />
                                                {c.receiptNumber && (
                                                    <span className="block text-[10px] text-muted tabular-nums" data-testid={`cheque-receipt-${c.id}`}>
                                                        {t("receiptNumber", { number: c.receiptNumber })}
                                                    </span>
                                                )}
                                                {c.ledgerSettled && (
                                                    <span className="block text-[10px] text-muted" data-testid={`cheque-ledger-settled-${c.id}`}>
                                                        {t("ledgerSettled")}
                                                    </span>
                                                )}
                                                {c.settledBeforeAcquisition && (
                                                    <span className="block text-[10px] text-muted" data-testid={`cheque-settled-before-acquisition-${c.id}`}>
                                                        {t("settledBeforeAcquisition")}
                                                    </span>
                                                )}
                                                {c.micrMissing && (
                                                    <span className="block text-[10px] text-warning" data-testid={`cheque-micr-missing-${c.id}`}>
                                                        {t("micrMissing")}
                                                    </span>
                                                )}
                                                {c.status === "REGISTERED" && c.withdrawnAt && (
                                                    <span
                                                        className="block text-[10px] text-muted"
                                                        data-testid={`cheque-withdrawn-${c.id}`}
                                                        title={c.withdrawalReason ?? undefined}
                                                    >
                                                        {c.withdrawnByName
                                                            ? t("withdrawnNoteBy", { date: fmtIsoDate(c.withdrawnAt, locale), name: c.withdrawnByName })
                                                            : t("withdrawnNote", { date: fmtIsoDate(c.withdrawnAt, locale) })}
                                                    </span>
                                                )}
                                            </td>
                                            <td className={td} data-testid={`cheque-bank-${c.id}`}>
                                                {c.status !== "CLEARED" ? "—" : (() => {
                                                    const e = evidence.get(c.id);
                                                    if (!e) return <span className="text-muted">—</span>;
                                                    return e.state === "CONFIRMED" ? (
                                                        <span className="text-success">{t("bank_CONFIRMED", { date: fmtIsoDate(e.statementDate ?? "", locale) })}</span>
                                                    ) : e.state === "NOT_ON_STATEMENT" ? (
                                                        <span className="text-warning">{t("bank_NOT_ON_STATEMENT")}</span>
                                                    ) : e.state === "CASH" ? <span title={t("bank_CASH")}>—</span> : t(`bank_${e.state}`);
                                                })()}
                                            </td>
                                            <td className={td}>
                                                {c.due && isAwaitingClearing(c) ? (
                                                    // Tutorial 35: banked, waiting on the bank — not overdue.
                                                    <span className="text-muted" data-testid={`cheque-awaiting-${c.id}`}>
                                                        {daysSince(c.depositedAt) === null
                                                            ? t("awaitingClearing")
                                                            : t("depositedDaysAgo", { n: daysSince(c.depositedAt) ?? 0 })}
                                                        {isStaleDeposit(daysSince(c.depositedAt)) && (
                                                            <span className="block text-warning font-semibold" data-testid={`cheque-stale-deposit-${c.id}`}>
                                                                {t("depositNotCleared")}
                                                            </span>
                                                        )}
                                                    </span>
                                                ) : c.overdue ? (
                                                    <span className="text-error font-semibold">{t("daysOverdue", { n: c.daysOverdue })}</span>
                                                ) : c.due ? (
                                                    <span className="text-warning font-semibold">{t("due")}</span>
                                                ) : (
                                                    "—"
                                                )}
                                            </td>
                                            <td className={td}>
                                                <div className="flex items-center gap-1.5 flex-wrap">
                                                    {actions.map(a => (
                                                        <button
                                                            key={a}
                                                            type="button"
                                                            data-testid={`cheque-row-action-${a}-${c.id}`}
                                                            // PR #397 R1-P3-1: Replace waits while a write-off of the row awaits approval.
                                                            // Owner 1 Dec 2026: a cheque may be banked before its date.
                                                            disabled={a === "replace" && !!c.writeOffPending}
                                                            title={a === "replace" && c.writeOffPending ? t("writeOffPending") : undefined}
                                                            onClick={() => openAction(c, a)}
                                                            className="px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                                                        >
                                                            {t(a)}
                                                        </button>
                                                    ))}
                                                    {c.writeOffPending && actions.includes("replace") && (
                                                        <span className="text-[10px] text-warning" data-testid={`cheque-write-off-pending-${c.id}`}>
                                                            {t("writeOffPending")}
                                                        </span>
                                                    )}
                                                    {c.mode === "PDC" && actions.includes("details") && (
                                                        <button
                                                            type="button"
                                                            data-testid={`cheque-row-action-scan-${c.id}`}
                                                            onClick={() => setScanTarget(c)}
                                                            className="px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border transition-colors cursor-pointer"
                                                        >
                                                            {/* Tutorial 15: a row with a scan offered "Attach scan" again and users re-scanned. */}
                                                            {c.imageUrl ? t("replaceScan") : t("attachScan")}
                                                        </button>
                                                    )}
                                                    {c.imageUrl && (
                                                        <ChequeScanLink chequeId={c.id} testId={`cheque-row-scan-link-${c.id}`} />
                                                    )}
                                                </div>
                                            </td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>

                    {page && (
                        <div className="px-3">
                            <Pagination
                                currentPage={page.number + 1}
                                totalItems={page.totalElements}
                                itemsPerPage={page.size || size}
                                onPageChange={p => setPageIndex(p - 1)}
                                onItemsPerPageChange={n => {
                                    setSize(n);
                                    setPageIndex(0);
                                }}
                            />
                        </div>
                    )}
                </div>
            )}

            <ScanChequesLauncher
                open={scanTarget !== null}
                leaseId={scanTarget?.leaseId ?? null}
                chequeId={scanTarget?.id ?? null}
                onClose={() => setScanTarget(null)}
                onDone={() => { setScanTarget(null); refresh(); }}
            />

            <ChequeActionDialog
                action={dialogAction?.action ?? null}
                cheque={dialogAction?.cheque ?? null}
                propertyId={dialogAction?.cheque.propertyId}
                onClose={() => setDialogAction(null)}
                onDone={() => {
                    setDialogAction(null);
                    refresh();
                }}
            />

            <BounceFlow
                cheque={bounceTarget}
                canProposeFee={hasPermission(userRole, "canProposePenalties")}
                onClose={() => setBounceTarget(null)}
                onChanged={refresh}
            />

            <ReplaceChequeDialog
                cheque={replaceTarget}
                propertyId={replaceTarget?.propertyId}
                onClose={() => setReplaceTarget(null)}
                onDone={() => {
                    setReplaceTarget(null);
                    refresh();
                }}
            />

            <ClearBatchDialog
                open={clearBatchOpen}
                chequeIds={selectedIds}
                total={selectedTotal}
                onClose={() => setClearBatchOpen(false)}
                onDone={() => {
                    setClearBatchOpen(false);
                    setSelected(new Map());
                    refresh();
                }}
            />

            <WithdrawBatchDialog
                open={withdrawBatchOpen}
                chequeIds={selectedIds}
                total={selectedTotal}
                onClose={() => setWithdrawBatchOpen(false)}
                onDone={() => {
                    setWithdrawBatchOpen(false);
                    setSelected(new Map());
                    refresh();
                }}
            />

            <ReceiveCashDialog
                open={cashReceiptOpen}
                initialLeaseId={searchParams.get("leaseId")}
                onClose={() => setCashReceiptOpen(false)}
                onDone={() => {
                    setCashReceiptOpen(false);
                    refresh();
                }}
            />
        </div>
    );
}
