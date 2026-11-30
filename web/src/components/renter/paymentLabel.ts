import type { RenterCheque } from "@/lib/api/leasing";

/** The numbered fallbacks: "Cheque {n}" for a post-dated cheque, "Payment {n}" for any other mode. */
export type PaymentLabelFallback = {
    cheque: (n: number) => string;
    payment: (n: number) => string;
};

/**
 * What a payment is called on the tenant portal: the row's own narration
 * (e.g. "Rent - 1st Installment", "Parking fee") when it has one, otherwise
 * a numbered fallback that says "Cheque" only for a PDC row; a transfer,
 * cash or online instalment is not a cheque. Client demo feedback, 27 Nov:
 * "Cheque 5" tells the tenant nothing about what the money is for.
 */
export function paymentLabel(
    row: Pick<RenterCheque, "narration" | "installmentNumber" | "mode">,
    fallback: PaymentLabelFallback,
): string {
    const narration = row.narration?.trim();
    if (narration) return narration;
    return row.mode === "PDC" ? fallback.cheque(row.installmentNumber) : fallback.payment(row.installmentNumber);
}

/**
 * Coming payments the tenant has not paid yet and that are not due now: still
 * on the register (REGISTERED) or in an online checkout (ONLINE_PENDING), and
 * neither owed right now nor flagged due by the server. The `!due` check keeps
 * a past-dated row with nothing payable (so not "owed now") out of the list.
 * A DEPOSITED cheque is already handed over (it stays in the history list),
 * and a row owed right now is in the "Due now" list, so neither repeats here.
 * Soonest first; the instalment number breaks a same-day tie.
 */
export function upcomingPayments(rows: RenterCheque[], owedNow: (r: RenterCheque) => boolean): RenterCheque[] {
    return rows
        .filter(r => (r.status === "REGISTERED" || r.status === "ONLINE_PENDING") && !r.due && !owedNow(r))
        .sort((a, b) => a.dueDate.localeCompare(b.dueDate)
            || ((a.installmentNumber ?? 0) - (b.installmentNumber ?? 0)));
}
