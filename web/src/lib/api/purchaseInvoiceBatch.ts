import { apiGet, qs } from "@/lib/api/ledger";
import { throwIfNotOk } from "@/lib/api/facilities";

/**
 * Batch purchase invoice booking and the vendor default expense account
 * (changeset 229). Types read off `api/dto/voucher/PurchaseInvoiceBatchDTO.java`,
 * `api/PurchaseInvoiceBatchController.java` and `VendorService.DefaultExpense`.
 */

const BASE = "/api/proxy/v1";

/** The most rows one batch takes (`PurchaseInvoiceBatchService.MAX_ROWS`). */
export const MAX_BATCH_ROWS = 200;

/** One supplier invoice. `glDate` null: the invoice date. `propertyId`, or `commonPropertyIds` (2+, equal shares). */
export type BatchRowInput = {
    vendorId: string | null;
    invoiceNumber: string;
    invoiceDate: string | null;
    glDate: string | null;
    propertyId: string | null;
    commonPropertyIds: string[] | null;
    accountId: string | null;
    net: number | null;
    vatRate: number;
    vatAmount?: number | null;
    description: string | null;
};

/** `row` is the 0-based index into the request's rows; `code`/`args` translate it (`Common.errors.<code>`). */
export type BatchRowError = {
    row: number;
    field: string | null;
    code: string | null;
    message: string;
    args: Record<string, unknown> | null;
};

export type PostedInvoice = { row: number; voucherId: string; voucherNumber: string; gross: number };

export type BatchResponse = { valid: boolean; errors: BatchRowError[]; posted: PostedInvoice[] };

/** `VendorService.DefaultExpense`: every field null when the vendor has no default for that line. */
export type DefaultExpense = { accountId: string | null; code: string | null; name: string | null };

/** A 422 from Post all answers with the row errors; read them rather than throwing. */
async function send(path: string, rows: BatchRowInput[]): Promise<BatchResponse> {
    const res = await fetch(`${BASE}${path}`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ rows }),
    });
    if (res.status === 422) return res.json();
    await throwIfNotOk(res);
    return res.json();
}

export const purchaseInvoiceBatchApi = {
    /** Every row's problems; nothing is written. */
    validate: (rows: BatchRowInput[]) => send("/finance/vouchers/purchase-invoice-batch/validate", rows),
    /** Posts every row as its own purchase invoice when all pass (201), else none (422 with the errors). */
    post: (rows: BatchRowInput[]) => send("/finance/vouchers/purchase-invoice-batch", rows),
};

/** `GET /vendors/{id}/default-expense-account`: the account a new line for this vendor starts on. */
export function vendorDefaultExpense(vendorId: string, opts: { propertyId?: string | null; common?: boolean } = {}) {
    return apiGet<DefaultExpense>(
        `/vendors/${vendorId}/default-expense-account${qs({ propertyId: opts.propertyId || undefined, common: opts.common ? true : undefined })}`,
    );
}

/** One line to prefill: its key, and the property it is on (or Common). */
export type PrefillTarget = { key: string; propertyId: string | null; common: boolean };

/**
 * The vendor's default expense account for each target, by key; a target with no
 * default is left out. One request per distinct property, not per line. A failed
 * lookup prefills nothing: the default is a convenience, never a blocker.
 */
export async function defaultExpenseFor(vendorId: string, targets: PrefillTarget[]): Promise<Record<string, string>> {
    const byPlace = new Map<string, Promise<DefaultExpense | null>>();
    const out: Record<string, string> = {};
    await Promise.all(
        targets.map(async t => {
            const place = t.common ? "common" : t.propertyId ?? "";
            if (!byPlace.has(place)) {
                byPlace.set(place, vendorDefaultExpense(vendorId, { propertyId: t.propertyId, common: t.common }).catch(() => null));
            }
            const d = await byPlace.get(place)!;
            if (d?.accountId) out[t.key] = d.accountId;
        }),
    );
    return out;
}
