"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "./LeaseDialog";
import { ApiError, type LeaseDetail } from "@/lib/api/leasing";
import { accountsReviewApi, type AccountsReview } from "@/lib/api/accountsReview";
import { serverText } from "@/components/finance/bankrec/serverText";

/** Accounts send a submitted contract back to leasing; the reason is required and shown on the contract. */
export default function ReturnToLeasingDialog({ open, lease, onClose, onReturned }: {
    open: boolean;
    lease: LeaseDetail;
    onClose: () => void;
    onReturned: (review: AccountsReview) => void;
}) {
    const t = useTranslations("AccountsReview");
    const tLeasing = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const [reason, setReason] = useState("");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    useEffect(() => {
        if (!open) {
            setReason("");
            setError(null);
        }
    }, [open]);

    const send = async () => {
        if (!reason.trim()) {
            setError(t("reasonRequired"));
            return;
        }
        setBusy(true);
        setError(null);
        try {
            onReturned(await accountsReviewApi.returnToLeasing(lease.id, reason.trim(), lease.version));
        } catch (e) {
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("returnFailed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("returnTitle")}
            onClose={onClose}
            onConfirm={send}
            confirmText={t("return")}
            cancelText={tLeasing("cancel")}
            confirmDisabled={!reason.trim()}
            busy={busy}
            destructive
            confirmTestId="return-to-leasing-confirm"
        >
            <div className="space-y-2 text-xs">
                <p className="text-muted">{t("returnIntro")}</p>
                <label className="block font-semibold" htmlFor="return-to-leasing-reason">{t("reason")}</label>
                <textarea
                    id="return-to-leasing-reason"
                    data-testid="return-to-leasing-reason"
                    value={reason}
                    maxLength={1000}
                    rows={4}
                    onChange={e => setReason(e.target.value)}
                    className="w-full rounded-lg border border-border bg-surface px-3 py-2 text-sm"
                />
                {error && <p role="alert" className="text-error" data-testid="return-to-leasing-error">{error}</p>}
            </div>
        </LeaseDialog>
    );
}
