"use client";

import { useState, useEffect, useCallback } from "react";
import { useTranslations, useLocale } from "next-intl";
import { Plus, Pencil, Ban, Rows3 } from "lucide-react";
import { cn } from "@/lib/utils";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import { Pagination } from "@/components/ui/Pagination";
import {
    fetchParkingSpots,
    createParkingSpot,
    updateParkingSpot,
    bulkCreateParkingSpots,
    deactivateParkingSpot,
    fetchPropertyUnits,
    fetchParkingBuildingSummary,
    parseSpotNumbers,
    ApiError,
    MAX_BULK_SPOT_NUMBERS,
} from "@/lib/api/facilities";
import { NumberInput } from "@/components/ui/NumberInput";
import AccountPicker from "@/components/finance/AccountPicker";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import type { PropertyUnitRow } from "@/lib/api/facilities";
import type { BookingFeeType, ParkingBuildingSummaryDTO, ParkingSpotDTO } from "@/types/facility";
import type { BuildingOption } from "./AmenitiesTab";

interface ParkingTabProps {
    propertyId: string;
    buildings: BuildingOption[];
    canManage: boolean;
}

type FormMode = { kind: "add" } | { kind: "edit"; spot: ParkingSpotDTO } | { kind: "bulk" };

const PAGE_SIZE = 10;

/** "1204 · Tower A": the unit number, plus its building when it has one. */
function attachedLabel(s: ParkingSpotDTO): string | null {
    if (!s.attachedUnitId) return null;
    const unit = s.attachedUnitNumber ?? "";
    return s.attachedBuildingName ? `${unit} · ${s.attachedBuildingName}` : unit;
}

export function ParkingTab({ propertyId, buildings, canManage }: ParkingTabProps) {
    const t = useTranslations("Facilities");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const [rows, setRows] = useState<ParkingSpotDTO[]>([]);
    const [totalElements, setTotalElements] = useState(0);
    const [page, setPage] = useState(0);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);
    const [mode, setMode] = useState<FormMode | null>(null);
    const [spotNumber, setSpotNumber] = useState("");
    const [bulkInput, setBulkInput] = useState("");
    const [level, setLevel] = useState("");
    const [covered, setCovered] = useState(true);
    // Bay types (client demo 2026-12-01): any mix; a visitor bay is never bookable by tenants.
    const [handicap, setHandicap] = useState(false);
    const [visitor, setVisitor] = useState(false);
    const [evCharging, setEvCharging] = useState(false);
    const [summary, setSummary] = useState<ParkingBuildingSummaryDTO[] | null>(null);
    const [summaryError, setSummaryError] = useState(false);
    // F14-50: free, a fixed fee per booking, per day or per month (set when editing a spot).
    const [feeType, setFeeType] = useState<BookingFeeType>("FREE");
    const [feeAmount, setFeeAmount] = useState(0);
    // Booking fees credit this income account; null = the property default. Unchanged unless touched.
    const [incomeAccountId, setIncomeAccountId] = useState<string | null>(null);
    const [incomeAccountTouched, setIncomeAccountTouched] = useState(false);
    const [active, setActive] = useState(true);
    const [buildingIds, setBuildingIds] = useState<string[]>([]);
    // The unit the bay is attached to ("" = not attached, i.e. bookable).
    const [attachedUnitId, setAttachedUnitId] = useState("");
    // Client meeting 7 Dec 2026 (changeset 211): the vehicle using an attached bay, printed
    // on the unit's contract. Edited with the attachment; a new unit starts with none.
    const [vehiclePlate, setVehiclePlate] = useState("");
    const [propertyUnits, setPropertyUnits] = useState<PropertyUnitRow[]>([]);
    const [unitsError, setUnitsError] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);
    const [deactivating, setDeactivating] = useState<ParkingSpotDTO | null>(null);

    const loadSummary = useCallback(async () => {
        try {
            const rows = await fetchParkingBuildingSummary(propertyId);
            setSummary(Array.isArray(rows) ? rows : []);
            setSummaryError(false);
        } catch {
            setSummary(null);
            setSummaryError(true);
        }
    }, [propertyId]);

    const load = useCallback(async (p: number) => {
        loadSummary();
        setLoading(true);
        setError(null);
        try {
            const data = await fetchParkingSpots(propertyId, p, PAGE_SIZE);
            setRows(data.content);
            setTotalElements(data.totalElements);
            setPage(data.number);
        } catch (err) {
            setError(err instanceof ApiError ? err.message : t("loadError"));
        } finally {
            setLoading(false);
        }
    }, [propertyId, t, loadSummary]);

    useEffect(() => { load(0); }, [load]);

    const openMode = (m: FormMode) => {
        setMode(m);
        setFormError(null);
        if (m.kind === "edit") {
            setSpotNumber(m.spot.spotNumber);
            setLevel(m.spot.level ?? "");
            setCovered(m.spot.covered);
            setHandicap(!!m.spot.handicap);
            setVisitor(!!m.spot.visitor);
            setEvCharging(!!m.spot.evCharging);
            setFeeType(m.spot.feeType && m.spot.feeType !== "PER_HOUR" ? m.spot.feeType : "FREE");
            setIncomeAccountId(m.spot.incomeAccountId ?? null);
            setFeeAmount(m.spot.feeAmount ?? 0);
            setIncomeAccountTouched(false);
            setActive(m.spot.active);
            setBuildingIds(m.spot.buildingIds);
            setAttachedUnitId(m.spot.attachedUnitId ?? "");
            setVehiclePlate(m.spot.vehiclePlate ?? "");
        } else {
            setSpotNumber("");
            setBulkInput("");
            setLevel("");
            setCovered(true);
            setHandicap(false);
            setVisitor(false);
            setEvCharging(false);
            setActive(true);
            setBuildingIds([]);
            setAttachedUnitId("");
            setVehiclePlate("");
        }
    };

    // The unit picker is in every dialog (edit, add, bulk add): load the property's units
    // when one opens (the bay's tower scope is applied below, on what comes back).
    const dialogOpen = mode !== null;
    useEffect(() => {
        if (!dialogOpen) return;
        let cancelled = false;
        setUnitsError(false);
        fetchPropertyUnits(propertyId)
            .then(rows => { if (!cancelled) setPropertyUnits(Array.isArray(rows) ? rows : []); })
            .catch(() => { if (!cancelled) { setPropertyUnits([]); setUnitsError(true); } });
        return () => { cancelled = true; };
    }, [dialogOpen, propertyId]);

    const toggleBuilding = (id: string) => {
        setBuildingIds(ids => ids.includes(id) ? ids.filter(b => b !== id) : [...ids, id]);
    };

    const bulkCount = mode?.kind === "bulk" ? parseSpotNumbers(bulkInput).length : 0;
    const bulkOverLimit = bulkCount > MAX_BULK_SPOT_NUMBERS;

    const handleSubmit = async (e: React.FormEvent) => {
        e.preventDefault();
        if (!mode) return;
        setSubmitting(true);
        setFormError(null);
        try {
            if (mode.kind === "edit") {
                // Raw `level` (not `|| undefined`): the backend treats a
                // missing field as "unchanged" but an explicit "" as
                // "clear it", so an edit that blanks the level must send ""
                // verbatim, not fall back to omitting the field.
                //
                // A changed attachment rides on the same request (setAttachment): the
                // server detaches, applies the edit and attaches the new pick in ONE
                // transaction, so a refused part leaves the bay exactly as it was — no
                // window where it is detached and bookable. An unchanged pick sends nothing.
                const wasAttached = mode.spot.attachedUnitId ?? null;
                const changed = (attachedUnitId || null) !== wasAttached;
                await updateParkingSpot(mode.spot.id, {
                    spotNumber,
                    level,
                    covered,
                    handicap,
                    visitor,
                    evCharging,
                    active,
                    buildingIds,
                    feeType,
                    feeAmount: feeType === "FREE" ? null : feeAmount,
                    ...(incomeAccountTouched ? (incomeAccountId ? { incomeAccountId } : { clearIncomeAccount: true }) : {}),
                    ...(changed ? { setAttachment: true, attachedUnitId: attachedUnitId || null } : {}),
                    // Only an attached bay has a plate ("" clears it); detaching clears it on the server.
                    ...(attachedUnitId ? { vehiclePlate: vehiclePlate.trim() } : {}),
                });
                setMode(null);
                // Editing doesn't change row order — stay on the current page.
                load(page);
            } else if (mode.kind === "add") {
                await createParkingSpot({
                    propertyId,
                    spotNumber,
                    level: level || undefined,
                    covered,
                    handicap,
                    visitor,
                    evCharging,
                    buildingIds,
                    // Created and attached in one server transaction; omitted = bookable.
                    ...(attachedUnitId ? { attachedUnitId } : {}),
                });
                setMode(null);
                // Rows are sorted createdAt ASC (backend default), so a freshly
                // created spot is always the last row overall. `totalElements`
                // here is still the pre-create count N (state hasn't been
                // refetched yet); after insertion there are N+1 rows, so the new
                // row's 0-based index is N and its page is floor(N / PAGE_SIZE).
                load(Math.floor(totalElements / PAGE_SIZE));
            } else {
                const spotNumbers = parseSpotNumbers(bulkInput);
                if (spotNumbers.length === 0) {
                    setFormError(t("bulkEmpty"));
                    return;
                }
                if (spotNumbers.length > MAX_BULK_SPOT_NUMBERS) {
                    setFormError(t("bulkTooMany", { count: spotNumbers.length }));
                    return;
                }
                // Mirrors the single-add spotNumber input's maxLength={32} —
                // the backend column (and ParkingSpotCreateRequest validation)
                // caps spotNumber at 32 chars, but bulk entries never pass
                // through that input, so a pasted/expanded entry over the
                // limit would otherwise reach the backend and fail the whole
                // batch with a generic 400 instead of naming the culprit here.
                if (spotNumbers.some(n => n.length > 32)) {
                    setFormError(t("spotTooLong"));
                    return;
                }
                await bulkCreateParkingSpots({
                    propertyId,
                    spotNumbers,
                    level: level || undefined,
                    covered,
                    handicap,
                    visitor,
                    evCharging,
                    buildingIds,
                    // Every bay created is attached to this one unit; omitted = bookable.
                    ...(attachedUnitId ? { attachedUnitId } : {}),
                });
                setMode(null);
                // K new rows are appended at the end (createdAt ASC); the last
                // page after insertion is floor((N + K - 1) / PAGE_SIZE).
                load(Math.floor((totalElements + spotNumbers.length - 1) / PAGE_SIZE));
            }
        } catch (err) {
            // A coded refusal (e.g. the bay has bookings) reads in the user's language.
            setFormError(codedOf(err).code ? serverText(tCommon, err)
                : err instanceof ApiError ? err.message : t("saveError"));
        } finally {
            setSubmitting(false);
        }
    };

    const handleDeactivate = async () => {
        if (!deactivating) return;
        try {
            await deactivateParkingSpot(deactivating.id);
            setDeactivating(null);
            load(page);
        } catch (err) {
            setDeactivating(null);
            setError(err instanceof ApiError ? err.message : t("saveError"));
        }
    };

    const towerLabel = (s: ParkingSpotDTO) => {
        if (s.buildingIds.length === 0) return t("allTowers");
        return s.buildingIds
            .map(id => {
                const b = buildings.find(x => x.id === id);
                if (!b) return null;
                return locale === "ar" && b.nameAr ? b.nameAr : b.nameEn;
            })
            .filter(Boolean)
            .join(", ");
    };

    const buildingName = (id: string | undefined) => {
        const b = buildings.find(x => x.id === id);
        if (!b) return null;
        return locale === "ar" && b.nameAr ? b.nameAr : b.nameEn;
    };

    // Units a bay can be attached to: the property's, limited to the towers ticked in the
    // dialog when any are. The chosen unit always stays listed (even if the towers were then
    // changed to exclude it) so the select shows what will be sent; the server refuses a mismatch.
    const unitOptions: PropertyUnitRow[] = mode
        ? propertyUnits.filter(u =>
            buildingIds.length === 0 || (u.building?.id != null && buildingIds.includes(u.building.id))
            || u.id === attachedUnitId)
        : [];
    // The bay's current unit is always an option, even before (or without) the unit list:
    // otherwise the select would show "Not attached" while the state still holds the unit,
    // and choosing "Not attached" would fire no change and never detach.
    const current = mode?.kind === "edit" ? mode.spot : null;
    const currentMissing = current?.attachedUnitId
        && !unitOptions.some(u => u.id === current.attachedUnitId);

    return (
        <div>
            <div className="flex justify-between items-center mb-6">
                <h2 className="text-lg font-bold">{t("parkingTab")}</h2>
                {canManage && (
                    <div className="flex items-center gap-2">
                        <button
                            onClick={() => openMode({ kind: "add" })}
                            className="flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-full text-xs font-bold hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Plus size={14} /> {t("addSpot")}
                        </button>
                        <button
                            onClick={() => openMode({ kind: "bulk" })}
                            className="flex items-center gap-2 bg-background text-foreground px-4 py-2 rounded-full text-xs font-bold hover:bg-input transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Rows3 size={14} /> {t("bulkAddSpots")}
                        </button>
                    </div>
                )}
            </div>

            {summary && summary.length > 0 && (
                <div className="mb-6 bg-surface border border-border rounded-xl overflow-hidden" data-testid="parking-building-summary">
                    <h3 className="px-6 pt-4 text-xs font-bold text-foreground">{t("summaryTitle")}</h3>
                    <div className="overflow-x-auto">
                        <table className="w-full text-xs">
                            <thead className="text-muted font-semibold">
                                <tr>
                                    <th className="px-6 py-2 text-start">{t("summaryBuilding")}</th>
                                    <th className="px-3 py-2 text-end">{t("summaryTotal")}</th>
                                    <th className="px-3 py-2 text-end">{t("summaryAttached")}</th>
                                    <th className="px-3 py-2 text-end">{t("summaryAvailable")}</th>
                                    <th className="px-3 py-2 text-end">{t("handicap")}</th>
                                    <th className="px-3 py-2 text-end">{t("visitor")}</th>
                                    <th className="px-3 py-2 text-end">{t("evCharging")}</th>
                                </tr>
                            </thead>
                            <tbody className="divide-y divide-border">
                                {summary.map(row => (
                                    <tr key={row.buildingId ?? "all"} data-testid={`parking-summary-${row.buildingId ?? "all"}`}>
                                        <td className="px-6 py-2 font-semibold text-foreground">
                                            {row.buildingId ? (buildingName(row.buildingId) ?? row.buildingName) : t("allTowers")}
                                        </td>
                                        <td className="px-3 py-2 text-end tabular-nums">{row.total}</td>
                                        <td className="px-3 py-2 text-end tabular-nums">{row.attached}</td>
                                        <td className="px-3 py-2 text-end tabular-nums font-bold text-success">{row.available}</td>
                                        <td className="px-3 py-2 text-end tabular-nums">{row.handicap}</td>
                                        <td className="px-3 py-2 text-end tabular-nums">{row.visitor}</td>
                                        <td className="px-3 py-2 text-end tabular-nums">{row.evCharging}</td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                </div>
            )}
            {summaryError && (
                <p className="mb-4 text-xs text-muted">{t("summaryLoadError")}</p>
            )}

            {error && (
                <div className="mb-4 px-4 py-3 rounded-xl bg-error/10 text-error border border-error/20 text-xs font-semibold">
                    {error}
                </div>
            )}

            <div className="bg-surface border border-border rounded-xl overflow-hidden">
                <div className="overflow-x-auto">
                    <table className="w-full text-sm">
                        <thead className="bg-background text-muted text-xs font-semibold uppercase tracking-[0.15em]">
                            <tr>
                                <th className="px-6 py-4 text-start">{t("colSpot")}</th>
                                <th className="px-6 py-4 text-start">{t("colLevel")}</th>
                                <th className="px-6 py-4 text-start">{t("colCovered")}</th>
                                <th className="px-6 py-4 text-start">{t("colTowers")}</th>
                                <th className="px-6 py-4 text-start">{t("colAttached")}</th>
                                <th className="px-6 py-4 text-start">{t("colHeld")}</th>
                                <th className="px-6 py-4 text-start">{t("colStatus")}</th>
                                <th className="px-6 py-4 text-start">{t("colPending")}</th>
                                {canManage && <th className="px-6 py-4" />}
                            </tr>
                        </thead>
                        <tbody className="divide-y divide-border">
                            {rows.map(s => (
                                <tr key={s.id} className="hover:bg-background/50 transition-all duration-200">
                                    <td className="px-6 py-4 font-bold text-foreground">
                                        <span dir="ltr">{s.spotNumber}</span>
                                        {(s.handicap || s.visitor || s.evCharging) && (
                                            <span className="flex flex-wrap gap-1 mt-1" data-testid={`spot-types-${s.id}`}>
                                                {s.handicap && <span className="px-1.5 py-0.5 text-[10px] font-bold rounded-md bg-primary/10 text-primary">{t("handicap")}</span>}
                                                {s.visitor && <span className="px-1.5 py-0.5 text-[10px] font-bold rounded-md bg-warning/10 text-warning">{t("visitor")}</span>}
                                                {s.evCharging && <span className="px-1.5 py-0.5 text-[10px] font-bold rounded-md bg-success/10 text-success">{t("evCharging")}</span>}
                                            </span>
                                        )}
                                    </td>
                                    <td className="px-6 py-4 text-muted text-xs">{s.level || "—"}</td>
                                    <td className="px-6 py-4 text-xs font-semibold text-muted">
                                        {s.covered ? t("yes") : t("no")}
                                    </td>
                                    <td className="px-6 py-4 text-muted text-xs font-medium">{towerLabel(s)}</td>
                                    <td className="px-6 py-4 text-xs font-medium text-foreground" data-testid={`spot-attached-${s.id}`}>
                                        {s.attachedUnitId ? (
                                            <span>{t("attachedTo")} <span dir="ltr" className="font-bold">{attachedLabel(s)}</span>
                                                {s.vehiclePlate && (
                                                    <span className="block text-muted" data-testid={`spot-plate-${s.id}`}>
                                                        {t("vehicle")} <span dir="ltr">{s.vehiclePlate}</span>
                                                    </span>
                                                )}
                                            </span>
                                        ) : (
                                            <span className="text-muted">—</span>
                                        )}
                                    </td>
                                    <td className="px-6 py-4">
                                        {s.active && (s.attachedUnitId || s.visitor) ? (
                                            <span className="px-2 py-1 text-[10px] font-bold uppercase tracking-widest rounded-md bg-input text-muted">
                                                {t("notBookable")}
                                            </span>
                                        ) : s.active ? (
                                            <span className={cn(
                                                "px-2 py-1 text-[10px] font-bold uppercase tracking-widest rounded-md",
                                                s.held ? "bg-warning/10 text-warning" : "bg-success/10 text-success"
                                            )}>
                                                {s.held ? t("held") : t("available")}
                                            </span>
                                        ) : (
                                            <span className="text-muted text-xs">—</span>
                                        )}
                                    </td>
                                    <td className="px-6 py-4">
                                        <span className={cn(
                                            "px-2 py-1 text-[10px] font-bold uppercase tracking-widest rounded-md",
                                            s.active ? "bg-success/10 text-success" : "bg-error/10 text-error"
                                        )}>
                                            {s.active ? t("active") : t("inactive")}
                                        </span>
                                    </td>
                                    <td className="px-6 py-4">
                                        {s.pendingCount > 0 ? (
                                            <span className="px-2 py-1 text-[10px] font-bold rounded-md bg-warning/10 text-warning tabular-nums">
                                                {s.pendingCount}
                                            </span>
                                        ) : (
                                            <span className="text-xs text-muted">0</span>
                                        )}
                                    </td>
                                    {canManage && (
                                        <td className="px-6 py-4">
                                            <div className="flex items-center gap-1 justify-end">
                                                <button
                                                    onClick={() => openMode({ kind: "edit", spot: s })}
                                                    aria-label={t("editSpot")}
                                                    className="p-1.5 rounded hover:bg-background text-muted hover:text-foreground transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                                >
                                                    <Pencil size={13} />
                                                </button>
                                                {s.active && (
                                                    <button
                                                        onClick={() => setDeactivating(s)}
                                                        aria-label={t("deactivate")}
                                                        className="p-1.5 rounded hover:bg-error/10 text-muted hover:text-error transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                                    >
                                                        <Ban size={13} />
                                                    </button>
                                                )}
                                            </div>
                                        </td>
                                    )}
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
                {loading && (
                    <div className="text-center py-12 text-muted font-medium text-xs">{t("loading")}</div>
                )}
                {!loading && rows.length === 0 && (
                    <div className="text-center py-12 text-muted font-medium text-xs">{t("noSpots")}</div>
                )}
                {!loading && totalElements > PAGE_SIZE && (
                    <div className="px-6 pb-4">
                        <Pagination
                            currentPage={page + 1}
                            totalItems={totalElements}
                            itemsPerPage={PAGE_SIZE}
                            onPageChange={(p) => load(p - 1)}
                        />
                    </div>
                )}
            </div>

            {/* Add / Edit / Bulk dialog */}
            {mode && (
                <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40" onClick={() => setMode(null)} onKeyDown={(e) => { if (e.key === 'Escape') setMode(null); }}>
                    <div className="bg-surface rounded-xl border border-border shadow-xl w-full max-w-lg mx-4 p-6" onClick={(e) => e.stopPropagation()}>
                        <h3 className="text-lg font-bold text-foreground mb-4">
                            {mode.kind === "edit" ? t("editSpot") : mode.kind === "bulk" ? t("bulkAddSpots") : t("addSpot")}
                        </h3>
                        <form onSubmit={handleSubmit} className="space-y-4">
                            {mode.kind === "bulk" ? (
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("spotNumbers")} *</label>
                                    <textarea
                                        required
                                        rows={3}
                                        placeholder="B1-01, B1-02, P10-P20"
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 resize-none font-mono"
                                        value={bulkInput}
                                        onChange={e => setBulkInput(e.target.value)}
                                        dir="ltr"
                                    />
                                    <p className="text-[10px] text-muted mt-1">{t("bulkHint")}</p>
                                    {bulkCount > 0 && (
                                        <p className={cn("text-[10px] font-bold mt-1", bulkOverLimit ? "text-error" : "text-primary")}>
                                            {bulkOverLimit ? t("bulkTooMany", { count: bulkCount }) : t("bulkPreview", { count: bulkCount })}
                                        </p>
                                    )}
                                </div>
                            ) : (
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("spotNumber")} *</label>
                                    <input
                                        required
                                        maxLength={32}
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                        value={spotNumber}
                                        onChange={e => setSpotNumber(e.target.value)}
                                        dir="ltr"
                                    />
                                </div>
                            )}
                            <div className="grid grid-cols-2 gap-4 items-end">
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("level")}</label>
                                    <input
                                        maxLength={32}
                                        placeholder={t("levelPlaceholder")}
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                        value={level}
                                        onChange={e => setLevel(e.target.value)}
                                        dir="ltr"
                                    />
                                </div>
                                <label className="flex items-center gap-2 cursor-pointer pb-2">
                                    <input
                                        type="checkbox"
                                        checked={covered}
                                        onChange={e => setCovered(e.target.checked)}
                                        className="accent-[var(--gold-500)]"
                                    />
                                    <span className="text-xs font-semibold text-foreground">{t("covered")}</span>
                                </label>
                            </div>
                            <fieldset>
                                <legend className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("bayTypes")}</legend>
                                <div className="flex flex-wrap gap-4">
                                    {([
                                        ["handicap", handicap, setHandicap],
                                        ["visitor", visitor, setVisitor],
                                        ["evCharging", evCharging, setEvCharging],
                                    ] as const).map(([key, checked, set]) => (
                                        <label key={key} className="flex items-center gap-2 cursor-pointer">
                                            <input
                                                type="checkbox"
                                                checked={checked}
                                                data-testid={`spot-type-${key}`}
                                                onChange={e => set(e.target.checked)}
                                                className="accent-[var(--gold-500)]"
                                            />
                                            <span className="text-xs font-semibold text-foreground">{t(key)}</span>
                                        </label>
                                    ))}
                                </div>
                                {visitor && <p className="text-[10px] text-muted mt-1">{t("visitorHint")}</p>}
                            </fieldset>
                            {mode.kind === "edit" && (
                                <p className="text-xs text-muted" data-testid="spot-current-attachment">
                                    {mode.spot.attachedUnitId
                                        ? <>{t("attachedTo")} <span dir="ltr" className="font-bold text-foreground">{attachedLabel(mode.spot)}</span></>
                                        : t("notAttachedNote")}
                                </p>
                            )}
                            {mode.kind === "edit" && (
                                <div className="grid grid-cols-2 gap-3">
                                    <label className="text-xs font-semibold text-foreground">
                                        {t("feeType")}
                                        <select className="mt-1 w-full bg-input border border-border rounded-lg px-3 py-2 text-xs"
                                                value={feeType} data-testid="spot-fee-type"
                                                onChange={e => setFeeType(e.target.value as BookingFeeType)}>
                                            <option value="FREE">{t("fee.FREE")}</option>
                                            <option value="PER_BOOKING">{t("fee.PER_BOOKING")}</option>
                                            <option value="PER_DAY">{t("fee.PER_DAY")}</option>
                                            <option value="PER_MONTH">{t("fee.PER_MONTH")}</option>
                                        </select>
                                    </label>
                                    {feeType !== "FREE" && (
                                        <label className="text-xs font-semibold text-foreground">
                                            {t("feeAmount")}
                                            <NumberInput money={{ allowZero: true }} showZero data-testid="spot-fee-amount"
                                                   className="mt-1 w-full bg-input border border-border rounded-lg px-3 py-2 text-xs"
                                                   value={feeAmount} onChange={(v) => setFeeAmount(v)} />
                                        </label>
                                    )}
                                    <div className="col-span-2 text-xs font-semibold text-foreground" data-testid="spot-income-account">
                                        {t("incomeAccount")}
                                        <div className="mt-1 font-normal">
                                            <AccountPicker value={incomeAccountId} accountType="INCOME" propertyId={propertyId}
                                                           onChange={(id) => { setIncomeAccountId(id || null); setIncomeAccountTouched(true); }} />
                                        </div>
                                        <p className="text-[10px] text-muted font-normal mt-1">{t("incomeAccountHint")}</p>
                                    </div>
                                </div>
                            )}
                            {mode.kind === "edit" && (
                                <label className="flex items-center gap-2 cursor-pointer">
                                    <input
                                        type="checkbox"
                                        checked={active}
                                        onChange={e => setActive(e.target.checked)}
                                        className="accent-[var(--gold-500)]"
                                    />
                                    <span className="text-xs font-semibold text-foreground">{t("active")}</span>
                                </label>
                            )}
                            <div>
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1" htmlFor="spot-attached-unit">{t("attachedUnit")}</label>
                                <select
                                    id="spot-attached-unit"
                                    data-testid="spot-attached-unit"
                                    value={attachedUnitId}
                                    onChange={e => {
                                        setAttachedUnitId(e.target.value);
                                        // Another unit's vehicle: the plate does not carry over.
                                        if (mode.kind === "edit") {
                                            setVehiclePlate(e.target.value === (mode.spot.attachedUnitId ?? "")
                                                ? mode.spot.vehiclePlate ?? "" : "");
                                        }
                                    }}
                                    className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                >
                                    <option value="">{t("notAttachedOption")}</option>
                                    {currentMissing && current?.attachedUnitId && (
                                        <option value={current.attachedUnitId}>
                                            {current.attachedBuildingName
                                                ? `${current.attachedUnitNumber ?? ""} · ${current.attachedBuildingName}`
                                                : current.attachedUnitNumber ?? current.attachedUnitId}
                                        </option>
                                    )}
                                    {unitOptions.map(u => {
                                        const b = buildingName(u.building?.id);
                                        return (
                                            <option key={u.id} value={u.id}>{b ? `${u.unitNumber} · ${b}` : u.unitNumber}</option>
                                        );
                                    })}
                                </select>
                                <p className="text-[10px] text-muted mt-1">{t("attachedUnitHint")}</p>
                                {mode.kind === "edit" && (attachedUnitId || null) !== (mode.spot.attachedUnitId ?? null) && attachedUnitId && (
                                    <p className="text-[10px] font-semibold text-warning mt-1" data-testid="spot-attachment-change-note">{t("attachmentChangeNote")}</p>
                                )}
                                {unitsError && <p className="text-[10px] font-semibold text-error mt-1">{t("unitsLoadError")}</p>}
                            </div>
                            {mode.kind === "edit" && attachedUnitId && (
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1" htmlFor="spot-vehicle-plate">{t("vehiclePlate")}</label>
                                    <input
                                        id="spot-vehicle-plate"
                                        data-testid="spot-vehicle-plate"
                                        type="text"
                                        dir="ltr"
                                        maxLength={32}
                                        value={vehiclePlate}
                                        onChange={e => setVehiclePlate(e.target.value)}
                                        placeholder={t("vehiclePlatePlaceholder")}
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                    />
                                    <p className="text-[10px] text-muted mt-1">{t("vehiclePlateHint")}</p>
                                </div>
                            )}
                            <div>
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("towers")}</label>
                                <p className="text-[10px] text-muted mb-2">{t("towersHint")}</p>
                                <div className="flex flex-wrap gap-2">
                                    {buildings.map(b => {
                                        const selected = buildingIds.includes(b.id);
                                        return (
                                            <button
                                                type="button"
                                                key={b.id}
                                                onClick={() => toggleBuilding(b.id)}
                                                className={cn(
                                                    "px-3 py-1.5 rounded-full text-[11px] font-bold border transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none",
                                                    selected
                                                        ? "bg-primary/10 text-primary border-primary/30"
                                                        : "bg-input text-muted border-border hover:text-foreground"
                                                )}
                                            >
                                                {locale === "ar" && b.nameAr ? b.nameAr : b.nameEn}
                                            </button>
                                        );
                                    })}
                                    {buildings.length === 0 && (
                                        <span className="text-xs text-muted italic">{t("allTowers")}</span>
                                    )}
                                </div>
                            </div>
                            {formError && (
                                <p className="text-xs font-semibold text-error">{formError}</p>
                            )}
                            <div className="flex justify-end gap-2 pt-2">
                                <button
                                    type="button"
                                    onClick={() => setMode(null)}
                                    className="px-4 py-2 text-xs font-bold text-muted cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg transition-all duration-200"
                                >
                                    {t("cancel")}
                                </button>
                                <button
                                    type="submit"
                                    disabled={submitting || (mode.kind === "bulk" && bulkOverLimit)}
                                    className="px-4 py-2 bg-primary text-white rounded-lg text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed"
                                >
                                    {submitting ? t("saving") : t("save")}
                                </button>
                            </div>
                        </form>
                    </div>
                </div>
            )}

            <ConfirmDialog
                isOpen={deactivating !== null}
                onClose={() => setDeactivating(null)}
                onConfirm={handleDeactivate}
                title={t("deactivateSpotTitle")}
                description={t("deactivateConfirm")}
                confirmText={t("deactivate")}
                isDestructive
            />
        </div>
    );
}
