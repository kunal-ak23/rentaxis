"use client";
import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { moveOutApi, type MoveOutSettings as Rules } from "@/lib/api/moveOut";

type Field = "noticeThresholdDays" | "shortNoticePenaltyDays" | "optionAMonths" | "optionBMonths" | "chequePulloutFee";
const FIELDS: Field[] = ["noticeThresholdDays", "shortNoticePenaltyDays", "optionAMonths", "optionBMonths", "chequePulloutFee"];

/**
 * Settings › Organisation › Move-out rules (vacating SOP): the notice period, the
 * short-notice penalty in days of rent, the two early-termination options in months of
 * rent, the cheque pull-out fee, and whether clearance documents must be uploaded before
 * accounts approve. Defaults 60 / 10 / 1 / 2 / 0 / no. Company Admin only (the section's
 * gate and the API's).
 */
export default function MoveOutSettings() {
    const t = useTranslations("MoveOut.settings");
    const [rules, setRules] = useState<Rules | null>(null);
    const [draft, setDraft] = useState<Record<Field, string>>({
        noticeThresholdDays: "", shortNoticePenaltyDays: "", optionAMonths: "", optionBMonths: "", chequePulloutFee: "",
    });
    const [requireDocs, setRequireDocs] = useState(false);
    const [loadFailed, setLoadFailed] = useState(false);
    const [busy, setBusy] = useState(false);
    const [status, setStatus] = useState<"saved" | "failed" | null>(null);

    const adopt = (r: Rules) => {
        setRules(r);
        setDraft({
            noticeThresholdDays: String(r.noticeThresholdDays), shortNoticePenaltyDays: String(r.shortNoticePenaltyDays),
            optionAMonths: String(r.optionAMonths), optionBMonths: String(r.optionBMonths),
            chequePulloutFee: String(r.chequePulloutFee),
        });
        setRequireDocs(r.requireClearanceDocuments);
    };

    useEffect(() => {
        moveOutApi.getSettings().then(adopt).catch(() => setLoadFailed(true));
    }, []);

    const invalid = FIELDS.some(f => draft[f].trim() === "" || isNaN(Number(draft[f])) || Number(draft[f]) < 0);

    const save = async () => {
        setBusy(true);
        setStatus(null);
        try {
            adopt(await moveOutApi.saveSettings({
                noticeThresholdDays: Number(draft.noticeThresholdDays),
                shortNoticePenaltyDays: Number(draft.shortNoticePenaltyDays),
                optionAMonths: Number(draft.optionAMonths),
                optionBMonths: Number(draft.optionBMonths),
                chequePulloutFee: Number(draft.chequePulloutFee),
                requireClearanceDocuments: requireDocs,
            }));
            setStatus("saved");
        } catch {
            setStatus("failed");
        } finally {
            setBusy(false);
        }
    };

    const input = "w-full rounded-lg border border-border bg-surface px-3 py-1.5 text-sm text-foreground";
    return (
        <div className="bg-surface rounded-2xl border border-border p-5 space-y-4" data-testid="moveout-settings">
            <div>
                <h2 className="text-base font-semibold text-foreground">{t("title")}</h2>
                <p className="text-xs text-muted mt-1">{t("description")}</p>
            </div>
            {loadFailed && <p className="text-xs text-error">{t("loadFailed")}</p>}
            {rules && (
                <>
                    <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                        {FIELDS.map(f => (
                            <label key={f} className="block text-xs text-muted">
                                <span className="block mb-1">{t(f)}</span>
                                <input type="number" min="0" step={f === "chequePulloutFee" ? "0.01" : "1"} inputMode="decimal"
                                    data-testid={`moveout-setting-${f}`} className={input} value={draft[f]}
                                    onChange={e => setDraft({ ...draft, [f]: e.target.value })} />
                            </label>
                        ))}
                    </div>
                    <label className="flex items-center gap-2 text-sm text-foreground">
                        <input type="checkbox" data-testid="moveout-setting-requireDocs" checked={requireDocs}
                            onChange={e => setRequireDocs(e.target.checked)} />
                        {t("requireClearanceDocuments")}
                    </label>
                    <div className="flex items-center gap-3">
                        <button type="button" data-testid="moveout-settings-save" disabled={busy || invalid} onClick={save}
                            className="rounded-xl bg-primary px-4 py-2 text-sm font-semibold text-white disabled:opacity-50 cursor-pointer">
                            {t("save")}
                        </button>
                        {status === "saved" && <span className="text-xs text-success">{t("saved")}</span>}
                        {status === "failed" && <span className="text-xs text-error">{t("saveFailed")}</span>}
                    </div>
                </>
            )}
        </div>
    );
}
