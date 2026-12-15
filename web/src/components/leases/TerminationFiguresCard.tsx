"use client";

import { useLocale, useTranslations } from "next-intl";
import { cn } from "@/lib/utils";
import { fmtAmount } from "@/lib/api/ledger";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import type { TerminationFigures } from "@/lib/api/leasing";

/**
 * Client feedback, 14 Dec 2026: a terminated contract's settlement figures, laid out
 * the way the client checks them by hand.
 *
 * Every figure is the server's (`SettlementStatementDTO.TerminationFigures`), each read
 * from the ledger on its own; only "adjustments" is what is left over (credit notes,
 * write-offs, receipts off the register), and it has its own line (review #550):
 *
 *   earned + charges − fees reversed + VAT charged − VAT reversed − collected − held
 *     + adjustments = the tenant's account (+ve due, −ve refundable)
 *
 * The deposit held sits on top of that, before any deduction the draft adds below.
 * A FINALIZED settlement passes the figures it was finalised with, not the live ones.
 */
export default function TerminationFiguresCard({ figures }: { figures: TerminationFigures }) {
    const t = useTranslations("Settlement");
    const locale = useLocale();
    const account = figures.tenantAccount;
    const net = Math.round((figures.depositHeld - account) * 100) / 100;

    return (
        <section
            data-testid="settlement-termination-figures"
            className="bg-surface border border-border rounded-xl p-4 space-y-3"
        >
            <h3 className="text-xs font-semibold text-muted uppercase tracking-wider">{t("figuresTitle")}</h3>
            <dl className="text-xs space-y-1.5">
                <Line label={t("figuresContractRent", { days: figures.termDays })}
                    amount={figures.contractRent} testId="tf-contract-rent" />
                <Line label={t("figuresAdvanceReversed")} amount={figures.advanceReversed}
                    testId="tf-advance-reversed" />
                {figures.pdcsReturnedCount > 0 && (
                    <Line label={t("figuresPdcsReturned", { count: figures.pdcsReturnedCount })}
                        amount={figures.pdcsReturned} testId="tf-pdcs-returned" />
                )}
            </dl>
            <dl className="text-xs space-y-1.5 border-t border-border pt-3">
                <Line
                    label={t("figuresEarned", {
                        date: fmtIsoDate(figures.terminationDate, locale),
                        occupied: figures.daysOccupied,
                        days: figures.termDays,
                    })}
                    amount={figures.earnedToTermination}
                    testId="tf-earned"
                />
                <Line label={t("figuresCharges")} amount={figures.charges} sign={1} testId="tf-charges" />
                {figures.feesReversed !== 0 && (
                    <Line label={t("figuresFeesReversed")} amount={figures.feesReversed} sign={-1}
                        testId="tf-fees-reversed" />
                )}
                {figures.vatCharged !== 0 && (
                    <Line label={t("figuresVatCharged")} amount={figures.vatCharged} sign={1}
                        testId="tf-vat-charged" />
                )}
                {figures.vatReversed !== 0 && (
                    <Line label={t("figuresVatReversed")} amount={figures.vatReversed} sign={-1}
                        testId="tf-vat-reversed" />
                )}
                <Line label={t("figuresCollected")} amount={figures.collected} sign={-1} testId="tf-collected" />
                {figures.stillHeld !== 0 && (
                    <Line label={t("figuresStillHeld")} amount={figures.stillHeld} sign={-1}
                        testId="tf-still-held" />
                )}
                {figures.adjustments !== 0 && (
                    <Line label={t("figuresAdjustments")} amount={figures.adjustments} sign={1}
                        testId="tf-adjustments" />
                )}
                <Line
                    label={`${t("figuresTenantAccount")}: ${account > 0 ? t("figuresDue") : t("figuresRefundable")}`}
                    amount={Math.abs(account)}
                    testId="tf-tenant-account"
                    strong
                    tone={account > 0 ? "error" : "success"}
                />
                <Line label={t("figuresDepositHeld")} amount={figures.depositHeld} testId="tf-deposit" />
                <Line
                    label={net >= 0 ? t("figuresNetRefundable") : t("figuresNetDue")}
                    amount={Math.abs(net)}
                    testId="tf-net"
                    strong
                    tone={net >= 0 ? "success" : "error"}
                />
            </dl>
            <p className="text-[10px] text-muted">{t("figuresHint")}</p>
        </section>
    );
}

/**
 * One figure. With `sign`, the line is a term of the sum: its effect is sign × amount,
 * and the "+" / "−" shown is the sign of that effect, so a negative adjustment reads
 * "− 500.00", never "+ -500.00". The amount and its sign are one LTR run inside `<bdi>`,
 * so an Arabic page does not move the minus to the other end.
 */
function Line({ label, amount, sign, testId, strong, tone }: {
    label: string;
    amount: number;
    sign?: 1 | -1;
    testId: string;
    strong?: boolean;
    tone?: "error" | "success";
}) {
    const effect = sign === undefined ? amount : sign * amount;
    const prefix = sign === undefined ? (amount < 0 ? "− " : "") : effect < 0 ? "− " : "+ ";
    return (
        <div className="flex items-baseline justify-between gap-4">
            <dt className={cn("text-muted", strong && "font-semibold text-foreground")}>{label}</dt>
            <dd
                data-testid={testId}
                className={cn(
                    "tabular-nums",
                    strong && "font-bold",
                    tone === "error" && "text-error",
                    tone === "success" && "text-success",
                )}
            >
                <bdi dir="ltr">{`${prefix}${fmtAmount(Math.abs(effect))}`}</bdi>
            </dd>
        </div>
    );
}
