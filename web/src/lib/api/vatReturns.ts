import { apiGet, apiSend, qs } from "@/lib/api/ledger";
import { PROXY } from "@/lib/api/propertyReports";

/** #55: the quarterly VAT return (VatReturnController). Box codes follow the FTA VAT 201 form. */
export type VatBox = { code: string; key: string; amount: number | null; vat: number | null; documents: number; total: boolean };
export type VatReturn = {
  id: string | null;
  periodStart: string;
  periodEnd: string;
  /** RANGE: a free date range, not a filing period (computed live, never filed). */
  status: "OPEN" | "FILED" | "REOPENED" | "RANGE";
  filedAt: string | null;
  filedByName: string | null;
  filingReference: string | null;
  boxes: VatBox[];
  netVat: number;
  outputCheck: { documents: number; ledger: number; difference: number; ok: boolean } | null;
  commercialWithoutVat: number;
  /** PR #361 R1: Input VAT moved by an OB / import / JV (not in box 9), and box 9's VAT on exempt-property costs. */
  inputVatOther?: number;
  inputVatOnExempt?: number;
  canFile: boolean;
  cannotFileReason: string | null;
  /** PR #369 R1 P2-1: the output check fails, so filing needs a reason and the difference acknowledged. */
  reasonRequired?: boolean;
  /** As filed: the difference recorded at filing (0 = tied; null = filed before it was recorded) and the reason given. */
  outputDifference?: number | null;
  outputOverrideReason?: string | null;
};
/** The shortest reason the server accepts for filing with an output difference. */
export const MIN_OVERRIDE_REASON = 10;
export type VatDocument = {
  kind: string; id: string; number: string; date: string; party: string | null; partyAr: string | null;
  amount: number | null; vat: number | null; journalId: string | null; entryNumber: string | null; leaseId: string | null;
};
export type VatFiling = {
  id: string; periodStart: string; periodEnd: string; status: string; netVat: number | null; filingReference: string | null;
  filedAt: string; filedByName: string | null; reopenedAt: string | null; reopenReason: string | null;
  outputDifference?: number | null; outputOverrideReason?: string | null;
};

/** A free date range, both ends included (ISO dates). */
export type VatRange = { from: string; to: string };
/** A quarter by its first day, or a free range: the query the VAT return endpoints take. */
const period = (p: string | VatRange) => (typeof p === "string" ? { periodStart: p } : { from: p.from, to: p.to });

export const vatReturnsApi = {
  get: (periodStart: string, signal?: AbortSignal) => apiGet<VatReturn>(`/finance/vat-returns${qs({ periodStart })}`, signal),
  /** Any range: a range that is exactly a quarter answers as that quarter's return; any other is status RANGE. */
  getRange: (range: VatRange, signal?: AbortSignal) => apiGet<VatReturn>(`/finance/vat-returns${qs(period(range))}`, signal),
  filings: (signal?: AbortSignal) => apiGet<VatFiling[]>("/finance/vat-returns/filings", signal),
  documents: (p: string | VatRange, box: string) => apiGet<VatDocument[]>(`/finance/vat-returns/documents${qs({ ...period(p), box })}`),
  file: (periodStart: string, filingReference: string, outputDifferenceReason?: string, acknowledgedDifference?: number) =>
    apiSend<VatReturn>("POST", "/finance/vat-returns/file", { periodStart, filingReference, outputDifferenceReason, acknowledgedDifference }),
  reopen: (id: string, reason: string) => apiSend<VatReturn>("POST", `/finance/vat-returns/${id}/reopen`, { reason }),
  pdfUrl: (p: string | VatRange, lang: string) => `${PROXY}/finance/vat-returns/return.pdf${qs({ ...period(p), lang })}`,
  csvUrl: (p: string | VatRange, lang: string) => `${PROXY}/finance/vat-returns/return.csv${qs({ ...period(p), lang })}`,
};

const iso = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;

/** The last day of the quarter starting on `start` (VatReturnService.endOf). */
export function quarterEnd(start: string): string {
  const [y, m] = start.split("-").map(Number);
  return iso(new Date(y, m - 1 + 3, 0));
}

/**
 * The filing period `range` is exactly (its first day), or null for any other range:
 * VatReturnService.isPeriod — any first of a month to three months later less a day.
 */
export function quarterOf(range: VatRange): string | null {
  const [, , d] = range.from.split("-").map(Number);
  return d === 1 && quarterEnd(range.from) === range.to ? range.from : null;
}

/** The first day of the calendar quarter before the one holding `today` (the return usually being prepared). */
export function lastQuarterStart(today = new Date()): string {
  const q = Math.floor(today.getMonth() / 3);
  const d = new Date(today.getFullYear(), (q - 1) * 3, 1);
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-01`;
}
