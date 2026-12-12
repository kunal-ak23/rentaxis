"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "./LeaseDialog";
import { ApiError, type LeaseDetail, type PostLeaseDryRunResponse } from "@/lib/api/leasing";
import { accountsReviewApi, type AccountsReview } from "@/lib/api/accountsReview";
import { fmtAmount } from "@/lib/api/ledger";
import { serverText } from "@/components/finance/bankrec/serverText";
import { isLeaseChanged } from "@/lib/leases/leaseVersion";
import { ContractPackDownload } from "@/components/leases/ContractPackDownload";

/**
 * Leasing hands the contract to accounts (client answer #2). Before the button: the Post
 * dialog's own validation (the server's dry run, every problem listed), the figures accounts
 * will check, and the contract pack with its cheque list to print and hand in with the cheques.
 * The button is offered once the dry run is clean; the server checks again.
 */
export default function SubmitToAccountsDialog({ open, lease, chequeCount, onClose, onSubmitted, onStale }: {
    open: boolean;
    lease: LeaseDetail;
    /** Post-dated cheques on the saved grid, for the "hand in N cheques" line. */
    chequeCount: number;
    onClose: () => void;
    onSubmitted: (review: AccountsReview) => void;
    onStale?: () => void;
}) {
    const t = useTranslations("AccountsReview");
    const tLeasing = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const [dry, setDry] = useState<PostLeaseDryRunResponse | null>(null);
    const [loading, setLoading] = useState(false);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    useEffect(() => {
        if (!open) {
            setDry(null);
            setError(null);
            return;
        }
        let cancelled = false;
        setLoading(true);
        accountsReviewApi.submitDryRun(lease.id)
            .then(res => { if (!cancelled) setDry(res); })
            .catch((e: unknown) => { if (!cancelled) setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("submitFailed")); })
            .finally(() => { if (!cancelled) setLoading(false); });
        return () => { cancelled = true; };
    }, [open, lease.id, lease.version, t, tCommon]);

    const submit = async () => {
        setBusy(true);
        setError(null);
        try {
            onSubmitted(await accountsReviewApi.submit(lease.id, lease.version));
        } catch (e) {
            if (isLeaseChanged(e)) {
                setError(serverText(tCommon, e) || (e as ApiError).message);
                onStale?.();
                return;
            }
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("submitFailed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("submitTitle")}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("submit")}
            cancelText={tLeasing("cancel")}
            confirmDisabled={!dry?.ok}
            busy={busy || loading}
            confirmTestId="submit-to-accounts-confirm"
        >
            <div className="space-y-3 text-xs" data-testid="submit-to-accounts">
                <p className="text-muted">{t("submitIntro")}</p>
                <ol className="list-decimal ps-5 space-y-1">
                    <li>{t("stepPrint")}</li>
                    <li>{t("stepCheques", { count: chequeCount })}</li>
                    <li>{t("stepSubmit")}</li>
                </ol>
                <ContractPackDownload leaseId={lease.id} />
                {loading && <p className="text-muted">{tLeasing("dryRunLoading")}</p>}
                {dry && (
                    <dl className="space-y-1.5 rounded-xl border border-border bg-input/30 px-3 py-2.5">
                        <div className="flex justify-between gap-3"><dt className="text-muted">{tLeasing("contractValueInclVat")}</dt>
                            <dd className="tabular-nums"><bdi dir="ltr">{fmtAmount(dry.contractValueInclVat)}</bdi></dd></div>
                        <div className="flex justify-between gap-3"><dt className="text-muted">{tLeasing("chequeTotal")}</dt>
                            <dd className="tabular-nums" data-testid="submit-cheque-total"><bdi dir="ltr">{fmtAmount(dry.chequeTotal)}</bdi></dd></div>
                    </dl>
                )}
                {dry && !dry.ok && (
                    <div className="rounded-xl border border-error/30 bg-error/5 px-3 py-2.5 space-y-1" data-testid="submit-to-accounts-problems">
                        <p className="font-semibold text-error">{t("notReady")}</p>
                        <ul className="list-disc ps-5 space-y-0.5 text-error">
                            {dry.errors.map((m, i) => <li key={i}>{m}</li>)}
                        </ul>
                    </div>
                )}
                {error && <p role="alert" className="text-error" data-testid="submit-to-accounts-error">{error}</p>}
            </div>
        </LeaseDialog>
    );
}
