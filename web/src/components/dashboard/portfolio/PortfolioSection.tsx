"use client";

import { useEffect, useMemo, useRef, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { ArrowLeft, ArrowRight, Building2, Filter, RefreshCw, Search, X } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { isAbortError } from "@/lib/api/abort";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import {
    fetchPropertyUnits, UNIT_OCCUPANCIES,
    type PortfolioProperty, type PortfolioUnitsPage, type UnitOccupancy,
} from "@/lib/api/portfolioDashboard";
import { propertyName } from "@/lib/dashboard/portfolio";
import BuildingDetails from "./BuildingDetails";
import SectionCard, { barLinkClass } from "../home/SectionCard";

/** Above this many buildings the grid gets a search box. */
export const SEARCH_THRESHOLD = 30;
export const PAGE_SIZE = 10;

type Units = { key: string; data: PortfolioUnitsPage | null; failed: boolean };

/**
 * Home's "Our Buildings (N)" (client mockup, 15 Dec 2026): a dark header bar with
 * "View All →", then compact tiles, five to a row on a desktop, each with the
 * building's picture, name and unit count. Clicking a tile opens that building's
 * unit details under the tiles (filters, insights, the unit table); clicking it
 * again closes them, so Home opens as short as the mockup.
 * Tiles come from `GET /dashboard/properties` (the page loads them with the
 * month); the unit table pages `GET /dashboard/properties/{id}/units`.
 */
export default function PortfolioSection({ properties, canOpenProperty, onRefresh }: {
    properties: PortfolioProperty[];
    /** Whether the role may open the property pages ("View All", "View full report"). */
    canOpenProperty: boolean;
    /** Reload the tiles (and the cards above) for the month. */
    onRefresh: () => void;
}) {
    const t = useTranslations("Portfolio");
    const locale = useLocale();
    const [picked, setPicked] = useState<string>("");
    const [query, setQuery] = useState("");
    const [floor, setFloor] = useState("");
    const [status, setStatus] = useState<UnitOccupancy | "">("");
    const [tower, setTower] = useState("");
    const [page, setPage] = useState(0);
    const [reload, setReload] = useState(0);
    const [units, setUnits] = useState<Units | null>(null);
    const [options, setOptions] = useState<{ id: string; floors: string[]; towers: PortfolioUnitsPage["buildings"] }>({ id: "", floors: [], towers: [] });
    const begin = useLatestRequest();

    // Nothing open until a tile is clicked; a building that is gone closes the details.
    const selected = properties.find(p => p.id === picked) ?? null;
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

    // The sidebar's Unit Status (/dashboard#unit-status) opens the first building's units, as it did
    // before Home started with the tiles only. Once per arrival: closing it again stays closed.
    const hashOpened = useRef(false);
    useEffect(() => {
        const openFirst = () => {
            if (properties.length === 0) return;
            hashOpened.current = true;
            setPicked(cur => cur || properties[0].id);
        };
        // Landing on the page with the hash (a fresh load, or a link from another page).
        const landed = () => {
            if (!hashOpened.current && window.location.hash === "#unit-status") openFirst();
        };
        // The hash typed or changed by the browser, or back/forward onto it.
        const arrived = () => { hashOpened.current = false; landed(); };
        // A Next Link to /dashboard#unit-status from /dashboard itself sets the hash with history.pushState, which
        // fires neither hashchange nor popstate: the click on a link to this page's #unit-status is the arrival.
        const clicked = (e: MouseEvent) => {
            if (e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
            const a = (e.target as Element | null)?.closest?.("a[href]") as HTMLAnchorElement | null;
            if (!a) return;
            const url = new URL(a.href, window.location.href);
            if (url.hash === "#unit-status" && url.pathname === window.location.pathname) openFirst();
        };
        landed();
        window.addEventListener("hashchange", arrived);
        window.addEventListener("popstate", arrived);
        document.addEventListener("click", clicked);
        return () => {
            window.removeEventListener("hashchange", arrived);
            window.removeEventListener("popstate", arrived);
            document.removeEventListener("click", clicked);
        };
    }, [properties]);

    const pick = (id: string) => {
        setPicked(id);
        setFloor("");
        setStatus("");
        setTower("");
        setPage(0);
    };
    /** A tile opens its building, or closes it when it is the open one. */
    const toggle = (id: string) => pick(id === selectedId ? "" : id);

    const shown = useMemo(() => {
        const q = query.trim().toLowerCase();
        if (!q) return properties;
        return properties.filter(p => [p.nameEn, p.nameAr, p.code].some(v => (v ?? "").toLowerCase().includes(q)));
    }, [properties, query]);

    const current = units && units.key === unitsKey ? units : null;
    const floors = options.id === selectedId ? options.floors : [];
    const towers = options.id === selectedId ? options.towers : [];
    const Arrow = locale === "ar" ? ArrowLeft : ArrowRight;

    if (properties.length === 0) {
        return (
            <section data-testid="portfolio-buildings" className="bg-surface border border-border rounded-[var(--radius-lg)] p-6 text-center">
                <Building2 className="mx-auto mb-2 text-[var(--ink-400)]" size={28} aria-hidden />
                <p className="text-[13px] text-[var(--ink-500)]" data-testid="portfolio-no-buildings">{t("noProperties")}</p>
            </section>
        );
    }

    const selectCls = "w-full bg-surface border border-border rounded-[var(--radius)] px-2.5 py-1 text-[12.5px] text-foreground focus:ring-2 focus:ring-[var(--gold-500)]/30 focus:outline-none";
    const labelCls = "block text-[11px] font-medium text-[var(--ink-500)] mb-0.5";

    return (
        <>
            <SectionCard id="unit-status" testId="portfolio-buildings" icon={Building2}
                title={<>{t("ourBuildings")} <bdi dir="ltr">({properties.length})</bdi></>}
                action={canOpenProperty ? (
                    <Link href="/dashboard/properties" className={barLinkClass} data-testid="portfolio-view-all">
                        {t("viewAll")} <Arrow size={13} aria-hidden />
                    </Link>
                ) : undefined}>
                {properties.length > SEARCH_THRESHOLD && (
                    <label className="relative block w-full sm:w-64 mb-2.5">
                        <span className="sr-only">{t("search")}</span>
                        <Search size={14} className="absolute top-1/2 -translate-y-1/2 start-3 text-[var(--ink-400)]" aria-hidden />
                        <input type="search" data-testid="portfolio-search" value={query} onChange={e => setQuery(e.target.value)}
                            placeholder={t("search")}
                            className="w-full bg-surface border border-border rounded-[var(--radius)] ps-8 pe-3 py-1.5 text-[12.5px] focus:ring-2 focus:ring-[var(--gold-500)]/30 focus:outline-none" />
                    </label>
                )}
                {shown.length === 0 ? (
                    <p className="text-[13px] text-[var(--ink-500)] py-6 text-center" data-testid="portfolio-search-empty">{t("noMatch", { q: query.trim() })}</p>
                ) : (
                    // Two rows of five show at once on a 1366×768 laptop; more scroll inside the card.
                    <ul className="m-0 list-none grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5 gap-2 max-h-[150px] overflow-y-auto thinscroll p-0.5"
                        data-testid="portfolio-tiles">
                        {shown.map(p => {
                            const on = p.id === selectedId;
                            const pct = Math.round(p.occupancyRate);
                            return (
                                <li key={p.id} className="min-w-0">
                                    <button type="button" aria-pressed={on} aria-expanded={on} data-testid={`building-tile-${p.id}`}
                                        onClick={() => toggle(p.id)}
                                        aria-label={t("tileLabel", { name: propertyName(p, locale), percent: pct, units: p.totalUnits })}
                                        className={cn(
                                            "group w-full h-full flex items-center gap-2.5 text-start rounded-[var(--radius)] border p-1.5 pe-2.5 transition-all cursor-pointer focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--gold-500)]",
                                            on ? "bg-[var(--ink-900)] border-[var(--ink-900)] text-white shadow-[var(--shadow)]"
                                                : "bg-surface border-border hover:border-[var(--gold-500)] hover:shadow-[var(--shadow-sm)]",
                                        )}>
                                        {/* No building photos are stored yet: a drawn facade stands in for one. */}
                                        <span className={cn("shrink-0 grid place-items-center w-11 h-11 rounded-[calc(var(--radius)-2px)] bg-gradient-to-b",
                                            on ? "from-[var(--gold-400)] to-[var(--gold-600)] text-[var(--ink-900)]"
                                                : "from-[var(--sand-200)] to-[var(--sand-300)] text-[var(--ink-700)]")} aria-hidden>
                                            <Building2 size={20} />
                                        </span>
                                        <span className="min-w-0">
                                            <span className="block text-[12.5px] font-semibold leading-tight truncate" title={propertyName(p, locale)}>{propertyName(p, locale)}</span>
                                            <span className={cn("block text-[11px] mt-0.5", on ? "text-white/70" : "text-[var(--ink-500)]")}>
                                                {t("unitsCount", { count: p.totalUnits })}
                                                <span aria-hidden> · </span>
                                                <span className={on ? "text-[var(--gold-400)]" : "text-[var(--green-600)]"}>{t("occupiedPct", { percent: pct })}</span>
                                            </span>
                                        </span>
                                    </button>
                                </li>
                            );
                        })}
                    </ul>
                )}
            </SectionCard>

            {selected && (
                <div className="grid gap-3" data-testid="portfolio-open-building">
                    <div className="bg-surface border border-border rounded-[var(--radius-lg)] px-3.5 py-2.5 shadow-[var(--shadow-sm)]" data-testid="portfolio-filters">
                        <div className="flex flex-wrap items-end gap-3">
                            <h3 className="flex items-center gap-2 text-[13px] font-semibold text-foreground m-0 pb-1">
                                <Filter size={14} className="text-[var(--gold-600)]" aria-hidden /> {t("filters")}
                            </h3>
                            <label className="block min-w-0 w-44">
                                <span className={labelCls}>{t("building")}</span>
                                <select data-testid="portfolio-filter-building" className={selectCls} value={selectedId} onChange={e => pick(e.target.value)}>
                                    {properties.map(p => <option key={p.id} value={p.id}>{propertyName(p, locale)}</option>)}
                                </select>
                            </label>
                            {towers.length > 1 && (
                                <label className="block min-w-0 w-36">
                                    <span className={labelCls}>{t("tower")}</span>
                                    <select data-testid="portfolio-filter-tower" className={selectCls} value={tower}
                                        onChange={e => { setTower(e.target.value); setFloor(""); setPage(0); }}>
                                        <option value="">{t("allTowers")}</option>
                                        {towers.map(b => <option key={b.id} value={b.id}>{propertyName(b, locale)}</option>)}
                                    </select>
                                </label>
                            )}
                            <label className="block min-w-0 w-28">
                                <span className={labelCls}>{t("floor")}</span>
                                <select data-testid="portfolio-filter-floor" className={selectCls} value={floor}
                                    onChange={e => { setFloor(e.target.value); setPage(0); }}>
                                    <option value="">{t("allFloors")}</option>
                                    {floors.map(f => <option key={f} value={f}>{f}</option>)}
                                </select>
                            </label>
                            <label className="block min-w-0 w-36">
                                <span className={labelCls}>{t("unitStatus")}</span>
                                <select data-testid="portfolio-filter-status" className={selectCls} value={status}
                                    onChange={e => { setStatus(e.target.value as UnitOccupancy | ""); setPage(0); }}>
                                    <option value="">{t("allStatuses")}</option>
                                    {UNIT_OCCUPANCIES.map(s => <option key={s} value={s}>{t(`status.${s}`)}</option>)}
                                </select>
                            </label>
                            <button type="button" data-testid="portfolio-refresh"
                                onClick={() => { setPage(0); setReload(r => r + 1); onRefresh(); }}
                                className="inline-flex items-center justify-center gap-2 h-7 px-3 rounded-[var(--radius)] bg-[var(--ink-900)] text-white text-[12px] font-semibold hover:opacity-90 cursor-pointer">
                                <RefreshCw size={12} aria-hidden /> {t("refresh")}
                            </button>
                            <button type="button" data-testid="portfolio-close" onClick={() => pick("")}
                                className="ms-auto inline-flex items-center gap-1.5 h-7 px-3 rounded-[var(--radius)] border border-border text-[12px] font-semibold text-[var(--ink-700)] hover:bg-[var(--sand-100)] cursor-pointer">
                                <X size={12} aria-hidden /> {t("closeDetails")}
                            </button>
                        </div>
                    </div>
                    <BuildingDetails
                        property={selected}
                        units={current?.data ?? null}
                        failed={current?.failed ?? false}
                        hasTowers={towers.length > 1}
                        canOpenProperty={canOpenProperty}
                        onPage={setPage}
                    />
                </div>
            )}
        </>
    );
}
