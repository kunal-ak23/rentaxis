"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { formatDate } from "@/lib/format";
import { FOLLOW_UP_STATUSES, setChequeFollowUp, type FollowUpStatus } from "@/lib/api/homeTabs";

/**
 * A returned cheque's follow-up status (changeset 231): where the chase stands, set from the Returned view. Each
 * change is saved at once and audited on the server (who, when); the line under the picker says who set it last.
 */
export default function FollowUpSelect({ chequeId, status, at, byName, onSaved }: {
    chequeId: string;
    status: FollowUpStatus | null | undefined;
    at?: string | null;
    byName?: string | null;
    onSaved?: (status: FollowUpStatus | null) => void;
}) {
    const t = useTranslations("HomeTabs");
    const [value, setValue] = useState<FollowUpStatus | "">(status ?? "");
    const [saved, setSaved] = useState<{ at?: string | null; byName?: string | null }>({ at, byName });
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    const change = async (next: FollowUpStatus | "") => {
        const previous = value;
        setValue(next);
        setBusy(true);
        setError(null);
        try {
            const row = await setChequeFollowUp(chequeId, next === "" ? null : next);
            setSaved({ at: row.setAt, byName: row.setByName });
            onSaved?.(row.status);
        } catch (err) {
            setValue(previous);
            setError(err instanceof Error && err.message ? err.message : t("followUpSaveFailed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <div className="flex flex-col gap-0.5 min-w-[9rem]">
            <label className="sr-only" htmlFor={`follow-up-${chequeId}`}>{t("followUp")}</label>
            <select id={`follow-up-${chequeId}`} data-testid={`cheque-follow-up-${chequeId}`} value={value} disabled={busy}
                onChange={ev => change(ev.target.value as FollowUpStatus | "")}
                className="bg-input border border-border rounded-md px-2 py-1 text-[11px] focus:outline-none focus:ring-2 focus:ring-primary/20 disabled:opacity-60">
                <option value="">{t("followUpStatus.PENDING")}</option>
                {FOLLOW_UP_STATUSES.map(s => <option key={s} value={s}>{t(`followUpStatus.${s}`)}</option>)}
            </select>
            {saved.at && (
                <span className="text-[10px] text-muted" data-testid={`cheque-follow-up-by-${chequeId}`}>
                    {t("followUpSetBy", { name: saved.byName ?? "—", date: formatDate(saved.at) })}
                </span>
            )}
            {error && <span role="alert" className="text-[10px] text-[var(--red-600)]">{error}</span>}
        </div>
    );
}
