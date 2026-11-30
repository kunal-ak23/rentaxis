"use client";

import { useEffect, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { Columns3 } from "lucide-react";
import type { GridColumn } from "@/lib/api/reports";

/**
 * The columns a viewer chose to hide, remembered in this browser under `storageKey`.
 * Storage can be missing or refuse (a private window): the choice then lasts for the visit only.
 */
export function useHiddenColumns(storageKey: string, allowed: readonly string[]) {
    const [hidden, setHidden] = useState<string[]>(() => {
        try {
            const raw = typeof window === "undefined" ? null : window.localStorage.getItem(storageKey);
            const parsed: unknown = raw ? JSON.parse(raw) : [];
            return Array.isArray(parsed) ? parsed.filter((k): k is string => typeof k === "string" && allowed.includes(k)) : [];
        } catch {
            return [];
        }
    });
    const update = (next: string[]) => {
        setHidden(next);
        try {
            window.localStorage.setItem(storageKey, JSON.stringify(next));
        } catch {
            // Storage refused: keep the choice in memory.
        }
    };
    return [hidden, update] as const;
}

/**
 * A "Columns" button listing the report's hideable columns as checkboxes (checked = shown).
 * Closes on Escape or a click outside.
 */
export function ColumnPicker({ columns, hideable, hidden, onChange }: {
    columns: GridColumn[];
    hideable: readonly string[];
    hidden: string[];
    onChange: (hidden: string[]) => void;
}) {
    const t = useTranslations("Reports");
    const [open, setOpen] = useState(false);
    const box = useRef<HTMLDivElement>(null);

    useEffect(() => {
        if (!open) return;
        const onDown = (e: MouseEvent) => {
            if (box.current && !box.current.contains(e.target as Node)) setOpen(false);
        };
        const onKey = (e: KeyboardEvent) => {
            if (e.key === "Escape") setOpen(false);
        };
        document.addEventListener("mousedown", onDown);
        document.addEventListener("keydown", onKey);
        return () => {
            document.removeEventListener("mousedown", onDown);
            document.removeEventListener("keydown", onKey);
        };
    }, [open]);

    const choices = columns.filter(c => hideable.includes(c.key));
    const toggle = (key: string) => onChange(hidden.includes(key) ? hidden.filter(k => k !== key) : [...hidden, key]);

    return (
        <div ref={box} className="relative inline-block">
            <button
                type="button"
                data-testid="column-picker"
                aria-expanded={open}
                aria-haspopup="true"
                title={t("tlColumnsTitle")}
                onClick={() => setOpen(o => !o)}
                className="flex items-center gap-2 px-3 py-2 rounded-lg border border-border bg-surface text-foreground text-xs font-semibold cursor-pointer hover:bg-primary/5 transition-colors"
            >
                <Columns3 size={14} aria-hidden />
                {t("tlColumns")}
            </button>
            {open && (
                <div
                    role="group"
                    aria-label={t("tlColumnsTitle")}
                    data-testid="column-picker-panel"
                    className="absolute end-0 z-20 mt-1 min-w-[12rem] rounded-lg border border-border bg-surface p-2 shadow-lg"
                >
                    {choices.map(c => (
                        <label key={c.key} className="flex items-center gap-2 px-2 py-1 text-xs text-foreground cursor-pointer rounded hover:bg-primary/5">
                            <input
                                type="checkbox"
                                checked={!hidden.includes(c.key)}
                                onChange={() => toggle(c.key)}
                                data-testid={`column-toggle-${c.key}`}
                            />
                            <bdi>{c.label}</bdi>
                        </label>
                    ))}
                </div>
            )}
        </div>
    );
}

export default ColumnPicker;
