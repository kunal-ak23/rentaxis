"use client";

import { useTranslations } from "next-intl";
import { contractGraceError } from "@/components/leases/leaseMath";

/**
 * Client meeting 1 Dec 2026: a contract's free grace period (e.g. a 13-month term
 * whose last month is free) and whether the contract's addendum carries the
 * organisation's grace clause. Printed on the contract only — the rent is still
 * spread over the whole term, and the cheques do not change. Not the "grace before
 * overdue" days, which now always come from the property's default.
 */
export function ContractGraceFields({
    termStart,
    termEnd,
    graceStart,
    graceEnd,
    clause,
    onChange,
    className,
    testIdPrefix = "grace",
}: {
    termStart: string;
    termEnd: string;
    graceStart: string;
    graceEnd: string;
    clause: boolean;
    onChange: (next: { graceStartDate?: string; graceEndDate?: string; graceClauseInAddendum?: boolean }) => void;
    className?: string;
    testIdPrefix?: string;
}) {
    const t = useTranslations("Leasing");
    const error = contractGraceError(termStart, termEnd, graceStart, graceEnd);
    const hasDates = !!graceStart && !!graceEnd;
    const labelCls = "block text-[10px] font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1";
    return (
        <div className="md:col-span-3 grid grid-cols-1 md:grid-cols-3 gap-4" data-testid={`${testIdPrefix}-fields`}>
            <div>
                <label className={labelCls} htmlFor={`${testIdPrefix}-start`}>{t("graceStartDate")}</label>
                <input id={`${testIdPrefix}-start`} type="date" data-testid={`${testIdPrefix}-start`} className={className}
                    value={graceStart} min={termStart || undefined} max={termEnd || undefined}
                    onChange={e => onChange({ graceStartDate: e.target.value })} />
            </div>
            <div>
                <label className={labelCls} htmlFor={`${testIdPrefix}-end`}>{t("graceEndDate")}</label>
                <input id={`${testIdPrefix}-end`} type="date" data-testid={`${testIdPrefix}-end`} className={className}
                    value={graceEnd} min={graceStart || termStart || undefined} max={termEnd || undefined}
                    onChange={e => onChange({ graceEndDate: e.target.value })} />
            </div>
            <div className="flex flex-col justify-end gap-1 pb-1">
                <label className="flex items-center gap-2 text-xs text-foreground">
                    <input type="checkbox" data-testid={`${testIdPrefix}-clause`} disabled={!hasDates}
                        checked={hasDates && clause}
                        onChange={e => onChange({ graceClauseInAddendum: e.target.checked })} />
                    {t("graceClauseInAddendum")}
                </label>
                {(graceStart || graceEnd) && (
                    <button type="button" data-testid={`${testIdPrefix}-clear`}
                        className="self-start ms-6 text-[10px] font-semibold text-primary hover:underline"
                        onClick={() => onChange({ graceStartDate: "", graceEndDate: "", graceClauseInAddendum: false })}>
                        {t("graceClear")}
                    </button>
                )}
            </div>
            <p className="md:col-span-3 text-[11px] text-muted -mt-2">{t("graceHint")}</p>
            {error && (
                <p role="alert" data-testid={`${testIdPrefix}-error`} className="md:col-span-3 text-[11px] text-error -mt-2">
                    {t(error)}
                </p>
            )}
        </div>
    );
}
