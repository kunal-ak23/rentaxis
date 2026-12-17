import { dueDateFrom } from "@/lib/api/payables";

/**
 * The vendor-first payment voucher (16 Dec meeting): the accountant picks the
 * supplier, ticks the open invoices being paid, and the payment amount follows
 * the ticks. A payment below the ticked total settles the ticked invoices oldest
 * first, the last one partly; a payment above it leaves the rest as an advance
 * on the supplier. Pure functions, so the form and its tests share one copy.
 *
 * Amounts are worked in fils so 0.1 + 0.2 never leaves a stray fil behind.
 */

/** The fields of an open item (`OpenItemDTO`) the fill needs, keyed by the form's panel key. */
export type PayableItem = {
    key: string;
    /** The supplier's invoice date (`coalesce(supplier_invoice_date, doc_date)` on the server). */
    invoiceDate: string;
    /** The GL (posting) date. */
    docDate: string;
    invoiceNumber: string | null;
    open: number;
    /**
     * The item's own due date, when it has one (`OpenItemDTO.dueDateSet`): a
     * PISR's stored due date or an opening item's imported one. Null when the
     * server's `dueDate` is only the supplier or posting date standing in.
     */
    ownDueDate?: string | null;
};

const fils = (n: number) => Math.round(n * 100);

/**
 * When an invoice falls due: its own due date when it has one (what the
 * payables aging uses), else the supplier's invoice date plus the vendor's
 * payment terms (30 days when unset, as `VoucherService.defaultDueDate` reads it).
 */
export function dueOn(invoiceDate: string, termsDays: number | null | undefined, ownDueDate?: string | null): string {
    return ownDueDate || dueDateFrom(invoiceDate, termsDays);
}

/** Due when `dueOn` is on or before the voucher's own date. ISO strings compare as dates. */
export function isDue(invoiceDate: string, termsDays: number | null | undefined, asOf: string,
                      ownDueDate?: string | null): boolean {
    if ((!invoiceDate && !ownDueDate) || !asOf) return false;
    return dueOn(invoiceDate, termsDays, ownDueDate) <= asOf;
}

/** Oldest first: the supplier's invoice date, then the GL date, then the invoice number. */
export function byInvoiceAge(a: PayableItem, b: PayableItem): number {
    return a.invoiceDate.localeCompare(b.invoiceDate)
        || a.docDate.localeCompare(b.docDate)
        || (a.invoiceNumber ?? "").localeCompare(b.invoiceNumber ?? "")
        || a.key.localeCompare(b.key);
}

/** The order the invoices are listed in: due ones first, then the oldest first. */
export function paymentOrder<T extends PayableItem>(items: T[], termsDays: number | null | undefined, asOf: string): T[] {
    return [...items].sort((a, b) =>
        Number(isDue(b.invoiceDate, termsDays, asOf, b.ownDueDate)) - Number(isDue(a.invoiceDate, termsDays, asOf, a.ownDueDate))
        || byInvoiceAge(a, b));
}

/** The open total of the ticked invoices. */
export function tickedTotal(items: PayableItem[], ticked: readonly string[]): number {
    const on = new Set(ticked);
    return items.reduce((s, i) => (on.has(i.key) ? s + fils(i.open) : s), 0) / 100;
}

/**
 * What the payment puts on each ticked invoice: oldest first, each up to its
 * open amount, until the amount runs out. Invoices that get nothing are left
 * out, so the result is exactly the allocations to send.
 */
export function allocateOldestFirst(items: PayableItem[], ticked: readonly string[], amount: number): Record<string, number> {
    const on = new Set(ticked);
    let left = fils(amount);
    const out: Record<string, number> = {};
    for (const i of items.filter(x => on.has(x.key)).sort(byInvoiceAge)) {
        if (left <= 0) break;
        const take = Math.min(left, fils(i.open));
        if (take > 0) {
            out[i.key] = take / 100;
            left -= take;
        }
    }
    return out;
}

/** What the payment leaves unallocated: an advance on the supplier. Never negative. */
export function advanceOf(amount: number, allocated: number): number {
    return Math.max(fils(amount) - fils(allocated), 0) / 100;
}
