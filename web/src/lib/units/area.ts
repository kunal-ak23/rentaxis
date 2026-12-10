/**
 * A unit's size in square feet or square metres (changeset 209, 7 Dec 2026 ruling).
 *
 * The API's `sizeSqft` is always square feet — the contract PDF, the approval sheets and
 * the reports read it so. `areaUnit` is only the unit the size was entered in, so the form
 * converts on the way in and the lists convert back for display. Backend: AreaUnit.java —
 * keep the factor and the rounding in step.
 */
export type AreaUnit = "SQFT" | "SQM";

export const AREA_UNITS: AreaUnit[] = ["SQFT", "SQM"];

/** Square feet in one square metre. */
export const SQFT_PER_SQM = 10.7639;

const round2 = (n: number) => Math.round(n * 100) / 100;

export function asAreaUnit(v: unknown): AreaUnit {
    return v === "SQM" ? "SQM" : "SQFT";
}

/** A size typed in `unit`, as the square feet the API stores (to 0.01). */
export function toSqft(size: number, unit: AreaUnit): number {
    return unit === "SQM" ? round2(size * SQFT_PER_SQM) : size;
}

/** A stored square-feet size, in `unit` (to 0.01). */
export function fromSqft(sqft: number, unit: AreaUnit): number {
    return unit === "SQM" ? round2(sqft / SQFT_PER_SQM) : sqft;
}

/**
 * A unit's size for display, in the unit it was entered in: "850 sq ft", "79 sq m".
 * `label` gives the translated unit ("sq ft" / "قدم²"). Empty when there is no size.
 */
export function formatArea(
    sqft: number | null | undefined,
    unit: unknown,
    label: (u: AreaUnit) => string,
): string {
    if (sqft == null || !Number.isFinite(Number(sqft)) || Number(sqft) <= 0) return "";
    const u = asAreaUnit(unit);
    const n = fromSqft(Number(sqft), u);
    return `${n.toLocaleString("en-US", { maximumFractionDigits: 2 })} ${label(u)}`;
}
