"use client";

import { useEffect, useMemo, useRef, useState } from "react";
import { useTranslations } from "next-intl";
import { ChevronDown } from "lucide-react";

/** `archived` (changeset 227): a report filter offers archived properties too, badged. */
type Option = { id: string; label: string; archived?: boolean };

type Props = {
    id?: string;
    options: Option[];
    value: string[];
    onChange: (ids: string[]) => void;
    className?: string;
};

/**
 * Several properties at once (client feedback of 27 Nov: "select only two or three
 * buildings"). A button naming the pick ("All properties", one name, or "3 properties")
 * opens a checkbox list with a filter box, Select all and Clear. Nothing ticked means
 * every property, and ticking every property is the same as ticking none ("All
 * properties", no filter sent). Closes on Escape or a click outside.
 */
export default function PropertyMultiSelect({ id, options, value, onChange, className }: Props) {
    const t = useTranslations("Ledger");
    const tSafe = useTranslations("SafeDelete");
    const [open, setOpen] = useState(false);
    const [q, setQ] = useState("");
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

    const shown = useMemo(
        () => options.filter(o => !q || o.label.toLowerCase().includes(q.toLowerCase())),
        [options, q],
    );

    const summary = value.length === 0
        ? t("selectProperty")
        : value.length === 1
            ? (options.find(o => o.id === value[0])?.label ?? t("propertiesPicked", { count: 1 }))
            : t("propertiesPicked", { count: value.length });

    // Every property ticked is "All properties": no filter is sent, so organisation-wide lines (cash, VAT),
    // which carry no property, are not dropped by a list that happens to name every building.
    const emit = (ids: string[]) => onChange(options.length > 0 && options.every(o => ids.includes(o.id)) ? [] : ids);
    const toggle = (pid: string) => emit(value.includes(pid) ? value.filter(v => v !== pid) : [...value, pid]);
    // "Select all" ticks what the filter box shows, keeping anything already ticked.
    const selectShown = () => emit([...new Set([...value, ...shown.map(o => o.id)])]);

    return (
        <div ref={box} className="relative inline-block">
            <button
                id={id}
                type="button"
                data-testid="ledger-property-filter"
                aria-haspopup="true"
                aria-expanded={open}
                onClick={() => setOpen(o => !o)}
                className={`${className ?? ""} flex items-center justify-between gap-2 text-start cursor-pointer`}
            >
                <span className="truncate">{summary}</span>
                <ChevronDown size={12} aria-hidden className="shrink-0 text-muted" />
            </button>
            {open && (
                <div
                    role="group"
                    aria-label={t("propertyFilter")}
                    data-testid="ledger-property-panel"
                    className="absolute start-0 z-20 mt-1 w-72 rounded-lg border border-border bg-surface p-2 shadow-lg"
                >
                    {options.length > 8 && (
                        <input
                            type="search"
                            value={q}
                            onChange={ev => setQ(ev.target.value)}
                            placeholder={t("searchProperties")}
                            aria-label={t("searchProperties")}
                            className="mb-2 w-full bg-input border border-border rounded-lg px-2 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none"
                        />
                    )}
                    <div className="mb-1 flex items-center justify-between gap-2 px-1">
                        <button type="button" data-testid="ledger-property-select-all" onClick={selectShown}
                            className="text-[11px] font-semibold text-primary hover:underline cursor-pointer">
                            {t("selectAllShown")}
                        </button>
                        <button type="button" data-testid="ledger-property-clear" onClick={() => onChange([])}
                            disabled={value.length === 0}
                            className="text-[11px] font-semibold text-muted hover:text-error disabled:opacity-40 cursor-pointer disabled:cursor-not-allowed">
                            {t("clearSelection")}
                        </button>
                    </div>
                    <div className="max-h-64 overflow-auto">
                        {shown.map(o => (
                            <label key={o.id} className="flex items-center gap-2 px-2 py-1 text-xs text-foreground cursor-pointer rounded hover:bg-primary/5">
                                <input
                                    type="checkbox"
                                    checked={value.includes(o.id)}
                                    onChange={() => toggle(o.id)}
                                    data-testid={`ledger-property-option-${o.id}`}
                                />
                                <bdi>{o.label}</bdi>
                                {o.archived && (
                                    <span data-testid="archived-badge" className="ms-auto rounded bg-muted/15 px-1.5 py-0.5 text-[10px] font-semibold text-muted">
                                        {tSafe("archived")}
                                    </span>
                                )}
                            </label>
                        ))}
                        {shown.length === 0 && <p className="px-2 py-1 text-xs text-muted">—</p>}
                    </div>
                </div>
            )}
        </div>
    );
}
