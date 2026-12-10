"use client";

import { Suspense, useState, useEffect, use, useSyncExternalStore } from "react";
import { useSearchParams } from "next/navigation";
import { useSession } from "next-auth/react";
import { useTranslations } from "next-intl";
import { Plus, X, Building, Info, LayoutList, Ruler, Hash, Users, CreditCard, ArrowLeft, Activity, Loader2, BookOpen, Pencil } from "lucide-react";
import { cn } from "@/lib/utils";
import CardFlip from "@/components/ui/card-flip";
import { Link } from "@/i18n/routing";
import { formatCurrency, formatCurrencyCompact, formatDate } from "@/lib/format";
import { ApiError, throwIfNotOk } from "@/lib/api/facilities";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { NumberInput } from "@/components/ui/NumberInput";
import { MONEY_MAX_12_2 } from "@/lib/money";
import { TowerSelect } from "@/components/ui/TowerSelect";
import type { Page } from "@/lib/api/ledger";
import { idParam, stripInvalidIdParams } from "@/lib/urlIds";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { isAbortError } from "@/lib/api/abort";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { dewaProblem, normaliseDewa } from "@/lib/units/dewa";
import { AREA_UNITS, type AreaUnit, formatArea, toSqft } from "@/lib/units/area";
import { serverText } from "@/components/finance/bankrec/serverText";
import { ExpectedRentCell } from "@/components/units/ExpectedRentCell";
import { BulkExpectedRentDialog } from "@/components/units/BulkExpectedRentDialog";

/** The units page's own page size, for the pages-loop below (S16-02). */
const UNITS_PAGE_SIZE = 200;
const UNITS_MAX_PAGES = 25;

/** S16-02: the tower (buildingId) filter's tiny URL store (see the Contracts list). */
const urlListeners = new Set<() => void>();
function subscribeUrl(cb: () => void) {
    urlListeners.add(cb);
    window.addEventListener("popstate", cb);
    return () => {
        urlListeners.delete(cb);
        window.removeEventListener("popstate", cb);
    };
}

type UnitOccupancy = "OCCUPIED" | "RESERVED" | "VACANT" | "MAINTENANCE";

type Unit = {
    id: string;
    unitNumber: string;
    type: string;
    sizeSqft: number;
    /** Changeset 209: the unit the size was entered in; sizeSqft is always square feet. */
    areaUnit?: AreaUnit;
    status: string;
    /** Derived by date (occupied = a posted lease covers today); falls back to `status` on an older API response. */
    occupancy?: UnitOccupancy;
    nextLeaseStart?: string | null;
    nextTenantName?: string | null;
    expectedRent: number;
    actualRent: number;
    currentTenantName?: string;
    dewaPremiseNumber?: string | null;
};

/** The badge/back-panel text for a unit's occupancy, translated. */
function occupancyLabel(u: Unit, t: (key: string, values?: Record<string, string>) => string): string {
    const occ = u.occupancy ?? u.status;
    switch (occ) {
        case "RESERVED":
            if (!u.nextLeaseStart) return t("reservedStatus");
            return u.nextTenantName
                ? t("reservedFromBadge", { date: formatDate(u.nextLeaseStart), tenant: u.nextTenantName })
                : t("reservedFromBadgeNoTenant", { date: formatDate(u.nextLeaseStart) });
        case "OCCUPIED":
            return t("occupied");
        case "MAINTENANCE":
            return t("maintenanceStatus");
        case "VACANT":
            return t("vacant");
        default:
            return occ;
    }
}

export default function UnitsPage({ params }: { params: Promise<{ id: string }> }) {
    return (
        <Suspense fallback={null}>
            <UnitsPageInner params={params} />
        </Suspense>
    );
}

function UnitsPageInner({ params }: { params: Promise<{ id: string }> }) {
    const { id: propertyId } = use(params);
    const t = useTranslations("MasterData");
    const tCommon = useTranslations("Common");
    const { data: session } = useSession();
    const canSetDewa = hasPermission(session?.user?.role as UserRole | undefined, "canSetUnitDewaPremise");
    const canViewLedger = hasPermission(session?.user?.role as UserRole | undefined, "canAccessFinance");
    const canPriceUnits = hasPermission(session?.user?.role as UserRole | undefined, "canCreateProperties");
    const [showBulkRent, setShowBulkRent] = useState(false);
    // S16-02: the tower (Building) filter, in the URL so a link/bookmark keeps
    // it — same pattern as the Contracts list's URL-persisted filters:
    // `useSearchParams` re-renders this page on a same-route navigation (a
    // link changing the query); the value itself is read from `location.search`
    // (empty on the server, so hydration matches) and written with
    // `history.replaceState`, no full navigation.
    useSearchParams();
    const urlSearch = useSyncExternalStore(subscribeUrl, () => window.location.search, () => "");
    // Break round 1: a malformed ?buildingId= is no filter, and is dropped from the URL.
    const buildingFilter = idParam(new URLSearchParams(urlSearch).get("buildingId"));
    useEffect(() => {
        if (stripInvalidIdParams(["buildingId"])) urlListeners.forEach(l => l());
    }, [urlSearch]);
    const setBuildingFilter = (id: string) => {
        const url = new URL(window.location.href);
        if (id) url.searchParams.set("buildingId", id); else url.searchParams.delete("buildingId");
        window.history.replaceState(window.history.state, "", url.toString());
        urlListeners.forEach(l => l());
    };
    const [units, setUnits] = useState<Unit[]>([]);
    // R1 P3-1: `loading` gates only the very first load's skeleton — the grid
    // (from the last successful read) stays on screen through every refetch
    // after that, since a tower/property change no longer needs to blank it.
    const [loading, setLoading] = useState(true);
    const [refreshing, setRefreshing] = useState(false);
    const [loadError, setLoadError] = useState<string | null>(null);
    // R1 P2-2: once the Tower select reports it isn't showing (no towers, or
    // GET /buildings/property/{id} refuses this role, e.g. ACCOUNTANT), any
    // buildingId left in the URL is dropped — an active filter must always
    // have a control that can clear it.
    const onTowerAvailability = (available: boolean) => {
        if (!available && buildingFilter) setBuildingFilter("");
    };
    const [showForm, setShowForm] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);
    const [formData, setFormData] = useState({
        unitNumber: "",
        type: "BHK1",
        sizeSqft: 0,
        areaUnit: "SQFT" as AreaUnit,
        expectedRent: 0,
        actualRent: 0,
        status: "VACANT",
        currentTenantName: "",
        dewaPremiseNumber: "",
        property: { id: propertyId }
    });

    // Inline DEWA edit: one unit at a time.
    const [dewaEditId, setDewaEditId] = useState<string | null>(null);
    const [dewaDraft, setDewaDraft] = useState("");
    const [dewaError, setDewaError] = useState<string | null>(null);
    const [dewaSaving, setDewaSaving] = useState(false);

    // R1 P3-1: a request counter, so a tower/property change that reorders
    // responses never lets a stale page overwrite what a newer one already set.
    // Break round 3, F1: the older read is also aborted, and unmount retires it.
    const beginUnits = useLatestRequest();

    useEffect(() => {
        fetchUnits();
        // eslint-disable-next-line react-hooks/exhaustive-deps -- fetchUnits reads propertyId/buildingFilter directly
    }, [propertyId, buildingFilter]);

    // S16-02: GET /units/paged?propertyId=&buildingId=, a page at a time (the
    // card grid below still shows every unit of the property/tower, as the old
    // unpaged /units/property/{id} did — the loop just avoids ever asking the
    // server for an unbounded page).
    const fetchUnits = async () => {
        const { signal, isCurrent } = beginUnits();
        (units.length === 0 ? setLoading : setRefreshing)(true);
        try {
            const rows: Unit[] = [];
            let truncated = false;
            for (let page = 0; page < UNITS_MAX_PAGES; page++) {
                const sp = new URLSearchParams({ propertyId, page: String(page), size: String(UNITS_PAGE_SIZE) });
                if (buildingFilter) sp.set("buildingId", buildingFilter);
                const res = await fetch(`/api/proxy/v1/units/paged?${sp.toString()}`, { signal });
                if (!isCurrent()) return;
                if (!res.ok) {
                    // A non-2xx used to leave the state at its initial empty
                    // value, so a failed request rendered as "nothing here".
                    setLoadError(tCommon("loadFailedUnits"));
                    return;
                }
                const data: Page<Unit> = await res.json();
                rows.push(...(data.content ?? []));
                if (page + 1 >= (data.totalPages ?? 1)) break;
                if (page + 1 >= UNITS_MAX_PAGES) truncated = true;
            }
            if (!isCurrent()) return;
            setUnits(rows);
            if (truncated) console.warn(`Units list truncated at ${rows.length} rows for property ${propertyId}`);
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            // A real network failure is a failed load, not "no units".
            console.error(err);
            setLoadError(tCommon("loadFailedUnits"));
        } finally {
            if (isCurrent()) { setLoading(false); setRefreshing(false); }
        }
    };

    const handleSubmit = async (ev: React.FormEvent) => {
        ev.preventDefault();
        setSubmitting(true);
        setFormError(null);
        if (dewaProblem(formData.dewaPremiseNumber)) {
            setFormError(tCommon("errors.unit.dewaInvalid"));
            setSubmitting(false);
            return;
        }
        try {
            const { dewaPremiseNumber, sizeSqft, ...others } = formData;
            // Changeset 209: sizeSqft is always square feet; areaUnit is what was typed.
            const rest = { ...others, sizeSqft: sizeSqft ? toSqft(sizeSqft, formData.areaUnit) : sizeSqft };
            const dewa = normaliseDewa(dewaPremiseNumber);
            const res = await fetch("/api/proxy/v1/units", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(dewa ? { ...rest, dewaPremiseNumber: dewa } : rest)
            });
            await throwIfNotOk(res);
            setShowForm(false);
            fetchUnits();
            setFormData({
                unitNumber: "",
                type: "BHK1",
                sizeSqft: 0,
                areaUnit: "SQFT" as AreaUnit,
                expectedRent: 0,
                actualRent: 0,
                status: "VACANT",
                currentTenantName: "",
                dewaPremiseNumber: "",
                property: { id: propertyId }
            });
        } catch (err) {
            console.error(err);
            setFormError(err instanceof ApiError ? serverText(tCommon, err) : "Failed to create property. Please try again.");
        } finally {
            setSubmitting(false);
        }
    };

    const saveDewa = async (unitId: string) => {
        if (dewaProblem(dewaDraft)) {
            setDewaError(tCommon("errors.unit.dewaInvalid"));
            return;
        }
        const value = normaliseDewa(dewaDraft);
        setDewaSaving(true);
        setDewaError(null);
        try {
            const res = await fetch(`/api/proxy/v1/units/${unitId}/dewa-premise-number`, {
                method: "PUT",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ dewaPremiseNumber: value === "" ? null : value }),
            });
            await throwIfNotOk(res);
            const saved: Unit = await res.json();
            setUnits(prev => prev.map(u => (u.id === unitId ? { ...u, dewaPremiseNumber: saved.dewaPremiseNumber ?? null } : u)));
            setDewaEditId(null);
        } catch (err) {
            setDewaError(serverText(tCommon, err));
        } finally {
            setDewaSaving(false);
        }
    };

    const reload = () => {
        setLoadError(null);
        fetchUnits();
    };

    return (
        <div className="p-8 max-w-7xl mx-auto">
            {loadError && <LoadErrorBanner message={loadError} onRetry={reload} />}
            <div className="flex flex-col md:flex-row md:items-center justify-between gap-4 mb-10">
                <div>
                    <Link href="/dashboard/properties" className="flex items-center gap-1.5 text-[10px] font-bold text-primary uppercase tracking-widest mb-4 hover:-translate-x-1 transition-transform cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded">
                        <ArrowLeft size={12} />
                        Back to Projects
                    </Link>
                    <h1 className="text-xl font-bold text-foreground tracking-tight mb-1">{t("properties")}</h1>
                    <p className="text-xs text-muted font-medium tracking-tight">Manage individual properties within this project.</p>
                </div>
                <div className="flex items-center gap-2 self-start">
                    <TowerSelect propertyId={propertyId} value={buildingFilter} onChange={setBuildingFilter} testId="units-building-filter" onAvailabilityChange={onTowerAvailability} />
                    {refreshing && <Loader2 size={14} className="animate-spin text-muted" data-testid="units-refreshing" />}
                    {canPriceUnits && (
                        <button
                            onClick={() => setShowBulkRent(true)}
                            data-testid="units-page-bulk-rent"
                            className="flex items-center gap-2 bg-background text-foreground px-5 py-2.5 rounded-full text-xs font-bold hover:bg-input transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <CreditCard size={14} />
                            {t("bulkEditRent")}
                        </button>
                    )}
                    <button
                        onClick={() => { setFormError(null); setShowForm(true); }}
                        className="flex items-center gap-2 bg-primary text-primary-foreground px-5 py-2.5 rounded-full text-xs font-bold hover:opacity-90 transition-all duration-200 active:scale-95 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                    >
                        <Plus size={14} />
                        {t("addProperty")}
                    </button>
                </div>
            </div>

            {showBulkRent && (
                <BulkExpectedRentDialog
                    open
                    onClose={() => setShowBulkRent(false)}
                    onDone={fetchUnits}
                    projects={[{ id: propertyId, label: "" }]}
                    fixedProjectId={propertyId}
                    fixedBuildingId={buildingFilter || undefined}
                    units={units}
                />
            )}

            {showForm && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-8 max-w-md w-full shadow-2xl border border-border relative">
                        <button onClick={() => setShowForm(false)} aria-label="Close" className="absolute right-6 top-6 p-2 text-muted hover:text-foreground transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg"><X size={18} /></button>
                        <h2 className="text-lg font-bold mb-1 text-foreground leading-tight">{t("addProperty")}</h2>
                        <p className="text-xs text-muted mb-8 font-medium">Add a new inventory unit to this project.</p>

                        <form onSubmit={handleSubmit} className="space-y-5">
                            <div className="grid grid-cols-2 gap-4">
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ml-1">{t("unitNumber")}</label>
                                    <input required placeholder="e.g. 101" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.unitNumber} onChange={ev => setFormData({ ...formData, unitNumber: ev.target.value })} />
                                </div>
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ml-1">{t("status")}</label>
                                    <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.status} onChange={ev => setFormData({ ...formData, status: ev.target.value })}>
                                        <option value="VACANT">Vacant</option>
                                        <option value="OCCUPIED">Occupied</option>
                                        <option value="MAINTENANCE">Maintenance</option>
                                    </select>
                                </div>
                            </div>
                            <div className="grid grid-cols-2 gap-4">
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ml-1">{t("expectedRent")}</label>
                                    <NumberInput money={{ allowZero: true, max: MONEY_MAX_12_2 }} showZero placeholder="AED" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.expectedRent} onChange={(v) => setFormData({ ...formData, expectedRent: v })} />
                                </div>
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ml-1">{t("sizeSqft")}</label>
                                    <div className="flex gap-2">
                                        <NumberInput placeholder="0" className="w-full min-w-0 bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.sizeSqft} onChange={(v) => setFormData({ ...formData, sizeSqft: v })} />
                                        <select data-testid="unit-area-unit" aria-label={t("areaUnit")} className="bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={formData.areaUnit} onChange={ev => setFormData({ ...formData, areaUnit: ev.target.value as AreaUnit })}>
                                            {AREA_UNITS.map(au => <option key={au} value={au}>{t(`areaUnit${au}`)}</option>)}
                                        </select>
                                    </div>
                                </div>
                            </div>
                            <div>
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ml-1">{t("dewaPremiseNumber")}</label>
                                <input data-testid="unit-dewa" dir="ltr" inputMode="numeric" placeholder={t("dewaPremiseHint")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.dewaPremiseNumber} onChange={ev => setFormData({ ...formData, dewaPremiseNumber: ev.target.value })} />
                            </div>
                            {formError && (
                                <div className="bg-error/10 border border-error/30 rounded-lg px-4 py-3 text-xs text-error">
                                    {formError}
                                </div>
                            )}
                            <div className="flex justify-end gap-3 mt-4">
                                <button type="button" onClick={() => setShowForm(false)} className="px-6 py-3 rounded-xl text-xs font-bold text-muted cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200">{t("cancel")}</button>
                                <button type="submit" disabled={submitting} className="px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed">{submitting ? "Creating..." : t("create")}</button>
                            </div>
                        </form>
                    </div>
                </div>
            )}

            <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-6">
                {loading ? (
                    Array.from({ length: 4 }).map((_, i) => (
                        <div key={i} className="h-[360px] bg-surface rounded-xl border border-border p-6 animate-pulse">
                            <div className="flex justify-between items-start mb-8">
                                <div className="w-10 h-10 bg-background rounded-xl" />
                                <div className="w-16 h-5 bg-background rounded-lg" />
                            </div>
                            <div className="mb-6">
                                <div className="h-3 w-20 bg-background rounded mb-2" />
                                <div className="h-6 w-28 bg-input rounded" />
                            </div>
                            <div className="border-t border-border pt-4 flex gap-4">
                                <div className="h-3 w-16 bg-background rounded" />
                                <div className="h-3 w-20 bg-background rounded" />
                            </div>
                        </div>
                    ))
                ) : units.map(u => {
                    const occ = u.occupancy ?? u.status;
                    return (
                    <CardFlip
                        key={u.id}
                        className="h-[360px] transition-all duration-200"
                        front={
                            <div className="h-full flex flex-col justify-between">
                                <div className="flex justify-between items-start gap-2">
                                    <div className="w-10 h-10 bg-background rounded-xl flex items-center justify-center text-muted border border-border shrink-0">
                                        <Building size={20} />
                                    </div>
                                    <span
                                        data-testid={`unit-status-badge-${u.id}`}
                                        className={cn(
                                        "px-2.5 py-1 rounded-lg text-[9px] font-bold border text-end",
                                        occ === 'RESERVED' ? 'normal-case tracking-normal' : 'uppercase tracking-widest',
                                        occ === 'VACANT' ? 'bg-success/10 text-success border-success/20' :
                                            occ === 'OCCUPIED' ? 'bg-primary/5 text-primary border-primary/10' :
                                                occ === 'RESERVED' ? 'bg-[var(--gold-500)]/10 text-[var(--gold-700)] border-[var(--gold-500)]/20' :
                                                    'bg-warning/10 text-warning border-warning/20'
                                    )}>
                                        {occupancyLabel(u, t)}
                                    </span>
                                </div>
                                <div>
                                    <p className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">Unit Number</p>
                                    <h3 className="text-xl font-bold text-foreground tracking-tight">#{u.unitNumber}</h3>
                                </div>
                                <div className="flex items-center gap-4 border-t border-border pt-4 mt-4">
                                    <div className="flex items-center gap-1.5">
                                        <LayoutList size={12} className="text-muted" />
                                        <span className="text-[10px] font-bold text-muted uppercase">{u.type}</span>
                                    </div>
                                    <div className="flex items-center gap-1.5">
                                        <Ruler size={12} className="text-muted" />
                                        <bdi dir="ltr" className="text-[10px] font-bold text-muted">{formatArea(u.sizeSqft, u.areaUnit, au => t(`areaUnit${au}`))}</bdi>
                                    </div>
                                </div>
                            </div>
                        }
                        back={
                            <div className="h-full flex flex-col">
                                <h4 className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-2 flex items-center gap-2">
                                    <Info size={12} />
                                    Property Details
                                </h4>
                                {/* The card is a fixed height: the details scroll so the ledger link and Edit Details stay reachable. */}
                                <div className="space-y-2 flex-1 min-h-0 overflow-y-auto">

                                    <div className="bg-surface/50 rounded-xl p-3 border border-border">
                                        <div className="flex items-center gap-2 mb-1">
                                            <Users size={12} className="text-primary/40" />
                                            <span className="text-[9px] font-bold text-muted uppercase">{occ === 'OCCUPIED' ? t('currentTenant') : t('status')}</span>
                                        </div>
                                        <p className="text-xs font-bold text-foreground">
                                            {occ === 'OCCUPIED'
                                                ? (u.currentTenantName || '—')
                                                : occ === 'RESERVED'
                                                    ? t('reservedStatus')
                                                    : occ === 'MAINTENANCE'
                                                        ? t('underMaintenance')
                                                        : t('readyToLease')}
                                        </p>
                                        {occ === 'OCCUPIED' && u.nextLeaseStart && (
                                            <p className="text-[10px] text-muted mt-1" data-testid={`unit-next-lease-${u.id}`}>
                                                {t('nextTenantFrom', { tenant: u.nextTenantName || '—', date: formatDate(u.nextLeaseStart) })}
                                            </p>
                                        )}
                                    </div>
                                    <div className="grid grid-cols-2 gap-3">
                                        <div className="bg-surface/50 rounded-xl p-3 border border-border relative overflow-hidden">
                                            <div className="absolute top-0 left-0 right-0 h-[2px] bg-accent" />
                                            <div className="flex items-center gap-2 mb-1">
                                                <CreditCard size={12} className="text-primary/40" />
                                                <span className="text-[9px] font-bold text-muted uppercase">Target Rent</span>
                                            </div>
                                            <p className="text-xs font-bold text-foreground">
                                                <ExpectedRentCell unitId={u.id} value={u.expectedRent} canEdit={canPriceUnits}
                                                    onSaved={rent => setUnits(prev => prev.map(x => (x.id === u.id ? { ...x, expectedRent: rent } : x)))} />
                                            </p>
                                        </div>
                                        <div className="bg-surface/50 rounded-xl p-3 border border-border relative overflow-hidden">
                                            <div className="absolute top-0 left-0 right-0 h-[2px] bg-accent" />
                                            <div className="flex items-center gap-2 mb-1">
                                                <Activity size={12} className="text-primary/40" />
                                                <span className="text-[9px] font-bold text-muted uppercase">Actual Rent</span>
                                            </div>
                                            <p className="text-xs font-bold text-foreground">{formatCurrencyCompact(u.actualRent)}</p>
                                        </div>
                                    </div>
                                    <div className="bg-surface/50 rounded-xl px-3 py-2 border border-border">
                                        <span className="text-[9px] font-bold text-muted uppercase">{t("dewaPremiseNumber")}</span>
                                        {dewaEditId === u.id ? (
                                            <div className="mt-1">
                                                <div className="flex items-center gap-2">
                                                    <input data-testid={`unit-dewa-input-${u.id}`} dir="ltr" inputMode="numeric" autoFocus aria-label={t("dewaPremiseNumber")} className="min-w-0 flex-1 bg-input border border-border px-2 py-1 rounded-lg text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={dewaDraft} onChange={ev => setDewaDraft(ev.target.value)} />
                                                    <button type="button" data-testid={`unit-dewa-save-${u.id}`} disabled={dewaSaving} onClick={() => saveDewa(u.id)} className="px-2 py-1 rounded-lg bg-primary text-primary-foreground text-[10px] font-bold cursor-pointer disabled:opacity-50">{t("dewaSave")}</button>
                                                    <button type="button" aria-label={t("cancel")} onClick={() => setDewaEditId(null)} className="p-1 text-muted cursor-pointer"><X size={12} /></button>
                                                </div>
                                                {dewaError && <p data-testid={`unit-dewa-error-${u.id}`} className="text-[10px] text-error mt-1">{dewaError}</p>}
                                            </div>
                                        ) : (
                                            <div className="flex items-center justify-between gap-2">
                                                <p className="text-xs font-bold text-foreground">
                                                    {u.dewaPremiseNumber
                                                        ? <span dir="ltr" data-testid={`unit-dewa-value-${u.id}`}>{u.dewaPremiseNumber}</span>
                                                        : <span data-testid={`unit-dewa-value-${u.id}`} className="text-muted font-medium">{t("dewaNotSet")}</span>}
                                                </p>
                                                {canSetDewa && (
                                                    <button type="button" data-testid={`unit-dewa-edit-${u.id}`} aria-label={t("dewaEdit")} onClick={() => { setDewaEditId(u.id); setDewaDraft(u.dewaPremiseNumber ?? ""); setDewaError(null); }} className="p-1 text-muted hover:text-foreground cursor-pointer"><Pencil size={12} /></button>
                                                )}
                                            </div>
                                        )}
                                    </div>
                                </div>
                                {canViewLedger && (
                                    <Link
                                        href={`/dashboard/finance/general-ledger?propertyId=${propertyId}&unitId=${u.id}`}
                                        data-testid={`unit-ledger-link-${u.id}`}
                                        className="mt-2 w-full py-2.5 rounded-xl bg-surface border border-border text-foreground text-[10px] font-bold uppercase tracking-widest hover:bg-input transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none flex items-center justify-center gap-1.5"
                                    >
                                        <BookOpen size={12} />
                                        {t("viewLedger")}
                                    </Link>
                                )}
                                <button className="mt-2 w-full py-2.5 rounded-xl bg-primary text-white text-[10px] font-bold uppercase tracking-widest hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none">
                                    Edit Details
                                </button>
                            </div>
                        }
                    />
                    );
                })}
            </div>

            {!loading && units.length === 0 && (
                <div className="p-20 text-center flex flex-col items-center bg-background border border-dashed border-border rounded-xl">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted mb-6">
                        <Building size={32} />
                    </div>
                    <p className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-6">
                        No properties in this project
                    </p>
                    <button onClick={() => setShowForm(true)} className="text-xs font-bold text-primary border-b-2 border-primary pb-0.5 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded transition-all duration-200">
                        {t("addProperty")}
                    </button>
                </div>
            )}
        </div>
    );
}
