"use client";

import { useTranslations } from "next-intl";
import { presetTermEnd, TERM_PRESETS, type TermPreset } from "@/components/leases/leaseMath";

const LABEL_KEYS: Record<TermPreset, string> = {
    "45d": "termPreset45Days",
    "3m": "termPreset3Months",
    "6m": "termPreset6Months",
    "1y": "termPreset1Year",
};

/**
 * Client meeting 1 Dec 2026: one click sets the contract's end date from its start
 * date — 45 days (inclusive), 3 months, 6 months, 1 year ({@link presetTermEnd}).
 * Disabled until there is a start date.
 */
export function TermDurationButtons({
    startDate,
    onEndDate,
    testIdPrefix = "term-preset",
}: {
    startDate: string;
    onEndDate: (endDate: string) => void;
    testIdPrefix?: string;
}) {
    const t = useTranslations("Leasing");
    const disabled = !presetTermEnd(startDate, "1y");
    return (
        <div className="mt-1.5 flex flex-wrap gap-1.5" role="group" aria-label={t("termPresetsLabel")}>
            {TERM_PRESETS.map(p => (
                <button
                    key={p}
                    type="button"
                    data-testid={`${testIdPrefix}-${p}`}
                    disabled={disabled}
                    title={disabled ? t("termPresetNeedsStart") : undefined}
                    onClick={() => {
                        const end = presetTermEnd(startDate, p);
                        if (end) onEndDate(end);
                    }}
                    className="px-2 py-1 rounded-md border border-border text-[10px] font-semibold text-foreground hover:bg-input/40 disabled:opacity-40 disabled:cursor-not-allowed cursor-pointer"
                >
                    {t(LABEL_KEYS[p])}
                </button>
            ))}
        </div>
    );
}
