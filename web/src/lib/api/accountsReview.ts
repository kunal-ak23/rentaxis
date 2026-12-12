import { apiGet, apiSend, qs, type Page } from "@/lib/api/ledger";
import { ApiError } from "@/lib/api/facilities";
import type { LeaseDetail, LeaseStatus, PostLeaseDryRunResponse } from "@/lib/api/leasing";

/**
 * Accounts approval before posting (client answer #2): leasing submits an unposted contract
 * to accounts with the pack and the cheques; accounts return it with a reason, or approve it
 * with Post (`POST /leases/{id}/post`, which is the approval). ContractAccountsReviewController.
 */
export type AccountsReview = {
    leaseId: string;
    status: LeaseStatus;
    /** The organisation's "Contracts need accounts approval before posting" switch. */
    approvalRequired: boolean;
    waitingForAccounts: boolean;
    submittedAt: string | null;
    submittedByName: string | null;
    returnedAt: string | null;
    returnedByName: string | null;
    returnReason: string | null;
    /** The last return was the tenant rejecting the contract, not accounts (review #536 r1). */
    returnedByTenant: boolean;
    approvedAt: string | null;
    approvedByName: string | null;
    version: number | null;
};

/** The organisation's switch, with who last changed it and when (null until someone does). */
export type ContractApprovalSetting = { enabled: boolean; changedAt?: string | null; changedByName?: string | null };

export const ACCOUNTS_REVIEW_CODES = [
    "CONTRACT_NOT_SUBMITTED", "CONTRACT_REVIEW_NOT_UNPOSTED", "CONTRACT_ALREADY_SUBMITTED",
    "CONTRACT_NOT_READY_FOR_ACCOUNTS", "CONTRACT_NOT_WAITING_FOR_ACCOUNTS", "CONTRACT_RETURN_REASON_REQUIRED",
    "CONTRACT_WITH_ACCOUNTS",
] as const;
export type AccountsReviewCode = (typeof ACCOUNTS_REVIEW_CODES)[number];

export const accountsReviewApi = {
    get: (leaseId: string) => apiGet<AccountsReview>(`/leases/${leaseId}/accounts-review`),
    /** What a submit would be refused on (the Post dialog's validation); writes nothing. */
    submitDryRun: (leaseId: string) =>
        apiSend<PostLeaseDryRunResponse>("POST", `/leases/${leaseId}/accounts/submit${qs({ dryRun: true })}`),
    submit: (leaseId: string, version?: number | null) =>
        apiSend<AccountsReview>("POST", `/leases/${leaseId}/accounts/submit`, { version: version ?? null }),
    returnToLeasing: (leaseId: string, reason: string, version?: number | null) =>
        apiSend<AccountsReview>("POST", `/leases/${leaseId}/accounts/return`, { reason, version: version ?? null }),
    /** "Waiting for accounts": oldest submission first; a manager's buildings only. */
    queue: (params: { propertyId?: string; buildingId?: string; page?: number; size?: number } = {}) =>
        apiGet<Page<LeaseDetail>>(`/leases/accounts-queue${qs(params)}`),
    getSetting: () => apiGet<ContractApprovalSetting>(`/settings/org/contract-approval`),
    setSetting: (enabled: boolean) => apiSend<ContractApprovalSetting>("PUT", `/settings/org/contract-approval`, { enabled }),
};

/** The refusal code of an accounts-review error, when it is one of ours. */
export function accountsReviewErrorCode(err: unknown): AccountsReviewCode | null {
    if (!(err instanceof ApiError) || !err.body) return null;
    try {
        const code = (JSON.parse(err.body) as { code?: unknown }).code;
        return typeof code === "string" && (ACCOUNTS_REVIEW_CODES as readonly string[]).includes(code)
            ? (code as AccountsReviewCode) : null;
    } catch {
        return null;
    }
}
