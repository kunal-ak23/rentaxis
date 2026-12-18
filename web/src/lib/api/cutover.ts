import { apiGet, apiSend } from "@/lib/api/ledger";
import { throwIfNotOk } from "@/lib/api/facilities";
import type { AccountRole } from "@/lib/api/ledger";

const BASE = "/api/proxy/v1";

/**
 * The cut-over client (spec §10.3, §11).
 *
 * Typed from the Java, not from a plan's sketch: `api/ImportBatchController.java`
 * for the routes and `api/dto/cutover/ImportBatchDTO.java` for the shape. When
 * this module was first written that controller had three handlers — list, get
 * and reverse — and the bulk post the brief described did not exist, so this had
 * three methods and the screen said why there was no Post button. Task 11 built
 * the rest: `post` and its status poll, and `discard`. Both are here now, and a
 * REVERSED batch re-posts through the same `post` route, which answers with a
 * SUCCESSOR batch (`BulkPostResult.repostOf`).
 *
 * Opening balances and the reconciliation report were added in task 15 against
 * `api/OpeningBalanceController.java` and `api/dto/cutover/*`; the contract
 * import against `api/PortfolioImportController.java`'s three `/cutover`
 * handlers. Nothing here is wired to a route that does not exist: that is the
 * 404 this project refuses to ship, and it is why each method names its handler.
 */

// ---- enums (domain/entity/enums/ImportBatchKind.java, ImportBatchStatus.java) ----

/** One value today; the enum exists for a future PDC-only or vendor-balance loader. */
export type ImportBatchKind = "CONTRACT_IMPORT";

/**
 * `DRAFT` — leases exist, nothing posted. `POSTED` — the batch's journals are in
 * the ledger and the whole run can still be undone. `REVERSED` — the journals are
 * off and every lease is back to a clean DRAFT; `markPosted` refuses to mark it
 * POSTED again, so re-posting the same contracts creates a SUCCESSOR batch to
 * hold the new journals (`repostOf` names this one). `DISCARDED` — the batch and
 * everything it created are gone, which is what makes "correct the workbook and
 * import it again" possible at all.
 */
export type ImportBatchStatus = "DRAFT" | "POSTED" | "REVERSED" | "DISCARDED";

// ---- responses ----

/**
 * `ImportBatchDTO`. `label` and `importJobId` are nullable columns; the two
 * counters are `int NOT NULL`; `postedAt` and `reversedAt` are null until the
 * batch reaches those states. Instants are ISO-8601 strings.
 */
export type ImportBatch = {
    id: string;
    kind: ImportBatchKind;
    status: ImportBatchStatus;
    label: string | null;
    importJobId: string | null;
    leasesImported: number;
    journalsPosted: number;
    postedAt: string | null;
    reversedAt: string | null;
    /** Set when the batch was thrown away; its leases and created rows no longer exist. */
    discardedAt: string | null;
    createdAt: string;
    /**
     * S16-14: set only on an ACQUISITION cut-over (a building bought after
     * go-live) — `ImportBatchController.PostBatchDTO.acquisitionDate`, settable
     * only while the batch is DRAFT (`ImportBatchService.setAcquisitionDate`).
     * Null on an ordinary go-live cut-over. There is no separate "kind" field
     * for this: the distinction is purely whether a date was given.
     */
    acquisitionDate: string | null;
    /**
     * Changeset 221: the cut-off date of a workbook formatted by AI from a
     * client's cut-off sheet. Such a batch posts only as an acquisition dated
     * on or after it; the server refuses a go-live post or an earlier date.
     * Null (or absent) on every hand-made batch.
     */
    cutoffDate?: string | null;
};

/**
 * `ImportBatchController.PostBatchDTO` — optional, and the ONLY thing that
 * distinguishes an acquisition cut-over from an ordinary go-live one. No date
 * (or no body at all) is a go-live post; a date is an acquisition, and the
 * server refuses to accept one once the batch is no longer DRAFT.
 */
export type PostBatchInput = { acquisitionDate: string };

/**
 * `ImportBatchController.ReverseBatchDTO` — `reason` and nothing else.
 *
 * There was a `date`, and it was the caller's to choose. It is gone: every
 * mirror is now dated on the journal it reverses, because a batch journal is
 * exempt from the period lock and `balancesAsOf` has no status predicate, so a
 * mirror dated later left the original standing at its own date while the batch
 * read REVERSED. One date per journal, none of them this screen's to pick.
 */
export type ReverseBatchInput = { reason: string };

// ---- opening balances (api/OpeningBalanceController.java) ----

/**
 * `OpeningBalanceRowDTO`. One account of the chart, with whatever figure the
 * snapshot holds for it.
 *
 * `derived` means the contract import produces this account's balance, so the
 * API refuses a hand-typed figure for it (`OpeningBalanceService.setRow:256-260`)
 * — the screen shows it read-only and `derivedRole` is what to tell the
 * accountant when they ask why.
 */
export type OpeningBalanceRow = {
    accountId: string;
    code: string;
    name: string;
    accountType: string;
    propertyId: string | null;
    derived: boolean;
    derivedRole: AccountRole | null;
    /**
     * What the posted cut-over contracts put on this account, for a DERIVED row.
     * Zero until the batch is bulk-posted, which is why the reconciliation
     * report's honesty banner keys off them rather than off a flag.
     */
    derivedDebit?: number;
    derivedCredit?: number;
    /**
     * PACT's figure for this account, as uploaded or typed in. NOT what will be
     * posted — see `postDebit`/`postCredit`, which is this less what our books
     * already hold (ruling R17). The grid's input cells seed from these, because
     * this is the figure the accountant owns and corrects.
     */
    enteredDebit: number;
    enteredCredit: number;
    /**
     * What the opening journal will actually write for this account: the delta
     * on a non-derived account, and the balancing figure on the difference row.
     *
     * Optional because an older backend does not send it, and when it is absent
     * the screen falls back to `entered*` — which is exactly what that backend
     * would post. The pair is shown as its own column rather than folded into
     * the entered one: `entered − derived = post` is a subtraction the
     * accountant is entitled to see all three sides of, and the two figures
     * genuinely differ on the accounts the cut-over also writes to (the bank a
     * cleared cheque reached, the output VAT a contract raised).
     */
    postDebit?: number;
    postCredit?: number;
    /**
     * True for an account the server works out for itself — the
     * OPENING_BALANCE_DIFFERENCE row, which `postFresh` folds into its balancing
     * line and whose stored figure is therefore discarded.
     *
     * Optional because an older backend does not send it; when it is absent the
     * screen falls back to the OPENING_BALANCE_DIFFERENCE default mapping. When
     * it is present it is authoritative and no lookup is needed.
     */
    computed?: boolean;
};

/**
 * How much a grid problem matters.
 *
 * `ERROR` is a fault that makes `postFresh` throw — today exactly one:
 * `postable`'s "no opening-balance difference account". `WARNING` is a fact the
 * accountant has to know and the server posts happily over, of which the
 * ordinary one is "PACT's own opening-balance difference is not carried over;
 * ours is recomputed from the other rows" — emitted on every real PACT export
 * that carries a figure on that leaf.
 */
export type ProblemSeverity = "ERROR" | "WARNING";

/**
 * One entry of `OpeningBalanceGridDTO.problems`.
 *
 * A bare string is the older shape, from before the server said how much each
 * one mattered. It is read as an ERROR — see `problemSeverity` — because a
 * screen that guessed "advisory" would offer Post on the one problem posting
 * actually fails on.
 */
export type GridProblem = string | { message: string; severity?: ProblemSeverity };

/**
 * `OpeningBalanceGridDTO` — the whole screen in one response.
 *
 * `asOf` is the books start date minus one day, computed by the server
 * (`OpeningBalanceService.asOf:503-510`) and never by this client. `posted` and
 * `journalNumber` say whether a live OB journal exists, which is what decides
 * between Post and Replace. `difference` is `totalDebit - totalCredit` over the
 * entered figures and closes against OPENING_BALANCE_DIFFERENCE when the journal
 * is written — a non-zero one is normal, not an error. `problems` are a mixed
 * bag, which is why each carries a `severity`: an ERROR is a configuration fault
 * that makes posting fail and an advisory is a note the server posts over. The
 * screen gates Post on the first kind only — blocking on the second refused the
 * plan's headline path, because a real PACT export always carries the
 * difference-account advisory.
 */
export type OpeningBalanceGrid = {
    asOf: string;
    posted: boolean;
    journalId: string | null;
    journalNumber: string | null;
    rows: OpeningBalanceRow[];
    totalDebit: number;
    totalCredit: number;
    difference: number;
    problems: GridProblem[];
    /**
     * True when the snapshot has been edited since the live OB journal was
     * posted, so the books and the grid no longer agree and a Replace is due.
     * Optional: an older backend does not send it, and its absence says nothing.
     */
    changedSincePosted?: boolean;
};

/**
 * `ManualOpeningBalanceDTO`. Both fields are boxed and optional: `{debit: 5000}`
 * means "debit 5,000, credit nothing", and a body with neither clears the row.
 */
export type ManualOpeningBalanceInput = { debit: number | null; credit: number | null };

/**
 * `SnapshotUploadResultDTO`.
 *
 * `unmatchedCodes` are stored but unrecognised — PACT accounts our chart has no
 * equivalent for. They are not an error: they appear on the reconciliation report
 * so the accountant can decide whether to create the account or ignore the
 * balance. `problems` are lines that could not be read at all, each carrying the
 * file line number.
 */
export type SnapshotUploadResult = {
    stored: number;
    unmatchedCodes: string[];
    problems: string[];
    /**
     * The file's own two column totals and whether they agree. An unbalanced file
     * is accepted on purpose — "that disagreement is what the reconciliation
     * report exists to show" — so this is a warning, never a refusal. All three
     * are optional; an older backend sends none of them and the panel says
     * nothing about balance.
     */
    totalDebit?: number;
    totalCredit?: number;
    balanced?: boolean;
};

/** `OpeningBalanceController.PostedJournalDTO` — enough for a toast and a link to the GL. */
export type PostedJournal = { id: string; entryNumber: string; entryDate: string };

/** `OpeningBalanceController.RepostObDTO` — why the books are being opened again. */
export type RepostInput = { reason: string };

/**
 * `OpeningBalanceController.ReverseObDTO`.
 *
 * No date: the server always dates the reversal to the live opening journal's
 * own date, and no longer accepts one from the caller. Letting a caller pick
 * would leave the opening entry and its mirror in different periods.
 */
export type ReverseObInput = { reason: string };

/**
 * `ReconciliationRowDTO`.
 *
 * Both balances are signed debit-positive, the same convention
 * `TrialBalanceRowDTO.balance` uses, so a credit-balance account reads negative on
 * both sides and `difference` still means `derivedBalance - pactBalance`.
 * `accountId` is null for a PACT code our chart has no account for — the row is
 * kept so nothing is silently lost.
 *
 * **`derivedBalance` is our books as at D−1 with the LIVE opening journal's own
 * lines taken back out** (`OpeningBalanceService.derivedBalances`), which is why
 * the column is labelled "On our books (excl. opening entry)" rather than "Our
 * balance". The opening journal is dated the same day this is read, so counting
 * it would have every manually entered account reconcile against itself and the
 * report would say the cut-over was perfect the moment it was posted. A reversed
 * one is left in: the original and its mirror already net to zero.
 */
export type ReconciliationRow = {
    accountId: string | null;
    code: string;
    name: string;
    derived: boolean;
    derivedBalance: number;
    pactBalance: number;
    difference: number;
};

// ---- the client ----

// ---- the cut-over contract import (api/PortfolioImportController.java) ----

/**
 * `ImportJob.status`, as `PortfolioImportService` sets it (`:630-662`).
 *
 * `VALIDATING` and `PERSISTING` are in-flight; the other three are terminal and
 * stop the poll. There is no cancel.
 */
export type ImportJobStatus = "VALIDATING" | "PERSISTING" | "COMPLETED" | "VALIDATION_FAILED" | "FAILED";

/**
 * `api/dto/ImportErrorDTO`. `field` is the workbook COLUMN — the DTO's own name
 * for it — and `row` is the 1-based row within `sheet`.
 */
export type ImportError = {
    sheet: string;
    /**
     * The 1-based row within `sheet`, or **null** for a problem with the file as
     * a whole — a missing sheet, a workbook that could not be opened. Nullable on
     * the server for exactly that reason, so "row 0" must never be rendered.
     */
    row: number | null;
    field: string;
    message: string;
    /** Break-it R3 data3 F4: a key the message is translated by (`importErrorText`); absent for English-only text. */
    code?: string | null;
    args?: Record<string, string> | null;
};

/**
 * `api/dto/PortfolioImportResultDTO`, the body of the cut-over status poll.
 *
 * `importBatchId` is the whole point of the cut-over shape: it is how the screen
 * goes from "my upload finished" to the batch that can be posted or reversed,
 * without guessing which one is its own. It is null for a v1 import and for a
 * cut-over job that never reached the persist phase — including one whose
 * persist rolled back, whose batch id and counters the controller clears
 * deliberately so the web is never sent after a batch that no longer exists.
 *
 * `chequesCreated` is the job's `schedules_created` column reused; the wire name
 * follows what it now holds.
 */
export type ContractImportResult = {
    jobId: string;
    status: ImportJobStatus;
    propertiesCreated: number;
    buildingsCreated: number;
    unitsCreated: number;
    rentersCreated: number;
    leasesCreated: number;
    chequesCreated: number;
    chequesFromSheet: number;
    bookingDepositsCreated: number;
    /** v1 import: ACTIVE rows that were posted; the rest are DRAFT and in `warnings`. */
    leasesPosted?: number;
    /** Optional "Parking" sheet: bays created / updated in place. Absent on an older server. */
    parkingBaysCreated?: number;
    parkingBaysUpdated?: number;
    /** v1 import (18 Dec 2026): existing cheques whose status the re-upload moved on. Absent when none. */
    chequeStatusesChanged?: number;
    importBatchId: string | null;
    contractsCreated: number;
    mappingsCreated: number;
    errors: ImportError[];
    warnings: ImportError[];
};

// ---- bulk post and discard (api/ImportBatchController.java) ----

/** `ImportBatchController.PostStartedDTO` (:76). */
export type PostStarted = { jobId: string; batchId: string };

/** `ContractImportPostService.LeaseOutcome.Outcome` (:106-113). */
export type LeaseOutcomeStatus = "POSTED" | "SKIPPED_ALREADY_POSTED" | "FAILED";

/**
 * `ContractImportPostService.LeaseOutcome` — how one contract fared.
 *
 * `SKIPPED_ALREADY_POSTED` is not a failure: it is what a retry looks like when
 * a contract was already on the books. A `FAILED` one carries its `reason` and
 * stays a DRAFT of the batch, so posting again retries exactly those.
 */
export type LeaseOutcome = {
    leaseId: string;
    externalContractRef: string | null;
    outcome: LeaseOutcomeStatus;
    reason: string | null;
    /** Break-it R3 data3 F4: translation key/values for `reason` (`importErrorText`). */
    reasonCode?: string | null;
    reasonArgs?: Record<string, string> | null;
    journals: number;
    chequesDeposited: number;
    chequesCleared: number;
    chequesBounced: number;
    recognitionEntriesPosted: number;
};

/**
 * `ContractImportPostService.BulkPostResult` (:127-136).
 *
 * `batchId` is the batch that now holds the journals — normally the one asked
 * for, but for a re-post of a REVERSED batch it is the SUCCESSOR this call
 * created, and `repostOf` names the reversed one. `journalsPosted` is read back
 * from the ledger rather than accumulated.
 */
export type BulkPostResult = {
    batchId: string;
    repostOf: string | null;
    status: ImportBatchStatus;
    leasesPosted: number;
    leasesSkipped: number;
    leasesFailed: number;
    chequesDeposited: number;
    chequesCleared: number;
    chequesBounced: number;
    recognitionEntriesPosted: number;
    journalsPosted: number;
    leases: LeaseOutcome[];
    failures: ImportError[];
};

/**
 * `ImportBatchController.PostJobDTO` (:87-88).
 *
 * `processed`/`total` are the progress signal; `result` is null until the run
 * finishes. `errors` is only ever about the batch as a whole — a books start
 * date that is not set, someone else posting it — because a contract that fails
 * is inside `result.leases`, not here.
 */
export type PostJob = {
    jobId: string;
    batchId: string | null;
    status: string;
    processed: number | null;
    total: number | null;
    result: BulkPostResult | null;
    errors: ImportError[];
};

/** `ImportBatchDiscardService.Kept` (:140) — a row the discard did NOT delete, and why. */
export type DiscardKept = { type: string; id: string; name: string | null; reason: string };

/** `ImportBatchDiscardService.DiscardResult` (:144-147). */
export type DiscardResult = {
    batchId: string;
    status: ImportBatchStatus;
    leasesDeleted: number;
    unitsDeleted: number;
    buildingsDeleted: number;
    rentersDeleted: number;
    propertiesDeleted: number;
    /** Bays the batch's Parking sheet created (changeset 175). */
    parkingBaysDeleted?: number;
    kept: DiscardKept[];
};

export const cutoverApi = {
    batches: {
        /** `GET /finance/import-batches` — a plain list, oldest first (`findAllByOrderByCreatedAtAsc`). */
        list: () => apiGet<ImportBatch[]>("/finance/import-batches"),
        /** Another tenant's id is a 404, deliberately: whether it exists is not this tenant's business. */
        get: (id: string) => apiGet<ImportBatch>(`/finance/import-batches/${id}`),
        /**
         * Reverses every journal the batch wrote, newest first, and returns its
         * leases to DRAFT — one transaction, so a half-reversed batch is not a
         * state the books can be left in.
         */
        reverse: (id: string, body: ReverseBatchInput) =>
            apiSend<ImportBatch>("POST", `/finance/import-batches/${id}/reverse`, body),
        /**
         * Start the bulk post. Asynchronous like the upload that produced the
         * batch: a six-hundred-contract portfolio posts a few thousand journals,
         * which is not a request to hold a connection open for. Answers the job
         * id at once; poll `postStatus`.
         */
        /**
         * `body` is omitted (or `acquisitionDate` left out of it) for an
         * ordinary go-live post; passing `acquisitionDate` marks this a
         * S16-14 acquisition cut-over — refused once the batch is no longer
         * DRAFT.
         */
        post: (id: string, body?: PostBatchInput) =>
            apiSend<PostStarted>("POST", `/finance/import-batches/${id}/post`, body),
        /** The poll. 404 when the job is not this batch's, or not this organisation's. */
        postStatus: (id: string, jobId: string) =>
            apiGet<PostJob>(`/finance/import-batches/${id}/post/${jobId}`),
        /**
         * Throw the batch away: its draft contracts, and the properties,
         * buildings, units and renters it created, when nothing else refers to
         * them. Synchronous — it writes no journals, and the accountant pressing
         * it is waiting to re-upload the corrected file.
         */
        discard: (id: string) => apiSend<DiscardResult>("POST", `/finance/import-batches/${id}/discard`),
    },
    openingBalances: {
        grid: () => apiGet<OpeningBalanceGrid>("/finance/opening-balances"),
        /** `PUT /opening-balances/{accountId}` -> 204. Refused for a derived or group account. */
        setRow: (accountId: string, body: ManualOpeningBalanceInput) =>
            apiSend<void>("PUT", `/finance/opening-balances/${accountId}`, body),
        /**
         * Multipart with a single `file` part. No `Content-Type` header is set
         * deliberately — only the browser can write the multipart boundary. The
         * server replaces the stored snapshot wholesale: a re-upload is a
         * correction of the whole file, not an addition to it.
         */
        uploadSnapshot: async (file: File) => {
            const fd = new FormData();
            fd.append("file", file);
            const res = await fetch(`${BASE}/finance/opening-balances/snapshot`, { method: "POST", body: fd });
            await throwIfNotOk(res);
            return res.json() as Promise<SnapshotUploadResult>;
        },
        /** Opens the books. Refused when they are already open — `repost` is the way to replace. */
        post: () => apiSend<PostedJournal>("POST", "/finance/opening-balances/post"),
        /** Reverses the live OB journal and posts a corrected one, in one transaction. */
        repost: (body: RepostInput) => apiSend<PostedJournal>("POST", "/finance/opening-balances/repost", body),
        /** Takes the OB journal off the books, leaving the grid's figures in place. */
        reverse: (body: ReverseObInput) =>
            apiSend<PostedJournal>("POST", "/finance/opening-balances/reverse", body),
    },
    reconciliation: () => apiGet<ReconciliationRow[]>("/finance/reconciliation"),
    contractImport: {
        /**
         * The CUT-OVER template, not the v1 one at `/import/portfolio/template`.
         * Separate routes with separate role gates: this one admits ACCOUNTANT,
         * "because the person who assembles a cut-over workbook out of a PACT
         * export is the accountant, and a template they must ask an admin to
         * fetch is a template they will rebuild by hand".
         *
         * A URL rather than a fetch: the browser downloads it through the proxy
         * with the filename the server sends in `Content-Disposition`.
         */
        templateUrl: () => `${BASE}/import/portfolio/cutover/template`,

        /**
         * `POST /import/portfolio/cutover`, multipart with one `file` part.
         * Answers `{ jobId }` at once and validates on the import executor — a
         * six-hundred-contract workbook is not a request to hold a connection
         * open for. No `Content-Type` header: the browser writes the boundary.
         */
        upload: async (file: File) => {
            const fd = new FormData();
            fd.append("file", file);
            const res = await fetch(`${BASE}/import/portfolio/cutover`, { method: "POST", body: fd });
            await throwIfNotOk(res);
            return res.json() as Promise<{ jobId: string }>;
        },

        /** The poll. 404 for another organisation's job, deliberately. */
        status: (jobId: string) => apiGet<ContractImportResult>(`/import/portfolio/cutover/${jobId}/status`),
    },
};
