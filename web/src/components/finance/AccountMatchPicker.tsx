"use client";

import { useMemo, useState } from "react";
import { useTranslations } from "next-intl";
import { CheckCheck } from "lucide-react";
import type { Account } from "@/lib/api/ledger";

/** How many matches the list draws; "Select all matches" still takes every match. */
const SHOWN = 50;

type Props = {
    accounts: Account[];
    /** Already picked: left out of the list and of "Select all matches". */
    selected: string[];
    /** The properties the bar is narrowed to: their accounts and the organisation-wide ones match. Empty: all. */
    propertyIds: string[];
    onAdd: (ids: string[]) => void;
    placeholder: string;
};

/** The postable, active accounts matching `q` (code, name or alias) within the picked properties, by code. */
export function matchingAccounts(accounts: Account[], q: string, propertyIds: string[]): Account[] {
    const needle = q.trim().toLowerCase();
    if (!needle) return [];
    // Every word must appear, so "advance rent" also finds "Rent - Advance".
    const words = needle.split(/\s+/);
    return accounts
        .filter(a => !a.group && a.active)
        .filter(a => propertyIds.length === 0 || a.propertyId === null || propertyIds.includes(a.propertyId))
        .filter(a => {
            const hay = `${a.code} ${a.name} ${a.alias ?? ""}`.toLowerCase();
            return words.every(w => hay.includes(w));
        })
        .sort((a, b) => a.code.localeCompare(b.code, "en", { numeric: true }));
}

/**
 * The General Ledger's account search (client feedback of 27 Nov, PACT's
 * "General Ledger (LS)"): type "advance rent" and either pick one match or tick
 * every match across the buildings in one go with "Select all matches".
 */
export default function AccountMatchPicker({ accounts, selected, propertyIds, onAdd, placeholder }: Props) {
    const t = useTranslations("Ledger");
    const [q, setQ] = useState("");
    const matches = useMemo(
        () => matchingAccounts(accounts, q, propertyIds).filter(a => !selected.includes(a.id)),
        [accounts, q, propertyIds, selected],
    );

    return (
        <div className="relative">
            <input
                aria-label={placeholder}
                data-testid="ledger-account-search"
                className="w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200"
                placeholder={placeholder}
                value={q}
                onChange={ev => setQ(ev.target.value)}
                onKeyDown={ev => {
                    if (ev.key === "Escape") setQ("");
                }}
            />
            {q.trim() && (
                <div className="absolute z-20 mt-1 w-full bg-surface border border-border rounded-lg shadow-lg">
                    {matches.length > 0 && (
                        <button
                            type="button"
                            data-testid="ledger-select-all-matches"
                            className="w-full flex items-center gap-2 text-start px-3 py-2 text-xs font-semibold text-primary border-b border-border hover:bg-input cursor-pointer"
                            onClick={() => {
                                onAdd(matches.map(a => a.id));
                                setQ("");
                            }}
                        >
                            <CheckCheck size={13} aria-hidden />
                            {t("selectAllMatches", { count: matches.length })}
                        </button>
                    )}
                    <ul className="max-h-64 overflow-auto">
                        {matches.slice(0, SHOWN).map(a => (
                            <li key={a.id}>
                                <button
                                    type="button"
                                    className="w-full text-start px-3 py-2 text-xs hover:bg-input cursor-pointer"
                                    onClick={() => {
                                        onAdd([a.id]);
                                        setQ("");
                                    }}
                                >
                                    <span className="font-mono text-muted me-2">{a.code}</span>
                                    {a.name}
                                </button>
                            </li>
                        ))}
                        {matches.length === 0 && <li className="px-3 py-2 text-xs text-muted">—</li>}
                        {matches.length > SHOWN && (
                            <li className="px-3 py-1.5 text-[11px] text-muted">{t("moreMatches", { count: matches.length - SHOWN })}</li>
                        )}
                    </ul>
                </div>
            )}
        </div>
    );
}
