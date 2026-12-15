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
 * Every figure is the server's (`SettlementStatementDTO.TerminationFigures`); the card
 * only adds them up, and the sum is the server's `receivableBalance` by construction:
 * earned + charges − collected − held = the tenant's account (+ve due, −ve refundable).
 * The deposit held sits on top of that, before any deduction the draft adds below.
 */
export default function TerminationFiguresCard({ figures, receivableBalance, depositsHeld }: {
    figures: TerminationFigures;
    receivableBalance: number;
    depositsHeld: number;
}) {
    const t = useTranslations("Settlement");
    const locale = useLocale();
    const net = Math.round((depositsHeld - receivableBalance) * 100) / 100;

    return (
        <section
            data-testid="settlement-termination-figures"
            className="bg-surface border border-border rounded-xl p-4 space-y-3"
        >
            <h3 className="text-xs font-semibold text-muted uppercase tracking-wider">{t("figuresTitle")}</h3>
            <dl className="text-xs space-y-1.5">
                <Line label={t("figuresContractRent", { days: figures.termDays })}
                    value={fmtAmount(figures.contractRent)} testId="tf-contract-rent" />
                <Line label={t("figuresAdvanceReversed")} value={fmtAmount(figures.advanceReversed)}
                    testId="tf-advance-reversed" />
                {figures.pdcsReturnedCount > 0 && (
                    <Line label={t("figuresPdcsReturned", { count: figures.pdcsReturnedCount })}
                        value={fmtAmount(figures.pdcsReturned)} testId="tf-pdcs-returned" />
                )}
            </dl>
            <dl className="text-xs space-y-1.5 border-t border-border pt-3">
                <Line
                    label={t("figuresEarned", {
                        date: fmtIsoDate(figures.terminationDate, locale),
                        occupied: figures.daysOccupied,
                        days: figures.termDays,
                    })}
                    value={fmtAmount(figures.earnedToTermination)}
                    testId="tf-earned"
                />
                <Line label={t("figuresOtherCharges")} value={`+ ${fmtAmount(figures.otherCharges)}`}
                    testId="tf-other-charges" />
                <Line label={t("figuresCollected")} value={`− ${fmtAmount(figures.collected)}`}
                    testId="tf-collected" />
                {figures.stillHeld !== 0 && (
                    <Line label={t("figuresStillHeld")} value={`− ${fmtAmount(figures.stillHeld)}`}
                        testId="tf-still-held" />
                )}
                <Line
                    label={`${t("figuresTenantAccount")}: ${receivableBalance > 0 ? t("figuresDue") : t("figuresRefundable")}`}
                    value={fmtAmount(Math.abs(receivableBalance))}
                    testId="tf-tenant-account"
                    strong
                    tone={receivableBalance > 0 ? "error" : "success"}
                />
                <Line label={t("figuresDepositHeld")} value={fmtAmount(depositsHeld)} testId="tf-deposit" />
                <Line
                    label={net >= 0 ? t("figuresNetRefundable") : t("figuresNetDue")}
                    value={fmtAmount(Math.abs(net))}
                    testId="tf-net"
                    strong
                    tone={net >= 0 ? "success" : "error"}
                />
            </dl>
            <p className="text-[10px] text-muted">{t("figuresHint")}</p>
        </section>
    );
}

function Line({ label, value, testId, strong, tone }: {
    label: string;
    value: string;
    testId: string;
    strong?: boolean;
    tone?: "error" | "success";
}) {
    return (
        <div className="flex items-baseline justify-between gap-4">
            <dt className={cn("text-muted", strong && "font-semibold text-foreground")}>{label}</dt>
            <dd
                data-testid={testId}
                dir="ltr"
                className={cn(
                    "tabular-nums",
                    strong && "font-bold",
                    tone === "error" && "text-error",
                    tone === "success" && "text-success",
                )}
            >
                {value}
            </dd>
        </div>
    );
}
