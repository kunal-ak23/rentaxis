"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { formatDate } from "@/lib/format";
import { chequeApi } from "@/lib/api/leasing";
import { serverText } from "@/components/finance/bankrec/serverText";
import { todayIso } from "@/components/leases/leaseMath";

/**
 * Changeset 235: the day a returned cheque physically came back from the bank, set inline on the Returned / replace
 * screen. Each change is saved at once; the server keeps who set it and when, and refuses a day after today or before
 * the bounce day (the picker offers neither). Clearing the field clears the date.
 */
export default function ReceivedBackDate({ chequeId, value, bouncedOn, at, byName, disabled, editable = true }: {
    chequeId: string;
    value: string | null | undefined;
    /** The bounce day: the earliest day the paper can have come back. */
    bouncedOn?: string | null;
    at?: string | null;
    byName?: string | null;
    disabled?: boolean;
    /** False for a status the server refuses the date on (only BOUNCED and REPLACED take one): read-only. */
    editable?: boolean;
}) {
    const t = useTranslations("Cheques");
    const tCommon = useTranslations("Common");
    const [date, setDate] = useState<string>(value ?? "");
    const [saved, setSaved] = useState<{ at?: string | null; byName?: string | null }>({ at, byName });
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    const change = async (next: string) => {
        const previous = date;
        setDate(next);
        setBusy(true);
        setError(null);
        try {
            const row = await chequeApi.setReceivedBack(chequeId, next === "" ? null : next);
            setDate(row.receivedBackOn ?? "");
            setSaved({ at: row.setAt, byName: row.setByName });
        } catch (err) {
            setDate(previous);
            setError(serverText(tCommon, err) || t("receivedBackSaveFailed"));
        } finally {
            setBusy(false);
        }
    };

    if (!editable) {
        return (
            <span className="text-[11px] tabular-nums text-muted" data-testid={`cheque-received-back-readonly-${chequeId}`}>
                {value ? formatDate(value) : "—"}
            </span>
        );
    }

    return (
        <div className="flex flex-col gap-0.5 min-w-[8.5rem]">
            <label className="sr-only" htmlFor={`received-back-${chequeId}`}>{t("receivedBack")}</label>
            <input
                id={`received-back-${chequeId}`}
                type="date"
                data-testid={`cheque-received-back-${chequeId}`}
                value={date}
                min={bouncedOn ?? undefined}
                max={todayIso()}
                disabled={busy || disabled}
                onChange={ev => change(ev.target.value)}
                className="bg-input border border-border rounded-md px-2 py-1 text-[11px] tabular-nums focus:outline-none focus:ring-2 focus:ring-primary/20 disabled:opacity-60"
            />
            {saved.at && date && (
                <span className="text-[10px] text-muted" data-testid={`cheque-received-back-by-${chequeId}`}>
                    {t("receivedBackSetBy", { name: saved.byName ?? "—", date: formatDate(saved.at) })}
                </span>
            )}
            {error && <span role="alert" className="text-[10px] text-[var(--red-600)]">{error}</span>}
        </div>
    );
}
