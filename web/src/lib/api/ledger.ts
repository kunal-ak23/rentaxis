import { throwIfNotOk } from "@/lib/api/facilities";

const BASE = "/api/proxy/v1";

/**
 * Query string from a params object, dropping undefined, null and "" so an
 * untouched filter never reaches the server as an empty enum name.
 *
 * Exported (with `boolean` added to the value union) so the voucher client —
 * and anything else under `lib/api` — reuses one definition instead of
 * re-deriving this twenty-line convention per module.
 */
export function qs(params: Record<string, string | number | boolean | string[] | undefined | null>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v === undefined || v === null || v === "") continue;
    sp.set(k, Array.isArray(v) ? v.join(",") : String(v));
  }
  const s = sp.toString();
  return s ? `?${s}` : "";
}

/** GET `/api/proxy/v1{path}`, throwing an `ApiError` carrying the server's own message. `signal` cancels it. */
export async function apiGet<T>(path: string, signal?: AbortSignal): Promise<T> {
  const res = await fetch(`${BASE}${path}`, { method: "GET", signal });
  await throwIfNotOk(res);
  return res.json();
}
/** POST/PUT/DELETE with a JSON body (or none), same error handling as {@link apiGet}. */
export async function apiSend<T>(method: "POST" | "PUT" | "DELETE", path: string, body?: unknown): Promise<T> {
  const res = await fetch(`${BASE}${path}`, {
    method,
    headers: body === undefined ? undefined : { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  await throwIfNotOk(res);
  return res.status === 204 ? (undefined as T) : res.json();
}

// ---- types ----

export type AccountRole =
  | "RENT_RECEIVABLE"
  | "ADVANCE_RENT"
  | "RENTAL_INCOME"
  | "PDC_RECEIVABLE"
  | "BANK"
  | "SECURITY_DEPOSIT"
  | "ADMIN_FEE"
  | "PARKING_INCOME"
  | "AMENITY_INCOME"
  | "PARKING_DEPOSIT"
  | "COOLING_CHARGES"
  | "MAINTENANCE_CHARGES"
  | "RENT_PENALTY"
  | "CHEQUE_RETURN_PENALTY"
  | "OTHER_INCOME"
  | "FORFEITED_INCOME"
  | "DISCOUNT_ALLOWED"
  | "ROUNDING_OFF"
  | "CASH"
  | "OUTPUT_VAT"
  | "INPUT_VAT"
  | "OPENING_BALANCE_DIFFERENCE"
  | "OUTPUT_VAT_DEFERRED"
  | "PDC_PAYABLE"
  | "BANK_CHARGES"
  | "BANK_INTEREST_INCOME"
  | "BANK_SUSPENSE"
  /** F14-36: "Refunds payable – renters" — what the STL credits for a deposit refund owed. */
  | "RENTER_REFUND_PAYABLE"
  /** F14-18: periodic fees billed for the term and not yet earned (B-01-08). */
  | "UNEARNED_CHARGES"
  /** Follow-up ruling R5: utilities recovered at cost, held until recovered (B-01-09). */
  | "UTILITIES_RECOVERABLE"
  /** Spec 2026-09-24 §3: the year-end close's equity leaf (F-03). */
  | "RETAINED_EARNINGS"
  /** F15-11: inter-property clearing (A-02-06), one leaf per property. */
  | "INTERPROPERTY_CLEARING"
  /** F14-38: bad debts written off (D-02-004) and recovered (C-02-002). */
  | "BAD_DEBT"
  | "BAD_DEBT_RECOVERED"
  /**
   * S16-14: "Due to/from vendor – <property>" (A-02-07, "Due from/(to) vendors
   * on acquisitions"), one leaf per property — `PropertyAccountService.acquisitionClearingLeaf`.
   * Settles cheques a previous owner already banked before the acquisition.
   */
  | "ACQUISITION_CLEARING";

export type JournalDocType =
  | "TCO"
  | "TCR"
  | "PDR"
  | "CRT"
  | "CBR"
  | "CIL"
  | "RCP"
  | "STL"
  | "PEN"
  | "PISR"
  | "BPV"
  | "OB"
  | "JV"
  | "VTP"
  | "BPC"
  | "BNK"
  /** Spec 2026-09-24 §3: year-end close, income and expense into Retained Earnings. */
  | "YEC"
  | "TCC"
  | "BDW"
  | "BDR"
  | "PCN"
  /** Tenant credit note, the first series; new ones are CRN. */
  | "SCN"
  /** Tenant debit note and tenant credit note, each numbered on its own (20 Dec 2026). */
  | "DRN"
  | "CRN";

export type AccountType = "ASSET" | "LIABILITY" | "INCOME" | "EXPENSE" | "EQUITY";

/**
 * What wrote a journal entry. Mirrors the Java enum
 * `domain/entity/enums/JournalSourceType.java` name for name.
 *
 * Only `MANUAL` is reversible through `POST /journals/{id}/reverse`: every other
 * value means the entry belongs to a document (a voucher, a lease, a cheque, a
 * recognition period, a settlement), and that document is reversed — or amended
 * — through its own screen so the document and the ledger cannot drift apart.
 */
export type JournalSourceType =
  | "LEASE"
  | "CHEQUE"
  | "RECOGNITION"
  | "PENALTY"
  | "SETTLEMENT"
  | "VOUCHER"
  | "OPENING_BALANCE"
  | "IMPORT"
  | "MANUAL"
  | "REVERSAL"
  | "VAT_TAX_POINT"
  | "ISSUED_CHEQUE"
  | "BANK_STATEMENT";

export type AccountSubType =
  | "FIXED_ASSET"
  | "BANK"
  | "CASH"
  | "RECEIVABLE"
  | "PDC_RECEIVABLE"
  | "OTHER_ASSET"
  | "PAYABLE"
  | "ADVANCE"
  | "DEPOSIT_HELD"
  | "PDC_PAYABLE"
  | "OTHER_LIABILITY"
  | "RENTAL_INCOME"
  | "OTHER_INCOME"
  | "DIRECT_EXPENSE"
  | "INDIRECT_EXPENSE"
  | "SALARY_EXPENSE"
  | "OTHER_EXPENSE"
  | "CAPITAL"
  | "RETAINED_EARNINGS";

export type Account = {
  id: string;
  code: string;
  name: string;
  nameEn: string | null;
  nameAr: string | null;
  alias: string | null;
  accountType: AccountType;
  accountSubType: AccountSubType | null;
  parentId: string | null;
  propertyId: string | null;
  system: boolean;
  group: boolean;
  active: boolean;
  displayOrder: number;
  description: string | null;
  /** The P&L row key shared across properties (finance-ops spec §1); null when the account is its own row. */
  reportLine?: string | null;
};

export type RoleMapping = {
  role: AccountRole;
  accountId: string | null;
  accountCode: string | null;
  accountName: string | null;
  inherited: boolean;
};

export type TemplateRow = {
  role: AccountRole;
  namePattern: string;
  parentAccountId: string;
  parentCode: string;
  enabled: boolean;
};

export type LedgerRow = {
  entryId: string;
  entryNumber: string;
  entryDate: string;
  docType: string;
  particular: string;
  narration: string;
  debit: number;
  credit: number;
  balance: number;
  propertyId: string | null;
  unitId: string | null;
  leaseId: string | null;
  renterId: string | null;
  chequeId: string | null;
};

export type AccountLedger = {
  accountId: string;
  accountCode: string;
  accountName: string;
  accountNameAr?: string | null;
  accountType: string;
  openingBalance: number;
  rows: LedgerRow[];
  totalDebit: number;
  totalCredit: number;
  closingBalance: number;
  truncated: boolean;
  /** The response hit its row ceiling before this account: it has no rows here and is named in a banner. */
  notLoaded?: boolean;
};

export type TrialBalanceRow = {
  accountId: string;
  code: string;
  name: string;
  nameAr?: string | null;
  accountType: string;
  parentId: string | null;
  propertyId: string | null;
  debit: number;
  credit: number;
  balance: number;
};

export type JournalLine = {
  lineNo: number;
  accountId: string;
  accountCode: string;
  accountName: string;
  accountNameAr?: string | null;
  debit: number;
  credit: number;
  narration: string | null;
  propertyId: string | null;
  unitId: string | null;
  leaseId: string | null;
  renterId: string | null;
  chequeId: string | null;
};

export type JournalEntry = {
  id: string;
  entryNumber: string;
  docType: string;
  entryDate: string;
  narration: string | null;
  status: "POSTED" | "REVERSED";
  propertyId: string | null;
  unitId: string | null;
  leaseId: string | null;
  renterId: string | null;
  sourceType: JournalSourceType | null;
  sourceId: string | null;
  reversalOfId: string | null;
  reversedById: string | null;
  importBatchId: string | null;
  postedBy: string | null;
  postedAt: string | null;
  total: number;
  lines: JournalLine[];
};

export type Page<T> = {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
};

export type FiscalSettings = {
  fiscalYearStartMonth: number;
  booksStartDate: string | null;
  booksLockedThrough: string | null;
};

export type LedgerQuery = {
  accountIds?: string[];
  from?: string;
  to?: string;
  propertyId?: string;
  /** Several properties at once (General Ledger); merged with `propertyId` by the server. */
  propertyIds?: string[];
  /** Leave out both legs of every reversal inside the period (the closing is the same either way). */
  hideReversed?: boolean;
  /** Filter on coalesce(line property, account property) — the P&L drill-down's rule. */
  effectiveProperty?: boolean;
  unitId?: string;
  leaseId?: string;
  renterId?: string;
};

// Blank optional fields go over the wire as null rather than "": the backend
// binds accountSubType to an enum, and an empty string is not one of its names.
export type CreateAccountBody = {
  code?: string;
  name: string;
  nameEn: string;
  nameAr: string | null;
  alias: string | null;
  accountType: AccountType;
  accountSubType: AccountSubType | null;
  description: string | null;
  parentId?: string | null;
  propertyId?: string | null;
  group?: boolean;
  reportLine?: string | null;
};

export type UpdateAccountBody = {
  name: string;
  nameEn: string;
  nameAr: string | null;
  alias: string | null;
  description: string | null;
  accountSubType: AccountSubType | null;
  active?: boolean;
  displayOrder?: number;
  /** Always applied — omitting it clears the account's property tag, so callers send the current value. */
  propertyId: string | null;
  /** Omitted or null leaves the stored report line alone; "" clears it. */
  reportLine?: string | null;
};

export type ManualJournalBody = {
  entryDate: string;
  narration: string;
  propertyId?: string;
  lines: {
    accountId: string;
    debit: number;
    credit: number;
    narration?: string;
    unitId?: string;
    leaseId?: string;
    renterId?: string;
  }[];
};

/** Break-it R3 data3 F7: what POST /finance/accounts/import did (AccountImportService.Result). */
export type AccountImportResult = { created: number; skipped: number; accounts: Account[] };

export const ledgerApi = {
  accounts: {
    list: () => apiGet<Account[]>("/finance/accounts"),
    /**
     * What an account picker may offer: the whole chart for finance roles; the
     * tenant-wide accounts plus their own buildings' for a property manager, who
     * edits a draft contract's lines and cheque grid but may not read the chart.
     */
    pickable: () => apiGet<Account[]>("/finance/accounts/pickable"),
    tree: () => apiGet<Account[]>("/finance/accounts/tree"),
    children: (id: string) => apiGet<Account[]>(`/finance/accounts/${id}/children`),
    create: (body: CreateAccountBody) => apiSend<Account>("POST", "/finance/accounts", body),
    /** Seeds the default chart plus the property-account template and role defaults. */
    seed: () => apiSend<Account[]>("POST", "/finance/accounts/seed"),
    update: (id: string, body: UpdateAccountBody) => apiSend<Account>("PUT", `/finance/accounts/${id}`, body),
    remove: (id: string) => apiSend<void>("DELETE", `/finance/accounts/${id}`),
    import: async (file: File) => {
      const fd = new FormData();
      fd.append("file", file);
      const res = await fetch(`${BASE}/finance/accounts/import`, { method: "POST", body: fd });
      await throwIfNotOk(res);
      return res.json() as Promise<AccountImportResult>;
    },
  },
  propertyAccounts: {
    get: (propertyId: string) => apiGet<RoleMapping[]>(`/properties/${propertyId}/accounts`),
    generate: (propertyId: string) => apiSend<RoleMapping[]>("POST", `/properties/${propertyId}/accounts/generate`),
    set: (propertyId: string, role: AccountRole, accountId: string) =>
      apiSend<RoleMapping>("PUT", `/properties/${propertyId}/accounts/${role}`, { accountId }),
    clear: (propertyId: string, role: AccountRole) => apiSend<void>("DELETE", `/properties/${propertyId}/accounts/${role}`),
  },
  template: {
    get: () => apiGet<TemplateRow[]>("/finance/account-template"),
    save: (rows: TemplateRow[]) => apiSend<TemplateRow[]>("PUT", "/finance/account-template", rows),
  },
  defaults: {
    get: () => apiGet<RoleMapping[]>("/finance/default-accounts"),
    set: (role: AccountRole, accountId: string) => apiSend<RoleMapping>("PUT", `/finance/default-accounts/${role}`, { accountId }),
  },
  roles: () => apiGet<{ role: AccountRole; propertyScoped: boolean }[]>("/finance/account-roles"),
  ledger: {
    general: (q: LedgerQuery) => apiGet<AccountLedger[]>(`/finance/ledger${qs(q)}`),
    /**
     * The General Ledger as a file for the same query — fetched by `ExportMenu`, never opened in a tab.
     * `hide` names the columns hidden on screen; the file leaves them out.
     */
    fileUrl: (format: "xlsx" | "pdf" | "csv", q: LedgerQuery, lang: string, hide?: string[]) =>
      `${BASE}/finance/ledger.${format}${qs({ ...q, hideReversed: q.hideReversed ? true : undefined, hide: hide?.length ? hide : undefined, lang })}`,
    /**
     * "Export all accounts": every account's lines in the range (and properties), streamed with no
     * row cap. Same columns as the General Ledger plus the account code and name; xlsx or csv only.
     */
    dumpUrl: (format: "xlsx" | "csv", q: { from?: string; to?: string; propertyIds?: string[] }, lang: string) =>
      `${BASE}/finance/ledger/all.${format}${qs({ from: q.from, to: q.to, propertyIds: q.propertyIds?.length ? q.propertyIds : undefined, lang })}`,
    account: (id: string, q: LedgerQuery) => apiGet<AccountLedger>(`/finance/ledger/account/${id}${qs(q)}`),
    renter: (renterId: string, q: { from?: string; to?: string }) => apiGet<AccountLedger[]>(`/finance/ledger/renter/${renterId}${qs(q)}`),
    vendor: (vendorId: string, q: { from?: string; to?: string }) => apiGet<AccountLedger>(`/finance/ledger/vendor/${vendorId}${qs(q)}`),
  },
  /** `excludeClosing`: the pre-closing TB — the year-end closing entry dated on `asOf` left out (spec §3). */
  trialBalance: (q: { asOf?: string; propertyId?: string; excludeClosing?: boolean }) =>
    apiGet<TrialBalanceRow[]>(`/finance/trial-balance${qs({ ...q, excludeClosing: q.excludeClosing ? "true" : undefined })}`),
  journals: {
    /** `importBatchId` narrows to the journals one cut-over batch wrote (JournalController.java:52). */
    list: (q: { docType?: JournalDocType | ""; from?: string; to?: string; propertyId?: string; leaseId?: string; importBatchId?: string; page: number; size: number }) =>
      apiGet<Page<JournalEntry>>(`/finance/journals${qs(q)}`),
    get: (id: string) => apiGet<JournalEntry>(`/finance/journals/${id}`),
    postManual: (body: ManualJournalBody) => apiSend<JournalEntry>("POST", "/finance/journals", body),
    reverse: (id: string, body: { date: string; reason: string }) => apiSend<JournalEntry>("POST", `/finance/journals/${id}/reverse`, body),
    docTypes: () => apiGet<JournalDocType[]>("/finance/journals/doc-types"),
    /** F15-11: journals that do not balance per property and have no clearing repair yet (admins). */
    interPropertyUnbalanced: () => apiGet<string[]>("/finance/journals/interproperty-repair"),
    /** F15-11: one clearing journal per such journal; idempotent. */
    interPropertyRepair: () =>
      apiSend<{ examined: number; repaired: { originalNumber: string; repairNumber: string; repairDate: string; amount: number }[] }>(
        "POST", "/finance/journals/interproperty-repair", {}),
  },
  fiscal: {
    get: () => apiGet<FiscalSettings>("/finance/fiscal-settings"),
    update: (body: { fiscalYearStartMonth?: number; booksStartDate?: string }) => apiSend<FiscalSettings>("PUT", "/finance/fiscal-settings", body),
    lock: (through: string) => apiSend<FiscalSettings>("POST", "/finance/fiscal-settings/lock", { through }),
  },
  /** Spec 2026-09-24 §3: fiscal year-end close. */
  fiscalYears: {
    list: () => apiGet<FiscalYear[]>("/finance/fiscal-years"),
    preview: (fy: number) => apiGet<YearClosePreview>(`/finance/fiscal-years/${fy}/close-preview`),
    close: (fy: number, overrideWarnings: boolean) =>
      apiSend<FiscalYear>("POST", `/finance/fiscal-years/${fy}/close`, { overrideWarnings }),
    /**
     * Break-it R3 money3 N6: `expectedLockedThrough` is the lock the dialog showed; the
     * server answers 409 `fiscal.changed` when it has moved since.
     */
    reopen: (fy: number, reason: string, expectedLockedThrough?: string | null) =>
        apiSend<FiscalYear>("POST", `/finance/fiscal-years/${fy}/reopen`,
            expectedLockedThrough ? { reason, expectedLockedThrough } : { reason }),
  },
};

/** FiscalYearDTO. `status` is OPEN when the year was never closed. */
export type FiscalYear = {
  fiscalYear: number;
  periodStart: string;
  periodEnd: string;
  status: "OPEN" | "CLOSED" | "REOPENED";
  netResult: number;
  journalId: string | null;
  journalNumber: string | null;
  closedAt: string | null;
  closedBy: string | null;
  reopenedAt: string | null;
  reopenedBy: string | null;
  reopenReason: string | null;
  /** PR #369 R1: a pre-books year closed by this later year's close (re-open that one). */
  coveredBy?: number | null;
  /** Follow-up ruling R2: the books lock before this year's close (audit; re-open does not restore it). */
  lockBefore?: string | null;
};

export type YearCloseIssue = { code: string; message: string; args: Record<string, string> };

/** YearClosePreviewDTO. P&L amounts are positive for income earned and expense incurred. */
export type YearClosePreview = {
  fiscalYear: number;
  periodStart: string;
  periodEnd: string;
  blockers: YearCloseIssue[];
  warnings: YearCloseIssue[];
  lines: { accountId: string; code: string; name: string; nameAr: string | null; accountType: "INCOME" | "EXPENSE";
    propertyId: string | null; propertyName: string | null; amount: number }[];
  income: number;
  expense: number;
  netResult: number;
  /** F15-01: `profit` is the year's own result; `broughtForward` an earlier open year's (absent on an older server). */
  retainedEarnings: { propertyId: string | null; propertyName: string | null; profit: number; broughtForward?: number }[];
  lockBefore: string | null;
  lockAfter: string | null;
};

const nf = new Intl.NumberFormat("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 });

export function fmtAmount(n: number): string {
  return nf.format(n);
}

export function fmtBalance(n: number): string {
  if (Math.abs(n) < 0.005) return "0.00";
  return n > 0 ? `${nf.format(n)} Dr` : `${nf.format(-n)} Cr`;
}

/**
 * An account's display name for the current locale: the Arabic name under `ar`
 * when the account has one, the English name otherwise (gap #68). Accepts the
 * shapes the ledger endpoints return: `name`/`nameAr` on accounts and trial
 * balance rows, `accountName`/`accountNameAr` on ledger and journal lines.
 */
export function accountName(
  acc: {
    name?: string | null;
    nameAr?: string | null;
    accountName?: string | null;
    accountNameAr?: string | null;
  },
  locale: string,
): string {
  const en = acc.name ?? acc.accountName ?? "";
  if (locale !== "ar") return en;
  const ar = acc.nameAr ?? acc.accountNameAr;
  return ar && ar.trim() ? ar : en;
}
