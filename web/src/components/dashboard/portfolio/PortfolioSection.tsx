"use client";

import { useEffect, useMemo, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { Building2, Filter, RefreshCw, Search } from "lucide-react";
import { cn } from "@/lib/utils";
import { isAbortError } from "@/lib/api/abort";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import {
    fetchPropertyUnits, UNIT_OCCUPANCIES,
    type PortfolioProperty, type PortfolioUnitsPage, type UnitOccupancy,
} from "@/lib/api/portfolioDashboard";
import { propertyName } from "@/lib/dashboard/portfolio";
import BuildingDetails from "./BuildingDetails";

/** Remembered per browser, so Home reopens on the building last looked at. */
const STORE_KEY = "portfolio.propertyId";
/** Above this many buildings the grid gets a search box. */
export const SEARCH_THRESHOLD = 30;
export const PAGE_SIZE = 10;

function readStored(): string {
    try { return window.localStorage.getItem(STORE_KEY) ?? ""; } catch { return ""; }
}

type Units = { key: string; data: PortfolioUnitsPage | null; failed: boolean };

/**
 * Home's buildings (client request, Dec 2026): a tile per property — what the
 * landlord calls a building — with its occupancy, the selected one filled dark;
 * beside it the filters; below it the selected building's unit details.
 * Tiles come from `GET /dashboard/properties` (the page loads them with the
 * month); the unit table pages `GET /dashboard/properties/{id}/units`.
 */
export default function PortfolioSection({ properties, canOpenProperty, onRefresh }: {
    properties: PortfolioProperty[];
    /** Whether the role may open the property page ("View full report"). */
    canOpenProperty: boolean;
    /** Reload the tiles (and the cards above) for the month. */
    onRefresh: () => void;
}) {
    const t = useTranslations("Portfolio");
    const locale = useLocale();
    const [picked, setPicked] = useState<string>(() => (typeof window === "undefined" ? "" : readStored()));
    const [query, setQuery] = useState("");
    const [floor, setFloor] = useState("");
    const [status, setStatus] = useState<UnitOccupancy | "">("");
    const [tower, setTower] = useState("");
    const [page, setPage] = useState(0);
    const [reload, setReload] = useState(0);
    const [units, setUnits] = useState<Units | null>(null);
    const [options, setOptions] = useState<{ id: string; floors: string[]; towers: PortfolioUnitsPage["buildings"] }>({ id: "", floors: [], towers: [] });
    const begin = useLatestRequest();

    // A remembered building that is gone (or another organisation's) falls back to the first.
    const selected = properties.find(p => p.id === picked) ?? properties[0] ?? null;
    const selectedId = selected?.id ?? "";
    const unitsKey = `${selectedId}|${tower}|${floor}|${status}|${page}|${reload}`;

    useEffect(() => {
        if (!selectedId) return;
        const { signal, isCurrent } = begin();
        fetchPropertyUnits(selectedId, { buildingId: tower, floor, status, page, size: PAGE_SIZE }, signal)
            .then(data => {
                if (!isCurrent()) return;
                setUnits({ key: unitsKey, data, failed: false });
                // Kept apart from the page, so the selects do not empty while the next page loads.
                setOptions({ id: selectedId, floors: data.floors ?? [], towers: data.buildings ?? [] });
            })
            .catch(err => { if (!isAbortError(err) && isCurrent()) setUnits({ key: unitsKey, data: null, failed: true }); });
    }, [begin, selectedId, tower, floor, status, page, unitsKey]);

    const pick = (id: string) => {
        setPicked(id);
        setFloor("");
        setStatus("");
        setTower("");
        setPage(0);
        try { window.localStorage.setItem(STORE_KEY, id); } catch { /* per-viewer convenience only */ }
    };

    const shown = useMemo(() => {
        const q = query.trim().toLowerCase();
        if (!q) return properties;
        return properties.filter(p => [p.nameEn, p.nameAr, p.code].some(v => (v ?? "").toLowerCase().includes(q)));
    }, [properties, query]);

    const current = units && units.key === unitsKey ? units : null;
    const floors = options.id === selectedId ? options.floors : [];
    const towers = options.id === selectedId ? options.towers : [];

    if (properties.length === 0) {
        return (
            <section data-testid="portfolio-buildings" className="bg-surface border border-border rounded-[var(--radius-lg)] p-6 text-center">
                <Building2 className="mx-auto mb-2 text-[var(--ink-400)]" size={28} aria-hidden />
                <p className="text-[13px] text-[var(--ink-500)]" data-testid="portfolio-no-buildings">{t("noProperties")}</p>
            </section>
        );
    }

    const selectCls = "w-full bg-surface border border-border rounded-[var(--radius)] px-2.5 py-1.5 text-[12.5px] text-foreground focus:ring-2 focus:ring-[var(--gold-500)]/30 focus:outline-none";
    const labelCls = "block text-[11px] font-medium text-[var(--ink-500)] mb-1";

    return (
        <>
            <section id="unit-status" data-testid="portfolio-buildings" aria-labelledby="portfolio-buildings-title"
                className="scroll-mt-6 grid gap-3 lg:grid-cols-[220px_minmax(0,1fr)] items-start">
                <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-3.5 shadow-[var(--shadow-sm)]" data-testid="portfolio-filters">
                    <h3 className="flex items-center gap-2 text-[13px] font-semibold text-foreground mb-2">
                        <Filter size={14} className="text-[var(--gold-600)]" aria-hidden /> {t("filters")}
                    </h3>
                    <div className="grid gap-2.5 sm:grid-cols-2 lg:grid-cols-1">
                        <label className="block min-w-0">
                            <span className={labelCls}>{t("building")}</span>
                            <select data-testid="portfolio-filter-building" className={selectCls} value={selectedId} onChange={e => pick(e.target.value)}>
                                {properties.map(p => <option key={p.id} value={p.id}>{propertyName(p, locale)}</option>)}
                            </select>
                        </label>
                        {towers.length > 1 && (
                            <label className="block min-w-0">
                                <span className={labelCls}>{t("tower")}</span>
                                <select data-testid="portfolio-filter-tower" className={selectCls} value={tower}
                                    onChange={e => { setTower(e.target.value); setFloor(""); setPage(0); }}>
                                    <option value="">{t("allTowers")}</option>
                                    {towers.map(b => <option key={b.id} value={b.id}>{propertyName(b, locale)}</option>)}
                                </select>
                            </label>
                        )}
                        <label className="block min-w-0">
                            <span className={labelCls}>{t("floor")}</span>
                            <select data-testid="portfolio-filter-floor" className={selectCls} value={floor}
                                onChange={e => { setFloor(e.target.value); setPage(0); }}>
                                <option value="">{t("allFloors")}</option>
                                {floors.map(f => <option key={f} value={f}>{f}</option>)}
                            </select>
                        </label>
                        <label className="block min-w-0">
                            <span className={labelCls}>{t("unitStatus")}</span>
                            <select data-testid="portfolio-filter-status" className={selectCls} value={status}
                                onChange={e => { setStatus(e.target.value as UnitOccupancy | ""); setPage(0); }}>
                                <option value="">{t("allStatuses")}</option>
                                {UNIT_OCCUPANCIES.map(s => <option key={s} value={s}>{t(`status.${s}`)}</option>)}
                            </select>
                        </label>
                    </div>
                    <button type="button" data-testid="portfolio-refresh"
                        onClick={() => { setPage(0); setReload(r => r + 1); onRefresh(); }}
                        className="mt-3 w-full inline-flex items-center justify-center gap-2 h-8 rounded-[var(--radius)] bg-[var(--ink-900)] text-white text-[12.5px] font-semibold hover:opacity-90 cursor-pointer">
                        <RefreshCw size={13} aria-hidden /> {t("refresh")}
                    </button>
                </div>

                <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-3.5 shadow-[var(--shadow-sm)] min-w-0">
                    <div className="flex flex-wrap items-center justify-between gap-3 mb-3">
                        <div className="min-w-0">
                            <h2 id="portfolio-buildings-title" className="font-serif text-[18px] font-semibold text-foreground">
                                {t("ourBuildings")} <span className="text-[var(--ink-400)] font-sans text-[14px] font-medium"><bdi dir="ltr">({properties.length})</bdi></span>
                            </h2>
                            <p className="text-[12px] text-[var(--ink-500)]">{t("buildingsSubtitle")}</p>
                        </div>
                        {properties.length > SEARCH_THRESHOLD && (
                            <label className="relative block w-full sm:w-64">
                                <span className="sr-only">{t("search")}</span>
                                <Search size={14} className="absolute top-1/2 -translate-y-1/2 start-3 text-[var(--ink-400)]" aria-hidden />
                                <input type="search" data-testid="portfolio-search" value={query} onChange={e => setQuery(e.target.value)}
                                    placeholder={t("search")}
                                    className="w-full bg-surface border border-border rounded-[var(--radius)] ps-8 pe-3 py-2 text-[13px] focus:ring-2 focus:ring-[var(--gold-500)]/30 focus:outline-none" />
                            </label>
                        )}
                    </div>
                    {shown.length === 0 ? (
                        <p className="text-[13px] text-[var(--ink-500)] py-6 text-center" data-testid="portfolio-search-empty">{t("noMatch", { q: query.trim() })}</p>
                    ) : (
                        <ul className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 xl:grid-cols-5 2xl:grid-cols-6 gap-2.5 max-h-[372px] overflow-y-auto thinscroll p-0.5"
                            data-testid="portfolio-tiles">
                            {shown.map(p => {
                                const on = p.id === selectedId;
                                const pct = Math.round(p.occupancyRate);
                                return (
                                    <li key={p.id} className="min-w-0">
                                        <button type="button" aria-pressed={on} data-testid={`building-tile-${p.id}`}
                                            onClick={() => pick(p.id)}
                                            aria-label={t("tileLabel", { name: propertyName(p, locale), percent: pct, units: p.totalUnits })}
                                            className={cn(
                                                "group w-full h-full text-start rounded-[var(--radius)] border p-2.5 transition-all cursor-pointer focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--gold-500)]",
                                                on ? "bg-[var(--ink-900)] border-[var(--ink-900)] text-white shadow-[var(--shadow)]"
                                                    : "bg-surface border-border hover:border-[var(--gold-500)] hover:shadow-[var(--shadow-sm)]",
                                            )}>
                                            <span className="flex items-start gap-2">
                                                <span className={cn("shrink-0 grid place-items-center w-6 h-6 rounded-full",
                                                    on ? "bg-[var(--gold-500)] text-[var(--ink-900)]" : "bg-[var(--sand-100)] text-[var(--ink-700)]")}>
                                                    <Building2 size={12} aria-hidden />
                                                </span>
                                                <span className="min-w-0">
                                                    <span className="block text-[12.5px] font-semibold leading-tight line-clamp-2 break-words" title={propertyName(p, locale)}>{propertyName(p, locale)}</span>
                                                    <span className={cn("block text-[11px] mt-0.5", on ? "text-white/70" : "text-[var(--ink-500)]")}>
                                                        {t("unitsCount", { count: p.totalUnits })}
                                                    </span>
                                                </span>
                                            </span>
                                            <span className="block mt-2">
                                                <span className={cn("block text-[11.5px] font-semibold", on ? "text-[var(--gold-400)]" : "text-[var(--green-600)]")}>
                                                    {t("occupiedPct", { percent: pct })}
                                                </span>
                                                <span className={cn("block h-1.5 mt-1 rounded-full overflow-hidden", on ? "bg-white/15" : "bg-[var(--ink-100)]")} aria-hidden>
                                                    <span className={cn("block h-full rounded-full", on ? "bg-[var(--gold-500)]" : "bg-[var(--green-600)]")}
                                                        style={{ width: `${Math.min(100, Math.max(0, p.occupancyRate))}%` }} />
                                                </span>
                                            </span>
                                        </button>
                                    </li>
                                );
                            })}
                        </ul>
                    )}
                </div>
            </section>

            {selected && (
                <BuildingDetails
                    property={selected}
                    units={current?.data ?? null}
                    failed={current?.failed ?? false}
                    hasTowers={towers.length > 1}
                    canOpenProperty={canOpenProperty}
                    onPage={setPage}
                />
            )}
        </>
    );
}

