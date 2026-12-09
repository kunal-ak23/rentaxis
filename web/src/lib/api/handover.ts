import { apiGet, apiSend, qs, type Page } from "@/lib/api/ledger";
import { ApiError } from "@/lib/api/facilities";

/**
 * Contract file handover, leasing to accounts (client item B1). Mirrors
 * ContractHandoverController and the records under api/dto/lease/handover.
 * Staff only: the renter portal never calls it.
 */
export const HANDOVER_STAGES = [
    "WITH_LEASING", "SUBMITTED_TO_ACCOUNTS", "VERIFIED_BY_ACCOUNTS", "CHEQUES_SENT_TO_BANK", "FILED",
] as const;
export type HandoverStage = (typeof HANDOVER_STAGES)[number];
export type HandoverTeam = "LEASING" | "ACCOUNTS";

/** Checklist keys; labels are `ContractHandover.checklist.<key>`. */
export const HANDOVER_CHECKLIST_ITEMS = [
    "SIGNED_CONTRACT", "CHEQUES_COLLECTED", "TENANT_DOCUMENTS",
    "LEDGER_CHECKED", "DOCUMENTS_COMPLETE", "CHEQUE_COUNT_MATCHES",
    "CHEQUES_SCANNED", "CHEQUES_SENT_TO_BANK", "FILE_ARCHIVED", "THIRD_PARTY_DECLARATION",
] as const;

export type HandoverEvent = {
    id: string;
    fromStage: HandoverStage;
    toStage: HandoverStage;
    action: "ADVANCE" | "RETURN";
    note: string | null;
    checkedItems: string[];
    movedBy: string | null;
    movedByName: string | null;
    movedAt: string;
    /** A reserved key for an entry no person made (FILED_BEFORE_TRACKING: filed when tracking went live); null otherwise. */
    systemNote?: string | null;
    /** Changeset 211: optional items this move marked "Not applicable"; absent from older servers. */
    notApplicableItems?: string[];
};

export type ContractHandover = {
    leaseId: string;
    stage: HandoverStage;
    team: HandoverTeam;
    nextStage: HandoverStage | null;
    checklist: string[];
    previousStage: HandoverStage | null;
    expectedChequeCount: number;
    otherInstalmentCount: number;
    stageSince: string | null;
    history: HandoverEvent[];
    /** Checklist items that may be marked "Not applicable" instead of ticked (the third-party declaration). */
    optionalItems?: string[];
};

export type HandoverRow = {
    leaseId: string;
    contractNumber: string | null;
    leaseStatus: string;
    renterName: string | null;
    renterNameAr: string | null;
    unitNumber: string | null;
    propertyId: string;
    propertyName: string | null;
    propertyNameAr: string | null;
    startDate: string;
    endDate: string;
    postedAt: string | null;
    stage: HandoverStage;
    stageSince: string | null;
};

export type HandoverListParams = { stage?: HandoverStage; propertyId?: string; q?: string; page?: number; size?: number };

/** The endpoint each forward move posts to, by the stage it moves the file to. */
const ADVANCE_PATH: Record<Exclude<HandoverStage, "WITH_LEASING">, string> = {
    SUBMITTED_TO_ACCOUNTS: "submit",
    VERIFIED_BY_ACCOUNTS: "verify",
    CHEQUES_SENT_TO_BANK: "cheques-sent",
    FILED: "file",
};

export type HandoverMove = {
    fromStage: HandoverStage; checkedItems?: string[]; note?: string | null;
    /** Optional items marked "Not applicable" (only those in `optionalItems`). */
    notApplicableItems?: string[];
};

export const handoverApi = {
    get: (leaseId: string) => apiGet<ContractHandover>(`/leases/${leaseId}/handover`),
    list: (params: HandoverListParams = {}) => apiGet<Page<HandoverRow>>(`/contract-handovers${qs(params)}`),
    advance: (leaseId: string, to: Exclude<HandoverStage, "WITH_LEASING">, body: HandoverMove) =>
        apiSend<ContractHandover>("POST", `/leases/${leaseId}/handover/${ADVANCE_PATH[to]}`, body),
    returnFile: (leaseId: string, body: HandoverMove) =>
        apiSend<ContractHandover>("POST", `/leases/${leaseId}/handover/return`, body),
};

/** The server's refusal code (`HANDOVER_*`), when the error carries one. */
export function handoverErrorCode(err: unknown): string | null {
    if (!(err instanceof ApiError) || !err.body) return null;
    try {
        const code = (JSON.parse(err.body) as { code?: unknown }).code;
        return typeof code === "string" ? code : null;
    } catch {
        return null;
    }
}
