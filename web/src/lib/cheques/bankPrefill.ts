import { throwIfNotOk } from "@/lib/api/facilities";

/**
 * Client ask (14 Dec 2026): on a cheque grid, the bank, routing number and account
 * number typed on the first cheque fill the cheques after it, which stay editable.
 * About one renter in ten pays some cheques from another account, so a row the user
 * has changed is never overwritten. And the renter's last-used details are offered
 * on their next contract or charge.
 */

/** The three fields that travel together: the drawer's bank and its MICR line. */
export const BANK_FIELDS = ["payeeBank", "routingNumber", "draweeAccountNo"] as const;
export type BankField = (typeof BANK_FIELDS)[number];

export type BankDetails = { payeeBank?: string | null; routingNumber?: string | null; draweeAccountNo?: string | null };

/** Rows that can carry bank details. Only a cheque (PDC, or no mode yet) has a MICR line. */
type BankRow = BankDetails & { mode?: string | null };

const blank = (v: string | null | undefined) => v == null || v.trim() === "";
const carriesMicr = (row: BankRow) => (row.mode ?? "PDC") === "PDC";

/**
 * The first row's edit, followed by every later cheque that still shows what the
 * first row showed before the edit (or nothing). A row whose value differs was typed
 * on its own and keeps it.
 *
 * @param rows   the grid before the edit
 * @param index  the row being edited
 * @param patch  the fields being set on it
 * @param mayFill which later rows may be filled (a draft grid: its DRAFT rows only)
 * @returns the grid after the edit, as new row objects where anything changed
 */
export function applyWithBankPrefill<R extends BankRow>(rows: readonly R[], index: number, patch: Partial<R>,
                                                         mayFill: (row: R) => boolean = () => true): R[] {
    const next = rows.map((r, i) => (i === index ? { ...r, ...patch } : r));
    if (index !== 0) return next;
    const touched = BANK_FIELDS.filter(f => f in patch);
    if (touched.length === 0) return next;
    const before = rows[0];
    return next.map((r, i) => {
        if (i === 0) return r;
        if (!carriesMicr(r) || !mayFill(r)) return r;
        let out: R = r;
        for (const f of touched) {
            const current = r[f];
            if (blank(current) || (current ?? "") === (before[f] ?? "")) {
                if (out === r) out = { ...r };
                (out as BankDetails)[f] = (patch as BankDetails)[f] ?? null;
            }
        }
        return out;
    });
}

/** A new cheque row's bank details, copied from the first row. A cash or transfer row gets none. */
export function bankDetailsFrom(first: BankRow | undefined, forRow: BankRow = {}): BankDetails {
    if (!first || !carriesMicr(forRow)) return {};
    const out: BankDetails = {};
    for (const f of BANK_FIELDS) if (!blank(first[f])) out[f] = first[f];
    return out;
}

/** True when no cheque row has any bank detail typed: the moment to offer the last-used ones. */
export function noBankDetailsTyped(rows: readonly BankRow[]): boolean {
    return rows.filter(carriesMicr).every(r => BANK_FIELDS.every(f => blank(r[f])));
}

/** The offered details filled into every cheque row's empty bank fields; typed values are kept. */
export function fillEmptyBankDetails<R extends BankRow>(rows: readonly R[], details: BankDetails): R[] {
    return rows.map(r => {
        if (!carriesMicr(r)) return r;
        let out: R = r;
        for (const f of BANK_FIELDS) {
            if (blank(r[f]) && !blank(details[f])) {
                if (out === r) out = { ...r };
                (out as BankDetails)[f] = details[f];
            }
        }
        return out;
    });
}

/** GET /cheques/lease/{leaseId}/last-bank-details: 204 (null) when the renter has none on file. */
export type LastBankDetails = { payeeBank: string | null; routingNumber: string; draweeAccountNo: string; chequeDate: string | null };

export async function fetchLastBankDetails(leaseId: string, signal?: AbortSignal): Promise<LastBankDetails | null> {
    const res = await fetch(`/api/proxy/v1/cheques/lease/${encodeURIComponent(leaseId)}/last-bank-details`, { signal });
    if (res.status === 204) return null;
    await throwIfNotOk(res);
    return res.json();
}
