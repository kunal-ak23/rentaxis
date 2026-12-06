"use client";

import { Suspense, useCallback, useEffect, useState } from "react";
import { useSearchParams } from "next/navigation";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { BookOpen, Loader2, ShieldCheck } from "lucide-react";
import LedgerFilters, { defaultLedgerRange, MAX_LEDGER_ACCOUNTS } from "@/components/finance/LedgerFilters";
import LedgerTable, { LEDGER_HIDEABLE } from "@/components/finance/LedgerTable";
import { ColumnPicker, useHiddenColumns } from "@/components/reports/ColumnPicker";
import { ExportMenu, type ExportOption } from "@/components/reports/ExportMenu";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { ApiError } from "@/lib/api/facilities";
import { ledgerApi, type AccountLedger, type LedgerQuery } from "@/lib/api/ledger";
import type { GridColumn } from "@/lib/api/reports";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { Link } from "@/i18n/routing";
import { idParam, stripInvalidIdParams } from "@/lib/urlIds";
import { GL_COLUMNS_KEY, propertiesFromUrl } from "@/lib/finance/generalLedgerUrl";

/**
 * `useSearchParams` opts the tree into client rendering, which `next build`
 * rejects unless it sits under a Suspense boundary — the same split the listings
 * page uses.
 */
export default function GeneralLedgerPage() {
    return (
        <Suspense fallback={<div className="flex items-center justify-center h-64"><Loader2 size={24} className="animate-spin text-muted" /></div>}>
            <GeneralLedger />
        </Suspense>
    );
}

function GeneralLedger() {
    const t = useTranslations("Ledger");
    const locale = useLocale();
    const tCommon = useTranslations("Common");
    const params = useSearchParams();
    // Break round 1: a malformed ?propertyId= is no filter (below) and leaves
    // the URL, like the other lists.
    const paramsKey = params.toString();
    useEffect(() => {
        stripInvalidIdParams(["propertyId", "unitId", "leaseId"]);
    }, [paramsKey]);
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const allowed = hasPermission(userRole, "canAccessFinance");

    // A vendor ledger is one account rather than a filtered general ledger, so
    // the vendor id stays out of the query and picks a different endpoint.
    const vendorId = params.get("vendorId");
    const accountId = params.get("accountId");

    // A drill-down from the property P&L (finance-ops spec §1) arrives with the
    // cell's leaves, property and period, and asks for the P&L's own property
    // rule — coalesce(line property, account property) — so the ledger lists
    // every line the cell summed.
    const accountIdsParam = params.get("accountIds");
    const effectiveProperty = params.get("effectiveProperty") === "true";
    // The 20-account cap holds for a typed or bookmarked URL too (PR #365 R1).
    // A P&L drill-down (effectiveProperty) is exempt: it names exactly the
    // leaves its cell summed, and dropping any would make the ledger disagree
    // with the figure the user clicked.
    const urlIds = accountIdsParam ? [...new Set(accountIdsParam.split(",").filter(Boolean))] : [];
    const capped = !effectiveProperty && urlIds.length > MAX_LEDGER_ACCOUNTS;
    const range = defaultLedgerRange();
    const urlProperties = propertiesFromUrl(params);
    const initial: LedgerQuery = {
        ...range,
        from: params.get("from") || range.from,
        to: params.get("to") || range.to,
        propertyIds: urlProperties.length ? urlProperties : undefined,
        hideReversed: params.get("hideReversed") === "1" || undefined,
        unitId: idParam(params.get("unitId")) || undefined,
        // Demo feedback 2026-09-29: the contract grid's Ledger link narrows to that contract.
        leaseId: idParam(params.get("leaseId")) || undefined,
        effectiveProperty: effectiveProperty || undefined,
        accountIds: urlIds.length ? (capped ? urlIds.slice(0, MAX_LEDGER_ACCOUNTS) : urlIds)
            : accountId ? [accountId] : undefined,
    };
    // `draft` is what the filter bar edits; `applied` is what the report shows.
    // Splitting them is what makes Apply mean anything — editing a date must not
    // re-query on every keystroke.
    const [draft, setDraft] = useState<LedgerQuery>(initial);
    const [applied, setApplied] = useState<LedgerQuery>(initial);
    const [ledgers, setLedgers] = useState<AccountLedger[]>([]);
    const [loading, setLoading] = useState(false);
    const [loadError, setLoadError] = useState<string | null>(null);

    const [hidden, setHidden] = useHiddenColumns(GL_COLUMNS_KEY, LEDGER_HIDEABLE);

    // Loads on demand (client feedback 2026-09-25): at 1000s of buildings an
    // "every account" ledger is years of rows, so nothing is fetched until an
    // account is picked (or a vendor / drill-down link names them).
    const picked = !!vendorId || (applied.accountIds?.length ?? 0) > 0;

    const load = useCallback(
        async (q: LedgerQuery) => {
            if (!vendorId && !(q.accountIds?.length)) {
                setLedgers([]);
                return;
            }
            setLoading(true);
            setLoadError(null);
            try {
                const data = vendorId
                    ? [await ledgerApi.ledger.vendor(vendorId, { from: q.from, to: q.to })]
                    : await ledgerApi.ledger.general(q);
                setLedgers(data);
            } catch (err) {
                setLedgers([]);
                setLoadError(err instanceof ApiError ? err.message : tCommon("loadFailed"));
            } finally {
                setLoading(false);
            }
        },
        [vendorId, tCommon],
    );

    useEffect(() => {
        if (!allowed) return;
        load(applied);
    }, [allowed, applied, load]);

    /** Apply the bar and keep the picks and period in the URL, so the view can be bookmarked. */
    const apply = () => {
        setApplied(draft);
        if (typeof window === "undefined") return;
        const q = new URLSearchParams(window.location.search);
        q.delete("accountId");
        const set = (k: string, v: string | undefined) => (v ? q.set(k, v) : q.delete(k));
        set("accountIds", draft.accountIds?.length ? draft.accountIds.join(",") : undefined);
        set("from", draft.from);
        set("to", draft.to);
        q.delete("propertyId");
        set("propertyIds", draft.propertyIds?.length ? draft.propertyIds.join(",") : undefined);
        set("unitId", draft.unitId);
        set("leaseId", draft.leaseId);
        set("hideReversed", draft.hideReversed ? "1" : undefined);
        const qs = q.toString();
        window.history.replaceState(window.history.state, "", window.location.pathname + (qs ? `?${qs}` : ""));
    };

    // The files come from the server for the applied query, so they follow the filters on screen and leave out the
    // columns hidden here. A vendor ledger is its payable account's ledger, so its file names that account.
    const fileQuery: LedgerQuery = vendorId
        ? { from: applied.from, to: applied.to, accountIds: ledgers.map(l => l.accountId) }
        : applied;
    const fileUrl = (format: "xlsx" | "pdf" | "csv", lang: string) => ledgerApi.ledger.fileUrl(format, fileQuery, lang, hidden);
    const base = `general-ledger-${applied.from ?? ""}-${applied.to ?? ""}`;
    const exportOptions: ExportOption[] = [
        { id: "xlsx", url: fileUrl("xlsx", locale), fallbackName: `${base}.xlsx` },
        { id: "pdfEn", url: fileUrl("pdf", "en"), fallbackName: `${base}.pdf` },
        { id: "pdfAr", url: fileUrl("pdf", "ar"), fallbackName: `${base}.pdf` },
        { id: "csv", url: fileUrl("csv", locale), fallbackName: `${base}.csv` },
    ];
    // "Export all accounts": every account over the applied range and properties, with no row cap. It reads
    // only range and properties, so with a unit, contract or hide-reversed filter on it would not match the screen.
    const dumpFiltered = !!(applied.unitId || applied.leaseId || applied.hideReversed);
    const dumpBase = `general-ledger-all-${applied.from ?? ""}-${applied.to ?? ""}`;
    const dumpQuery = { from: applied.from, to: applied.to, propertyIds: applied.propertyIds };
    const dumpOptions: ExportOption[] = [
        { id: "xlsx", url: ledgerApi.ledger.dumpUrl("xlsx", dumpQuery, locale), fallbackName: `${dumpBase}.xlsx` },
        { id: "csv", url: ledgerApi.ledger.dumpUrl("csv", dumpQuery, locale), fallbackName: `${dumpBase}.csv` },
    ];
    // Accounts the server reached after its row ceiling: named in a banner, never shown as empty ledgers.
    const notLoaded = ledgers.filter(l => l.notLoaded);
    const loaded = notLoaded.length ? ledgers.filter(l => !l.notLoaded) : ledgers;
    const pickerColumns: GridColumn[] = LEDGER_HIDEABLE.map(key => ({ key, label: t(key), kind: "TEXT", hidden: false, link: null }));

    if (userRole && !allowed) {
        return (
            <div className="max-w-4xl">
                <div className="bg-surface rounded-xl p-12 shadow-sm border border-border text-center">
                    <ShieldCheck size={48} className="mx-auto text-muted mb-4" />
                    <h2 className="text-lg font-bold text-foreground mb-2">{t("accessDeniedTitle")}</h2>
                    <p className="text-sm text-muted">{t("accessDeniedLedger")}</p>
                </div>
            </div>
        );
    }

    return (
        <div>
            <div className="flex items-start justify-between gap-4 mb-8">
                <div>
                    <h1 className="text-xl font-bold text-foreground tracking-tight mb-1 flex items-center gap-2">
                        <BookOpen size={20} className="text-primary" />
                        {vendorId ? t("vendorLedger") : t("generalLedger")}
                    </h1>
                    <p className="text-xs text-muted font-medium">
                        {t("generalLedgerDesc")}
                        {picked && applied.from && applied.to && (
                            <span className="ms-2 tabular-nums" data-testid="ledger-period">{t("periodLabel", { from: applied.from, to: applied.to })}</span>
                        )}
                    </p>
                    {applied.leaseId && (
                        <p className="text-xs text-info mt-1 flex items-center gap-2" data-testid="ledger-contract-filter">
                            {t("contractFilterOn")}
                            <button
                                type="button"
                                data-testid="ledger-contract-filter-clear"
                                className="text-primary font-semibold hover:underline cursor-pointer"
                                onClick={() => {
                                    const next = { ...draft, leaseId: undefined };
                                    setDraft(next);
                                    setApplied(next);
                                    const q = new URLSearchParams(window.location.search);
                                    q.delete("leaseId");
                                    const qs = q.toString();
                                    window.history.replaceState(window.history.state, "", window.location.pathname + (qs ? `?${qs}` : ""));
                                }}
                            >
                                {t("showAllContracts")}
                            </button>
                        </p>
                    )}
                </div>
                <div className="flex items-center gap-2">
                    <ColumnPicker columns={pickerColumns} hideable={LEDGER_HIDEABLE} hidden={hidden} onChange={setHidden} />
                    <ExportMenu options={exportOptions} disabled={ledgers.length === 0 || loading} />
                    {!vendorId && (
                        <ExportMenu options={dumpOptions} label={t("exportAll")} testId="ledger-export-all"
                            disabled={!applied.from || !applied.to || loading || dumpFiltered}
                            disabledReason={dumpFiltered ? t("exportAllFiltered") : undefined} />
                    )}
                </div>
            </div>

            {loadError && <LoadErrorBanner message={loadError} onRetry={() => load(applied)} />}
            {notLoaded.length > 0 && (
                <p role="status" data-testid="ledger-accounts-not-loaded" className="mb-4 text-xs text-warning">
                    {t("accountsNotLoaded", { count: notLoaded.length, names: notLoaded.map(l => `${l.accountCode} ${l.accountName}`).join(", ") })}
                </p>
            )}
            {capped && (
                <p role="status" data-testid="ledger-url-capped" className="mb-4 text-xs text-warning">
                    {t("urlAccountsCapped", { count: urlIds.length, max: MAX_LEDGER_ACCOUNTS })}
                </p>
            )}

            <LedgerFilters
                value={draft}
                onChange={setDraft}
                onApply={apply}
                busy={loading}
                showAccounts={!vendorId}
                showProperty={!vendorId}
                showUnit={!vendorId}
                showHideReversed={!vendorId}
                multiProperty
                maxAccounts={MAX_LEDGER_ACCOUNTS}
            />

            {!picked ? (
                <div data-testid="ledger-pick-prompt" className="text-center py-20 bg-background border border-dashed border-border rounded-xl flex flex-col items-center gap-2">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted shadow-sm mb-4">
                        <BookOpen size={28} />
                    </div>
                    <h3 className="text-sm font-bold text-foreground">{t("pickAccountsPrompt", { max: MAX_LEDGER_ACCOUNTS })}</h3>
                    <p className="text-xs text-muted max-w-md">{t("pickAccountsHint")}</p>
                    <Link href="/dashboard/finance/trial-balance" className="text-xs font-semibold text-primary hover:underline">{t("openTrialBalance")}</Link>
                </div>
            ) : loading ? (
                <div className="space-y-3 animate-pulse">
                    {[1, 2, 3, 4].map(i => (
                        <div key={i} className="bg-input rounded-xl h-16" />
                    ))}
                </div>
            ) : ledgers.length === 0 ? (
                <div className="text-center py-24 bg-background border border-dashed border-border rounded-xl flex flex-col items-center">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted shadow-sm mb-6">
                        <BookOpen size={28} />
                    </div>
                    <h3 className="text-sm font-bold text-foreground mb-1">{t("noRows")}</h3>
                </div>
            ) : (
                <LedgerTable ledgers={loaded} broughtForward hidden={hidden} />
            )}
        </div>
    );
}
