"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { Filter, X } from "lucide-react";
import AccountPicker, { loadAccounts } from "./AccountPicker";
import AccountMatchPicker from "./AccountMatchPicker";
import PropertyMultiSelect from "./PropertyMultiSelect";
import { useNameLookup } from "./useNameLookup";
import { optionText, reportOptionsOf } from "./reportOptions";
import { RenterPicker } from "@/components/pickers/RenterPicker";
import { UnitPicker } from "@/components/pickers/UnitPicker";
import type { Account, LedgerQuery } from "@/lib/api/ledger";

const pad = (n: number) => String(n).padStart(2, "0");
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;

/**
 * The General and Tenant Ledger open on the last 12 months ending today
 * (client feedback 2026-09-25, "Ledger reports load on demand"). The UI sends
 * explicit dates so what the report covers is visible in the bar rather than
 * implied by a server default the user cannot see.
 */
export function defaultLedgerRange(now: Date = new Date()): { from: string; to: string } {
    return { from: iso(new Date(now.getFullYear() - 1, now.getMonth(), now.getDate() + 1)), to: iso(now) };
}

/**
 * How many accounts the General Ledger's picker takes at once. Raised from 20 for
 * "Select all matches" (client feedback of 27 Nov: one "advance rent" account per
 * building); the server still stops a response at 20,000 rows.
 */
export const MAX_LEDGER_ACCOUNTS = 100;

const field = "bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type Props = {
    value: LedgerQuery;
    onChange: (next: LedgerQuery) => void;
    onApply?: () => void;
    showAccounts?: boolean;
    showProperty?: boolean;
    showUnit?: boolean;
    showRenter?: boolean;
    /** Disables Apply while a report is in flight. */
    busy?: boolean;
    /** Most accounts the picker takes; a further pick is refused with a message. */
    maxAccounts?: number;
    /**
     * The General Ledger's bar: several properties at once (`propertyIds`), and an
     * account search with "Select all matches" instead of the one-at-a-time picker.
     */
    multiProperty?: boolean;
    /** A "Hide reversed pairs" tick box (`hideReversed`). */
    showHideReversed?: boolean;
};

/**
 * Controlled: the page owns the query so it can seed it from the URL and hand the
 * same object to the API client. This component only edits it and says when to run.
 */
export default function LedgerFilters({
    value,
    onChange,
    onApply,
    showAccounts = false,
    showProperty = false,
    showUnit = false,
    showRenter = false,
    busy = false,
    maxAccounts,
    multiProperty = false,
    showHideReversed = false,
}: Props) {
    const t = useTranslations("Ledger");
    const tSafe = useTranslations("SafeDelete");
    const properties = useNameLookup("properties", showProperty);
    // A ledger filter: archived properties too, marked (changeset 227).
    const propertyOptions = reportOptionsOf(properties);
    const [accounts, setAccounts] = useState<Account[]>([]);
    const [refused, setRefused] = useState(false);

    useEffect(() => {
        if (!showAccounts) return;
        loadAccounts()
            .then(setAccounts)
            .catch(() => setAccounts([]));
    }, [showAccounts]);

    const selected = value.accountIds ?? [];

    const full = maxAccounts !== undefined && selected.length >= maxAccounts;
    const addAccount = (id: string) => {
        if (selected.includes(id)) return;
        if (full) {
            setRefused(true);
            return;
        }
        onChange({ ...value, accountIds: [...selected, id] });
    };
    /** Several at once ("Select all matches"): as many as there is room for, and a message for the rest. */
    const addAccounts = (ids: string[]) => {
        const fresh = ids.filter(id => !selected.includes(id));
        const room = maxAccounts === undefined ? fresh.length : Math.max(0, maxAccounts - selected.length);
        setRefused(fresh.length > room);
        if (room === 0 || fresh.length === 0) return;
        onChange({ ...value, accountIds: [...selected, ...fresh.slice(0, room)] });
    };
    const clearAccounts = () => {
        setRefused(false);
        onChange({ ...value, accountIds: undefined });
    };
    const removeAccount = (id: string) => {
        setRefused(false);
        const next = selected.filter(a => a !== id);
        onChange({ ...value, accountIds: next.length ? next : undefined });
    };

    /**
     * A new property scopes the account picker to it, so picks that belong to
     * another property's accounts are dropped with it (#104); organisation-wide
     * accounts (no property) and picks not yet known stay. The Unit picker is
     * also scoped to the property, so any unit already picked — which can only
     * belong to the previous property — is incompatible with the new one (or
     * with "no property") and is cleared too.
     */
    const withProperty = (propertyId: string | undefined): LedgerQuery => {
        if (!propertyId || selected.length === 0) return { ...value, propertyId, unitId: undefined };
        const keep = selected.filter(id => {
            const a = accounts.find(x => x.id === id);
            return !a || a.propertyId == null || a.propertyId === propertyId;
        });
        return { ...value, propertyId, accountIds: keep.length ? keep : undefined, unitId: undefined };
    };

    /**
     * The multi-property form of {@link withProperty}: picks on accounts of a
     * property no longer ticked are dropped (organisation-wide ones stay), and the
     * unit, which belongs to one property, is cleared.
     */
    const pickedProperties = value.propertyIds ?? [];
    const withProperties = (ids: string[]): LedgerQuery => {
        const keep = ids.length === 0 ? selected : selected.filter(id => {
            const a = accounts.find(x => x.id === id);
            return !a || a.propertyId == null || ids.includes(a.propertyId);
        });
        return {
            ...value,
            propertyId: undefined,
            propertyIds: ids.length ? ids : undefined,
            accountIds: keep.length ? keep : undefined,
            unitId: undefined,
        };
    };
    // The unit search is narrowed to the property when exactly one is ticked.
    const unitProperty = multiProperty ? (pickedProperties.length === 1 ? pickedProperties[0] : undefined) : value.propertyId;
    const hasProperty = multiProperty ? pickedProperties.length > 0 : !!value.propertyId;

    const chipLabel = (id: string) => {
        const a = accounts.find(x => x.id === id);
        return a ? `${a.code} — ${a.name}` : id;
    };

    return (
        <div className="bg-surface border border-border rounded-xl shadow-sm p-4 mb-6">
            <div className="flex flex-wrap items-end gap-4">
                <div>
                    <label className={label} htmlFor="ledger-from">{t("from")}</label>
                    <input
                        id="ledger-from"
                        type="date"
                        className={field}
                        value={value.from ?? ""}
                        onChange={ev => onChange({ ...value, from: ev.target.value })}
                    />
                </div>
                <div>
                    <label className={label} htmlFor="ledger-to">{t("to")}</label>
                    <input
                        id="ledger-to"
                        type="date"
                        className={field}
                        value={value.to ?? ""}
                        onChange={ev => onChange({ ...value, to: ev.target.value })}
                    />
                </div>

                {showProperty && multiProperty && (
                    <div>
                        <label className={label} htmlFor="ledger-property">{t("propertyFilter")}</label>
                        <PropertyMultiSelect
                            id="ledger-property"
                            className={`${field} min-w-[12rem] max-w-[16rem]`}
                            options={propertyOptions}
                            value={pickedProperties}
                            onChange={ids => onChange(withProperties(ids))}
                        />
                    </div>
                )}

                {showProperty && !multiProperty && (
                    <div>
                        <label className={label} htmlFor="ledger-property">{t("propertyFilter")}</label>
                        <select
                            id="ledger-property"
                            className={`${field} min-w-[12rem]`}
                            value={value.propertyId ?? ""}
                            onChange={ev => onChange(withProperty(ev.target.value || undefined))}
                        >
                            <option value="">{t("selectProperty")}</option>
                            {propertyOptions.map(p => (
                                <option key={p.id} value={p.id}>{optionText(p, tSafe("archived"))}</option>
                            ))}
                        </select>
                    </div>
                )}

                {showUnit && (
                    <div>
                        <label className={label} htmlFor="ledger-unit">{t("unitFilter")}</label>
                        <UnitPicker
                            id="ledger-unit"
                            testId="ledger-unit-filter"
                            className={`${field} min-w-[12rem]`}
                            value={value.unitId ?? ""}
                            onChange={id => onChange({ ...value, unitId: id || undefined })}
                            propertyId={unitProperty}
                            propertyIds={multiProperty && pickedProperties.length > 1 ? pickedProperties : undefined}
                            disabled={!hasProperty}
                            placeholder={hasProperty ? undefined : t("unitFilterNeedsProperty")}
                        />
                    </div>
                )}

                {showRenter && (
                    <div>
                        <label className={label} htmlFor="ledger-renter">{t("tenant")}</label>
                        <RenterPicker
                            id="ledger-renter"
                            testId="ledger-renter-filter"
                            className={`${field} min-w-[14rem]`}
                            value={value.renterId ?? ""}
                            onChange={id => onChange({ ...value, renterId: id || undefined })}
                            placeholder={t("selectRenter")}
                        />
                    </div>
                )}

                {showAccounts && (
                    <div className="min-w-[18rem] flex-1">
                        <label className={label}>
                            {t("accounts")}
                            {maxAccounts !== undefined && (
                                <span className="ms-2 normal-case tracking-normal font-medium" data-testid="ledger-accounts-picked">
                                    {t("accountsPicked", { count: selected.length, max: maxAccounts })}
                                </span>
                            )}
                        </label>
                        {multiProperty ? (
                            <AccountMatchPicker accounts={accounts} selected={selected} propertyIds={pickedProperties}
                                onAdd={addAccounts} placeholder={t("pickAccountsPlaceholder")} />
                        ) : (
                            <AccountPicker value={null} onChange={addAccount} propertyId={value.propertyId ?? null}
                                placeholder={maxAccounts !== undefined ? t("pickAccountsPlaceholder") : t("allAccountsWithActivity")} />
                        )}
                    </div>
                )}

                {showHideReversed && (
                    <label className="flex items-center gap-2 py-2 text-xs text-foreground cursor-pointer" title={t("hideReversedHint")}>
                        <input
                            type="checkbox"
                            data-testid="ledger-hide-reversed"
                            checked={!!value.hideReversed}
                            onChange={ev => onChange({ ...value, hideReversed: ev.target.checked || undefined })}
                        />
                        {t("hideReversed")}
                    </label>
                )}

                <button
                    type="button"
                    onClick={onApply}
                    disabled={busy}
                    className="flex items-center gap-1.5 px-4 py-2 rounded-lg bg-primary text-primary-foreground text-xs font-bold cursor-pointer disabled:opacity-50 focus:ring-2 focus:ring-primary/20 focus:outline-none"
                >
                    <Filter size={13} />
                    {t("apply")}
                </button>
            </div>

            {showAccounts && refused && full && (
                <p role="alert" data-testid="ledger-too-many-accounts" className="mt-2 text-[11px] text-error">
                    {t("tooManyAccounts", { max: maxAccounts! })}
                </p>
            )}

            {showAccounts && selected.length > 0 && (
                <div className="flex flex-wrap items-center gap-2 mt-3">
                    {selected.map(id => (
                        <span
                            key={id}
                            className="inline-flex items-center gap-1.5 bg-primary/10 text-primary border border-primary/20 rounded-lg px-2.5 py-1 text-[11px] font-semibold"
                        >
                            {chipLabel(id)}
                            <button
                                type="button"
                                onClick={() => removeAccount(id)}
                                aria-label={`${t("removeLine")} ${chipLabel(id)}`}
                                className="cursor-pointer hover:text-error"
                            >
                                <X size={11} />
                            </button>
                        </span>
                    ))}
                    {multiProperty && (
                        <button
                            type="button"
                            data-testid="ledger-clear-accounts"
                            onClick={clearAccounts}
                            className="text-[11px] font-semibold text-muted hover:text-error cursor-pointer"
                        >
                            {t("clearAccounts")}
                        </button>
                    )}
                </div>
            )}
        </div>
    );
}
