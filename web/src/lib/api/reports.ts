import { apiGet, qs } from "@/lib/api/ledger";

/**
 * Report grids (PACT report spec §1). Every report the shared engine produces
 * arrives as one `ReportGridDTO`: the columns, then a flat list of items
 * (bands, opening rows, data rows, subtotals, the report total) in print
 * order. Amounts are decimal strings ("12345.00", "-8000.00") the server has
 * already summed — the client formats them and never adds them up, so the
 * screen cannot disagree with the Excel, PDF and CSV files.
 */

const BASE = "/api/proxy/v1";
const TENANT_LEDGER = "/finance/reports/tenant-ledger";
const TENANT_STATEMENT = "/finance/reports/tenant-statement";

// ---- grid (mirrors api/dto/report/ReportGridDTO.java) ----

export type GridKind = "TEXT" | "ID_TEXT" | "DATE" | "MONEY" | "BALANCE" | "INT" | "SERIAL" | "PERCENT";

export interface GridColumn {
    key: string;
    label: string;
    kind: GridKind;
    hidden: boolean;
    /** Which row ref the cell drills into: `journal` → refs.entryId, `lease` → refs.leaseId, `cheque` → refs.chequeId. */
    link: "journal" | "lease" | "cheque" | null;
    /**
     * The column's Excel width in characters (`ReportColumn.widthChars`). The server does not send it
     * yet, and the screen sizes columns by kind rather than by it: Excel widths are too wide for a screen.
     */
    widthChars?: number;
}

export interface GridItem {
    type: "band" | "opening" | "row" | "subtotal" | "total";
    level: number;
    band: "ACCOUNT" | "PARTY" | "GROUP" | null;
    label: string | null;
    /** A band re-opened on a later page; the server's label already says "(continued)". */
    continued: boolean;
    /** An opening row that carries the last balance of the previous page rather than the brought-forward one. */
    carriedForward: boolean;
    /** Column key → value: MONEY/BALANCE as decimal strings, DATE as ISO days, the rest as text. Blank cells are absent. */
    cells: Record<string, string>;
    style: "PLAIN" | "HIGHLIGHT";
    refs: Record<string, string>;
}

export interface GridPage {
    /** 0-based. */
    page: number;
    pageCount: number;
    pageRows: number;
    totalRows: number;
    totalGroups: number;
    firstGroup: number;
    lastGroup: number;
    truncated: boolean;
    continuesOnNextPage: boolean;
}

export interface ReportGrid {
    meta: { reportKey: string; title: string; orgName: string; lines: string[]; generated: string; lang: "en" | "ar" };
    columns: GridColumn[];
    items: GridItem[];
    page: GridPage;
}

// ---- R1 Tenant Ledger ----

export interface TenantLedgerQuery {
    from: string;
    to: string;
    propertyId?: string;
    accountIds?: string[];
    renterId?: string;
    leaseId?: string;
    onlyWithBalance?: boolean;
    hideReversed?: boolean;
}

export interface ReceivableAccount {
    id: string;
    code: string;
    name: string;
    nameAr: string | null;
    propertyId: string | null;
    propertyName: string | null;
}

export type FileFormat = "xlsx" | "pdf" | "csv";

/** The filter as query parameters; an empty pick and an unticked switch stay out of the URL. */
function tenantLedgerParams(q: TenantLedgerQuery) {
    return {
        from: q.from,
        to: q.to,
        propertyId: q.propertyId,
        accountIds: q.accountIds?.length ? q.accountIds : undefined,
        renterId: q.renterId,
        leaseId: q.leaseId,
        onlyWithBalance: q.onlyWithBalance ? true : undefined,
        hideReversed: q.hideReversed ? true : undefined,
    };
}

export const reportsApi = {
    tenantLedger: {
        /** One screen page (≤ 200 rows, whole tenant groups where they fit). `page` is 0-based. */
        get: (q: TenantLedgerQuery, page: number, lang: string, signal?: AbortSignal) =>
            apiGet<ReportGrid>(`${TENANT_LEDGER}${qs({ ...tenantLedgerParams(q), page, lang })}`, signal),
        /** The receivable leaves the account picker offers, optionally one property's. */
        accounts: (propertyId?: string) =>
            apiGet<ReceivableAccount[]>(`${TENANT_LEDGER}/accounts${qs({ propertyId })}`),
        /** The whole report as a file — fetched by `ExportMenu`, never opened in a tab. */
        fileUrl: (format: FileFormat, q: TenantLedgerQuery, lang: string) =>
            `${BASE}${TENANT_LEDGER}.${format}${qs({ ...tenantLedgerParams(q), lang })}`,
    },
    /**
     * The Tenant Ledger by tenant (PACT RevenU): every unit and building of a tenant on one ledger, a Posted
     * section with a running balance, then the List of PDCs / Receipts. Same filter as `tenantLedger`.
     */
    tenantStatement: {
        get: (q: TenantLedgerQuery, page: number, lang: string, signal?: AbortSignal) =>
            apiGet<ReportGrid>(`${TENANT_STATEMENT}${qs({ ...tenantLedgerParams(q), page, lang })}`, signal),
        /** The whole report as a file; `hide` names the columns hidden on screen, left out of the file too. */
        fileUrl: (format: FileFormat, q: TenantLedgerQuery, lang: string, hide?: string[]) =>
            `${BASE}${TENANT_STATEMENT}.${format}${qs({ ...tenantLedgerParams(q), hide: hide?.length ? hide : undefined, lang })}`,
    },
};

// ---- Receivables and payables summaries (the accountant's list, 5 Dec 2026) ----

/** The summary reports that run on the shared grid: `key` is the backend's `/finance/reports/<key>`. */
export type SummaryReportKey = "tenant-outstanding" | "ar-ageing" | "unit-receivables" | "cheque-bounces" | "advances-paid"
    | "revenue-recognition" | "lease-dump" | "supplier-ledger" | "rent-roll" | "non-renewal";

/**
 * A summary report's filter. `asOf` for the balance reports, `from`/`to` for the period reports (the
 * cheque bounce report's returned day, the revenue recognition reconciliation's period);
 * `propertyId`, `onlyWithBalance` and `search` (a contract search) where the report takes them.
 */
export interface SummaryQuery {
    asOf?: string;
    /** A period's first day; on the Non-renewal report, its first month (`YYYY-MM`). */
    from?: string;
    /** A period's last day; on the Non-renewal report, its last month (`YYYY-MM`). */
    to?: string;
    propertyId?: string;
    onlyWithBalance?: boolean;
    /** AR Ageing only: what each open invoice ages from (backend default `INVOICE`). */
    basis?: AgeingBasis;
    /** AR Ageing only: 30-day buckets to a year, or Current to 90+ (backend default `MONTHLY`). */
    buckets?: AgeingBuckets;
    /** AR Ageing only: one row per tenant, or per contract (backend default `TENANT`). */
    view?: AgeingView;
    search?: string;
    /** `building`: a band, Sub Total and tie-outs per building (the revenue recognition reconciliation). */
    groupBy?: "building";
    /** Lease Dump: one contract status (`LeaseStatus`); empty means every status. */
    status?: string;
    /** Lease Dump: where each contract stood on `asOf` (today without one); empty means every contract. */
    state?: LeaseState;
    /** Rent Roll: one tower of the building (`buildings.id`). */
    buildingId?: string;
    /** Rent Roll: list the vacant units too, after the occupied ones. */
    includeVacant?: boolean;
    /** Supplier Ledger: the supplier (required; nothing loads without one). */
    vendorId?: string;
}

export type AgeingBasis = "INVOICE" | "DUE";
export type AgeingBuckets = "MONTHLY" | "STANDARD" | "NINETY";
/** Where a contract stood on a day (backend: LeaseDumpReportService.State). */
export type LeaseState = "ACTIVE" | "EXPIRED" | "RENEWED" | "TERMINATED";
export type AgeingView = "TENANT" | "CONTRACT";

/** The filter as query parameters; an empty pick and an unticked switch stay out of the URL. */
export function summaryParams(q: SummaryQuery) {
    return {
        asOf: q.asOf || undefined,
        from: q.from || undefined,
        to: q.to || undefined,
        propertyId: q.propertyId || undefined,
        onlyWithBalance: q.onlyWithBalance ? true : undefined,
        basis: q.basis || undefined,
        buckets: q.buckets || undefined,
        view: q.view || undefined,
        search: q.search?.trim() || undefined,
        groupBy: q.groupBy || undefined,
        status: q.status || undefined,
        vendorId: q.vendorId || undefined,
        state: q.state || undefined,
        buildingId: q.buildingId || undefined,
        includeVacant: q.includeVacant ? true : undefined,
    };
}

export const summaryReportsApi = {
    /** One screen page (≤ 200 rows; whole groups where they fit). `page` is 0-based. */
    get: (key: SummaryReportKey, q: SummaryQuery, page: number, lang: string, signal?: AbortSignal) =>
        apiGet<ReportGrid>(`/finance/reports/${key}${qs({ ...summaryParams(q), page, lang })}`, signal),
    /** The whole report as a file; `hide` names the columns hidden on screen, left out of the file too. */
    fileUrl: (key: SummaryReportKey, format: FileFormat, q: SummaryQuery, lang: string, hide?: string[]) =>
        `${BASE}/finance/reports/${key}.${format}${qs({ ...summaryParams(q), hide: hide?.length ? hide : undefined, lang })}`,
};

/**
 * The Revenue recognition reconciliation's two tie-outs (backend: RevenueRecognitionReportService.TieOut):
 * Σ recognised in the period against the rental income the general ledger moved, and Σ deferred at the
 * period end against its advance-rent balance. Amounts are JSON numbers; `applicable` is false while a
 * contract search narrows the rows.
 */
export interface RevenueTieOut {
    from: string;
    to: string;
    expectedThrough: string;
    contracts: number;
    flagged: number;
    recognisedInPeriod: number;
    glIncomeInPeriod: number;
    incomeDifference: number;
    incomeTies: boolean;
    deferredAtEnd: number;
    glDeferredAtEnd: number;
    deferredDifference: number;
    deferredTies: boolean;
    applicable: boolean;
    /** The same two tie-outs per building (`propertyId` null: GL lines on no building); they add up to the above. */
    buildings: RevenueBuildingTie[];
    /** Rental income on the contracts that is not recognition (use and occupation, journal vouchers). */
    otherIncomeInPeriod: number;
    /** `recognisedInPeriod` + `otherIncomeInPeriod`: what the GL's rental income is compared with. */
    incomeInPeriod: number;
}

export interface RevenueBuildingTie {
    propertyId: string | null;
    building: string | null;
    contracts: number;
    recognisedInPeriod: number;
    glIncomeInPeriod: number;
    incomeDifference: number;
    incomeTies: boolean;
    deferredAtEnd: number;
    glDeferredAtEnd: number;
    deferredDifference: number;
    deferredTies: boolean;
    otherIncomeInPeriod: number;
    incomeInPeriod: number;
}

export const revenueRecognitionApi = {
    tieOut: (q: SummaryQuery, lang: string, signal?: AbortSignal) =>
        apiGet<RevenueTieOut>(`/finance/reports/revenue-recognition/tie-out${qs({
            from: q.from || undefined, to: q.to || undefined, propertyId: q.propertyId || undefined,
            search: q.search?.trim() || undefined, lang,
        })}`, signal),
};
