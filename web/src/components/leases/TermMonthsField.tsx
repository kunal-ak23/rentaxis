"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { MAX_TERM_MONTHS, monthsTermEnd, termMonths, termTotalDays } from "@/components/leases/leaseMath";

/**
 * Anil, 5 Dec 2026 (replaces the 45 days / 3 / 6 / 12 month buttons of PR #505):
 * as in PACT, the contract's length is typed as a number of months under the end
 * date — 12 by default, 13, 14, ... — and sets the end date from the start date
 * ({@link monthsTermEnd}) when the box is left or Enter is pressed, not on each
 * keystroke (typing 14 must not pass through a 1-month term, review of #506). The end date can still be typed by hand (a 45-day term):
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
    onEndDate: (endDate: string, months: number) => void;
    className: string;
    testIdPrefix?: string;
}) {
    const t = useTranslations("Leasing");
    const months = termMonths(startDate, endDate);
    const days = termTotalDays(startDate, endDate);
    // What the operator is typing, until the box is left or Enter is pressed, with
    // the dates it was typed against: once the dates change elsewhere (start
    // cleared, end typed by hand) it is stale and the box shows the dates' months.
    const dates = `${startDate}|${endDate}`;
    const [draft, setDraft] = useState<{ text: string; dates: string } | null>(null);
    const typed = draft && draft.dates === dates ? draft.text : null;
    const noStart = !monthsTermEnd(startDate, 12);

    /** Apply the typed count; an empty, 0 or out-of-range count, or the current term, leaves the end date as it is. */
    const commit = () => {
        setDraft(null);
        if (typed === null) return;
        const n = /^\d+$/.test(typed) ? Number(typed) : NaN;
        const end = monthsTermEnd(startDate, n);
        if (end && end !== endDate) onEndDate(end, n);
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
                    value={typed ?? (months == null ? "" : String(months))}
                    disabled={noStart}
                    title={noStart ? t("termMonthsNeedsStart") : undefined}
                    onChange={e => setDraft({ text: e.target.value, dates })}
                    onBlur={commit}
                    onKeyDown={e => { if (e.key === "Enter") { e.preventDefault(); commit(); } }}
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
