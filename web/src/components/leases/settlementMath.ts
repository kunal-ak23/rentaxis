/**
 * The one figure the settlement screen has to be able to compute for itself.
 *
 * `SettlementStatementDTO.netRefund` is derived from the lines that are
 * **stored**, so the moment a line is typed the server's figure is describing
 * a different document than the one on screen. Everything else on the
 * statement comes from the ledger and does not move as lines are edited, so
 * the recomputation is exactly `SettlementService.buildStatement`:290-293:
 *
 *     netRefund = depositApplied − receivableBalance − Σdeductions − Σdeduction VAT + Σadditions
 *
 * where `depositApplied` is `depositsHeld` only when the user chose to apply the
 * deposit (plan A7) and 0 otherwise.
 *
 * `>0` the landlord pays out, `<0` the renter still owes. Nothing else is
 * netted here — not the outstanding penalties (already inside
 * `receivableBalance`) and not the outstanding instruments (deliberately not
 * netted at all; see `OutstandingInstrumentDTO`).
 */

import type {
    AdditionCategory,
    DeductionAttachment,
    DeductionCategory,
    SettlementLineType,
    SettlementStatement,
    SaveSettlementLine,
    UnearnedFeeRefund,
} from "@/lib/api/leasing";

/** One editable row of the settlement grid. */
export type SettlementRow = {
    /** Stable across inserts and removals so React does not re-key the grid. */
    key: number;
    id?: string | null;
    type: SettlementLineType;
    category: DeductionCategory | AdditionCategory;
    description: string;
    amount: number;
    /** Override the leaf; null means "let the category resolve it". */
    accountId: string | null;
    accountName?: string | null;
    autoCalculated: boolean;
    /** Changeset 234: placed by an approved move-out case; read-only on the grid. */
    moveOutCaseId?: string | null;
    attachments: DeductionAttachment[];
    /**
     * F14-37/F14-61: the VAT a stored recharge line carries on top of `amount`
     * (net). Used as-is on a FINALIZED settlement; a draft re-prices it with
     * `lineVatOf` so an unsaved line shows its VAT too.
     */
    vatAmount: number;
};

/** F14-61: the statement's VAT rule — `SettlementService.deductionVat`. */
export type VatRule = { vatRate?: number | null; vatableCategories?: DeductionCategory[] | null };

/** F14-61: VAT on one deduction row, half-up to the fils, exactly as the server prices it. */
export function lineVatOf(row: Pick<SettlementRow, "type" | "category" | "amount">, rule: VatRule | null | undefined): number {
    const rate = rule?.vatRate ?? 0;
    if (row.type !== "DEDUCTION" || !rate || !(rule?.vatableCategories ?? []).includes(row.category as DeductionCategory)) {
        return 0;
    }
    return vatFilsOf(row.amount || 0, rate) / 100;
}

/**
 * F14-61 R1 (P2-1): VAT in whole fils, rounded HALF_UP exactly as
 * `amount.multiply(RATE).setScale(2, HALF_UP)` does in Java. Floating-point
 * `round2(amount * rate)` rounds 2.6 % of half-fil cases down (80.30 → 4.01,
 * the server books 4.02), so the product is taken in integers: the amount in
 * fils times the rate in basis points, then half-up division by 10,000.
 */
export function vatFilsOf(amount: number, rate: number): number {
    const fils = Math.round(Math.abs(amount) * 100);
    const bp = Math.round(rate * 10000);
    const vat = Math.floor((fils * bp + 5000) / 10000);
    return amount < 0 ? -vat : vat;
}

/** F14-61: the rows with each deduction's VAT re-priced by the rule (a draft's live view). */
export function withLineVat(rows: SettlementRow[], rule: VatRule | null | undefined): SettlementRow[] {
    return rows.map(r => ({ ...r, vatAmount: lineVatOf(r, rule) }));
}

/** Half-up to the fils — the server's `money(...)` scale. */
export function round2(n: number): number {
    if (!Number.isFinite(n)) return 0;
    return Math.round((n + Number.EPSILON) * 100) / 100;
}

export function totalOf(rows: SettlementRow[], type: SettlementLineType): number {
    return round2(rows.filter(r => r.type === type).reduce((s, r) => s + (r.amount || 0), 0));
}

/** F14-37/F14-61: Σ of the deduction rows' VAT — "VAT on recharges", on top of `totalOf(rows, "DEDUCTION")`. */
export function totalVatOf(rows: SettlementRow[]): number {
    return round2(rows.filter(r => r.type === "DEDUCTION").reduce((s, r) => s + (r.vatAmount || 0), 0));
}

/**
 * Plan A7: what the tenant owes before any deposit — the receivable plus the
 * deductions (with their VAT) less the additions. `>0` the tenant owes.
 */
export function balanceBeforeDepositOf(statement: SettlementStatement, rows: SettlementRow[]): number {
    return round2(
        statement.receivableBalance
        + totalOf(rows, "DEDUCTION")
        + totalVatOf(withLineVat(rows, statement))
        - totalOf(rows, "ADDITION"),
    );
}

/**
 * The net, as the server draws it: the deposit counts only when the user chose to
 * apply it (plan A7; default off — the deposit is then refunded on its own).
 */
export function netRefundOf(
    statement: SettlementStatement,
    rows: SettlementRow[],
    applyDeposit: boolean = statement.depositApplied ?? false,
): number {
    return round2((applyDeposit ? statement.depositsHeld : 0) - balanceBeforeDepositOf(statement, rows));
}

/**
 * Client answer #15: the deposit a termination may forfeit — what is left of it after the
 * balance (deductions first), never a credit beyond the deposit (rent paid ahead stays the
 * tenant's). `SettlementService.buildStatement`'s `forfeitable`. 0 unless the contract was terminated.
 */
export function forfeitableOf(statement: SettlementStatement, rows: SettlementRow[]): number {
    if (!statement.forfeitAllowed) return 0;
    const deposit = statement.depositsHeld;
    return round2(Math.min(Math.max(deposit - balanceBeforeDepositOf(statement, rows), 0), deposit));
}

/** #15: what is forfeited — only with the deposit applied; `amount` null means all of the remainder. */
export function forfeitedOf(forfeitable: number, forfeit: boolean, applyDeposit: boolean, amount: number | null): number {
    if (!forfeit || !applyDeposit) return 0;
    return round2(amount == null ? forfeitable : Math.min(amount, forfeitable));
}

/** Plan A7: what finalise makes refundable — a positive net plus a deposit that was not applied. */
export function refundPayableOf(netRefund: number, depositsHeld: number, applyDeposit: boolean): number {
    return round2(Math.max(netRefund, 0) + (applyDeposit ? 0 : depositsHeld));
}

/**
 * The grid as `SaveSettlementDTO` wants it: the whole thing on every save,
 * never a diff — an omitted draft row is a deleted one.
 *
 * A zero-amount row is dropped rather than sent: `@DecimalMin("0.00")` would
 * accept it, and a settlement line for nothing is a line somebody forgot to
 * fill in.
 */
export function toSaveLines(rows: SettlementRow[]): SaveSettlementLine[] {
    return rows
        .filter(r => (r.amount || 0) > 0)
        .map(r =>
            r.type === "ADDITION"
                ? {
                    id: r.id ?? undefined,
                    type: "ADDITION" as const,
                    additionCategory: r.category as AdditionCategory,
                    description: r.description || null,
                    amount: r.amount,
                    autoCalculated: r.autoCalculated,
                    accountId: r.accountId,
                }
                : {
                    id: r.id ?? undefined,
                    type: "DEDUCTION" as const,
                    category: r.category as DeductionCategory,
                    description: r.description || null,
                    amount: r.amount,
                    autoCalculated: r.autoCalculated,
                    accountId: r.accountId,
                },
        );
}

/**
 * Review P3-1: the offers merged per income leaf. One leaf carries one refund row, so two
 * fees on it are one line: their names joined, days shown only when they agree, amounts added.
 */
export function groupFeeRefunds(offers: UnearnedFeeRefund[]): UnearnedFeeRefund[] {
    const byAccount = new Map<string, UnearnedFeeRefund>();
    for (const o of offers) {
        const seen = byAccount.get(o.accountId);
        if (!seen) { byAccount.set(o.accountId, { ...o }); continue; }
        const join = (a: string | null, b: string | null) => [a, b].filter(Boolean).join(" + ") || null;
        byAccount.set(o.accountId, {
            ...seen,
            chargeTypeName: join(seen.chargeTypeName, o.chargeTypeName),
            chargeTypeNameAr: join(seen.chargeTypeNameAr ?? seen.chargeTypeName, o.chargeTypeNameAr ?? o.chargeTypeName),
            unearnedDays: seen.unearnedDays === o.unearnedDays ? seen.unearnedDays : Math.max(seen.unearnedDays, o.unearnedDays),
            days: seen.days === o.days ? seen.days : Math.max(seen.days, o.days),
            amount: Math.round((seen.amount + o.amount) * 100) / 100,
        });
    }
    return [...byAccount.values()];
}
