"use client";

import { useTranslations } from "next-intl";
import { fmtAmount } from "@/lib/api/ledger";
import type { OpenItem } from "@/lib/api/payables";
import { formatDate } from "@/lib/format";
import { moneyInputError, parseMoneyInput } from "@/lib/money";
import { MoneyFieldError } from "@/components/ui/NumberInput";
import { advanceOf, dueOn, isDue, tickedTotal } from "@/lib/finance/vendorPayment";

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs text-foreground focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const th = "text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider";
const td = "px-4 py-2 text-xs";

type Item = OpenItem & { key: string; ownDueDate?: string | null };

/**
 * The vendor-first payment voucher's invoice panel (16 Dec meeting): every open
 * invoice of the vendor with a tick box, due ones first, then the oldest. The
 * ticks fill the amount paid; a lower amount settles the ticked invoices oldest
 * first (the last partly), a higher one leaves the rest as an advance on the
 * vendor. The header property only highlights its own invoices — the vendor's
 * others are never hidden.
 *
 * Presentational: `VoucherForm` owns the ticks, the amount and the allocations
 * (`lib/finance/vendorPayment.ts` works them out).
 */
export default function VendorPaymentPanel({
    items, ticked, allocations, termsDays, docDate, headerPropertyId, propertyName, vendorName, amount,
    onToggle, onAmount, onManual,
}: {
    items: Item[];
    ticked: string[];
    allocations: Record<string, number>;
    termsDays: number | null | undefined;
    docDate: string;
    headerPropertyId: string;
    propertyName: (id: string | null | undefined) => string;
    vendorName: string;
    /** The amount paid, as typed. */
    amount: string;
    onToggle: (key: string) => void;
    onAmount: (amount: string) => void;
    onManual: () => void;
}) {
    const t = useTranslations("Vouchers");
    const parsed = parseMoneyInput(amount);
    const paid = parsed.ok ? parsed.value ?? 0 : 0;
    const amountError = amount.trim() === "" ? null : moneyInputError(amount);
    const allocated = Object.values(allocations).reduce((s, a) => s + Math.round(a * 100), 0) / 100;
    const advance = advanceOf(paid, allocated);
    const tickedSum = tickedTotal(items, ticked);
    const label = (i: Item) => i.invoiceNumber ?? i.id;

    return (
        <div className="bg-surface border border-border rounded-xl shadow-sm overflow-hidden" data-testid="allocate-panel">
            <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3 border-b border-border">
                <div>
                    <h3 className="text-xs font-bold text-foreground">{t("payTitle")}</h3>
                    <p className="text-[10px] text-muted mt-0.5">
                        {headerPropertyId
                            ? t("payPropertyHint", { property: propertyName(headerPropertyId) })
                            : t("payHint")}
                    </p>
                </div>
                <button
                    type="button"
                    data-testid="bpv-manual-lines"
                    onClick={onManual}
                    className="text-xs font-semibold text-muted hover:text-foreground cursor-pointer"
                >
                    {t("bpvManualLines")}
                </button>
            </div>

            {items.length === 0 ? (
                <p className="px-5 py-4 text-xs text-muted" data-testid="allocate-empty">{t("noOpenItems")}</p>
            ) : (
                <div className="overflow-x-auto">
                    <table className="w-full">
                        <thead className="bg-input/60">
                            <tr>
                                <th className={`${th} w-10`}><span className="sr-only">{t("payTickColumn")}</span></th>
                                <th className={th}>{t("invoiceNumber")}</th>
                                <th className={th}>{t("supplierInvoiceDate")}</th>
                                <th className={th}>{t("glDate")}</th>
                                <th className={th}>{t("property")}</th>
                                <th className={`${th} text-end`}>{t("payGross")}</th>
                                <th className={`${th} text-end`}>{t("openAmount")}</th>
                                <th className={th}>{t("payStatus")}</th>
                                <th className={`${th} text-end`}>{t("payThisPayment")}</th>
                            </tr>
                        </thead>
                        <tbody className="divide-y divide-border">
                            {items.map(i => {
                                const on = ticked.includes(i.key);
                                const due = isDue(i.invoiceDate, termsDays, docDate, i.ownDueDate);
                                const dueDate = dueOn(i.invoiceDate, termsDays, i.ownDueDate);
                                const mine = !!headerPropertyId && i.propertyId === headerPropertyId;
                                const put = allocations[i.key] ?? 0;
                                const left = Math.round((i.open - put) * 100) / 100;
                                return (
                                    <tr
                                        key={i.key}
                                        data-testid={`pay-row-${label(i)}`}
                                        data-highlight={mine ? "true" : "false"}
                                        className={mine ? "bg-primary/5" : undefined}
                                    >
                                        <td className={td}>
                                            <input
                                                type="checkbox"
                                                data-testid={`pay-tick-${label(i)}`}
                                                aria-label={t("payTick", { invoice: label(i) })}
                                                checked={on}
                                                onChange={() => onToggle(i.key)}
                                                className="cursor-pointer"
                                            />
                                        </td>
                                        <td className={td}>
                                            <span className="font-semibold">{i.invoiceNumber}</span>
                                            <span className="block text-[10px] text-muted font-mono">
                                                {i.docNumber ?? t("openingItem")}
                                            </span>
                                        </td>
                                        <td className={td}><bdi dir="ltr">{formatDate(i.invoiceDate)}</bdi></td>
                                        <td className={td}><bdi dir="ltr">{formatDate(i.docDate)}</bdi></td>
                                        <td className={td}>{propertyName(i.propertyId) || "—"}</td>
                                        <td className={`${td} text-end tabular-nums`}><bdi dir="ltr">{fmtAmount(i.gross)}</bdi></td>
                                        <td className={`${td} text-end tabular-nums`}><bdi dir="ltr">{fmtAmount(i.open)}</bdi></td>
                                        <td className={td}>
                                            <span
                                                data-testid={`pay-due-${label(i)}`}
                                                data-due={due ? "true" : "false"}
                                                title={t("payDueOn", { date: formatDate(dueDate) })}
                                                className={`inline-block px-2 py-0.5 rounded-md border text-[10px] font-bold uppercase tracking-wider ${due
                                                    ? "bg-error/10 text-error border-error/30"
                                                    : "bg-input text-muted border-border"}`}
                                            >
                                                {due ? t("payDue") : t("payNotDue")}
                                            </span>
                                        </td>
                                        <td className={`${td} text-end tabular-nums`}>
                                            {on ? (
                                                <>
                                                    <bdi dir="ltr" data-testid={`pay-alloc-${label(i)}`} className="font-semibold">
                                                        {fmtAmount(put)}
                                                    </bdi>
                                                    {left > 0 && (
                                                        <span data-testid={`pay-left-${label(i)}`} className="block text-[10px] text-warning">
                                                            {t("payLeftOpen", { amount: fmtAmount(left) })}
                                                        </span>
                                                    )}
                                                </>
                                            ) : (
                                                <span className="text-muted">—</span>
                                            )}
                                        </td>
                                    </tr>
                                );
                            })}
                        </tbody>
                    </table>
                </div>
            )}

            <div className="flex flex-wrap items-end justify-end gap-6 px-5 py-3 border-t border-border text-xs" data-testid="allocate-summary">
                <span>{t("payTickedTotal")}: <bdi dir="ltr" className="font-semibold tabular-nums">{fmtAmount(tickedSum)}</bdi></span>
                <div className="w-44">
                    <label className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5" htmlFor="voucher-amount-paid">
                        {t("amountPaid")}
                    </label>
                    <input
                        id="voucher-amount-paid"
                        data-testid="amount-paid"
                        inputMode="decimal"
                        dir="ltr"
                        aria-invalid={amountError !== null}
                        className={`${field} text-end tabular-nums`}
                        value={amount}
                        onChange={e => onAmount(e.target.value)}
                    />
                    {amountError && <MoneyFieldError error={amountError} />}
                </div>
                <span>{t("allocatedTotal")}: <bdi dir="ltr" className="font-semibold tabular-nums">{fmtAmount(allocated)}</bdi></span>
            </div>
            {advance > 0 && (
                <p
                    role="status"
                    data-testid="pay-advance"
                    className="mx-5 mb-4 text-xs font-semibold text-primary bg-primary/10 border border-primary/20 rounded-lg px-3 py-2"
                >
                    {t("payAdvance", { amount: fmtAmount(advance), vendor: vendorName })}
                </p>
            )}
        </div>
    );
}
