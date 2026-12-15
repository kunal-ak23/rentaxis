"use client";

import { useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { ArrowDownToLine, Camera, CheckCircle2, Combine, Download, Hash, Loader2, TriangleAlert, Wand2 } from "lucide-react";
import ChequeScanLink from "@/components/cheques/ChequeScanLink";
import SettlementAccountPicker from "@/components/finance/SettlementAccountPicker";
import { NumberInput } from "@/components/ui/NumberInput";
import { chequeGridHandlers, pasteIntoRows, type GridField, type PasteRequest } from "@/components/cheques/chequeGridKeys";
import LastBankDetailsOffer from "@/components/cheques/LastBankDetailsOffer";
import { applyWithBankPrefill } from "@/lib/cheques/bankPrefill";
import PasteReport, { usePasteReport } from "@/components/cheques/PasteReport";
import { cn } from "@/lib/utils";
import { formatDate } from "@/lib/format";
import { fmtAmount } from "@/lib/api/ledger";
import type {
    Cheque,
    ChequeBookMicr,
    ChequeMode,
    ChequeRowInput,
    ChequeStatus,
    GenerateChequesRequest,
    InstallmentDistribution,
    LeaseStatus,
} from "@/lib/api/leasing";
import { registerActionsFor, type RegisterAction } from "@/components/cheques/registerActions";
import { TYPEABLE_MODES, accountIsValid, chequeRowsAreValid, chequeRowsErrors, micrMissing, routingIsValid } from "@/components/cheques/chequeRowRules";
import { fmtIsoDate, round2 } from "./leaseMath";
import { idsInYear, MAX_COMBINED_RECEIPTS, receiptYears } from "@/lib/receipts/receiptYears";

/**
 * The cheque grid of a tenancy contract, in PACT's layout:
 *
 *   SNO | Posting Date | Cheque No | Date | Payee Bank | Debit A/c | Amount | Narration
 *
 * plus a Mode column, which PACT does not have because PACT only ever knew
 * about cheques. The footer compares Σ cheques against the contract value
 * INCLUDING VAT — that is the figure the server compares against, and a footer
 * that agreed with the lines but not with the server would send the accountant
 * looking for a rounding bug that is not there.
 */

const th = "text-start px-2.5 py-2 text-[10px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const thNum = `${th} text-end`;
const td = "px-2.5 py-1.5 text-xs";
const tdNum = `${td} text-end tabular-nums`;
const field =
    "w-full bg-input border border-border rounded-lg px-2 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const numField = `${field} text-end tabular-nums`;
/** The MICR fields are digit strings: monospace, and left-to-right even in Arabic. */
const micrField = `${field} font-mono tabular-nums`;

const STATUS_COLORS: Record<ChequeStatus, string> = {
    DRAFT: "bg-input text-muted",
    REGISTERED: "bg-info/10 text-info",
    DEPOSITED: "bg-primary/10 text-primary",
    CLEARED: "bg-success/10 text-success",
    BOUNCED: "bg-error/10 text-error",
    REPLACED: "bg-input text-muted",
    CANCELLED: "bg-input text-muted",
    RETURNED: "bg-warning/10 text-warning",
    ONLINE_PENDING: "bg-warning/10 text-warning",
    TRANSFERRED: "bg-input text-muted",
};

export type GenerateForm = {
    installments: number;
    firstDueDate: string;
    distribution: InstallmentDistribution;
    payeeBank: string;
    debitAccountId: string | null;
    foldDepositsAndFeesIntoFirst: boolean;
    mode: ChequeMode;
};

export function blankGenerateForm(
    installments: number,
    firstDueDate: string,
    distribution: InstallmentDistribution = "LAST_LARGER",
): GenerateForm {
    return {
        installments: installments || 1,
        firstDueDate: firstDueDate || "",
        distribution,
        payeeBank: "",
        debitAccountId: null,
        // Client request (2026-10-28): the deposit and each fee on a cheque of their own.
        foldDepositsAndFeesIntoFirst: false,
        mode: "PDC",
    };
}

type Props = {
    cheques: Cheque[];
    /** The lease: offers its renter's last-used bank details on an editable grid (client ask 14 Dec 2026). */
    leaseId?: string;
    /** Draft rows are typed in place; a posted lease's register is read-only here. */
    editable: boolean;
    onChange?: (rows: Cheque[]) => void;
    onGenerate?: (req: GenerateChequesRequest) => void;
    /** Changeset 210: with the book's MICR pair when typed, written on rows that have neither. */
    onGenerateNumbers?: (startingNumber: string, micr?: ChequeBookMicr) => void;
    defaultBankAccountId?: string | null;
    propertyId?: string | null;
    /** Σ of the lease's lines including VAT — what the grid must add up to. */
    contractValueInclVat: number;
    /**
     * Σ of the lines' VAT — what the rows' VAT column must add up to (spec
     * 2026-09-24 §1: each instalment declares its own share at its tax point).
     * The VAT column appears only when the contract, or some row, carries VAT.
     */
    contractVat?: number;
    defaultInstallments?: number;
    defaultFirstDueDate?: string | null;
    /** Installment distribution chosen in the lease's Terms step — see #46. */
    defaultDistribution?: InstallmentDistribution | null;
    busy?: boolean;
    error?: string | null;
    /** Row actions — only rendered when a handler is supplied and the user may act. */
    onRowAction?: (cheque: Cheque, action: RegisterAction) => void;
    /**
     * A row's own "Attach scan" (restored: the pre-v2 schedule and payments
     * screens scanned each cheque). Offered on a registered PDC row the row's
     * own actions still reach — the rows `details` is offered on.
     */
    onScanRow?: (cheque: Cheque) => void;
    /**
     * Combined receipt: rows that offer a receipt get a checkbox, and the picked
     * ones are handed over to be downloaded as one PDF. Omitted = no selection.
     */
    onCombinedReceipt?: (chequeIds: string[]) => void | Promise<void>;
    /**
     * Cancelling reverses the registering journal, so it is gated by
     * `canCancelCheques` (SA/TA/ACCOUNTANT) rather than by the
     * `canManageCheques` that admits a property manager to the rest of the row.
     */
    canCancelCheques?: boolean;
    /**
     * The contract's own status. Every row action is a transition, and
     * `requireCollectable` gates all of them on `ChequeService.COLLECTABLE` — so
     * a grid that does not know its lease's status offers buttons the server
     * always refuses. Omitted means "caller cannot know", and the row's own
     * state machine answers alone.
     */
    leaseStatus?: LeaseStatus | null;
    /**
     * Whether this lease's settlement is FINALIZED — `requireSettlementUndisturbed`
     * withholds the reversal verbs once it is.
     */
    settlementFinalized?: boolean | null;
    /** Shown above the grid when the backend dropped the draft rows. */
    notice?: string | null;
};

/**
 * Client request (2026-10-28): put the ticked draft rows on one cheque. The
 * topmost ticked row stays — its dates, number, bank, account and mode — and
 * takes the others' amount, VAT and narration; they leave the grid. Nothing is
 * retyped, so the grid's total is unchanged.
 *
 * The kept row's kind is what the rows were when they agree, else MIXED, which
 * `InstalmentVat` already reads as "carries the deposit and fee money no row of
 * its own collects" — exactly what a rent cheque with the deposit merged in is.
 * A kind-less row in the merge makes it MIXED too, since the server reads a null
 * kind as "keep the row's own"; only rows that all never said stay unsaid. VAT
 * the server has still to work out on any of them leaves the sum to the server.
 * The joined narration is cut to the 255 characters a cheque holds.
 */
/** `cheques.narration` is varchar(255): a longer join would be refused by the save. */
const NARRATION_MAX = 255;
function fitNarration(text: string): string | null {
    if (!text) return null;
    return text.length <= NARRATION_MAX ? text : `${text.slice(0, NARRATION_MAX - 1)}…`;
}

export function mergeCheques(cheques: Cheque[], ids: ReadonlySet<string>): Cheque[] {
    const picked = cheques.filter(c => ids.has(c.id));
    if (picked.length < 2) return cheques;
    const [keep, ...rest] = picked;
    const sum = (f: (c: Cheque) => number | null | undefined) =>
        picked.some(c => f(c) == null) ? null : picked.reduce((t, c) => round2(t + (f(c) ?? 0)), 0);
    const kinds = new Set(picked.map(c => c.rowKind ?? null));
    const merged: Cheque = {
        ...keep,
        amount: picked.reduce((t, c) => round2(t + (c.amount || 0)), 0),
        vatAmount: sum(c => c.vatAmount),
        vatTaxableAmount: sum(c => c.vatTaxableAmount),
        narration: fitNarration(picked.map(c => c.narration?.trim()).filter(Boolean).join(" | ")),
        rowKind: kinds.size === 1 ? keep.rowKind ?? null : "MIXED",
    };
    const dropped = new Set(rest.map(c => c.id));
    return cheques
        .filter(c => !dropped.has(c.id))
        .map((c, i) => ({ ...(c.id === keep.id ? merged : c), seqNo: i + 1 }));
}

/** Ids of rows added on the grid before they are saved. */
export const NEW_ROW_PREFIX = "new-";

/** Statuses superseded by another row: the replacement, the successor lease's copy, or nothing. */
const SUPERSEDED: ReadonlySet<string> = new Set(["REPLACED", "CANCELLED", "TRANSFERRED"]);

/**
 * A row that collects the contract itself: not superseded, and not a penalty's
 * collection row (a fine is charged on top of the contract value).
 */
export function isContractInstalment(c: Pick<Cheque, "status" | "penaltyAssessmentId">): boolean {
    return !SUPERSEDED.has(c.status) && !c.penaltyAssessmentId;
}

/**
 * PR #399 R1 P3-3: an instalment that left the contract without a row standing in for it —
 * carried to the successor lease (TRANSFERRED) or taken by an approved bad-debt write-off.
 * The contract value is compared net of these, so such a lease does not warn falsely.
 * The backend's leases-list `liveAmount` (ChequeQueryService.isContractInstalment) uses
 * the same exclusions.
 */
export function leftTheContract(c: Pick<Cheque, "status" | "penaltyAssessmentId" | "writtenOff">): boolean {
    return !c.penaltyAssessmentId && (c.status === "TRANSFERRED" || (c.status === "CANCELLED" && !!c.writtenOff));
}

export default function ChequeGrid({
    cheques,
    leaseId,
    editable,
    onChange,
    onGenerate,
    onGenerateNumbers,
    defaultBankAccountId,
    propertyId,
    contractValueInclVat,
    contractVat = 0,
    defaultInstallments = 4,
    defaultFirstDueDate,
    defaultDistribution,
    busy,
    error,
    onRowAction,
    onScanRow,
    onCombinedReceipt,
    canCancelCheques = false,
    leaseStatus,
    settlementFinalized,
    notice,
}: Props) {
    const t = useTranslations("Leasing");
    const tc = useTranslations("Cheques");
    const tLedger = useTranslations("Ledger");
    const locale = useLocale();

    const [genOpen, setGenOpen] = useState(false);
    const [gen, setGen] = useState<GenerateForm>(() =>
        blankGenerateForm(defaultInstallments, defaultFirstDueDate ?? "", defaultDistribution ?? "LAST_LARGER"),
    );
    // The distribution follows the lease's own (`defaultDistribution`) until
    // the operator picks one here — the lease page keeps this grid mounted
    // across reloads, so a distribution changed on the lease must reach the
    // Generate form rather than stay frozen at the first render's value.
    const [distributionTouched, setDistributionTouched] = useState(false);
    // F15-04: likewise the instalment count follows the lease's (which drops to the
    // charged months when a rent-free window is saved) until the operator types one.
    const [installmentsTouched, setInstallmentsTouched] = useState(false);
    const installments = installmentsTouched ? gen.installments : (defaultInstallments || 1);
    const distribution: InstallmentDistribution = distributionTouched
        ? gen.distribution
        : defaultDistribution ?? "LAST_LARGER";
    const [numbersOpen, setNumbersOpen] = useState(false);
    const [startingNumber, setStartingNumber] = useState("");
    const [bookRouting, setBookRouting] = useState("");
    const [bookAccount, setBookAccount] = useState("");
    // Both or neither, and well formed: the server refuses half a pair.
    const bookMicrGiven = !!bookRouting.trim() || !!bookAccount.trim();
    const bookMicrOk = !bookMicrGiven || (!!bookRouting.trim() && !!bookAccount.trim()
        && routingIsValid(bookRouting) && accountIsValid(bookAccount));

    // Tutorial 40: the footer compares the contract's own instalments with the contract
    // value — a replaced or cancelled row was superseded (its replacement is the live
    // one), and a penalty row collects a fine, not the contract.
    const contractRows = cheques.filter(isContractInstalment);
    const excluded = cheques.length - contractRows.length;
    const total = contractRows.reduce((s, c) => round2(s + (c.amount || 0)), 0);
    // Transferred and written-off instalments left the contract: compare like with like.
    const leftRows = cheques.filter(leftTheContract);
    const leftAmount = leftRows.reduce((s, c) => round2(s + (c.amount || 0)), 0);
    const contractNet = round2(contractValueInclVat - leftAmount);
    const matches = Math.abs(round2(total - contractNet)) < 0.005;
    // An early termination returns later cheques, and any finalized settlement (early
    // or at expiry) may add a balance-due row; a settled termination then reads CLOSED.
    // The grid no longer collects the contract value: the settlement statement says
    // what is owed. Before settlement, a normal lease still gets the warning.
    const contractEnded = leaseStatus === "TERMINATED" || !!settlementFinalized;
    // VAT per instalment (spec 2026-09-24 §1). A row with no figure yet (typed on
    // the grid, or its amount edited) is filled in pro rata by the server on save,
    // so the footer only checks the sum once every row has one.
    const showVat = contractVat > 0 || cheques.some(c => (c.vatAmount ?? 0) > 0);
    const vatPending = contractRows.some(c => c.vatAmount === null || c.vatAmount === undefined);
    const vatTotal = contractRows.reduce((s, c) => round2(s + (c.vatAmount ?? 0)), 0);
    const contractVatNet = round2(contractVat - leftRows.reduce((s, c) => round2(s + (c.vatAmount ?? 0)), 0));
    const vatMatches = Math.abs(round2(vatTotal - contractVatNet)) < 0.005;

    // Client ask 14 Dec 2026: the first cheque's bank and MICR numbers fill the draft rows after it.
    const patch = (id: string, next: Partial<Cheque>) =>
        onChange?.(applyWithBankPrefill(cheques, cheques.findIndex(c => c.id === id), next, c => c.status === "DRAFT"));

    // Keyboard-first entry (scale #19): Enter/arrows move, Ctrl/⌘+D fills down,
    // rows pasted from Excel fill the grid from the focused cell. What a paste
    // cannot write is reported and highlighted; rows past the end are offered
    // as new rows rather than dropped (PR #365 R1).
    const gridFields: GridField[] = ["postingDate", "chequeNumber", "chequeDate", "payeeBank", "debitAccountId", "amount",
        ...(showVat ? (["vatAmount"] as GridField[]) : []), "narration", "mode",
        // Changeset 210: last, so a sheet pasted in the grid's old column order still lands where it did.
        "routingNumber", "draweeAccountNo"];
    const paste = usePasteReport();
    // The draft rows ticked for "Merge"; ids no longer on the grid (a regenerate) drop out.
    const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
    // Combined receipt: the cleared rows picked, kept to rows that still offer a receipt.
    const [receiptPicked, setReceiptPicked] = useState<ReadonlySet<string>>(new Set());
    const [receiptYear, setReceiptYear] = useState("");
    const [combining, setCombining] = useState(false);
    const mergeable = (c: Cheque) => c.status === "DRAFT";
    const ticked = cheques.filter(c => selected.has(c.id) && mergeable(c));
    const toggle = (id: string) =>
        setSelected(prev => {
            const next = new Set(prev);
            if (next.has(id)) next.delete(id);
            else next.add(id);
            return next;
        });
    const mergeTicked = () => {
        onChange?.(mergeCheques(cheques, new Set(ticked.map(c => c.id))));
        setSelected(new Set());
        // The paste report names rows by position, which the merge just moved.
        paste.dismiss();
    };
    const modeLabel = (m: ChequeMode) => t(`mode.${m}`);
    // A new amount clears the row's VAT, so the server re-spreads it pro rata on save.
    const withValue = (row: Cheque, field: GridField, value: unknown): Cheque =>
        field === "amount" ? { ...row, amount: value as number, vatAmount: null } : { ...row, [field]: value };
    const gridKeys = editable && onChange
        ? chequeGridHandlers<Cheque>({ rows: cheques, fields: gridFields, onChange, modeLabel, withValue, onPasted: paste.onPasted })
        : null;
    /**
     * The user agreed to add the pasted rows past the end. Only those rows are
     * written — the rows already in the grid keep any edit made since the paste
     * (#104) — and a new row starts blank rather than inheriting the last row's
     * kind (a FEE or DEPOSIT row would make every added row one, #104).
     */
    const addPastedRows = (req: PasteRequest) => {
        if (!onChange || cheques.length === 0) return;
        const last = cheques[cheques.length - 1];
        const blank = (i: number): Cheque => ({
            ...last, id: `${NEW_ROW_PREFIX}${i}-${Date.now()}`, seqNo: (last.seqNo ?? cheques.length) + (i - cheques.length) + 1,
            chequeNumber: null, chequeDate: null, payeeBank: null, routingNumber: null, draweeAccountNo: null, amount: 0, vatAmount: null, narration: null, status: "DRAFT",
            rowKind: null,
            depositedAt: null, clearedAt: null, bouncedAt: null, returnedAt: null, replacesId: null, replacedById: null,
        });
        const firstNew = Math.max(0, cheques.length - req.startRow);
        const outcome = pasteIntoRows(cheques, req.grid.slice(firstNew), cheques.length, req.startField, gridFields, modeLabel, blank, withValue);
        onChange(outcome.rows);
        // The earlier cells the first paste could not write are still reported while still flagged.
        const earlier = (paste.report?.issues ?? []).filter(x => x.row < cheques.length && paste.isBad(x.row, x.field));
        paste.onPasted({ ...outcome, issues: [...earlier, ...outcome.issues], extraColumns: Math.max(outcome.extraColumns, paste.report?.extraColumns ?? 0) }, req);
    };
    const flag = (i: number, f: GridField) => (paste.isBad(i, f) ? " ring-2 ring-warning" : "");

    /**
     * What `ChequeRowRules` would refuse, said here rather than as a 400 after
     * the accountant has typed the whole grid. The same predicate gates the
     * Save button on both screens that own one — see {@link draftRowsAreValid}.
     */
    const rowErrors = editable ? chequeRowsErrors(toChequeRows(cheques)) : [];
    // Changeset 210: rows the post will refuse until both MICR fields are typed.
    const micrPending = editable ? cheques.flatMap((c, i) => (c.status === "DRAFT" && micrMissing(c) ? [i + 1] : [])) : [];
    /** "Same as the row above" — a renter's cheques are usually drawn on one account. */
    const copyMicrFromAbove = (i: number) => {
        const above = cheques.slice(0, i).reverse().find(c => c.mode === "PDC" && c.routingNumber && c.draweeAccountNo);
        if (above) patch(cheques[i].id, { routingNumber: above.routingNumber, draweeAccountNo: above.draweeAccountNo });
    };
    const rowErrorLines = rowErrors.flatMap((errs, i) =>
        errs.map(e => ({
            key: `${i}-${e.code}`,
            text: tc(`rowError.${e.code}`, { row: i + 1, number: e.number ?? "" }),
        })),
    );

    /** One decision, made once and reused by the header, the cells and the colspans. */
    const actionsOf = (c: Cheque) =>
        registerActionsFor(c.status, c.mode, canCancelCheques, { status: leaseStatus, settlementFinalized }, c.ledgerSettled, c.settledBeforeAcquisition);

    const showActions = !editable && !!onRowAction && cheques.some(c => actionsOf(c).length > 0);
    const receiptable = (c: Cheque) => !editable && !!onCombinedReceipt && actionsOf(c).includes("receipt");
    const pickedIds = cheques.filter(c => receiptable(c) && receiptPicked.has(c.id)).map(c => c.id);
    const receiptRows = cheques
        .filter(c => receiptable(c) && (c.clearedAt || c.chequeDate))
        .map(c => ({ id: c.id, clearedAt: c.clearedAt, date: c.chequeDate ?? "" }));
    const yearOptions = receiptYears(receiptRows);
    const overLimit = pickedIds.length > MAX_COMBINED_RECEIPTS;
    const pickYear = (value: string) => {
        setReceiptYear(value);
        setReceiptPicked(new Set(value ? idsInYear(receiptRows, Number(value)) : []));
    };
    const togglePicked = (id: string) => {
        setReceiptYear("");
        setReceiptPicked(prev => {
            const next = new Set(prev);
            if (next.has(id)) next.delete(id); else next.add(id);
            return next;
        });
    };
    const combine = async () => {
        if (!onCombinedReceipt || pickedIds.length === 0) return;
        setCombining(true);
        try {
            await onCombinedReceipt(pickedIds);
            setReceiptPicked(new Set());
            setReceiptYear("");
        } finally {
            setCombining(false);
        }
    };
    const cols = 11 + (showVat ? 1 : 0) + (editable ? 0 : 1) + (showActions ? 1 : 0);

    return (
        <div className="bg-surface border border-border rounded-xl overflow-hidden shadow-sm" data-testid="cheque-grid">
            <div className="px-4 py-3 border-b border-border flex flex-wrap items-center justify-between gap-2">
                <h3 className="text-xs font-semibold text-muted uppercase tracking-wider">{t("chequeGrid")}</h3>
                {editable && (
                    <div className="flex items-center gap-2">
                        <button
                            type="button"
                            data-testid="cheque-grid-generate"
                            disabled={busy}
                            onClick={() => setGenOpen(o => !o)}
                            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
                        >
                            <Wand2 size={12} /> {t("generateCheques")}
                        </button>
                        <button
                            type="button"
                            data-testid="cheque-grid-numbers"
                            disabled={busy || cheques.length === 0}
                            onClick={() => setNumbersOpen(o => !o)}
                            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
                        >
                            <Hash size={12} /> {t("generateChequeNumbers")}
                        </button>
                        <button
                            type="button"
                            data-testid="cheque-grid-merge"
                            disabled={busy || ticked.length < 2}
                            title={t("mergeChequesHint")}
                            onClick={mergeTicked}
                            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
                        >
                            <Combine size={12} /> {t("mergeCheques", { count: ticked.length })}
                        </button>
                    </div>
                )}
            </div>

            {editable && onChange && leaseId && cheques.length > 0 && (
                <div className="px-4 pt-2">
                    <LastBankDetailsOffer leaseId={leaseId} rows={cheques} testIdPrefix="cheque-grid"
                        onChange={next => onChange(next.map((r, i) => (cheques[i]?.status === "DRAFT" ? r : cheques[i])))} />
                </div>
            )}
            {notice && (
                <p className="px-4 py-2 text-[11px] text-warning bg-warning/10 border-b border-warning/20" data-testid="cheque-grid-notice">
                    {notice}
                </p>
            )}
            {error && (
                <p className="px-4 py-2 text-[11px] text-error bg-error/10 border-b border-error/20" data-testid="cheque-grid-error">
                    {error}
                </p>
            )}
            {rowErrorLines.length > 0 && (
                <ul
                    className="px-4 py-2 text-[11px] text-error bg-error/10 border-b border-error/20 space-y-0.5"
                    data-testid="cheque-grid-row-errors"
                >
                    {rowErrorLines.map(line => (
                        <li key={line.key}>{line.text}</li>
                    ))}
                </ul>
            )}
            {micrPending.length > 0 && (
                <p
                    className="px-4 py-2 text-[11px] text-amber-900 bg-amber-50 border-b border-amber-200"
                    data-testid="cheque-grid-micr-pending"
                >
                    {t("micrPending", { rows: micrPending.join(", ") })}
                </p>
            )}

            {editable && genOpen && (
                <div className="px-4 py-3 border-b border-border bg-input/20 grid grid-cols-1 md:grid-cols-3 gap-3" data-testid="cheque-generate-form">
                    <Labelled label={t("installments")}>
                        <NumberInput
                            aria-label={t("installments")}
                            min={1}
                            max={36}
                            showZero
                            className={field}
                            value={installments}
                            onChange={v => {
                                setInstallmentsTouched(true);
                                setGen(g => ({ ...g, installments: v }));
                            }}
                        />
                    </Labelled>
                    <Labelled label={t("firstDueDate")}>
                        <input
                            type="date"
                            aria-label={t("firstDueDate")}
                            className={field}
                            value={gen.firstDueDate}
                            onChange={e => setGen(g => ({ ...g, firstDueDate: e.target.value }))}
                        />
                    </Labelled>
                    <Labelled label={t("distribution")}>
                        <select
                            aria-label={t("distribution")}
                            className={field}
                            value={distribution}
                            onChange={e => {
                                setDistributionTouched(true);
                                setGen(g => ({ ...g, distribution: e.target.value as InstallmentDistribution }));
                            }}
                        >
                            <option value="UNIFORM">{t("distributionUniform")}</option>
                            <option value="FIRST_LARGER">{t("distributionFirstLarger")}</option>
                            <option value="LAST_LARGER">{t("distributionLastLarger")}</option>
                            <option value="FIRST_AND_LAST_LARGER">{t("distributionBothLarger")}</option>
                        </select>
                    </Labelled>
                    <Labelled label={t("payeeBank")}>
                        <input
                            aria-label={t("payeeBank")}
                            className={field}
                            value={gen.payeeBank}
                            onChange={e => setGen(g => ({ ...g, payeeBank: e.target.value }))}
                        />
                    </Labelled>
                    <Labelled label={t("debitAccount")}>
                        <SettlementAccountPicker
                            value={gen.debitAccountId ?? defaultBankAccountId ?? null}
                            onChange={id => setGen(g => ({ ...g, debitAccountId: id }))}
                            propertyId={propertyId}
                            placeholder={t("debitAccount")}
                        />
                    </Labelled>
                    <Labelled label={t("mode.PDC")}>
                        <select
                            aria-label={t("chequeMode")}
                            className={field}
                            value={gen.mode}
                            onChange={e => setGen(g => ({ ...g, mode: e.target.value as ChequeMode }))}
                        >
                            {TYPEABLE_MODES.map(m => (
                                <option key={m} value={m}>
                                    {t(`mode.${m}`)}
                                </option>
                            ))}
                        </select>
                    </Labelled>
                    <label className="md:col-span-2 flex items-center gap-2 text-[11px] text-foreground">
                        {/* Client request (2026-10-28, reversing the owner's 2026-09-29 default):
                            the deposit and each fee get a cheque of their own; unticking puts them
                            on cheque 1 (the generator's one fold flag, which the deposit follows
                            too, as it always has). */}
                        <input
                            type="checkbox"
                            data-testid="cheque-generate-separate-one-time"
                            checked={!gen.foldDepositsAndFeesIntoFirst}
                            onChange={e => setGen(g => ({ ...g, foldDepositsAndFeesIntoFirst: !e.target.checked }))}
                        />
                        {t("separateOneTimeCheque")}
                    </label>
                    {/* QA-38 (27 Nov retest): generating replaces the saved grid at once,
                        numbers and banks included — said before the click, not after. */}
                    {cheques.some(c => (c.chequeNumber ?? "").trim() !== "") && (
                        <p data-testid="cheque-generate-replaces" className="md:col-span-3 text-[11px] text-warning">
                            {t("generateReplacesNumbered", { count: cheques.length })}
                        </p>
                    )}
                    <div className="flex items-end">
                        <button
                            type="button"
                            data-testid="cheque-generate-confirm"
                            disabled={busy}
                            onClick={() => {
                                setGenOpen(false);
                                onGenerate?.({
                                    installments: installments || null,
                                    firstDueDate: gen.firstDueDate || null,
                                    distribution,
                                    payeeBank: gen.payeeBank || null,
                                    debitAccountId: gen.debitAccountId ?? defaultBankAccountId ?? null,
                                    foldDepositsAndFeesIntoFirst: gen.foldDepositsAndFeesIntoFirst,
                                    mode: gen.mode,
                                });
                            }}
                            className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold bg-primary text-primary-foreground hover:bg-primary/90 cursor-pointer disabled:opacity-50"
                        >
                            {busy ? <Loader2 size={12} className="animate-spin" /> : <Wand2 size={12} />}
                            {t("generateCheques")}
                        </button>
                    </div>
                </div>
            )}

            {editable && numbersOpen && (
                <div className="px-4 py-3 border-b border-border bg-input/20 flex flex-wrap items-end gap-3" data-testid="cheque-numbers-form">
                    <Labelled label={t("startingNumber")}>
                        <input
                            aria-label={t("startingNumber")}
                            className={field}
                            value={startingNumber}
                            onChange={e => setStartingNumber(e.target.value)}
                        />
                    </Labelled>
                    <Labelled label={t("routingNo")}>
                        <input
                            dir="ltr"
                            inputMode="numeric"
                            data-testid="cheque-numbers-routing"
                            aria-label={t("routingNo")}
                            aria-invalid={!routingIsValid(bookRouting) || undefined}
                            className={cn(micrField, "w-32")}
                            value={bookRouting}
                            maxLength={11}
                            onChange={e => setBookRouting(e.target.value)}
                        />
                    </Labelled>
                    <Labelled label={t("accountNo")}>
                        <input
                            dir="ltr"
                            inputMode="numeric"
                            data-testid="cheque-numbers-account"
                            aria-label={t("accountNo")}
                            aria-invalid={!accountIsValid(bookAccount) || undefined}
                            className={cn(micrField, "w-40")}
                            value={bookAccount}
                            maxLength={30}
                            onChange={e => setBookAccount(e.target.value)}
                        />
                    </Labelled>
                    <button
                        type="button"
                        data-testid="cheque-numbers-confirm"
                        disabled={busy || !startingNumber.trim() || !bookMicrOk}
                        onClick={() => {
                            setNumbersOpen(false);
                            onGenerateNumbers?.(startingNumber.trim(), bookMicrGiven
                                ? { routingNumber: bookRouting.trim(), accountNo: bookAccount.trim() }
                                : undefined);
                        }}
                        className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold bg-primary text-primary-foreground hover:bg-primary/90 cursor-pointer disabled:opacity-50"
                    >
                        <Hash size={12} /> {t("generateChequeNumbers")}
                    </button>
                </div>
            )}

            {!editable && onCombinedReceipt && cheques.some(receiptable) && (
                <div className="px-4 py-2 border-b border-border flex flex-wrap items-center gap-3 text-[11px]" data-testid="combined-receipt-bar">
                    <span className="text-muted">{tc("combinedReceiptHint")}</span>
                    <select
                        data-testid="combined-receipt-year"
                        aria-label={tc("selectYear")}
                        value={receiptYear}
                        onChange={e => pickYear(e.target.value)}
                        className="px-2 py-1.5 rounded-lg border border-border bg-surface text-[11px]"
                    >
                        <option value="">{tc("selectYear")}</option>
                        {yearOptions.map(y => <option key={y} value={String(y)}>{y}</option>)}
                    </select>
                    {overLimit && (
                        <span className="text-error" data-testid="combined-receipt-limit">
                            {tc("combinedReceiptLimit", { max: MAX_COMBINED_RECEIPTS })}
                        </span>
                    )}
                    <button
                        type="button"
                        data-testid="combined-receipt-download"
                        disabled={pickedIds.length === 0 || overLimit || combining}
                        onClick={() => { void combine(); }}
                        className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg font-semibold bg-primary text-primary-foreground hover:bg-primary/90 cursor-pointer disabled:opacity-50"
                    >
                        {combining ? <Loader2 size={12} className="animate-spin" /> : <Download size={12} />}
                        {tc("combinedReceipt", { count: pickedIds.length })}
                    </button>
                </div>
            )}

            {gridKeys && <PasteReport report={paste.report} onDismiss={paste.dismiss} onAddRows={addPastedRows} testId="cheque-grid-paste-report" />}
            {gridKeys && cheques.length > 0 && (
                <p className="px-4 py-1.5 text-[10.5px] text-muted border-b border-border" data-testid="cheque-grid-keys-hint">{tc("gridKeysHint")} · {t("mergeChequesHint")}</p>
            )}
            <div className="overflow-x-auto">
                <table className="w-full min-w-[960px]" onKeyDown={gridKeys?.onKeyDown} onPaste={gridKeys?.onPaste}
                    onInput={gridKeys ? paste.clearEdited : undefined} onChange={gridKeys ? paste.clearEdited : undefined}>
                    <thead>
                        <tr className="bg-input/50">
                            <th className={th}>{t("sno")}</th>
                            <th className={th}>{t("postingDate")}</th>
                            <th className={th}>{t("chequeNo")}</th>
                            <th className={th}>{t("chequeDate")}</th>
                            <th className={th}>{t("payeeBank")}</th>
                            <th className={th}>{t("debitAccount")}</th>
                            <th className={thNum}>{t("amount")}</th>
                            {showVat && <th className={thNum}>{t("vatColumn")}</th>}
                            <th className={th}>{t("narration")}</th>
                            <th className={th}>{t("chequeMode")}</th>
                            <th className={th}>{t("routingNo")}</th>
                            <th className={th}>{t("accountNo")}</th>
                            {!editable && <th className={th}>{tLedger("status")}</th>}
                            {showActions && <th className={th}>{t("actions")}</th>}
                        </tr>
                    </thead>
                    <tbody>
                        {cheques.map((c, i) => (
                            <tr key={c.id} data-testid={`cheque-row-${i}`} data-grid-row={i} className="border-t border-border hover:bg-input/20">
                                <td className={`${td} text-muted tabular-nums`}>
                                    {editable && mergeable(c) ? (
                                        <label className="inline-flex items-center gap-1.5 cursor-pointer">
                                            <input
                                                type="checkbox"
                                                data-testid={`cheque-select-${i}`}
                                                aria-label={t("selectChequeToMerge", { row: i + 1 })}
                                                checked={selected.has(c.id)}
                                                onChange={() => toggle(c.id)}
                                            />
                                            {c.seqNo ?? i + 1}
                                        </label>
                                    ) : receiptable(c) ? (
                                        <label className="inline-flex items-center gap-1.5 cursor-pointer">
                                            <input
                                                type="checkbox"
                                                data-testid={`cheque-receipt-select-${i}`}
                                                aria-label={tc("selectReceipt", { row: c.seqNo ?? i + 1 })}
                                                checked={receiptPicked.has(c.id)}
                                                onChange={() => togglePicked(c.id)}
                                            />
                                            {c.seqNo ?? i + 1}
                                        </label>
                                    ) : (
                                        c.seqNo ?? i + 1
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "postingDate")}`} data-grid-field="postingDate" data-paste-invalid={paste.isBad(i, "postingDate") || undefined}>
                                    {editable ? (
                                        <input
                                            type="date"
                                            aria-label={`${t("postingDate")} ${i + 1}`}
                                            className={field}
                                            value={(c.postingDate ?? "").slice(0, 10)}
                                            onChange={e => patch(c.id, { postingDate: e.target.value })}
                                        />
                                    ) : (
                                        fmtIsoDate(c.postingDate, locale)
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "chequeNumber")}`} data-grid-field="chequeNumber" data-paste-invalid={paste.isBad(i, "chequeNumber") || undefined}>
                                    <span className="flex items-center gap-1">
                                        {editable ? (
                                            <input
                                                aria-label={`${t("chequeNo")} ${i + 1}`}
                                                className={field}
                                                value={c.chequeNumber ?? ""}
                                                onChange={e => patch(c.id, { chequeNumber: e.target.value })}
                                            />
                                        ) : (
                                            c.chequeNumber || "—"
                                        )}
                                        {c.imageUrl && (
                                            // The scan attached to this cheque, streamed by the app (the blob itself is private).
                                            <ChequeScanLink chequeId={c.id} variant="icon" label={String(i + 1)} testId={`cheque-scan-link-${i}`} />
                                        )}
                                    </span>
                                </td>
                                <td className={`${td}${flag(i, "chequeDate")}`} data-grid-field="chequeDate" data-paste-invalid={paste.isBad(i, "chequeDate") || undefined}>
                                    {editable ? (
                                        <input
                                            type="date"
                                            aria-label={`${t("chequeDate")} ${i + 1}`}
                                            className={field}
                                            value={(c.chequeDate ?? "").slice(0, 10)}
                                            onChange={e => patch(c.id, { chequeDate: e.target.value })}
                                        />
                                    ) : (
                                        fmtIsoDate(c.chequeDate, locale)
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "payeeBank")}`} data-grid-field="payeeBank" data-paste-invalid={paste.isBad(i, "payeeBank") || undefined}>
                                    {editable ? (
                                        <input
                                            aria-label={`${t("payeeBank")} ${i + 1}`}
                                            className={field}
                                            value={c.payeeBank ?? ""}
                                            onChange={e => patch(c.id, { payeeBank: e.target.value })}
                                        />
                                    ) : (
                                        c.payeeBank || "—"
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "debitAccountId")}`} data-grid-field="debitAccountId" data-paste-invalid={paste.isBad(i, "debitAccountId") || undefined}>
                                    {editable ? (
                                        <SettlementAccountPicker
                                            value={c.debitAccountId}
                                            onChange={id => { patch(c.id, { debitAccountId: id }); paste.clear(i, "debitAccountId"); }}
                                            propertyId={propertyId}
                                            placeholder={t("debitAccount")}
                                        />
                                    ) : (
                                        c.debitAccountName || "—"
                                    )}
                                </td>
                                <td className={`${tdNum}${flag(i, "amount")}`} data-grid-field="amount" data-paste-invalid={paste.isBad(i, "amount") || undefined}>
                                    {editable ? (
                                        <NumberInput
                                            aria-label={`${t("amount")} ${i + 1}`}
                                            money
                                            className={numField}
                                            value={c.amount}
                                            // A new amount clears the row's VAT, so the
                                            // server re-spreads it pro rata on save.
                                            onChange={v => patch(c.id, { amount: v, vatAmount: null })}
                                        />
                                    ) : (
                                        fmtAmount(c.amount || 0)
                                    )}
                                </td>
                                {showVat && (
                                    <td className={`${tdNum}${flag(i, "vatAmount")}`} data-testid={`cheque-vat-${i}`} data-grid-field="vatAmount" data-paste-invalid={paste.isBad(i, "vatAmount") || undefined}>
                                        {editable && c.status === "DRAFT" ? (
                                            <NumberInput
                                                // Remounted when the row flips between "auto" and a
                                                // figure, so an explicit 0 shows as 0 and "auto" as blank.
                                                key={`${c.id}-${c.vatAmount == null ? "auto" : "set"}`}
                                                aria-label={`${t("vatColumn")} ${i + 1}`}
                                                money={{ allowZero: true }}
                                                className={numField}
                                                placeholder={t("vatAuto")}
                                                showZero={c.vatAmount != null}
                                                value={c.vatAmount ?? 0}
                                                onChange={(v, meta) => {
                                                    // Batch 4 review #1: a refused entry in an "auto" cell reports 0;
                                                    // taking it would flip the key, remount the field and lose the
                                                    // refusal — the grid would save an explicit VAT of 0. The cell
                                                    // stays auto and invalid, so the save gate still sees it.
                                                    if (meta?.invalid && c.vatAmount == null) return;
                                                    patch(c.id, { vatAmount: v });
                                                }}
                                            />
                                        ) : c.vatAmount === null || c.vatAmount === undefined ? (
                                            <span className="text-muted">{t("vatAuto")}</span>
                                        ) : (
                                            fmtAmount(c.vatAmount)
                                        )}
                                    </td>
                                )}
                                <td className={`${td}${flag(i, "narration")}`} data-grid-field="narration" data-paste-invalid={paste.isBad(i, "narration") || undefined}>
                                    {editable ? (
                                        <input
                                            aria-label={`${t("narration")} ${i + 1}`}
                                            className={field}
                                            value={c.narration ?? ""}
                                            onChange={e => patch(c.id, { narration: e.target.value })}
                                        />
                                    ) : (
                                        <span className="text-muted">{c.narration || "—"}</span>
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "mode")}`} data-grid-field="mode" data-paste-invalid={paste.isBad(i, "mode") || undefined}>
                                    {editable ? (
                                        <select
                                            aria-label={`${t("chequeMode")} ${i + 1}`}
                                            className={field}
                                            value={c.mode}
                                            onChange={e => patch(c.id, { mode: e.target.value as ChequeMode })}
                                        >
                                            {TYPEABLE_MODES.map(m => (
                                                <option key={m} value={m}>
                                                    {t(`mode.${m}`)}
                                                </option>
                                            ))}
                                        </select>
                                    ) : (
                                        t(`mode.${c.mode}`)
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "routingNumber")}`} data-grid-field="routingNumber" data-paste-invalid={paste.isBad(i, "routingNumber") || undefined}>
                                    {editable && c.mode === "PDC" ? (
                                        <span className="flex items-center gap-1">
                                            <input
                                                dir="ltr"
                                                inputMode="numeric"
                                                maxLength={11}
                                                data-testid={`cheque-routing-${i}`}
                                                aria-label={`${t("routingNo")} ${i + 1}`}
                                                aria-invalid={!routingIsValid(c.routingNumber) || undefined}
                                                placeholder={t("micrRequired")}
                                                className={cn(micrField, "w-28", !routingIsValid(c.routingNumber) && "border-error")}
                                                value={c.routingNumber ?? ""}
                                                onChange={e => patch(c.id, { routingNumber: e.target.value })}
                                            />
                                            {i > 0 && !c.routingNumber && !c.draweeAccountNo
                                                && cheques.slice(0, i).some(p => p.mode === "PDC" && p.routingNumber && p.draweeAccountNo) && (
                                                <button
                                                    type="button"
                                                    data-testid={`cheque-micr-copy-${i}`}
                                                    title={t("micrSameAsAbove")}
                                                    aria-label={`${t("micrSameAsAbove")} ${i + 1}`}
                                                    onClick={() => copyMicrFromAbove(i)}
                                                    className="p-1 rounded text-muted hover:text-foreground hover:bg-input cursor-pointer"
                                                >
                                                    <ArrowDownToLine size={11} />
                                                </button>
                                            )}
                                        </span>
                                    ) : (
                                        <bdi dir="ltr" className="font-mono" data-testid={`cheque-routing-view-${i}`}>{c.routingNumber || "—"}</bdi>
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "draweeAccountNo")}`} data-grid-field="draweeAccountNo" data-paste-invalid={paste.isBad(i, "draweeAccountNo") || undefined}>
                                    {editable && c.mode === "PDC" ? (
                                        <input
                                            dir="ltr"
                                            inputMode="numeric"
                                            maxLength={30}
                                            data-testid={`cheque-account-${i}`}
                                            aria-label={`${t("accountNo")} ${i + 1}`}
                                            aria-invalid={!accountIsValid(c.draweeAccountNo) || undefined}
                                            placeholder={t("micrRequired")}
                                            className={cn(micrField, "w-36", !accountIsValid(c.draweeAccountNo) && "border-error")}
                                            value={c.draweeAccountNo ?? ""}
                                            onChange={e => patch(c.id, { draweeAccountNo: e.target.value })}
                                        />
                                    ) : (
                                        <bdi dir="ltr" className="font-mono" data-testid={`cheque-account-view-${i}`}>{c.draweeAccountNo || "—"}</bdi>
                                    )}
                                </td>
                                {!editable && (
                                    <td className={td}>
                                        <span
                                            data-testid={`cheque-status-${i}`}
                                            className={cn("px-2 py-0.5 rounded-md text-[9px] font-semibold", STATUS_COLORS[c.status])}
                                        >
                                            {tc(`status.${c.status}`)}
                                        </span>
                                        {c.ledgerSettled && (
                                            <span className="ms-1 text-[9px] text-muted" data-testid={`cheque-ledger-settled-${i}`}>
                                                {tc("ledgerSettled")}
                                            </span>
                                        )}
                                        {c.settledBeforeAcquisition && (
                                            <span className="ms-1 text-[9px] text-muted" data-testid={`cheque-settled-before-acquisition-${i}`}>
                                                {tc("settledBeforeAcquisition")}
                                            </span>
                                        )}
                                        {c.micrMissing && (
                                            <span className="ms-1 text-[9px] text-warning" data-testid={`cheque-micr-missing-${i}`}>
                                                {tc("micrMissing")}
                                            </span>
                                        )}
                                        {c.payeeCheck === "MISMATCH" && (
                                            <span className="block mt-1 text-[9px] text-red-700" data-testid={`cheque-payee-mismatch-${i}`}>
                                                <span className="font-semibold">{tc("payeeMismatch")}</span>
                                                {c.payeeName && <>: <bdi>{c.payeeName}</bdi></>}
                                                {c.payeeMismatchConfirmedAt && (
                                                    <span className="block text-muted">
                                                        {tc("payeeMismatchConfirmedBy", {
                                                            name: c.payeeMismatchConfirmedByName ?? "—",
                                                            date: formatDate(c.payeeMismatchConfirmedAt),
                                                        })}
                                                    </span>
                                                )}
                                            </span>
                                        )}
                                    </td>
                                )}
                                {showActions && (
                                    <td className={td}>
                                        <div className="flex items-center gap-1.5">
                                            {actionsOf(c).map(a => {
                                                // PR #397 R1-P3-1: Replace waits while a write-off of the row awaits approval.
                                                const held = a === "replace" && !!c.writeOffPending;
                                                return (
                                                    <button
                                                        key={a}
                                                        type="button"
                                                        // Owner 1 Dec 2026: a cheque may be banked before its date.
                                                        disabled={held}
                                                        title={held ? tc("writeOffPending") : undefined}
                                                        data-testid={`cheque-action-${a}-${i}`}
                                                        onClick={() => onRowAction?.(c, a)}
                                                        className="px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                                                    >
                                                        {tc(a)}
                                                    </button>
                                                );
                                            })}
                                            {c.writeOffPending && actionsOf(c).includes("replace") && (
                                                <span className="text-[10px] text-warning whitespace-nowrap" data-testid={`cheque-write-off-pending-${i}`}>
                                                    {tc("writeOffPending")}
                                                </span>
                                            )}
                                            {onScanRow && c.mode === "PDC" && actionsOf(c).includes("details") && (
                                                <button
                                                    type="button"
                                                    data-testid={`cheque-action-scan-${i}`}
                                                    onClick={() => onScanRow(c)}
                                                    className="inline-flex items-center gap-1 px-2 py-1 rounded-md text-[10px] font-bold bg-input text-foreground hover:bg-border transition-colors cursor-pointer whitespace-nowrap"
                                                >
                                                    {/* Tutorial 15: a row with a scan offers to replace it (the icon by the number opens it). */}
                                                    <Camera size={10} /> {c.imageUrl ? tc("replaceScan") : t("attachScan")}
                                                </button>
                                            )}
                                        </div>
                                    </td>
                                )}
                            </tr>
                        ))}
                        {cheques.length === 0 && (
                            <tr>
                                <td className={`${td} text-muted text-center py-6`} colSpan={cols}>
                                    {t("noCheques")}
                                </td>
                            </tr>
                        )}
                    </tbody>
                    <tfoot>
                        <tr className="bg-input/40 font-semibold border-t-2 border-border">
                            <td className={td} colSpan={6}>
                                {t("chequeTotal")}
                                {excluded > 0 && (
                                    <span className="block text-[10px] font-normal text-muted" data-testid="cheque-grid-excluded">
                                        {t("chequeTotalExcludes", { count: excluded })}
                                    </span>
                                )}
                                {leftAmount > 0 && (
                                    <span className="block text-[10px] font-normal text-muted" data-testid="cheque-grid-contract-net">
                                        {t("contractNetOf", { amount: fmtAmount(leftAmount) })}
                                    </span>
                                )}
                            </td>
                            <td className={tdNum} data-testid="cheque-grid-total">{fmtAmount(total)}</td>
                            {showVat && (
                                <td className={tdNum} data-testid="cheque-grid-vat-total">{fmtAmount(vatTotal)}</td>
                            )}
                            <td className={td} colSpan={cols - 7 - (showVat ? 1 : 0)} />
                        </tr>
                        {contractEnded ? (
                        <tr className="border-t border-border bg-input/40">
                            <td className={`${td} text-muted`} colSpan={cols}>
                                <span data-testid="cheque-grid-match" data-match="ended" className="inline-flex items-center gap-1.5">
                                    {t("chequesContractEnded")}
                                </span>
                            </td>
                        </tr>
                        ) : (
                        <tr className={cn("font-bold border-t border-border", matches ? "bg-success/10" : "bg-error/10")}>
                            <td className={`${td} ${matches ? "text-success" : "text-error"}`} colSpan={cols}>
                                <span
                                    data-testid="cheque-grid-match"
                                    data-match={matches ? "true" : "false"}
                                    className="inline-flex items-center gap-1.5"
                                >
                                    {matches ? <CheckCircle2 size={13} /> : <TriangleAlert size={13} />}
                                    {matches
                                        ? t("chequesMatch", { contract: fmtAmount(contractNet) })
                                        : t("chequesMustEqual", {
                                              cheques: fmtAmount(total),
                                              contract: fmtAmount(contractNet),
                                          })}
                                </span>
                            </td>
                        </tr>
                        )}
                        {/* A legacy lease declared its VAT on the contract date, so its
                            posted rows carry none — no footer to argue with it. */}
                        {showVat && (editable || vatTotal > 0) && (
                            <tr
                                className={cn(
                                    "font-bold border-t border-border",
                                    vatPending ? "bg-input/40" : vatMatches ? "bg-success/10" : "bg-error/10",
                                )}
                            >
                                <td
                                    className={`${td} ${vatPending ? "text-muted" : vatMatches ? "text-success" : "text-error"}`}
                                    colSpan={cols}
                                >
                                    <span
                                        data-testid="cheque-grid-vat-match"
                                        data-match={vatPending ? "pending" : vatMatches ? "true" : "false"}
                                        className="inline-flex items-center gap-1.5"
                                    >
                                        {vatPending ? null : vatMatches ? <CheckCircle2 size={13} /> : <TriangleAlert size={13} />}
                                        {vatPending
                                            ? t("vatPendingAllocation", { contract: fmtAmount(contractVatNet) })
                                            : t(vatMatches ? "vatMatches" : "vatMustEqual", {
                                                  rows: fmtAmount(vatTotal),
                                                  contract: fmtAmount(contractVatNet),
                                              })}
                                    </span>
                                    {/* The lines changed under a grid whose rows kept their
                                        old VAT: rather than retyping every row, hand them
                                        all back to the server's default, which spreads the
                                        contract's VAT again when the grid is saved (PR #348
                                        review P3-8). */}
                                    {editable && onChange && !vatPending && !vatMatches && (
                                        <button
                                            type="button"
                                            data-testid="cheque-grid-vat-respread"
                                            className="ms-3 underline font-semibold"
                                            onClick={() => onChange(cheques.map(c => ({ ...c, vatAmount: null })))}
                                        >
                                            {t("vatRespread")}
                                        </button>
                                    )}
                                </td>
                            </tr>
                        )}
                    </tfoot>
                </table>
            </div>
        </div>
    );
}

function Labelled({ label, children }: { label: string; children: React.ReactNode }) {
    return (
        <div>
            <span className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1">{label}</span>
            {children}
        </div>
    );
}

/**
 * Whether the grid as it stands can be saved — the client mirror of what
 * `ChequeRowRules.validateGrid` will check, so the Save button on the wizard
 * and on the lease page is dead for exactly the rows the server refuses.
 */
export function draftRowsAreValid(cheques: Cheque[]): boolean {
    return chequeRowsAreValid(toChequeRows(cheques));
}

/** The wire shape of the grid as it stands, for `PUT /leases/{id}/cheques`. */
export function toChequeRows(cheques: Cheque[]): ChequeRowInput[] {
    return cheques.map(c => ({
        // A row added on the grid (e.g. from a paste) has no server id yet; the save creates it.
        id: c.id.startsWith(NEW_ROW_PREFIX) ? null : c.id,
        seqNo: c.seqNo,
        postingDate: c.postingDate || null,
        chequeNumber: c.chequeNumber || null,
        chequeDate: c.chequeDate || null,
        payeeBank: c.payeeBank || null,
        payerName: c.payerName || null,
        debitAccountId: c.debitAccountId,
        amount: c.amount || 0,
        narration: c.narration || null,
        mode: c.mode,
        // Null asks the server for the pro-rata default (spec 2026-09-24 §1).
        vatAmount: c.vatAmount ?? null,
        rowKind: c.rowKind ?? null,
        // Changeset 210: "" clears, null leaves; a cash or transfer row carries no MICR line.
        routingNumber: c.mode === "PDC" ? c.routingNumber ?? null : null,
        draweeAccountNo: c.draweeAccountNo ?? null,
    }));
}
