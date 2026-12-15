"use client";

import { Suspense, useEffect, useState, type ReactNode } from "react";
import { useSearchParams } from "next/navigation";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { Filter, Loader2, Search } from "lucide-react";
import { ColumnPicker, useHiddenColumns } from "@/components/reports/ColumnPicker";
import { ExportMenu, type ExportOption } from "@/components/reports/ExportMenu";
import { GroupedReportTable } from "@/components/reports/GroupedReportTable";
import { ReportShell, type ReportState } from "@/components/reports/ReportShell";
import { useReportQuery } from "@/components/reports/useReportQuery";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { optionText, reportOptionsOf } from "@/components/finance/reportOptions";
import { ApiError } from "@/lib/api/facilities";
import {
    summaryReportsApi, type AgeingBasis, type AgeingBuckets, type AgeingView, type LeaseState, type ReportGrid,
    type SummaryQuery, type SummaryReportKey,
} from "@/lib/api/reports";
import { businessTodayIso } from "@/lib/businessDate";
import { hasPermission, type Permission, type UserRole } from "@/lib/rbac";
import { fmtReportDate } from "@/lib/reports/format";
import { addMonths, monthLabel, monthOf } from "@/lib/dashboard/portfolio";

/** Group and row numbers print with Latin digits in both languages, like the amounts. */
const COUNT = new Intl.NumberFormat("en-US");

const field = "bg-surface text-foreground border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type TitleKey = "tenantOutstanding" | "arAgeing" | "unitReceivables" | "chequeBounces" | "advancesPaid" | "revenueRecognition"
    | "leaseDump" | "supplierLedger" | "rentRoll" | "nonRenewal";
type DescKey = "descTenantOutstanding" | "descArAgeing" | "descUnitReceivables" | "descChequeBounces" | "descAdvancesPaid"
    | "descRevenueRecognition" | "descLeaseDump" | "descSupplierLedger" | "descRentRoll" | "descNonRenewal";
type CountKey = "sumRows" | "sumTenants" | "sumBuildings" | "sumVendors" | "sumContracts" | "sumUnits";

interface ReportConfig {
    title: TitleKey;
    desc: DescKey;
    permission: Permission;
    /**
     * `asOf`: a balance on a day; `period`: a from–to range; `none`: every date (Lease Dump);
     * `months`: a from–to range of months, `YYYY-MM` (Non-renewal; default this month and the five after it).
     */
    dates: "asOf" | "period" | "none" | "months";
    /** With `dates: "none"`: an as-of day the user may add, blank by default (Lease Dump: contracts made till then). */
    optionalAsOf?: boolean;
    /** The label of a period's first day (a key in `Reports`). */
    fromLabel?: "returnedFrom" | "periodFrom";
    property: boolean;
    onlyWithBalance: boolean;
    /** The AR Ageing's basis, bucket and row pickers. */
    ageing?: boolean;
    /** A free-text contract search (contract number, tenant, unit). */
    search?: boolean;
    /** A year picker and a one-click "calendar year" (1 Jan – 31 Dec of the picked year) beside the period. */
    yearPreset?: boolean;
    /** A "group by building" switch: a band, Sub Total and tie-outs per building (`groupBy=building`). */
    groupByBuilding?: boolean;
    /** A contract status pick (Lease Dump). */
    status?: boolean;
    /** A pick of where each contract stood on the as-of day: active, expired, renewed, terminated (Lease Dump). */
    leaseState?: boolean;
    /** A tower pick under the building pick (Rent Roll). */
    tower?: boolean;
    /** A "vacant units too" switch (Rent Roll). */
    includeVacant?: boolean;
    /** A supplier pick, required: the report waits for one (Supplier Ledger). */
    vendor?: boolean;
    /** The file formats the report exports (default: Excel, both PDFs and CSV). */
    formats?: readonly ExportOption["id"][];
    /** The columns a viewer may hide (mirrors the sheet's `hideable` in ReceivablesReportService). */
    hideable: readonly string[];
    /** What the page counter counts: rows of a flat report, or its groups. */
    count: CountKey;
}

/** Each summary report's screen (backend: ReceivablesReportController). */
export const SUMMARY_REPORTS: Record<SummaryReportKey, ReportConfig> = {
    "tenant-outstanding": { title: "tenantOutstanding", desc: "descTenantOutstanding", permission: "canAccessFinance", dates: "asOf",
        property: true, onlyWithBalance: true, hideable: ["contracts", "units", "overdue", "oldestOverdue"], count: "sumRows" },
    "ar-ageing": { title: "arAgeing", desc: "descArAgeing", permission: "canAccessFinance", dates: "asOf",
        property: true, onlyWithBalance: false, ageing: true, hideable: ["unit", "netDue", "pastDue"], count: "sumTenants" },
    "unit-receivables": { title: "unitReceivables", desc: "descUnitReceivables", permission: "canAccessFinance", dates: "asOf",
        property: true, onlyWithBalance: false, hideable: ["contract"], count: "sumBuildings" },
    "cheque-bounces": { title: "chequeBounces", desc: "descChequeBounces", permission: "canAccessFinance", dates: "period",
        fromLabel: "returnedFrom", property: true, onlyWithBalance: false, hideable: ["bank", "chequeDate", "reason", "replacement"], count: "sumRows" },
    "advances-paid": { title: "advancesPaid", desc: "descAdvancesPaid", permission: "canManagePayables", dates: "asOf",
        property: false, onlyWithBalance: false, hideable: ["method", "reference"], count: "sumVendors" },
    // General Ledger (backend: RevenueRecognitionReportController); its hideable mirrors RevenueRecognitionReportService.HIDEABLE.
    "revenue-recognition": { title: "revenueRecognition", desc: "descRevenueRecognition", permission: "canAccessFinance",
        dates: "period", fromLabel: "periodFrom", property: true, onlyWithBalance: false, search: true,
        yearPreset: true, groupByBuilding: true,
        hideable: ["leaseType", "unitType", "building", "contractRent", "recognisedBefore", "otherIncome", "status"], count: "sumRows" },
    // Mirrors LeaseDumpReportService.HIDEABLE. Finance roles see every building; a property manager their own (server-side).
    "lease-dump": { title: "leaseDump", desc: "descLeaseDump", permission: "canViewLeases", dates: "none",
        optionalAsOf: true, property: true, onlyWithBalance: false, status: true, leaseState: true,
        formats: ["xlsx", "csv"], count: "sumContracts",
        hideable: ["externalRef", "unitType", "tenantPhone", "tenantEmail", "agreementDate", "contractDate", "termDays",
            "noticeDate", "terminatedOn", "rent", "discounts", "otherCharges", "vat", "deposit", "paymentMethod",
            "instalments", "graceDays", "freeFrom", "freeTo", "ejari", "parking", "createdBy", "createdAt", "postedBy",
            "postedAt"] },
    // Mirrors RentRollReportService.HIDEABLE; the lease readers, a property manager narrowed to their buildings.
    "rent-roll": { title: "rentRoll", desc: "descRentRoll", permission: "canViewLeases", dates: "asOf",
        property: true, tower: true, includeVacant: true, onlyWithBalance: false, count: "sumUnits",
        hideable: ["tower", "unitType", "contractNo", "contractAmount", "depositHeld", "tenantSince"] },
    // Mirrors NonRenewalReportService.HIDEABLE; the Rent Roll's lease readers, a property manager narrowed to their buildings.
    "non-renewal": { title: "nonRenewal", desc: "descNonRenewal", permission: "canViewLeases", dates: "months",
        property: true, tower: true, onlyWithBalance: false, count: "sumBuildings", hideable: ["tower", "reason"] },
    // Accounts Payable (backend: SupplierLedgerReportService); hideable mirrors its HIDEABLE.
    "supplier-ledger": { title: "supplierLedger", desc: "descSupplierLedger", permission: "canManagePayables",
        dates: "period", fromLabel: "periodFrom", property: false, onlyWithBalance: false, vendor: true,
        hideable: ["reference", "description"], count: "sumRows" },
};

/** The contract statuses the Lease Dump can be narrowed to (`LeaseStatus`), in lifecycle order. */
export const LEASE_STATUSES = ["DRAFT", "PENDING_SIGNATURE", "ACTIVE", "NOTICE_GIVEN", "ON_HOLD", "EXPIRED",
    "TERMINATED", "RENEWED", "CLOSED"] as const;

/** Where a contract stood on the as-of day (`LeaseDumpReportService.State`). */
export const LEASE_STATES: readonly LeaseState[] = ["ACTIVE", "EXPIRED", "RENEWED", "TERMINATED"];

/** The first day of the month `iso` falls in. */
function monthStart(iso: string): string {
    return `${iso.slice(0, 8)}01`;
}

/** The AR Ageing's pickers' defaults: the backend's, the client's year-end ageing (10 Dec 2026). */
export const AGEING_DEFAULTS = { basis: "INVOICE", buckets: "MONTHLY", view: "TENANT" } as const;

const BASES: readonly AgeingBasis[] = ["INVOICE", "DUE"];
const BUCKET_SETS: readonly AgeingBuckets[] = ["MONTHLY", "STANDARD", "NINETY"];
const VIEWS: readonly AgeingView[] = ["TENANT", "CONTRACT"];

/** `v` when it is one of `allowed`, else nothing (the backend default applies). */
function pick<T extends string>(v: string | null, allowed: readonly T[]): T | undefined {
    return v !== null && (allowed as readonly string[]).includes(v) ? (v as T) : undefined;
}

/** The calendar years the picker offers: five back from next year, newest first. */
export function pickerYears(today = businessTodayIso()): number[] {
    const next = Number(today.slice(0, 4)) + 1;
    return Array.from({ length: 7 }, (_, i) => next - i);
}

/** 1 Jan – 31 Dec of `year`. */
export function calendarYear(year: number): { from: string; to: string } {
    return { from: `${year}-01-01`, to: `${year}-12-31` };
}

/** The filter the URL names, with the report's defaults (today; this month) for what it leaves out. */
export function readSummaryQuery(sp: URLSearchParams, cfg: Pick<ReportConfig, "dates" | "ageing" | "optionalAsOf">,
    today = businessTodayIso()): SummaryQuery {
    const q: SummaryQuery = {};
    if (cfg.dates === "asOf") {
        q.asOf = sp.get("asOf") || today;
    } else if (cfg.dates === "none" && cfg.optionalAsOf) {
        const asOf = sp.get("asOf");
        if (asOf) q.asOf = asOf;
    } else if (cfg.dates === "period") {
        q.from = sp.get("from") || monthStart(today);
        q.to = sp.get("to") || today;
    } else if (cfg.dates === "months") {
        const ym = /^\d{4}-\d{2}$/;
        const from = sp.get("from");
        const to = sp.get("to");
        q.from = from && ym.test(from) ? from : monthOf(today);
        q.to = to && ym.test(to) ? to : addMonths(q.from, 5);
    }
    const propertyId = sp.get("propertyId");
    if (propertyId) q.propertyId = propertyId;
    if (sp.get("onlyWithBalance") === "true") q.onlyWithBalance = true;
    if (cfg.ageing) {
        const basis = pick(sp.get("basis"), BASES);
        const buckets = pick(sp.get("buckets"), BUCKET_SETS);
        const view = pick(sp.get("view"), VIEWS);
        if (basis) q.basis = basis;
        if (buckets) q.buckets = buckets;
        if (view) q.view = view;
    }
    const search = sp.get("search")?.trim();
    if (search) q.search = search;
    if (sp.get("groupBy") === "building") q.groupBy = "building";
    const status = sp.get("status");
    if (status && (LEASE_STATUSES as readonly string[]).includes(status)) q.status = status;
    const vendorId = sp.get("vendorId");
    if (vendorId) q.vendorId = vendorId;
    const state = pick(sp.get("state"), LEASE_STATES);
    if (state) q.state = state;
    const buildingId = sp.get("buildingId");
    if (buildingId) q.buildingId = buildingId;
    if (sp.get("includeVacant") === "true") q.includeVacant = true;
    return q;
}

/** The URL keys of one applied filter, the first page included (page 0 stays out of the URL). */
function writeSummaryQuery(q: SummaryQuery): Record<string, string | undefined> {
    return {
        asOf: q.asOf, from: q.from, to: q.to, propertyId: q.propertyId,
        onlyWithBalance: q.onlyWithBalance ? "true" : undefined, search: q.search?.trim() || undefined,
        groupBy: q.groupBy || undefined, status: q.status, vendorId: q.vendorId || undefined,
        basis: q.basis, buckets: q.buckets, view: q.view, state: q.state, buildingId: q.buildingId || undefined,
        includeVacant: q.includeVacant ? "true" : undefined, page: undefined,
    };
}

/** Writes the page number into the address bar, leaving every other key alone (`null` state: see `useReportQuery`). */
function writePage(page: number) {
    if (typeof window === "undefined") return;
    const url = new URL(window.location.href);
    if (page > 0) url.searchParams.set("page", String(page));
    else url.searchParams.delete("page");
    window.history.replaceState(null, "", url.pathname + url.search + url.hash);
}

/** A grid with no band and no row: nothing matched (the REPORT TOTAL alone is still there). */
const isEmpty = (grid: ReportGrid) => !grid.items.some(i => i.type === "row" || i.type === "band");

type Result = { key: string; grid: ReportGrid | null; error: string | null };

/**
 * One of the accountant's summary reports (Tenant Outstanding, AR Ageing, Unit-wise
 * Receivables, Cheque Bounce, Advance Paid, Lease Dump, Rent Roll) on the shared report grid: the filter bar
 * (a day or a period, the building, "only with a balance"), the table a page at a time
 * with its totals from the server, columns the viewer may hide (remembered in this
 * browser and left out of the files), and Excel, PDF (English or Arabic) and CSV of
 * the whole report. It loads at once on today's figures.
 */
export default function SummaryReportPage({ report, summary }: {
    report: SummaryReportKey;
    /** Shown between the filter bar and the table, for the filter last applied (`run` bumps on Apply and Retry). */
    summary?: (applied: SummaryQuery, run: number) => ReactNode;
}) {
    return (
        <Suspense
            fallback={
                <div className="flex items-center justify-center h-64">
                    <Loader2 size={24} className="animate-spin text-muted" />
                </div>
            }
        >
            <SummaryReport report={report} summary={summary} />
        </Suspense>
    );
}

function SummaryReport({ report, summary }: {
    report: SummaryReportKey;
    summary?: (applied: SummaryQuery, run: number) => ReactNode;
}) {
    const cfg = SUMMARY_REPORTS[report];
    const t = useTranslations("Reports");
    const tLedger = useTranslations("Ledger");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const allowed = hasPermission(userRole, cfg.permission);
    const tSafe = useTranslations("SafeDelete");
    const properties = useNameLookup("properties");
    const suppliers = useSuppliers(!!cfg.vendor && allowed);

    const { draft, setDraft, applied, apply } = useReportQuery(sp => readSummaryQuery(sp, cfg), writeSummaryQuery);
    const [hidden, setHidden] = useHiddenColumns(`summaryReport.${report}.hiddenColumns`, cfg.hideable);
    const searchParams = useSearchParams();
    const [page, setPage] = useState(() => Math.max(0, Number(searchParams?.get("page") ?? 0) || 0));
    // Bumped by Apply and Retry, so re-running the same filter fetches again.
    const [run, setRun] = useState(0);
    const [year, setYear] = useState(() => Number((draft.from ?? businessTodayIso()).slice(0, 4)));
    const [result, setResult] = useState<Result | null>(null);
    const towers = useTowers(cfg.tower && allowed ? draft.propertyId : undefined);

    // A report that needs a supplier waits for one: nothing loads, the page says to pick one.
    const waiting = !!cfg.vendor && !applied.vendorId;
    const key = allowed && !waiting ? JSON.stringify([report, applied, page, locale, run]) : null;

    useEffect(() => {
        if (!key) return;
        const ctrl = new AbortController();
        summaryReportsApi.get(report, applied, page, locale, ctrl.signal).then(
            grid => { if (!ctrl.signal.aborted) setResult({ key, grid, error: null }); },
            (err: unknown) => {
                if (ctrl.signal.aborted) return;
                setResult({ key, grid: null, error: err instanceof ApiError ? err.message : tCommon("loadFailed") });
            },
        );
        return () => ctrl.abort();
        // `applied`, `page` and `locale` only ever change together with `key`, so this runs once per request.
    }, [key, report, applied, page, locale, tCommon]);

    const current = key && result?.key === key ? result : null;
    const grid = current?.grid ?? null;
    const state: ReportState = waiting ? "idle" : !current ? "loading" : current.error !== null ? "error" : grid && isEmpty(grid) ? "empty" : "ready";

    const onApply = (next?: SummaryQuery) => {
        apply(next);
        setPage(0);
        setRun(r => r + 1);
    };
    const onPage = (next: number) => {
        setPage(next);
        writePage(next);
    };

    // The AR Ageing by tenant has no Unit column: a Unit hidden in the contract view is not sent with it.
    const hideable = cfg.ageing && (applied.view ?? AGEING_DEFAULTS.view) === "TENANT"
        ? cfg.hideable.filter(k => k !== "unit") : cfg.hideable;
    const hiddenHere = hidden.filter(k => hideable.includes(k));
    const fileUrl = (format: "xlsx" | "pdf" | "csv", lang: string) =>
        summaryReportsApi.fileUrl(report, format, applied, lang, hiddenHere);
    const exportOptions: ExportOption[] = ([
        { id: "xlsx", url: fileUrl("xlsx", locale), fallbackName: `${report}.xlsx` },
        { id: "pdfEn", url: fileUrl("pdf", "en"), fallbackName: `${report}.pdf` },
        { id: "pdfAr", url: fileUrl("pdf", "ar"), fallbackName: `${report}.pdf` },
        { id: "csv", url: fileUrl("csv", locale), fallbackName: `${report}.csv` },
    ] satisfies ExportOption[]).filter(o => !cfg.formats || cfg.formats.includes(o.id));

    const countLabel = grid && grid.page.totalGroups > 0
        ? t(cfg.count, {
            from: COUNT.format(grid.page.firstGroup + 1),
            to: COUNT.format(grid.page.lastGroup + 1),
            total: COUNT.format(grid.page.totalGroups),
        })
        : undefined;

    const period = cfg.dates === "months"
        ? (applied.from && applied.to ? tLedger("periodLabel", { from: monthLabel(applied.from, locale), to: monthLabel(applied.to, locale) }) : undefined)
        : cfg.dates === "none"
        ? (cfg.optionalAsOf && applied.asOf ? t("asOfLabel", { date: fmtReportDate(applied.asOf) }) : undefined)
        : cfg.dates === "asOf"
            ? (applied.asOf ? t("asOfLabel", { date: fmtReportDate(applied.asOf) }) : undefined)
            : (applied.from && applied.to ? tLedger("periodLabel", { from: fmtReportDate(applied.from), to: fmtReportDate(applied.to) }) : undefined);

    return (
        <ReportShell
            title={t(cfg.title)}
            description={t(cfg.desc)}
            period={period}
            // While the session loads the bar shows; access is refused only once the role is known.
            allowed={!userRole || allowed}
            filterBar={
                <>
                <div className="bg-surface border border-border rounded-xl shadow-sm p-4 mb-6" data-testid="summary-filters">
                    <div className="flex flex-wrap items-end gap-4">
                        {cfg.dates === "months" ? (
                            <>
                                <div>
                                    <label className={label} htmlFor="sr-from-month">{t("fromMonth")}</label>
                                    <input id="sr-from-month" type="month" className={field} value={draft.from ?? ""}
                                        data-testid="summary-from-month"
                                        onChange={ev => setDraft({ ...draft, from: ev.target.value || undefined })} />
                                </div>
                                <div>
                                    <label className={label} htmlFor="sr-to-month">{t("toMonth")}</label>
                                    <input id="sr-to-month" type="month" className={field} value={draft.to ?? ""}
                                        data-testid="summary-to-month"
                                        onChange={ev => setDraft({ ...draft, to: ev.target.value || undefined })} />
                                </div>
                            </>
                        ) : cfg.dates === "none" ? (cfg.optionalAsOf ? (
                            <div>
                                <label className={label} htmlFor="sr-as-of">{tLedger("asOf")}</label>
                                <input id="sr-as-of" type="date" className={field} value={draft.asOf ?? ""}
                                    data-testid="summary-optional-as-of" title={t("asOfOptionalHint")}
                                    aria-describedby="sr-as-of-hint"
                                    onChange={ev => setDraft({ ...draft, asOf: ev.target.value || undefined })} />
                                <span id="sr-as-of-hint" className="sr-only">{t("asOfOptionalHint")}</span>
                            </div>
                        ) : null) : cfg.dates === "asOf" ? (
                            <div>
                                <label className={label} htmlFor="sr-as-of">{tLedger("asOf")}</label>
                                <input id="sr-as-of" type="date" className={field} value={draft.asOf ?? ""}
                                    onChange={ev => setDraft({ ...draft, asOf: ev.target.value })} />
                            </div>
                        ) : (
                            <>
                                <div>
                                    <label className={label} htmlFor="sr-from">{t(cfg.fromLabel ?? "returnedFrom")}</label>
                                    <input id="sr-from" type="date" className={field} value={draft.from ?? ""}
                                        onChange={ev => setDraft({ ...draft, from: ev.target.value })} />
                                </div>
                                <div>
                                    <label className={label} htmlFor="sr-to">{tLedger("to")}</label>
                                    <input id="sr-to" type="date" className={field} value={draft.to ?? ""}
                                        onChange={ev => setDraft({ ...draft, to: ev.target.value })} />
                                </div>
                                {cfg.yearPreset && (
                                    <div>
                                        <label className={label} htmlFor="sr-year">{t("year")}</label>
                                        <div className="flex items-center gap-2">
                                            <select id="sr-year" className={field} value={year} data-testid="summary-year"
                                                onChange={ev => setYear(Number(ev.target.value))}>
                                                {pickerYears().map(y => <option key={y} value={y}>{y}</option>)}
                                            </select>
                                            <button type="button" data-testid="summary-calendar-year"
                                                onClick={() => onApply({ ...draft, ...calendarYear(year) })}
                                                className="px-3 py-2 rounded-lg border border-border bg-surface text-foreground text-xs font-semibold cursor-pointer hover:bg-primary/5 focus:ring-2 focus:ring-primary/20 focus:outline-none">
                                                {t("calendarYear")}
                                            </button>
                                        </div>
                                    </div>
                                )}
                            </>
                        )}
                        {cfg.vendor && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-vendor">{t("supplierFilter")}</label>
                                <select id="sr-vendor" data-testid="summary-supplier"
                                    className={`${field} w-full sm:w-auto sm:min-w-[14rem]`}
                                    value={draft.vendorId ?? ""}
                                    onChange={ev => setDraft({ ...draft, vendorId: ev.target.value || undefined })}>
                                    <option value="">{t("selectSupplier")}</option>
                                    {suppliers.map(v => (
                                        <option key={v.id} value={v.id}>{locale === "ar" && v.nameAr ? v.nameAr : v.nameEn}</option>
                                    ))}
                                </select>
                            </div>
                        )}
                        {cfg.property && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-property">{tLedger("propertyFilter")}</label>
                                <select id="sr-property" className={`${field} w-full sm:w-auto sm:min-w-[12rem]`}
                                    value={draft.propertyId ?? ""}
                                    // A tower belongs to one building: a new building drops the tower picked under the last.
                                    onChange={ev => setDraft({ ...draft, propertyId: ev.target.value || undefined, buildingId: undefined })}>
                                    <option value="">{tLedger("selectProperty")}</option>
                                    {reportOptionsOf(properties).map(p => <option key={p.id} value={p.id}>{optionText(p, tSafe("archived"))}</option>)}
                                </select>
                            </div>
                        )}
                        {cfg.tower && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-tower">{t("towerFilter")}</label>
                                <select id="sr-tower" data-testid="summary-tower"
                                    className={`${field} w-full sm:w-auto sm:min-w-[10rem]`}
                                    value={draft.buildingId ?? ""} disabled={!draft.propertyId || towers.length === 0}
                                    onChange={ev => setDraft({ ...draft, buildingId: ev.target.value || undefined })}>
                                    <option value="">{t("allTowers")}</option>
                                    {towers.map(b => (
                                        <option key={b.id} value={b.id}>{optionText({ id: b.id, label: (locale === "ar" && b.nameAr ? b.nameAr : b.nameEn) ?? "", archived: !!b.archivedAt }, tSafe("archived"))}</option>
                                    ))}
                                </select>
                            </div>
                        )}
                        {cfg.ageing && (
                            <>
                                <div>
                                    <label className={label} htmlFor="sr-basis">{t("ageingBasis")}</label>
                                    <select id="sr-basis" className={field} data-testid="ageing-basis"
                                        value={draft.basis ?? AGEING_DEFAULTS.basis}
                                        onChange={ev => setDraft({ ...draft, basis: ev.target.value as AgeingBasis })}>
                                        <option value="INVOICE">{t("ageingBasisInvoice")}</option>
                                        <option value="DUE">{t("ageingBasisDue")}</option>
                                    </select>
                                </div>
                                <div>
                                    <label className={label} htmlFor="sr-buckets">{t("ageingBuckets")}</label>
                                    <select id="sr-buckets" className={field} data-testid="ageing-buckets"
                                        value={draft.buckets ?? AGEING_DEFAULTS.buckets}
                                        onChange={ev => setDraft({ ...draft, buckets: ev.target.value as AgeingBuckets })}>
                                        <option value="MONTHLY">{t("ageingBucketsMonthly")}</option>
                                        <option value="STANDARD">{t("ageingBucketsStandard")}</option>
                                        <option value="NINETY">{t("ageingBucketsNinety")}</option>
                                    </select>
                                </div>
                                <div>
                                    <label className={label} htmlFor="sr-view">{t("ageingView")}</label>
                                    <select id="sr-view" className={field} data-testid="ageing-view"
                                        value={draft.view ?? AGEING_DEFAULTS.view}
                                        onChange={ev => setDraft({ ...draft, view: ev.target.value as AgeingView })}>
                                        <option value="TENANT">{t("ageingViewTenant")}</option>
                                        <option value="CONTRACT">{t("ageingViewContract")}</option>
                                    </select>
                                </div>
                            </>
                        )}
                        {cfg.search && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-search">{t("contractSearch")}</label>
                                <div className="relative">
                                    <Search size={13} aria-hidden className="absolute start-2.5 top-1/2 -translate-y-1/2 text-muted" />
                                    <input id="sr-search" type="search" className={`${field} ps-8 w-full sm:w-56`}
                                        placeholder={t("contractSearchPlaceholder")} value={draft.search ?? ""}
                                        onChange={ev => setDraft({ ...draft, search: ev.target.value })}
                                        onKeyDown={ev => { if (ev.key === "Enter") onApply(); }} />
                                </div>
                            </div>
                        )}
                        {cfg.groupByBuilding && (
                            <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground cursor-pointer pb-2">
                                <input type="checkbox" className="accent-primary" data-testid="summary-group-building"
                                    checked={draft.groupBy === "building"}
                                    onChange={ev => setDraft({ ...draft, groupBy: ev.target.checked ? "building" : undefined })} />
                                {t("groupByBuilding")}
                            </label>
                        )}
                        {cfg.status && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-status">{t("leaseStatusFilter")}</label>
                                <select id="sr-status" className={`${field} w-full sm:w-auto sm:min-w-[12rem]`}
                                    value={draft.status ?? ""}
                                    onChange={ev => setDraft({ ...draft, status: ev.target.value || undefined })}>
                                    <option value="">{t("allStatuses")}</option>
                                    {LEASE_STATUSES.map(s => <option key={s} value={s}>{t(`ls${s}`)}</option>)}
                                </select>
                            </div>
                        )}
                        {cfg.leaseState && (
                            <div className="w-full sm:w-auto">
                                <label className={label} htmlFor="sr-state">{t("leaseStateFilter")}</label>
                                <select id="sr-state" data-testid="summary-lease-state"
                                    className={`${field} w-full sm:w-auto sm:min-w-[12rem]`}
                                    value={draft.state ?? ""}
                                    onChange={ev => setDraft({ ...draft, state: (ev.target.value || undefined) as LeaseState | undefined })}>
                                    <option value="">{t("allContracts")}</option>
                                    {LEASE_STATES.map(s => <option key={s} value={s}>{t(`lst${s}`)}</option>)}
                                </select>
                            </div>
                        )}
                        {cfg.includeVacant && (
                            <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground cursor-pointer pb-2">
                                <input type="checkbox" className="accent-primary" data-testid="summary-include-vacant"
                                    checked={!!draft.includeVacant}
                                    onChange={ev => setDraft({ ...draft, includeVacant: ev.target.checked || undefined })} />
                                {t("includeVacant")}
                            </label>
                        )}
                        {cfg.onlyWithBalance && (
                            <label className="inline-flex items-center gap-2 text-xs font-medium text-foreground cursor-pointer pb-2">
                                <input type="checkbox" className="accent-primary" checked={!!draft.onlyWithBalance}
                                    onChange={ev => setDraft({ ...draft, onlyWithBalance: ev.target.checked })} />
                                {t("tlOnlyWithBalance")}
                            </label>
                        )}
                        <button type="button" onClick={() => onApply()} data-testid="summary-apply"
                            className="ms-auto flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none">
                            <Filter size={13} aria-hidden />
                            {tLedger("apply")}
                        </button>
                    </div>
                </div>
                {allowed && summary?.(applied, run)}
                </>
            }
            exportMenu={
                <div className="flex items-center gap-2">
                    {grid && <ColumnPicker columns={grid.columns} hideable={hideable} hidden={hiddenHere}
                        onChange={next => setHidden([...next, ...hidden.filter(k => !hideable.includes(k))])} />}
                    <ExportMenu options={exportOptions} disabled={!grid || waiting} />
                </div>
            }
            state={state}
            idleMessage={cfg.vendor ? t("pickSupplier") : ""}
            error={current?.error}
            onRetry={() => setRun(r => r + 1)}
            truncated={grid?.page.truncated ? { shown: grid.page.pageRows, total: grid.page.totalRows } : null}
        >
            {grid && <GroupedReportTable grid={grid} onPage={onPage} groupsLabel={countLabel} hiddenKeys={hiddenHere} />}
        </ReportShell>
    );
}

type Supplier = { id: string; nameEn: string; nameAr: string | null; active?: boolean };

/** The organisation's suppliers for a supplier pick (`GET /v1/vendors`, unpaginated), by name; none when `enabled` is false. */
function useSuppliers(enabled: boolean): Supplier[] {
    const [rows, setRows] = useState<Supplier[]>([]);
    useEffect(() => {
        if (!enabled) return;
        let alive = true;
        fetch("/api/proxy/v1/vendors")
            .then(r => (r.ok ? r.json() : []))
            .then((data: unknown) => {
                if (!alive || !Array.isArray(data)) return;
                setRows([...(data as Supplier[])].sort((a, b) => (a.nameEn ?? "").localeCompare(b.nameEn ?? "")));
            })
            .catch(() => {});
        return () => { alive = false; };
    }, [enabled]);
    return rows;
}

type Tower = { id: string; nameEn: string; nameAr: string | null; archivedAt?: string | null };

/**
 * The towers of one building for the tower pick (`GET /v1/buildings/property/{id}`), by name; none without a building.
 * Archived towers too, last (changeset 227): a report on their history must still be runnable.
 */
function useTowers(propertyId: string | undefined): Tower[] {
    const [state, setState] = useState<{ propertyId: string; rows: Tower[] } | null>(null);
    useEffect(() => {
        if (!propertyId) return;
        let alive = true;
        fetch(`/api/proxy/v1/buildings/property/${encodeURIComponent(propertyId)}?includeArchived=true`)
            .then(r => (r.ok ? r.json() : []))
            .then((data: unknown) => {
                if (!alive || !Array.isArray(data)) return;
                const rows = [...(data as Tower[])].sort((a, b) =>
                    Number(!!a.archivedAt) - Number(!!b.archivedAt) || (a.nameEn ?? "").localeCompare(b.nameEn ?? ""));
                setState({ propertyId, rows });
            })
            .catch(() => {});
        return () => { alive = false; };
    }, [propertyId]);
    return propertyId && state?.propertyId === propertyId ? state.rows : [];
}
