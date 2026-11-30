import type { RenterCheque } from "@/lib/api/leasing";

/**
 * What a payment is called on the tenant portal: the row's own narration
 * ("Rent 3 of 4", "Security deposit", "Parking fee") when it has one, the
 * numbered fallback ("Cheque 5") otherwise. Client demo feedback, 27 Nov:
 * "Cheque 5" tells the tenant nothing about what the money is for.
 */
export function paymentLabel(
    row: Pick<RenterCheque, "narration" | "installmentNumber">,
    fallback: (n: number) => string,
): string {
    const narration = row.narration?.trim();
    return narration ? narration : fallback(row.installmentNumber);
}

/**
 * Coming payments the tenant has not paid yet and that are not due now: still
 * on the register (REGISTERED) or in an online checkout (ONLINE_PENDING).
 * A DEPOSITED cheque is already handed over (it stays in the history list),
 * and a row owed right now is in the "Due now" list, so neither repeats here.
 * Soonest first; the instalment number breaks a same-day tie.
 */
export function upcomingPayments(rows: RenterCheque[], owedNow: (r: RenterCheque) => boolean): RenterCheque[] {
    return rows
        .filter(r => (r.status === "REGISTERED" || r.status === "ONLINE_PENDING") && !owedNow(r))
        .sort((a, b) => a.dueDate.localeCompare(b.dueDate)
            || ((a.installmentNumber ?? 0) - (b.installmentNumber ?? 0)));
}
