"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "@/components/leases/LeaseDialog";
import { fmtAmount } from "@/lib/api/ledger";
import { businessTodayIso, isAfterBusinessToday } from "@/lib/businessDate";
import { ApiError, chequeApi, type Cheque } from "@/lib/api/leasing";
import { serverText } from "@/components/finance/bankrec/serverText";

/**
 * Plan A4: the ticked deposited cheques pulled back from the bank in one act —
 * the counterpart of {@link ClearBatchDialog} on the same Deposited selection.
 *
 * `POST /cheques/withdraw-batch` is all-or-nothing: a row that is not DEPOSITED
 * 400s the whole request with its cheque number in the message, shown verbatim.
 * Nothing posts; each row goes back to REGISTERED.
 */

type Props = {
    open: boolean;
    chequeIds: string[];
    total: number;
    onClose: () => void;
    onDone: (cheques: Cheque[]) => void;
};

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

export default function WithdrawBatchDialog({ open, chequeIds, total, onClose, onDone }: Props) {
    const t = useTranslations("Cheques");
    const tl = useTranslations("Leasing");
    const tCommon = useTranslations("Common");

    const [date, setDate] = useState(businessTodayIso());
    const [reason, setReason] = useState("");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    useEffect(() => {
        if (!open) return;
        setDate(businessTodayIso());
        setReason("");
        setError(null);
    }, [open]);

    const submit = async () => {
        setBusy(true);
        setError(null);
        try {
            const cheques = await chequeApi.withdrawBatch({ chequeIds, date, reason: reason.trim() || null });
            onDone(cheques);
        } catch (e) {
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("actionFailed"));
        } finally {
            setBusy(false);
        }
    };

    const future = isAfterBusinessToday(date);

    return (
        <LeaseDialog
            open={open}
            title={`${t("withdrawBatch")} (${chequeIds.length})`}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("withdrawBatch")}
            cancelText={tl("cancel")}
            busy={busy}
            confirmDisabled={chequeIds.length === 0 || !date || future}
            confirmTestId="withdraw-batch-confirm"
        >
            <div className="space-y-3">
                <p className="text-[12px] text-muted" data-testid="withdraw-batch-total">
                    {t("withdrawBatchSummary", { n: chequeIds.length, total: fmtAmount(total) })}
                </p>
                <div>
                    <label className={label} htmlFor="withdraw-batch-date">{t("withdrawalDate")}</label>
                    <input
                        id="withdraw-batch-date"
                        data-testid="withdraw-batch-date"
                        type="date"
                        className={field}
                        value={date}
                        max={businessTodayIso()}
                        aria-invalid={future}
                        onChange={e => setDate(e.target.value)}
                    />
                    {future && (
                        <p role="alert" className="mt-1 text-[11px] text-error" data-testid="withdraw-batch-date-error">
                            {t("dateAfterToday")}
                        </p>
                    )}
                </div>
                <div>
                    <label className={label} htmlFor="withdraw-batch-reason">{t("withdrawalReason")}</label>
                    <textarea
                        id="withdraw-batch-reason"
                        data-testid="withdraw-batch-reason"
                        rows={2}
                        className={field}
                        value={reason}
                        onChange={e => setReason(e.target.value)}
                    />
                </div>
                <p className="text-[10px] text-muted">{t("withdrawBatchHint")}</p>
                {error && (
                    <p className="text-[11px] text-error" data-testid="withdraw-batch-error">{error}</p>
                )}
            </div>
        </LeaseDialog>
    );
}
