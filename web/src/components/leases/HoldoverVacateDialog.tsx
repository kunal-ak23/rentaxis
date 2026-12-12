"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "./LeaseDialog";
import { ApiError, leaseApi, type HoldoverVacatePreview, type LeaseDetail } from "@/lib/api/leasing";
import { fmtAmount } from "@/lib/api/ledger";
import { serverText } from "@/components/finance/bankrec/serverText";
import { formatDate } from "@/lib/format";
import { MoneyTextInput, moneyTextInvalid } from "@/components/ui/NumberInput";
import { moneyValueOrNull } from "@/lib/money";

/**
 * A lease on hold whose renter turned out to have left (holdover, Nov 2026). The
 * user enters the move-out date; the server prices the held-over days at the old
 * day rate, month by month, and on confirm charges them as use and occupation —
 * dated today, so nothing lands in a closed month — then expires the lease and
 * releases the unit.
 *
 * Client answer #14 (11 Dec 2026): the rent the day rate came from is shown beside the
 * figures, and the amount is editable, prefilled with the computed one. A changed amount
 * needs a reason and is not charged at once: it waits for another admin or accountant to
 * approve it on the contract's charges list.
 */
type Props = {
    open: boolean;
    lease: Pick<LeaseDetail, "id" | "endDate">;
    today: string;
    onClose: () => void;
    onDone: () => void;
};

export default function HoldoverVacateDialog({ open, lease, today, onClose, onDone }: Props) {
    const t = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const [movedOutOn, setMovedOutOn] = useState(today);
    const [preview, setPreview] = useState<HoldoverVacatePreview | null>(null);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    /** #14: the amount to charge, as typed; "" until the preview prefills it. */
    const [amountText, setAmountText] = useState("");
    const [reason, setReason] = useState("");

    useEffect(() => {
        if (!open) {
            setPreview(null);
            setError(null);
            setMovedOutOn(today);
            setAmountText("");
            setReason("");
            return;
        }
        if (!movedOutOn) return;
        let cancelled = false;
        setError(null);
        leaseApi
            .holdoverVacatePreview(lease.id, movedOutOn)
            .then(res => {
                if (cancelled) return;
                setPreview(res);
                // A new move-out date re-prices: the amount starts again from the computed one.
                setAmountText(res.amount.toFixed(2));
            })
            .catch((e: unknown) => {
                if (cancelled) return;
                setPreview(null);
                setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("holdover.failed"));
            });
        return () => { cancelled = true; };
    }, [open, lease.id, movedOutOn, today, t, tCommon]);

    const typed = moneyValueOrNull(amountText);
    const amountInvalid = amountText.trim() === "" || moneyTextInvalid(amountText) || typed == null || typed <= 0;
    const changed = !!preview && typed != null && Math.round(typed * 100) !== Math.round(preview.amount * 100);
    const needsReason = changed && !reason.trim();

    const confirm = async () => {
        if (!preview || (amountInvalid && preview.amount > 0) || needsReason) return;
        setBusy(true);
        setError(null);
        try {
            if (changed && typed != null) {
                await leaseApi.holdoverVacate(lease.id, movedOutOn, preview.amount, typed, reason.trim());
            } else {
                await leaseApi.holdoverVacate(lease.id, movedOutOn, preview.amount);
            }
            onDone();
        } catch (e) {
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("holdover.failed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("holdover.vacateTitle")}
            onClose={onClose}
            onConfirm={confirm}
            confirmText={changed ? t("holdover.vacateConfirmForApproval") : t("holdover.vacateConfirm")}
            cancelText={t("cancel")}
            confirmDisabled={!preview || (amountInvalid && (preview?.amount ?? 0) > 0) || needsReason}
            busy={busy}
            confirmTestId="holdover-vacate-confirm"
        >
            <div data-testid="holdover-vacate" className="space-y-3 text-xs">
                <p className="text-muted">{t("holdover.vacateHelp", { date: formatDate(lease.endDate) })}</p>
                <label className="flex flex-col gap-1">
                    <span className="text-muted">{t("holdover.movedOutOn")}</span>
                    <input
                        type="date"
                        data-testid="holdover-moved-out-on"
                        className="rounded-lg border border-border bg-input px-2 py-1"
                        value={movedOutOn}
                        min={lease.endDate}
                        max={today}
                        onChange={e => setMovedOutOn(e.target.value)}
                    />
                </label>
                {preview && (
                    <div className="rounded-xl border border-border bg-input/30 px-3 py-2.5 space-y-1.5">
                        <dl className="grid grid-cols-2 gap-x-3 gap-y-1" data-testid="holdover-basis">
                            <dt className="text-muted">{t("holdover.basisRent")}</dt>
                            <dd className="text-end tabular-nums" data-testid="holdover-basis-rent">
                                <bdi dir="ltr">{fmtAmount(preview.basisRent)}</bdi>
                                {preview.basisRentFrom && preview.basisRentTo && (
                                    <span className="block text-[10px] text-muted">
                                        <bdi dir="ltr">{formatDate(preview.basisRentFrom)} – {formatDate(preview.basisRentTo)}</bdi>
                                    </span>
                                )}
                            </dd>
                            <dt className="text-muted">{t("holdover.basisDayRate")}</dt>
                            <dd className="text-end tabular-nums" data-testid="holdover-basis-rate"><bdi dir="ltr">{fmtAmount(preview.dayRate)}</bdi></dd>
                            <dt className="text-muted">{t("holdover.basisDays")}</dt>
                            <dd className="text-end tabular-nums" data-testid="holdover-basis-days">{preview.days}</dd>
                        </dl>
                        <p className="text-muted">
                            {t("holdover.days", { days: preview.days, rate: fmtAmount(preview.dayRate) })}
                        </p>
                        <ul className="space-y-0.5" data-testid="holdover-months">
                            {preview.months.map(m => (
                                <li key={m.month} className="flex gap-2">
                                    <bdi dir="ltr">{m.month}</bdi>
                                    <span className="text-muted">{t("holdover.monthDays", { days: m.days })}</span>
                                    <span className="ms-auto tabular-nums"><bdi dir="ltr">{fmtAmount(m.amount)}</bdi></span>
                                </li>
                            ))}
                        </ul>
                        <div className="flex justify-between font-semibold border-t border-border pt-1.5">
                            <span>{t("holdover.computed")}</span>
                            <span className="tabular-nums" data-testid="holdover-total"><bdi dir="ltr">{fmtAmount(preview.amount)}</bdi></span>
                        </div>
                    </div>
                )}
                {preview && (
                    <label className="flex flex-col gap-1">
                        <span className="text-muted">{t("holdover.amountToCharge")}</span>
                        <MoneyTextInput
                            data-testid="holdover-amount"
                            className="rounded-lg border border-border bg-input px-2 py-1"
                            value={amountText}
                            onChange={setAmountText}
                        />
                        {amountText !== "" && amountInvalid && (
                            <span className="text-[10px] text-error" data-testid="holdover-amount-error">{t("holdover.amountInvalid")}</span>
                        )}
                    </label>
                )}
                {changed && (
                    <div className="space-y-1" data-testid="holdover-changed">
                        <label className="flex flex-col gap-1">
                            <span className="text-muted">{t("holdover.reason")} *</span>
                            <input
                                data-testid="holdover-reason"
                                className="rounded-lg border border-border bg-input px-2 py-1"
                                value={reason}
                                onChange={e => setReason(e.target.value)}
                            />
                        </label>
                        <p className="text-[11px] text-warning" data-testid="holdover-needs-approval">
                            {t("holdover.needsApproval", { computed: fmtAmount(preview?.amount ?? 0) })}
                        </p>
                    </div>
                )}
                {error && <p className="text-error" role="alert" data-testid="holdover-error">{error}</p>}
            </div>
        </LeaseDialog>
    );
}
