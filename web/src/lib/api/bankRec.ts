import { throwIfNotOk } from "@/lib/api/facilities";
import { apiGet, apiSend, qs } from "@/lib/api/ledger";

/**
 * Bank statement import and matching (finance-ops spec §3). Types read off
 * `api/dto/bank/BankRecDTOs.java`, routes from `api/BankReconciliationController.java`.
 * Amounts are signed: + credit (money in), − debit. Dates are `yyyy-MM-dd`.
 */

const BASE = "/api/proxy/v1";
const ROOT = "/finance/bank-reconciliation";

export type Leaf = { id: string; code: string; name: string; propertyId: string | null };

export type BankAccountRow = {
    id: string;
    bankName: string;
    accountNumber: string;
    iban: string | null;
    currency: string | null;
    bankTrn: string | null;
    active: boolean;
    leaves: Leaf[];
    needsLeaf: boolean;
    lastImportAt: string | null;
    lastImportFile: string | null;
    lastLineDate: string | null;
    unmatchedLines: number;
    hasProfile: boolean;
    /** The lock (spec §4): postings on the leaves up to this day are refused. */
    reconciledThrough: string | null;
    recStartDate: string | null;
    draftReconciliationId: string | null;
    latestFinalizedReconciliationId: string | null;
};

export const STATEMENT_FIELDS = ["txnDate", "valueDate", "description", "reference", "debit", "credit", "amount",
    "amountSign", "balance", "chequeNo", "draweeAccount"] as const;
export type StatementField = (typeof STATEMENT_FIELDS)[number];
export type AmountMode = "SPLIT" | "SIGNED" | "DRCR_FLAG";

export type Profile = {
    fileKind: "CSV" | "XLSX";
    sheetName?: string | null;
    headerRow: number;
    firstDataRow: number;
    csvDelimiter?: string | null;
    dateFormats?: string[] | null;
    columns: Partial<Record<StatementField, string>>;
    amountMode: AmountMode;
    chequeNoPattern?: string | null;
    matchWindowDays?: number | null;
    /** "." or ","; the other one groups thousands. */
    decimalSeparator?: "." | "," | null;
    /** Changeset 208: finds the drawee account number in the narration (its first group); null reads none. */
    draweeAccountPattern?: string | null;
};

export type PreviewRow = {
    fileRow: number;
    txnDate: string;
    valueDate: string | null;
    description: string;
    reference: string | null;
    chequeNo: string | null;
    amount: number;
    balance: number | null;
    duplicate: boolean;
    draweeAccountNo?: string | null;
};

export type ImportStatus = "PROFILE_REQUIRED" | "INVALID" | "PREVIEW" | "IMPORTED" | "ALREADY_IMPORTED";

export type ImportResult = {
    status: ImportStatus;
    reason: string | null;
    grid: string[][];
    sheetNames: string[];
    sheetName: string | null;
    fileKind: "CSV" | "XLSX";
    missingColumns: string[];
    errors: string[];
    warnings: string[];
    linesRead: number;
    linesNew: number;
    linesDuplicate: number;
    firstDate: string | null;
    lastDate: string | null;
    openingBalance: number | null;
    closingBalance: number | null;
    order: "FILE" | "REVERSED" | "DATE" | null;
    rows: PreviewRow[];
    importId: string | null;
    /** F14-04: the CSV's delimiter as the server detected it; null for .xlsx. */
    csvDelimiter?: string | null;
    /** F14-09: `reason` as a translatable key and its values. */
    reasonCode?: string | null;
    reasonArgs?: Record<string, string> | null;
};

export type ImportRow = {
    id: string;
    fileName: string;
    linesRead: number;
    linesNew: number;
    linesDuplicate: number;
    firstDate: string | null;
    lastDate: string | null;
    openingBalance: number | null;
    closingBalance: number | null;
    warnings: string[];
    importedAt: string;
    deletable: boolean;
};

export type MatchStatus = "SUGGESTED" | "CONFIRMED" | "UNDONE";

export type StatementLine = {
    id: string;
    seq: number;
    txnDate: string;
    valueDate: string | null;
    description: string;
    reference: string | null;
    chequeNo: string | null;
    amount: number;
    runningBalance: number | null;
    matchId: string | null;
    matchStatus: MatchStatus | null;
    /** Changeset 208: the drawee account the bank printed on the line. */
    draweeAccountNo?: string | null;
};

export type BookItem = {
    journalLineId: string;
    entryId: string;
    entryNumber: string;
    docType: string;
    entryDate: string;
    narration: string | null;
    accountId: string;
    accountName: string;
    counterAccount: string | null;
    amount: number;
    chequeNo: string | null;
    matchId: string | null;
    matchStatus: MatchStatus | null;
    reversalOfId: string | null;
    reversedById: string | null;
    /** For a cheque's entry, the account the cheque is drawn on. */
    draweeAccountNo?: string | null;
};

export type Match = {
    id: string;
    method: "AUTO_CHEQUE" | "AUTO_REFERENCE" | "AUTO_AMOUNT_DATE" | "AUTO_GROUP" | "MANUAL" | "CREATED" | "CONTRA";
    status: MatchStatus;
    confidence: "HIGH" | "MEDIUM" | null;
    statementLineIds: string[];
    journalLineIds: string[];
    statementTotal: number;
    bookTotal: number;
    createdAt: string;
    confirmedAt: string | null;
    /** A CREATED match's documents. */
    createdDocTypes: string[];
    /** The date "undo and reverse" defaults to; null when this match's entries are not reversed from here. */
    reverseOnDefault: string | null;
    /** Opening items (spec §4) on the book side of this match. */
    openingItemIds?: string[];
};

export type Workspace = {
    bankAccountId: string;
    leaves: Leaf[];
    needsLeaf: boolean;
    statementLines: StatementLine[];
    bookItems: BookItem[];
    matches: Match[];
    /** The first reconciliation's outstanding items, matchable like book items. */
    openingItems?: OpeningItem[];
    reconciledThrough?: string | null;
    /** Changeset 208: deposited cheques the credit lines look like the clearing of (live, never stored). */
    clearSuggestions?: ClearSuggestion[];
};

export type ClearSuggestionMethod = "CHEQUE_DRAWEE" | "CHEQUE" | "CHEQUE_NO_DRAWEE" | "CHEQUE_ROUTING" | "CHEQUE_BANK"
    | "CHEQUE_WINDOW" | "DRAWEE" | "AMOUNT" | "GROUP";

export type ClearSuggestion = {
    statementLineId: string;
    chequeIds: string[];
    chequeLabels: string[];
    amount: number;
    method: ClearSuggestionMethod;
    confidence: "HIGH" | "MEDIUM";
};

/** Statement first (client meeting 14 Dec 2026): one DEPOSITED cheque on the review screen's books side. */
export type ClearReviewCheque = {
    id: string;
    chequeNo: string | null;
    amount: number;
    chequeDate: string | null;
    depositedAt: string;
    /** The last day of the cheque's clearing window. */
    windowEnds: string;
    payer: string | null;
    unit: string | null;
    property: string | null;
    bank: string | null;
    routingNumber: string | null;
    draweeAccountNo: string | null;
    /** Against the line's drawee account; null when either side has none. */
    drawee: "SAME" | "DIFFERENT" | null;
    routingInText: boolean;
    bankInText: boolean;
    inWindow: boolean;
};

export type ClearReviewConfidence = "HIGH" | "MEDIUM" | "AMBIGUOUS";

/** One credit line and what it is proposed to clear; `proposedChequeIds` is empty when AMBIGUOUS (the user chooses). */
export type ClearReviewRow = {
    line: StatementLine;
    method: ClearSuggestionMethod;
    confidence: ClearReviewConfidence;
    reasons: string[];
    candidates: ClearReviewCheque[];
    proposedChequeIds: string[];
};

export type ClearReview = {
    bankAccountId: string;
    profileSaved: boolean;
    /** False: the saved mapping has no cheque-number column; numbers come from the narration only. */
    chequeNoColumnMapped: boolean;
    windowDays: number;
    rows: ClearReviewRow[];
    rejected: StatementLine[];
};

/** "Bank GL balance vs statement balance" as of a day (BankRecDTOs.GlSummary). */
export type GlSummary = {
    bankAccountId: string;
    asOf: string;
    from: string;
    statementBalance: number | null;
    glBalance: number;
    difference: number | null;
    unmatchedLines: RecItem[];
    unmatchedLinesTotal: number;
    unmatchedBookItems: RecItem[];
    unmatchedBookTotal: number;
    unexplained: number | null;
};

// ---------------------------------------------------------------- §4 reconciliation

/** Signed book-side: + a deposit in transit, − an unpresented payment. */
export type OpeningItem = {
    id: string;
    bankAccountId: string;
    itemDate: string;
    description: string;
    reference: string | null;
    chequeNo: string | null;
    amount: number;
    matchId: string | null;
    matchStatus: MatchStatus | null;
};

export type OpeningItemInput = { itemDate: string; description: string; reference?: string | null; chequeNo?: string | null; amount: number };

export type RecStatus = "DRAFT" | "FINALIZED" | "REOPENED";

export type ReconciliationRow = {
    id: string;
    periodFrom: string;
    periodTo: string;
    status: RecStatus;
    statementClosing: number | null;
    bookBalance: number | null;
    difference: number | null;
    createdAt: string;
    finalizedAt: string | null;
    finalizedByName: string | null;
    reopenedAt: string | null;
    reopenedByName: string | null;
    reopenReason: string | null;
};

export type RecItem = {
    kind: "JOURNAL" | "OPENING" | "STATEMENT";
    id: string;
    date: string | null;
    document: string | null;
    narration: string | null;
    chequeNo: string | null;
    amount: number;
    /** A cheque cleared by hand that no statement line shows yet. */
    withoutEvidence: boolean;
};

export type RecCheckCode = "CONTINUITY" | "LINE_ORDER" | "UNRECORDED" | "DIFFERENCE" | "SUGGESTED" | "NOT_FUTURE" | "OPENING_ITEMS" | "CHAIN" | "CLOSING";
export type RecCheck = { code: RecCheckCode; ok: boolean; message: string };

/** BankRecDTOs.Reconciliation: live while DRAFT, the finalize snapshot afterwards. */
export type Reconciliation = {
    id: string;
    bankAccountId: string;
    bankLabel: string;
    bankName: string;
    ibanMasked: string;
    leaves: Leaf[];
    periodFrom: string;
    periodTo: string;
    status: RecStatus;
    first: boolean;
    statementOpening: number | null;
    statementClosing: number | null;
    closingTyped: boolean;
    statementMovement: number;
    bookBalance: number;
    bookBalanceAtStart: number | null;
    openingItemsTotal: number;
    depositsInTransit: number;
    unpresentedPayments: number;
    bookedAfterPeriod: number;
    unrecordedCredits: number;
    unrecordedDebits: number;
    adjustedBank: number | null;
    adjustedBook: number;
    difference: number | null;
    depositsInTransitItems: RecItem[];
    unpresentedItems: RecItem[];
    bookedAfterItems: RecItem[];
    unrecordedItems: RecItem[];
    withoutEvidenceCount: number;
    matchedByMethod: Record<string, number>;
    checks: RecCheck[];
    canFinalize: boolean;
    preparedAt: string | null;
    preparedByName: string | null;
    finalizedAt: string | null;
    finalizedByName: string | null;
    reopenedAt: string | null;
    reopenedByName: string | null;
    reopenReason: string | null;
    /** Review P2-3: days whose lines a file may have merged; absent on snapshots made before it. */
    unprovenDays?: UnprovenDay[];
    /** Final review P3-21: the overall verdict on the typed day totals; null/absent when no day is unproven. */
    dayTotalsVerdict?: "AGREE" | "DISAGREE" | "PENDING" | null;
    /** Sim r22 S22-04: a statement a check names starts inside the reconciliation finalized through this date. */
    remedyReopenThrough?: string | null;
    /** #441 r6: the deletes the LINE_ORDER check offers, each on the word of the statement it names. */
    deleteOffers?: DeleteOffer[];
};

export type DeleteOffer = {
    day: string;
    proofImportId: string;
    proofFileName: string | null;
    imports: { id: string; fileName: string | null }[];
    /**
     * Sim r26 S26-02/03: the copy step — it removes only the lines {@code proofFileName} shows as copies,
     * from every import holding them; the import named and its other lines stay. Otherwise each import
     * named is deleted (the delete-the-others step).
     */
    copies?: boolean;
};

/** A day to prove with its paper-statement totals. The lines' own totals are never sent, so they cannot be copied. */
export type UnprovenDay = {
    date: string;
    typedDebits: number | null;
    typedCredits: number | null;
    /** Whether this day's totals were entered; the verdict comes only overall, in LINE_ORDER (review P3-20). */
    status: "NEEDED" | "ENTERED";
};

export type DayTotalInput = { date: string; debits: number | null; credits: number | null };

export type ReconciliationInput = {
    periodFrom?: string | null;
    periodTo: string;
    statementOpening?: number | null;
    statementClosing?: number | null;
};

/** The failing finalize preconditions, in the server's order: what the Finalize button's tooltip lists. */
export function failingChecks(r: Pick<Reconciliation, "checks">): RecCheck[] {
    return r.checks.filter(c => !c.ok);
}

export type Candidate = {
    id: string;
    kind: string;
    label: string;
    amount: number;
    date: string | null;
    chequeNo: string | null;
    propertyId: string | null;
    status: string;
    preselected: boolean;
    /** Changeset 208: the account the cheque is drawn on, and how it compares with the line's. */
    draweeAccountNo?: string | null;
    drawee?: "SAME" | "DIFFERENT" | null;
};

/** A document that would fit the line but is refused, and why (F14-06). */
export type Refused = {
    id: string;
    kind: "present" | "receive";
    label: string;
    amount: number;
    date: string | null;
    code: string | null;
    args: Record<string, string> | null;
    reason: string;
};

export type LineCandidates = {
    statementLineId: string;
    clear: Candidate[];
    receive: Candidate[];
    present: Candidate[];
    suspenseBalance: number;
    bankTrnSet: boolean;
    leaves: Leaf[];
    refused?: Refused[];
    /** Sim r23 S23-03: the line's date is in the locked books; a posting from it is booked on this day. */
    firstOpenDay?: string | null;
};

export type ActionResult = { matchId: string | null; journalEntryIds: string[]; entryNumbers: string[] };
export type PostKind = "CHARGE" | "INTEREST" | "SUSPENSE" | "OTHER";

export type ChequeEvidence = {
    chequeId: string;
    state: "CONFIRMED" | "NOT_ON_STATEMENT" | "CASH" | "SUSPENSE";
    statementDate: string | null;
};

export const bankRecApi = {
    accounts: () => apiGet<BankAccountRow[]>(`${ROOT}/bank-accounts`),
    setLeaves: (id: string, accountIds: string[]) => apiSend<Leaf[]>("PUT", `${ROOT}/bank-accounts/${id}/ledgers`, { accountIds }),
    setBankTrn: (id: string, bankTrn: string | null) =>
        apiSend<{ id: string; bankTrn: string | null }>("PUT", `${ROOT}/bank-accounts/${id}/bank-trn`, { bankTrn }),
    profile: async (id: string): Promise<Profile | null> => {
        const res = await fetch(`${BASE}${ROOT}/bank-accounts/${id}/profile`);
        await throwIfNotOk(res);
        return res.status === 204 ? null : res.json();
    },
    saveProfile: (id: string, p: Profile) => apiSend<Profile>("PUT", `${ROOT}/bank-accounts/${id}/profile`, p),
    /** `profile`: the wizard's unsaved mapping. `dryRun`: parse and check only. No Content-Type: the browser writes the boundary. */
    importFile: async (id: string, file: File, opts: { profile?: Profile | null; dryRun?: boolean } = {}) => {
        const fd = new FormData();
        fd.append("file", file);
        if (opts.profile) fd.append("profile", JSON.stringify(opts.profile));
        fd.append("dryRun", String(!!opts.dryRun));
        const res = await fetch(`${BASE}${ROOT}/bank-accounts/${id}/imports`, { method: "POST", body: fd });
        await throwIfNotOk(res);
        return res.json() as Promise<ImportResult>;
    },
    imports: (id: string) => apiGet<ImportRow[]>(`${ROOT}/bank-accounts/${id}/imports`),
    /**
     * #441 r6: {@code proofImportId} only from the reconciliation check's own delete step (DeleteOffer):
     * the server re-runs the check and refuses a proof it does not name.
     */
    deleteImport: (importId: string, proofImportId?: string) => apiSend<void>("DELETE",
        `${ROOT}/imports/${importId}${proofImportId ? `?proofImportId=${encodeURIComponent(proofImportId)}` : ""}`),
    workspace: (id: string, q: { from?: string; to?: string; state?: "UNMATCHED" | "SUGGESTED" | "ALL" }) =>
        apiGet<Workspace>(`${ROOT}/bank-accounts/${id}/workspace${qs(q)}`),
    /** F14-48: `lang` (the current locale) so the export's column headers and text come back in it, same as the PDF. */
    linesCsvUrl: (id: string, q: { from?: string; to?: string; lang?: string }) => `${BASE}${ROOT}/bank-accounts/${id}/lines.csv${qs(q)}`,
    autoMatch: (id: string, q: { from?: string; to?: string }) =>
        apiSend<{ proposed: number; byMethod: Record<string, number>; clearSuggested?: number }>("POST", `${ROOT}/bank-accounts/${id}/auto-match${qs(q)}`),
    /** Changeset 208: post the window's suggested clearings of one confidence, all or none. */
    clearSuggested: (id: string, q: { from?: string; to?: string; confidence?: "HIGH" }) =>
        apiSend<{ posted: number; entryNumbers: string[] }>("POST", `${ROOT}/bank-accounts/${id}/clear-suggested${qs({ confidence: "HIGH", ...q })}`),
    /** Statement first: the review screen, and its approve / reject / restore. Approve is all or none. */
    clearReview: (id: string, q: { from?: string; to?: string } = {}) =>
        apiGet<ClearReview>(`${ROOT}/bank-accounts/${id}/clear-review${qs(q)}`),
    approveClearings: (id: string, items: { statementLineId: string; chequeIds: string[] }[]) =>
        apiSend<{ posted: number; entryNumbers: string[] }>("POST", `${ROOT}/bank-accounts/${id}/clear-review/approve`, { items }),
    rejectClearings: (id: string, statementLineIds: string[]) =>
        apiSend<{ rejected: number }>("POST", `${ROOT}/bank-accounts/${id}/clear-review/reject`, { statementLineIds }),
    restoreClearings: (id: string, statementLineIds: string[]) =>
        apiSend<{ restored: number }>("POST", `${ROOT}/bank-accounts/${id}/clear-review/restore`, { statementLineIds }),
    glSummary: (id: string, q: { asOf?: string } = {}) => apiGet<GlSummary>(`${ROOT}/bank-accounts/${id}/gl-summary${qs(q)}`),
    match: (body: { statementLineIds: string[]; journalLineIds: string[]; openingItemIds?: string[] }) =>
        apiSend<Match>("POST", `${ROOT}/matches`, body),
    confirm: (matchId: string) => apiSend<Match>("POST", `${ROOT}/matches/${matchId}/confirm`),
    confirmAll: (bankAccountId: string, q: { from?: string; to?: string }) =>
        apiSend<{ confirmed: number }>("POST", `${ROOT}/matches/confirm${qs({ bankAccountId, confidence: "HIGH", ...q })}`),
    undo: (matchId: string, opts: { reverseCreated?: boolean; reverseOn?: string; reason?: string } = {}) =>
        apiSend<Match>("DELETE", `${ROOT}/matches/${matchId}${qs(opts)}`),
    candidates: (lineId: string) => apiGet<LineCandidates>(`${ROOT}/lines/${lineId}/candidates`),
    clearCheques: (statementLineIds: string[], chequeIds: string[]) =>
        apiSend<ActionResult>("POST", `${ROOT}/lines/actions/clear-cheques`, { statementLineIds, chequeIds }),
    receive: (body: { statementLineId: string; chequeId: string; fromSuspense?: boolean; bankLeafId?: string | null }) =>
        apiSend<ActionResult>("POST", `${ROOT}/lines/actions/receive`, body),
    present: (body: { statementLineId: string; issuedChequeId: string }) =>
        apiSend<ActionResult>("POST", `${ROOT}/lines/actions/present`, body),
    post: (body: { statementLineIds: string[]; kind: PostKind; vatIncluded?: boolean; accountId?: string | null;
                   propertyId?: string | null; bankLeafId?: string | null; shared?: boolean; narration?: string | null;
                   net?: number | null; vat?: number | null; bookOnFirstOpenDay?: boolean }) =>
        apiSend<ActionResult>("POST", `${ROOT}/lines/actions/post`, body),
    reconciliations: (id: string) => apiGet<ReconciliationRow[]>(`${ROOT}/bank-accounts/${id}/reconciliations`),
    createReconciliation: (id: string, body: ReconciliationInput) =>
        apiSend<Reconciliation>("POST", `${ROOT}/bank-accounts/${id}/reconciliations`, body),
    reconciliation: (recId: string) => apiGet<Reconciliation>(`${ROOT}/reconciliations/${recId}`),
    updateReconciliation: (recId: string, body: ReconciliationInput) =>
        apiSend<Reconciliation>("PUT", `${ROOT}/reconciliations/${recId}`, body),
    discardReconciliation: (recId: string) => apiSend<void>("DELETE", `${ROOT}/reconciliations/${recId}`),
    setDayTotals: (recId: string, days: DayTotalInput[]) =>
        apiSend<Reconciliation>("PUT", `${ROOT}/reconciliations/${recId}/day-totals`, { days }),
    finalizeReconciliation: (recId: string) => apiSend<Reconciliation>("POST", `${ROOT}/reconciliations/${recId}/finalize`),
    reopenReconciliation: (recId: string, reason: string) =>
        apiSend<Reconciliation>("POST", `${ROOT}/reconciliations/${recId}/reopen`, { reason }),
    reconciliationPdfUrl: (recId: string, lang: "en" | "ar") => `${BASE}${ROOT}/reconciliations/${recId}.pdf${qs({ lang })}`,
    /** Break-it R3 data3 F2: `lang` (the screen's locale) so the statement's labels come back in it, like the PDF. */
    reconciliationCsvUrl: (recId: string, lang: string) => `${BASE}${ROOT}/reconciliations/${recId}.csv${qs({ lang })}`,
    openingItems: (id: string) => apiGet<OpeningItem[]>(`${ROOT}/bank-accounts/${id}/opening-items`),
    addOpeningItem: (id: string, body: OpeningItemInput) => apiSend<OpeningItem>("POST", `${ROOT}/bank-accounts/${id}/opening-items`, body),
    deleteOpeningItem: (id: string, itemId: string) => apiSend<void>("DELETE", `${ROOT}/bank-accounts/${id}/opening-items/${itemId}`),
    chequeEvidence: (ids: string[]) =>
        ids.length === 0 ? Promise.resolve([] as ChequeEvidence[]) : apiGet<ChequeEvidence[]>(`/cheques/bank-evidence${qs({ ids })}`),
};

/**
 * The charge split the server would post (BankStatementPostingService.chargeSplit):
 * one line whole, or VAT = 5/105 of it with vatIncluded; several lines only with
 * the net and VAT stated. `error` says why the server would refuse.
 */
export function chargeSplit(debits: number[], vatIncluded: boolean, bankTrnSet: boolean,
                            stated?: { net: number; vat: number } | null): { net: number; vat: number; gross: number; error: string | null } {
    const cents = (n: number) => Math.round(Math.abs(n) * 100);
    const gross = debits.reduce((s, d) => s + cents(d), 0);
    if (stated) {
        const net = Math.round(stated.net * 100);
        const vat = Math.round(stated.vat * 100);
        let error: string | null = null;
        if (net + vat !== gross) error = "sum";
        else if (vat > 0 && !bankTrnSet) error = "trn";
        else if (vat > Math.round(net * 0.05) + 1) error = "rate";
        return { net: net / 100, vat: vat / 100, gross: gross / 100, error };
    }
    if (debits.length > 1) return { net: gross / 100, vat: 0, gross: gross / 100, error: "split" };
    if (!bankTrnSet || !vatIncluded) return { net: gross / 100, vat: 0, gross: gross / 100, error: null };
    const vat = Math.round((gross * 5) / 105);
    return { net: (gross - vat) / 100, vat: vat / 100, gross: gross / 100, error: null };
}

/** dd/MM/yyyy for a `yyyy-MM-dd`. */
export function dmy(iso: string | null | undefined): string {
    if (!iso) return "";
    const [y, m, d] = iso.slice(0, 10).split("-");
    return `${d}/${m}/${y}`;
}

/** Σ in cents, so the footer's 0.00 is exact. */
export function sumCents(values: number[]): number {
    return values.reduce((s, v) => s + Math.round(v * 100), 0);
}
