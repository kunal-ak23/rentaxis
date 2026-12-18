import { apiGet, apiSend } from "@/lib/api/ledger";
import { throwIfNotOk } from "@/lib/api/facilities";
import type { NocBlocker } from "@/lib/api/noc";

/** Move-out cases (MoveOutController): the client's tenant vacating SOP. */
const BASE = "/api/proxy/v1";

export type MoveOutKind = "NORMAL_VACATING" | "EARLY_TERMINATION";
export type NoticeChannel = "RENEWAL_NOTICE" | "APPLICATION" | "PHONE" | "EMAIL";
export type MoveOutCaseStatus = "DRAFT" | "SUBMITTED" | "REJECTED" | "APPROVED" | "CANCELLED";
export type MoveOutPenaltyBasis = "NONE" | "SHORT_NOTICE" | "OPTION_A" | "OPTION_B";
export type ClearanceDocumentKind = "DEWA_CLEARANCE" | "GAS_CLEARANCE" | "INSPECTION_REPORT" | "OTHER";

export const MOVE_OUT_KINDS: MoveOutKind[] = ["NORMAL_VACATING", "EARLY_TERMINATION"];
export const NOTICE_CHANNELS: NoticeChannel[] = ["RENEWAL_NOTICE", "APPLICATION", "PHONE", "EMAIL"];
export const CLEARANCE_KINDS: ClearanceDocumentKind[] = ["DEWA_CLEARANCE", "GAS_CLEARANCE", "INSPECTION_REPORT", "OTHER"];

export type MoveOutCaseRequest = {
  kind: MoveOutKind;
  noticeDate: string;
  noticeChannel: NoticeChannel;
  requestedMoveOutDate: string;
  penaltyOption: MoveOutPenaltyBasis | null;
  /** Null = the standard figure. */
  appliedPenalty: number | null;
  penaltyOverrideReason: string | null;
  appliedPullout: number | null;
  pulloutOverrideReason: string | null;
  notes: string | null;
};

export type ClearanceDocument = {
  id: string; kind: ClearanceDocumentKind; name: string; fileType: string | null; fileSize: number | null; uploadedAt: string | null;
};

export type MoveOutCase = {
  /** Null on a preview. */
  id: string | null;
  leaseId: string; contractNumber: string | null;
  propertyId: string | null; propertyName: string | null; unitNumber: string | null;
  renterName: string | null; renterNameAr: string | null;
  kind: MoveOutKind; status: MoveOutCaseStatus | null;
  noticeDate: string; noticeChannel: NoticeChannel; requestedMoveOutDate: string;
  contractStart: string | null; expiryDate: string;
  contractRent: number | null; monthlyRent: number | null; dayRate: number | null;
  rentBasis: number | null; rentBasisFrom: string | null; rentBasisTo: string | null;
  daysNotified: number; thresholdDays: number | null; penaltyDays: number | null; penaltyMonths: number | null;
  penaltyBasis: MoveOutPenaltyBasis; standardPenalty: number; appliedPenalty: number; penaltyOverrideReason: string | null;
  pdcsReturned: number; pulloutFeeEach: number; standardPullout: number; appliedPullout: number;
  pulloutOverrideReason: string | null;
  totalCharges: number; notes: string | null;
  /** Positive: the tenant owes (debit). Negative: a credit. Null when the receivable is not mapped. */
  tenantNetTotal: number | null; pdcsHeldCount: number; pdcsHeldAmount: number;
  documents: ClearanceDocument[]; missingDocuments: ClearanceDocumentKind[]; documentsRequired: boolean;
  nocBlockers: NocBlocker[];
  createdBy: string | null; createdByName: string | null; createdAt: string | null;
  submittedBy: string | null; submittedByName: string | null; submittedAt: string | null;
  approvedBy: string | null; approvedByName: string | null; approvedAt: string | null;
  rejectedBy: string | null; rejectedByName: string | null; rejectedAt: string | null; rejectionReason: string | null;
  lastEditedBy: string | null; lastEditedByName: string | null; editorIds: string[];
  cancelledBy: string | null; cancelledByName: string | null; cancelledAt: string | null; cancelReason: string | null;
};

export type MoveOutSettings = {
  noticeThresholdDays: number; shortNoticePenaltyDays: number;
  optionAMonths: number; optionBMonths: number;
  chequePulloutFee: number; requireClearanceDocuments: boolean;
};

export const moveOutApi = {
  /** The contract's case, or null when it never had one (204). */
  current: async (leaseId: string): Promise<MoveOutCase | null> => {
    const res = await fetch(`${BASE}/leases/${leaseId}/move-out-case`);
    await throwIfNotOk(res);
    if (res.status === 204) return null;
    const body = (await res.json()) as MoveOutCase | null;
    return body && body.id ? body : null;
  },
  preview: (leaseId: string, body: MoveOutCaseRequest) =>
    apiSend<MoveOutCase>("POST", `/leases/${leaseId}/move-out-case/preview`, body),
  create: (leaseId: string, body: MoveOutCaseRequest) =>
    apiSend<MoveOutCase>("POST", `/leases/${leaseId}/move-out-case`, body),
  update: (id: string, body: MoveOutCaseRequest) => apiSend<MoveOutCase>("PUT", `/move-out-cases/${id}`, body),
  submit: (id: string) => apiSend<MoveOutCase>("POST", `/move-out-cases/${id}/submit`),
  approve: (id: string) => apiSend<MoveOutCase>("POST", `/move-out-cases/${id}/approve`),
  reject: (id: string, note: string) => apiSend<MoveOutCase>("POST", `/move-out-cases/${id}/reject`, { note }),
  reopen: (id: string) => apiSend<MoveOutCase>("POST", `/move-out-cases/${id}/reopen`),
  cancel: (id: string, note: string) => apiSend<MoveOutCase>("POST", `/move-out-cases/${id}/cancel`, { note }),
  /** No Content-Type: the browser writes the multipart boundary. */
  upload: async (id: string, kind: ClearanceDocumentKind, file: File, name?: string) => {
    const fd = new FormData();
    fd.append("kind", kind);
    if (name) fd.append("name", name);
    fd.append("file", file);
    const res = await fetch(`${BASE}/move-out-cases/${id}/documents`, { method: "POST", body: fd });
    await throwIfNotOk(res);
    return res.json() as Promise<MoveOutCase>;
  },
  ledgerUrl: (id: string) => `${BASE}/move-out-cases/${id}/ledger.pdf`,
  documentUrl: (attachmentId: string) => `${BASE}/leases/attachments/${attachmentId}/download`,
  getSettings: () => apiGet<MoveOutSettings>("/settings/move-out"),
  saveSettings: (s: Partial<MoveOutSettings>) => apiSend<MoveOutSettings>("PUT", "/settings/move-out", s),
};

/** Who may take which step (MoveOutController's role gates); the server also refuses the submitter's own approval. */
export const MOVE_OUT_ROLES = {
  request: ["SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT", "PROPERTY_MANAGER"],
  accounts: ["SUPER_ADMIN", "TENANT_ADMIN", "ACCOUNTANT"],
  settings: ["SUPER_ADMIN", "TENANT_ADMIN"],
} as const;
