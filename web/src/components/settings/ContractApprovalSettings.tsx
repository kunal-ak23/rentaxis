"use client";
import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { accountsReviewApi, type ContractApprovalSetting } from "@/lib/api/accountsReview";
import { fmtDateTime } from "@/components/leases/AccountsReviewCard";

/**
 * Settings › Organisation: "Contracts need accounts approval before posting" (client answer
 * #2). ON by default: leasing submits a contract to accounts with the pack and the cheques,
 * and accounts' approval is the post. OFF: Post works as before, with no submission.
 * Imports and extensions are never held for approval.
 */
export default function ContractApprovalSettings() {
    const t = useTranslations("SettingsPage");
    const [enabled, setEnabled] = useState(true);
    const [loaded, setLoaded] = useState(false);
    const [loadFailed, setLoadFailed] = useState(false);
    const [saving, setSaving] = useState(false);
    const [status, setStatus] = useState<"saved" | "failed" | null>(null);
    const [changed, setChanged] = useState<ContractApprovalSetting | null>(null);
    const locale = useLocale();

    useEffect(() => {
        let live = true;
        accountsReviewApi.getSetting()
            .then(s => { if (live) { setEnabled(!!s.enabled); setChanged(s); setLoaded(true); } })
            .catch(() => { if (live) setLoadFailed(true); });
        return () => { live = false; };
    }, []);

    const flip = async () => {
        const next = !enabled;
        setSaving(true);
        setStatus(null);
        try {
            const s = await accountsReviewApi.setSetting(next);
            setEnabled(!!s.enabled);
            setChanged(s);
            setStatus("saved");
        } catch {
            setStatus("failed");
        } finally {
            setSaving(false);
        }
    };

    if (loadFailed) return <p className="text-xs text-error" role="alert">{t("contractApprovalLoadFailed")}</p>;

    return (
        <section className="bg-surface rounded-xl border border-border p-5 space-y-3" data-testid="contract-approval-settings" aria-busy={!loaded}>
            <div>
                <h2 className="text-sm font-bold text-foreground">{t("contractApprovalHeading")}</h2>
                <p className="text-xs text-muted mt-1">{t("contractApprovalHint")}</p>
            </div>
            <div className="flex items-center gap-3">
                <button
                    type="button"
                    role="switch"
                    aria-checked={enabled}
                    aria-labelledby="contract-approval-toggle-label"
                    data-testid="contract-approval-toggle"
                    disabled={!loaded || saving}
                    onClick={() => void flip()}
                    className={"relative inline-flex h-5 w-9 shrink-0 cursor-pointer rounded-full transition-colors disabled:opacity-50 "
                        + (enabled ? "bg-primary" : "bg-border")}
                >
                    <span
                        aria-hidden="true"
                        className={"absolute top-0.5 h-4 w-4 rounded-full bg-white shadow transition-all "
                            + (enabled ? "start-[18px]" : "start-0.5")}
                    />
                </button>
                <span id="contract-approval-toggle-label" className="text-xs font-semibold text-foreground">{t("contractApprovalToggle")}</span>
                {status === "saved" && <span className="text-xs text-success" role="status">{t("contractApprovalSaved")}</span>}
                {status === "failed" && <span className="text-xs text-error" role="alert">{t("contractApprovalSaveFailed")}</span>}
            </div>
            {/* Review #536 r1: the switch's audit, who last changed it and when. */}
            {changed?.changedAt && (
                <p className="text-[11px] text-muted" data-testid="contract-approval-changed">
                    {t("contractApprovalChanged", { name: changed.changedByName ?? "—", date: fmtDateTime(changed.changedAt, locale) })}
                </p>
            )}
        </section>
    );
}
