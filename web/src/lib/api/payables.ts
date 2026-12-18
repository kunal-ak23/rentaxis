import { apiGet, apiSend, qs, type Page } from "@/lib/api/ledger";

/**
 * Supplier AP (finance-ops spec §2, PR 3a): open items, advances, allocations,
 * cut-over opening items, payables aging and the supplier statement of account.
 *
 * Types read off the Java: `api/dto/payables/*.java`, `api/dto/voucher/AllocationDTO.java`,
 * routes from `api/PayablesController.java`, `api/PayablesReportController.java`
 * and `api/VoucherController.java`. `BigDecimal` is a JSON number, `LocalDate`
 * `yyyy-MM-dd`.
 */

const PROXY = "/api/proxy/v1";

export type SettlementStatus = "OPEN" | "PART_PAID" | "PAID";
export type Bucket = "CURRENT" | "D1_30" | "D31_60" | "D61_90" | "D90_PLUS";

/** `OpenItemDTO`: a PISR (`kind` PISR, `id` the voucher) or a cut-over opening item. */
export type OpenItem = {
    kind: "PISR" | "OPENING";
    id: string;
    vendorId: string;
    vendorName: string | null;
    docNumber: string | null;
    invoiceNumber: string | null;
    docDate: string;
    invoiceDate: string;
    dueDate: string;
    daysOverdue: number;
    bucket: Bucket;
    gross: number;
    allocated: number;
    open: number;
    status: SettlementStatus;
    propertyId: string | null;
    /** The item has a due date of its own; false when `dueDate` is the supplier or posting date standing in. */
    dueDateSet?: boolean;
};

/** `AdvanceDTO`: a posted payment and what no invoice has taken of it yet. */
export type Advance = {
    paymentId: string;
    vendorId: string;
    vendorName: string | null;
    voucherNumber: string | null;
    docDate: string;
    paymentMethod: string | null;
    reference: string | null;
    paid: number;
    allocated: number;
    unallocated: number;
    /**
     * F14-40: an unallocated PCN (supplier credit note) shows here too, next
     * to a BPV's unallocated advances — both are "money the vendor is owed
     * less than". Absent (or "BPV") on a row from before this field existed.
     */
    docType?: "BPV" | "PCN";
};

/** `AllocationDTO`. `live` is false once released. */
export type Allocation = {
    id: string;
    vendorId: string;
    paymentVoucherId: string;
    paymentNumber: string | null;
    invoiceVoucherId: string | null;
    openingItemId: string | null;
    invoiceNumber: string | null;
    invoiceVoucherNumber: string | null;
    amount: number;
    allocatedOn: string;
    releasedOn: string | null;
    releaseReason: string | null;
    live: boolean;
};

/** `PayablesAgingDTO.Figures`. The vendor-level ones are null under a property filter. */
export type AgingFigures = {
    current: number;
    d1to30: number;
    d31to60: number;
    d61to90: number;
    d90plus: number;
    advances: number | null;
    openTotal: number;
    ledgerBalance: number | null;
    delta: number | null;
};

export type AgingRow = {
    vendorId: string;
    vendorName: string | null;
    vendorNameAr: string | null;
    active: boolean;
    payableAccountId: string | null;
    figures: AgingFigures;
    items: OpenItem[];
};

export type PayablesAging = {
    asOf: string;
    propertyId: string | null;
    vendorId: string | null;
    vendorLevel: boolean;
    rows: AgingRow[];
    totals: AgingFigures;
    advances: Advance[];
};

export type ApOpeningItem = {
    id: string;
    vendorId: string;
    vendorName: string | null;
    invoiceNumber: string;
    invoiceDate: string;
    dueDate: string;
    amount: number;
    propertyId: string | null;
    allocated: number;
    open: number;
    /** Set when a cancelled cut-over cheque generated this item; it cannot be edited or deleted by hand. */
    issuedChequeId?: string | null;
};

export type ApOpeningItemInput = {
    vendorId: string;
    invoiceNumber: string;
    invoiceDate: string;
    dueDate?: string | null;
    amount: number;
    propertyId?: string | null;
};

export type ApOpeningSummary = {
    items: ApOpeningItem[];
    vendors: { vendorId: string; vendorName: string | null; itemsTotal: number; openingBalance: number; difference: number }[];
};

export type AllocationInput = { invoiceId?: string | null; openingItemId?: string | null; amount: number };

/** Supplier date + the vendor's terms (default 30), as `VoucherService.defaultDueDate` computes it. */
export function dueDateFrom(supplierDate: string, terms: number | null | undefined): string {
    if (!supplierDate) return "";
    const [y, m, d] = supplierDate.split("-").map(Number);
    const due = new Date(Date.UTC(y, m - 1, d + (terms ?? 30)));
    return due.toISOString().slice(0, 10);
}

/**
 * Days a due date is past, counted to a given as-of date (not "today") — used
 * by the payment-voucher allocation grid, where the open items API returns
 * `daysOverdue` counted to today but the grid is dated to the voucher itself
 * (F14-46: a payment dated 01/08 should not say "42 days overdue" counted to
 * whenever it happens to be opened).
 */
export function daysOverdueAsOf(dueDate: string, asOf: string): number {
    if (!dueDate || !asOf) return 0;
    const parse = (s: string) => {
        const [y, m, d] = s.split("-").map(Number);
        return Date.UTC(y, m - 1, d);
    };
    const diff = Math.round((parse(asOf) - parse(dueDate)) / 86400000);
    return diff > 0 ? diff : 0;
}

/** Overdue = every bucket past due. */
export function overdueOf(f: AgingFigures): number {
    return f.d1to30 + f.d31to60 + f.d61to90 + f.d90plus;
}

/**
 * Oldest first, as much as the payment allows: the Allocate panel's auto-fill.
 * Amounts in fils so 0.1 + 0.2 never leaves a stray cent unallocated.
 */
export function autoAllocate(items: Pick<OpenItem, "id" | "open" | "dueDate" | "invoiceDate">[], available: number): Record<string, number> {
    let left = Math.round(available * 100);
    const out: Record<string, number> = {};
    const sorted = [...items].sort((a, b) =>
        a.dueDate === b.dueDate ? a.invoiceDate.localeCompare(b.invoiceDate) : a.dueDate.localeCompare(b.dueDate));
    for (const i of sorted) {
        if (left <= 0) break;
        const take = Math.min(left, Math.round(i.open * 100));
        if (take > 0) {
            out[i.id] = take / 100;
            left -= take;
        }
    }
    return out;
}

export const payablesApi = {
    openItems: (q: { vendorId?: string; dueBefore?: string; propertyId?: string; includePartPaid?: boolean }) =>
        apiGet<OpenItem[]>(`/finance/vouchers/open-items${qs(q)}`),
    advances: (vendorId?: string) => apiGet<Advance[]>(`/finance/vouchers/advances${qs({ vendorId })}`),
    duplicateOf: (vendorId: string, invoiceNumber: string, excludeId?: string) =>
        apiGet<{ duplicateOf: string | null; duplicateDate?: string | null; duplicateAmount?: number | null }>(`/finance/vouchers/duplicate-check${qs({ vendorId, invoiceNumber, excludeId })}`),
    allocationsOf: (voucherId: string) => apiGet<Allocation[]>(`/finance/vouchers/${voucherId}/allocations`),
    allocate: (body: { paymentId: string; invoiceId?: string | null; openingItemId?: string | null; amount: number; allocatedOn?: string | null }) =>
        apiSend<Allocation>("POST", "/finance/voucher-allocations", body),
    release: (id: string, reason: string) =>
        apiSend<Allocation>("DELETE", `/finance/voucher-allocations/${id}`, { reason }),
    vendorItems: (vendorId: string) => apiGet<OpenItem[]>(`/finance/vendors/${vendorId}/open-items`),
    statementPdfUrl: (vendorId: string, from: string, to: string, lang: string) =>
        `${PROXY}/finance/vendors/${vendorId}/statement.pdf${qs({ from, to, lang })}`,
    statementCsvUrl: (vendorId: string, from: string, to: string, lang: string) =>
        `${PROXY}/finance/vendors/${vendorId}/statement.csv${qs({ from, to, lang })}`,
    aging: (q: { asOf?: string; propertyId?: string; vendorId?: string }) =>
        apiGet<PayablesAging>(`/finance/reports/payables-aging${qs(q)}`),
    agingCsvUrl: (q: { asOf?: string; propertyId?: string; vendorId?: string }, lang: string) =>
        `${PROXY}/finance/reports/payables-aging.csv${qs({ ...q, lang })}`,
    openingItems: {
        list: (vendorId?: string) => apiGet<ApOpeningSummary>(`/finance/ap-opening-items${qs({ vendorId })}`),
        create: (body: ApOpeningItemInput) => apiSend<ApOpeningItem>("POST", "/finance/ap-opening-items", body),
        update: (id: string, body: ApOpeningItemInput) => apiSend<ApOpeningItem>("PUT", `/finance/ap-opening-items/${id}`, body),
        remove: (id: string) => apiSend<void>("DELETE", `/finance/ap-opening-items/${id}`),
    },
};

// ---------------------------------------------------------------------------
// PR 3b: payment runs and the issued-cheques register.
// Routes: `api/PaymentRunController.java`, `api/IssuedChequeController.java`.
// ---------------------------------------------------------------------------

export type PaymentMethod = "TRANSFER" | "CHEQUE" | "CASH";
export type PaymentRunStatus = "DRAFT" | "POSTED" | "CANCELLED";

/** `PaymentRunInputDTO`. `applyAdvance` is per vendor in effect (any item of the vendor asking applies it). */
export type PaymentRunInput = {
    paymentDate: string;
    paymentAccountId: string;
    method: PaymentMethod;
    chequeDate?: string | null;
    firstChequeNumber?: string | null;
    narration?: string | null;
    items: { invoiceId?: string | null; openingItemId?: string | null; amount: number; applyAdvance: boolean }[];
};

/** `PaymentRunDTO`. */
export type PaymentRun = {
    id: string;
    runNumber: string;
    paymentDate: string;
    paymentAccountId: string;
    paymentAccountCode: string | null;
    paymentAccountName: string | null;
    method: PaymentMethod;
    chequeDate: string | null;
    firstChequeNumber: string | null;
    narration: string | null;
    status: PaymentRunStatus;
    createdAt: string;
    postedAt: string | null;
    total: number;
    vendorCount: number;
    items: {
        id: string;
        vendorId: string;
        vendorName: string | null;
        kind: "PISR" | "OPENING";
        invoiceId: string | null;
        openingItemId: string | null;
        docNumber: string | null;
        invoiceNumber: string | null;
        dueDate: string | null;
        amount: number;
        applyAdvance: boolean;
        bpvId: string | null;
        bpvNumber: string | null;
        bpvStatus: "DRAFT" | "POSTED" | "REVERSED" | null;
        chequeNumber: string | null;
        /** The vendor's voucher total (the net payment), repeated on each of its items. */
        bpvAmount: number | null;
    }[];
    /** Bank-file references the default 35-character limit cuts (posted runs). */
    referenceWarnings: string[];
};

/** `PostRunRequestDTO`: what the preview showed, which the post must still match (else 409). */
export type PostRunRequest = {
    vendors: { vendorId: string; netPayment: number; advanceApplied: number; chequeNumber: string | null;
        items: { itemId: string; paid: number }[] }[];
    /** F14-20: see {@link IssuedChequeActionInput.notOnStatement} — resend once confirmed. */
    notOnStatement?: boolean;
};

/** `PaymentRunPreviewDTO`: one payment per vendor, and every problem at once. */
export type RunProblem = {
    code: "PAYMENT_ACCOUNT" | "DATE_LOCKED" | "NO_PDC_ACCOUNT" | "VENDOR_INACTIVE" | "NO_PAYABLE" | "OPEN_CHANGED"
        | "CHEQUE_TAKEN" | "NO_IBAN";
    severity: "ERROR" | "WARNING";
    vendorId: string | null;
    message: string;
    params: Record<string, string>;
};
export type RunPreview = {
    runId: string;
    runNumber: string;
    status: PaymentRunStatus;
    paymentDate: string;
    method: PaymentMethod;
    postable: boolean;
    problems: RunProblem[];
    vendors: {
        vendorId: string;
        vendorName: string | null;
        iban: string | null;
        bankName: string | null;
        items: {
            itemId: string;
            kind: "PISR" | "OPENING";
            docNumber: string | null;
            invoiceNumber: string | null;
            dueDate: string | null;
            amount: number;
            openNow: number;
            advanceApplied: number;
            paid: number;
        }[];
        itemsTotal: number;
        advanceApplied: number;
        netPayment: number;
        chequeNumber: string | null;
        chequeDate: string | null;
        postDated: boolean;
        journal: { accountCode: string | null; accountName: string | null; debit: number; credit: number }[];
    }[];
    itemsTotal: number;
    advanceApplied: number;
    netPayment: number;
};

/** `PaymentRunCandidatesDTO`. */
export type RunCandidates = {
    items: { item: OpenItem; draftRuns: string[] }[];
    advances: { vendorId: string; vendorName: string | null; unallocated: number }[];
};

export type IssuedChequeStatus = "ISSUED" | "PRESENTED" | "CANCELLED";

/** `IssuedChequeDTO`. `duePresent`: ISSUED and its date has come. */
export type IssuedCheque = {
    id: string;
    voucherId: string | null;
    voucherNumber: string | null;
    vendorId: string;
    vendorName: string | null;
    bankAccountId: string;
    bankAccountCode: string | null;
    bankAccountName: string | null;
    chequeNumber: string;
    chequeDate: string;
    amount: number;
    status: IssuedChequeStatus;
    presentedOn: string | null;
    bpcNumber: string | null;
    cancelledOn: string | null;
    cancelReason: string | null;
    opening: boolean;
    duePresent: boolean;
};

/** `IssuedChequeSummaryDTO`. */
export type IssuedChequeSummary = {
    outstandingTotal: number;
    pdcPayableBalance: number;
    difference: number;
    perBank: { bankAccountId: string; bankAccountCode: string | null; bankAccountName: string | null; count: number; amount: number }[];
    openingTotal: number;
    openingBalance: number;
    openingDifference: number;
    duePresentCount: number;
};

/** `GET /finance/payment-runs/paged`: by status and payment date (both ends inclusive), oldest first. */
export type PaymentRunPageQuery = { status?: PaymentRunStatus; from?: string; to?: string; page?: number; size?: number };

export const paymentRunsApi = {
    list: () => apiGet<PaymentRun[]>("/finance/payment-runs"),
    /** Scale follow-up: the runs list a page at a time, filtered on the server (`list` is unbounded). */
    paged: (q: PaymentRunPageQuery) => apiGet<Page<PaymentRun>>(`/finance/payment-runs/paged${qs(q)}`),
    get: (id: string) => apiGet<PaymentRun>(`/finance/payment-runs/${id}`),
    candidates: (q: { dueBefore?: string; vendorId?: string; propertyId?: string; includePartPaid?: boolean; excludeRunId?: string }) =>
        apiGet<RunCandidates>(`/finance/payment-runs/candidates${qs(q)}`),
    create: (body: PaymentRunInput) => apiSend<PaymentRun>("POST", "/finance/payment-runs", body),
    update: (id: string, body: PaymentRunInput) => apiSend<PaymentRun>("PUT", `/finance/payment-runs/${id}`, body),
    remove: (id: string) => apiSend<void>("DELETE", `/finance/payment-runs/${id}`),
    cancel: (id: string) => apiSend<PaymentRun>("POST", `/finance/payment-runs/${id}/cancel`),
    preview: (id: string) => apiGet<RunPreview>(`/finance/payment-runs/${id}/preview`),
    post: (id: string, approved: PostRunRequest) => apiSend<PaymentRun>("POST", `/finance/payment-runs/${id}/post`, approved),
    /** `bom`: with a byte-order mark, for opening in Excel; bank portals take the file without. */
    bankFileUrl: (id: string, bom = false) => `${PROXY}/finance/payment-runs/${id}/bank-file.csv${bom ? "?bom=true" : ""}`,
};

/** `IssuedChequeActionDTO` for `POST .../present`: F14-20's notOnStatement flag. */
export type IssuedChequeActionInput = { date: string; reason?: string | null; notOnStatement?: boolean };

export type IssuedChequeQuery = { status?: IssuedChequeStatus; bankAccountId?: string; from?: string; to?: string; duePresent?: boolean };

/** A vendor as the pickers need it (`GET /vendors/paged` rows carry the whole master record). */
export type VendorOption = { id: string; nameEn: string; nameAr?: string | null; active: boolean; trn?: string | null };

export const vendorLookupApi = {
    /** Server-searched vendors, by name; `active` narrows to active (or inactive) suppliers. */
    search: (q: { q?: string; active?: boolean; size?: number }) =>
        apiGet<Page<VendorOption>>(`/vendors/paged${qs({ q: q.q || undefined, active: q.active, page: 0, size: q.size ?? 20 })}`),
};

export const issuedChequesApi = {
    list: (q: IssuedChequeQuery) => apiGet<IssuedCheque[]>(`/finance/issued-cheques${qs(q)}`),
    /** Scale follow-up: the register a page at a time, in cheque-date order (`list` is unbounded). */
    paged: (q: IssuedChequeQuery & { page?: number; size?: number }) =>
        apiGet<Page<IssuedCheque>>(`/finance/issued-cheques/paged${qs(q)}`),
    summary: () => apiGet<IssuedChequeSummary>("/finance/issued-cheques/summary"),
    present: (id: string, body: IssuedChequeActionInput) => apiSend<IssuedCheque>("POST", `/finance/issued-cheques/${id}/present`, body),
    cancel: (id: string, date: string, reason: string) =>
        apiSend<IssuedCheque>("POST", `/finance/issued-cheques/${id}/cancel`, { date, reason }),
    unpresent: (id: string, date: string, reason: string) =>
        apiSend<IssuedCheque>("POST", `/finance/issued-cheques/${id}/unpresent`, { date, reason }),
    createOpening: (body: { vendorId: string; bankAccountId: string; chequeNumber: string; chequeDate: string; amount: number }) =>
        apiSend<IssuedCheque>("POST", "/finance/issued-cheques/opening", body),
    removeOpening: (id: string) => apiSend<void>("DELETE", `/finance/issued-cheques/${id}`),
};

/** Exactly what a preview showed, as the post expects it. */
export function approvedFrom(p: RunPreview): PostRunRequest {
    return {
        vendors: p.vendors.map(v => ({
            vendorId: v.vendorId, netPayment: v.netPayment, advanceApplied: v.advanceApplied, chequeNumber: v.chequeNumber,
            items: v.items.map(i => ({ itemId: i.itemId, paid: i.paid })),
        })),
    };
}

/** Rows grouped by vendor, in first-seen order. */
export function groupByVendor<T extends { vendorId: string }>(rows: T[]): Map<string, T[]> {
    const out = new Map<string, T[]>();
    for (const r of rows) out.set(r.vendorId, [...(out.get(r.vendorId) ?? []), r]);
    return out;
}
