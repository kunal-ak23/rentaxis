"use client";

import { useEffect, useMemo, useState } from "react";
import { useTranslations } from "next-intl";
import { Plus, Trash2 } from "lucide-react";
import { NumberInput } from "@/components/ui/NumberInput";
import { fetchContractBays } from "@/lib/api/facilities";
import type { ChargeType } from "@/lib/api/leasing";
import type { ParkingSpotDTO } from "@/types/facility";
import type { LineRow } from "./leaseMath";

/**
 * The role of the charge type an additional bay is rented on (changeset 219). Found by
 * role, not code: an organisation whose own ADDITIONAL_PARKING_FEE code is on another
 * role has the type under another code.
 */
export const ADDITIONAL_PARKING_ROLE = "ADDITIONAL_PARKING_INCOME";

const field =
    "w-full bg-input border border-border rounded-lg px-2 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";

/** The lines that rent an additional bay. */
export function bayRows(rows: LineRow[]): LineRow[] {
    return rows.filter(r => !!r.parkingSpotId || r.parkingSpotId === "");
}

/**
 * Client answers #4, #6, #8 (11 Dec 2026): the "Additional parking" toggle on the
 * contract form. Each bay is an ADDITIONAL_PARKING_FEE line of the contract naming
 * the bay, with its own dates (the contract's by default) and fee — the same rows the
 * lines grid shows, so the totals and the cheque grid include the fee. Only bays of
 * the contract's property that are not attached to a unit and not booked over the
 * dates are offered; the server checks the same and reserves the bay.
 *
 * A row picked but with no bay yet carries `parkingSpotId: ""` so it stays in the
 * section; the caller refuses to save it (`bayRowsAreValid`).
 */
export default function AdditionalParkingSection({
    rows,
    chargeTypes,
    propertyId,
    leaseId,
    startDate,
    endDate,
    onChange,
}: {
    rows: LineRow[];
    chargeTypes: ChargeType[];
    propertyId: string | null | undefined;
    leaseId?: string | null;
    startDate: string;
    endDate: string;
    onChange: (rows: LineRow[]) => void;
}) {
    const t = useTranslations("Leasing");
    const type = chargeTypes.find(c => c.role === ADDITIONAL_PARKING_ROLE && c.active);
    const bays = bayRows(rows);
    const [on, setOn] = useState(bays.length > 0);
    const [options, setOptions] = useState<ParkingSpotDTO[] | null>(null);
    const [loadFailed, setLoadFailed] = useState(false);
    const ready = !!propertyId && !!startDate && !!endDate && endDate >= startDate;

    useEffect(() => {
        if (!on || !ready) return;
        let live = true;
        setLoadFailed(false);
        fetchContractBays(propertyId!, startDate, endDate, leaseId)
            .then(list => { if (live) setOptions(list); })
            .catch(() => { if (live) { setOptions([]); setLoadFailed(true); } });
        return () => { live = false; };
    }, [on, ready, propertyId, startDate, endDate, leaseId]);

    // A bay the contract already holds stays pickable even when the list (other dates) leaves it out.
    const pickable = useMemo(() => {
        const list = [...(options ?? [])];
        for (const r of bays) {
            if (r.parkingSpotId && !list.some(o => o.id === r.parkingSpotId)) {
                list.push({ id: r.parkingSpotId, spotNumber: r.parkingSpotNumber ?? r.parkingSpotId } as ParkingSpotDTO);
            }
        }
        return list;
    }, [options, bays]);

    const nextKey = () => rows.reduce((m, r) => Math.max(m, r.key), -1) + 1;
    const patch = (key: number, next: Partial<LineRow>) =>
        onChange(rows.map(r => (r.key === key ? { ...r, ...next } : r)));

    const addBay = () => {
        if (!type) return;
        onChange([...rows, {
            key: nextKey(),
            chargeTypeId: type.id,
            grossAmount: 0,
            discountAmount: 0,
            narration: "",
            vatApplicable: type.vatApplicableDefault,
            creditAccountId: null,
            periodStart: startDate || null,
            periodEnd: endDate || null,
            parkingSpotId: "",
            parkingSpotNumber: null,
        }]);
    };

    const toggle = (checked: boolean) => {
        setOn(checked);
        if (!checked) onChange(rows.filter(r => !bays.includes(r)));
        else if (bays.length === 0) addBay();
    };

    const pickBay = (row: LineRow, id: string) => {
        const bay = pickable.find(o => o.id === id);
        const number = bay?.spotNumber ?? null;
        patch(row.key, {
            parkingSpotId: id,
            parkingSpotNumber: number,
            // The line's narration names the bay, as the cheque grid and the ledger show it.
            narration: number ? t("additionalParking.bayLabel", { bay: number }) : row.narration,
        });
    };

    return (
        <div className="space-y-2 rounded-xl border border-border p-3" data-testid="additional-parking">
            <label className="flex items-center gap-2 text-xs font-semibold text-foreground">
                <input type="checkbox" data-testid="additional-parking-toggle" checked={on}
                    disabled={!type} onChange={e => toggle(e.target.checked)} />
                {t("additionalParking.toggle")}
            </label>
            {!type && <p className="text-[11px] text-muted">{t("additionalParking.noChargeType")}</p>}
            {on && (
                <>
                    <p className="text-[11px] text-muted">{t("additionalParking.hint")}</p>
                    {!ready && <p className="text-[11px] text-muted">{t("additionalParking.needUnit")}</p>}
                    {loadFailed && <p role="alert" className="text-[11px] text-error">{t("additionalParking.loadFailed")}</p>}
                    {ready && options !== null && pickable.length === 0 && !loadFailed && (
                        <p className="text-[11px] text-muted" data-testid="additional-parking-none">{t("additionalParking.noBays")}</p>
                    )}
                    {bays.length > 0 && (
                        <div className="overflow-x-auto">
                            <table className="w-full min-w-[640px] text-xs">
                                <thead>
                                    <tr className="text-start text-[10px] uppercase tracking-wider text-muted">
                                        <th className="px-1 py-1 text-start">{t("additionalParking.bay")}</th>
                                        <th className="px-1 py-1 text-start">{t("additionalParking.from")}</th>
                                        <th className="px-1 py-1 text-start">{t("additionalParking.to")}</th>
                                        <th className="px-1 py-1 text-end">{t("additionalParking.fee")}</th>
                                        <th className="px-1 py-1 text-start">{t("additionalParking.vat")}</th>
                                        <th className="px-1 py-1" aria-label={t("additionalParking.removeBay")} />
                                    </tr>
                                </thead>
                                <tbody>
                                    {bays.map((row, i) => (
                                        <tr key={row.key} data-testid={`additional-parking-row-${i}`}>
                                            <td className="px-1 py-1">
                                                <select aria-label={`${t("additionalParking.bay")} ${i + 1}`}
                                                    data-testid={`additional-parking-bay-${i}`} className={field}
                                                    value={row.parkingSpotId ?? ""}
                                                    onChange={e => pickBay(row, e.target.value)}>
                                                    <option value="">{t("additionalParking.selectBay")}</option>
                                                    {pickable
                                                        .filter(o => o.id === row.parkingSpotId
                                                            || !bays.some(b => b !== row && b.parkingSpotId === o.id))
                                                        .map(o => (
                                                            <option key={o.id} value={o.id}>
                                                                {o.spotNumber}{o.level ? ` · ${o.level}` : ""}
                                                            </option>
                                                        ))}
                                                </select>
                                            </td>
                                            <td className="px-1 py-1">
                                                <input type="date" aria-label={`${t("additionalParking.from")} ${i + 1}`}
                                                    data-testid={`additional-parking-from-${i}`} className={field}
                                                    min={startDate} max={endDate}
                                                    value={row.periodStart ?? startDate}
                                                    onChange={e => patch(row.key, { periodStart: e.target.value || null })} />
                                            </td>
                                            <td className="px-1 py-1">
                                                <input type="date" aria-label={`${t("additionalParking.to")} ${i + 1}`}
                                                    data-testid={`additional-parking-to-${i}`} className={field}
                                                    min={startDate} max={endDate}
                                                    value={row.periodEnd ?? endDate}
                                                    onChange={e => patch(row.key, { periodEnd: e.target.value || null })} />
                                            </td>
                                            <td className="px-1 py-1">
                                                <NumberInput aria-label={`${t("additionalParking.fee")} ${i + 1}`}
                                                    data-testid={`additional-parking-fee-${i}`} money
                                                    className={`${field} text-end tabular-nums`}
                                                    value={row.grossAmount}
                                                    onChange={v => patch(row.key, { grossAmount: v })} />
                                            </td>
                                            <td className="px-1 py-1">
                                                <input type="checkbox" aria-label={`${t("additionalParking.vat")} ${i + 1}`}
                                                    data-testid={`additional-parking-vat-${i}`}
                                                    checked={row.vatApplicable}
                                                    onChange={e => patch(row.key, { vatApplicable: e.target.checked, vatTouched: true })} />
                                            </td>
                                            <td className="px-1 py-1 text-end">
                                                <button type="button" aria-label={`${t("additionalParking.removeBay")} ${i + 1}`}
                                                    data-testid={`additional-parking-remove-${i}`}
                                                    className="rounded-lg p-1 text-muted hover:text-error"
                                                    onClick={() => onChange(rows.filter(r => r.key !== row.key))}>
                                                    <Trash2 size={14} />
                                                </button>
                                            </td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    )}
                    <button type="button" onClick={addBay} disabled={!type} data-testid="additional-parking-add"
                        className="inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-semibold text-primary hover:bg-primary/5 disabled:opacity-50">
                        <Plus size={14} /> {t("additionalParking.addBay")}
                    </button>
                </>
            )}
        </div>
    );
}

/** Every bay row names a bay, inside the contract's dates (the server checks the same). */
export function bayRowsAreValid(rows: LineRow[], startDate: string, endDate: string): boolean {
    return bayRows(rows).every(r => !!r.parkingSpotId
        && (!r.periodStart || !startDate || r.periodStart >= startDate)
        && (!r.periodEnd || !endDate || r.periodEnd <= endDate)
        && (!r.periodStart || !r.periodEnd || r.periodStart <= r.periodEnd));
}
