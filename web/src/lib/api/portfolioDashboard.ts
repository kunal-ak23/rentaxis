/**
 * The portfolio dashboard's two reads (DashboardController):
 * `GET /dashboard/properties?month=` — one tile per property, on the summary's
 * definitions — and `GET /dashboard/properties/{id}/units` — that property's
 * units, filtered and paged in the database's order.
 */

export type UnitOccupancy = "OCCUPIED" | "RESERVED" | "VACANT" | "MAINTENANCE";
export const UNIT_OCCUPANCIES: UnitOccupancy[] = ["OCCUPIED", "RESERVED", "VACANT", "MAINTENANCE"];

export interface PortfolioProperty {
    id: string;
    nameEn: string | null;
    nameAr: string | null;
    code: string | null;
    buildings: number;
    totalUnits: number;
    occupiedUnits: number;
    reservedUnits: number;
    vacantUnits: number;
    maintenanceUnits: number;
    occupancyRate: number;
    expiringIn30Days: number;
    expiringIn90Days: number;
    dueThisMonth: number;
    collectedThisMonth: number;
    dueLastMonth: number;
    collectedLastMonth: number;
    pendingThisMonth: number;
    overdueAmount: number;
}

export type UnitNote = "READY_TO_LEASE" | "BOOKING" | "EXPIRING" | "RENEWAL_BOOKED" | "NEXT_CONTRACT" | "LEAVING" | "UNDER_MAINTENANCE";

export interface PortfolioUnitRow {
    unitId: string;
    unitNumber: string;
    buildingId: string | null;
    buildingNameEn: string | null;
    buildingNameAr: string | null;
    floor: string;
    status: UnitOccupancy;
    contractId: string | null;
    tenantNameEn: string | null;
    tenantNameAr: string | null;
    contractStart: string | null;
    contractEnd: string | null;
    monthlyRent: number | null;
    note: UnitNote | null;
    noteDate: string | null;
}

export interface PortfolioUnitsPage {
    content: PortfolioUnitRow[];
    page: number;
    size: number;
    totalElements: number;
    totalPages: number;
    floors: string[];
    buildings: { id: string; nameEn: string | null; nameAr: string | null }[];
    statusCounts: Partial<Record<UnitOccupancy, number>>;
}

export interface UnitQuery {
    floor?: string;
    status?: UnitOccupancy | "";
    buildingId?: string;
    page?: number;
    size?: number;
}

async function read<T>(url: string, signal?: AbortSignal): Promise<T> {
    const res = await fetch(url, { signal });
    if (!res.ok) throw new Error(String(res.status));
    return res.json() as Promise<T>;
}

export function fetchPortfolioProperties(month: string, signal?: AbortSignal): Promise<PortfolioProperty[]> {
    return read<PortfolioProperty[]>(`/api/proxy/v1/dashboard/properties?month=${encodeURIComponent(month)}`, signal)
        .then(rows => (Array.isArray(rows) ? rows : []));
}

export function propertyUnitsUrl(propertyId: string, q: UnitQuery): string {
    const p = new URLSearchParams();
    if (q.floor) p.set("floor", q.floor);
    if (q.status) p.set("status", q.status);
    if (q.buildingId) p.set("buildingId", q.buildingId);
    p.set("page", String(q.page ?? 0));
    p.set("size", String(q.size ?? 10));
    return `/api/proxy/v1/dashboard/properties/${encodeURIComponent(propertyId)}/units?${p.toString()}`;
}

export function fetchPropertyUnits(propertyId: string, q: UnitQuery, signal?: AbortSignal): Promise<PortfolioUnitsPage> {
    return read<PortfolioUnitsPage>(propertyUnitsUrl(propertyId, q), signal);
}
