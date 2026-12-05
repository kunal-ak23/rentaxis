"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { MAX_TERM_MONTHS, monthsTermEnd, termMonths, termTotalDays } from "@/components/leases/leaseMath";

/**
 * Anil, 5 Dec 2026 (replaces the 45 days / 3 / 6 / 12 month buttons of PR #505):
 * as in PACT, the contract's length is typed as a number of months under the end
 * date — 12 by default, 13, 14, ... — and sets the end date from the start date
 * ({@link monthsTermEnd}). The end date can still be typed by hand (a 45-day term):
 * the box then shows the whole months it runs, or stays blank when it is not a
 * whole-month term. Total days (both ends included) is shown read-only.
 */
export function TermMonthsField({
    startDate,
    endDate,
    onEndDate,
    className,
    testIdPrefix = "term",
}: {
    startDate: string;
    endDate: string;
    onEndDate: (endDate: string) => void;
    className: string;
    testIdPrefix?: string;
}) {
    const t = useTranslations("Leasing");
    const months = termMonths(startDate, endDate);
    const days = termTotalDays(startDate, endDate);
    // What the operator is typing while it is not (yet) a valid count — "" or 0 —
    // otherwise null, and the box shows the months the dates run.
    const [draft, setDraft] = useState<string | null>(null);
    const noStart = !monthsTermEnd(startDate, 12);

    const onChange = (text: string) => {
        const end = /^\d+$/.test(text) ? monthsTermEnd(startDate, Number(text)) : "";
        if (!end) return setDraft(text);
        setDraft(null);
        if (end !== endDate) onEndDate(end);
    };

    return (
        <div className="mt-1.5 grid grid-cols-2 gap-2">
            <label className="block">
                <span className="block text-[10px] font-semibold uppercase tracking-wider text-muted mb-1">{t("termMonths")}</span>
                <input
                    type="number"
                    inputMode="numeric"
                    min={1}
                    max={MAX_TERM_MONTHS}
                    step={1}
                    data-testid={`${testIdPrefix}-months`}
                    className={className}
                    value={draft ?? (months == null ? "" : String(months))}
                    disabled={noStart}
                    title={noStart ? t("termMonthsNeedsStart") : undefined}
                    onChange={e => onChange(e.target.value)}
                    onBlur={() => setDraft(null)}
                />
            </label>
            <label className="block">
                <span className="block text-[10px] font-semibold uppercase tracking-wider text-muted mb-1">{t("termTotalDays")}</span>
                <input
                    type="text"
                    readOnly
                    tabIndex={-1}
                    data-testid={`${testIdPrefix}-total-days`}
                    className={`${className} opacity-70`}
                    value={days == null ? "" : String(days)}
                />
            </label>
        </div>
    );
}
