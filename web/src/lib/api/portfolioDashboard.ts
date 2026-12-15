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

// ---- Home's lower cards (client request, 15 Dec 2026) ----

/** One building's units by occupancy today (`GET /dashboard/vacancy`), on the Unit Status card's definitions. */
export interface VacancyBuilding {
    propertyId: string;
    nameEn: string | null;
    nameAr: string | null;
    totalUnits: number;
    occupiedUnits: number;
    vacantUnits: number;
    reservedUnits: number;
    maintenanceUnits: number;
    /** Vacant ÷ total × 100. */
    vacancyRate: number;
}

export interface DashboardVacancy {
    totalUnits: number;
    occupiedUnits: number;
    vacantUnits: number;
    reservedUnits: number;
    maintenanceUnits: number;
    vacancyRate: number;
    buildings: VacancyBuilding[];
}

/** A building with non-renewal units ending in the window (`GET /dashboard/non-renewals`, NonRenewalRule). */
export interface NonRenewalBuilding {
    propertyId: string;
    nameEn: string | null;
    nameAr: string | null;
    totalUnits: number;
    nonRenewalUnits: number;
    percent: number;
    /** How many of them are holdovers (still in after their end date): "Holdover". */
    holdoverUnits: number;
    /** The latest day a non-holdover one leaves; null when every one is a holdover. */
    lastEnd: string | null;
    /** That day in whole months from today, rounded up: "Expiring in next N months"; 0 with no such unit. */
    monthsAhead: number;
}

export interface NonRenewalBuildings {
    months: number;
    from: string;
    to: string;
    buildings: NonRenewalBuilding[];
}

export type ActivityType = "NEW_CONTRACT" | "RENEWAL";
export const ACTIVITY_TYPES: ActivityType[] = ["NEW_CONTRACT", "RENEWAL"];

/** A contract posted (`GET /dashboard/activities`): when, by whom, new or a renewal, on which unit. */
export interface DashboardActivity {
    leaseId: string;
    at: string;
    userId: string | null;
    userName: string | null;
    type: ActivityType;
    contractNo: string | null;
    unitNumber: string | null;
    propertyId: string;
    propertyNameEn: string | null;
    propertyNameAr: string | null;
    tenantNameEn: string | null;
    tenantNameAr: string | null;
}

export interface DashboardActivityPage {
    content: DashboardActivity[];
    page: number;
    size: number;
    totalElements: number;
    totalPages: number;
}

export interface ActivityQuery {
    from?: string;
    to?: string;
    type?: ActivityType | "";
    page?: number;
    size?: number;
}

export function fetchVacancy(signal?: AbortSignal): Promise<DashboardVacancy> {
    return read<DashboardVacancy>("/api/proxy/v1/dashboard/vacancy", signal)
        .then(v => shaped(v, typeof v?.totalUnits === "number" && Array.isArray(v.buildings)));
}

export function fetchNonRenewals(signal?: AbortSignal): Promise<NonRenewalBuildings> {
    return read<NonRenewalBuildings>("/api/proxy/v1/dashboard/non-renewals", signal)
        .then(v => shaped(v, typeof v?.months === "number" && Array.isArray(v.buildings)));
}

export function activitiesUrl(q: ActivityQuery): string {
    const p = new URLSearchParams();
    if (q.from) p.set("from", q.from);
    if (q.to) p.set("to", q.to);
    if (q.type) p.set("type", q.type);
    p.set("page", String(q.page ?? 0));
    p.set("size", String(q.size ?? 10));
    return `/api/proxy/v1/dashboard/activities?${p.toString()}`;
}

export function fetchActivities(q: ActivityQuery, signal?: AbortSignal): Promise<DashboardActivityPage> {
    return read<DashboardActivityPage>(activitiesUrl(q), signal)
        .then(v => shaped(v, Array.isArray(v?.content) && typeof v.totalElements === "number"));
}

/** A body that is not the card's shape is a failure the card shows, not NaN drawn as a chart. */
function shaped<T>(v: T, ok: boolean): T {
    if (!ok) throw new Error("Unexpected response");
    return v;
}
