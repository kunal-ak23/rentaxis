"use client";
import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { contractDefaultsApi } from "@/lib/api/leasing";

/**
 * Settings › Organisation › Contract defaults (client, 11 Dec 2026, #3.1): the
 * security deposit a new contract starts with, as a percentage of the annual rent,
 * and the admin fee (before VAT) a new contract and a renewal start with. 5% and
 * AED 1,500 until a Company Admin changes them; 0 means no default line.
 */
export default function ContractDefaultsSettings() {
    const t = useTranslations("SettingsPage");
    const [percent, setPercent] = useState("");
    const [fee, setFee] = useState("");
    const [loaded, setLoaded] = useState(false);
    const [loadFailed, setLoadFailed] = useState(false);
    const [saving, setSaving] = useState(false);
    const [status, setStatus] = useState<"saved" | "failed" | "invalid" | null>(null);

    useEffect(() => {
        let live = true;
        contractDefaultsApi.get()
            .then(d => {
                if (!live) return;
                setPercent(String(d.depositPercent));
                setFee(String(d.adminFee));
                setLoaded(true);
            })
            .catch(() => { if (live) setLoadFailed(true); });
        return () => { live = false; };
    }, []);

    // Two decimals at most, as the server keeps them.
    const twoDp = (v: string) => /^\d+(\.\d{1,2})?$/.test(v.trim());
    const valid = twoDp(percent) && Number(percent) <= 100 && twoDp(fee);

    const save = async () => {
        if (!valid) { setStatus("invalid"); return; }
        setSaving(true);
        setStatus(null);
        try {
            const d = await contractDefaultsApi.update({ depositPercent: Number(percent), adminFee: Number(fee) });
            setPercent(String(d.depositPercent));
            setFee(String(d.adminFee));
            setStatus("saved");
        } catch {
            setStatus("failed");
        } finally {
            setSaving(false);
        }
    };

    if (loadFailed) return <p className="text-xs text-error" role="alert">{t("contractDefaultsLoadFailed")}</p>;

    const input = "w-full bg-input border border-border px-3 py-2 rounded-lg text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none tabular-nums text-end";
    return (
        <section className="bg-surface rounded-xl border border-border p-5 space-y-4" data-testid="contract-defaults-settings" aria-busy={!loaded}>
            <div>
                <h2 className="text-sm font-bold text-foreground">{t("contractDefaultsHeading")}</h2>
                <p className="text-xs text-muted mt-1">{t("contractDefaultsHint")}</p>
            </div>
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3 max-w-lg">
                <div>
                    <label htmlFor="contract-defaults-percent" className="block text-[11px] text-muted mb-1.5">{t("contractDefaultsDepositPercent")}</label>
                    <input id="contract-defaults-percent" data-testid="contract-defaults-percent" type="text" inputMode="decimal" dir="ltr"
                        disabled={!loaded} value={percent}
                        onChange={e => { setPercent(e.target.value); setStatus(null); }} className={input} />
                </div>
                <div>
                    <label htmlFor="contract-defaults-fee" className="block text-[11px] text-muted mb-1.5">{t("contractDefaultsAdminFee")}</label>
                    <input id="contract-defaults-fee" data-testid="contract-defaults-fee" type="text" inputMode="decimal" dir="ltr"
                        disabled={!loaded} value={fee}
                        onChange={e => { setFee(e.target.value); setStatus(null); }} className={input} />
                </div>
            </div>
            <div className="flex flex-wrap items-center justify-end gap-3">
                {status === "saved" && <span className="text-xs text-success" role="status">{t("contractDefaultsSaved")}</span>}
                {status === "failed" && <span className="text-xs text-error" role="alert">{t("contractDefaultsSaveFailed")}</span>}
                {status === "invalid" && <span className="text-xs text-error" role="alert">{t("contractDefaultsInvalid")}</span>}
                <button
                    type="button"
                    onClick={() => void save()}
                    disabled={!loaded || saving}
                    data-testid="contract-defaults-save"
                    className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:bg-primary/90 disabled:opacity-50 cursor-pointer"
                >
                    {t("contractDefaultsSave")}
                </button>
            </div>
        </section>
    );
}
