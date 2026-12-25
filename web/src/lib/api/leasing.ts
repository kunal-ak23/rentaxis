import { ApiError, throwIfNotOk } from "@/lib/api/facilities";
import { announcingChange } from "@/lib/countsStale";
import type { AccountRole, Page, JournalEntry } from "@/lib/api/ledger";

export { ApiError };

const BASE = "/api/proxy/v1";

function qs(params: Record<string, string | number | boolean | string[] | undefined | null>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v === undefined || v === null || v === "") continue;
    sp.set(k, Array.isArray(v) ? v.join(",") : String(v));
  }
  const s = sp.toString();
  return s ? `?${s}` : "";
}

async function get<T>(path: string): Promise<T> {
  const res = await fetch(`${BASE}${path}`, { method: "GET" });
  await throwIfNotOk(res);
  return res.json();
}
async function send<T>(method: "POST" | "PUT" | "PATCH" | "DELETE", path: string, body?: unknown,
                       extraHeaders?: Record<string, string>): Promise<T> {
  const headers: Record<string, string> = { ...(body === undefined ? {} : { "Content-Type": "application/json" }), ...extraHeaders };
  const res = await fetch(`${BASE}${path}`, {
    method,
    headers: Object.keys(headers).length ? headers : undefined,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  await throwIfNotOk(res);
  return res.status === 204 ? (undefined as T) : res.json();
}

// ---- enums (mirror the backend's domain.entity.enums.*) ----

export type ChargeBehaviour = "RENT" | "DEPOSIT" | "FEE";

/**
 * F14-18 / spec §4c: how a FEE charge type is earned and whether a renewal copies it.
 * RENT_LIKE — earned over the term like rent (copied); ONE_OFF — income when charged
 * (not copied); PASS_THROUGH — a utility recovered at cost, never income (copied).
 * RENT and DEPOSIT types always carry RENT_LIKE.
 */
export type ChargeRecognition = "RENT_LIKE" | "ONE_OFF" | "PASS_THROUGH";
/** #99 / F15-06: what posting did with a line; NONE = a deposit, never income. */
export type PostedRecognition = ChargeRecognition | "NONE";

export type ChequeMode = "PDC" | "CASH" | "TRANSFER" | "ONLINE";

export type ChequeStatus =
  | "DRAFT"
  | "REGISTERED"
  | "DEPOSITED"
  | "CLEARED"
  | "BOUNCED"
  | "REPLACED"
  | "CANCELLED"
  | "RETURNED"
  | "ONLINE_PENDING"
  /** Spec §2: carried to the successor lease on a unit transfer (terminal). */
  | "TRANSFERRED";

export type ChequeFailureReason = "BOUNCE" | "SIGNATURE_MISMATCH" | "ACCOUNT_CLOSED" | "STOPPED_PAYMENT" | "TECHNICAL_RETURN";

export type PenaltyReason = "CHEQUE_RETURN" | "LATE_PAYMENT" | "OTHER"
  /* F14-30: consideration for a supply — 5 % VAT on a VAT lease by default. */
  | "SERVICE_RECHARGE" | "ADMIN_FEE" | "DAMAGE" | "MAINTENANCE_RECHARGE" | "BOOKING_FEE"
  /* A contract-level journal voucher (extra parking, a key): raised from the lease, never proposed. */
  | "JOURNAL_VOUCHER";

export type PenaltyAssessmentStatus = "PROPOSED" | "APPROVED" | "WAIVED" | "REVERSED" | "WRITTEN_OFF";

/** Not carried on any DTO the web reads today; kept for the i18n labels and for later tasks. */
export type OnlinePaymentStatus = "CREATED" | "CAPTURED" | "CAPTURED_UNAPPLIED" | "FAILED" | "REFUNDED";

export type LeaseStatus =
  | "DRAFT"
  | "PENDING_SIGNATURE"
  | "ACTIVE"
  | "NOTICE_GIVEN"
  | "TERMINATED"
  | "RENEWED"
  | "ON_HOLD"
  | "EXPIRED"
  | "CLOSED";

export type InstallmentDistribution = "UNIFORM" | "FIRST_LARGER" | "LAST_LARGER" | "FIRST_AND_LAST_LARGER";

/** RecognitionStatus — domain.entity.enums.RecognitionStatus (spec §8.2). */
export type RecognitionStatus = "PLANNED" | "POSTED" | "REVERSED" | "CANCELLED";

/** DeductionCategory — domain.entity.enums.DeductionCategory, in full. */
export type DeductionCategory =
  | "UNPAID_RENT"
  | "PENALTIES"
  | "PROPERTY_DAMAGE"
  | "EARLY_TERMINATION_FEE"
  | "CLEANING"
  | "UTILITY_ARREARS"
  | "KEY_REPLACEMENT"
  /** Plan A7: the charge for pulling a cheque back from the bank; posts to rent-penalty income. */
  | "CHEQUE_PULLBACK"
  /** Vacating SOP (changeset 234): short notice before expiry; placed by an approved move-out case. */
  | "NOTICE_PENALTY"
  | "OTHER";

/** AdditionCategory — domain.entity.enums.AdditionCategory, in full. */
export type AdditionCategory =
  | "PREPAID_RENT"
  | "UTILITY_OVERPAYMENT"
  | "DEPOSIT_INTEREST"
  | "LANDLORD_COMPENSATION"
  | "OTHER"
  /** Follow-up ruling R1: an unearned at-posting periodic fee, refunded per day (debits the fee's income leaf). */
  | "UNEARNED_FEE_REFUND";

export type SettlementLineType = "DEDUCTION" | "ADDITION";

export type SettlementStatus = "DRAFT" | "FINALIZED";

/**
 * The deduction categories a settlement line may actually carry.
 *
 * `PENALTIES` and `UNPAID_RENT` are deliberately absent, mirroring
 * `SettlementService.DEDUCTION_ROLES` / `requireAllowed(DeductionCategory)`
 * (backend/src/main/java/com/datagami/rentaxis/core/service/SettlementService.java:131-138,
 * :737-751): both are already inside `receivableBalance`, which the statement
 * subtracts, so a line for either charges the renter's deposit twice and is
 * refused with a 400 on save *and* on finalise. Offering them in the select
 * would be offering an action the server always refuses.
 */
export const SETTLEMENT_DEDUCTION_CATEGORIES: readonly DeductionCategory[] = [
  "PROPERTY_DAMAGE",
  "EARLY_TERMINATION_FEE",
  "CLEANING",
  "UTILITY_ARREARS",
  "KEY_REPLACEMENT",
  "CHEQUE_PULLBACK",
  "OTHER",
];

/**
 * …and the addition categories, minus `PREPAID_RENT` and `UTILITY_OVERPAYMENT`
 * for the mirror reason — `SettlementService.ADDITION_ROLES` /
 * `requireAllowed(AdditionCategory)` (SettlementService.java:147-151, :753-761).
 */
export const SETTLEMENT_ADDITION_CATEGORIES: readonly AdditionCategory[] = [
  "DEPOSIT_INTEREST",
  "LANDLORD_COMPENSATION",
  "OTHER",
];

/**
 * What a lease is read back as. The column still holds the older, wider set on
 * leases drafted before accounting-v2, so a lease that comes back says
 * BANK_TRANSFER or CASH and the type has to admit it.
 */
export type PaymentMethod = "CHEQUE" | "ONLINE" | "BANK_TRANSFER" | "CASH";

/**
 * What a draft may be SAVED as. `CreateLeaseDTO#paymentMethod` is a free string
 * on the wire, but its own doc admits only these two, and the cheque grid is
 * cut from one of them — a draft saved as BANK_TRANSFER generated a grid the
 * service had no mode for. Narrower than {@link PaymentMethod} on purpose: the
 * wider one is what the server may return, this is what the client may send.
 */
export type DraftPaymentMethod = "CHEQUE" | "ONLINE";

// ---- types (mirror the backend DTOs — see api/dto/lease, api/dto/cheque, api/dto/penalty) ----

/** Wire shape of ChargeTypeDTO; used both for reading the catalogue and for create/update bodies. */
export type ChargeType = {
  id: string;
  code: string;
  nameEn: string;
  nameAr: string | null;
  role: AccountRole;
  behaviour: ChargeBehaviour;
  vatApplicableDefault: boolean;
  active: boolean;
  displayOrder: number;
  /** Absent from an older server; treat as RENT_LIKE. */
  recognition?: ChargeRecognition | null;
};

/** LeaseLineDTO — a persisted lease line as read back from the server. */
export type LeaseLine = {
  id: string;
  seqNo: number;
  chargeTypeId: string;
  chargeTypeCode: string;
  chargeTypeName: string;
  /** The charge type's Arabic name, when the catalogue has one; null on older data. */
  chargeTypeNameAr?: string | null;
  behaviour: ChargeBehaviour;
  creditAccountId: string | null;
  creditAccountCode: string | null;
  creditAccountName: string | null;
  /** The credit account's Arabic name, when the chart has one; null on older data. */
  creditAccountNameAr?: string | null;
  grossAmount: number;
  discountAmount: number;
  netAmount: number;
  narration: string | null;
  vatApplicable: boolean;
  periodStart: string | null;
  periodEnd: string | null;
  /** The addendum that charged this line; null for the contract's own lines and an extension's. */
  addendumId?: string | null;
  /** F14-18: the charge type's recognition; absent on an older server. */
  recognition?: ChargeRecognition | null;
  /** Spec §4b: the rent-free concession on the contract's RENT line; 0 elsewhere. */
  rentFreeAmount?: number | null;
  /** #99 / F15-06: what posting did with the line; null on a draft or an older server. */
  postedRecognition?: PostedRecognition | null;
  /** PR #359 R1: what the line charges now after credit addenda; null when never credited (0 = removed). */
  currentAmount?: number | null;
  /** Follow-up ruling R7: the headline (gross) after credit addenda; null when never credited. */
  currentGrossAmount?: number | null;
};

/** Spec §4b: a rent-free window, as read back (concession, days) and as sent. */
export type RentFreePeriod = {
  id?: string | null;
  fromDate: string;
  toDate: string;
  /** The operator's exact concession; null = headline × days ÷ term days. */
  concessionOverride?: number | null;
  note?: string | null;
  /** Read-only: the concession in force. */
  concession?: number | null;
  /** Read-only: inclusive day count. */
  days?: number | null;
};

/** LeaseLineInput — one line as the caller submits it (create, update, renew, extend, amend). */
export type LeaseLineInput = {
  chargeTypeId?: string | null;
  chargeTypeCode?: string | null;
  grossAmount: number;
  discountAmount?: number | null;
  narration?: string | null;
  vatApplicable?: boolean | null;
  creditAccountId?: string | null;
  periodStart?: string | null;
  periodEnd?: string | null;
  /** Honoured on an amend only; must name an addendum of the same lease. */
  addendumId?: string | null;
};

/** CreateLeaseDTO — create/update body for a draft lease. */
export type DraftLeaseInput = {
  unitId: string;
  renterId: string;
  startDate: string;
  endDate: string;
  contractDate?: string | null;
  gracePeriodDays?: number | null;
  /** The contract's free grace period (contract text only); both or neither, inside the term. */
  graceStartDate?: string | null;
  graceEndDate?: string | null;
  /** Print the organisation's grace clause in the contract's addendum; needs the dates. */
  graceClauseInAddendum?: boolean | null;
  firstDueDate?: string | null;
  ejariNumber?: string | null;
  paymentTerms?: number | null;
  installmentDistribution?: InstallmentDistribution | null;
  paymentMethod?: DraftPaymentMethod | null;
  depositPaymentMethod?: DraftPaymentMethod | null;
  paymentReferenceNumber?: string | null;
  agreementDate?: string | null;
  rentVatApplicable?: boolean | null;
  lines: LeaseLineInput[];
  /** Break-it R2 F3: on an update, the lease version the editor loaded; a stale one is refused (409 lease.changed). */
  version?: number | null;
};

/**
 * Break-it R2 F2/F3: `If-Match` for a write checked against the lease version the
 * screen loaded. No version (an older server's lease) → no header, not checked.
 */
/**
 * Review A M3 (break-it round 2): a cheque-grid write moves the lease's version, and
 * the backend says where to in `X-Lease-Version`. The screen adopts it so its next
 * write (another save, the post) names the version it now holds instead of
 * refusing itself with 409 lease.changed. Null when the header is absent (an older
 * backend) — the screen then keeps the version it had.
 */
export type ChequeWrite = { cheques: Cheque[]; version: number | null };

async function sendChequeWrite(method: "POST" | "PUT", path: string, body: unknown,
                               extraHeaders?: Record<string, string>): Promise<ChequeWrite> {
  const headers: Record<string, string> = { ...(body === undefined ? {} : { "Content-Type": "application/json" }), ...extraHeaders };
  const res = await fetch(`${BASE}${path}`, {
    method,
    headers: Object.keys(headers).length ? headers : undefined,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  await throwIfNotOk(res);
  const raw = res.headers?.get?.("X-Lease-Version") ?? null;
  const n = raw == null || raw.trim() === "" ? NaN : Number(raw);
  return { cheques: await res.json(), version: Number.isFinite(n) ? n : null };
}

function ifMatch(version?: number | null): Record<string, string> | undefined {
  return version == null ? undefined : { "If-Match": `"${version}"` };
}

/** LeaseDTO — the lease as read back, including its posting/renewal-chain state and lines. */
export type LeaseDetail = {
  id: string;
  /** Break-it R2 F2/F3: the row's optimistic-lock version; sent back by the editor, the cheque grid and Post. */
  version?: number | null;
  unitId: string;
  renterId: string;
  unitIdentifier: string | null;
  renterName: string | null;
  startDate: string;
  endDate: string;
  status: LeaseStatus;
  rentAmount: number | null;
  depositAmount: number | null;
  /** The original contract's Ejari. Never overwritten by an addendum. */
  ejariNumber: string | null;
  /** F14-33: the Ejari in force — the latest registered addendum's, else `ejariNumber`. */
  currentEjari?: string | null;
  paymentTerms: number | null;
  installmentDistribution: InstallmentDistribution | null;
  paymentMethod: PaymentMethod | null;
  depositPaymentMethod: PaymentMethod | null;
  /**
   * Changeset 228: cheques minus what the contract collects, accepted at import
   * (positive over, negative short); missing or null when they matched. An amendment's
   * grid check expects the lines plus this, as the server's does.
   */
  acceptedChequeDifference?: number | null;
  paymentReferenceNumber: string | null;
  propertyId: string | null;
  propertyName: string | null;
  propertyCode: string | null;
  hasContract: boolean;
  contractNumber: number | null;
  displayContractNumber: string | null;
  agreementDate: string | null;
  rentVatApplicable: boolean | null;
  contractDate: string | null;
  totalDays: number | null;
  gracePeriodDays: number | null;
  /** False when the grace came from the property's default (gap #65); absent on an older server. */
  gracePeriodOverridden?: boolean | null;
  /** The contract's free grace period; absent on an older server. */
  graceStartDate?: string | null;
  graceEndDate?: string | null;
  graceClauseInAddendum?: boolean | null;
  /**
   * When the lease's output VAT is declared (spec 2026-09-24 §1): per instalment,
   * or all at the contract date (older leases and cut-over imports). Absent on an
   * older server.
   */
  vatTiming?: "INSTALMENT" | "CONTRACT" | null;
  firstDueDate: string | null;
  renterAcceptedAt: string | null;
  renewedFromLeaseId: string | null;
  /** PR #359 R1: the rent charged now, after credit addenda; rentAmount is the contract's. */
  currentRentAmount?: number | null;
  /** Spec §2: B → A for a unit transfer, the move date, and (on A) where it moved to. */
  transferredFromLeaseId?: string | null;
  transferMoveDate?: string | null;
  transferredToLeaseId?: string | null;
  transferredToUnit?: string | null;
  transferredToStatus?: string | null;
  /** Scale #16: the renewal drafted or posted from this contract, and its status; null when none. */
  renewedToLeaseId?: string | null;
  renewedToStatus?: LeaseStatus | null;
  /** Scale PR C: the soft "not renewing" mark — when, by whom, why; null when not marked. */
  notRenewingAt?: string | null;
  notRenewingByName?: string | null;
  notRenewingNote?: string | null;
  chainId: string | null;
  receivableAccountId: string | null;
  incomeAccountId: string | null;
  postingJournalId: string | null;
  postedAt: string | null;
  contractValue: number | null;
  /** Set by a termination; null on every other status (spec §9.1). */
  terminatedOn: string | null;
  /** The `TCR`, or null when nothing was unearned. */
  terminationJournalId: string | null;
  terminationNotes: string | null;
  /** #27: when notice was given, by whom, and the move-out date it names. Absent on older rows. */
  noticeDate?: string | null;
  noticeGivenBy?: NoticeParty | null;
  intendedMoveOutDate?: string | null;
  lines: LeaseLine[];
  /** Spec §4c: on a renewal's response only — the one-off lines not copied. */
  skippedOneOffLines?: LeaseLine[] | null;
  /** Spec §4b: the contract's rent-free windows; absent/empty when none. */
  rentFreePeriods?: RentFreePeriod[] | null;
  /** Spec §4a: on a renewal, the headline rent it revised and the change in percent. */
  renewalPreviousRent?: number | null;
  renewalChangePercent?: number | null;
  /** PR #509: the two rents cover terms of different lengths (an extension); the change is stated between annual rents. */
  renewalAnnual?: boolean | null;
  renewalAnnualFrom?: number | null;
  renewalAnnualTo?: number | null;
  renewalAnnualPercent?: number | null;
};

/** AmendLeaseLinesRequest. */
export type AmendLeaseLinesInput = {
  lines: LeaseLineInput[];
  reason?: string | null;
};

/** Spec §4a: how a renewal moves the rent. PERCENT rounds to whole AED and needs the same term length. */
export type RentChangeMode = "NONE" | "PERCENT" | "AMOUNT";
export type RentChange = { mode: RentChangeMode; percent?: number | null; newRentAmount?: number | null };

/** RenewLeaseRequest — `lines` omitted/null means "copy the predecessor's lines". */
export type RenewLeaseInput = {
  contractDate?: string | null;
  startDate: string;
  endDate: string;
  lines?: LeaseLineInput[] | null;
  carryDepositForward: boolean;
  /** Spec §4a: only with copied lines (the server refuses both). */
  rentChange?: RentChange | null;
  /** Spec §4a: the new registration, when known; blank leaves a follow-up on the draft. */
  ejariNumber?: string | null;
  /** Spec §4d: charges added to the renewal, e.g. a renewal fee. */
  additionalLines?: LeaseLineInput[] | null;
  /** Required by the server when the new rent is above the rental index cap; send only when entered. */
  indexOverrideReason?: string | null;
};

/** RenewalPreviewDTO (spec §4a/§4c). */
export type RenewalPreview = {
  baseRent: number | null;
  newRent: number | null;
  changePercent: number | null;
  copiedLines: {
    chargeTypeId: string | null; chargeTypeCode: string | null; chargeTypeName: string | null;
    chargeTypeNameAr: string | null; behaviour: ChargeBehaviour | null;
    grossAmount: number; discountAmount: number | null; vatApplicable: boolean;
  }[];
  skippedOneOffLines: LeaseLine[];
  warnPercent: number | null;
  exceedsWarn: boolean;
  /** PR #358 R1 P2-3: the current lease's rent discount, which does not renew. */
  droppedDiscount?: number | null;
  /** PR #509: set when the terms differ in length (an extension): the change between the annual rents. */
  annualBaseRent?: number | null;
  annualNewRent?: number | null;
  annualChangePercent?: number | null;
  /** Rental index fields: all null/absent when the feature is off. */
  indexStatus?: "OK" | "NO_INDEX" | "NOT_DUBAI" | "NO_EMIRATE" | "NOT_RESIDENTIAL" | null;
  indexMin?: number | null;
  indexMax?: number | null;
  indexAverage?: number | null;
  indexGapPercent?: number | null;
  indexAllowedPercent?: number | null;
  indexCapRent?: number | null;
  indexAboveCap?: boolean | null;
  indexRateId?: string | null;
  indexSource?: string | null;
  indexCheckedOn?: string | null;
  indexUnitResult?: boolean | null;
  noticeDeadline?: string | null;
  noticePassed?: boolean | null;
};

/** ChequeRowInput — one row of a lease's cheque grid, or an extension's registered cheques. */
/** Changeset 210: a cheque book's MICR pair — the routing number (9 digits) and the drawer's account number. */
export type ChequeBookMicr = { routingNumber?: string; accountNo?: string };

export type ChequeRowInput = {
  id?: string | null;
  seqNo?: number | null;
  postingDate?: string | null;
  chequeNumber?: string | null;
  chequeDate?: string | null;
  payeeBank?: string | null;
  payerName?: string | null;
  debitAccountId?: string | null;
  amount: number;
  narration?: string | null;
  mode?: ChequeMode | null;
  /**
   * The output VAT inside `amount` (spec 2026-09-24 §1). Null/absent asks the
   * server for the pro-rata default: the rows without a figure share whatever of
   * the contract's VAT the others have not claimed.
   */
  vatAmount?: number | null;
  /** What the row collects; null/absent on a new row keeps it unsaid, on an existing one keeps its kind. */
  rowKind?: ChequeRowKind | null;
  /** The account the cheque is drawn on; null/absent leaves it, "" clears it (bank reconciliation matches on it). */
  draweeAccountNo?: string | null;
  /** Changeset 210: the MICR line's routing number (9 digits); null/absent leaves it, "" clears it. */
  routingNumber?: string | null;
};

/**
 * What a cheque row collects (PR #348 re-review N1): the server spreads VAT by
 * it, and never onto a DEPOSIT row.
 */
export type ChequeRowKind = "RENT" | "FEE" | "DEPOSIT" | "MIXED";

/** `GET /leases/line-accounts`: the account a line of this charge type is credited to by default. */
export type LineAccountSuggestion = { chargeTypeId: string; accountId: string };

/** ExtendLeaseRequest. */
export type ExtendLeaseInput = {
  newEndDate: string;
  contractDate?: string | null;
  lines: LeaseLineInput[];
  cheques: ChequeRowInput[];
};

/** AddChargeRequest — a mid-term charge on a posted lease, as an addendum. */
export type AddChargeInput = {
  effectiveFrom: string;
  contractDate?: string | null;
  ejariNumber?: string | null;
  reason?: string | null;
  lines: LeaseLineInput[];
  cheques: ChequeRowInput[];
  /** Client ask 14 Dec 2026: the user confirmed cheques that do not total the charge. */
  acceptChequeMismatch?: boolean;
};

/** LeaseAddendumDTO. `ejariPending` is true until an Ejari number is recorded. */
export type LeaseAddendum = {
  id: string;
  addendumNumber: string;
  effectiveFrom: string;
  contractDate: string;
  ejariNumber: string | null;
  ejariPending: boolean;
  reason: string | null;
  value: number;
  tcoJournalId: string;
  tcoEntryNumber: string;
  /**
   * True once `amendLines` has reversed this addendum's own TCO while
   * rebuilding the lease's ledger from a fresh set of lines. The addendum row
   * is not rewritten by an amend, so this is the only way the page can tell
   * its `tcoEntryNumber` is no longer the live entry.
   */
  superseded: boolean;
  createdAt: string;
  /** F14-32: CHARGE (adds lines) or CREDIT (a mid-term reduction, posted as a TCC); absent on an older server. */
  kind?: "CHARGE" | "CREDIT";
  /** For a CREDIT: CHEQUES (instalments handed back / replaced) or CREDIT (left on the renter's account). */
  excess?: "CHEQUES" | "CREDIT" | null;
  credits?: LeaseAddendumCredit[];
};

/** F14-32: one line a credit addendum cut. */
export type LeaseAddendumCredit = {
  leaseLineId: string;
  chargeTypeCode: string | null;
  chargeTypeName: string | null;
  chargeTypeNameAr: string | null;
  newLineAmount: number;
  remainingBefore: number;
  remainingAfter: number;
  creditAmount: number;
  vatAmount: number;
  /** Follow-up ruling R7: the new headline and the concession at that rate; null on an older credit. */
  newGrossAmount?: number | null;
  newRentFreeAmount?: number | null;
};

/** F14-32: ReduceLeaseRequest — a mid-term reduction as a credit addendum. */
export type ReduceLeaseInput = {
  effectiveFrom: string;
  contractDate?: string | null;
  reason?: string | null;
  ejariNumber?: string | null;
  /** Each line cut: its new HEADLINE over its whole window, before the rent-free concession (0 removes it). Ruling R7. */
  lines: { lineId: string; newAmount: number }[];
  excess: "CHEQUES" | "CREDIT";
  returnChequeIds: string[];
  cheques: ChequeRowInput[];
};

/** F14-32: ReductionPreviewDTO. */
export type ReductionPreview = {
  effectiveFrom: string | null;
  lines: {
    lineId: string; chargeTypeCode: string; chargeTypeName: string; chargeTypeNameAr: string | null;
    lineAmount: number; newLineAmount: number; from: string; to: string; remainingDays: number;
    remainingBefore: number; remainingAfter: number; credit: number; vat: number;
    /** Follow-up ruling R7: the headline before and after, and the concession at the new rate (absent on an older server). */
    currentHeadline?: number; newHeadline?: number; newRentFree?: number;
  }[];
  creditNet: number;
  vatFromDeferred: number;
  vatCreditNote: number;
  creditTotal: number;
  returnable: { id: string; seqNo: number; chequeNumber: string | null; chequeDate: string | null; amount: number; vatAmount: number | null }[];
  returnedTotal: number;
  newRowsTotal: number;
  gap: number;
  /** Refusals the post would raise, coded (Common.errors.<code>) with the English text as fallback. */
  problems: { code: string | null; message: string; args: Record<string, unknown> | null }[];
};

/** F14-39: LeaseAssignmentDTO — a lease handed to another renter; balances/overdue filled on a draft. */
export type LeaseAssignment = {
  id: string;
  leaseId: string;
  fromRenterId: string;
  fromRenterName: string | null;
  toRenterId: string;
  toRenterName: string | null;
  effectiveDate: string;
  reason: string | null;
  takeOverOverdue: boolean;
  status: "DRAFT" | "POSTED" | "CANCELLED";
  journalId: string | null;
  journalNumber: string | null;
  createdAt: string;
  postedAt: string | null;
  balances: { accountId: string; accountCode: string | null; accountName: string | null; accountNameAr: string | null; amount: number }[];
  overdue: { chequeId: string; seqNo: number; chequeNumber: string | null; chequeDate: string | null; status: string; amount: number }[];
  chequesMoving: number;
};

export type AssignLeaseInput = { toRenterId: string; effectiveDate: string; reason: string; takeOverOverdue?: boolean | null };

/** Spec §2: TransferLeaseRequest. */
export type TransferLeaseInput = {
  moveDate: string;
  targetUnitId: string;
  endDate?: string | null;
  contractDate?: string | null;
  lines?: LeaseLineInput[] | null;
  chequeDispositions?: { chequeId: string; disposition: "CARRY" | "KEEP" | "RETURN" }[];
  /** With no lines: the new term's rent in place of the suggested one. */
  rent?: number | null;
};

/** Spec §2: TransferPreviewDTO. */
export type TransferPreview = {
  moveDate: string | null;
  targetUnitId: string | null;
  newStart: string | null;
  newEnd: string | null;
  newDays: number;
  earnedThrough: number | null;
  unearned: number | null;
  unearnedVat: number | null;
  balanceCarried: number | null;
  depositCarried: number | null;
  suggestedRent: number | null;
  cheques: { chequeId: string; seqNo: number; chequeNumber: string | null; chequeDate: string | null; amount: number; status: string; disposition: "CARRY" | "KEEP" | "RETURN" }[];
  carriedTotal: number | null;
  gapToCollect: number | null;
  problems: string[];
};

/** AddendumResponse. */
export type AddendumResponse = { addendum: LeaseAddendum; posting: PostLeaseResponse };

/** GenerateChequesRequest — every field optional, the service fills in the lease's own defaults. */
export type GenerateChequesRequest = {
  installments?: number | null;
  firstDueDate?: string | null;
  distribution?: InstallmentDistribution | null;
  payeeBank?: string | null;
  debitAccountId?: string | null;
  foldDepositsAndFeesIntoFirst?: boolean | null;
  mode?: ChequeMode | null;
};

/** ChequeGenerationService.PreviewRow — a row the generator would write. */
export type ChequePreviewRow = {
  seqNo: number;
  chequeDate: string;
  amount: number;
  vat: number;
  narration: string;
  kind: "RENT" | "FEE" | "DEPOSIT" | "MIXED" | null;
};

/** RecognitionService.RentMonth — one calendar month of the rent schedule. */
export type RentMonth = { periodStart: string; periodEnd: string; days: number; amount: number };

/** ChequeDTO — one row of the cheque register. */
export type Cheque = {
  id: string;
  leaseId: string;
  propertyId: string;
  unitId: string;
  renterId: string;
  propertyName: string | null;
  unitIdentifier: string | null;
  renterName: string | null;
  seqNo: number;
  postingDate: string;
  chequeNumber: string | null;
  chequeDate: string | null;
  payeeBank: string | null;
  payerName: string | null;
  debitAccountId: string | null;
  debitAccountName: string | null;
  amount: number;
  narration: string | null;
  mode: ChequeMode;
  status: ChequeStatus;
  failureReason: ChequeFailureReason | null;
  replacesId: string | null;
  replacedById: string | null;
  imageUrl: string | null;
  depositedAt: string | null;
  clearedAt: string | null;
  bouncedAt: string | null;
  returnedAt: string | null;
  pdrJournalId: string | null;
  crtJournalId: string | null;
  cbrJournalId: string | null;
  penaltyAssessmentId: string | null;
  due: boolean;
  overdue: boolean;
  daysOverdue: number;
  /**
   * F14-52: this row is settled in the ledger by something other than its own
   * clearing (e.g. absorbed into a lease settlement) — the server already
   * sends `overdue: false, daysOverdue: 0` for it, but the UI has its own
   * "Replace" action and overdue badge to withhold too.
   */
  ledgerSettled: boolean;
  /**
   * S16-14: banked by the previous owner before an acquisition cut-over
   * (`ChequeService.markSettledBeforeAcquisition`) — the server's
   * `requireOurs` refuses bounce, replace, receipt and return outright for
   * it: "settle it through the acquisition clearing account instead".
   * Optional the same way `ledgerSettled`'s siblings are: an older server
   * (or a fixture that predates this field) reads as `false`, never `undefined.anything`.
   */
  settledBeforeAcquisition?: boolean;
  /**
   * Changeset 220: imported by the cut-over without its routing and/or account
   * number and still without one; the server refuses its deposit until both are
   * filled in on its details (`Cheque.awaitsMicr`). Optional: an older server
   * does not send it.
   */
  micrMissing?: boolean;
  /** Changeset 231: a returned cheque's follow-up status (null until set), and who last set it when. */
  followUpStatus?: import("./homeTabs").FollowUpStatus | null;
  followUpAt?: string | null;
  followUpByName?: string | null;
  /** Changeset 235: the day the returned cheque physically came back from the bank (null until set), who set it when. */
  receivedBackOn?: string | null;
  receivedBackAt?: string | null;
  receivedBackByName?: string | null;
  /** Client, 23 Dec 2026: on the Returned / replace list only, whether the return is open or settled and how. */
  returnOutcome?: ReturnOutcome | null;
  /** F14-24/F14-62: RR-yy/n, given when the money landed; null before that or on rows cleared before the series. */
  receiptNumber?: string | null;
  /**
   * Owner ruling 2026-09-29: the payee read off the attached scan and the
   * organisation's payee check on it (null when it did not run). For a
   * MISMATCH, who confirmed attaching it anyway, and when.
   */
  payeeName?: string | null;
  /** The account the cheque is drawn on (the payer's account at the drawee bank); bank reconciliation matches on it. */
  draweeAccountNo?: string | null;
  /** Changeset 210: the bank routing number on the MICR line (UAE: 9 digits, bank + branch). */
  routingNumber?: string | null;
  payeeCheck?: "MATCH" | "MISMATCH" | "UNREADABLE" | null;
  payeeMismatchConfirmedBy?: string | null;
  payeeMismatchConfirmedByName?: string | null;
  payeeMismatchConfirmedAt?: string | null;
  /**
   * The VAT this instalment collects (part of `amount`) and the net it is charged
   * on — spec 2026-09-24 §1. Optional so a row the client added and has not saved
   * yet, whose VAT the server has still to work out, is typed honestly.
   */
  vatAmount?: number | null;
  vatTaxableAmount?: number | null;
  /** What the row collects, or null when it never said (older rows, typed rows). */
  rowKind?: ChequeRowKind | null;
  /**
   * PR #397 R1-P3-2: on a BOUNCED row, what the ledger still carries on it — the figure the
   * Bounced tile and aging count. Null when not bounced or not known; `amount` stays the face value.
   */
  openAmount?: number | null;
  /** PR #397 R1-P3-1: a write-off awaiting approval names this row — Replace waits for the decision. */
  writeOffPending?: boolean;
  /** PR #399 R1 P3-3: a CANCELLED row an approved bad-debt write-off took. */
  writtenOff?: boolean;
  /** Plan A4: the last withdrawal from the bank (DEPOSITED back to REGISTERED); null when never withdrawn. */
  withdrawnAt?: string | null;
  withdrawnByName?: string | null;
  withdrawalReason?: string | null;
};

// ---- VAT per instalment (spec 2026-09-24 §1 — api/dto/vat) ----

/** `GET /cheques/{id}/settlement-target` (R1 P2-2/P2-3): cash leaves and leaves a bank account owns. */
export type SettlementOption = {
  id: string;
  code: string | null;
  name: string;
  nameAr: string | null;
  kind: "CASH" | "BANK";
  bankAccount: string | null;
};
export type SettlementTarget = { target: SettlementOption | null; options: SettlementOption[] };

export type VatTaxPointKind = "INSTALMENT" | "TERMINATION_ADJUSTMENT" | "CONTRACT" | "SETTLEMENT";
export type VatTaxPointStatus = "PLANNED" | "POSTED" | "CANCELLED";
export type TaxInvoiceKind = "TAX_INVOICE" | "CREDIT_NOTE";

/** VatTaxPointDTO — one row of a lease's VAT schedule. */
export type VatTaxPoint = {
  id: string;
  leaseId: string;
  chequeId: string | null;
  chequeSeqNo: number | null;
  chequeNumber: string | null;
  propertyId: string | null;
  propertyName: string | null;
  unitNumber: string | null;
  kind: VatTaxPointKind;
  taxPointDate: string;
  /** Signed: a termination adjustment that credits VAT back is negative. */
  taxableAmount: number;
  vatAmount: number;
  status: VatTaxPointStatus;
  journalId: string | null;
  journalNumber: string | null;
  invoiceId: string | null;
  invoiceNumber: string | null;
};

/** VatTaxPointRunResult — what "run tax points to date" did, or would do. */
export type VatTaxPointRunResult = {
  preview: boolean;
  posted: number;
  wouldPost: number;
  vatAmount: number;
  points: VatTaxPoint[];
  skippedLocked: number;
  booksLockedThrough: string | null;
  errors: string[];
};

/** TaxInvoiceDTO — a tax invoice or credit note issued on a tax point. */
export type TaxInvoice = {
  id: string;
  invoiceNumber: string;
  kind: TaxInvoiceKind;
  issueDate: string;
  periodStart: string | null;
  periodEnd: string | null;
  leaseId: string;
  chequeId: string | null;
  propertyName: string | null;
  unitNumber: string | null;
  customerName: string | null;
  taxableAmount: number;
  vatRate: number;
  vatAmount: number;
  totalAmount: number;
};

/**
 * `VatController`. The schedule and the run are staff-only; a renter reaches
 * their own invoices through `mine` and `pdfUrl` (the server checks the invoice
 * is addressed to them).
 */
export const vatApi = {
  schedule: (leaseId: string) => get<VatTaxPoint[]>(`/leases/${leaseId}/vat-schedule`),
  leaseInvoices: (leaseId: string) => get<TaxInvoice[]>(`/leases/${leaseId}/tax-invoices`),
  myInvoices: () => get<TaxInvoice[]>("/tax-invoices/mine"),
  /** `dryRun: true` writes nothing and answers with `posted: 0` / `wouldPost: n`. */
  run: (to: string | undefined, dryRun: boolean) =>
    send<VatTaxPointRunResult>("POST", `/finance/vat/tax-points/run${qs({ to, dryRun })}`),
  /**
   * F14-53: `POST /leases/{id}/tax-invoices/contract` — a CONTRACT-timed
   * lease's whole VAT, declared on one tax point at the contract date. The
   * server is the last word on whether this lease may (posted, not a
   * cut-over/import, no tax invoice issued yet); a refusal's message is
   * shown as-is.
   */
  issueContractTaxInvoice: (leaseId: string) => send<TaxInvoice>("POST", `/leases/${leaseId}/tax-invoices/contract`),
  /** Not a fetch — the endpoint streams a PDF; open or download this path directly. */
  pdfUrl: (invoiceId: string) => `${BASE}/tax-invoices/${invoiceId}/pdf`,
};

// ---- recognition (spec §8.2, §8.4 — api/dto/recognition) ----

/** RecognitionEntryDTO — one calendar-month slice of a rent segment. */
export type RecognitionEntry = {
  id: string;
  leaseId: string;
  segmentId: string;
  /**
   * The lease's property, through its unit, denormalised onto the row so the
   * month-end page can group by building without two lazy loads per line.
   *
   * Nullable on the wire, and typed that way here although the schema does not
   * allow a lease without a unit: a null is exactly the row the close would
   * still post, so the page buckets it rather than dropping it.
   */
  propertyId: string | null;
  propertyName: string | null;
  unitName: string | null;
  periodStart: string;
  periodEnd: string;
  days: number;
  amount: number;
  status: RecognitionStatus;
  journalId: string | null;
  journalNumber: string | null;
  /** Instant — an ISO timestamp, not a date. */
  postedAt: string | null;
  /** F14-18: the periodic fee this row earns (its charge type), or null/absent for rent. */
  chargeCode?: string | null;
  chargeName?: string | null;
  chargeNameAr?: string | null;
};

/**
 * RecognitionRunResultDTO — the answer to a month-end run, preview or not.
 *
 * `posted` is **0 on a preview** and `wouldPost` carries the count; on a real
 * run the two are equal (RecognitionRunResultDTO's own doc). A screen that
 * reads `posted` on a preview reports a close that never happened.
 */
export type RecognitionRunResult = {
  preview: boolean;
  posted: number;
  wouldPost: number;
  amount: number;
  entries: RecognitionEntry[];
  skippedLocked: number;
  skippedLockedEntries: RecognitionEntry[];
  booksLockedThrough: string | null;
  failed: number;
  errors: string[];
  /** Break-it R4 money4 F1: rows another run posted meanwhile — done once, not failed. Absent on older backends. */
  alreadyRecognised?: number;
  /** Review of R4-B M10: rows a contract change cancelled or reversed meanwhile — nothing to recognise. */
  withdrawnMeanwhile?: number;
  /** PR #400 review P2-1: locked months this run recognised as catch-ups (absent when none). */
  lockedCatchUp?: LockedCatchUpResult | null;
};

/** F14-27: `GET /finance/recognition/status` — a warning banner's whole answer. */
export type RecognitionStatusSummary = {
  behind: number;
  behindAmount: number;
  oldestPeriodEnd: string | null;
  lastRunFor: string | null;
  lastRunFinishedAt: string | null;
  lastRunPosted: number;
  lastRunFailed: number;
  lastRunErrors: string[];
  /** PR #400 review P2-1: rows the period lock closed while still PLANNED (an older server omits them). */
  lockedUnrecognised?: number;
  lockedUnrecognisedAmount?: number;
  booksLockedThrough?: string | null;
};

/** PR #400 review P2-1: what "Catch up locked months" did, or would do. */
export type LockedCatchUpResult = {
  preview: boolean;
  leases: number;
  months: number;
  amount: number;
  postedOn: string | null;
  monthsNamed: string[];
  errors: string[];
};

// ---- termination (spec §9.1 — api/dto/lease) ----

/** TerminationPreviewDTO — what ending the contract on `date` would do. */
export type TerminationPreview = {
  terminationDate: string;
  earnedRentThroughDate: number;
  recognisedSoFar: number;
  unearnedRent: number;
  /**
   * The VAT charged on that unearned rent, which the same `TCR` credits back as
   * a credit note (`Dr OUTPUT_VAT / Cr RENT_RECEIVABLE`). **Zero on a
   * residential tenancy**, and zero for a deposit line whatever its flag says.
   *
   * Optional here and only here: a backend that has not shipped the field must
   * not make the screen read `NaN` — an absent value is 0, which is what a
   * residential tenancy's is anyway. `receivableAfter` below already has it
   * netted in (`LeaseTerminationService` :155, :414-422), so the client's
   * flip arithmetic never adds it a second time.
   */
  unearnedVat?: number;
  /** Uncleared rows dated after T — the default "hand the paper back". */
  chequesToReturn: Cheque[];
  /** Uncleared rows dated on or before T — the money was already due. */
  chequesToKeep: Cheque[];
  /**
   * Rows that already failed. Neither returned nor kept: `ChequeStatus.isUncleared()`
   * excludes BOUNCED, so sending one of these in either list is refused with
   * "These cheques are not uncleared rows of this lease".
   */
  bouncedOutstanding: Cheque[];
  receivableAfter: number;
  /**
   * On a lease whose VAT is declared per instalment (spec 2026-09-24 §1): the tax
   * points due by T that post first, the pending VAT cancelled, and the settling
   * pair — reversed from "Output VAT – not yet due", declared at T, or credited
   * back. All zeros on a legacy lease; optional for the same reason as `unearnedVat`.
   */
  vatSettlement?: TerminationVatSettlement | null;
  /**
   * Refusals a real termination would raise (e.g. a missing TRN, a date
   * before the latest amendment). Optional for the same reason as
   * `unearnedVat`: an older server's answer must read as "none", not `undefined.length`.
   */
  problems?: string[];
  /** Break-it round 2 F1: what terminate also does that is not a refusal — e.g. discard a renewal draft. */
  notices?: string[];
  /**
   * 14 Dec 2026: the date is before the last recognised day, or inside the period lock.
   * Null/absent when neither: nothing already recognised is taken back.
   */
  backdating?: TerminationBackdating | null;
};

/** TerminationPreviewDTO.Backdating — income already recognised that the date takes back. */
export type TerminationBackdating = {
  lastRecognisedDay: string | null;
  backdated: boolean;
  /** Reversed Dr income / Cr advance rent, then handed back to the tenant with the TCR. */
  revenueReversed: number;
  reversedFrom: string | null;
  reversedTo: string | null;
  /** T, or the first open day when T is in a closed period. */
  postingDate: string;
  periodClosed: boolean;
  booksLockedThrough: string | null;
  /** TENANT_ADMIN / SUPER_ADMIN only; anyone else is refused. */
  callerMayBackdate: boolean;
};

export type TerminationVatSettlement = {
  dueByTerminationDate: number;
  pendingCancelled: number;
  reversedFromDeferred: number;
  declaredAtTermination: number;
  creditedBack: number;
};

/**
 * TerminateLeaseRequest.
 *
 * The two lists are a decision, not a filter: **every** uncleared row must
 * appear in exactly one of them or the request is refused naming the rows it
 * forgot (`LeaseTerminationService.chosenReturns`, :279-315). Both empty means
 * "use the preview's default split".
 */
export type TerminateLeaseInput = {
  terminationDate: string;
  returnChequeIds?: string[] | null;
  keepChequeIds?: string[] | null;
  notes?: string | null;
};

// ---- settlement (spec §9.2 — api/dto/settlement) ----

/** DeductionAttachmentDTO. */
export type DeductionAttachment = {
  id: string;
  deductionId: string;
  name: string;
  /** The name to save the file as: `name` plus the original file's extension. */
  downloadName?: string;
  fileUrl: string;
  fileType: string;
  fileSize: number;
  uploadedAt: string;
};

/** DeductionLineDTO — one charge against the deposit, on the live statement. */
export type DeductionLine = {
  id: string;
  category: DeductionCategory;
  description: string | null;
  amount: number;
  /** The line's own leaf, else the one its category resolves to. Null only for a legacy line. */
  accountId: string | null;
  accountName: string | null;
  autoCalculated: boolean;
  attachments: DeductionAttachment[];
  /** F14-37/F14-61: VAT this recharge line carries on top of `amount` (net); subtracted from `netRefund` as well. */
  vatAmount?: number | null;
  /** F14-61: amount + vatAmount. */
  grossAmount?: number | null;
};

/** AdditionLineDTO — something the landlord owes the renter on top of the deposit. */
export type AdditionLine = {
  id: string;
  category: AdditionCategory;
  description: string | null;
  amount: number;
  accountId: string | null;
  accountName: string | null;
};

/**
 * OutstandingInstrumentDTO — a register row the landlord is still waiting on.
 *
 * Their money sits in PDC receivable, so `receivableBalance` cannot see them
 * and `netRefund` does not net them off — they are listed so the accountant can
 * decide whether to pay a refund out anyway.
 */
export type OutstandingInstrument = {
  id: string;
  seqNo: number;
  mode: ChequeMode;
  chequeNumber: string | null;
  chequeDate: string | null;
  amount: number;
  status: ChequeStatus;
  /** This row exists to collect an approved penalty. */
  penaltyCollection: boolean;
};

/**
 * SettlementStatementDTO — the move-out statement, recomputed from the ledger
 * on every read.
 *
 * `instrumentsOutstanding` / `outstandingInstruments` are optional here and
 * only here: a backend that has not shipped them yet must not be read as
 * "nothing outstanding, go ahead" by accident — the screen treats an absent
 * value as 0, which is the same thing it shows when the register really is
 * empty, and the server re-checks the acknowledgement either way.
 */
export type SettlementStatement = {
  asOf: string;
  earnedRent: number;
  receivedTotal: number;
  /** Debit-positive: +ve the renter owes, −ve the landlord does. */
  receivableBalance: number;
  depositsHeld: number;
  /** APPROVED assessments whose collection row has not cleared. Shown, never added. */
  penaltiesOutstanding: number;
  instrumentsOutstanding?: number;
  outstandingInstruments?: OutstandingInstrument[];
  deductions: DeductionLine[];
  additions: AdditionLine[];
  totalDeductions: number;
  totalAdditions: number;
  /** F14-37/F14-61: Σ of the deduction lines' `vatAmount` — on top of `totalDeductions` (net), already taken off `netRefund`. */
  totalDeductionVat?: number;
  /** F14-61: totalDeductions + totalDeductionVat. */
  totalDeductionsGross?: number;
  /** F14-61: the rate a VAT-able recharge carries on this lease (0 when the lease charges no VAT). */
  vatRate?: number;
  /** F14-61: the deduction categories that carry VAT on a VAT lease. */
  vatableCategories?: DeductionCategory[];
  /** >0 the landlord pays out, <0 the renter still owes. */
  netRefund: number;
  /** PLANNED recognition rows. Non-zero → run recognition before settling. */
  unrecognisedEntries: number;
  /**
   * #100-d: a transferred-out lease's deposit, carried to the successor. Display only —
   * not in `depositsHeld` and never in `netRefund`. `leaseId`/`unitIdentifier` are null
   * when the caller may not read the successor.
   */
  depositCarriedTo?: { leaseId: string | null; unitIdentifier: string | null; amount: number } | null;
  /**
   * Follow-up ruling R1: periodic fees a cut-over lease took to income at posting, with their
   * unearned part (net, per day). Offered, off by default: added as an UNEARNED_FEE_REFUND addition.
   */
  unearnedFeeRefunds?: UnearnedFeeRefund[];
  /** Plan A7: whether the draft applies the deposit against the balance (default false: held separately). */
  depositApplied?: boolean;
  /** Plan A7: receivable + deductions (gross) − additions — what the tenant owes before any deposit. */
  balanceBeforeDeposit?: number;
  /** Plan A7: the deposit refunded on its own (depositsHeld when not applied, else 0). */
  depositRefundable?: number;
  /** Plan A7: what finalise books to refunds payable: max(netRefund, 0) + depositRefundable. */
  refundPayable?: number;
  /** Client answer #15: the deposit may be forfeited (a terminated contract). */
  forfeitAllowed?: boolean;
  /** #15: the draft forfeits the deposit. */
  forfeitDeposit?: boolean;
  /** #15: the deposit left after the deductions — the most that can be forfeited. */
  depositForfeitable?: number;
  /** #15: what finalise credits to forfeited income; already off netRefund and refundPayable. */
  depositForfeited?: number;
  /** Review #534 I1: overstay charges still PROPOSED; finalise is refused while above 0. */
  overstayPending?: number;
  /** 14 Dec 2026: how a terminated contract's balance is made up; null unless terminated. */
  terminationFigures?: TerminationFigures | null;
};

/**
 * SettlementStatementDTO.TerminationFigures. Each is read from the ledger on its own;
 * `adjustments` is what is left over (credit notes, write-offs, receipts off the
 * register). They add up:
 * earnedToTermination + charges − feesReversed + vatCharged − vatReversed
 *   − collected − stillHeld + adjustments = tenantAccount.
 */
export type TerminationFigures = {
  terminationDate: string;
  termDays: number;
  daysOccupied: number;
  contractRent: number;
  earnedToTermination: number;
  /** The rent alone, net of VAT. */
  advanceReversed: number;
  feesReversed: number;
  vatCharged: number;
  vatReversed: number;
  /** Only the cheques this termination handed back. */
  pdcsReturned: number;
  pdcsReturnedCount: number;
  charges: number;
  collected: number;
  stillHeld: number;
  adjustments: number;
  tenantAccount: number;
  depositHeld: number;
};

/** UnearnedFeeRefundDTO (ruling R1). */
export type UnearnedFeeRefund = {
  leaseLineId: string;
  chargeTypeCode: string | null;
  chargeTypeName: string | null;
  chargeTypeNameAr: string | null;
  accountId: string;
  accountName: string | null;
  lineAmount: number;
  from: string;
  to: string;
  days: number;
  unearnedDays: number;
  amount: number;
};

/** SettlementResponseDTO.DeductionDTO — one stored line. */
export type SettlementLine = {
  id: string;
  category: DeductionCategory | null;
  description: string | null;
  amount: number;
  autoCalculated: boolean;
  /** Changeset 234: the approved move-out case that placed this line; it is changed on the case, not here. */
  moveOutCaseId?: string | null;
  type: SettlementLineType;
  additionCategory: AdditionCategory | null;
  accountId: string | null;
  accountName: string | null;
  attachments: DeductionAttachment[];
  /** F14-37/F14-61: mirrors DeductionLineDTO.vatAmount on the stored row; on a FINALIZED row what the STL booked. */
  vatAmount?: number | null;
  grossAmount?: number | null;
};

/** SettlementResponseDTO — the stored row: the draft as saved, or what finalise posted. */
export type SettlementResponse = {
  id: string;
  leaseId: string;
  depositAmount: number;
  totalDeductions: number;
  totalAdditions: number;
  /** F14-61: output VAT on the recharges — on a FINALIZED row, what the STL booked. */
  totalDeductionVat?: number;
  /** F14-61: totalDeductions + totalDeductionVat. */
  totalDeductionsGross?: number;
  /** max(netRefund, 0). */
  refundAmount: number;
  notes: string | null;
  status: SettlementStatus;
  settledBy: string | null;
  settledByName: string | null;
  settledAt: string | null;
  createdAt: string | null;
  settlementDate: string | null;
  earnedRent: number | null;
  receivedTotal: number | null;
  receivableBalance: number | null;
  depositsHeld: number | null;
  penaltiesOutstanding: number | null;
  /** max(-netRefund, 0). */
  balanceDue: number | null;
  /**
   * #102 (review P2-1): on a FINALIZED row, what the renter owes now — live from the
   * ledger (rent + PDC receivable on the lease and renter). Null on a draft.
   */
  stillDue?: number | null;
  /** F14-36: ignored on finalize now and always null — kept for old rows. */
  refundBankAccountId: string | null;
  /** F14-36: Σ of the BPVs posted against this settlement's refund. */
  refundPaid?: number;
  /** F14-36: refundAmount − refundPaid — what "Pay refund" still owes the renter. */
  refundOutstanding?: number;
  /** The STL, or null on a draft. */
  journalId: string | null;
  journalNumber: string | null;
  /** The settlement's balance-due row on the register, when the tenant owed (plan A7). */
  collectionChequeId: string | null;
  /** Plan A7: whether the deposit is applied against the balance. */
  applyDeposit?: boolean;
  /** Plan A7: on a FINALIZED row, what is still open on the balance-due row — the most a payment may record. */
  receivableOutstanding?: number | null;
  /** Plan A7 review: deposit applied against the balance after finalise. */
  depositAppliedAfter?: number | null;
  /** Client answer #15: the deposit left after the deductions is forfeited. */
  forfeitDeposit?: boolean;
  /** #15: the part asked for; null = all of it. */
  forfeitAmount?: number | null;
  /** #15: credited to forfeited income (once FINALIZED, by the STL). */
  depositForfeited?: number | null;
  /**
   * Review #550: the terminated contract's figures frozen with this row. A FINALIZED
   * settlement shows these, never the live statement's (the STL zeroes the account).
   * Null before they were stored: the page then shows no breakdown.
   */
  terminationFigures?: TerminationFigures | null;
  deductions: SettlementLine[];
};

/** SaveSettlementDTO.DeductionItemDTO — one line as the caller submits it. */
export type SaveSettlementLine = {
  id?: string | null;
  category?: DeductionCategory | null;
  description?: string | null;
  amount: number;
  autoCalculated?: boolean;
  type: SettlementLineType;
  additionCategory?: AdditionCategory | null;
  /** Override the leaf this line posts to; omit to let the category resolve it. */
  accountId?: string | null;
};

/** SaveSettlementDTO — the whole grid on every save, never a diff. */
export type SaveSettlementInput = {
  notes?: string | null;
  deductions: SaveSettlementLine[];
  /** Plan A7: apply the deposit against the balance; absent keeps the draft's choice. */
  applyDeposit?: boolean;
  /** Client answer #15: forfeit the deposit left after the deductions (needs applyDeposit). */
  forfeitDeposit?: boolean;
  /** #15: the part to forfeit; null = all of it. */
  forfeitAmount?: number | null;
};

/** Plan A7: SettlementPaymentRequest — the tenant paid the balance a finalised settlement left. */
export type SettlementPaymentInput = {
  mode: "CASH" | "TRANSFER" | "PDC";
  amount: number;
  date: string;
  accountId?: string | null;
  chequeNumber?: string | null;
  chequeDate?: string | null;
  bankName?: string | null;
  notes?: string | null;
  /** F14-20: cash or transfer, confirmed as not on an imported bank statement. */
  notOnStatement?: boolean;
  /** Changeset 210 (9 Dec ruling): a cheque's MICR routing number, 9 digits. Required for PDC. */
  routingNumber?: string | null;
  /** Changeset 210 (9 Dec ruling): a cheque's MICR account number. Required for PDC. */
  accountNo?: string | null;
};

/** Plan A7: RecognitionService.EndedLeaseRun. */
export type EndedLeaseRecognitionRun = {
  through: string;
  posted: number;
  amount: number;
  alreadyPosted: number;
  skippedLocked: number;
  notYetEnded: number;
  errors: string[];
};

/**
 * FinalizeSettlementRequest.
 *
 * F14-36: finalize no longer takes a refund bank account — a refund owed
 * credits "Refunds payable – renters" (RENTER_REFUND_PAYABLE) on the STL and
 * is paid out afterwards by an ordinary BPV naming the settlement (see
 * `voucherApi.post`/`VoucherInput.settlementId`). `acknowledgeOutstanding`
 * is required exactly when the settlement refunds *and* the register still
 * holds something.
 */
export type FinalizeSettlementInput = {
  settlementDate: string;
  acknowledgeOutstanding?: boolean;
  /**
   * Break-it R2 money2 F5: the statement's `netRefund` the page showed. A settlement
   * changed since (another tab saved a deduction) is refused with 409
   * `settlement.changed` instead of posting figures nobody reviewed.
   */
  expectedNetRefund?: number;
  /** Review #534 m2: the forfeited deposit the page showed; a moved forfeit is refused the same way. */
  expectedDepositForfeited?: number;
};

/** PostLeaseResponse — the lease and its cheques re-read after a post, an amend, or an extend. */
export type PostLeaseResponse = {
  lease: LeaseDetail;
  tcoJournalId: string;
  tcoEntryNumber: string;
  cheques: Cheque[];
  /** What the post/amend did that the accountant should know, not an error. */
  notices?: string[];
};

/** LeaseChainLinkDTO (#100-e) — one contract in a lease's history. */
export type LeaseChainLink = {
  id: string;
  unitIdentifier: string | null;
  displayContractNumber: string | null;
  startDate: string;
  endDate: string;
  status: LeaseDetail["status"];
  /** How this contract followed the one before it; null for the first. */
  link: "RENEWED" | "TRANSFERRED" | null;
};

/** PostLeaseDryRunResponse.TransferJournals (#100-f) — what a transfer posts beside B's TCO and PDRs. */
export type TransferJournals = {
  moveDate: string;
  /** PDR reversals on A, dated T: rows leaving A's PDCs (carried or returned). */
  pdrReversals: number;
  pdrReversalTotal: number;
  /** The TCR on A, dated T. */
  unearned: number;
  unearnedVat: number;
  /** C, by a JV on T + 1: <0 prepaid, >0 owed, 0 no JV. */
  balanceCarried: number;
  balanceCarriedDate: string;
  /** The deposit JV on B's contract date. */
  depositCarried: number;
};

/**
 * BackdatedIncome.Options — a contract that started before the month of its
 * contract date: the months its income may start from (yyyy-MM-01) and what the
 * catch-up on the posting date folds for `incomeFrom`.
 */
export type IncomeFromOptions = {
  backdated: boolean;
  earliest: string | null;
  latest: string | null;
  defaultFrom: string | null;
  incomeFrom: string | null;
  catchUpOn: string | null;
  foldedMonths: number;
  foldedAmount: number;
  monthsNamed: string[];
};

/** HoldoverService.VacatePreview — the use-and-occupation charge for a renter who left during a hold. */
export type HoldoverVacatePreview = {
  holdFrom: string;
  movedOutOn: string;
  days: number;
  dayRate: number;
  months: { month: string; days: number; amount: number }[];
  amount: number;
  /** Client answer #14: the rent the day rate came from (the RENT line(s) covering the old end) and its window. */
  basisRent: number;
  basisRentFrom: string | null;
  basisRentTo: string | null;
};

/** `approved` false: the amount was changed, and the charge waits for approval. */
export type HoldoverVacateResult = {
  leaseId: string; amount: number; chargeId: string | null; computedAmount: number; approved: boolean;
};

/** PostLeaseDryRunResponse — every validation a real post would run, nothing written. */
export type PostLeaseDryRunResponse = {
  ok: boolean;
  errors: string[];
  contractValue: number;
  contractValueInclVat: number;
  chequeTotal: number;
  /** QA-16: the refundable deposits on the lines, kept out of contractValue; the cheques still collect them. */
  depositTotal?: number;
  depositCarriedForward: number;
  journals: {
    tco: number; tcoLines: number; pdr: number;
    /** #100-f: on a transfer successor, the transfer's own journal groups; absent/null otherwise. */
    transfer?: TransferJournals | null;
  };
  /** F15-13: a transfer's carried cheques, re-registered on this grid when it posts. */
  carriedCheques?: { seqNo: number; chequeNumber: string | null; chequeDate: string | null; amount: number }[];
  /** What the real post would do that the accountant should know, not an error. */
  notices?: string[];
  /**
   * Client ask (16 Dec 2026): the cheques differ from the amount to collect. Not an error:
   * the post asks the user to confirm it. `difference` = cheques − amount (negative = short).
   */
  chequeMismatch?: { amountToCollect: number; chequeTotal: number; difference: number } | null;
};

/** ChequeActionRequest — the shared shape for deposit/clear/receive/bounce/cancel. */
export type ChequeActionInput = {
  date?: string | null;
  notes?: string | null;
  failureReason?: ChequeFailureReason | null;
  debitAccountId?: string | null;
  /**
   * F14-20: a bank statement already covers this date on the row's account —
   * `bank.statementCovers` refuses the action unless the user confirms the
   * entry is genuinely not on that statement.
   */
  notOnStatement?: boolean;
};

/** DepositBatchRequest — the day's deposit run. */
export type DepositBatchInput = {
  chequeIds: string[];
  date?: string | null;
  debitAccountId?: string | null;
  /** #10: bank each row on its own cheque date; a row dated after today is refused. */
  useChequeDates?: boolean;
};

/** ClearBatchRequest — one bank credit covering several DEPOSITED cheques (#57). */
export type ClearBatchInput = {
  chequeIds: string[];
  clearingDate?: string | null;
  narration?: string | null;
  /** F14-20: see {@link ChequeActionInput.notOnStatement}. */
  notOnStatement?: boolean;
};

/** Plan A4: WithdrawBatchRequest — deposited cheques pulled back from the bank together. */
export type WithdrawBatchInput = {
  chequeIds: string[];
  date?: string | null;
  reason?: string | null;
};

/** ReplaceChequeRequest — what the renter handed over after a bounce. */
export type ReplaceChequeInput = {
  replacements: ChequeRowInput[];
  date?: string | null;
  notes?: string | null;
};

/** ChequeSummaryDTO — the register's summary tiles. */
export type ChequeSummary = {
  registeredCount: number;
  registeredAmount: number;
  depositedCount: number;
  depositedAmount: number;
  clearedThisMonthAmount: number;
  bouncedCount: number;
  bouncedAmount: number;
  dueCount: number;
  dueAmount: number;
  overdueCount: number;
  overdueAmount: number;
};

/** AgingReportDTO. */
export type AgingReport = {
  buckets: {
    label: string;
    fromDays: number;
    toDays: number | null;
    count: number;
    amount: number;
    rows: {
      chequeId: string;
      leaseId: string;
      renterName: string | null;
      propertyName: string | null;
      unitIdentifier: string | null;
      chequeNumber: string | null;
      chequeDate: string;
      amount: number;
      daysOverdue: number;
    }[];
  }[];
  totalOutstanding: number;
  totalCount: number;
};

/** LeaseChequeStatsDTO — one lease's collection position, for a batch of leases. */
export type LeaseChequeStats = {
  leaseId: string;
  total: number;
  cleared: number;
  uncleared: number;
  bounced: number;
  totalAmount: number;
  clearedAmount: number;
  dueAmount: number;
  /** REGISTERED + DEPOSITED + ONLINE_PENDING. */
  unclearedAmount?: number;
  /** The live contract instalments: not REPLACED / CANCELLED / TRANSFERRED, not a penalty row (as the cheque grid). */
  liveCount?: number;
  liveAmount?: number;
  /** The cleared part of liveAmount. */
  liveClearedAmount?: number;
};

/** PenaltyAssessmentDTO. */
export type PenaltyAssessment = {
  id: string;
  leaseId: string;
  chequeId: string | null;
  chequeNumber: string | null;
  renterId: string;
  renterName: string | null;
  propertyId: string;
  propertyName: string | null;
  reason: PenaltyReason;
  amount: number;
  description: string | null;
  /**
   * F14-31: when set, the description is server-generated and this names the
   * translation key under `Cheques.penaltyDescription.<code>`, with
   * `descriptionArgs` as its values — `failureReason` in those args is
   * itself a `ChequeFailureReason` and reads through
   * `Cheques.failureReasons`. `description` stays the free-text fallback for
   * a row with no code.
   */
  descriptionCode?: "chequeReturned" | "clearedLate" | null;
  descriptionArgs?: Record<string, string> | null;
  /** When the charged-for thing happened (#12); null on rows proposed before it was recorded. */
  incidentDate?: string | null;
  status: PenaltyAssessmentStatus;
  proposedBy: string | null;
  proposedAt: string | null;
  approvedBy: string | null;
  approvedAt: string | null;
  journalId: string | null;
  collectionChequeId: string | null;
  collectionStatus: ChequeStatus | null;
  resolutionNote: string | null;
  /** F14-28: set once POST /penalties/{id}/reduce has lowered a PROPOSED row's amount. */
  proposedAmount?: number | null;
  /** F14-30: VAT on top of `amount`; the renter owes amount + vatAmount. */
  vatable?: boolean;
  vatAmount?: number;
  /** F15-18: the VAT the charge carries — posted, or what approval will add while proposed. */
  expectedVat?: number;
  /** F14-49 / F14-50: what raised the charge. */
  sourceType?: "TICKET" | "BOOKING" | null;
  sourceId?: string | null;
  /** Client answer #14: an overstay's pricing; null on every other charge. */
  overstayBasis?: OverstayBasis | null;
};

/** PenaltyAssessmentDTO.OverstayBasis — the rent an overstay was priced from, and any change to it. */
export type OverstayBasis = {
  rent: number | null;
  rentFrom: string | null;
  rentTo: string | null;
  dayRate: number | null;
  days: number | null;
  computedAmount: number;
  overrideReason: string | null;
};

/** LeaseJournalVoucherRequest: `amount` is net; `vatable` adds 5 % (refused on a lease without VAT). */
export type LeaseJournalVoucherInput = {
  entryDate?: string | null;
  accountId: string;
  amount: number;
  vatable?: boolean | null;
  narration: string;
};

/** ProposePenaltyRequest. */
export type ProposePenaltyInput = {
  leaseId: string;
  chequeId?: string | null;
  reason: PenaltyReason;
  amount: number;
  description?: string | null;
  /** yyyy-MM-dd, Asia/Dubai; defaults to today server-side and may not be in the future. */
  incidentDate?: string | null;
  /** F14-30: null = the reason's default on a VAT lease; true is refused on a lease without VAT. */
  vatable?: boolean | null;
};

/** RenterChequeDTO — a row of the renter's own "my payments" screen. */
export type RenterCheque = {
  id: string;
  leaseId: string;
  installmentNumber: number;
  dueDate: string;
  amount: number;
  status: ChequeStatus;
  mode: ChequeMode;
  chequeNumber: string | null;
  bankName: string | null;
  narration: string | null;
  propertyName: string | null;
  unitIdentifier: string | null;
  renterName: string | null;
  due: boolean;
  overdue: boolean;
  daysOverdue: number;
  gracePeriodDays: number;
  penaltyOutstanding: number;
  payable: number;
  /**
   * Whether the gateway would actually take this row — the server's own
   * predicate, not a guess from `status` and `mode` here.
   * `ChequeService.registerOnlinePending` (:656-662) refuses anything but a
   * PDC or an ONLINE row ("Only a post-dated cheque or an online row can be
   * paid through the gateway; row 3 is a CASH receipt"), and `payable` alone
   * did not say so — a lease drafted with CASH or TRANSFER instalments showed
   * the renter a Pay button that failed with a raw Java string every time.
   *
   * Optional because a backend that has not shipped the field yet must not
   * turn the button on: {@link PayOnlineButton} treats an absent value as
   * false.
   */
  payableOnline?: boolean;
  onlineEnabled: boolean;
  penaltyAssessmentId: string | null;
  failureReason: ChequeFailureReason | null;
  clearedAt: string | null;
  statusChangedAt: string | null;
  /**
   * Why a row the Tenant owes cannot be paid online although the property takes
   * online payments — a code under `OnlinePayments.errors` (`payment.bouncePartlySettled`:
   * pay the remaining `payable` at the office; `payment.bounceBalanceUnknown`). Optional:
   * an older server does not send it.
   */
  onlineRefusal?: string | null;
  /** The day the cheque was banked; null when it never was. Optional: an older server does not send it. */
  depositedAt?: string | null;
  /** A scan is attached; open it with `chequeApi.scanUrl` (the renter's own rows only). Optional, as above. */
  hasImage?: boolean;
  /** Banked by a previous owner of the unit: the server refuses its receipt. Optional, as above. */
  settledBeforeAcquisition?: boolean;
};

/** CreateOrderResponseDTO. */
export type CreateOrderResponse = {
  orderId: string;
  amount: number;
  currency: string;
  gatewayKey: string;
  gatewayCode: string;
  sdkJsUrl: string;
  renterName: string | null;
  renterEmail: string | null;
};

/** VerifyPaymentRequestDTO. */
export type VerifyPaymentInput = {
  gatewayOrderId: string;
  gatewayPaymentId: string;
  gatewaySignature: string;
};

/** VerifyPaymentResponseDTO. */
export type VerifyPaymentResult = {
  success: boolean;
  message: string | null;
  paymentId: string | null;
};

/**
 * UnappliedOnlinePaymentDTO — a captured online payment whose cheque row never
 * settled (gateway captured the money, the register row it was meant to clear
 * is not CLEARED), so finance owes the renter a refund.
 *
 * Not on the branch yet as a backend type when this client was written — Task
 * 16 was handed the exact contract ahead of the parallel backend work
 * (`GET /online-payments/unapplied`, `GET /online-payments/unapplied/count`).
 * Both endpoints are SA/TA/ACCOUNTANT, same as {@link chequeApi.cancel}'s
 * `canCancelCheques`.
 */
export type UnappliedOnlinePayment = {
  id: string;
  createdAt: string;
  capturedAt: string | null;
  amount: number;
  currency: string;
  gatewayOrderId: string | null;
  gatewayPaymentId: string | null;
  failureReason: string | null;
  chequeId: string | null;
  chequeNumber: string | null;
  chequeStatus: ChequeStatus | null;
  leaseId: string | null;
  displayContractNumber: string | null;
  renterName: string | null;
  propertyName: string | null;
  unitIdentifier: string | null;
};

export type UnappliedOnlinePaymentCount = { count: number; totalAmount: number };

// ---- query shapes ----

export type ChequeListQuery = {
  propertyId?: string;
  status?: ChequeStatus;
  mode?: ChequeMode;
  from?: string;
  to?: string;
  /** Plan A4: the day the cheque was banked, not the date on it. */
  depositedFrom?: string;
  depositedTo?: string;
  /** Plan A4: one contract's rows only. */
  leaseId?: string;
  search?: string;
  page?: number;
  size?: number;
};

export type ChequeDueQuery = {
  propertyId?: string;
  asOf?: string;
  page?: number;
  size?: number;
};

export type PostDatedQuery = {
  propertyId?: string;
  month?: string;
  /** Demo feedback 2026-09-29: a maturity window, both ends inclusive (yyyy-MM-dd); overrides `month`. */
  from?: string;
  to?: string;
};

/** `GET /cheques/post-dated/paged`: the window and property of {@link PostDatedQuery}, a page at a time. */
export type PostDatedPageQuery = PostDatedQuery & { page?: number; size?: number };

/**
 * `GET /cheques/post-dated/totals` (scale follow-up): what one page cannot add up — the window's
 * count and total, each maturity date's full subtotal, and `amountBefore`, the running total of
 * every row ahead of row `offset` (the first row of the page on screen).
 */
export type PostDatedTotals = {
  count: number;
  total: number;
  days: { date: string; count: number; amount: number }[];
  amountBefore: number;
};

export type PenaltyListQuery = {
  leaseId?: string;
  status?: PenaltyAssessmentStatus;
  propertyId?: string;
  page?: number;
  size?: number;
};

// ---- API objects ----

export const chargeTypeApi = {
  list: (activeOnly?: boolean) => get<ChargeType[]>(`/finance/charge-types${qs({ activeOnly })}`),
  create: (body: ChargeType) => send<ChargeType>("POST", "/finance/charge-types", body),
  update: (id: string, body: ChargeType) => send<ChargeType>("PUT", `/finance/charge-types/${id}`, body),
};

export const leaseApi = {
  get: (id: string) => get<LeaseDetail>(`/leases/${id}`),
  /** #100-e: the lease's whole history (renewals and transfers), oldest first; unreadable contracts left out. */
  chain: (id: string) => get<LeaseChainLink[]>(`/leases/${id}/chain`),
  /**
   * The leases list. `status`, `propertyId` and `buildingId` (S16-02: the tower,
   * a Building id) are filters, not hints: they narrow the page the server
   * hands back (`LeaseController#getAllLeasesPaged`, single-valued `status` —
   * not a CSV). A client-side filter over the page already fetched hid every
   * match outside that one page. `sort` is Spring's `field,dir` (the endpoint's
   * Pageable); omitted, the server's default applies.
   */
  paged: (q: { search?: string; status?: LeaseStatus; propertyId?: string; buildingId?: string; page?: number; size?: number; sort?: string;
                /** Dropped server-side before the page is cut (CSV of statuses). */
                excludeStatus?: LeaseStatus[];
                /** Scale #16, the renewal season: expiry window (inclusive ISO dates), floor (unit-number prefix), successor state. */
                endDateFrom?: string; endDateTo?: string; floor?: string; successor?: SuccessorState;
                /** Scale PR C: UNMARKED = no "not renewing" mark; NOT_RENEWING = marked, or on notice. */
                mark?: RenewalMark } = {}) =>
    get<Page<LeaseDetail>>(
      `/leases/paged${qs({ search: q.search, status: q.status, propertyId: q.propertyId, buildingId: q.buildingId, excludeStatus: q.excludeStatus,
        endDateFrom: q.endDateFrom, endDateTo: q.endDateTo, floor: q.floor, successor: q.successor && q.successor !== "ANY" ? q.successor : undefined,
        mark: q.mark && q.mark !== "ANY" ? q.mark : undefined,
        page: q.page ?? 0, size: q.size ?? 25, sort: q.sort })}`,
    ),
  createDraft: (body: DraftLeaseInput) => send<LeaseDetail>("POST", "/leases", body),
  updateDraft: (id: string, body: DraftLeaseInput) => send<LeaseDetail>("PUT", `/leases/${id}`, body),
  /** Spec §4b: replace a DRAFT's rent-free periods; returns the lease with the concession applied. */
  setRentFreePeriods: (id: string, periods: RentFreePeriod[], version?: number | null) =>
    send<LeaseDetail>("PUT", `/leases/${id}/rent-free-periods`, periods, ifMatch(version)),
  /**
   * Break-it R2 F2: `version` is the lease version the Post dialog loaded; a stale one is refused (409 lease.changed).
   * `acceptChequeMismatch` (client ask, 16 Dec 2026): the user saw the `lease.chequeMismatch` refusal's figures and
   * chose "Post anyway"; the difference stays on the tenant's account.
   */
  post: (id: string, version?: number | null, incomeFrom?: string | null, acceptChequeMismatch?: boolean) =>
    send<PostLeaseResponse>("POST", `/leases/${id}/post`,
      acceptChequeMismatch
        ? { version: version ?? null, incomeFrom: incomeFrom ?? null, acceptChequeMismatch: true }
        : incomeFrom ? { version: version ?? null, incomeFrom } : version == null ? undefined : { version }),
  /** Back-dated contracts: the months income may start from and what the catch-up would fold. */
  incomeFrom: (id: string, incomeFrom?: string | null) =>
    get<IncomeFromOptions>(`/leases/${id}/income-from${qs({ incomeFrom: incomeFrom ?? undefined })}`),
  /** A lease on hold whose renter left: the use-and-occupation charge for a move-out date. */
  holdoverVacatePreview: (id: string, movedOutOn: string) =>
    get<HoldoverVacatePreview>(`/leases/${id}/holdover/vacate-preview${qs({ movedOutOn })}`),
  /** `amount`/`reason`: #14 — charge a different amount than computed (needs a reason; waits for approval). */
  holdoverVacate: (id: string, movedOutOn: string, expectedAmount: number, amount?: number, reason?: string) =>
    send<HoldoverVacateResult>("POST", `/leases/${id}/holdover/vacate`, { movedOutOn, expectedAmount, amount, reason }),
  /** `?dryRun=true` — every validation a post would run, nothing written. */
  dryRunPost: (id: string) => send<PostLeaseDryRunResponse>("POST", `/leases/${id}/post${qs({ dryRun: true })}`),
  amendLines: (id: string, body: AmendLeaseLinesInput) => send<PostLeaseResponse>("POST", `/leases/${id}/amend-lines`, body),
  renew: (id: string, body: RenewLeaseInput) => send<LeaseDetail>("POST", `/leases/${id}/renew`, body),
  /** Spec §4a/§4c: what renewing on these terms would draft; writes nothing. */
  renewalPreview: (id: string, q: { startDate: string; endDate: string; mode?: RentChangeMode; percent?: number | null; amount?: number | null; carryDeposit?: boolean }) =>
    get<RenewalPreview>(`/leases/${id}/renewal-preview${qs({ startDate: q.startDate, endDate: q.endDate, mode: q.mode ?? "NONE", percent: q.percent ?? undefined, amount: q.amount ?? undefined, carryDeposit: q.carryDeposit ?? false })}`),
  extend: (id: string, body: ExtendLeaseInput) => send<PostLeaseResponse>("POST", `/leases/${id}/extend`, body),
  addCharge: (id: string, body: AddChargeInput) => send<AddendumResponse>("POST", `/leases/${id}/addenda`, body),
  addenda: (id: string) => get<LeaseAddendum[]>(`/leases/${id}/addenda`),
  reductionPreview: (id: string, body: ReduceLeaseInput) =>
    send<ReductionPreview>("POST", `/leases/${id}/reductions/preview`, body),
  reduce: (id: string, body: ReduceLeaseInput) => send<AddendumResponse>("POST", `/leases/${id}/reductions`, body),
  assignments: (id: string) => get<LeaseAssignment[]>(`/leases/${id}/assignments`),
  transferPreview: (id: string, moveDate: string, targetUnitId: string, endDate?: string | null) =>
    get<TransferPreview>(`/leases/${id}/transfer/preview?moveDate=${encodeURIComponent(moveDate)}&targetUnitId=${encodeURIComponent(targetUnitId)}${endDate ? `&endDate=${encodeURIComponent(endDate)}` : ""}`),
  transfer: (id: string, body: TransferLeaseInput) => send<LeaseDetail>("POST", `/leases/${id}/transfer`, body),
  draftAssignment: (id: string, body: AssignLeaseInput) => send<LeaseAssignment>("POST", `/leases/${id}/assignments`, body),
  postAssignment: (id: string, assignmentId: string, takeOverOverdue?: boolean) =>
    send<LeaseAssignment>("POST", `/leases/${id}/assignments/${assignmentId}/post`, { takeOverOverdue: !!takeOverOverdue }),
  cancelAssignment: (id: string, assignmentId: string) =>
    send<void>("DELETE", `/leases/${id}/assignments/${assignmentId}`),
  recordAddendumEjari: (id: string, addendumId: string, ejariNumber: string) =>
    send<LeaseAddendum>("PATCH", `/leases/${id}/addenda/${addendumId}/ejari`, { ejariNumber }),
  cheques: (id: string) => get<Cheque[]>(`/leases/${id}/cheques`),
  /**
   * Client request (2026-10-28): per charge type, the Ledger a line on this property is
   * credited to when none is picked — what the save writes. Types with nothing mapped are absent.
   */
  lineAccounts: (propertyId: string) =>
    get<LineAccountSuggestion[]>(`/leases/line-accounts${qs({ propertyId })}`),
  /** Owner request (2026-09-29): what generateCheques would write for this request, written nowhere. */
  previewCheques: (id: string, req?: GenerateChequesRequest) =>
    send<ChequePreviewRow[]>("POST", `/leases/${id}/cheques/preview`, req ?? {}),
  /** Owner request (2026-09-29): the monthly rent the contract will recognise (ProrationEngine), written nowhere. */
  rentSchedulePreview: (id: string) => get<RentMonth[]>(`/leases/${id}/recognition/preview`),
  /** Review A M3: answers with the rows and the lease version the write left behind (adopt it). */
  generateCheques: (id: string, req?: GenerateChequesRequest, version?: number | null) =>
    sendChequeWrite("POST", `/leases/${id}/cheques/generate`, req, ifMatch(version)),
  /** Changeset 210: optionally the MICR pair, written on every numbered row that has neither yet. */
  generateChequeNumbers: (id: string, startingNumber: string, micr?: ChequeBookMicr) =>
    send<Cheque[]>("POST", `/leases/${id}/cheques/numbers`, { startingNumber, ...micr }),
  /** Review A M3: as generateCheques — a save that changes only dates or numbers still moves the version. */
  saveCheques: (id: string, rows: ChequeRowInput[], version?: number | null) =>
    sendChequeWrite("PUT", `/leases/${id}/cheques`, rows, ifMatch(version)),
  /** GET /finance/journals?leaseId — the plan-1 journals list, filtered to one lease. */
  journals: (leaseId: string, q: { page?: number; size?: number } = {}) =>
    get<Page<JournalEntry>>(`/finance/journals${qs({ leaseId, page: q.page ?? 0, size: q.size ?? 25 })}`),
};

/**
 * Month-end close (spec §8.4) and the lease page's Recognition schedule tab.
 *
 * `RecognitionController` refuses a `to` later than today on **both** `pending`
 * and `run` ("Cannot recognise income for periods that have not ended",
 * RecognitionController.java:145-157), and refuses either of them outright when
 * a SUPER_ADMIN has not picked an organisation ("Select an organisation first",
 * :131-135). Both arrive as a 400 with the message in `ApiError.message`.
 */
export const recognitionApi = {
  /** Everything still waiting to be recognised as of `to` (default: today), oldest period first. */
  pending: (to?: string) => get<RecognitionEntry[]>(`/finance/recognition/pending${qs({ to })}`),
  /** `preview: true` writes nothing and answers with `posted: 0` / `wouldPost: n`. */
  run: (to: string | undefined, preview: boolean) =>
    send<RecognitionRunResult>("POST", `/finance/recognition/run${qs({ to, preview })}`),
  /** One lease's whole schedule, every status, oldest period first. Open to PROPERTY_MANAGER. */
  leaseSchedule: (leaseId: string) => get<RecognitionEntry[]>(`/leases/${leaseId}/recognition`),
  /** Plan A7: recognise a terminated/expired contract now, up to the day it ended (finance roles). */
  runForEndedLease: (leaseId: string) =>
    send<EndedLeaseRecognitionRun>("POST", `/leases/${leaseId}/recognition/run`),
  /** F14-27: whether the close is behind, and how the last run went. */
  status: () => get<RecognitionStatusSummary>("/finance/recognition/status"),
  /** PR #400 review P2-1: recognise months the lock closed while still planned, dated the day after the lock. */
  catchUpLocked: (preview: boolean) =>
    send<LockedCatchUpResult>("POST", `/finance/recognition/catch-up-locked${qs({ preview })}`),
};

/** Who gave notice (#27): the renter leaving, or the landlord serving notice. */
export type NoticeParty = "RENTER" | "LANDLORD";

/** GiveNoticeRequest — every field optional; the server defaults the date to today and the party to RENTER. */
export type GiveNoticeInput = {
  notes?: string | null;
  noticeDate?: string | null;
  givenBy?: NoticeParty | null;
  intendedMoveOutDate?: string | null;
};

/** `LeaseService.RenewalMark`: the season's "not renewing" reading. */
export type RenewalMark = "ANY" | "UNMARKED" | "NOT_RENEWING";

/** `RenewalMarkService.Mark`. */
export type NotRenewingMark = { leaseId: string; notRenewing: boolean; at: string | null; by: string | null; note: string | null };

/** The soft "not renewing" mark (scale PR C ruling): a note on the renewal, no notice, reversible. */
export const renewalMarkApi = {
  set: (leaseId: string, note?: string | null) =>
    announcingChange(send<NotRenewingMark>("POST", `/leases/${leaseId}/renewal/not-renewing`, { note: note ?? null })),
  undo: (leaseId: string) =>
    announcingChange(send<NotRenewingMark>("DELETE", `/leases/${leaseId}/renewal/not-renewing`)),
};

/** `LeaseBatch.DraftGrid`: one renewal draft's cheque grid for bulk numbering. */
export type DraftGrid = BatchRefusal & {
  leaseId: string; ok: boolean; version: number | null; contractNumber: string | null;
  unitIdentifier: string | null; renterName: string | null; propertyName: string | null; cheques: Cheque[] | null;
};
export type ChequeNumberRow = { chequeId: string; chequeNumber: string | null; payeeBank: string | null; chequeDate: string | null; amount: number };
export type DraftNumbers = { leaseId: string; version: number | null; rows: ChequeNumberRow[] };
export type DraftRowError = { chequeId: string | null; field: string | null; code: string | null; message: string };
export type DraftNumbersRow = BatchRefusal & {
  leaseId: string; ok: boolean; version: number | null; cheques: Cheque[] | null; rowErrors: DraftRowError[];
};

/** Bulk cheque numbering of renewal drafts (`LeaseController` cheques-batch): each draft saved by the single grid save. */
export const chequeBatchApi = {
  load: (leaseIds: string[]) => send<DraftGrid[]>("POST", "/leases/cheques-batch/load", { leaseIds }),
  save: (drafts: DraftNumbers[]) => announcingChange(send<DraftNumbersRow[]>("POST", "/leases/cheques-batch", { drafts })),
};

/** `LeaseService.SuccessorState`: has a renewal (or transfer) been drafted from the contract? */
export type SuccessorState = "ANY" | "NONE" | "DRAFTED";

/** `LeaseBatch.RentRule`: no change, +x %, or + an amount (whole AED, half up). */
export type BulkRentRule = { mode: "NONE" | "PERCENT" | "ADD"; percent?: number | null; amount?: number | null };

/** `LeaseBatch.RenewRequest` (scale #16 bulk renew). */
export type BulkRenewInput = {
  leaseIds: string[];
  rule: BulkRentRule;
  /** null = as long as the current term (the single renew dialog's proposal). */
  termMonths?: number | null;
  contractDate?: string | null;
  carryDepositForward: boolean;
  /** Also cut each draft's cheque grid with the draft editor's defaults. */
  generateGrid: boolean;
  additionalLines?: LeaseLineInput[] | null;
  /** One shared reason for every contract above its rental index cap; send only when entered. */
  indexOverrideReason?: string | null;
};

/** A batch row's refusal, in the single act's words (`code`/`args` for `serverText`). */
export type BatchRefusal = { code?: string | null; args?: Record<string, unknown> | null; message?: string | null };

export type BulkRenewRow = BatchRefusal & {
  leaseId: string;
  ok: boolean;
  renewalLeaseId: string | null;
  startDate: string | null;
  endDate: string | null;
  previousRent: number | null;
  newRent: number | null;
  changePercent: number | null;
  chequeRows: number;
  /** Rental index, null on a failed row or when the feature is off. */
  indexAllowedPercent?: number | null;
  indexCapRent?: number | null;
  indexAboveCap?: boolean | null;
  indexStatus?: string | null;
};

/** `LeaseBatch.TerminateRequest` (scale #17): null date = each contract's own end date. */
export type BulkTerminateInput = {
  leaseIds: string[]; terminationDate?: string | null; notes?: string | null;
  /** Per contract, the cheque split its preview showed; the server refuses a contract whose register changed since. */
  splits?: Record<string, { returnChequeIds: string[]; keepChequeIds: string[] }>;
};

export type BulkTerminatePreviewRow = BatchRefusal & {
  leaseId: string;
  ok: boolean;
  terminationDate: string | null;
  preview: TerminationPreview | null;
};

export type BulkTerminateRow = BatchRefusal & {
  leaseId: string;
  ok: boolean;
  terminationDate: string | null;
  status: LeaseStatus | null;
  terminationJournalId: string | null;
};

/** The most contracts the server takes per batch call (`LeaseBatch.MAX_LEASES`). */
export const BATCH_MAX = 100;

/**
 * The renewal season's batch acts (`LeaseController` renew-batch, terminate-batch). Each
 * contract is processed by the single-contract service in a transaction of its own; the
 * answer is one row per contract, in the order sent.
 */
export const leaseBatchApi = {
  renew: (body: BulkRenewInput) =>
    announcingChange(send<BulkRenewRow[]>("POST", "/leases/renew-batch", body)),
  previewTerminate: (body: BulkTerminateInput) =>
    send<BulkTerminatePreviewRow[]>("POST", "/leases/terminate-batch/preview", body),
  terminate: (body: BulkTerminateInput) =>
    announcingChange(send<BulkTerminateRow[]>("POST", "/leases/terminate-batch", body)),
};

/** Notice and termination (spec §9.1) — `LeaseController` :250-296. */
export const terminationApi = {
  /** Readable by a PROPERTY_MANAGER on their own buildings; writing is one role narrower. */
  preview: (id: string, date: string) =>
    get<TerminationPreview>(`/leases/${id}/terminate/preview${qs({ date })}`),
  terminate: (id: string, body: TerminateLeaseInput) => send<LeaseDetail>("POST", `/leases/${id}/terminate`, body),
  /** ACTIVE → NOTICE_GIVEN. Writes no journal, which is why it admits a manager. */
  notice: (id: string, body: GiveNoticeInput = {}) => send<LeaseDetail>("POST", `/leases/${id}/notice`, body),
};

/**
 * The move-out statement (spec §9.2) — `LeaseController` :309-369.
 *
 * `statement` is the live computation and `get` is the stored row; they are two
 * different documents and the screen needs both. `get` answers **404** when the
 * lease has no settlement yet, which is not an error — it is the normal state
 * before the first Save draft.
 */
export const settlementApi = {
  statement: (id: string) => get<SettlementStatement>(`/leases/${id}/settlement/preview`),
  get: (id: string) => get<SettlementResponse>(`/leases/${id}/settlement`),
  saveDraft: (id: string, body: SaveSettlementInput) =>
    send<SettlementResponse>("POST", `/leases/${id}/settlement/draft`, body),
  finalize: (id: string, body: FinalizeSettlementInput) =>
    send<SettlementResponse>("POST", `/leases/${id}/settlement/finalize`, body),
  /** Plan A7: record cash, a transfer or a cheque against a finalised settlement's balance. */
  recordPayment: (id: string, body: SettlementPaymentInput) =>
    send<Cheque>("POST", `/leases/${id}/settlement/payment`, body),
  /** Plan A7 review: apply the deposit still refundable against the balance still open. */
  applyDeposit: (id: string, date?: string) =>
    send<SettlementResponse>("POST", `/leases/${id}/settlement/apply-deposit${date ? qs({ date }) : ""}`),
  /** Plan A7: the statement PDF (draft or finalised). Not a fetch — the endpoint streams a PDF. */
  statementPdfUrl: (id: string) => `${BASE}/leases/${id}/settlement/statement.pdf`,
};

/** Which returned cheques the Returned / replace screen lists: the working queue (default), the settled ones, or both. */
export type ReturnedView = "OPEN" | "SETTLED" | "ALL";

/** How a returned cheque was closed (server `ReturnOutcomeDTO.How`). */
export type ReturnSettledHow =
  | "REPLACED" | "REPLACED_PENDING" | "REPLACEMENT_BOUNCED" | "RECEIPT" | "SETTLEMENT" | "WRITTEN_OFF" | "TRANSFERRED"
  | "RETURNED" | "LEDGER";

export interface ReturnOutcome {
  settled: boolean;
  how: ReturnSettledHow | null;
  settledOn: string | null;
  outstanding: number | null;
  replacements: { id: string; chequeNumber: string | null; mode: ChequeMode; status: ChequeStatus; date: string | null; receiptNumber: string | null; bounced?: boolean }[];
  receiptNumbers: string[];
}

export interface ChequeReceivedBack {
  chequeId: string;
  receivedBackOn: string | null;
  setAt: string | null;
  setByName: string | null;
}

export const chequeApi = {
  list: (q: ChequeListQuery) => get<Page<Cheque>>(`/cheques${qs(q)}`),
  due: (q: ChequeDueQuery) => get<Page<Cheque>>(`/cheques/due${qs(q)}`),
  /** The Returned / replace queue: returned cheques whose debt the ledger still carries (tutorial 40). */
  returned: (q: { propertyId?: string; status?: ReturnedView; page?: number; size?: number }) =>
    get<Page<Cheque>>(`/cheques/returned${qs(q)}`),
  /** Changeset 235: the day a returned cheque came back from the bank; null clears it. */
  setReceivedBack: (id: string, date: string | null) =>
    send<ChequeReceivedBack>("PUT", `/cheques/${encodeURIComponent(id)}/received-back`, { date }),
  toDeposit: (q: ChequeDueQuery) => get<Page<Cheque>>(`/cheques/to-deposit${qs(q)}`),
  postDated: (q: PostDatedQuery) => get<Cheque[]>(`/cheques/post-dated${qs(q)}`),
  /** The post-dated book a page at a time, in maturity order (scale follow-up; `postDated` is unbounded). */
  postDatedPaged: (q: PostDatedPageQuery) => get<Page<Cheque>>(`/cheques/post-dated/paged${qs(q)}`),
  postDatedTotals: (q: PostDatedQuery & { offset?: number }) =>
    get<PostDatedTotals>(`/cheques/post-dated/totals${qs(q)}`),
  /** The controller also takes `asOf`; the brief only names `propertyId`, so it is optional and second. */
  summary: (propertyId?: string, asOf?: string) => get<ChequeSummary>(`/cheques/summary${qs({ propertyId, asOf })}`),
  aging: (propertyId?: string, asOf?: string) => get<AgingReport>(`/cheques/aging${qs({ propertyId, asOf })}`),
  statsByLeases: (leaseIds: string[]) => send<LeaseChequeStats[]>("POST", "/cheques/stats-by-leases", leaseIds),
  get: (id: string) => get<Cheque>(`/cheques/${id}`),
  deposit: (id: string, body?: ChequeActionInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/deposit`, body)),
  depositBatch: (body: DepositBatchInput) => announcingChange(send<Cheque[]>("POST", "/cheques/deposit-batch", body)),
  clear: (id: string, body?: ChequeActionInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/clear`, body)),
  /** All or nothing: one row that is not DEPOSITED 400s the call, naming it. */
  clearBatch: (body: ClearBatchInput) => announcingChange(send<Cheque[]>("POST", "/cheques/clear-batch", body)),
  /** Plan A4: a deposited, uncleared cheque back from the bank to REGISTERED; `notes` is the optional reason. No journal. */
  withdraw: (id: string, body?: ChequeActionInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/withdraw`, body)),
  withdrawBatch: (body: WithdrawBatchInput) => announcingChange(send<Cheque[]>("POST", "/cheques/withdraw-batch", body)),
  receive: (id: string, body?: ChequeActionInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/receive`, body)),
  /** Where receiving/clearing this row posts when no account is named, and what else it may post to. */
  settlementTarget: (id: string) => get<SettlementTarget>(`/cheques/${id}/settlement-target`),
  /** `body.failureReason` is required — the backend 400s a bounce without one. */
  bounce: (id: string, body: ChequeActionInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/bounce`, body)),
  replace: (id: string, body: ReplaceChequeInput) => announcingChange(send<Cheque[]>("POST", `/cheques/${id}/replace`, body)),
  /**
   * `moveVatTo` names another pending instalment of the same lease to carry this
   * row's undeclared VAT; the server refuses to cancel a row with PLANNED VAT
   * without it (spec 2026-09-24 §1).
   */
  cancel: (id: string, body?: ChequeActionInput, moveVatTo?: string | null) =>
    announcingChange(send<Cheque>("PUT", `/cheques/${id}/cancel${qs({ moveVatTo })}`, body)),
  updateDetails: (id: string, body: ChequeRowInput) => announcingChange(send<Cheque>("PUT", `/cheques/${id}/details`, body)),
  /**
   * Put an ONLINE_PENDING row back on the register (→ REGISTERED) when the
   * gateway session was abandoned and never called back. Staff-only
   * (`canManageCheques`); the renter's own abandonment is handled by
   * `onlinePayApi.cancel`.
   */
  releaseOnline: (id: string, body?: ChequeActionInput) => announcingChange(send<Cheque>("POST", `/cheques/${id}/release-online`, body)),
  cashReceipt: (leaseId: string, body: ChequeRowInput) => announcingChange(send<Cheque>("POST", `/cheques/lease/${leaseId}/cash-receipt`, body)),
  /** Not a fetch — the endpoint streams a PDF; callers open/download this path directly. */
  receiptUrl: (id: string) => `${BASE}/cheques/${id}/receipt`,
  /**
   * One PDF of several cleared rows' receipts (same lease, a page each, in the order
   * the money landed). Not a fetch helper: the caller saves the streamed response.
   */
  combinedReceipt: (chequeIds: string[]) => fetch(`${BASE}/cheques/receipts/combined`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ chequeIds }),
  }),
  /**
   * Plan A6: one receipt, as a table, for every instrument handed over when the contract
   * was posted (a renewal's id gives the renewal's set). Staff only. Not a fetch helper:
   * the caller saves the streamed PDF.
   */
  contractReceipt: (leaseId: string) => fetch(`${BASE}/cheques/lease/${leaseId}/contract-receipt`),
  /** The attached scan, streamed by the app (cheque images sit in a private container; the stored blob URL answers 403). */
  scanUrl: (id: string) => `${BASE}/cheques/${id}/image`,
};

/** A credit note to a tenant on a contract (`POST /finance/credit-notes/lease/{id}`). `vatable` omitted = the contract's VAT setting. */
export type TenantCreditNoteInput = {
  entryDate?: string | null;
  accountId: string;
  amount: number;
  vatable?: boolean | null;
  narration: string;
};
export type TenantCreditNote = {
  journalId: string;
  entryNumber: string;
  entryDate: string;
  leaseId: string;
  accountId: string;
  amount: number;
  vat: number;
  total: number;
  narration: string;
  taxCreditNoteId: string | null;
  taxCreditNoteNumber: string | null;
};

export const creditNoteApi = {
  /** Posts the CRN journal (Dr income [+ Output VAT] / Cr the receivable) and its tax credit note. Finance only. */
  post: (leaseId: string, body: TenantCreditNoteInput) =>
    announcingChange(send<TenantCreditNote>("POST", `/finance/credit-notes/lease/${leaseId}`, body)),
};

export const penaltyApi = {
  list: (q: PenaltyListQuery) => get<Page<PenaltyAssessment>>(`/penalties${qs(q)}`),
  propose: (body: ProposePenaltyInput) => announcingChange(send<PenaltyAssessment>("POST", "/penalties", body)),
  /** A contract-level debit note: posted (DRN) and given a collection row in one step. Finance only. */
  journalVoucher: (leaseId: string, body: LeaseJournalVoucherInput) =>
    announcingChange(send<PenaltyAssessment>("POST", `/penalties/lease/${leaseId}/journal-voucher`, body)),
  /**
   * Break-it R2 money2 F5: `expectedAmount` is the amount the queue showed; a proposal
   * reduced since is refused with 409 `penalty.changed` rather than charged.
   */
  approve: (id: string, date?: string, expectedAmount?: number) =>
    announcingChange(send<PenaltyAssessment>("POST", `/penalties/${id}/approve`, { date, expectedAmount })),
  waive: (id: string, note?: string) => announcingChange(send<PenaltyAssessment>("POST", `/penalties/${id}/waive`, { note })),
  /** F14-28: PROPOSED only; 0 < amount < the current amount; note required. Status stays PROPOSED. */
  reduce: (id: string, amount: number, note: string) => announcingChange(send<PenaltyAssessment>("POST", `/penalties/${id}/reduce`, { amount, note })),
  reverse: (id: string, body: { date?: string; note?: string }) => announcingChange(send<PenaltyAssessment>("POST", `/penalties/${id}/reverse`, body)),
  mine: () => get<PenaltyAssessment[]>("/penalties/mine"),
};

export const onlinePayApi = {
  myPayments: () => get<RenterCheque[]>("/online-payments/my-payments"),
  createOrder: (chequeId: string) => send<CreateOrderResponse>("POST", "/online-payments/create-order", { chequeId }),
  verify: (body: VerifyPaymentInput) => send<VerifyPaymentResult>("POST", "/online-payments/verify", body),
  cancel: (chequeId: string) => send<void>("POST", `/online-payments/cancel/${chequeId}`),
  /** See {@link UnappliedOnlinePayment} — contract-only until the backend endpoint lands. */
  unapplied: (q: { page?: number; size?: number } = {}) =>
    get<Page<UnappliedOnlinePayment>>(`/online-payments/unapplied${qs({ page: q.page ?? 0, size: q.size ?? 25 })}`),
  unappliedCount: () => get<UnappliedOnlinePaymentCount>("/online-payments/unapplied/count"),
};
