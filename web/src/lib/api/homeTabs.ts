/**
 * Home's three tabs (client meeting and mock-up, 16-17 Dec 2026), DashboardController:
 * `GET /dashboard/brief`, `/dashboard/renewals`, `/dashboard/renewal-activity`, `/dashboard/cheque-returns`;
 * and a returned cheque's follow-up status, `PUT /cheques/{id}/follow-up` (changeset 231).
 */

export type FollowUpStatus = "PENDING_FOLLOW_UP" | "IN_PROGRESS" | "PROMISE_TO_PAY" | "LEGAL_NOTICE" | "LEGAL_CASE" | "RESOLVED";
export const FOLLOW_UP_STATUSES: FollowUpStatus[] = [
    "PENDING_FOLLOW_UP", "IN_PROGRESS", "PROMISE_TO_PAY", "LEGAL_NOTICE", "LEGAL_CASE", "RESOLVED",
];
/** How Home reports a follow-up status: PENDING is "none set yet". */
export type FollowUpCode = FollowUpStatus | "PENDING";

export interface BriefKpis {
    buildings: number;
    totalUnits: number;
    occupiedUnits: number;
    occupancyRate: number;
    vacantUnits: number;
    vacancyRate: number;
    occupiedAtMonthStart: number;
    occupancyRateAtMonthStart: number;
    vacantAtMonthStart: number;
    vacancyRateAtMonthStart: number;
    chequeOutstanding: number;
    chequeOutstandingCount: number;
    chequeOutstandingAtMonthStart: number;
    chequeOutstandingCountAtMonthStart: number;
}

export interface BriefRow {
    propertyId: string | null;
    nameEn: string | null;
    nameAr: string | null;
    totalUnits: number;
    occupiedUnits: number;
    vacantUnits: number;
    reservedUnits: number;
    maintenanceUnits: number;
    vacancyRate: number;
    renewalsPending: number[];
    renewalsPendingTotal: number;
    expiredContracts: number;
    legalCases: number;
    chequeReturnsOpen: number;
    chequeOutstanding: number;
    chequeStatus: FollowUpCode | null;
    chequeOpening: number;
    chequeCollected: number;
    renewalsPostedToday: number;
    newContractsToday: number;
    draftsOpenToday: number;
    noticesDue: number;
    noticeNearestDays: number | null;
    upcomingNotices: number;
    upcomingFrom: string | null;
    upcomingTo: string | null;
}

export interface DashboardBrief {
    today: string;
    monthStart: string;
    kpis: BriefKpis;
    months: string[];
    noticeFromDays: number;
    noticeToDays: number;
    upcomingDays: number;
    buildings: BriefRow[];
    totals: BriefRow;
}

export interface RenewalCounts {
    total: number;
    renewed: number;
    drafted: number;
    notRenewing: number;
    pending: number;
    pendingNotice: number;
}

export interface DashboardRenewals {
    days: number;
    from: string;
    to: string;
    noticeFrom: string;
    noticeTo: string;
    totals: RenewalCounts;
    managers: { userId: string | null; name: string | null; counts: RenewalCounts }[];
    buildings: { propertyId: string; nameEn: string | null; nameAr: string | null; counts: RenewalCounts }[];
}

export interface RenewalActivityItem {
    leaseId: string;
    renewedFromLeaseId: string | null;
    status: string;
    contractNo: string | null;
    unitNumber: string | null;
    propertyId: string;
    propertyNameEn: string | null;
    propertyNameAr: string | null;
    draftedAt: string | null;
    draftedBy: string | null;
    draftedByName: string | null;
    postedAt: string | null;
    postedBy: string | null;
    postedByName: string | null;
}

export interface DashboardRenewalActivity {
    from: string;
    to: string;
    users: { userId: string | null; name: string | null; drafted: number; posted: number; markedNotRenewing: number }[];
    items: RenewalActivityItem[];
    truncated: boolean;
}

export interface AgeBucket { count: number; amount: number }

export interface ChequeFigures {
    openingCount: number;
    openingAmount: number;
    returnedCount: number;
    returnedAmount: number;
    collectedAmount: number;
    outstandingCount: number;
    outstandingAmount: number;
    ageing: { d0to30: AgeBucket; d31to60: AgeBucket; d61to90: AgeBucket; d90plus: AgeBucket };
    legalCases: number;
    status: FollowUpCode | null;
}

export interface DashboardChequeReturns {
    from: string;
    to: string;
    asOf: string;
    totals: ChequeFigures;
    buildings: { propertyId: string; nameEn: string | null; nameAr: string | null; figures: ChequeFigures }[];
    byStatus: { status: FollowUpCode; count: number; amount: number }[];
}

export interface ChequeFollowUp {
    id: string;
    chequeId: string;
    status: FollowUpStatus | null;
    note: string | null;
    setBy: string | null;
    setByName: string | null;
    setAt: string;
}

async function read<T>(url: string, signal?: AbortSignal): Promise<T> {
    const res = await fetch(url, { signal });
    if (!res.ok) throw new Error(String(res.status));
    return res.json() as Promise<T>;
}

/** A body that is not the tab's shape is a failure the tab shows, not NaN in a table. */
function shaped<T>(v: T, ok: boolean): T {
    if (!ok) throw new Error("Unexpected response");
    return v;
}

export function fetchBrief(signal?: AbortSignal): Promise<DashboardBrief> {
    return read<DashboardBrief>("/api/proxy/v1/dashboard/brief", signal)
        .then(v => shaped(v, !!v?.kpis && Array.isArray(v.buildings) && Array.isArray(v.months) && !!v.totals));
}

export function fetchRenewals(signal?: AbortSignal): Promise<DashboardRenewals> {
    return read<DashboardRenewals>("/api/proxy/v1/dashboard/renewals", signal)
        .then(v => shaped(v, !!v?.totals && Array.isArray(v.managers) && Array.isArray(v.buildings)));
}

export function fetchRenewalActivity(from: string, to: string, signal?: AbortSignal): Promise<DashboardRenewalActivity> {
    const q = new URLSearchParams({ from, to });
    return read<DashboardRenewalActivity>(`/api/proxy/v1/dashboard/renewal-activity?${q.toString()}`, signal)
        .then(v => shaped(v, Array.isArray(v?.users) && Array.isArray(v.items)));
}

export function fetchChequeReturns(from: string, to: string, signal?: AbortSignal): Promise<DashboardChequeReturns> {
    const q = new URLSearchParams({ from, to });
    return read<DashboardChequeReturns>(`/api/proxy/v1/dashboard/cheque-returns?${q.toString()}`, signal)
        .then(v => shaped(v, !!v?.totals && Array.isArray(v.buildings) && Array.isArray(v.byStatus)));
}

export async function setChequeFollowUp(chequeId: string, status: FollowUpStatus | null, note?: string): Promise<ChequeFollowUp> {
    const res = await fetch(`/api/proxy/v1/cheques/${encodeURIComponent(chequeId)}/follow-up`, {
        method: "PUT",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ status, note: note ?? null }),
    });
    if (!res.ok) {
        let message = "";
        try {
            const body = await res.json();
            if (body?.message) message = String(body.message);
        } catch { /* keep the status */ }
        throw new Error(message);
    }
    return res.json() as Promise<ChequeFollowUp>;
}
