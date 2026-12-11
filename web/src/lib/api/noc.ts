import { apiGet, apiSend, qs } from "@/lib/api/ledger";
import { ApiError } from "@/lib/api/facilities";

/** No Objection Certificates (NocController): request → check → approve, behind the balance gate. */
export type NocStatus = "REQUESTED" | "CHECKED" | "APPROVED" | "REJECTED" | "REVOKED";
export type NocReason = "NORMAL_VACATING" | "TERMINATION" | "OVERSTAY";
export const NOC_REASONS: NocReason[] = ["NORMAL_VACATING", "TERMINATION", "OVERSTAY"];
export const NOC_STATUSES: NocStatus[] = ["REQUESTED", "CHECKED", "APPROVED", "REJECTED", "REVOKED"];

export type NocPendingItem = {
  /** Null only on the redacted OTHER_CONTRACTS item. */
  id: string | null; reference: string | null; date: string | null; amount: number | null;
  mode: string | null; status: string | null; description: string | null;
  /** OTHER_CONTRACTS only: that contract's unreplaced bounces, and whether its balance could not be read. */
  bounced?: number | null; balanceUnknown?: boolean | null;
  /** OTHER_CONTRACTS only: set on the one item standing for contracts the caller may not read (no id, unit or amount). */
  redactedCount?: number | null;
};
/** One reason the NOC cannot be issued yet; `message` is the server's English sentence. */
export type NocBlocker = {
  code: string; message: string; amount: number | null;
  args: Record<string, string | number>; items: NocPendingItem[];
};
export type NocRequest = {
  id: string; leaseId: string; contractNumber: string | null; renterName: string | null; renterNameAr: string | null;
  propertyId: string | null; propertyName: string | null; unitNumber: string | null;
  status: NocStatus; reason: NocReason; moveOutDate: string | null; notes: string | null;
  requestedBy: string; requestedByName: string | null; requestedAt: string;
  checkedBy: string | null; checkedByName: string | null; checkedAt: string | null; checkNote: string | null;
  approvedBy: string | null; approvedByName: string | null; approvedAt: string | null;
  rejectedBy: string | null; rejectedByName: string | null; rejectedAt: string | null;
  rejectedStage: NocStatus | null; rejectionReason: string | null;
  nocNumber: string | null; issuedOn: string | null; documentId: string | null;
  revokedBy?: string | null; revokedByName?: string | null; revokedAt?: string | null; revocationReason?: string | null;
};
export type NocEligibility = {
  leaseId: string; eligible: boolean; blockers: NocBlocker[]; receivableBalance: number | null;
  suggestedReason: NocReason; suggestedMoveOutDate: string | null; current: NocRequest | null;
};
export type NocPage = { content: NocRequest[]; totalElements: number; totalPages: number; number: number };

export const nocApi = {
  eligibility: (leaseId: string) => apiGet<NocEligibility>(`/leases/${leaseId}/noc/eligibility`),
  forLease: (leaseId: string) => apiGet<NocRequest[]>(`/leases/${leaseId}/noc`),
  request: (leaseId: string, body: { reason: NocReason; moveOutDate: string | null; notes: string | null }) =>
    apiSend<NocRequest>("POST", `/leases/${leaseId}/noc`, body),
  list: (params: { status?: NocStatus | ""; propertyId?: string; page?: number; size?: number }) =>
    apiGet<NocPage>(`/noc-requests${qs({ status: params.status, propertyId: params.propertyId, page: params.page, size: params.size })}`),
  check: (id: string, note?: string | null) => apiSend<NocRequest>("POST", `/noc-requests/${id}/check`, { note: note ?? null }),
  approve: (id: string) => apiSend<NocRequest>("POST", `/noc-requests/${id}/approve`),
  reject: (id: string, note: string) => apiSend<NocRequest>("POST", `/noc-requests/${id}/reject`, { note }),
  revoke: (id: string, note: string) => apiSend<NocRequest>("POST", `/noc-requests/${id}/revoke`, { note }),
  certificateUrl: (id: string) => `/api/proxy/v1/noc-requests/${id}/certificate`,
  /** The move-out letter to the security team: approved requests only, staff only. */
  securityLetterUrl: (id: string) => `/api/proxy/v1/noc-requests/${id}/security-letter`,
};

/** The blockers a refusal carried (`noc.blocked`), so the panel can list them; empty otherwise. */
export function blockersOf(error: unknown): NocBlocker[] {
  if (!(error instanceof ApiError) || !error.body) return [];
  try {
    const parsed = JSON.parse(error.body) as { code?: string; args?: { blockers?: NocBlocker[] } };
    return parsed.code === "noc.blocked" && Array.isArray(parsed.args?.blockers) ? parsed.args!.blockers! : [];
  } catch {
    return [];
  }
}

/** The refusal's code (`noc.checkerIsRequester`, …) for a translated message, or null. */
export function errorCodeOf(error: unknown): string | null {
  if (!(error instanceof ApiError) || !error.body) return null;
  try {
    const parsed = JSON.parse(error.body) as { code?: unknown };
    return typeof parsed.code === "string" ? parsed.code : null;
  } catch {
    return null;
  }
}

/** Who may do which step (NocController's role gates); the service also refuses the same person twice. */
export const NOC_ROLES = {
  request: ["SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER"],
  check: ["SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT"],
  approve: ["SUPER_ADMIN", "TENANT_ADMIN"],
  revoke: ["SUPER_ADMIN", "TENANT_ADMIN"],
} as const;
