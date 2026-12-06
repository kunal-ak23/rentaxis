import type { LeaseLine } from "@/lib/api/leasing";

/**
 * A VAT-registered contract: its rent carries VAT, by the header flag or on a RENT line marked VAT.
 * The backend's `LeaseVat.isVatLease`, word for word, so a charge raised from the contract page and
 * from Accounting › Debit note offers (and posts) the same VAT.
 */
export function isVatLease(lease: { rentVatApplicable?: boolean | null; lines?: readonly Pick<LeaseLine, "vatApplicable" | "behaviour">[] | null }): boolean {
    if (lease.rentVatApplicable) return true;
    return (lease.lines ?? []).some(l => l.vatApplicable && l.behaviour === "RENT");
}
