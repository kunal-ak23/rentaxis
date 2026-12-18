"use client";

import { Fragment, useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { CheckCircle, FileText, Loader2, Paperclip, Plus, Trash2, Upload } from "lucide-react";
import { Link } from "@/i18n/routing";
import AccountPicker, { loadAccounts } from "@/components/finance/AccountPicker";
import VoucherPrintMenu from "@/components/finance/VoucherPrintMenu";
import SettlementAccountPicker from "@/components/finance/SettlementAccountPicker";
import VendorPaymentPanel from "@/components/finance/VendorPaymentPanel";
import RefundPaymentAccountPicker from "@/components/finance/RefundPaymentAccountPicker";
import { UnitPicker } from "@/components/pickers/UnitPicker";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { ApiError } from "@/lib/api/facilities";
import { fmtAmount, ledgerApi, type Account } from "@/lib/api/ledger";
import { formatDate } from "@/lib/format";
import {
    grossTotalOf, netTotalOf, vatOf, vatTotalOf, voucherApi,
    type EditableVoucherType, type PaymentMethod, type Settlement, type VoucherAttachment, type VoucherDetail,
    type SplitMode, type VoucherAllocationInput, type VoucherInput, type VoucherLineInput, type VoucherStatus,
} from "@/lib/api/vouchers";
import { autoAllocate, daysOverdueAsOf, dueDateFrom, payablesApi, type Allocation, type OpenItem } from "@/lib/api/payables";
import {
    ALLOWED_VAT_RATES, ATTACHMENT_ACCEPT, attachmentRefusal, canAmendVoucher,
    canEditVoucher, canManageAttachments, canVoidVoucher, commonShares, draftRefusal, isDateLocked, lineAccountTypes,
    vatAllowedOn, type DraftRefusalResult,
} from "@/lib/voucherRules";
import { useStatementCoverGuard } from "@/lib/statementCoverGuard";
import { useUnsavedChangesWarning } from "@/hooks/useUnsavedChangesWarning";
import { StatementCoverNotice } from "@/components/finance/StatementCoverNotice";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import { defaultExpenseFor } from "@/lib/api/purchaseInvoiceBatch";
import { moneyInputError, parseMoneyInput } from "@/lib/money";
import { MoneyFieldError } from "@/components/ui/NumberInput";
import { isBeyondManualPostingWindow, maxManualPostingDateIso, businessTodayIso } from "@/lib/businessDate";
import { allocateOldestFirst, paymentOrder, tickedTotal } from "@/lib/finance/vendorPayment";

/**
 * One form for both voucher documents (spec §10.1, §11): a Purchase/Service
 * Invoice (PISR) and a Bank/Cash Payment Voucher (BPV). They share a header, a
 * line grid, a live totals footer and a paperwork panel, and differ in exactly
 * the places the server treats them differently — which is the argument for one
 * component rather than two that drift.
 *
 * **VAT.** PISR lines carry a rate; the preview beside each line and the footer
 * total come from `vatOf`/`vatTotalOf`, which mirror `VoucherMath` to the fil:
 * HALF_UP per line, then summed. A BPV renders no VAT column at all, because
 * `VoucherService.BPV_VAT_REFUSAL` refuses any rate on a payment line, and a
 * field whose only legal value is zero is not a field.
 *
 * **What it refuses to offer.** Every gate here comes from `lib/voucherRules.ts`,
 * which names the Java it mirrors. Post is disabled — with the reason on screen
 * and announced through `aria-describedby`, not hidden in a tooltip — whenever
 * `draftRefusal` or the period lock says the server would refuse.
 *
 * **Amend mode.** A posted voucher opens read-only, but Amend does not merely
 * ask for a date and a reason: it puts the document back into an editable state
 * with the draft-time gates and the live VAT preview intact, because
 * `VoucherService.amend` exists to "post a fresh voucher carrying the CORRECTED
 * figures". Without that, the replacement submitted would be byte-for-byte the
 * original and the screen would report success — the worst of both. Post
 * amendment stays disabled until something has actually changed, Cancel
 * amendment restores the posted values, and the reversal date is checked against
 * the period lock inside the dialog that collects it. A reversed voucher is
 * read-only with nothing.
 *
 * **One load.** The voucher, the vendors, the properties and the fiscal
 * settings are fetched once on mount. The plan 3 walkthrough lost an
 * accountant's typed deductions to a second load landing on a live form
 * (commit a2bbd01f); `loadedFor` below makes that impossible here.
 */

type DraftLine = {
    /** Stable across reorder and removal — index would re-key the row being deleted. */
    key: string;
    accountId: string | null;
    description: string;
    /** Kept as typed text so a half-entered "1." is not rewritten under the cursor. */
    amount: string;
    vatRate: string;
    /**
     * The line's OWN dimensions, not the header's.
     *
     * `VoucherLineInputDTO` carries both, and `VoucherService.apply` writes them
     * onto the journal line — they are what put a maintenance invoice on one
     * building's ledger rather than across the portfolio. A one-invoice,
     * two-property bill is ordinary, so these belong per row. Empty string means
     * "not set"; the server then falls back to the header
     * (`apply`: `li.propertyId() == null ? in.propertyId() : li.propertyId()`).
     */
    propertyId: string;
    unitId: string;
    /** "Shared / head office" chosen in the property picker (finance-ops spec §1). */
    shared: boolean;
    /**
     * AP item 2: "Common" chosen in the property picker (PISR only). The line names
     * no property; its net amount is spread over `splits`, in equal shares or by
     * the amounts typed (the last property takes the remainder).
     */
    common: boolean;
    splitMode: SplitMode;
    /** `amount` is typed text, read in AMOUNT mode for every property but the last. */
    splits: DraftSplit[];
};

type DraftSplit = { key: string; propertyId: string; amount: string };

/** The property picker's value for "Shared / head office"; never sent as an id. */
const SHARED = "__shared__";
/** The property picker's value for "Common" (spread over several properties); never sent as an id. */
const COMMON = "__common__";

let splitKeySeq = 0;
const newSplit = (propertyId = "", amount = ""): DraftSplit => ({ key: `p${++splitKeySeq}`, propertyId, amount });

type VendorRow = {
    id: string;
    nameEn: string;
    nameAr: string | null;
    active: boolean;
    /** Finance-ops spec §2: a PISR with input VAT needs it. */
    trn?: string | null;
    /** Days from the supplier's invoice date to the due date. */
    paymentTermsDays?: number | null;
    payableAccount: { id: string; code: string; name: string } | null;
};

/** Allocate-panel key for one open item: a PISR by voucher id, an opening item by its own. */
const itemKey = (i: Pick<OpenItem, "kind" | "id">) => `${i.kind}:${i.id}`;

/** Spelled out so the i18n dead-key test can see every label this renders. */
const SETTLEMENT_LABEL = {
    OPEN: "settlement.OPEN",
    PART_PAID: "settlement.PART_PAID",
    PAID: "settlement.PAID",
} as const;

const SETTLEMENT_CLASS: Record<string, string> = {
    OPEN: "bg-warning/10 text-warning border-warning/30",
    PART_PAID: "bg-primary/10 text-primary border-primary/30",
    PAID: "bg-success/10 text-success border-success/30",
};

let lineKeySeq = 0;
/** A new row starts on the header's property, which is the common case for a single-site invoice. */
const newLine = (propertyId = ""): DraftLine => ({
    key: `l${++lineKeySeq}`,
    accountId: null,
    description: "",
    amount: "",
    vatRate: "0",
    propertyId,
    unitId: "",
    shared: false,
    common: false,
    splitMode: "EQUAL",
    splits: [],
});

/**
 * A Common line's properties as `VoucherLineInputDTO.splits` takes them: in
 * AMOUNT mode every amount but the last, which the server makes the remainder;
 * in EQUAL mode no amounts at all.
 */
function splitsInput(mode: SplitMode, splits: { propertyId: string; amount: number | null }[]) {
    return splits.map((sp, i) => ({
        propertyId: sp.propertyId,
        amount: mode === "AMOUNT" && i < splits.length - 1 ? sp.amount : null,
    }));
}

const draftSplits = (l: DraftLine) =>
    splitsInput(l.splitMode, l.splits.map(sp => ({ propertyId: sp.propertyId, amount: moneyNum(sp.amount) })));

/** Break-it R3 money3 N4: the business (Dubai) date, not the browser's. */
function todayIso(): string {
    return businessTodayIso();
}

/** "" and "abc" are 0, so an empty line reads as incomplete rather than as NaN. */
function num(s: string): number {
    const n = Number.parseFloat(s);
    return Number.isFinite(n) ? n : 0;
}

/**
 * Break-it round 1 (money) F1: an amount through the shared money parse.
 * `parseFloat` read "1,000" as 1 and passed 1000.555 on to be rounded; a refused
 * or blank amount is 0 here (so the line reads as incomplete) and the field says why.
 */
function moneyNum(s: string): number {
    const r = parseMoneyInput(s);
    return r.ok ? r.value ?? 0 : 0;
}

/** The refusal to show under a money field, or null (a blank field is incomplete, not wrong). */
function moneyErr(s: string) {
    return s.trim() === "" ? null : moneyInputError(s);
}

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs text-foreground focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200 disabled:opacity-60 disabled:cursor-not-allowed";
const fieldLabel = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";
const th = "text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider";
const td = "px-4 py-2 text-xs";

/** One stable id so the disabled Post button can point `aria-describedby` at its reason. */
const BLOCKER_ID = "voucher-blocker-reason";

const STATUS_CLASS: Record<VoucherStatus, string> = {
    DRAFT: "bg-input text-muted border-border",
    POSTED: "bg-success/10 text-success border-success/30",
    REVERSED: "bg-warning/10 text-warning border-warning/30",
    // F14-42: void reuses REVERSED's styling — both are a posted document
    // undone after the fact, just without a replacement.
    VOID: "bg-warning/10 text-warning border-warning/30",
};

export default function VoucherForm({
    type,
    voucherId,
    refundPrefill,
    onPosted,
    onDeleted,
}: {
    type: EditableVoucherType;
    /** An existing voucher to open: a draft to finish, or a posted one to read and amend. */
    voucherId?: string;
    /**
     * F14-36: "Pay refund" opened this BPV fresh for one settlement's deposit
     * refund. Only meaningful with no `voucherId` — a loaded voucher's own
     * `refundSettlementId` (on `posted`) is what drives refund mode once it
     * exists on the server.
     */
    refundPrefill?: {
        settlementId: string;
        renterName: string;
        unitLabel: string;
        amount: number;
        /** Review 2 LOW 6: the settlement page's "pay it anyway" tick while the renter still owes. */
        acknowledgeOwed?: boolean;
    } | null;
    onPosted?: (v: VoucherDetail) => void;
    /**
     * Its own callback rather than `onPosted(null as VoucherDetail)`: a deleted
     * draft is not a posted voucher, and force-casting an empty object through
     * `VoucherDetail` hands any future consumer garbage with no type error.
     */
    onDeleted?: () => void;
}) {
    const t = useTranslations("Vouchers");
    const locale = useLocale();
    const tm = useTranslations("MoneyInput");
    const tLedger = useTranslations("Ledger");
    const tCommon = useTranslations("Common");

    const withVat = vatAllowedOn(type);
    const properties = useNameLookup("properties");
    // F14-40: PCN (a supplier credit note) is line-shaped like a PISR — vendor,
    // invoice/credit-note number, VAT, expense/asset lines, no payment account
    // or supplier/due dates — but settles against the vendor's open invoices
    // through the same Allocate panel a BPV uses.
    const isExpenseLike = type === "PISR" || type === "PCN";
    const hasAllocationPanel = type === "BPV" || type === "PCN";
    const [refundPayableAccountId, setRefundPayableAccountId] = useState<string | null>(null);
    const [refundPayableAccountName, setRefundPayableAccountName] = useState<string | null>(null);

    const [docDate, setDocDate] = useState(todayIso);
    const [vendorId, setVendorId] = useState("");
    const [vendors, setVendors] = useState<VendorRow[]>([]);
    const [invoiceNumber, setInvoiceNumber] = useState("");
    const [narration, setNarration] = useState("");
    const [propertyId, setPropertyId] = useState("");
    const [paymentAccountId, setPaymentAccountId] = useState<string | null>(null);
    const [chequeNumber, setChequeNumber] = useState("");
    /** 16 Dec meeting: a cheque is dated today unless typed — it follows the voucher date, itself today by default. */
    const [chequeDate, setChequeDate] = useState(todayIso);
    const [chequeTouched, setChequeTouched] = useState(false);
    /** PISR (spec §2): the supplier's own date, and the due date it defaults from. */
    const [supplierInvoiceDate, setSupplierInvoiceDate] = useState("");
    /** Typed by hand: the supplier date then stops following the posting date (review P1-1). */
    const [supplierTouched, setSupplierTouched] = useState(false);
    /**
     * Chosen by hand. Until then a purchase invoice's header property is derived
     * from its lines — the one property they all name, or none — as the server
     * derives it, and re-derived whenever the lines change (review P3-6).
     */
    const [headerTouched, setHeaderTouched] = useState(false);
    const [dueDate, setDueDate] = useState("");
    /** Typed by hand: the due date then stops following the supplier date and terms. */
    const [dueTouched, setDueTouched] = useState(false);
    /** BPV (spec §2, S14). */
    const [paymentMethod, setPaymentMethod] = useState<PaymentMethod>("TRANSFER");
    const [paymentReference, setPaymentReference] = useState("");
    const [settlement, setSettlement] = useState<Settlement | null>(null);
    /** The posted voucher this invoice number would duplicate, from the inline check. */
    const [duplicateOf, setDuplicateOf] = useState<string | null>(null);
    /** AP item 1: the date and gross of the invoice already booked under this number. */
    const [duplicateInfo, setDuplicateInfo] = useState<{ date: string | null; amount: number | null }>({ date: null, amount: null });
    /** BPV Allocate panel: the vendor's invoices and what this payment puts on each, as typed. */
    const [openItems, setOpenItems] = useState<OpenItem[]>([]);
    const [allocate, setAllocate] = useState<Record<string, string>>({});
    /** Live allocations of the loaded (posted) voucher: the amend warning and the panel's add-back. */
    const [ownAllocations, setOwnAllocations] = useState<Allocation[]>([]);
    /** Bumped after a manual release, to re-read the allocations and the settlement. */
    const [allocationsVersion, setAllocationsVersion] = useState(0);
    /** The allocation being released and the reason being typed for it. */
    const [releasing, setReleasing] = useState<{ id: string; reason: string } | null>(null);
    const [lines, setLines] = useState<DraftLine[]>(() => [newLine()]);
    /**
     * Vendor-first payment (16 Dec meeting). A BPV naming a vendor has no line
     * grid: its one line is the vendor's payable, debited for the amount paid,
     * and the accountant ticks the invoices it pays. `manualLines` is the old
     * free-form grid, kept for a payment with lines of its own (bank charges, a
     * loaded voucher that is not one payable line). A loaded voucher starts in it
     * until the vendor list says whether its line is the vendor's payable.
     */
    const [manualLines, setManualLines] = useState(!!voucherId);
    /** The open items ticked for payment, by panel key. */
    const [ticked, setTicked] = useState<string[]>([]);
    /**
     * Allocations taken as they are rather than worked out from the ticks: an
     * amendment starts from what the payment settles today. Any tick or amount
     * change drops it.
     */
    const [allocOverride, setAllocOverride] = useState<Record<string, number> | null>(null);
    /**
     * The amount paid was typed by hand. Ticks then only re-allocate it; they
     * fill it only on a fresh payment whose amount nobody has typed (review r1).
     */
    const [amountTouched, setAmountTouched] = useState(false);
    const [attachments, setAttachments] = useState<VoucherAttachment[]>([]);

    const [savedId, setSavedId] = useState<string | undefined>(voucherId);
    // Workspace tabs Phase 0: any typing since the last load or save, so a reload or a
    // closed browser tab asks first. Set by the form's own input events, cleared by
    // applyDetail (load, save, post) and by delete.
    const [edited, setEdited] = useState(false);
    useUnsavedChangesWarning(edited);
    const [amendedFromId, setAmendedFromId] = useState<string | null>(null);
    const [amendedFromNumber, setAmendedFromNumber] = useState<string | null>(null);
    const [status, setStatus] = useState<VoucherStatus>("DRAFT");
    const [voucherNumber, setVoucherNumber] = useState<string | null>(null);
    const [journalId, setJournalId] = useState<string | null>(null);
    const [postedNumber, setPostedNumber] = useState<string | null>(null);

    const [booksLockedThrough, setBooksLockedThrough] = useState<string | null>(null);
    const [busy, setBusy] = useState(false);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [formError, setFormError] = useState<string | null>(null);
    const [attachmentError, setAttachmentError] = useState<string | null>(null);
    const [confirm, setConfirm] = useState<"post" | "delete" | "amend" | "void" | null>(null);
    const [amendDate, setAmendDate] = useState(todayIso);
    const [amendReason, setAmendReason] = useState("");
    // F14-20: bank.statementCovers, on post and amend.
    const statementCover = useStatementCoverGuard(tCommon);
    // F14-42: voucher.cashNegative — a BPV paid from a CASH leaf that would go
    // negative. The server's own sentence is the notice; ticking "Post anyway"
    // resends with allowNegativeCash.
    const [cashNegativeNotice, setCashNegativeNotice] = useState<string | null>(null);
    const [allowNegativeCash, setAllowNegativeCash] = useState(false);
    // F14-42: void a POSTED voucher.
    const [voidDate, setVoidDate] = useState(todayIso);
    const [voidReason, setVoidReason] = useState("");
    /** True from the moment Amend is clicked until it is posted or cancelled. */
    const [amending, setAmending] = useState(false);
    /** The posted document as loaded, so Cancel amendment can put it back verbatim. */
    const [posted, setPosted] = useState<VoucherDetail | null>(null);
    // F14-36: a BPV paying out a deposit refund — no vendor, one locked line
    // on "Refunds payable – renters", a restricted payment-account picker.
    const isRefund = !!refundPrefill || !!posted?.refundSettlementId;
    /** The chart by id — the second layer behind the pickers' own filters. */
    const [accounts, setAccounts] = useState<Record<string, Account>>({});

    /**
     * The id this form has already loaded. A ref, not state: it must be written
     * before the effect body can run a second time, and a re-render triggered by
     * anything else (a keystroke, the vendor list landing) must never re-enter
     * the fetch and overwrite lines the accountant is in the middle of typing.
     */
    const loadedFor = useRef<string | null>(null);

    // ---- one load, on mount ----

    useEffect(() => {
        let alive = true;
        // Vendors carry their payable account, which the payable-line rules need;
        // the vendors page reads the same unpaginated list.
        //
        // A failed load used to be swallowed into `[]` here (`r.ok ? r.json() :
        // []`), which is indistinguishable from "this tenant has no vendors" — an
        // ACCOUNTANT hitting the S1 403 (VendorController used to be SA/TA only)
        // saw an empty, unexplained dropdown and could not tell whether to type a
        // vendor name or give up. Surface it like every other load on this form.
        fetch("/api/proxy/v1/vendors")
            .then(r => {
                if (!r.ok) throw new ApiError(r.status, tCommon("loadFailed"));
                return r.json();
            })
            .then((rows: VendorRow[]) => alive && setVendors(Array.isArray(rows) ? rows : []))
            .catch(e => alive && setLoadError(e instanceof ApiError ? e.message : tCommon("loadFailed")));
        ledgerApi.fiscal
            .get()
            .then(f => alive && setBooksLockedThrough(f.booksLockedThrough))
            .catch(() => {});
        // Shares AccountPicker's module-level cache, so this costs no extra GET.
        loadAccounts()
            .then(rows => alive && setAccounts(Object.fromEntries(rows.map(a => [a.id, a]))))
            .catch(() => {});
        return () => {
            alive = false;
        };
    }, []);

    // F14-36: resolve "Refunds payable – renters" (RENTER_REFUND_PAYABLE) from
    // the tenant's default-account mappings — the same lookup the rest of the
    // finance UI uses — and, for a brand-new refund draft, prefill the one
    // locked line, the amount and the narration once.
    useEffect(() => {
        let alive = true;
        ledgerApi.defaults
            .get()
            .then(rows => {
                if (!alive) return;
                const row = rows.find(r => r.role === "RENTER_REFUND_PAYABLE");
                setRefundPayableAccountId(row?.accountId ?? null);
                setRefundPayableAccountName(row?.accountName ?? null);
                if (refundPrefill && row?.accountId && !savedId) {
                    setLines([{ ...newLine(), accountId: row.accountId, amount: String(refundPrefill.amount) }]);
                    setNarration(`Deposit refund – ${refundPrefill.renterName} – ${refundPrefill.unitLabel}`);
                }
            })
            .catch(() => {});
        return () => {
            alive = false;
        };
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [refundPrefill?.settlementId]);

    const applyDetail = useCallback((v: VoucherDetail) => {
        setEdited(false);
        setDocDate(v.docDate);
        setVendorId(v.vendorId ?? "");
        setInvoiceNumber(v.invoiceNumber ?? "");
        setNarration(v.narration ?? "");
        setPropertyId(v.propertyId ?? "");
        setPaymentAccountId(v.paymentAccountId);
        setChequeNumber(v.chequeNumber ?? "");
        setChequeDate(v.chequeDate ?? "");
        setChequeTouched(!!v.chequeDate);
        setAllocOverride(null);
        setSupplierInvoiceDate(v.supplierInvoiceDate ?? v.docDate);
        setSupplierTouched(!!v.supplierInvoiceDate && v.supplierInvoiceDate !== v.docDate);
        {
            const props = v.lines.map(l => l.propertyId ?? "");
            const common = props.length > 0 && props.every(x => x && x === props[0]) ? props[0] : "";
            // A header equal to what the lines derive is the derived one, not a choice.
            setHeaderTouched(!(v.docType === "PISR" && (v.propertyId ?? "") === common));
        }
        setDueDate(v.dueDate ?? "");
        // A saved due date, or any posted document, keeps its own: only a fresh
        // draft follows the supplier date and the vendor's terms.
        setDueTouched(!!v.dueDate || v.status !== "DRAFT");
        setPaymentMethod(v.paymentMethod ?? (v.chequeNumber ? "CHEQUE" : "TRANSFER"));
        setPaymentReference(v.paymentReference ?? "");
        setSettlement(v.settlement ?? null);
        setAllocate({});
        setAttachments(v.attachments ?? []);
        setStatus(v.status);
        setVoucherNumber(v.voucherNumber);
        setJournalId(v.journalId);
        setSavedId(v.id);
        setAmendedFromId(v.amendedFromId ?? null);
        setPosted(v);
        setLines(
            v.lines.length
                ? v.lines.map(l => ({
                      key: `s${l.lineNo}`,
                      accountId: l.accountId,
                      description: l.description ?? "",
                      amount: String(l.amount),
                      vatRate: String(l.vatRate ?? 0),
                      propertyId: l.propertyId ?? "",
                      unitId: l.unitId ?? "",
                      // A saved line with no property was accepted as shared (or predates the rule),
                      // unless it is a Common line, whose properties are its splits.
                      shared: !l.propertyId && !l.splitMode,
                      common: !!l.splitMode,
                      splitMode: l.splitMode ?? "EQUAL",
                      splits: (l.splits ?? []).map(sp => newSplit(sp.propertyId, String(sp.amount))),
                  }))
                : [newLine(v.propertyId ?? "")],
        );
    }, []);

    useEffect(() => {
        if (!voucherId || loadedFor.current === voucherId) return;
        loadedFor.current = voucherId;
        voucherApi
            .get(voucherId)
            .then(applyDetail)
            .catch(e => setLoadError(e instanceof ApiError ? e.message : tCommon("loadFailed")));
    }, [voucherId, applyDetail, tCommon]);

    /**
     * The amended original's document number. It carries only its id on the
     * replacement, and the link has to read as a document number — the same
     * reason and the same shape as the journal page's reversal-pair lookup. A
     * failed fetch falls back to a short id rather than blanking the link.
     */
    useEffect(() => {
        if (!amendedFromId) return;
        let alive = true;
        voucherApi
            .get(amendedFromId)
            .then(v => alive && setAmendedFromNumber(v.voucherNumber ?? amendedFromId.slice(0, 8)))
            .catch(() => alive && setAmendedFromNumber(amendedFromId.slice(0, 8)));
        return () => {
            alive = false;
        };
    }, [amendedFromId]);

    // ---- derived ----

    /**
     * Every account that is some vendor's payable leaf — a SET, not an
     * `accountId -> vendorId` map. Two vendors may share one leaf (no unique
     * constraint on `vendors.payable_account_id`), and a map could only remember
     * the last of them, so it refused one of the two a payment the server accepts.
     */
    const payableAccountIds = useMemo(
        () => [...new Set(vendors.map(v => v.payableAccount?.id).filter((id): id is string => !!id))],
        [vendors],
    );

    /** The selected vendor's own payable leaf — the account the rule compares against. */
    const vendorPayableAccountId = useMemo(
        () => vendors.find(v => v.id === vendorId)?.payableAccount?.id ?? null,
        [vendors, vendorId],
    );

    const vendor = useMemo(() => vendors.find(v => v.id === vendorId) ?? null, [vendors, vendorId]);
    /** The vendor's name in the reader's language: the Arabic name in Arabic when there is one. */
    const vendorDisplayName = (locale === "ar" && vendor?.nameAr?.trim() ? vendor.nameAr : vendor?.nameEn) ?? "";
    /** Unknown until the vendor list has loaded; only a known "no TRN" disables VAT. */
    const vendorHasTrn = vendor ? !!vendor.trn?.trim() : undefined;
    const vatBlocked = isExpenseLike && vendorHasTrn === false;

    const numericLines = useMemo(
        () => lines.map(l => ({ amount: moneyNum(l.amount), vatRate: withVat ? num(l.vatRate) : 0 })),
        [lines, withVat],
    );

    /** BPV: what this voucher pays the vendor — Σ of its lines on the vendor's payable leaf. */
    const bpvPayableTotal = useMemo(
        () => lines.reduce((s, l, i) => (l.accountId && l.accountId === vendorPayableAccountId
            ? s + numericLines[i].amount : s), 0),
        [lines, numericLines, vendorPayableAccountId],
    );
    /** Vendor-first payment mode (see `manualLines`): editable BPVs naming a vendor, refunds aside. */
    const vendorFirst = type === "BPV" && !isRefund && !!vendorId && !manualLines && (canEditVoucher(status) || amending);
    /** The open items as the payment panel lists them: due first, then the oldest. */
    const payItems = useMemo(
        () => paymentOrder(openItems.map(i => ({ ...i, key: itemKey(i), ownDueDate: i.dueDateSet ? i.dueDate : null })),
            vendor?.paymentTermsDays, docDate),
        [openItems, vendor?.paymentTermsDays, docDate],
    );
    /** Vendor-first: the amount paid is the one payable line's amount. */
    const paidAmount = vendorFirst ? moneyNum(lines[0]?.amount ?? "") : 0;
    const vendorAllocations = useMemo(
        () => allocOverride ?? allocateOldestFirst(payItems, ticked, paidAmount),
        [allocOverride, payItems, ticked, paidAmount],
    );
    const allocationInputs: VoucherAllocationInput[] = useMemo(
        () => openItems.flatMap(i => {
            const a = vendorFirst ? vendorAllocations[itemKey(i)] ?? 0 : moneyNum(allocate[itemKey(i)] ?? "");
            if (!(a > 0)) return [];
            return [i.kind === "PISR" ? { invoiceId: i.id, amount: a } : { openingItemId: i.id, amount: a }];
        }),
        [openItems, allocate, vendorFirst, vendorAllocations],
    );
    /** What the loaded payment settles today, by panel key, in fils. */
    const ownByKey = useMemo(() => {
        const out: Record<string, number> = {};
        for (const a of ownAllocations) {
            const key = a.invoiceVoucherId ? `PISR:${a.invoiceVoucherId}` : `OPENING:${a.openingItemId}`;
            out[key] = (out[key] ?? 0) + Math.round(a.amount * 100);
        }
        return out;
    }, [ownAllocations]);
    /**
     * What the amendment will actually send, by panel key, in fils. Only the
     * current vendor's open items reach the body (re-review N2): a key the panel
     * no longer lists — the old vendor's invoice after a vendor change — sends 0.
     */
    const sentByKey = useMemo(() => {
        const out: Record<string, number> = {};
        for (const a of allocationInputs) {
            const key = a.invoiceId ? `PISR:${a.invoiceId}` : `OPENING:${a.openingItemId}`;
            out[key] = (out[key] ?? 0) + Math.round(a.amount * 100);
        }
        return out;
    }, [allocationInputs]);
    /** Invoices the amendment would leave less settled than today — the ones the warning names. */
    const reopened = useMemo(
        () => [...new Set(ownAllocations
            .filter(a => {
                const key = a.invoiceVoucherId ? `PISR:${a.invoiceVoucherId}` : `OPENING:${a.openingItemId}`;
                return (sentByKey[key] ?? 0) < (ownByKey[key] ?? 0);
            })
            .map(a => a.invoiceNumber ?? ""))].filter(Boolean),
        [ownAllocations, ownByKey, sentByKey],
    );
    const allocationsChanged = useMemo(() => {
        const keys = new Set([...Object.keys(ownByKey), ...Object.keys(sentByKey)]);
        return [...keys].some(k => (sentByKey[k] ?? 0) !== (ownByKey[k] ?? 0));
    }, [ownByKey, sentByKey]);
    const allocationTotal = useMemo(
        () => Math.round(allocationInputs.reduce((s, a) => s + a.amount * 100, 0)) / 100,
        [allocationInputs],
    );

    const totals = useMemo(
        () => ({
            net: netTotalOf(numericLines),
            vat: vatTotalOf(numericLines),
            gross: grossTotalOf(numericLines),
        }),
        [numericLines],
    );

    /**
     * What this document has to allocate: a BPV's own payment (its lines on the
     * vendor's payable leaf); a PCN's own gross value (there is no payable
     * line to sum — a PCN's lines are expense/asset-only, like a PISR's, and
     * the payable side is implicit).
     */
    const payableTotal = type === "BPV" ? bpvPayableTotal : type === "PCN" ? totals.gross : 0;

    // Amend mode re-opens the fields of a POSTED document; everything downstream
    // (the gates, the VAT preview, Add line) keys off this one flag, exactly as
    // it does for a draft.
    const editable = canEditVoucher(status) || amending;
    const locked = isDateLocked(docDate, booksLockedThrough);
    const amendDateLocked = isDateLocked(amendDate, booksLockedThrough);
    // F14-41: the server now requires the amend reason (@NotBlank) and refuses
    // a reversal dated before the voucher it reverses.
    const amendReasonBlank = !amendReason.trim();
    const amendDateBeforeDoc = !!posted && !!amendDate && amendDate < posted.docDate;

    // ---- supplier AP (finance-ops spec §2) ----

    // The supplier's date follows the posting date until it is set apart from it.
    useEffect(() => {
        if (type === "PISR" && editable && !supplierTouched && supplierInvoiceDate !== docDate) {
            setSupplierInvoiceDate(docDate);
        }
    }, [type, editable, docDate, supplierInvoiceDate, supplierTouched]);

    // The header property follows the lines until chosen by hand. Lines that
    // still inherit the header ("same as header") leave it where it is.
    useEffect(() => {
        if (type !== "PISR" || !editable || headerTouched) return;
        const props = lines.map(l => (l.common ? COMMON : l.shared ? SHARED : l.propertyId));
        if (props.some(p => !p)) return;
        const derived = props.every(p => p === props[0]) && props[0] !== SHARED && props[0] !== COMMON ? props[0] : "";
        if (derived !== propertyId) setPropertyId(derived);
    }, [type, editable, headerTouched, lines, propertyId]);

    // Due date = supplier date + the vendor's terms, until typed by hand.
    useEffect(() => {
        if (type !== "PISR" || !editable || dueTouched) return;
        setDueDate(dueDateFrom(supplierInvoiceDate || docDate, vendor?.paymentTermsDays));
    }, [type, editable, dueTouched, supplierInvoiceDate, docDate, vendor?.paymentTermsDays]);

    // A cheque's date follows the voucher date (today by default) until it is typed.
    useEffect(() => {
        if (type !== "BPV" || !editable || chequeTouched || chequeDate === docDate) return;
        setChequeDate(docDate);
    }, [type, editable, chequeTouched, chequeDate, docDate]);

    // A loaded payment opens vendor-first when its one line is its vendor's payable; anything else keeps the grid.
    const isOneVendorPayableLine = useCallback((v: VoucherDetail) => {
        const payable = vendors.find(x => x.id === v.vendorId)?.payableAccount?.id;
        return !!(v.vendorId && payable && v.lines.length === 1 && v.lines[0].accountId === payable && !v.lines[0].splitMode);
    }, [vendors]);
    const modeDecidedFor = useRef<string | null>(null);
    useEffect(() => {
        if (type !== "BPV" || !posted || modeDecidedFor.current === posted.id) return;
        if (posted.vendorId && vendors.length === 0) return;
        modeDecidedFor.current = posted.id;
        setManualLines(!isOneVendorPayableLine(posted));
    }, [type, posted, vendors.length, isOneVendorPayableLine]);

    // No TRN, no input VAT: the rates drop to 0 and the column is disabled.
    useEffect(() => {
        if (!vatBlocked || !editable) return;
        setLines(ls => (ls.some(l => num(l.vatRate) !== 0) ? ls.map(l => ({ ...l, vatRate: "0" })) : ls));
    }, [vatBlocked, editable]);

    // Changeset 229: a purchase invoice line with no account yet starts on the
    // vendor's default expense account, resolved for the line's property. Only
    // empty lines, so a chosen account is never replaced; any line can be changed.
    const emptyLineSig = lines.filter(l => !l.accountId)
        .map(l => `${l.key}~${l.common ? COMMON : l.propertyId || propertyId}`).join("|");
    useEffect(() => {
        if (type !== "PISR" || !editable || !vendorId || !emptyLineSig || isRefund) return;
        let alive = true;
        const targets = emptyLineSig.split("|").map(s => {
            const [key, place] = s.split("~");
            return { key, propertyId: place && place !== COMMON ? place : null, common: place === COMMON };
        });
        defaultExpenseFor(vendorId, targets).then(fills => {
            if (!alive || !Object.keys(fills).length) return;
            setLines(ls => ls.map(l => (!l.accountId && fills[l.key] ? { ...l, accountId: fills[l.key] } : l)));
        });
        return () => {
            alive = false;
        };
    }, [type, editable, vendorId, emptyLineSig, isRefund]);

    // Inline duplicate check: the server refuses the same number from the same vendor.
    useEffect(() => {
        if (type !== "PISR" || !editable || !vendorId || !invoiceNumber.trim()) {
            setDuplicateOf(null);
            return;
        }
        let alive = true;
        const timer = setTimeout(() => {
            payablesApi
                .duplicateOf(vendorId, invoiceNumber, savedId)
                .then(r => {
                    if (!alive) return;
                    setDuplicateOf(r.duplicateOf);
                    setDuplicateInfo({ date: r.duplicateDate ?? null, amount: r.duplicateAmount ?? null });
                })
                .catch(() => alive && setDuplicateOf(null));
        }, 300);
        return () => {
            alive = false;
            clearTimeout(timer);
        };
    }, [type, editable, vendorId, invoiceNumber, savedId]);

    // The loaded voucher's own allocations (a posted one): the amend warning, and
    // the amounts its invoices get back while it is being amended.
    useEffect(() => {
        if (!savedId || status === "DRAFT") {
            setOwnAllocations([]);
            return;
        }
        let alive = true;
        payablesApi
            .allocationsOf(savedId)
            .then(rows => alive && setOwnAllocations(rows.filter(a => a.live)))
            .catch(() => alive && setOwnAllocations([]));
        return () => {
            alive = false;
        };
    }, [savedId, status, allocationsVersion]);

    /** Manual release (spec §2): refused by the server inside the lock, so not offered there either. */
    const releaseAllocation = () =>
        run(async () => {
            if (!releasing || !savedId) return;
            await payablesApi.release(releasing.id, releasing.reason.trim());
            setReleasing(null);
            const fresh = await voucherApi.get(savedId);
            setSettlement(fresh.settlement ?? null);
            setAllocationsVersion(n => n + 1);
        });

    // Allocate panel (BPV and PCN): the vendor's invoices with something left on them.
    useEffect(() => {
        if (!hasAllocationPanel || !editable || !vendorId) {
            setOpenItems([]);
            return;
        }
        let alive = true;
        payablesApi
            .vendorItems(vendorId)
            .then(rows => {
                if (!alive) return;
                // While amending, what this payment settles today is released by the
                // amendment, so it counts as open again.
                const back: Record<string, number> = {};
                for (const a of ownAllocations) {
                    const key = a.invoiceVoucherId ? `PISR:${a.invoiceVoucherId}` : `OPENING:${a.openingItemId}`;
                    back[key] = (back[key] ?? 0) + a.amount;
                }
                setOpenItems(rows
                    .map(r => ({ ...r, open: Math.round((r.open + (amending ? back[itemKey(r)] ?? 0 : 0)) * 100) / 100 }))
                    .filter(r => r.open > 0));
            })
            .catch(() => alive && setOpenItems([]));
        return () => {
            alive = false;
        };
    }, [hasAllocationPanel, editable, vendorId, amending, ownAllocations]);

    const duplicateArgs = {
        invoice: invoiceNumber.trim(),
        vendor: vendor?.nameEn ?? "",
        number: duplicateOf ?? "",
        date: duplicateInfo.date ? formatDate(duplicateInfo.date) : "—",
        amount: duplicateInfo.amount != null ? fmtAmount(duplicateInfo.amount) : "—",
    };

    const refusal: DraftRefusalResult | null = useMemo(
        () =>
            draftRefusal({
                type,
                vendorId,
                paymentAccountId,
                lines: lines.map((l, i) => ({
                    accountId: l.accountId ?? "",
                    amount: numericLines[i].amount,
                    vatRate: numericLines[i].vatRate,
                    propertyId: l.propertyId || null,
                    shared: l.shared,
                    ...(l.common ? { splitMode: l.splitMode, splits: draftSplits(l) } : {}),
                })),
                headerPropertyId: propertyId || null,
                payableAccountIds: vendors.length ? payableAccountIds : undefined,
                vendorPayableAccountId,
                accounts: Object.keys(accounts).length ? accounts : undefined,
                invoiceNumber: isExpenseLike ? invoiceNumber : undefined,
                vendorHasTrn: isExpenseLike ? vendorHasTrn : undefined,
                paymentMethod: type === "BPV" ? paymentMethod : undefined,
                chequeNumber,
                allocationTotal: hasAllocationPanel ? allocationTotal : undefined,
                payableTotal: hasAllocationPanel ? payableTotal : undefined,
            }),
        [type, isExpenseLike, hasAllocationPanel, vendorId, paymentAccountId, lines, numericLines, payableAccountIds,
         vendorPayableAccountId, vendors.length, accounts, propertyId, invoiceNumber, vendorHasTrn,
         paymentMethod, chequeNumber, allocationTotal, payableTotal],
    );

    // ---- requests ----

    const body = useCallback(
        (): VoucherInput => ({
            docType: type,
            docDate,
            // A BPV may name a vendor too — it is how the server knows whose
            // payable a settlement line belongs to — so this is not PISR-only.
            vendorId: vendorId || null,
            invoiceNumber: isExpenseLike ? invoiceNumber || null : null,
            narration: narration || null,
            propertyId: propertyId || null,
            paymentAccountId: type === "BPV" ? paymentAccountId : null,
            chequeNumber: type === "BPV" && paymentMethod === "CHEQUE" ? chequeNumber || null : null,
            chequeDate: type === "BPV" && paymentMethod === "CHEQUE" ? chequeDate || null : null,
            supplierInvoiceDate: type === "PISR" ? supplierInvoiceDate || null : null,
            dueDate: type === "PISR" ? dueDate || null : null,
            paymentMethod: type === "BPV" ? paymentMethod : null,
            paymentReference: type === "BPV" && paymentMethod === "TRANSFER" ? paymentReference || null : null,
            lines: lines.map<VoucherLineInput>((l, i) => ({
                accountId: l.accountId as string,
                description: l.description || null,
                amount: numericLines[i].amount,
                // Never a rate on a payment line, whatever is in state.
                vatRate: withVat ? numericLines[i].vatRate : 0,
                // The LINE's dimensions. Sending the header's here was the bug: it
                // collapsed a two-property invoice onto one ledger and dropped
                // every unit. Null lets `VoucherService.apply` fall back to the
                // header, which is what an unset row should mean.
                propertyId: l.common ? null : l.propertyId || null,
                unitId: l.common ? null : l.unitId || null,
                ...(l.shared && !l.common && !l.propertyId ? { shared: true } : {}),
                // AP item 2: a Common line's properties and how its amount spreads.
                ...(l.common ? { splitMode: l.splitMode, splits: draftSplits(l) } : {}),
            })),
            settlementId: isRefund ? (refundPrefill?.settlementId ?? posted?.refundSettlementId ?? null) : undefined,
        }),
        [type, docDate, vendorId, invoiceNumber, narration, propertyId, paymentAccountId,
         chequeNumber, chequeDate, lines, numericLines, withVat, supplierInvoiceDate, dueDate,
         paymentMethod, paymentReference, isRefund, refundPrefill?.settlementId, posted?.refundSettlementId],
    );

    /**
     * Has the amendment changed anything? Compared on the request body rather
     * than on the individual fields, so it answers the only question that
     * matters: would the replacement differ from what is already posted?
     */
    const dirty = useMemo(() => {
        if (!posted) return true;
        const current = body();
        const original: VoucherInput = {
            docType: type,
            docDate: posted.docDate,
            vendorId: posted.vendorId ?? null,
            invoiceNumber: isExpenseLike ? posted.invoiceNumber ?? null : null,
            narration: posted.narration ?? null,
            propertyId: posted.propertyId ?? null,
            paymentAccountId: type === "BPV" ? posted.paymentAccountId : null,
            chequeNumber: type === "BPV" && (posted.paymentMethod ?? "CHEQUE") === "CHEQUE" ? posted.chequeNumber ?? null : null,
            chequeDate: type === "BPV" && (posted.paymentMethod ?? "CHEQUE") === "CHEQUE" ? posted.chequeDate ?? null : null,
            supplierInvoiceDate: type === "PISR" ? posted.supplierInvoiceDate ?? posted.docDate : null,
            dueDate: type === "PISR" ? posted.dueDate ?? null : null,
            paymentMethod: type === "BPV" ? posted.paymentMethod ?? (posted.chequeNumber ? "CHEQUE" : "TRANSFER") : null,
            paymentReference: type === "BPV" && (posted.paymentMethod ?? "TRANSFER") === "TRANSFER"
                ? posted.paymentReference ?? null : null,
            lines: posted.lines.map<VoucherLineInput>(l => ({
                accountId: l.accountId,
                description: l.description || null,
                amount: l.amount,
                vatRate: withVat ? l.vatRate ?? 0 : 0,
                propertyId: l.propertyId ?? null,
                unitId: l.unitId ?? null,
                ...(!l.propertyId && !l.splitMode ? { shared: true } : {}),
                ...(l.splitMode ? { splitMode: l.splitMode, splits: splitsInput(l.splitMode, l.splits ?? []) } : {}),
            })),
        };
        return JSON.stringify(current) !== JSON.stringify(original) || (hasAllocationPanel && allocationsChanged);
    }, [posted, body, type, withVat, allocationsChanged]);

    /**
     * The single sentence under the buttons naming what the server would refuse.
     * On screen and wired to the button through `aria-describedby`, because a
     * disabled button with a hidden reason is the same dead end as a 400 — it
     * just arrives earlier, silently.
     */
    // F1/F4: a refused amount or a date past the manual-posting window, named first.
    const moneyProblem = lines.map(l => moneyErr(l.amount)).find(e => e !== null)
        ?? Object.values(allocate).map(v => moneyErr(v ?? "")).find(e => e !== null)
        ?? null;
    const dateTooFar = editable && isBeyondManualPostingWindow(docDate);
    const blocker = moneyProblem
        ? tm(moneyProblem)
        : dateTooFar
        ? tm("dateTooFar", { max: formatDate(maxManualPostingDateIso()) })
        : vendorFirst && vendors.length > 0 && !vendorPayableAccountId
        ? t("vendorNoPayable", { vendor: vendorDisplayName })
        : vendorFirst && !(paidAmount > 0)
        ? t("paidAmountRequired")
        : refusal
        ? t(refusal.key, { line: refusal.line ?? 1 })
        : duplicateOf && editable
          ? t("duplicateInvoice", duplicateArgs)
          : locked
          ? t("periodLocked", { date: formatDate(booksLockedThrough) })
          : amending && !dirty
            ? t("amendNoChanges")
            : null;

    const canPost = editable && !blocker && !busy;

    const run = async (fn: () => Promise<void>) => {
        setBusy(true);
        setFormError(null);
        try {
            await fn();
        } catch (e) {
            // PR #547 M1: a coded refusal in the user's language (Common.errors), else the server's text.
            setFormError(serverText(tCommon, e));
        } finally {
            setBusy(false);
        }
    };

    /** Create or update, returning the id the attachments and the post hang off. */
    const persist = async (): Promise<VoucherDetail> => {
        const saved = savedId ? await voucherApi.update(savedId, body()) : await voucherApi.create(body());
        setSavedId(saved.id);
        return saved;
    };

    const saveDraft = () =>
        run(async () => {
            applyDetail(await persist());
        });

    const postVoucher = () =>
        run(async () => {
            const saved = await persist();
            try {
                const posted = await voucherApi.post(saved.id, hasAllocationPanel ? allocationInputs : undefined, {
                    notOnStatement: statementCover.notOnStatement || undefined,
                    allowNegativeCash: allowNegativeCash || undefined,
                    acknowledgeOwed: refundPrefill?.acknowledgeOwed || undefined,
                });
                applyDetail(posted);
                setPostedNumber(posted.voucherNumber);
                setConfirm(null);
                onPosted?.(posted);
            } catch (e) {
                if (statementCover.catchStatementCover(e)) return; // notice showing; stays on the confirm dialog
                const c = codedOf(e);
                if (c.code === "voucher.cashNegative") {
                    setCashNegativeNotice(serverText(tCommon, e));
                    return;
                }
                // F14-36: a refund BPV posting more than the settlement still owes;
                // review 2 LOW 6: or one paid while the tenant still owes, unticked.
                if (c.code === "voucher.refundExceedsOwed" || c.code === "voucher.refundWhileOwed") {
                    setFormError(serverText(tCommon, e));
                    setConfirm(null);
                    return;
                }
                throw e;
            }
        });

    const deleteDraft = () =>
        run(async () => {
            if (savedId) await voucherApi.remove(savedId);
            setEdited(false);
            setConfirm(null);
            onDeleted?.();
        });

    /** F14-42: void a POSTED voucher — reversed with a reason, no replacement. */
    const voidVoucher = () =>
        run(async () => {
            if (!savedId) return;
            const voided = await voucherApi.void(savedId, { date: voidDate, reason: voidReason.trim() });
            applyDetail(voided);
            setConfirm(null);
        });

    /** Enter amend mode. The fields re-open; nothing is sent until Post amendment. */
    const startAmend = () => {
        // A payment's amendment settles what it settled unless told otherwise
        // (review P3-3): the panel starts from its live allocations.
        if (hasAllocationPanel) {
            const pre: Record<string, string> = {};
            for (const a of ownAllocations) {
                const key = a.invoiceVoucherId ? `PISR:${a.invoiceVoucherId}` : `OPENING:${a.openingItemId}`;
                pre[key] = (Number(pre[key] ?? 0) + a.amount).toFixed(2);
            }
            setAllocate(pre);
            // Vendor-first: the same invoices ticked, settled exactly as they are today.
            setTicked(Object.keys(pre));
            setAllocOverride(Object.fromEntries(Object.entries(pre).map(([k, v]) => [k, Number(v)])));
        }
        setAmendDate(todayIso());
        setAmendReason("");
        setFormError(null);
        setPostedNumber(null);
        setAmending(true);
    };

    /** Leave amend mode, putting the posted document back exactly as it was. */
    const cancelAmend = () => {
        setAmending(false);
        setFormError(null);
        setTicked([]);
        setAmountTouched(false);
        // Review r1 nit: back to the mode the posted voucher opened in.
        if (posted && type === "BPV") setManualLines(!isOneVendorPayableLine(posted));
        if (posted) applyDetail(posted);
    };

    const amend = () =>
        run(async () => {
            if (!savedId) return;
            try {
                // One transaction on the server: the original's journal is reversed and
                // the replacement is posted, so a reversal cannot survive a failed
                // replacement. What comes back is the NEW voucher, already POSTED.
                const fresh = await voucherApi.amend(savedId, {
                    reversalDate: amendDate,
                    reason: amendReason,
                    replacement: body(),
                    // The panel is the whole answer for a payment: what it lists is settled,
                    // an empty panel leaves the replacement as an advance.
                    ...(hasAllocationPanel ? { allocations: allocationInputs } : {}),
                    notOnStatement: statementCover.notOnStatement || undefined,
                    allowNegativeCash: allowNegativeCash || undefined,
                });
                setAmending(false);
                applyDetail(fresh);
                setPostedNumber(fresh.voucherNumber);
                setConfirm(null);
                // Deliberately NOT onPosted: that navigates to the list, and an
                // amendment's whole result is the replacement — its new number, and
                // the link back to the original now marked REVERSED. The accountant
                // stays on it.
            } catch (e) {
                if (statementCover.catchStatementCover(e)) return;
                const c = codedOf(e);
                if (c.code === "voucher.cashNegative") {
                    setCashNegativeNotice(serverText(tCommon, e));
                    return;
                }
                if (c.code === "voucher.refundExceedsOwed") {
                    setFormError(serverText(tCommon, e));
                    setConfirm(null);
                    return;
                }
                throw e;
            }
        });

    const uploadAttachment = (file: File) => {
        // Nothing while a save is in flight. An attachment needs a voucher to
        // hang off, so this saves a draft first — and during a save that is
        // ALREADY running `savedId` is still null, so the `persist()` below
        // fires a SECOND `POST /vouchers`: two drafts of the same invoice, one
        // of them carrying the attachment and neither of them named. The input
        // is `disabled` on `busy` too; this is the rule, that is the affordance.
        if (busy) return;
        const refused = attachmentRefusal(file, attachments.length);
        if (refused) {
            // Checked here rather than after a 25MB round trip that can only fail.
            setAttachmentError(t(refused));
            return;
        }
        setAttachmentError(null);
        return run(async () => {
            // An attachment needs a voucher to hang off, so a brand-new document
            // is saved as a draft first.
            const id = savedId ?? (await persist()).id;
            const a = await voucherApi.attachments.upload(id, file.name, file);
            setAttachments(prev => [...prev, a]);
        });
    };

    const setLine = (i: number, patch: Partial<DraftLine>) =>
        setLines(ls => ls.map((x, j) => (j === i ? { ...x, ...patch } : x)));
    /** AP item 2: change one Common line's list of properties. */
    const setSplits = (i: number, f: (splits: DraftSplit[]) => DraftSplit[]) =>
        setLines(ls => ls.map((x, j) => (j === i ? { ...x, splits: f(x.splits) } : x)));

    const vendorName = (id: string) => vendors.find(v => v.id === id)?.nameEn ?? "";

    /**
     * Choose the vendor. On a payment this also sets up the vendor-first line —
     * the new vendor's payable, amount to come from the ticks — unless lines of
     * another kind were already typed, which then stay as a free-form grid. Only
     * this handler resets the ticks: a change of property, date or anything else
     * never touches the vendor or what is ticked (16 Dec meeting).
     */
    const chooseVendor = (id: string) => {
        setVendorId(id);
        setTicked([]);
        setAllocOverride(null);
        setAmountTouched(false);
        if (type !== "BPV" || isRefund || manualLines) return;
        const typed = lines.length > 1
            || lines.some(l => (l.accountId && !payableAccountIds.includes(l.accountId)) || l.description.trim());
        if (typed) {
            setManualLines(true);
            return;
        }
        const payable = vendors.find(v => v.id === id)?.payableAccount?.id ?? null;
        // An amount typed before the vendor was chosen is kept; another vendor's ticked total is not.
        const keep = lines.length === 1 && !lines[0].accountId ? lines[0].amount : "";
        setLines([{ ...newLine(), accountId: payable, amount: keep }]);
    };

    /** The paid amount: the vendor's payable line carries it, its property, unit and description kept. */
    const setPaid = (amount: string) => {
        setAllocOverride(null);
        setLines(ls => [{ ...(ls[0] ?? newLine()), accountId: vendorPayableAccountId, amount }]);
    };

    /** The amount paid, typed by hand: from now on the ticks only re-allocate it. */
    const typePaid = (amount: string) => {
        setAmountTouched(true);
        setPaid(amount);
    };

    /**
     * Tick or untick an invoice. On a fresh payment whose amount nobody has typed
     * the amount becomes the ticked open total; on an amendment, a saved draft or
     * a typed amount it stays as it is and is only re-allocated (review r1).
     */
    const toggleTick = (key: string) => {
        const next = ticked.includes(key) ? ticked.filter(k => k !== key) : [...ticked, key];
        setTicked(next);
        if (amending || amountTouched || voucherId) {
            setAllocOverride(null);
            return;
        }
        const total = tickedTotal(payItems, next);
        setPaid(total > 0 ? total.toFixed(2) : "");
    };

    /** Vendor-first to the free-form grid: the payable line and the allocations carry over. */
    const toManualLines = () => {
        setAllocate(Object.fromEntries(Object.entries(vendorAllocations).map(([k, v]) => [k, v.toFixed(2)])));
        setManualLines(true);
    };

    /**
     * Back to vendor-first, offered only when the grid is exactly one line on the
     * vendor's payable (review r1): any other line — bank charges, a second
     * payable line — would have to be dropped, which silently changes what the
     * bank pays. The line itself is kept as it is, its property, unit and
     * description with it; the allocations carry over.
     */
    const canPayVendorFirst = lines.length === 1 && !!vendorPayableAccountId
        && lines[0].accountId === vendorPayableAccountId && !lines[0].common;
    const toVendorFirst = () => {
        if (!canPayVendorFirst) return;
        const kept = Object.fromEntries(Object.entries(allocate)
            .map(([k, v]) => [k, moneyNum(v ?? "")] as const).filter(([, v]) => v > 0));
        setTicked(Object.keys(kept));
        setAllocOverride(kept);
        setAmountTouched(true);
        setManualLines(false);
    };

    // ---- render ----

    // account, description, property, unit, amount, line total, actions (+ VAT rate and VAT amount)
    const columns = 6 + (withVat ? 2 : 0) + 1;

    return (
        <div className="space-y-6" data-testid="voucher-form" data-voucher-type={type}
            onInputCapture={() => setEdited(true)} onChangeCapture={() => setEdited(true)}>
            {loadError && <LoadErrorBanner message={loadError} onRetry={() => location.reload()} />}

            {postedNumber && (
                <div
                    role="status"
                    data-testid="voucher-posted"
                    className="flex items-center gap-2 bg-success/10 border border-success/30 text-success rounded-xl px-5 py-3"
                >
                    <CheckCircle size={16} className="shrink-0" />
                    <span className="text-sm font-medium">{t("voucherPosted", { number: postedNumber })}</span>
                </div>
            )}

            {amending && (
                <div
                    data-testid="amend-banner"
                    className="bg-warning/10 border border-warning/30 text-warning rounded-xl px-5 py-3"
                >
                    <p className="text-sm font-bold">{t("amendMode", { number: voucherNumber ?? "" })}</p>
                    <p className="text-xs mt-1">{t("amendModeHint")}</p>
                </div>
            )}

            {/* Header */}
            <div className="bg-surface border border-border rounded-xl shadow-sm p-5">
                <div className="flex items-center justify-between gap-3 mb-4">
                    <span
                        data-testid="voucher-status"
                        data-status={status}
                        className={`inline-block px-2 py-0.5 rounded-md border text-[10px] font-bold uppercase tracking-wider ${STATUS_CLASS[status]}`}
                    >
                        {status === "DRAFT" ? t("draft")
                            : status === "POSTED" ? tLedger("posted")
                            : status === "VOID" ? tLedger("void")
                            : tLedger("reversed")}
                    </span>
                    {status === "POSTED" && settlement?.status && (
                        <span
                            data-testid="settlement-status"
                            data-status={settlement.status}
                            className={`inline-block px-2 py-0.5 rounded-md border text-[10px] font-bold uppercase tracking-wider ${SETTLEMENT_CLASS[settlement.status]}`}
                        >
                            {t(SETTLEMENT_LABEL[settlement.status])}
                            {settlement.status === "PART_PAID" && (
                                <> · <bdi dir="ltr">{fmtAmount(settlement.open)}</bdi> {t("settlementOpen")}</>
                            )}
                        </span>
                    )}
                    {status === "POSTED" && hasAllocationPanel && settlement && settlement.open > 0 && (
                        <span data-testid="settlement-advance" className="text-[10px] text-muted">
                            {t("unallocatedAdvance")}: <bdi dir="ltr">{fmtAmount(settlement.open)}</bdi>
                        </span>
                    )}
                    {type === "BPV" && savedId && !amending && (
                        <div className="ms-auto">
                            <VoucherPrintMenu voucherId={savedId} voucherNumber={voucherNumber} />
                        </div>
                    )}
                    {voucherNumber ? (
                        <span className="text-xs font-mono font-bold text-foreground" data-testid="voucher-number">
                            {voucherNumber}
                        </span>
                    ) : (
                        // The number IS the journal's entry number, taken at posting
                        // time — showing a provisional one would be a promise the
                        // ledger has not made.
                        <span className="text-[10px] text-muted">{t("voucherNumberPending")}</span>
                    )}
                </div>

                <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
                    <div>
                        <label className={fieldLabel} htmlFor="voucher-doc-date">
                            {tLedger("docDate")}
                        </label>
                        <input
                            id="voucher-doc-date"
                            data-testid="doc-date"
                            type="date"
                            className={field}
                            disabled={!editable}
                            value={docDate}
                            max={maxManualPostingDateIso()}
                            onChange={e => setDocDate(e.target.value)}
                        />
                    </div>

                    {/*
                     * The vendor is required on a purchase invoice and optional on a
                     * payment voucher, where it names whose payable a settlement line
                     * belongs to. Both render it, so the payable rules have something
                     * to check against.
                     */}
                    <div>
                        <label className={fieldLabel} htmlFor="voucher-vendor">
                            {t("vendor")}
                        </label>
                        {isRefund ? (
                            // F14-36: a refund BPV has no vendor — it names the settlement
                            // instead, and the field is not offered as a choice.
                            <p id="voucher-vendor" data-testid="refund-to" className={`${field} bg-input/50 flex items-center`}>
                                {t("refundTo", { renter: refundPrefill?.renterName ?? "" })}
                            </p>
                        ) : (
                            <select
                                id="voucher-vendor"
                                data-testid="vendor"
                                className={field}
                                disabled={!editable}
                                value={vendorId}
                                onChange={e => chooseVendor(e.target.value)}
                            >
                                <option value="">{isExpenseLike ? t("selectVendor") : t("noVendor")}</option>
                                {vendors
                                    .filter(v => v.active || v.id === vendorId)
                                    .map(v => (
                                        <option key={v.id} value={v.id}>
                                            {v.nameEn}
                                        </option>
                                    ))}
                            </select>
                        )}
                    </div>

                    {isExpenseLike ? (
                        <div>
                            <label className={fieldLabel} htmlFor="voucher-invoice-number">
                                {type === "PCN" ? t("creditNoteNumber") : t("invoiceNumber")}
                            </label>
                            <input
                                id="voucher-invoice-number"
                                data-testid="invoice-number"
                                className={field}
                                disabled={!editable}
                                required
                                aria-invalid={!!duplicateOf}
                                value={invoiceNumber}
                                onChange={e => setInvoiceNumber(e.target.value)}
                            />
                            {duplicateOf && editable && (
                                <p role="alert" data-testid="duplicate-invoice" className="text-[10px] font-semibold text-error mt-1">
                                    {t("duplicateInvoice", duplicateArgs)}
                                </p>
                            )}
                        </div>
                    ) : (
                        <>
                            <div>
                                <span className={fieldLabel}>{t("paymentAccount")}</span>
                                {isRefund ? (
                                    // F14-36: a refund pays from cash, or a bank leaf — once
                                    // the organisation has a bank account, only one a bank
                                    // account owns (F14-55), as the server's refund rule says.
                                    <RefundPaymentAccountPicker
                                        value={paymentAccountId}
                                        onChange={setPaymentAccountId}
                                        disabled={!editable}
                                    />
                                ) : (
                                    /*
                                     * SettlementAccountPicker, not a bare AccountPicker:
                                     * it is the one definition of "an account cleared
                                     * funds may leave from" (ChequeService.
                                     * isSettlementAccount), which VoucherService
                                     * re-asserts for this very field.
                                     */
                                    <SettlementAccountPicker
                                        value={paymentAccountId}
                                        onChange={setPaymentAccountId}
                                        propertyId={propertyId || null}
                                        placeholder={t("selectPaymentAccount")}
                                        disabled={!editable}
                                    />
                                )}
                            </div>
                            <div>
                                <label className={fieldLabel} htmlFor="voucher-payment-method">
                                    {t("paymentMethod")}
                                </label>
                                <select
                                    id="voucher-payment-method"
                                    data-testid="payment-method"
                                    className={field}
                                    disabled={!editable}
                                    value={paymentMethod}
                                    onChange={e => setPaymentMethod(e.target.value as PaymentMethod)}
                                >
                                    <option value="TRANSFER">{t("method.TRANSFER")}</option>
                                    <option value="CHEQUE">{t("method.CHEQUE")}</option>
                                    <option value="CASH">{t("method.CASH")}</option>
                                </select>
                            </div>
                            {paymentMethod === "TRANSFER" && (
                                <div>
                                    <label className={fieldLabel} htmlFor="voucher-payment-reference">
                                        {t("paymentReference")}
                                    </label>
                                    <input
                                        id="voucher-payment-reference"
                                        data-testid="payment-reference"
                                        className={field}
                                        maxLength={60}
                                        disabled={!editable}
                                        value={paymentReference}
                                        onChange={e => setPaymentReference(e.target.value)}
                                    />
                                </div>
                            )}
                            {paymentMethod === "CHEQUE" && (
                                <>
                                    <div>
                                        <label className={fieldLabel} htmlFor="voucher-cheque-number">
                                            {t("chequeNumber")}
                                        </label>
                                        <input
                                            id="voucher-cheque-number"
                                            data-testid="cheque-number"
                                            className={field}
                                            disabled={!editable}
                                            value={chequeNumber}
                                            onChange={e => setChequeNumber(e.target.value)}
                                        />
                                    </div>
                                    <div>
                                        <label className={fieldLabel} htmlFor="voucher-cheque-date">
                                            {t("chequeDate")}
                                        </label>
                                        <input
                                            id="voucher-cheque-date"
                                            data-testid="cheque-date"
                                            type="date"
                                            className={field}
                                            disabled={!editable}
                                            value={chequeDate}
                                            onChange={e => {
                                                setChequeTouched(true);
                                                setChequeDate(e.target.value);
                                            }}
                                        />
                                    </div>
                                    {/* Finance-ops spec §2: a cheque dated after the voucher credits
                                        PDC payable, not the bank, until it is presented. */}
                                    {chequeDate && docDate && chequeDate > docDate && (
                                        <p data-testid="pdc-banner" role="status"
                                           className="col-span-full text-xs font-semibold text-primary bg-primary/10 border border-primary/20 rounded-lg px-3 py-2">
                                            {t("pdcBanner")}
                                        </p>
                                    )}
                                </>
                            )}
                        </>
                    )}

                    {type === "PISR" && (
                        <>
                            <div>
                                <label className={fieldLabel} htmlFor="voucher-supplier-date">
                                    {t("supplierInvoiceDate")}
                                </label>
                                <input
                                    id="voucher-supplier-date"
                                    data-testid="supplier-invoice-date"
                                    type="date"
                                    className={field}
                                    disabled={!editable}
                                    value={supplierInvoiceDate}
                                    onChange={e => {
                                        setSupplierTouched(true);
                                        setSupplierInvoiceDate(e.target.value);
                                    }}
                                />
                            </div>
                            <div>
                                <label className={fieldLabel} htmlFor="voucher-due-date">
                                    {t("dueDate")}
                                </label>
                                <input
                                    id="voucher-due-date"
                                    data-testid="due-date"
                                    type="date"
                                    className={field}
                                    disabled={!editable}
                                    value={dueDate}
                                    onChange={e => {
                                        setDueTouched(true);
                                        setDueDate(e.target.value);
                                    }}
                                />
                                {vendor && (
                                    <p className="text-[10px] text-muted mt-1" data-testid="vendor-terms">
                                        {t("vendorTerms", { days: vendor.paymentTermsDays ?? 30 })}
                                    </p>
                                )}
                            </div>
                        </>
                    )}

                    <div>
                        <label className={fieldLabel} htmlFor="voucher-property">
                            {t("property")}
                        </label>
                        <select
                            id="voucher-property"
                            data-testid="property"
                            className={field}
                            disabled={!editable}
                            value={propertyId}
                            onChange={e => {
                                setHeaderTouched(true);
                                setPropertyId(e.target.value);
                            }}
                        >
                            <option value="">{t("allProperties")}</option>
                            {properties.options.map(p => (
                                <option key={p.id} value={p.id}>
                                    {p.label}
                                </option>
                            ))}
                        </select>
                    </div>

                    <div className="md:col-span-2">
                        <label className={fieldLabel} htmlFor="voucher-narration">
                            {tLedger("narration")}
                        </label>
                        <input
                            id="voucher-narration"
                            data-testid="narration"
                            className={field}
                            disabled={!editable}
                            value={narration}
                            onChange={e => setNarration(e.target.value)}
                        />
                    </div>
                </div>
            </div>

            {/* Lines: the free-form grid; a vendor-first payment has one implicit payable line instead. */}
            {!vendorFirst && (
            <div className="bg-surface border border-border rounded-xl shadow-sm overflow-hidden">
                <div className="overflow-x-auto">
                    <table className="w-full" data-testid="voucher-lines">
                        <thead className="bg-input/60 border-b border-border">
                            <tr>
                                <th className={`${th} min-w-[220px]`}>{tLedger("account")}</th>
                                <th className={th}>{t("description")}</th>
                                <th className={th}>{t("property")}</th>
                                <th className={th}>{tLedger("unit")}</th>
                                <th className={`${th} text-end`}>{t("amount")}</th>
                                {withVat && <th className={`${th} text-end`}>{t("vatRate")}</th>}
                                {withVat && <th className={`${th} text-end`}>{t("vatAmount")}</th>}
                                <th className={`${th} text-end`}>{t("lineTotal")}</th>
                                <th className={th} />
                            </tr>
                        </thead>
                        <tbody className="divide-y divide-border">
                            {lines.map((l, i) => {
                                const amount = numericLines[i].amount;
                                const vat = withVat ? vatOf(amount, numericLines[i].vatRate) : 0;
                                const shares = l.common ? commonShares(amount, l.splitMode, draftSplits(l)) : null;
                                return (
                                    <Fragment key={l.key}>
                                    <tr data-testid={`voucher-line-${i}`}>
                                        <td className={td}>
                                            <AccountPicker
                                                value={l.accountId}
                                                onChange={id => setLine(i, { accountId: id })}
                                                // PISR: an EXPENSE or ASSET leaf and
                                                // nothing else (VoucherService.validate).
                                                // BPV: any leaf — a payable, an expense,
                                                // a salary.
                                                accountTypes={lineAccountTypes(type)}
                                                propertyId={propertyId || null}
                                                placeholder={tLedger("account")}
                                                // F14-36: a refund's one line is locked to
                                                // "Refunds payable – renters" — not a choice.
                                                disabled={!editable || isRefund}
                                            />
                                            {isRefund && refundPayableAccountName && (
                                                <span className="block text-[10px] text-muted mt-1">{refundPayableAccountName}</span>
                                            )}
                                        </td>
                                        <td className={td}>
                                            <input
                                                data-testid={`line-description-${i}`}
                                                aria-label={t("description")}
                                                className={field}
                                                disabled={!editable}
                                                value={l.description}
                                                onChange={e => setLine(i, { description: e.target.value })}
                                            />
                                        </td>
                                        <td className={td}>
                                            <select
                                                data-testid={`line-property-${i}`}
                                                aria-label={t("property")}
                                                className={`${field} w-40`}
                                                disabled={!editable}
                                                value={l.common ? COMMON : l.shared && !l.propertyId ? SHARED : l.propertyId}
                                                // Changing the property drops the unit with it:
                                                // a unit belongs to exactly one property, so a
                                                // kept one would post a line whose unit is not
                                                // in its own building.
                                                onChange={e => setLine(i, e.target.value === SHARED
                                                    ? { propertyId: "", unitId: "", shared: true, common: false }
                                                    : e.target.value === COMMON
                                                      // AP item 2: spread over several properties,
                                                      // starting with two to choose.
                                                      ? { propertyId: "", unitId: "", shared: false, common: true,
                                                          splits: l.splits.length >= 2 ? l.splits : [newSplit(), newSplit()] }
                                                      : { propertyId: e.target.value, unitId: "", shared: false, common: false })}
                                            >
                                                <option value="">{t("sameAsHeader")}</option>
                                                <option value={SHARED}>{t("sharedHeadOffice")}</option>
                                                {type === "PISR" && <option value={COMMON}>{t("commonSplit")}</option>}
                                                {properties.options.map(pr => (
                                                    <option key={pr.id} value={pr.id}>
                                                        {pr.label}
                                                    </option>
                                                ))}
                                            </select>
                                        </td>
                                        <td className={td}>
                                            <UnitPicker
                                                testId={`line-unit-${i}`}
                                                className={`${field} w-32`}
                                                // A unit without a property to scope it would be a
                                                // list of every unit in the portfolio.
                                                disabled={!editable || !l.propertyId}
                                                propertyId={l.propertyId || undefined}
                                                value={l.unitId}
                                                onChange={id => setLine(i, { unitId: id })}
                                                placeholder={t("wholeProperty")}
                                            />
                                        </td>
                                        <td className={`${td} text-end`}>
                                            <input
                                                data-testid={`line-amount-${i}`}
                                                aria-label={t("amount")}
                                                inputMode="decimal"
                                                dir="ltr"
                                                aria-invalid={moneyErr(l.amount) !== null}
                                                className={`${field} w-32 text-end tabular-nums`}
                                                disabled={!editable}
                                                value={l.amount}
                                                onChange={e => setLine(i, { amount: e.target.value })}
                                            />
                                            {moneyErr(l.amount) && (
                                                <span data-testid={`line-amount-error-${i}`}>
                                                    <MoneyFieldError error={moneyErr(l.amount)!} />
                                                </span>
                                            )}
                                        </td>
                                        {withVat && (
                                            <td className={`${td} text-end`}>
                                                <select
                                                    data-testid={`line-vat-rate-${i}`}
                                                    aria-label={t("vatRate")}
                                                    className={`${field} w-20`}
                                                    disabled={!editable || vatBlocked}
                                                    aria-describedby={vatBlocked ? "voucher-vat-blocked" : undefined}
                                                    value={l.vatRate}
                                                    onChange={e => setLine(i, { vatRate: e.target.value })}
                                                >
                                                    {ALLOWED_VAT_RATES.map(r => (
                                                        <option key={r} value={String(r)}>
                                                            {r}%
                                                        </option>
                                                    ))}
                                                </select>
                                            </td>
                                        )}
                                        {withVat && (
                                            <td
                                                data-testid={`line-vat-amount-${i}`}
                                                className={`${td} text-end tabular-nums text-muted`}
                                            >
                                                {fmtAmount(vat)}
                                            </td>
                                        )}
                                        <td
                                            data-testid={`line-total-${i}`}
                                            className={`${td} text-end tabular-nums font-semibold`}
                                        >
                                            {fmtAmount(amount + vat)}
                                        </td>
                                        <td className={`${td} text-end`}>
                                            <button
                                                type="button"
                                                data-testid={`remove-line-${i}`}
                                                aria-label={tLedger("removeLine")}
                                                disabled={!editable || lines.length === 1}
                                                onClick={() => setLines(ls => ls.filter((_, j) => j !== i))}
                                                className="p-2 text-muted hover:text-error disabled:opacity-30 disabled:cursor-not-allowed cursor-pointer"
                                            >
                                                <Trash2 size={14} />
                                            </button>
                                        </td>
                                    </tr>
                                    {l.common && (
                                        <tr data-testid={`line-splits-${i}`} className="bg-input/30">
                                            <td className={`${td} pb-4`} colSpan={columns}>
                                                <div className="ps-4 border-s-2 border-primary/30 space-y-2">
                                                    <div className="flex flex-wrap items-center gap-4" role="radiogroup"
                                                        aria-label={t("splitHow")}>
                                                        <span className="text-[10px] font-semibold text-muted uppercase tracking-wider">
                                                            {t("splitHow")}
                                                        </span>
                                                        {(["EQUAL", "AMOUNT"] as const).map(m => (
                                                            <label key={m} className="flex items-center gap-1.5 text-xs cursor-pointer">
                                                                <input
                                                                    type="radio"
                                                                    data-testid={`split-mode-${m.toLowerCase()}-${i}`}
                                                                    name={`split-mode-${l.key}`}
                                                                    disabled={!editable}
                                                                    checked={l.splitMode === m}
                                                                    onChange={() => setLine(i, { splitMode: m })}
                                                                />
                                                                {m === "EQUAL" ? t("splitEqual") : t("splitByAmount")}
                                                            </label>
                                                        ))}
                                                    </div>
                                                    {l.splits.map((sp, k) => {
                                                        const last = k === l.splits.length - 1;
                                                        const typed = l.splitMode === "AMOUNT" && !last;
                                                        return (
                                                            <div key={sp.key} className="flex flex-wrap items-center gap-2"
                                                                data-testid={`split-row-${i}-${k}`}>
                                                                <select
                                                                    data-testid={`split-property-${i}-${k}`}
                                                                    aria-label={t("splitProperty", { n: k + 1 })}
                                                                    className={`${field} w-48`}
                                                                    disabled={!editable}
                                                                    value={sp.propertyId}
                                                                    onChange={e => setSplits(i, ss => ss.map((x, j) =>
                                                                        j === k ? { ...x, propertyId: e.target.value } : x))}
                                                                >
                                                                    <option value="">{t("splitSelectProperty")}</option>
                                                                    {properties.options.map(pr => (
                                                                        <option key={pr.id} value={pr.id}>
                                                                            {pr.label}
                                                                        </option>
                                                                    ))}
                                                                </select>
                                                                {typed ? (
                                                                    <input
                                                                        data-testid={`split-amount-${i}-${k}`}
                                                                        aria-label={t("splitShare", { n: k + 1 })}
                                                                        inputMode="decimal"
                                                                        dir="ltr"
                                                                        aria-invalid={moneyErr(sp.amount) !== null}
                                                                        className={`${field} w-32 text-end tabular-nums`}
                                                                        disabled={!editable}
                                                                        value={sp.amount}
                                                                        onChange={e => setSplits(i, ss => ss.map((x, j) =>
                                                                            j === k ? { ...x, amount: e.target.value } : x))}
                                                                    />
                                                                ) : (
                                                                    <span data-testid={`split-share-${i}-${k}`}
                                                                        className="w-32 text-end text-xs tabular-nums font-semibold">
                                                                        <bdi dir="ltr">{shares?.ok ? fmtAmount(shares.shares[k]) : "—"}</bdi>
                                                                    </span>
                                                                )}
                                                                {l.splitMode === "AMOUNT" && last && (
                                                                    <span className="text-[10px] text-muted">{t("splitRemainder")}</span>
                                                                )}
                                                                <button
                                                                    type="button"
                                                                    data-testid={`split-remove-${i}-${k}`}
                                                                    aria-label={t("splitRemoveProperty", { n: k + 1 })}
                                                                    disabled={!editable || l.splits.length <= 2}
                                                                    onClick={() => setSplits(i, ss => ss.filter((_, j) => j !== k))}
                                                                    className="p-2 text-muted hover:text-error disabled:opacity-30 disabled:cursor-not-allowed cursor-pointer"
                                                                >
                                                                    <Trash2 size={14} />
                                                                </button>
                                                            </div>
                                                        );
                                                    })}
                                                    {editable && (
                                                        <button
                                                            type="button"
                                                            data-testid={`split-add-${i}`}
                                                            onClick={() => setSplits(i, ss => [...ss, newSplit()])}
                                                            className="flex items-center gap-1 text-xs font-semibold text-primary hover:underline cursor-pointer"
                                                        >
                                                            <Plus size={12} /> {t("splitAddProperty")}
                                                        </button>
                                                    )}
                                                </div>
                                            </td>
                                        </tr>
                                    )}
                                    </Fragment>
                                );
                            })}
                        </tbody>
                        <tfoot className="bg-input/60 border-t border-border">
                            <tr>
                                <td className={`${td} font-bold`} colSpan={columns - 2}>
                                    {t("netTotal")}
                                </td>
                                <td data-testid="net-total" className={`${td} text-end tabular-nums font-bold`}>
                                    {fmtAmount(totals.net)}
                                </td>
                                <td />
                            </tr>
                            {withVat && (
                                <tr>
                                    <td className={`${td} font-bold`} colSpan={columns - 2}>
                                        {t("vatTotal")}
                                    </td>
                                    <td data-testid="vat-total" className={`${td} text-end tabular-nums font-bold`}>
                                        {fmtAmount(totals.vat)}
                                    </td>
                                    <td />
                                </tr>
                            )}
                            <tr>
                                <td className={`${td} font-bold`} colSpan={columns - 2}>
                                    {t("grossTotal")}
                                </td>
                                <td data-testid="gross-total" className={`${td} text-end tabular-nums font-bold`}>
                                    {fmtAmount(totals.gross)}
                                </td>
                                <td />
                            </tr>
                        </tfoot>
                    </table>
                </div>
                {editable && !isRefund && (
                    <div className="px-4 py-3 border-t border-border">
                        <button
                            type="button"
                            data-testid="add-line"
                            onClick={() => setLines(ls => [...ls, newLine(propertyId)])}
                            className="flex items-center gap-2 text-xs font-semibold text-primary cursor-pointer"
                        >
                            <Plus size={14} />
                            {tLedger("addLine")}
                        </button>
                    </div>
                )}
                {type === "BPV" && editable && !isRefund && vendorId && manualLines && canPayVendorFirst && (
                    <div className="px-4 py-3 border-t border-border">
                        <button
                            type="button"
                            data-testid="bpv-vendor-mode"
                            onClick={toVendorFirst}
                            className="text-xs font-semibold text-primary hover:underline cursor-pointer"
                        >
                            {t("bpvVendorMode")}
                        </button>
                    </div>
                )}
            </div>
            )}

            {vatBlocked && editable && (
                <p id="voucher-vat-blocked" data-testid="vat-blocked" className="text-xs text-warning -mt-3">
                    {t("vatNeedsTrnHint", { vendor: vendor?.nameEn ?? "" })}
                </p>
            )}

            {/* Until a supplier is picked there are no invoices to show: say where the allocation panel comes from. */}
            {hasAllocationPanel && editable && !vendorId && !isRefund && (
                <p className="bg-surface border border-dashed border-border rounded-xl px-5 py-4 text-xs text-muted"
                    data-testid="allocate-pick-vendor">
                    {t("pickVendorForInvoices")}
                </p>
            )}

            {/* Allocate (BPV and PCN, spec §2/F14-40): which of the vendor's invoices this document settles. */}
            {vendorFirst && (
                <VendorPaymentPanel
                    items={payItems}
                    ticked={ticked}
                    allocations={vendorAllocations}
                    termsDays={vendor?.paymentTermsDays}
                    docDate={docDate}
                    headerPropertyId={propertyId}
                    propertyName={properties.name}
                    vendorName={vendorDisplayName}
                    amount={lines[0]?.amount ?? ""}
                    onToggle={toggleTick}
                    onAmount={typePaid}
                    onManual={toManualLines}
                />
            )}

            {hasAllocationPanel && editable && vendorId && !vendorFirst && (
                <div className="bg-surface border border-border rounded-xl shadow-sm overflow-hidden" data-testid="allocate-panel">
                    <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-3 border-b border-border">
                        <h3 className="text-xs font-bold text-foreground">{t("allocateTitle")}</h3>
                        <div className="flex items-center gap-3 text-xs">
                            <button
                                type="button"
                                data-testid="auto-allocate"
                                disabled={openItems.length === 0 || !(payableTotal > 0)}
                                onClick={() => {
                                    const fill = autoAllocate(openItems.map(i => ({ ...i, id: itemKey(i) })), payableTotal);
                                    setAllocate(Object.fromEntries(Object.entries(fill).map(([k, v]) => [k, v.toFixed(2)])));
                                }}
                                className="font-semibold text-primary cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed"
                            >
                                {t("autoAllocate")}
                            </button>
                            <button
                                type="button"
                                data-testid="leave-as-advance"
                                onClick={() => setAllocate({})}
                                className="font-semibold text-muted cursor-pointer"
                            >
                                {t("leaveAsAdvance")}
                            </button>
                        </div>
                    </div>
                    {openItems.length === 0 ? (
                        <p className="px-5 py-4 text-xs text-muted" data-testid="allocate-empty">{t("noOpenItems")}</p>
                    ) : (
                        <div className="overflow-x-auto">
                            <table className="w-full">
                                <thead className="bg-input/60">
                                    <tr>
                                        <th className={th}>{t("invoiceNumber")}</th>
                                        <th className={th}>{t("voucherNumber")}</th>
                                        <th className={th}>{t("dueDate")}</th>
                                        <th className={`${th} text-end`}>{t("openAmount")}</th>
                                        <th className={`${th} text-end`}>{t("allocateAmount")}</th>
                                    </tr>
                                </thead>
                                <tbody className="divide-y divide-border">
                                    {openItems.map(i => (
                                        <tr key={itemKey(i)} data-testid={`allocate-row-${i.invoiceNumber ?? i.id}`}>
                                            <td className={td}>{i.invoiceNumber}</td>
                                            <td className={`${td} font-mono`}>{i.docNumber ?? t("openingItem")}</td>
                                            <td className={td}>
                                                <bdi dir="ltr">{formatDate(i.dueDate)}</bdi>
                                                {daysOverdueAsOf(i.dueDate, docDate) > 0 && (
                                                    <span className="ms-2 text-[10px] text-error">{t("daysOverdue", { days: daysOverdueAsOf(i.dueDate, docDate) })}</span>
                                                )}
                                            </td>
                                            <td className={`${td} text-end tabular-nums`}><bdi dir="ltr">{fmtAmount(i.open)}</bdi></td>
                                            <td className={`${td} text-end`}>
                                                <input
                                                    aria-label={t("allocateAmount")}
                                                    data-testid={`allocate-amount-${i.invoiceNumber ?? i.id}`}
                                                    inputMode="decimal"
                                                    dir="ltr"
                                                    aria-invalid={moneyErr(allocate[itemKey(i)] ?? "") !== null}
                                                    className={`${field} w-32 text-end tabular-nums`}
                                                    value={allocate[itemKey(i)] ?? ""}
                                                    onChange={e => setAllocate(a => ({ ...a, [itemKey(i)]: e.target.value }))}
                                                />
                                                {moneyErr(allocate[itemKey(i)] ?? "") && (
                                                    <MoneyFieldError error={moneyErr(allocate[itemKey(i)] ?? "")!} />
                                                )}
                                            </td>
                                        </tr>
                                    ))}
                                </tbody>
                            </table>
                        </div>
                    )}
                    <div className="flex flex-wrap justify-end gap-6 px-5 py-3 border-t border-border text-xs" data-testid="allocate-summary">
                        <span>{t("allocatedTotal")}: <bdi dir="ltr" className="font-semibold tabular-nums">{fmtAmount(allocationTotal)}</bdi></span>
                        <span>{t("remainsAdvance")}: <bdi dir="ltr" className="font-semibold tabular-nums">{fmtAmount(Math.max(payableTotal - allocationTotal, 0))}</bdi></span>
                    </div>
                </div>
            )}

            {/* What this posted document settles, or is settled by, with a manual release. */}
            {status === "POSTED" && !amending && ownAllocations.length > 0 && (
                <div className="bg-surface border border-border rounded-xl shadow-sm overflow-hidden" data-testid="settlements-panel">
                    <h3 className="px-5 py-3 text-xs font-bold text-foreground border-b border-border">
                        {hasAllocationPanel ? t("settlesTitle") : t("settledByTitle")}
                    </h3>
                    <div className="overflow-x-auto">
                        <table className="w-full">
                            <thead className="bg-input/60">
                                <tr>
                                    <th className={th}>{hasAllocationPanel ? t("invoiceNumber") : t("voucherNumber")}</th>
                                    <th className={th}>{t("allocatedOn")}</th>
                                    <th className={`${th} text-end`}>{t("amount")}</th>
                                    <th className={th} />
                                </tr>
                            </thead>
                            <tbody className="divide-y divide-border">
                                {ownAllocations.map(a => {
                                    const lockedIn = isDateLocked(a.allocatedOn, booksLockedThrough);
                                    return (
                                        <tr key={a.id} data-testid={`settlement-${a.id}`}>
                                            <td className={`${td} font-mono`}>
                                                {hasAllocationPanel ? a.invoiceNumber ?? t("openingItem") : a.paymentNumber}
                                            </td>
                                            <td className={td}><bdi dir="ltr">{a.allocatedOn}</bdi></td>
                                            <td className={`${td} text-end tabular-nums`}><bdi dir="ltr">{fmtAmount(a.amount)}</bdi></td>
                                            <td className={`${td} text-end`}>
                                                {releasing?.id === a.id ? (
                                                    <div className="flex flex-wrap items-center justify-end gap-2">
                                                        <input
                                                            aria-label={t("releaseReason")}
                                                            data-testid="release-reason"
                                                            placeholder={t("releaseReason")}
                                                            className={`${field} w-48`}
                                                            value={releasing.reason}
                                                            onChange={e => setReleasing({ id: a.id, reason: e.target.value })}
                                                        />
                                                        <button
                                                            type="button"
                                                            data-testid="release-confirm"
                                                            disabled={busy || !releasing.reason.trim()}
                                                            onClick={releaseAllocation}
                                                            className="text-xs font-bold text-error cursor-pointer disabled:opacity-40"
                                                        >
                                                            {t("release")}
                                                        </button>
                                                        <button type="button" onClick={() => setReleasing(null)} className="text-xs text-muted cursor-pointer">
                                                            {tLedger("cancel")}
                                                        </button>
                                                    </div>
                                                ) : (
                                                    <button
                                                        type="button"
                                                        data-testid={`release-${a.id}`}
                                                        disabled={busy || lockedIn}
                                                        title={lockedIn ? t("releaseLocked", { date: formatDate(booksLockedThrough) }) : undefined}
                                                        onClick={() => setReleasing({ id: a.id, reason: "" })}
                                                        className="text-xs font-semibold text-primary cursor-pointer disabled:opacity-40 disabled:cursor-not-allowed"
                                                    >
                                                        {t("release")}
                                                    </button>
                                                )}
                                            </td>
                                        </tr>
                                    );
                                })}
                            </tbody>
                        </table>
                    </div>
                </div>
            )}

            {/* Attachments */}
            <div className="bg-surface border border-border rounded-xl shadow-sm p-5" data-testid="attachments-panel">
                <div className="flex items-center justify-between gap-3 mb-3">
                    <h3 className="text-xs font-bold text-foreground flex items-center gap-2">
                        <Paperclip size={14} />
                        {t("attachments")}
                    </h3>
                    {canManageAttachments(status) ? (
                        <label className="flex items-center gap-2 text-xs font-semibold text-primary cursor-pointer">
                            <Upload size={14} />
                            {t("addAttachment")}
                            <input
                                type="file"
                                data-testid="attachment-input"
                                aria-label={t("addAttachment")}
                                className="hidden"
                                accept={ATTACHMENT_ACCEPT}
                                /* Closed while anything is in flight; see
                                   `uploadAttachment` for what it prevents. */
                                disabled={busy}
                                onChange={e => {
                                    const f = e.target.files?.[0];
                                    if (f) uploadAttachment(f);
                                }}
                            />
                        </label>
                    ) : (
                        <span className="text-[10px] text-muted" data-testid="attachments-frozen">
                            {t("attachmentsFrozen")}
                        </span>
                    )}
                </div>
                <p className="text-[10px] text-muted mb-2">{t("attachmentTypes")}</p>
                {attachmentError && (
                    <p role="alert" data-testid="attachment-error" className="text-xs font-semibold text-error mb-2">
                        {attachmentError}
                    </p>
                )}
                <ul className="space-y-1">
                    {attachments.map(a => (
                        <li
                            key={a.id}
                            data-testid={`attachment-row-${a.id}`}
                            className="flex items-center justify-between gap-3 text-xs"
                        >
                            <a
                                href={voucherApi.attachments.downloadUrl(a.id)}
                                className="text-primary hover:underline cursor-pointer"
                            >
                                {a.name}
                            </a>
                            {canManageAttachments(status) && (
                                <button
                                    type="button"
                                    data-testid={`remove-attachment-${a.id}`}
                                    onClick={() =>
                                        run(async () => {
                                            await voucherApi.attachments.remove(a.id);
                                            setAttachments(prev => prev.filter(x => x.id !== a.id));
                                        })
                                    }
                                    className="text-muted hover:text-error cursor-pointer font-semibold"
                                >
                                    {t("removeAttachment")}
                                </button>
                            )}
                        </li>
                    ))}
                </ul>
            </div>

            {formError && (
                <p role="alert" data-testid="voucher-error" className="text-xs font-semibold text-error">
                    {formError}
                </p>
            )}

            {/* Actions */}
            <div className="flex flex-wrap items-center justify-end gap-3">
                {journalId && (
                    <Link
                        href={`/dashboard/finance/journals/${journalId}`}
                        data-testid="view-journal"
                        className="flex items-center gap-1.5 text-xs font-semibold text-primary hover:underline cursor-pointer me-auto"
                    >
                        <FileText size={13} />
                        {t("viewJournal")}
                    </Link>
                )}

                {amendedFromId && (
                    <Link
                        href={`/dashboard/finance/vouchers/${type === "BPV" ? "payment" : type === "PCN" ? "credit-note" : "purchase-invoice"}?id=${amendedFromId}`}
                        data-testid="amended-from"
                        className="text-xs font-semibold text-primary hover:underline cursor-pointer me-auto"
                    >
                        {t("amendedFrom", { number: amendedFromNumber ?? "…" })}
                    </Link>
                )}

                {blocker && editable && (
                    <p id={BLOCKER_ID} data-testid="voucher-blocker" className="text-xs font-medium text-warning me-auto">
                        {blocker}
                    </p>
                )}

                {canEditVoucher(status) && savedId && (
                    <button
                        type="button"
                        data-testid="delete-draft"
                        disabled={busy}
                        onClick={() => setConfirm("delete")}
                        className="px-5 py-2.5 rounded-lg text-xs font-semibold border border-border text-error cursor-pointer disabled:opacity-50"
                    >
                        {t("deleteDraft")}
                    </button>
                )}

                {canEditVoucher(status) && (
                    <button
                        type="button"
                        data-testid="save-draft"
                        disabled={busy || !!moneyProblem || dateTooFar}
                        onClick={saveDraft}
                        className="px-5 py-2.5 rounded-lg text-xs font-semibold border border-border text-foreground cursor-pointer disabled:opacity-50"
                    >
                        {busy ? <Loader2 size={14} className="animate-spin" /> : t("saveDraft")}
                    </button>
                )}

                {canEditVoucher(status) && (
                    <button
                        type="button"
                        data-testid="post-voucher"
                        disabled={!canPost}
                        aria-describedby={blocker ? BLOCKER_ID : undefined}
                        onClick={() => { statementCover.reset(); setCashNegativeNotice(null); setAllowNegativeCash(false); setConfirm("post"); }}
                        className="px-5 py-2.5 rounded-lg text-xs font-bold bg-primary text-primary-foreground cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                    >
                        {busy ? t("posting") : t("post")}
                    </button>
                )}

                {amending && (
                    <>
                        <button
                            type="button"
                            data-testid="cancel-amendment"
                            disabled={busy}
                            onClick={cancelAmend}
                            className="px-5 py-2.5 rounded-lg text-xs font-semibold border border-border text-foreground cursor-pointer disabled:opacity-50"
                        >
                            {t("cancelAmendment")}
                        </button>
                        <button
                            type="button"
                            data-testid="post-amendment"
                            disabled={!canPost}
                            aria-describedby={blocker ? BLOCKER_ID : undefined}
                            onClick={() => { statementCover.reset(); setCashNegativeNotice(null); setAllowNegativeCash(false); setConfirm("amend"); }}
                            className="px-5 py-2.5 rounded-lg text-xs font-bold bg-primary text-primary-foreground cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed"
                        >
                            {busy ? t("posting") : t("postAmendment")}
                        </button>
                    </>
                )}

                {/* A posted voucher is corrected by reversal, never edited: journal
                    entries are immutable, so an "edit" would put the document and
                    the ledger permanently out of step (VoucherService.amend). */}
                {canAmendVoucher(status) && !amending && (
                    <button
                        type="button"
                        data-testid="amend-voucher"
                        disabled={busy}
                        onClick={startAmend}
                        className="px-5 py-2.5 rounded-lg text-xs font-bold bg-primary text-primary-foreground cursor-pointer disabled:opacity-50"
                    >
                        {t("amend")}
                    </button>
                )}

                {/* F14-42: void — a posted voucher that should never have posted at
                    all, reversed with a reason and no replacement (unlike amend). */}
                {canVoidVoucher(status) && !amending && (
                    <button
                        type="button"
                        data-testid="void-voucher"
                        disabled={busy}
                        onClick={() => { setVoidDate(todayIso()); setVoidReason(""); setFormError(null); setConfirm("void"); }}
                        className="px-5 py-2.5 rounded-lg text-xs font-bold border border-danger text-danger cursor-pointer disabled:opacity-50"
                    >
                        {t("void")}
                    </button>
                )}
            </div>

            <ConfirmDialog
                isOpen={confirm === "post"}
                onClose={() => setConfirm(null)}
                onConfirm={postVoucher}
                isLoading={busy}
                title={t("post")}
                description={t("confirmPost", { date: formatDate(docDate) })}
                confirmText={t("post")}
                cancelText={tLedger("cancel")}
                confirmTestId="confirm-post"
                confirmDisabled={!!cashNegativeNotice && !allowNegativeCash}
            >
                {statementCover.notice && (
                    <StatementCoverNotice
                        notice={statementCover.notice}
                        checked={statementCover.notOnStatement}
                        onChange={statementCover.setNotOnStatement}
                        testIdPrefix="voucher-post"
                    />
                )}
                {cashNegativeNotice && (
                    <div className="space-y-1.5" data-testid="voucher-cash-negative-notice">
                        <p className="text-[11px] text-warning">{cashNegativeNotice}</p>
                        <label className="flex items-center gap-2 text-[11px] cursor-pointer">
                            <input
                                type="checkbox"
                                data-testid="voucher-allow-negative-cash"
                                checked={allowNegativeCash}
                                onChange={e => setAllowNegativeCash(e.target.checked)}
                            />
                            {tCommon("postAnyway")}
                        </label>
                    </div>
                )}
            </ConfirmDialog>

            <ConfirmDialog
                isOpen={confirm === "delete"}
                onClose={() => setConfirm(null)}
                onConfirm={deleteDraft}
                isLoading={busy}
                isDestructive
                title={t("deleteDraft")}
                description={t("confirmDeleteDraft")}
                confirmText={t("deleteDraft")}
                cancelText={tLedger("cancel")}
                confirmTestId="confirm-delete"
            />

            <ConfirmDialog
                isOpen={confirm === "amend"}
                onClose={() => setConfirm(null)}
                onConfirm={amend}
                isLoading={busy}
                title={t("postAmendment")}
                description={t("confirmAmend", { number: voucherNumber ?? "" })}
                confirmText={t("postAmendment")}
                cancelText={tLedger("cancel")}
                confirmTestId="confirm-amend"
                // VoucherService.amend calls fiscal.assertOpen(reversalDate) before
                // it writes anything, so the refusal belongs beside the field that
                // causes it rather than after the round trip. F14-41: the reason is
                // now @NotBlank on the server, and a reversal cannot predate the
                // voucher it reverses — both checked here so the button disables
                // instead of a 400 landing after the round trip.
                confirmDisabled={amendDateLocked || amendReasonBlank || amendDateBeforeDoc
                    || (!!cashNegativeNotice && !allowNegativeCash)}
            >
                <p className="text-xs text-muted">{t("amendHint")}</p>
                {hasAllocationPanel && reopened.length > 0 && (
                    <p role="alert" data-testid="amend-releases" className="text-xs font-semibold text-warning">
                        {t("amendReleases", { invoices: reopened.join(", ") })}
                    </p>
                )}
                <div>
                    <label className={fieldLabel} htmlFor="voucher-amend-date">
                        {tLedger("reverseDate")}
                    </label>
                    <input
                        id="voucher-amend-date"
                        data-testid="amend-date"
                        type="date"
                        className={field}
                        value={amendDate}
                        onChange={e => setAmendDate(e.target.value)}
                    />
                </div>
                <div>
                    <label className={fieldLabel} htmlFor="voucher-amend-reason">
                        {t("amendReason")}
                    </label>
                    <input
                        id="voucher-amend-reason"
                        data-testid="amend-reason"
                        className={field}
                        value={amendReason}
                        onChange={e => setAmendReason(e.target.value)}
                    />
                    {amendReasonBlank && (
                        <p className="text-[11px] text-muted mt-1" data-testid="amend-reason-hint">
                            {t("amendReasonRequired")}
                        </p>
                    )}
                </div>
                {amendDateLocked && (
                    <p role="alert" data-testid="amend-blocker" className="text-xs font-semibold text-warning">
                        {t("amendReversalLocked", { date: formatDate(booksLockedThrough) })}
                    </p>
                )}
                {!amendDateLocked && amendDateBeforeDoc && (
                    <p role="alert" data-testid="amend-date-before-doc" className="text-xs font-semibold text-warning">
                        {tCommon("errors.voucher.reverseBeforeDocument", { voucher: posted?.voucherNumber ?? "", docDate: formatDate(posted?.docDate) })}
                    </p>
                )}
                {statementCover.notice && (
                    <StatementCoverNotice
                        notice={statementCover.notice}
                        checked={statementCover.notOnStatement}
                        onChange={statementCover.setNotOnStatement}
                        testIdPrefix="voucher-amend"
                    />
                )}
                {cashNegativeNotice && (
                    <div className="space-y-1.5" data-testid="voucher-amend-cash-negative-notice">
                        <p className="text-[11px] text-warning">{cashNegativeNotice}</p>
                        <label className="flex items-center gap-2 text-[11px] cursor-pointer">
                            <input
                                type="checkbox"
                                data-testid="voucher-amend-allow-negative-cash"
                                checked={allowNegativeCash}
                                onChange={e => setAllowNegativeCash(e.target.checked)}
                            />
                            {tCommon("postAnyway")}
                        </label>
                    </div>
                )}
                {vendorId && <p className="sr-only">{vendorName(vendorId)}</p>}
            </ConfirmDialog>

            <ConfirmDialog
                isOpen={confirm === "void"}
                onClose={() => setConfirm(null)}
                onConfirm={voidVoucher}
                isLoading={busy}
                isDestructive
                title={t("void")}
                description={t("confirmVoid", { number: voucherNumber ?? "" })}
                confirmText={t("void")}
                cancelText={tLedger("cancel")}
                confirmTestId="confirm-void"
                confirmDisabled={!voidReason.trim() || (!!posted && voidDate < posted.docDate)}
            >
                <div>
                    <label className={fieldLabel} htmlFor="voucher-void-date">
                        {tLedger("reverseDate")}
                    </label>
                    <input
                        id="voucher-void-date"
                        data-testid="void-date"
                        type="date"
                        className={field}
                        value={voidDate}
                        onChange={e => setVoidDate(e.target.value)}
                    />
                </div>
                <div>
                    <label className={fieldLabel} htmlFor="voucher-void-reason">
                        {t("voidReason")}
                    </label>
                    <input
                        id="voucher-void-reason"
                        data-testid="void-reason"
                        className={field}
                        value={voidReason}
                        onChange={e => setVoidReason(e.target.value)}
                    />
                    {!voidReason.trim() && (
                        <p className="text-[11px] text-muted mt-1" data-testid="void-reason-hint">
                            {t("voidReasonRequired")}
                        </p>
                    )}
                </div>
                {!!posted && voidDate < posted.docDate && (
                    <p role="alert" data-testid="void-date-before-doc" className="text-xs font-semibold text-warning">
                        {tCommon("errors.voucher.reverseBeforeDocument", { voucher: posted?.voucherNumber ?? "", docDate: formatDate(posted?.docDate) })}
                    </p>
                )}
            </ConfirmDialog>
        </div>
    );
}
