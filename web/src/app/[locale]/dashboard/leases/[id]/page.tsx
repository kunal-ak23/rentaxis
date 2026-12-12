"use client";

import RatingBadge from "@/components/renters/rating/RatingBadge";
import { focusFirstInvalidMoney } from "@/components/ui/NumberInput";
import { useTabTitle } from "@/components/workspace/WorkspaceContext";
import { saveResponse } from "@/lib/download";
import { downloadChequeReceipt } from "@/components/cheques/receiptDownload";
import { useCallback, useEffect, useState } from "react";
import { ContractDocuments } from "@/components/leases/ContractDocuments";
import { ContractPackDownload } from "@/components/leases/ContractPackDownload";
import { useParams, useSearchParams } from "next/navigation";
import { useSession } from "next-auth/react";
import { useLocale, useTranslations } from "next-intl";
import { Link, useRouter } from "@/i18n/routing";
import {
    ArrowLeft, Ban, Banknote, BellRing, BookOpen, CalendarClock, Camera, CheckCircle, Download,
    DoorOpen,
    ArrowRightLeft, CircleSlash, FileMinus2, FileText, Gavel, Loader2, Mail, MinusCircle, Pencil, Phone, PlusCircle, RefreshCw, Save, Send, Sparkles, Trash2, Undo2, Upload, User, UserCog, Wrench, X,
} from "lucide-react";
import { accountsReviewApi, type AccountsReview } from "@/lib/api/accountsReview";
import AccountsReviewCard from "@/components/leases/AccountsReviewCard";
import SubmitToAccountsDialog from "@/components/leases/SubmitToAccountsDialog";
import ReturnToLeasingDialog from "@/components/leases/ReturnToLeasingDialog";
import { cn } from "@/lib/utils";
import { hasPermission, hasRole, type UserRole } from "@/lib/rbac";
import { formatCurrency } from "@/lib/format";
import { fmtAmount } from "@/lib/api/ledger";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import ActionsMenu from "@/components/ui/ActionsMenu";
import SideDrawer from "@/components/ui/SideDrawer";
import { availableLeaseActions, canGenerateContract as canGenerateContractFor, hasSettlement, leasePermsFor, splitLeaseActions, type LeaseActionId } from "@/lib/leases/leaseActions";
import { isVatLease } from "@/lib/leases/leaseVat";
import { resolveLeaseTab, type LeaseSectionId, type LeaseTab } from "@/lib/nav/routeMap";
import LeaseSection from "@/components/leases/LeaseSection";
import LeaseMetadataEditor from "../LeaseMetadataEditor";
import LeaseInteractionsPanel from "@/components/leases/LeaseInteractionsPanel";
import ContractHandoverPanel from "@/components/leases/ContractHandoverPanel";
import LeaseLinesGrid from "@/components/leases/LeaseLinesGrid";
import RentFreePeriodsCard from "@/components/leases/RentFreePeriodsCard";
import ChequeGrid, { draftRowsAreValid, toChequeRows } from "@/components/leases/ChequeGrid";
import ContractReceiptButton from "@/components/leases/ContractReceiptButton";
import { pendingChequeSummary } from "@/components/leases/pendingCheques";
import ChequeActionDialog, { type ChequeAction } from "@/components/cheques/ChequeActionDialog";
import { chequeApi } from "@/lib/api/leasing";
import type { RegisterAction } from "@/components/cheques/registerActions";
import BulkChequeUploadFlow, { isScannableRow } from "@/components/cheques/BulkChequeUploadFlow";
import PostLeaseDialog from "@/components/leases/PostLeaseDialog";
import { isLeaseChanged, withVersion } from "@/lib/leases/leaseVersion";
import { serverText } from "@/components/finance/bankrec/serverText";
import AmendLinesDialog from "@/components/leases/AmendLinesDialog";
import RenewLeaseDialog from "@/components/leases/RenewLeaseDialog";
import ExtendLeaseDialog from "@/components/leases/ExtendLeaseDialog";
import AddChargeDialog from "@/components/leases/AddChargeDialog";
import ReduceLeaseDialog from "@/components/leases/ReduceLeaseDialog";
import LeaseAssignmentCard from "@/components/leases/LeaseAssignmentCard";
import BadDebtCard from "@/components/leases/BadDebtCard";
import { badDebtsApi } from "@/lib/api/badDebts";
import { stillDueOf, writtenOffTotals } from "@/components/leases/writtenOff";
import TransferLeaseDialog from "@/components/leases/TransferLeaseDialog";
import LeaseHistoryStrip from "@/components/leases/LeaseHistoryStrip";
import LeaseAddendaPanel from "@/components/leases/LeaseAddendaPanel";
import NocPanel from "@/components/leases/NocPanel";
import LeaseIndexChecks from "@/components/rentalIndex/LeaseIndexChecks";
import LeaseJournalsTab from "@/components/leases/LeaseJournalsTab";
import LeasePenaltiesTab from "@/components/leases/LeasePenaltiesTab";
import RaisePenaltyDialog, { PENALTY_REASONS } from "@/components/penalties/RaisePenaltyDialog";
import ReceiveCashDialog from "@/components/cheques/ReceiveCashDialog";
import JournalVoucherDialog from "@/components/penalties/JournalVoucherDialog";
import CreditNoteDialog from "@/components/finance/CreditNoteDialog";
import GiveNoticeDialog from "@/components/leases/GiveNoticeDialog";
import HoldoverVacateDialog from "@/components/leases/HoldoverVacateDialog";
import RecognitionScheduleTab from "@/components/leases/RecognitionScheduleTab";
import VatScheduleTab from "@/components/leases/VatScheduleTab";
import { businessTodayIso } from "@/lib/businessDate";
import { defaultInstallmentsFor, fmtIsoDate, round2, toRows, totalsOf } from "@/components/leases/leaseMath";
import {
    ApiError, chargeTypeApi, leaseApi, settlementApi, terminationApi,
    type ChargeType, type Cheque, type ChequeWrite, type GiveNoticeInput, type LeaseAddendum, type LeaseDetail, type LeaseStatus, type SettlementResponse,
} from "@/lib/api/leasing";

/**
 * One tenancy contract, in the shape the client's accountant reads it: a
 * header, the particulars grid, the cheque grid, and the journals it has
 * written.
 *
 * The old page's centre of gravity was a payment schedule that the backend no
 * longer has — `PUT /leases/{id}/payment-schedule`, `/v1/payments/*` and
 * `PUT /leases/{id}/activate` are all gone. A lease no longer becomes ACTIVE
 * by a status change with no journal behind it: Post is the only path, which
 * is why it sits in the action bar behind a dry run rather than as a green
 * "Activate" button.
 */

type Renter = { id: string; nameEn: string; nameAr: string; email: string; phone: string; primaryLanguage: string };
type Attachment = { id: string; name: string; downloadName?: string; fileUrl: string; fileType: string; fileSize: number; uploadedAt: string };
type Ticket = { id: string; title: string; status: string; priority: string; category: string; createdAt: string };
// Which contracts have a settlement to open (and may generate one) lives in
// `src/lib/leases/leaseActions.ts` (hasSettlement, canGenerateContract).

/**
 * `[id]` catches anything, including the guessable `/leases/new` — which
 * isn't a route this app has (there is no dedicated new-lease page; drafting
 * happens through the wizard modal on the list). Rather than let "new" reach
 * `GET /leases/new` and surface the backend's raw "Invalid value for
 * parameter 'id'" (#47), recognize it up front and go straight to the
 * not-found panel this page already renders for a real 404/403.
 *
 * This intentionally does not validate the general id shape (e.g. requiring
 * a UUID) — ids elsewhere in this app's fixtures/tests are plain strings,
 * and the backend, not this page, is the source of truth for what a real
 * lease id looks like. Any other bad id reaches the API, and `loadLease`
 * maps its 400/404 to the same not-found panel.
 */
function looksLikeMissingRouteSegment(id: string): boolean {
    return id.trim().toLowerCase() === "new";
}

// Which statuses offer Renew, Terminate, Give notice, Raise penalty and the
// rest now lives in `src/lib/leases/leaseActions.ts`, with the service sets
// each mirrors (LeaseRenewalService.RENEWABLE, LeaseTerminationService.TERMINABLE,
// PenaltyAssessmentService.CHARGEABLE, SettlementService.SETTLEABLE).

const STATUS_COLORS: Record<string, string> = {
    ACTIVE: "bg-success/10 text-success border-success/20",
    DRAFT: "bg-input text-muted border-border",
    PENDING_SIGNATURE: "bg-warning/10 text-warning border-warning/20",
    TERMINATED: "bg-error/10 text-error border-error/20",
    EXPIRED: "bg-warning/10 text-warning border-warning/20",
    ON_HOLD: "bg-warning/10 text-warning border-warning/20",
    CLOSED: "bg-input text-muted border-border",
    NOTICE_GIVEN: "bg-warning/10 text-warning border-warning/20",
    RENEWED: "bg-info/10 text-info border-info/20",
};

const TICKET_STATUS_COLORS: Record<string, string> = {
    OPEN: "bg-warning/10 text-warning", ASSIGNED: "bg-info/10 text-info",
    IN_PROGRESS: "bg-primary/10 text-primary", RESOLVED: "bg-success/10 text-success",
    CLOSED: "bg-input text-muted", REOPENED: "bg-error/10 text-error",
};

/**
 * Spec §5: nine tabs became four — General · Cheques · Attachments · Activities
 * (PACT's names; the ids stay `overview|payments|documents|activity`). The old
 * tabs are sections inside them, and an old `?tab=journals` link lands on the
 * section it named (`resolveLeaseTab`).
 */
const TABS: LeaseTab[] = ["overview", "payments", "documents", "activity"];
type Tab = LeaseTab;
const TAB_LABEL: Record<Tab, string> = { overview: "tabOverview", payments: "tabPayments", documents: "tabDocuments", activity: "tabActivity" };

const DRAFTING: LeaseStatus[] = ["DRAFT", "PENDING_SIGNATURE"];

/**
 * What the recognition schedule has to add back to.
 *
 * Σ of the RENT-behaviour lines' **net** amounts, which is exactly what
 * `RecognitionService.build` (:714-738) cuts a segment from — only RENT
 * behaviour, only `netAmount`, VAT excluded, a non-positive line skipped. A
 * deposit or an admin fee is never recognised over time, so counting the
 * contract value here would make every schedule look short by the deposit.
 * Falls back to the header's own figure when the lines are not loaded.
 */
function rentOf(lease: LeaseDetail): number | null {
    const rent = lease.lines.filter(l => l.behaviour === "RENT" && (l.netAmount ?? 0) > 0);
    if (rent.length === 0) return lease.rentAmount;
    return Math.round(rent.reduce((s, l) => s + (l.netAmount ?? 0), 0) * 100) / 100;
}

export default function LeaseDetailPage() {
    const params = useParams();
    const searchParams = useSearchParams();
    const router = useRouter();
    const locale = useLocale();
    const leaseId = params.id as string;

    const t = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const tChequesReason = useTranslations("Cheques");
    const tMaster = useTranslations("MasterData");
    const tBulkUpload = useTranslations("bulkChequeUpload");
    const tSettlement = useTranslations("Settlement");
    const tRenewal = useTranslations("Renewal");
    const tA = useTranslations("LeaseActions");
    const tReview = useTranslations("AccountsReview");
    const tNoc = useTranslations("Noc");
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const userId = session?.user?.id as string | undefined;

    const canView = hasPermission(userRole, "canViewLeases");
    const canDraft = hasPermission(userRole, "canManageLeases");
    const canPost = hasPermission(userRole, "canPostLeases");
    const canRenew = hasPermission(userRole, "canRenewLeases");
    const canExtend = hasPermission(userRole, "canExtendLeases");
    const canCheques = hasPermission(userRole, "canManageCheques");
    const canCancelCheques = hasPermission(userRole, "canCancelCheques");
    const canSeeBadDebts = hasPermission(userRole, "canAccessFinance");
    const canGenerateContract = hasRole(userRole, ["SUPER_ADMIN", "TENANT_ADMIN"]);
    // Sandbox role test M2/M4: links and sections are offered only to roles whose
    // endpoint answers — a property manager cannot open a journal, an accountant
    // cannot list a contract's attachments.
    const canViewJournals = hasPermission(userRole, "canViewJournals");
    const canViewAttachments = hasPermission(userRole, "canViewLeaseAttachments");
    // The header's own gates (Terminate, Give notice, Settlement, Raise penalty…)
    // are read in `leasePermsFor` (src/lib/leases/leaseActions.ts).

    const [lease, setLease] = useState<LeaseDetail | null>(null);
    // Workspace tabs §6: the tab and the browser tab name the contract.
    useTabTitle(lease ? (lease.displayContractNumber ?? `${t("unit")} ${lease.unitIdentifier ?? ""}`.trim()) : null);
    const [cheques, setCheques] = useState<Cheque[]>([]);
    // Review of #452, I2: the grid as the server last returned it. The Post dialog prices
    // and posts the saved grid, so an edit still on screen (a merge) is saved before it opens.
    const [savedCheques, setSavedCheques] = useState<Cheque[]>([]);
    const fromServer = (grid: Cheque[]) => {
        setCheques(grid);
        setSavedCheques(grid);
    };
    const [chargeTypes, setChargeTypes] = useState<ChargeType[]>([]);
    const [renter, setRenter] = useState<Renter | null>(null);
    const [attachments, setAttachments] = useState<Attachment[]>([]);
    const [docError, setDocError] = useState<string | null>(null);
    const [tickets, setTickets] = useState<Ticket[]>([]);
    const [settlement, setSettlement] = useState<SettlementResponse | null>(null);
    // F15-22: what has been written off as bad debt, shown apart from the settlement's balance due.
    const [writtenOff, setWrittenOff] = useState({ total: 0, sinceMoveOut: 0 });
    const [loading, setLoading] = useState(true);
    const [banner, setBanner] = useState<string | null>(null);
    /** What a post, amendment or extension did that is worth knowing but is not an error (backend PR #372). */
    const [notices, setNotices] = useState<string[]>([]);
    const [error, setError] = useState<string | null>(null);
    // A role that passes the client-side `canView` precheck can still get a
    // real 403 from GET /leases/{id} — a cross-tenant id, e.g. — and that is
    // the same access-denied panel as the precheck, not the generic "not
    // found" one `error` otherwise falls into.
    const [forbidden, setForbidden] = useState(false);

    const [tab, setTab] = useState<Tab>(() => resolveLeaseTab(searchParams?.get("tab"), searchParams?.get("section")).tab);
    // The section a deep link (or "penalty raised") asked for; `seq` re-scrolls to the same one.
    const [focus, setFocus] = useState<{ section: LeaseSectionId | null; seq: number }>(
        () => ({ section: resolveLeaseTab(searchParams?.get("tab"), searchParams?.get("section")).section, seq: 0 }));
    const [postOpen, setPostOpen] = useState(false);
    // Client answer #2: the contract's place in accounts' approval, and its two moves.
    const [review, setReview] = useState<AccountsReview | null>(null);
    const [submitOpen, setSubmitOpen] = useState(false);
    const [returnOpen, setReturnOpen] = useState(false);
    const [amendOpen, setAmendOpen] = useState(false);
    const [renewOpen, setRenewOpen] = useState(false);
    const [extendOpen, setExtendOpen] = useState(false);
    const [addChargeOpen, setAddChargeOpen] = useState(false);
    const [reduceOpen, setReduceOpen] = useState(false);
    const [transferOpen, setTransferOpen] = useState(false);
    const [addenda, setAddenda] = useState<LeaseAddendum[]>([]);
    const [deleteOpen, setDeleteOpen] = useState(false);
    const [noticeOpen, setNoticeOpen] = useState(false);
    const [vacateOpen, setVacateOpen] = useState(false);
    const [noticeError, setNoticeError] = useState<string | null>(null);
    const [penaltyOpen, setPenaltyOpen] = useState(false);
    // QA-25: "Record payment" opens the cash receipt here, on the contract.
    const [cashReceiptOpen, setCashReceiptOpen] = useState(false);
    const [voucherOpen, setVoucherOpen] = useState(false);
    const [creditNoteOpen, setCreditNoteOpen] = useState(false);
    const [penaltyKey, setPenaltyKey] = useState(0);
    const [noticeBusy, setNoticeBusy] = useState(false);
    const [chequeAction, setChequeAction] = useState<{ action: ChequeAction; cheque: Cheque } | null>(null);
    const [chequeBusy, setChequeBusy] = useState(false);
    const [chequeError, setChequeError] = useState<string | null>(null);
    const [bulkUploadOpen, setBulkUploadOpen] = useState(false);
    // A row's own "Attach scan": the flow offers only that cheque as the target.
    const [scanRowId, setScanRowId] = useState<string | null>(null);
    const [drawer, setDrawer] = useState<"assignment" | "writeOff" | null>(null);
    const closeDrawer = useCallback(() => setDrawer(null), []);

    const [docName, setDocName] = useState("");
    const [uploadingDoc, setUploadingDoc] = useState(false);
    const [previewOpen, setPreviewOpen] = useState(false);
    const [previewBlobUrl, setPreviewBlobUrl] = useState<string | null>(null);
    const [previewLoading, setPreviewLoading] = useState(false);
    const [confirmSaving, setConfirmSaving] = useState(false);
    const [contractError, setContractError] = useState<string | null>(null);

    const loadLease = useCallback(async () => {
        setError(null);
        try {
            const detail = await leaseApi.get(leaseId);
            setLease(detail);
            fromServer(await leaseApi.cheques(leaseId));
            leaseApi.addenda(leaseId).then(setAddenda).catch(() => setAddenda([]));
            if (detail.renterId) {
                const r = await fetch(`/api/proxy/v1/renters/${detail.renterId}`);
                if (r.ok) setRenter(await r.json());
            }
            return detail;
        } catch (e) {
            if (e instanceof ApiError && e.status === 403) {
                setForbidden(true);
            } else if (e instanceof ApiError && (e.status === 400 || e.status === 404)) {
                // #47: a malformed id (`/leases/abc`, a truncated UUID from a
                // pasted link) is a 400 from the backend and an unknown one a
                // 404 — to the reader both mean "no such lease", not the raw
                // "Invalid value for parameter 'id'".
                setError(t("notFound"));
            } else {
                setError(e instanceof ApiError ? e.message : t("notFound"));
            }
            return null;
        }
    }, [leaseId, t]);

    const loadAttachments = useCallback(async () => {
        if (!canViewAttachments) return;
        const res = await fetch(`/api/proxy/v1/leases/${leaseId}/attachments`);
        if (res.ok) setAttachments(await res.json());
    }, [leaseId, canViewAttachments]);

    useEffect(() => {
        if (!canView && userRole) {
            setLoading(false);
            return;
        }
        if (looksLikeMissingRouteSegment(leaseId)) {
            setLoading(false);
            return;
        }
        let cancelled = false;
        (async () => {
            const detail = await loadLease();
            await loadAttachments().catch(() => {});
            chargeTypeApi.list(true).then(list => {
                if (!cancelled) setChargeTypes(list);
            }).catch(() => {});
            if (detail?.unitId) {
                const res = await fetch(`/api/proxy/v1/tickets?unitId=${encodeURIComponent(detail.unitId)}`);
                if (res.ok && !cancelled) setTickets(await res.json());
            }
            // A 404 here is "no settlement yet", which is the normal state for
            // a contract that ended last night — so the failure is swallowed
            // and the summary simply does not render.
            if (detail && hasSettlement(detail.status)) {
                const saved = await settlementApi.get(leaseId).catch(() => null);
                if (saved && !cancelled) setSettlement(saved);
            }
            if (!cancelled) setLoading(false);
        })();
        return () => {
            cancelled = true;
        };
    }, [canView, userRole, leaseId, loadLease, loadAttachments]);

    // The wizard posts and then lands here; the TCO number rides in on the URL
    // so the banner can name it without a second round trip.
    useEffect(() => {
        const posted = searchParams?.get("posted");
        if (posted) setBanner(t("postedBanner", { tco: posted }));
    }, [searchParams, t]);

    // An old `?tab=journals` is rewritten to the new `?tab=payments&section=journals`
    // in place, so the address bar shows what a bookmark of this view should hold.
    useEffect(() => {
        const raw = searchParams?.get("tab");
        if (!raw || (TABS as string[]).includes(raw)) return;
        const url = new URL(window.location.href);
        const { tab: next, section } = resolveLeaseTab(raw, url.searchParams.get("section"));
        url.searchParams.set("tab", next);
        if (section) url.searchParams.set("section", section);
        else url.searchParams.delete("section");
        window.history.replaceState(window.history.state, "", url.toString());
    }, [searchParams]);

    const selectTab = (next: Tab, section: LeaseSectionId | null = null) => {
        setTab(next);
        setFocus(f => ({ section, seq: f.seq + 1 }));
        const url = new URL(window.location.href);
        url.searchParams.set("tab", next);
        if (section) url.searchParams.set("section", section);
        else url.searchParams.delete("section");
        window.history.replaceState(window.history.state, "", url.toString());
    };

    /** One grid write; true when it landed (the draft's "Scan cheques" saves first, then opens). */
    const runCheques = async (fn: () => Promise<Cheque[] | ChequeWrite>): Promise<boolean> => {
        setChequeBusy(true);
        setChequeError(null);
        try {
            const r = await fn();
            if (Array.isArray(r)) {
                fromServer(r);
            } else {
                fromServer(r.cheques);
                // Review A M3: a grid write moved the lease's version; this tab holds the new one,
                // so its next save or its Post names it rather than refusing itself (409 lease.changed).
                const version = r.version;
                if (version != null) setLease(prev => (prev ? withVersion(prev, version) : prev));
            }
            return true;
        } catch (e) {
            if (isLeaseChanged(e)) {
                // Break-it R2 F3: the contract changed in another tab — say so and show it as it now is.
                setChequeError(serverText(tCommon, e) || (e as ApiError).message);
                await loadLease();
                return false;
            }
            setChequeError(e instanceof ApiError ? e.message : t("saveFailed"));
            return false;
        } finally {
            setChequeBusy(false);
        }
    };

    /**
     * Post: the grid on screen first, if it differs from the saved one; a refused save shows on
     * the grid. As Save cheques does, an amount the field refused is never saved (it reads as 0).
     */
    const openPost = async () => {
        if (lease && JSON.stringify(toChequeRows(cheques)) !== JSON.stringify(toChequeRows(savedCheques))) {
            if (focusFirstInvalidMoney(document)) return;
            if (!(await runCheques(() => leaseApi.saveCheques(leaseId, toChequeRows(cheques), lease.version)))) {
                selectTab("payments", "cheques");
                return;
            }
        }
        setPostOpen(true);
    };

    /** Submit to accounts: as Post, the grid on screen is saved first, so accounts get what is shown. */
    const openSubmit = async () => {
        if (lease && JSON.stringify(toChequeRows(cheques)) !== JSON.stringify(toChequeRows(savedCheques))) {
            if (focusFirstInvalidMoney(document)) return;
            if (!(await runCheques(() => leaseApi.saveCheques(leaseId, toChequeRows(cheques), lease.version)))) {
                selectTab("payments", "cheques");
                return;
            }
        }
        setSubmitOpen(true);
    };

    // Client answer #2: where the contract is in accounts' approval (staff only), read again
    // whenever the contract moves. A failure leaves the page as it was before the feature.
    const reviewKey = lease ? `${lease.id}:${lease.status}:${lease.version ?? ""}` : null;
    useEffect(() => {
        if (!reviewKey || !canView) {
            setReview(null);
            return;
        }
        let cancelled = false;
        accountsReviewApi.get(leaseId)
            .then(r => { if (!cancelled) setReview(r); })
            .catch(() => { if (!cancelled) setReview(null); });
        return () => { cancelled = true; };
    }, [reviewKey, leaseId, canView]);

    const handleChequeAction = async () => {
        setChequeAction(null);
        await loadLease();
    };

    /**
     * `receipt` streams a PDF rather than opening a form, so it is fetched and
     * saved here (QA-26); everything else is a dated action with notes and gets
     * the shared dialog.
     */
    const openChequeAction = (cheque: Cheque, action: RegisterAction) => {
        if (action === "receipt") {
            setChequeError(null);
            void downloadChequeReceipt(cheque.id, tChequesReason("receiptFailed")).then(problem => {
                if (problem) setChequeError(problem);
            });
            return;
        }
        setChequeAction({ action, cheque });
    };

    /**
     * ACTIVE → NOTICE_GIVEN. No journal, nothing handed back, every instrument
     * left where it was — but it changes the status three rule sets are keyed
     * on (`LeaseService.LIVE`, `ChequeService.POSTED`/`COLLECTABLE`,
     * `LeaseTerminationService.TERMINABLE`), so the page re-reads the lease
     * rather than assuming what came back.
     */
    const handleGiveNotice = async (input: GiveNoticeInput) => {
        setNoticeBusy(true);
        setNoticeError(null);
        try {
            await terminationApi.notice(leaseId, input);
            setNoticeOpen(false);
            await loadLease();
        } catch (e) {
            // Stay open: the dialog keeps what was typed and shows why.
            setNoticeError(e instanceof ApiError ? e.message : t("saveFailed"));
        } finally {
            setNoticeBusy(false);
        }
    };

    const handleDelete = async () => {
        try {
            await fetch(`/api/proxy/v1/leases/${leaseId}`, { method: "DELETE" }).then(async res => {
                if (!res.ok) {
                    const body = await res.json().catch(() => ({}));
                    throw new ApiError(res.status, body?.message || t("deleteFailed"));
                }
            });
            router.push("/dashboard/leases");
        } catch (e) {
            setError(e instanceof ApiError ? e.message : t("deleteFailed"));
            setDeleteOpen(false);
        }
    };

    const handlePreviewContract = async () => {
        setPreviewLoading(true);
        setContractError(null);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/generate-contract/preview`, { method: "POST" });
            if (res.ok) {
                const buf = await res.arrayBuffer();
                setPreviewBlobUrl(URL.createObjectURL(new Blob([buf], { type: "application/pdf" })));
                setPreviewOpen(true);
            } else {
                const body = await res.json().catch(() => ({}));
                setContractError(body?.message || body?.error || tMaster("failedGenerateContract"));
            }
        } catch {
            setContractError(tMaster("failedGenerateContract"));
        } finally {
            setPreviewLoading(false);
        }
    };

    const closePreview = () => {
        setPreviewOpen(false);
        if (previewBlobUrl) {
            URL.revokeObjectURL(previewBlobUrl);
            setPreviewBlobUrl(null);
        }
    };

    const handleConfirmContract = async () => {
        setConfirmSaving(true);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/generate-contract`, { method: "POST" });
            if (res.ok) {
                closePreview();
                await loadLease();
            } else {
                const body = await res.json().catch(() => ({}));
                setContractError(body?.message || tMaster("failedGenerateContract"));
            }
        } finally {
            setConfirmSaving(false);
        }
    };

    // Break-it R2 silent-mutation sweep: a refused upload/delete used to vanish without a word.
    const handleDocUpload = async (file: File) => {
        if (!docName.trim()) return;
        setUploadingDoc(true);
        setDocError(null);
        try {
            const fd = new FormData();
            fd.append("file", file);
            fd.append("name", docName);
            const res = await fetch(`/api/upload?path=/api/v1/leases/${leaseId}/attachments`, { method: "POST", body: fd });
            if (res.ok) {
                setDocName("");
                await loadAttachments();
            } else {
                setDocError(tMaster("documentUploadFailed", { name: file.name }));
            }
        } catch {
            setDocError(tMaster("documentUploadFailed", { name: file.name }));
        } finally {
            setUploadingDoc(false);
        }
    };

    const handleDocDelete = async (attachmentId: string) => {
        setDocError(null);
        try {
            const res = await fetch(`/api/proxy/v1/leases/attachments/${attachmentId}`, { method: "DELETE" });
            // A refused delete keeps the row: the list is only re-read when it went.
            if (res.ok) await loadAttachments();
            else setDocError(tMaster("documentDeleteFailed"));
        } catch {
            setDocError(tMaster("documentDeleteFailed"));
        }
    };

    // Combined receipt: the picked cleared rows as one PDF, named by the server.
    const downloadCombinedReceipt = async (ids: string[]) => {
        setChequeError(null);
        try {
            const res = await chequeApi.combinedReceipt(ids);
            if (!res.ok) {
                const body = await res.json().catch(() => null) as { message?: string } | null;
                setChequeError(body?.message || tChequesReason("combinedReceiptFailed"));
                return;
            }
            await saveResponse(res, "receipts.pdf");
        } catch {
            setChequeError(tChequesReason("combinedReceiptFailed"));
        }
    };

    const downloadBlob = async (url: string, name: string, failText: string) => {
        let res: Response;
        try {
            res = await fetch(url);
        } catch {
            setError(failText);
            return;
        }
        if (!res.ok) {
            // QA-01 review: a refusal (no contract yet, or one that cannot be produced) says so.
            let detail: string | null = null;
            try {
                const body = await res.json();
                detail = body?.message || null;
            } catch {}
            setError(detail || failText);
            return;
        }
        // The server names the file: the document's name plus its extension ("aadhar.pdf").
        await saveResponse(res, name);
    };

    if ((userRole && !canView) || forbidden) {
        return (
            <div className="text-center py-24" data-testid="lease-access-denied">
                <p className="text-sm text-muted">{t("accessDenied")}</p>
            </div>
        );
    }

    if (loading) {
        return (
            <div className="flex items-center justify-center py-24">
                <Loader2 className="w-6 h-6 animate-spin text-primary opacity-60" />
            </div>
        );
    }

    if (!lease) {
        return (
            <div className="text-center py-24">
                <p className="text-sm text-muted">{error ?? t("notFound")}</p>
                <Link href="/dashboard/leases" className="text-xs text-primary font-semibold mt-2 inline-block">
                    {t("backToLeases")}
                </Link>
            </div>
        );
    }

    // The earliest day a notice or a penalty incident can carry: the contract
    // date, or the start if earlier (Lease.earliestEventDate on the server).
    const earliestEventDate = [lease.contractDate, lease.startDate]
        .filter((d): d is string => !!d).sort()[0] ?? null;
    const drafting = DRAFTING.includes(lease.status);
    const chequeTally = pendingChequeSummary(cheques);
    const canOpenLedger = hasPermission(userRole, "canAccessFinance");
    const posted = !!lease.postedAt;
    const readOnly = lease.status === "RENEWED";
    const lineRows = toRows(lease.lines);
    const totals = totalsOf(lineRows, chargeTypes);

    // Client answer #2: absent review (still loading, or not staff) = the switch off, the old page.
    const waitingForAccounts = drafting && (review ? review.waitingForAccounts : !!lease.waitingForAccounts);
    const facts = {
        status: lease.status, posted, hasContract: !!lease.hasContract, transferredOut: !!lease.transferredToLeaseId,
        waitingForAccounts, approvalRequired: !!review?.approvalRequired,
    };
    const notStarted = !!lease.startDate && lease.startDate > businessTodayIso();
    const { primary, menu } = splitLeaseActions(availableLeaseActions(facts, leasePermsFor(userRole)), lease.status, { notStarted });
    // Each label is the expression the old header button rendered.
    type ActionSpec = { label: string; testId: string; icon: React.ElementType; onSelect?: () => void; href?: string; destructive?: boolean };
    const SPEC: Record<LeaseActionId, ActionSpec> = {
        edit: {
            label: tA("edit"), testId: "lease-edit", icon: Pencil,
            onSelect: () => {
                selectTab("overview");
                requestAnimationFrame(() => document.getElementById("lease-metadata-editor")?.scrollIntoView?.({ behavior: "smooth", block: "start" }));
            },
        },
        // With accounts, Post is accounts' approval: same dialog, same post.
        post: { label: waitingForAccounts ? tReview("approve") : t("postLease"), testId: "lease-post", icon: CheckCircle, onSelect: () => { void openPost(); } },
        submitToAccounts: { label: tReview("submit"), testId: "lease-submit-to-accounts", icon: Send, onSelect: () => { void openSubmit(); } },
        returnToLeasing: { label: tReview("return"), testId: "lease-return-to-leasing", icon: Undo2, onSelect: () => setReturnOpen(true), destructive: true },
        recordPayment: {
            label: tA("recordPayment"), testId: "lease-record-payment", icon: Banknote,
            onSelect: () => setCashReceiptOpen(true),
        },
        renew: { label: t("renew"), testId: "lease-renew", icon: Sparkles, onSelect: () => setRenewOpen(true) },
        settlement: { label: tSettlement("title"), testId: "lease-settle", icon: Banknote, href: `/dashboard/leases/${leaseId}/settlement` },
        extend: { label: t("extend"), testId: "lease-extend", icon: CalendarClock, onSelect: () => setExtendOpen(true) },
        amend: { label: t("amendLines"), testId: "lease-amend", icon: RefreshCw, onSelect: () => setAmendOpen(true) },
        addCharge: { label: t("addCharge"), testId: "lease-add-charge", icon: PlusCircle, onSelect: () => setAddChargeOpen(true) },
        transfer: { label: t("transfer.open"), testId: "lease-transfer", icon: ArrowRightLeft, onSelect: () => setTransferOpen(true) },
        assignment: { label: tA("assignment"), testId: "lease-assignment", icon: UserCog, onSelect: () => setDrawer("assignment") },
        reduce: { label: t("reduction.open"), testId: "lease-reduce", icon: MinusCircle, onSelect: () => setReduceOpen(true) },
        raisePenalty: { label: t("raisePenalty"), testId: "lease-raise-penalty", icon: Gavel, onSelect: () => setPenaltyOpen(true) },
        journalVoucher: { label: t("journalVoucher"), testId: "lease-journal-voucher", icon: BookOpen, onSelect: () => setVoucherOpen(true) },
        creditNote: { label: t("creditNote"), testId: "lease-credit-note", icon: FileMinus2, onSelect: () => setCreditNoteOpen(true) },
        giveNotice: {
            label: t("giveNotice"), testId: "lease-give-notice", icon: BellRing,
            onSelect: () => { setNoticeError(null); setNoticeOpen(true); },
        },
        terminate: { label: t("terminate"), testId: "lease-terminate", icon: Ban, href: `/dashboard/leases/${leaseId}/terminate`, destructive: true },
        writeOff: { label: tA("writeOff"), testId: "lease-write-off", icon: CircleSlash, onSelect: () => setDrawer("writeOff") },
        downloadContract: {
            label: tMaster("downloadContract"), testId: "lease-download-contract", icon: Download,
            // The contract endpoint (the executed copy when there is one, else the signed
            // contract) — this used to download the documents LIST as a ".pdf".
            onSelect: () => downloadBlob(`/api/proxy/v1/leases/${leaseId}/contract`, `contract-${leaseId.slice(0, 8)}.pdf`, t("contractDownloadFailed")),
        },
        ledger: { label: t("ledger"), testId: "lease-ledger", icon: BookOpen, href: `/dashboard/finance/tenant-ledger?view=tenant&renterId=${lease.renterId}&leaseId=${lease.id}` },
        delete: { label: t("deleteDraft"), testId: "lease-delete", icon: Trash2, onSelect: () => setDeleteOpen(true), destructive: true },
        holdoverVacate: { label: t("holdover.vacateAction"), testId: "lease-holdover-vacate", icon: DoorOpen, onSelect: () => setVacateOpen(true) },
        // Opens the preview; its Confirm saves the contract and moves a draft to Pending Signature.
        generateContract: {
            label: lease.status === "PENDING_SIGNATURE" ? tMaster("regenerateContract") : tMaster("generateContract"),
            testId: "lease-generate-contract", icon: Sparkles, onSelect: () => { void handlePreviewContract(); },
        },
    };

    return (
        <>
            <div className="flex flex-col gap-[18px]">
                {/* ── Header ─────────────────────────────────────────── */}
                <div className="flex items-start gap-5 flex-wrap">
                    <Link href="/dashboard/leases" className="p-2 rounded-lg hover:bg-input transition-colors text-muted hover:text-foreground">
                        <ArrowLeft size={18} />
                    </Link>
                    <div className="flex-1 min-w-[240px]">
                        <div className="flex items-center gap-3 flex-wrap">
                            <h1 className="mb-0 font-serif text-[26px] font-semibold tracking-tight">
                                {t("unit")} {lease.unitIdentifier}
                            </h1>
                            <span
                                data-testid="lease-status"
                                className={cn("px-2.5 py-1 rounded-lg text-[10px] font-semibold border", STATUS_COLORS[lease.status] ?? "bg-input text-muted border-border")}
                            >
                                {t(`leaseStatus.${lease.status}`)}
                            </span>
                            {waitingForAccounts && (
                                <span data-testid="lease-waiting-for-accounts" className="px-2.5 py-1 rounded-lg text-[10px] font-semibold bg-warning/10 text-warning border border-warning/30">
                                    {t("leaseStatus.WAITING_FOR_ACCOUNTS")}
                                </span>
                            )}
                            {lease.status === "PENDING_SIGNATURE" && lease.renterAcceptedAt && (
                                // #79: an accountant has to see the renter has signed
                                // before posting; the status alone does not say so.
                                <span data-testid="lease-renter-accepted" className="px-2.5 py-1 rounded-lg text-[10px] font-semibold bg-success/10 text-success border border-success/20">
                                    {t("acceptedByRenter", { date: fmtIsoDate(lease.renterAcceptedAt, locale) })}
                                </span>
                            )}
                            {lease.displayContractNumber && (
                                <span data-testid="lease-contract-number" className="px-2.5 py-1 rounded-lg text-[10px] font-semibold bg-primary/10 text-primary border border-primary/20">
                                    {t("contractNumber")} {lease.displayContractNumber}
                                </span>
                            )}
                        </div>
                        <p className="text-[12.5px] text-[var(--ink-500)]">{lease.propertyName}</p>
                        <div className="text-sm text-muted flex items-center gap-2 flex-wrap">
                            {lease.renterName}
                            {lease.renterId && <RatingBadge renterId={lease.renterId} compact />}
                        </div>
                        {lease.noticeDate && (
                            <p className="text-[11px] text-warning font-medium mt-0.5" data-testid="lease-notice-summary">
                                {t("noticeSummary", {
                                    party: t(`noticeParty.${lease.noticeGivenBy ?? "RENTER"}`),
                                    date: fmtIsoDate(lease.noticeDate, locale),
                                })}
                                {/* QA-37: once terminated, the termination date replaces the notice's intended move-out. */}
                                {lease.terminatedOn
                                    // A termination may be dated up to a year ahead: say it in the right tense.
                                    ? ` · ${t(lease.terminatedOn > businessTodayIso() ? "noticeTerminatesOn" : "noticeTerminatedOn",
                                        { date: fmtIsoDate(lease.terminatedOn, locale) })}`
                                    : lease.intendedMoveOutDate && ` · ${t("noticeMoveOut", { date: fmtIsoDate(lease.intendedMoveOutDate, locale) })}`}
                            </p>
                        )}
                        <div className="flex items-center gap-3 flex-wrap mt-1 text-[11px]">
                            {/* Spec §2: the two ends of a unit transfer, linked. */}
                            {lease.transferredFromLeaseId && (
                                <Link href={`/dashboard/leases/${lease.transferredFromLeaseId}`} className="text-primary hover:underline" data-testid="lease-transferred-from">
                                    {t("transfer.fromBanner", { date: lease.transferMoveDate ? fmtIsoDate(lease.transferMoveDate, locale) : "—" })}
                                </Link>
                            )}
                            {lease.transferredToLeaseId && (
                                <Link href={`/dashboard/leases/${lease.transferredToLeaseId}`} className="text-primary hover:underline" data-testid="lease-transferred-to">
                                    {lease.transferredToStatus === "DRAFT"
                                        ? t("transfer.pendingBanner", { unit: lease.transferredToUnit ?? "—" })
                                        : t("transfer.toBanner", { unit: lease.transferredToUnit ?? "—" })}
                                </Link>
                            )}
                            {lease.renewedFromLeaseId && (
                                <Link href={`/dashboard/leases/${lease.renewedFromLeaseId}`} className="text-primary hover:underline" data-testid="lease-renewed-from">
                                    {t("renewFrom", { number: lease.renewedFromLeaseId.slice(0, 8) })}
                                </Link>
                            )}
                            {posted && lease.postingJournalId && canViewJournals && (
                                <Link href={`/dashboard/finance/journals/${lease.postingJournalId}`} className="text-primary hover:underline" data-testid="lease-posting-journal">
                                    {t("viewJournal")} · {t("postedAt", { date: fmtIsoDate(lease.postedAt, locale) })}
                                </Link>
                            )}
                        </div>
                        {/* #100-e: the whole chain of renewals and transfers, not just the one-hop links above. */}
                        <LeaseHistoryStrip leaseId={lease.id} />
                        {/* Demo feedback 2026-09-29: what is still expected on this contract, one click from the Cheques tab. */}
                        {!drafting && (
                            <button
                                type="button"
                                data-testid="lease-pending-cheques"
                                title={t("pendingChequesHint")}
                                onClick={() => selectTab("payments", "cheques")}
                                className="mt-2 inline-flex flex-wrap items-center gap-x-3 gap-y-1 rounded-lg border border-border bg-input/40 px-3 py-1.5 text-[11.5px] font-semibold text-foreground hover:bg-input cursor-pointer text-start"
                            >
                                <span data-testid="lease-pending-cheques-pending">
                                    {t.rich("pendingCheques", {
                                        count: chequeTally.pending.count,
                                        amount: formatCurrency(chequeTally.pending.amount),
                                        n: (chunks: React.ReactNode) => <bdi dir="ltr" className="tabular-nums">{chunks}</bdi>,
                                    })}
                                </span>
                                {chequeTally.returned.count > 0 && (
                                    <span data-testid="lease-pending-cheques-returned" className="text-error">
                                        {/* PR #397 R1-P3-2: what is still owed, as the Bounced tile counts it; face value beside it when less is owed. */}
                                        {chequeTally.returned.amount !== chequeTally.returned.face
                                            ? t.rich("returnedChequesPartly", {
                                                count: chequeTally.returned.count,
                                                amount: formatCurrency(chequeTally.returned.amount),
                                                face: formatCurrency(chequeTally.returned.face),
                                                n: (chunks: React.ReactNode) => <bdi dir="ltr" className="tabular-nums">{chunks}</bdi>,
                                            })
                                            : t.rich("returnedCheques", {
                                                count: chequeTally.returned.count,
                                                amount: formatCurrency(chequeTally.returned.amount),
                                                n: (chunks: React.ReactNode) => <bdi dir="ltr" className="tabular-nums">{chunks}</bdi>,
                                            })}
                                    </span>
                                )}
                            </button>
                        )}
                    </div>

                    {/* ── Action bar ─────────────────────────────────── */}
                    {/*
                      Spec §5: at most three primary buttons, picked by status
                      (leaseActions.ts), and everything else under More actions.
                      Every action keeps the gate and the test id it had as a
                      header button; the parity matrix in leaseActions.test.ts
                      pins that nothing a role could reach was dropped.
                    */}
                    <div className="flex items-center gap-2 flex-wrap" data-testid="lease-actions">
                        <div className="flex items-center gap-2 flex-wrap" data-testid="lease-actions-primary">
                            {primary.map((id, i) => {
                                const s = SPEC[id];
                                const Icon = s.icon;
                                const cls = i === 0
                                    ? "flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:bg-primary/90 transition-all cursor-pointer"
                                    : "flex items-center gap-2 bg-input text-foreground border border-border px-4 py-2 rounded-lg text-xs font-semibold hover:bg-border transition-all cursor-pointer";
                                const body = <><Icon size={14} /> {s.label}</>;
                                return s.href
                                    ? <Link key={id} href={s.href} data-testid={s.testId} className={cls}>{body}</Link>
                                    : <button key={id} type="button" data-testid={s.testId} onClick={s.onSelect} className={cls}>{body}</button>;
                            })}
                        </div>
                        {drafting && !canPost && !primary.concat(menu).includes("submitToAccounts") && !waitingForAccounts && (
                            <span className="text-[11px] text-muted" data-testid="lease-needs-accountant">
                                {t("savedAsDraftNeedsAccountant")}
                            </span>
                        )}
                        <ActionsMenu
                            label={tA("moreActions")}
                            testId="lease-more-actions-menu"
                            triggerTestId="lease-more-actions"
                            items={menu.map(id => ({ id, ...SPEC[id] }))}
                        />
                    </div>
                </div>

                {review && (
                    <AccountsReviewCard review={review} drafting={drafting}
                        canPrintPack={canView} />
                )}
                {banner && (
                    <p className="rounded-xl bg-success/10 border border-success/30 px-4 py-2.5 text-xs text-success" data-testid="lease-banner">
                        {banner}
                    </p>
                )}
                {/* R1 P3-4: notices only change on the next post/amend/extend, so
                    they can be dismissed rather than outliving what raised them. */}
                {notices.length > 0 && (
                    <div className="flex items-start gap-2 rounded-xl bg-info/10 border border-info/30 px-4 py-2.5 text-xs text-info" data-testid="lease-notices">
                        <ul className="flex-1 space-y-1">
                            {notices.map((n, i) => <li key={i}>{n}</li>)}
                        </ul>
                        <button
                            type="button"
                            data-testid="lease-notices-dismiss"
                            aria-label={tMaster("close")}
                            onClick={() => setNotices([])}
                            className="shrink-0 rounded p-0.5 hover:bg-info/10 cursor-pointer"
                        >
                            <X size={14} />
                        </button>
                    </div>
                )}
                {error && (
                    <p className="rounded-xl bg-error/10 border border-error/30 px-4 py-2.5 text-xs text-error" data-testid="lease-error">
                        {error}
                    </p>
                )}
                {readOnly && (
                    <p className="rounded-xl bg-info/10 border border-info/30 px-4 py-2.5 text-xs text-info" data-testid="lease-read-only">
                        {t("readOnlyRenewed")}
                    </p>
                )}

                {/* ── Ribbon ─────────────────────────────────────────── */}
                <div className="bg-surface border border-border rounded-[var(--radius-lg)] p-5 grid grid-cols-2 md:grid-cols-5 gap-4">
                    <Ribbon label={t("startDate")} value={fmtIsoDate(lease.startDate, locale)} />
                    <Ribbon label={t("endDate")} value={fmtIsoDate(lease.endDate, locale)} />
                    {/* QA-16: the contract value leaves the refundable deposit out (it is held, not earned). */}
                    <Ribbon label={t("contractValue")} value={fmtAmount(lease.contractValue ?? round2(totals.net - totals.deposit))} />
                    <Ribbon label={t("contractValueInclVat")} value={fmtAmount(totals.contractInclVat)} />
                    {/* QA-35: only live post-dated cheques — not cash/transfer rows, replaced or cancelled ones. */}
                    <Ribbon label={t("paymentTerms")} testId="lease-ribbon-cheque-count" value={String(cheques.length
                        ? cheques.filter(c => c.mode === "PDC" && !c.replacedById && c.status !== "CANCELLED").length
                        : (lease.paymentTerms || 0))} />
                    {/* PR #359 R1: a credit addendum cut the rent — the contract as signed and what is charged now. */}
                    {lease.currentRentAmount != null && lease.rentAmount != null
                        && Math.abs(lease.currentRentAmount - lease.rentAmount) >= 0.005 && (
                        <>
                            <Ribbon label={t("contractRent")} value={fmtAmount(lease.rentAmount)} />
                            <Ribbon label={t("currentRent")} value={fmtAmount(lease.currentRentAmount)} testId="lease-current-rent" />
                        </>
                    )}
                </div>

                {/* ── Tabs ───────────────────────────────────────────── */}
                <div className="flex gap-1 border-b border-border overflow-x-auto" role="tablist" aria-label={tA("tabsLabel")}>
                    {TABS.map(key => (
                        <button
                            key={key}
                            type="button"
                            role="tab"
                            aria-selected={tab === key}
                            onClick={() => selectTab(key)}
                            data-testid={`lease-tab-${key}`}
                            className={cn(
                                "px-3.5 py-2.5 text-[13.5px] font-medium -mb-px whitespace-nowrap cursor-pointer transition-colors",
                                tab === key
                                    ? "text-foreground font-semibold border-b-2 border-[var(--gold-500)]"
                                    : "text-[var(--ink-500)] hover:text-foreground",
                            )}
                        >
                            {tA(TAB_LABEL[key])}
                        </button>
                    ))}
                </div>

                {tab === "overview" && (
                    <div className="space-y-6">
                        {/* Review #536 r1 M2: not while accounts hold the contract (its money is locked server-side). */}
                        {drafting && canDraft && !readOnly && !waitingForAccounts && (
                            <div id="lease-metadata-editor" className="scroll-mt-4">
                                <LeaseMetadataEditor
                                    lease={lease}
                                    chargeTypes={chargeTypes}
                                    onSaved={async () => {
                                        await loadLease();
                                    }}
                                    onStale={() => { void loadLease(); }}
                                />
                            </div>
                        )}

                        <div className="grid grid-cols-1 lg:grid-cols-3 gap-6 min-w-0">
                            <div className="space-y-6 min-w-0">
                                {/* The number after the label, as the header badge shows it; the label alone on a draft. */}
                                <Card title={lease.displayContractNumber ? `${t("contractNumber")} ${lease.displayContractNumber}` : t("contractNumber")}
                                    icon={<FileText size={13} />}>
                                    <Detail label={t("contractDate")} value={fmtIsoDate(lease.contractDate, locale)} />
                                    {/* Owner ruling 2026-09-29: one date, the contract date. An agreement
                                        date is shown only when it differs (imported or older contracts). */}
                                    {lease.agreementDate && lease.agreementDate.slice(0, 10) !== (lease.contractDate ?? "").slice(0, 10) && (
                                        <Detail label={t("agreementDate")} value={fmtIsoDate(lease.agreementDate, locale)} />
                                    )}
                                    <Detail
                                        label={t("gracePeriodDays")}
                                        value={lease.gracePeriodOverridden === false
                                            ? t("graceFromProperty", { days: lease.gracePeriodDays ?? 0 })
                                            : lease.gracePeriodOverridden === true
                                                ? t("graceSetOnLease", { days: lease.gracePeriodDays ?? 0 })
                                                : String(lease.gracePeriodDays ?? 0)}
                                    />
                                    {/* Client meeting 1 Dec 2026: the contract's free grace period, contract text only. */}
                                    {lease.graceStartDate && lease.graceEndDate && (
                                        <Detail label={t("graceContractPeriod")} value={
                                            t("graceContractPeriodValue", {
                                                start: fmtIsoDate(lease.graceStartDate, locale),
                                                end: fmtIsoDate(lease.graceEndDate, locale),
                                            }) + (lease.graceClauseInAddendum ? ` · ${t("graceClauseOnContract")}` : "")
                                        } />
                                    )}
                                    <Detail label={t("firstDueDate")} value={fmtIsoDate(lease.firstDueDate, locale)} />
                                    <Detail label={t("paymentMethod")} value={
                                        // QA-33: the method in the page's language, not the enum.
                                        lease.paymentMethod === "CHEQUE" ? t("methodCheque")
                                            : lease.paymentMethod === "ONLINE" ? t("methodOnline")
                                                : lease.paymentMethod === "CASH" ? t("methodCash")
                                                    : lease.paymentMethod === "BANK_TRANSFER" ? t("methodBankTransfer")
                                                        : lease.paymentMethod ?? "—"} />
                                    {/* F14-33: the Ejari in force (latest registered addendum), with the
                                        contract's own registration beside it when they differ. */}
                                    <Detail label={t("ejariNumber")} value={lease.currentEjari || lease.ejariNumber || "—"} />
                                    {/* Spec §4a: the rent change this renewal made. */}
                                    {/* PR #509: an extension compares annual rents, as the contract and the approval form do. */}
                                    {lease.renewalPreviousRent != null && lease.renewalAnnual && lease.renewalAnnualFrom != null
                                        && lease.renewalAnnualTo != null && lease.renewalAnnualPercent != null && (
                                        <p className="text-[11px] text-muted text-end tabular-nums" data-testid="lease-renewal-revised" data-annual="true">
                                            {tRenewal.rich("revisedAnnual", {
                                                n: (chunks: React.ReactNode) => <bdi dir="ltr">{chunks}</bdi>,
                                                from: fmtAmount(lease.renewalAnnualFrom),
                                                to: fmtAmount(lease.renewalAnnualTo),
                                                change: `${lease.renewalAnnualPercent >= 0 ? "+" : ""}${Number(lease.renewalAnnualPercent).toFixed(2)}%`,
                                            })}
                                        </p>
                                    )}
                                    {lease.renewalPreviousRent != null && !lease.renewalAnnual && (
                                        <p className="text-[11px] text-muted text-end tabular-nums" data-testid="lease-renewal-revised">
                                            {tRenewal.rich("revised", {
                                                n: (chunks: React.ReactNode) => <bdi dir="ltr">{chunks}</bdi>,
                                                from: fmtAmount(lease.renewalPreviousRent),
                                                // Net to net (PR #358 R1 P2-3).
                                                to: fmtAmount(((r) => (r?.grossAmount ?? 0) - (r?.discountAmount ?? 0))(
                                                    lease.lines.find(l => l.behaviour === "RENT" && !l.addendumId))),
                                                change: `${(lease.renewalChangePercent ?? 0) >= 0 ? "+" : ""}${Number(lease.renewalChangePercent ?? 0).toFixed(2)}%`,
                                            })}
                                        </p>
                                    )}
                                    {lease.ejariNumber && lease.currentEjari && lease.currentEjari !== lease.ejariNumber && (
                                        <p className="text-[11px] text-muted text-end" data-testid="lease-ejari-original">
                                            {t("ejariOriginal", { number: lease.ejariNumber })}
                                        </p>
                                    )}
                                    {/* Final review I2 (spec 2026-11-25 §9): the stored rental index checks; staff only. */}
                                    <LeaseIndexChecks leaseId={lease.id} refreshKey={lease.version} />
                                </Card>

                                {renter && (
                                    <Card title={t("renter")} icon={<User size={13} />}>
                                        <Detail label={t("renter")} value={renter.nameEn} />
                                        {renter.nameAr && <Detail label={t("renter")} value={renter.nameAr} rtl />}
                                        <Detail label="" icon={<Mail size={10} />} value={renter.email || "—"} />
                                        <Detail label="" icon={<Phone size={10} />} value={renter.phone || "—"} />
                                    </Card>
                                )}
                            </div>

                            <div className="lg:col-span-2 space-y-6 min-w-0">
                                <LeaseLinesGrid
                                    lines={lineRows}
                                    chargeTypes={chargeTypes}
                                    editable={false}
                                    // Review of #393: only a posted contract links — a draft has no
                                    // ledger rows, and without leaseId the link would list other
                                    // contracts' entries on the account. No `to`: leaseId already
                                    // narrows to this contract, and its settlement, refund or late
                                    // clearance can post after the term ends.
                                    ledgerLink={canOpenLedger && posted ? {
                                        leaseId: lease.id,
                                        from: [lease.contractDate, lease.startDate].filter(Boolean).sort()[0] ?? null,
                                    } : undefined}
                                />

                                {/* Spec §4b: rent-free windows — editable on a DRAFT. */}
                                <RentFreePeriodsCard
                                    lease={lease}
                                    editable={lease.status === "DRAFT" && canDraft && !waitingForAccounts}
                                    onSaved={async () => { await loadLease(); }}
                                    onStale={() => { void loadLease(); }}
                                />

                            </div>
                        </div>

                    </div>
                )}

                {tab === "payments" && (
                    <div className="space-y-4">
                        <LeaseSection id="cheques" title={tA("sectionCheques")} defaultOpen={true} lazy={false} forceOpen={focus.section === "cheques"} focusSeq={focus.seq}>
                            <div className="space-y-2">
                                {/* Plan A6: the whole set handed over at posting, on one receipt (staff who run cheques). */}
                                {posted && canCheques && <ContractReceiptButton leaseId={leaseId} />}
                                <ChequeGrid
                                    cheques={cheques}
                                    editable={drafting && canCheques && !readOnly && !waitingForAccounts}
                                    onChange={setCheques}
                                    onGenerate={req => runCheques(() => leaseApi.generateCheques(leaseId, req, lease.version))}
                                    onGenerateNumbers={(n, micr) => runCheques(() => leaseApi.generateChequeNumbers(leaseId, n, micr))}
                                    propertyId={lease.propertyId}
                                    contractValueInclVat={totals.inclVat}
                                    contractVat={totals.vat}
                                    // F15-04: capped at the charged months when the term has rent-free windows.
                                    defaultInstallments={defaultInstallmentsFor(lease.paymentTerms,
                                        lease.firstDueDate ?? lease.startDate, lease.endDate, lease.rentFreePeriods)}
                                    defaultFirstDueDate={lease.firstDueDate ?? lease.startDate}
                                    defaultDistribution={lease.installmentDistribution}
                                    busy={chequeBusy}
                                    error={chequeError}
                                    onRowAction={canCheques ? openChequeAction : undefined}
                                    onCombinedReceipt={canCheques ? downloadCombinedReceipt : undefined}
                                    onScanRow={canCheques && !waitingForAccounts ? c => { setScanRowId(c.id); setBulkUploadOpen(true); } : undefined}
                                    canCancelCheques={canCancelCheques}
                                    // Every row action is a transition, and
                                    // `requireCollectable` gates all of them
                                    // on the LEASE's status. This page has it
                                    // in hand, so it passes it.
                                    leaseStatus={lease.status}
                                    settlementFinalized={settlement?.status === "FINALIZED"}
                                />
                                {drafting && canCheques && !readOnly && !waitingForAccounts && cheques.length > 0 && (
                                    <button
                                        type="button"
                                        data-testid="lease-save-cheques"
                                        onClick={() => {
                                            // Break-it round 1 (money) F1: never save a refused amount as the 0 it reports.
                                            if (focusFirstInvalidMoney(document)) return;
                                            runCheques(() => leaseApi.saveCheques(leaseId, toChequeRows(cheques), lease.version));
                                        }}
                                        disabled={chequeBusy || !draftRowsAreValid(cheques)}
                                        className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
                                    >
                                        <Save size={12} /> {t("saveCheques")}
                                    </button>
                                )}
                                {drafting && canCheques && !readOnly && !waitingForAccounts && cheques.some(isScannableRow) && (
                                    // Restored (lost in the v2 rebuild): scan the paper cheques onto a draft's grid.
                                    // Saved first — a scan attaches to a saved row — and the contract is read back after.
                                    <button
                                        type="button"
                                        data-testid="lease-scan-cheques"
                                        onClick={async () => {
                                            if (focusFirstInvalidMoney(document)) return;
                                            if (await runCheques(() => leaseApi.saveCheques(leaseId, toChequeRows(cheques), lease.version))) {
                                                setScanRowId(null);
                                                setBulkUploadOpen(true);
                                            }
                                        }}
                                        disabled={chequeBusy || !draftRowsAreValid(cheques)}
                                        className="ms-2 inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
                                    >
                                        <Camera size={12} /> {t("scanCheques")}
                                    </button>
                                )}
                                {!drafting && canCheques && cheques.some(c => c.status === "REGISTERED" && c.mode === "PDC") && (
                                    <button
                                        type="button"
                                        data-testid="lease-bulk-upload-cheques"
                                        onClick={() => { setScanRowId(null); setBulkUploadOpen(true); }}
                                        className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer"
                                    >
                                        <Upload size={12} /> {tBulkUpload("entryButton")}
                                    </button>
                                )}
                            </div>
                        </LeaseSection>
                        <LeaseSection id="penalties" title={tA("sectionPenalties")} defaultOpen={true} forceOpen={focus.section === "penalties"} focusSeq={focus.seq}>
                            <LeasePenaltiesTab key={penaltyKey} leaseId={leaseId} userRole={userRole} minDate={earliestEventDate} />
                        </LeaseSection>
                        {canViewJournals && (
                        <LeaseSection id="journals" title={tA("sectionJournals")} defaultOpen={false} forceOpen={focus.section === "journals"} focusSeq={focus.seq}>
                            <LeaseJournalsTab leaseId={leaseId} renterId={lease.renterId} renterName={lease.renterName} />
                        </LeaseSection>
                        )}
                        <LeaseSection id="recognition" title={tA("sectionRecognition")} defaultOpen={false} forceOpen={focus.section === "recognition"} focusSeq={focus.seq}>
                            <div data-testid="lease-recognition">
                                <RecognitionScheduleTab
                                    leaseId={leaseId}
                                    contractRent={rentOf(lease)}
                                    // A truncated schedule is meant to be shorter than
                                    // the contract's rent, so the tab reports progress
                                    // instead of flagging a mismatch that is not one.
                                    terminated={lease.terminatedOn != null}
                                />
                            </div>
                        </LeaseSection>
                        {/* The VAT schedule only exists for a contract that charges VAT (spec 2026-09-24 §1). */}
                        {totals.vat > 0 && (
                            <LeaseSection id="vat" title={tA("sectionVat")} defaultOpen={false} forceOpen={focus.section === "vat"} focusSeq={focus.seq}>
                                <div data-testid="lease-vat-schedule">
                                    <VatScheduleTab
                                        leaseId={leaseId}
                                        contractVat={totals.vat}
                                        terminated={lease.terminatedOn != null}
                                        vatTiming={lease.vatTiming}
                                        leaseStatus={lease.status}
                                        userRole={userRole}
                                    />
                                </div>
                            </LeaseSection>
                        )}
                    </div>
                )}

                {tab === "documents" && (
                    <div className="space-y-4">
                        <LeaseSection id="contract" title={tA("sectionContract")} defaultOpen={true} forceOpen={focus.section === "contract"} focusSeq={focus.seq}>
                            <div className="bg-surface rounded-xl border border-border overflow-hidden">
                                <div className="px-5 py-3.5 border-b border-border bg-[var(--sand-50)]">
                                    <h2 className="text-xs font-semibold text-muted uppercase tracking-wider flex items-center gap-2" data-testid="lease-documents-contract-heading">
                                        <FileText size={13} /> {tMaster("contractNumber")}
                                        {lease.displayContractNumber && <bdi dir="ltr">{lease.displayContractNumber}</bdi>}
                                    </h2>
                                </div>
                                <div className="px-5 py-4 space-y-4">
                                    <div className="flex flex-wrap gap-3">
                                        {canGenerateContract && canGenerateContractFor(lease.status) && (
                                            <button
                                                onClick={handlePreviewContract}
                                                disabled={previewLoading}
                                                className="inline-flex items-center gap-2 px-4 py-2 rounded-xl text-sm font-semibold border border-primary text-primary hover:bg-primary/5 transition-colors cursor-pointer disabled:opacity-50"
                                            >
                                                {previewLoading ? <Loader2 size={14} className="animate-spin" /> : <FileText size={14} />}
                                                {tMaster("generatePreview")}
                                            </button>
                                        )}
                                        {/* Client, 5 Dec 2026: the whole contract pack in one PDF (admins only: it carries the internal forms). */}
                                        {canGenerateContract && <ContractPackDownload leaseId={leaseId} />}
                                        {/* Break-it R4: only where the Settlement action is offered (same rule). */}
                                        {primary.concat(menu).includes("settlement") && (
                                            <Link
                                                href={`/dashboard/leases/${leaseId}/settlement`}
                                                data-testid="lease-view-settlement"
                                                className="inline-flex items-center gap-2 px-4 py-2 rounded-xl text-sm font-semibold border border-border text-foreground hover:bg-input transition-colors"
                                            >
                                                {tMaster("viewSettlement")}
                                            </Link>
                                        )}
                                    </div>
                                    {contractError && <p className="text-xs text-error">{contractError}</p>}
                                    <ContractDocuments leaseId={leaseId} canIssue={canGenerateContract && !!lease.postedAt} leaseStatus={lease.status}
                                        refreshKey={`${lease.status}:${lease.version ?? ""}:${lease.contractNumber ?? ""}:${lease.renterAcceptedAt ?? ""}:${lease.postedAt ?? ""}`} />
                                    {lease.ejariNumber && (
                                        <p className="text-xs text-muted">
                                            <span className="font-medium text-foreground">{t("ejariNumber")}:</span> {lease.ejariNumber}
                                        </p>
                                    )}
                                </div>
                            </div>
                        </LeaseSection>
                        {/* Final settlement brief (4 Dec 2026): the NOC, once the contract is signed. */}
                        {canView && lease.status !== "DRAFT" && lease.status !== "PENDING_SIGNATURE" && (
                        <LeaseSection id="noc" title={tNoc("title")} defaultOpen={true} forceOpen={focus.section === "noc"} focusSeq={focus.seq}>
                            <div className="bg-surface rounded-xl border border-border p-4">
                                <NocPanel leaseId={leaseId} userRole={userRole} userId={userId} />
                            </div>
                        </LeaseSection>
                        )}
                        {/* Client item B1: the paper file's way from leasing to accounts, once the contract is posted. */}
                        {canView && lease.status !== "DRAFT" && lease.status !== "PENDING_SIGNATURE" && (
                            <LeaseSection id="handover" title={tA("sectionHandover")} defaultOpen={true} forceOpen={focus.section === "handover"} focusSeq={focus.seq}>
                                <ContractHandoverPanel leaseId={lease.id} role={userRole} />
                            </LeaseSection>
                        )}
                        {canViewAttachments && (
                        <LeaseSection id="attachments" title={tA("sectionAttachments")} defaultOpen={true} forceOpen={focus.section === "attachments"} focusSeq={focus.seq}>
                            <div className="bg-surface rounded-xl border border-border">
                                <div className="px-5 py-3.5 border-b border-border">
                                    <h2 className="text-xs font-semibold text-muted uppercase tracking-wider flex items-center gap-2">
                                        <FileText size={13} /> {tMaster("supportingDocuments")}
                                    </h2>
                                </div>
                                <div className="p-4">
                                    {docError && (
                                        <p role="alert" data-testid="lease-doc-error" className="mb-3 text-xs text-error">{docError}</p>
                                    )}
                                    {attachments.length > 0 ? (
                                        <div className="space-y-2 mb-4">
                                            {attachments.map(doc => (
                                                <div key={doc.id} className="flex items-center justify-between bg-input/50 rounded-lg px-3 py-2 border border-border">
                                                    <div className="min-w-0">
                                                        <p className="text-xs font-medium text-foreground truncate">{doc.name}</p>
                                                        <p className="text-[10px] text-muted">{(doc.fileSize / 1024).toFixed(0)} KB</p>
                                                    </div>
                                                    <div className="flex items-center gap-2 shrink-0">
                                                        <button
                                                            onClick={() => downloadBlob(`/api/proxy/v1/leases/attachments/${doc.id}/download`, doc.downloadName ?? doc.name, t("documentDownloadFailed"))}
                                                            aria-label={tMaster("download")}
                                                            className="p-1 text-primary hover:text-primary/80 cursor-pointer"
                                                        >
                                                            <Download size={13} />
                                                        </button>
                                                        <button
                                                            onClick={() => handleDocDelete(doc.id)}
                                                            aria-label={tMaster("delete")}
                                                            className="p-1 text-error hover:text-error/80 cursor-pointer"
                                                        >
                                                            <Trash2 size={13} />
                                                        </button>
                                                    </div>
                                                </div>
                                            ))}
                                        </div>
                                    ) : (
                                        <p className="text-xs text-muted text-center py-3">{tMaster("noDocumentsYet")}</p>
                                    )}
                                    <div className="flex items-center gap-2 pt-2 border-t border-border">
                                        <input
                                            type="text"
                                            value={docName}
                                            onChange={e => setDocName(e.target.value)}
                                            placeholder={tMaster("documentNamePlaceholder")}
                                            className="flex-1 border border-border rounded-lg bg-surface px-3 py-1.5 text-xs text-foreground focus:ring-2 focus:ring-primary/20 focus:outline-none"
                                        />
                                        <label
                                            className={cn(
                                                "flex items-center gap-1 px-2.5 py-1.5 rounded-lg text-[10px] font-semibold transition-colors shrink-0",
                                                docName.trim() && !uploadingDoc ? "bg-primary text-primary-foreground cursor-pointer" : "bg-input text-muted cursor-not-allowed",
                                            )}
                                        >
                                            {uploadingDoc ? <Loader2 size={11} className="animate-spin" /> : <Upload size={11} />}
                                            {tMaster("attachFile")}
                                            <input
                                                type="file"
                                                className="hidden"
                                                disabled={!docName.trim() || uploadingDoc}
                                                onChange={e => {
                                                    const f = e.target.files?.[0];
                                                    if (f) handleDocUpload(f);
                                                    if (e.target) e.target.value = "";
                                                }}
                                            />
                                        </label>
                                    </div>
                                </div>
                            </div>
                        </LeaseSection>
                        )}
                        {(addenda.length > 0 || canExtend) && (
                            <LeaseSection id="addenda" title={tA("sectionAddenda")} defaultOpen={true} forceOpen={focus.section === "addenda"} focusSeq={focus.seq}>
                                <LeaseAddendaPanel leaseId={lease.id} addenda={addenda} canRecordEjari={canExtend} onChanged={loadLease} />
                            </LeaseSection>
                        )}
                    </div>
                )}

                {tab === "activity" && (
                    <div className="space-y-4">
                        <LeaseSection id="interactions" title={tA("sectionInteractions")} defaultOpen={true} forceOpen={focus.section === "interactions"} focusSeq={focus.seq}>
                            <LeaseInteractionsPanel leaseId={leaseId} />
                        </LeaseSection>
                        <LeaseSection id="maintenance" title={tA("sectionMaintenance")} defaultOpen={true} forceOpen={focus.section === "maintenance"} focusSeq={focus.seq}>
                            <div className="bg-surface rounded-xl border border-border">
                                <div className="px-5 py-3.5 border-b border-border flex items-center justify-between">
                                    <h2 className="text-xs font-semibold text-muted uppercase tracking-wider flex items-center gap-2">
                                        <Wrench size={13} /> {tMaster("maintenanceTickets")}
                                    </h2>
                                    <Link href="/dashboard/tickets" className="text-[10px] font-semibold text-primary hover:text-primary/80">
                                        {tMaster("viewAll")}
                                    </Link>
                                </div>
                                <div className="p-4">
                                    {tickets.length > 0 ? (
                                        <div className="space-y-2">
                                            {tickets.map(tk => (
                                                <Link
                                                    key={tk.id}
                                                    href={`/dashboard/tickets/${tk.id}`}
                                                    className="flex items-center justify-between bg-input/50 rounded-lg px-3 py-2 border border-border hover:bg-input transition-colors"
                                                >
                                                    <div className="min-w-0 flex-1">
                                                        <p className="text-xs font-medium text-foreground truncate">{tk.title}</p>
                                                        <p className="text-[10px] text-muted">{tk.category} · {fmtIsoDate(tk.createdAt, locale)}</p>
                                                    </div>
                                                    <span className={cn("px-2 py-0.5 rounded-md text-[9px] font-semibold ms-3", TICKET_STATUS_COLORS[tk.status] ?? "bg-input text-muted")}>
                                                        {tk.status.replace("_", " ")}
                                                    </span>
                                                </Link>
                                            ))}
                                        </div>
                                    ) : (
                                        <p className="text-xs text-muted text-center py-6">{tMaster("noTicketsForUnit")}</p>
                                    )}
                                </div>
                            </div>
                        </LeaseSection>
                    </div>
                )}

                {settlement && settlement.status === "FINALIZED" && canSeeBadDebts && (
                    <WrittenOffLoader leaseId={leaseId} settlementDate={settlement.settlementDate} onLoaded={setWrittenOff} />
                )}
                {settlement && settlement.status === "FINALIZED" && (
                    <div
                        className="bg-surface rounded-[var(--radius-lg)] border border-border px-5 py-4 space-y-2"
                        data-testid="lease-settlement-summary"
                    >
                        <h2 className="text-xs font-semibold text-muted uppercase tracking-wider">{tMaster("settlementSummary")}</h2>
                        <Detail label={tSettlement("depositsHeld")} value={formatCurrency(settlement.depositsHeld ?? settlement.depositAmount)} />
                        <Detail label={tSettlement("totalDeductions")} value={formatCurrency(settlement.totalDeductions)} />
                        {/*
                          Exactly one of these is ever non-zero — they are the two
                          halves of `netRefund` (`SettlementResponseDTO`).
                        */}
                        <Detail
                            label={(settlement.balanceDue ?? 0) > 0 ? tSettlement("balanceDue") : tSettlement("refundDue")}
                            value={formatCurrency((settlement.balanceDue ?? 0) > 0 ? settlement.balanceDue : settlement.refundAmount)}
                        />
                        {/* Review P2-1: write-offs dated since the move-out, the tenancy's total when
                            earlier ones exist, and what is still due — live from the ledger. */}
                        {writtenOff.sinceMoveOut > 0 && (
                            <Detail label={tSettlement("writtenOffSinceMoveOut")} value={formatCurrency(writtenOff.sinceMoveOut)} />
                        )}
                        {writtenOff.total > writtenOff.sinceMoveOut && (
                            <Detail label={tSettlement("writtenOffTenancyTotal")} value={formatCurrency(writtenOff.total)} />
                        )}
                        {(settlement.balanceDue ?? 0) > 0 && stillDueOf(settlement) != null
                            && (writtenOff.total > 0 || stillDueOf(settlement) !== settlement.balanceDue) && (
                            <Detail label={tSettlement("stillDue")} value={formatCurrency(stillDueOf(settlement))} />
                        )}
                        {settlement.journalNumber && (
                            <Detail label={tSettlement("journalNumber")} value={settlement.journalNumber} />
                        )}
                        <Link href={`/dashboard/leases/${leaseId}/settlement`} className="text-[10px] font-semibold text-primary hover:underline">
                            {tMaster("viewSettlement")}
                        </Link>
                    </div>
                )}
            </div>

            {/* F14-39 / F14-38: the assignment and bad-debt cards, opened from More actions. */}
            <SideDrawer open={drawer === "assignment"} onClose={closeDrawer} title={tA("assignment")} closeLabel={tA("close")} testId="lease-assignment-drawer">
                <div className="peer">
                    <LeaseAssignmentCard lease={lease} canDraft={canRenew} canPost={canPost} onChanged={loadLease} loadingText={tA("loading")} />
                </div>
                <p className="hidden peer-empty:block text-xs text-muted" data-testid="lease-assignment-empty">{tA("assignmentEmpty")}</p>
            </SideDrawer>
            <SideDrawer open={drawer === "writeOff"} onClose={closeDrawer} title={tA("writeOff")} closeLabel={tA("close")} testId="lease-write-off-drawer">
                <div className="peer">
                    <BadDebtCard leaseId={lease.id} canApprove={hasPermission(userRole, "canAccessFinanceOps")} loadingText={tA("loading")} />
                </div>
                <p className="hidden peer-empty:block text-xs text-muted" data-testid="lease-write-off-empty">{tA("writeOffEmpty")}</p>
            </SideDrawer>

            {/* ── Dialogs ────────────────────────────────────────────── */}
            <PostLeaseDialog
                open={postOpen}
                lease={lease}
                onClose={() => setPostOpen(false)}
                onStale={() => { void loadLease(); }}
                onPosted={async res => {
                    setPostOpen(false);
                    setBanner(t("postedBanner", { tco: res.tcoEntryNumber }));
                    setNotices(res.notices ?? []);
                    await loadLease();
                }}
                approving={waitingForAccounts}
            />

            <SubmitToAccountsDialog
                open={submitOpen}
                lease={lease}
                chequeCount={savedCheques.filter(c => c.mode === "PDC" && !c.replacedById && c.status !== "CANCELLED").length}
                onClose={() => setSubmitOpen(false)}
                onStale={() => { void loadLease(); }}
                onSubmitted={async next => {
                    setSubmitOpen(false);
                    setReview(next);
                    setBanner(tReview("submittedBanner"));
                    await loadLease();
                }}
            />

            <ReturnToLeasingDialog
                open={returnOpen}
                lease={lease}
                onClose={() => setReturnOpen(false)}
                onReturned={async next => {
                    setReturnOpen(false);
                    setReview(next);
                    setBanner(tReview("returnedBanner"));
                    await loadLease();
                }}
            />

            <AmendLinesDialog
                open={amendOpen}
                lease={lease}
                cheques={cheques}
                chargeTypes={chargeTypes}
                onClose={() => setAmendOpen(false)}
                onAmended={async res => {
                    setAmendOpen(false);
                    setNotices(res.notices ?? []);
                    await loadLease();
                }}
            />

            <RenewLeaseDialog
                open={renewOpen}
                lease={lease}
                chargeTypes={chargeTypes}
                onClose={() => setRenewOpen(false)}
                onRenewed={successor => {
                    setRenewOpen(false);
                    router.push(`/dashboard/leases/${successor.id}`);
                }}
            />

            <ExtendLeaseDialog
                open={extendOpen}
                lease={lease}
                chargeTypes={chargeTypes}
                onClose={() => setExtendOpen(false)}
                onExtended={async res => {
                    setExtendOpen(false);
                    setNotices(res.notices ?? []);
                    await loadLease();
                }}
            />

            <AddChargeDialog
                open={addChargeOpen}
                lease={lease}
                chargeTypes={chargeTypes}
                onClose={() => setAddChargeOpen(false)}
                onAdded={async () => {
                    setAddChargeOpen(false);
                    await loadLease();
                }}
            />

            <TransferLeaseDialog
                open={transferOpen}
                lease={lease}
                onClose={() => setTransferOpen(false)}
                onDrafted={b => {
                    setTransferOpen(false);
                    router.push(`/dashboard/leases/${b.id}`);
                }}
            />

            <ReduceLeaseDialog
                previewOnly={!canExtend}
                open={reduceOpen}
                lease={lease}
                onClose={() => setReduceOpen(false)}
                onReduced={async () => {
                    setReduceOpen(false);
                    await loadLease();
                }}
            />

            <ChequeActionDialog
                action={chequeAction?.action ?? null}
                cheque={chequeAction?.cheque ?? null}
                propertyId={lease.propertyId}
                onClose={() => setChequeAction(null)}
                onDone={handleChequeAction}
            />

            {bulkUploadOpen && (
                <BulkChequeUploadFlow
                    leaseId={leaseId}
                    rows={cheques}
                    onlyChequeId={scanRowId}
                    onClose={() => setBulkUploadOpen(false)}
                    onSuccess={async () => {
                        setBulkUploadOpen(false);
                        setBanner(t("scanAttached"));
                        await loadLease();
                    }}
                />
            )}

            <ReceiveCashDialog
                open={cashReceiptOpen}
                initialLeaseId={leaseId}
                onClose={() => setCashReceiptOpen(false)}
                onDone={() => {
                    setCashReceiptOpen(false);
                    void loadLease();
                }}
            />

            <RaisePenaltyDialog
                open={penaltyOpen}
                leaseId={leaseId}
                minDate={earliestEventDate}
                onClose={() => setPenaltyOpen(false)}
                onRaised={p => {
                    setPenaltyOpen(false);
                    // F15-18: a recharge or a fee is announced as what it is.
                    setBanner(PENALTY_REASONS.includes(p.reason) ? t("penaltyRaisedBanner")
                        : t("chargeRaisedBanner", { type: tChequesReason(`reason.${p.reason}`) }));
                    setPenaltyKey(k => k + 1);
                    selectTab("payments", "penalties");
                }}
            />

            <JournalVoucherDialog
                open={voucherOpen}
                leaseId={leaseId}
                propertyId={lease.propertyId}
                // LeaseVat.isVatLease: VAT on the rent, by flag or on a rent line (shared with Accounting › Debit note).
                vatLease={isVatLease(lease)}
                onClose={() => setVoucherOpen(false)}
                onPosted={() => {
                    setVoucherOpen(false);
                    setBanner(t("journalVoucherBanner"));
                    // The JV lists with the charges and its collection row joins the grid.
                    setPenaltyKey(k => k + 1);
                    void loadLease();
                    selectTab("payments", "penalties");
                }}
            />

            <CreditNoteDialog
                open={creditNoteOpen}
                leaseId={leaseId}
                propertyId={lease.propertyId}
                // The server's rule (LeaseVat.isVatLease): VAT on the rent, by flag or on a RENT line.
                vatLease={isVatLease(lease)}
                onClose={() => setCreditNoteOpen(false)}
                onPosted={cn => {
                    setCreditNoteOpen(false);
                    setBanner(t("creditNoteBanner", { number: cn.entryNumber }));
                    void loadLease();
                }}
            />

            <HoldoverVacateDialog
                open={vacateOpen}
                lease={lease}
                today={new Date().toLocaleDateString("en-CA")}
                onClose={() => setVacateOpen(false)}
                onDone={async () => {
                    setVacateOpen(false);
                    await loadLease();
                }}
            />

            <GiveNoticeDialog
                open={noticeOpen}
                busy={noticeBusy}
                onClose={() => setNoticeOpen(false)}
                onConfirm={handleGiveNotice}
                error={noticeError}
                minDate={earliestEventDate}
                maxMoveOut={lease?.endDate ?? null}
            />

            <ConfirmDialog
                isOpen={deleteOpen}
                onClose={() => setDeleteOpen(false)}
                onConfirm={handleDelete}
                title={t("deleteDraft")}
                description={t("deleteDraftConfirm")}
                confirmText={t("deleteDraft")}
                cancelText={t("cancel")}
                isDestructive
            />

            {previewOpen && previewBlobUrl && (
                <div className="fixed inset-0 z-50 flex flex-col bg-black/70">
                    <div className="flex items-center justify-between bg-surface border-b border-border px-5 py-3 shrink-0">
                        <h3 className="text-sm font-semibold text-foreground flex items-center gap-2">
                            <Sparkles size={15} className="text-primary" /> {tMaster("generatePreview")}
                        </h3>
                        <div className="flex items-center gap-2">
                            <button onClick={closePreview} className="px-4 py-2 rounded-lg text-xs font-semibold text-muted hover:bg-input border border-border cursor-pointer">
                                {t("cancel")}
                            </button>
                            <button
                                onClick={handleConfirmContract}
                                disabled={confirmSaving}
                                className="flex items-center gap-2 px-4 py-2 rounded-lg text-xs font-semibold bg-primary text-primary-foreground hover:bg-primary/90 cursor-pointer disabled:opacity-50"
                            >
                                {confirmSaving ? <Loader2 size={12} className="animate-spin" /> : <CheckCircle size={12} />}
                                {tMaster("confirmAndSave")}
                            </button>
                            <button onClick={closePreview} aria-label={t("close")} className="p-1.5 text-muted hover:text-foreground cursor-pointer ms-1">
                                <X size={16} />
                            </button>
                        </div>
                    </div>
                    {contractError && (
                        <div className="bg-error/10 border-b border-error/20 px-5 py-2 shrink-0">
                            <p className="text-xs text-error">{contractError}</p>
                        </div>
                    )}
                    <div className="flex-1 overflow-hidden bg-input">
                        <object data={previewBlobUrl} type="application/pdf" className="w-full h-full" aria-label={tMaster("generatePreview")}>
                            <div className="text-center p-8">
                                <a href={previewBlobUrl} target="_blank" rel="noreferrer" className="text-xs font-semibold text-primary">
                                    {tMaster("generatePreview")}
                                </a>
                            </div>
                        </object>
                    </div>
                </div>
            )}
        </>
    );
}

function Ribbon({ label, value, testId }: { label: string; value: string; testId?: string }) {
    return (
        <div data-testid={testId}>
            <p className="text-[10px] font-semibold uppercase tracking-[0.08em] text-[var(--ink-500)]">{label}</p>
            <p className="text-sm font-semibold text-foreground tabular-nums">{value}</p>
        </div>
    );
}

function Card({ title, icon, children }: { title: string; icon: React.ReactNode; children: React.ReactNode }) {
    return (
        <div className="bg-surface rounded-xl border border-border">
            <div className="px-5 py-3.5 border-b border-border">
                <h2 className="text-xs font-semibold text-muted uppercase tracking-wider flex items-center gap-2">
                    {icon} {title}
                </h2>
            </div>
            <div className="px-5 py-3 space-y-3">{children}</div>
        </div>
    );
}

function Detail({ label, value, icon, rtl }: { label: string; value: string; icon?: React.ReactNode; rtl?: boolean }) {
    return (
        <div className="flex justify-between items-center gap-3">
            <span className="text-xs text-muted flex items-center gap-1">{icon}{label}</span>
            <span className="text-xs font-medium text-foreground tabular-nums" dir={rtl ? "rtl" : undefined}>
                {value}
            </span>
        </div>
    );
}

/** F15-22: the amount written off as bad debt on this lease (write-offs in force). */
function WrittenOffLoader({ leaseId, settlementDate, onLoaded }: {
    leaseId: string; settlementDate: string | null;
    onLoaded: (amounts: { total: number; sinceMoveOut: number }) => void;
}) {
    useEffect(() => {
        let live = true;
        badDebtsApi.forLease(leaseId)
            .then(ws => {
                if (!live) return;
                onLoaded(writtenOffTotals(ws, settlementDate));
            })
            .catch(() => { /* not shown */ });
        return () => { live = false; };
    }, [leaseId, settlementDate, onLoaded]);
    return null;
}
