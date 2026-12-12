"use client";

import { Suspense, useState, useEffect, useSyncExternalStore } from "react";
import { useWorkspace } from "@/components/workspace/WorkspaceContext";
import { useSearchParams } from "next/navigation";
import { useTranslations, useLocale } from "next-intl";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { Plus, X, FileText, Calendar, Banknote, Home, CheckCircle, Ban, AlertCircle, LayoutGrid, Columns3, Download, Sparkles, Loader2, RefreshCw, Pencil, List, Eye, Search, Upload, Trash2 } from "lucide-react";
import LeaseWizard from "./LeaseWizard";
import { Link, useRouter } from "@/i18n/routing";
import { Pagination } from "@/components/ui/Pagination";
import { useSession } from "next-auth/react";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { cn } from "@/lib/utils";
import { formatCurrency, formatCurrencyCompact } from "@/lib/format";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import LeaseDialog from "@/components/leases/LeaseDialog";
import { runPool } from "@/lib/pool";
import { BULK_POST_CONCURRENCY, withOneRetry } from "@/lib/leases/bulkPost";
import { isLeaseChanged } from "@/lib/leases/leaseVersion";
import { serverText } from "@/components/finance/bankrec/serverText";
import {
    ApiError, chequeApi, leaseApi,
    type LeaseChequeStats, type LeaseDetail, type LeaseStatus,
} from "@/lib/api/leasing";
import ActionsMenu, { type ActionsMenuItem } from "@/components/ui/ActionsMenu";
import { FilterChip, FiltersButton } from "@/components/ui/FiltersButton";
import { TowerSelect } from "@/components/ui/TowerSelect";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { businessTodayIso } from "@/lib/businessDate";
import { expiringFrom, upcomingFrom } from "@/lib/dashboard/pipeline";
import {
    CONTRACT_VIEWS, ENDED, TO_POST, WAITING_FOR_ACCOUNTS, contractRead, parseContractView, segmentReads, statusQuery, viewQuery, viewStatuses,
    type ContractRead, type ContractView,
} from "@/lib/leases/contractListView";
import { accountsReviewApi } from "@/lib/api/accountsReview";
import { stripInvalidIdParams } from "@/lib/urlIds";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { isAbortError } from "@/lib/api/abort";
import { saveResponse } from "@/lib/download";

const openInNewTab = (href: string) => window.open(href, "_blank", "noopener");

type Lease = LeaseDetail;

/**
 * Every status the list can hold, RENEWED among them. A renewed contract is
 * not closed and not active — it has a successor — and leaving it out of the
 * filter hid the predecessor half of every renewal chain.
 */
const STATUSES: LeaseStatus[] = [
    "DRAFT", "PENDING_SIGNATURE", "ACTIVE", "NOTICE_GIVEN", "RENEWED", "TERMINATED", "EXPIRED", "CLOSED",
];

/**
 * `LeaseTerminationService.TERMINABLE`
 * (backend/src/main/java/com/datagami/rentaxis/core/service/lease/LeaseTerminationService.java:83),
 * the same set the detail page's Terminate link uses. Both list views read it,
 * so the list and the detail page can no longer disagree about one contract.
 */
const TERMINABLE: LeaseStatus[] = ["ACTIVE", "NOTICE_GIVEN"];

/** One row of the bulk-post run: what was attempted, and what came back. */
/**
 * `changed`: refused with 409 lease.changed — the draft moved after it was selected
 * (review A M5). Never retried from here: a retry would post figures nobody reviewed;
 * the user opens it, reviews it and posts it on its own.
 */
type PostResult = { leaseId: string; label: string; ok: boolean; message: string; changed?: boolean };

type LeaseAttachment = {
    id: string;
    leaseId: string;
    name: string;
    /** The name to save the file as: `name` plus the original file's extension. */
    downloadName?: string;
    fileUrl: string;
    fileType: string;
    fileSize: number;
    uploadedAt: string;
};

const BOARD_COLUMNS = [
    { key: "draft", labelKey: "draft", statuses: ["DRAFT"], color: "bg-muted" },
    { key: "pending", labelKey: "pendingSignature", statuses: ["PENDING_SIGNATURE"], color: "bg-warning" },
    { key: "active", labelKey: "active", statuses: ["ACTIVE", "NOTICE_GIVEN"], color: "bg-success" },
    { key: "closed", labelKey: "closed", statuses: ["RENEWED", "TERMINATED", "EXPIRED", "CLOSED"], color: "bg-error" },
];

/**
 * The list's filters live in the URL (spec §1a: pills, property, search are
 * bookmarkable, and Home's pipeline links here). A tiny store over
 * `location.search`: read with useSyncExternalStore (the server snapshot is
 * empty, so hydration matches), written with history.replaceState.
 */
const urlListeners = new Set<() => void>();
function subscribeUrl(cb: () => void) {
    urlListeners.add(cb);
    window.addEventListener("popstate", cb);
    return () => {
        urlListeners.delete(cb);
        window.removeEventListener("popstate", cb);
    };
}
function setUrlQuery(changes: Record<string, string | null>) {
    const url = new URL(window.location.href);
    for (const [k, v] of Object.entries(changes)) {
        if (v) url.searchParams.set(k, v);
        else url.searchParams.delete(k);
    }
    window.history.replaceState(window.history.state, "", url.toString());
    urlListeners.forEach(l => l());
}
const PILL_LABEL: Record<ContractView, string> = {
    all: "pillAll", draft: "pillDraft", accounts: "pillAccounts", active: "pillActive", expiring: "pillExpiring", notice: "pillNotice", ended: "pillEnded",
};
/**
 * `useSearchParams` makes Next re-render this page when a link (a pinned view in
 * the side panel) changes the query on the same route; it also needs a Suspense
 * boundary for `next build`.
 */
export default function LeasesPage() {
    return (
        <Suspense fallback={null}>
            <LeasesList />
        </Suspense>
    );
}

function LeasesList() {
    const t = useTranslations("MasterData");
    const tl = useTranslations("Leasing");
    const tList = useTranslations("ListActions");
    const tc = useTranslations("ContractList");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    // Workspace tabs §3: a contract opens in its own tab (or in place with the workspace off).
    const workspace = useWorkspace();
    const openContract = (id: string) => (workspace ? workspace.open(`/dashboard/leases/${id}`, "record") : router.push(`/dashboard/leases/${id}`));
    const [leases, setLeases] = useState<Lease[]>([]);
    const [wizardOpen, setWizardOpen] = useState(false);
    // QA-17: bumped when the wizard creates a draft or closes, so the pill counts reload.
    const [pillCountsVersion, setPillCountsVersion] = useState(0);
    const [viewMode, setViewMode] = useState<'table' | 'cards' | 'board'>('table');
    const [currentPage, setCurrentPage] = useState(1);
    const [itemsPerPage, setItemsPerPage] = useState(25);
    const [totalItems, setTotalItems] = useState(0);
    // Read so a same-route link (a pinned view) re-renders the page; the URL itself is read below.
    useSearchParams();
    const urlSearch = useSyncExternalStore(subscribeUrl, () => window.location.search, () => "");
    const listState = parseContractView(new URLSearchParams(urlSearch));
    const view = listState.view;
    const subset = listState.subset;
    const statusFilter = listState.status;
    const propertyFilter = listState.propertyId;
    const buildingFilter = listState.buildingId;
    // parseContractView already reads a malformed id as no filter; this drops
    // it from the URL too, so the address bar matches what the list shows.
    useEffect(() => {
        if (stripInvalidIdParams(["propertyId", "buildingId"])) urlListeners.forEach(l => l());
    }, [urlSearch]);
    // The URL is the one source of truth for the search (R1 P3-1). While typing, the
    // box shows the draft; once the URL's search moves (the debounce wrote it, or a
    // link replaced it) the box shows the URL again.
    //
    // #105 N2: "still the same draft" used to be judged by the search param
    // alone. A pinned view chosen inside the 350 ms debounce window can leave
    // that param exactly as it was (e.g. neither the old nor the new view has
    // a search) while changing everything else the list reads by — and the
    // pending timer, seeing no change worth reacting to, wrote the old text
    // onto the new view a moment later. `listKey` folds in every other filter,
    // so any of them changing invalidates the draft immediately, the same as
    // the search itself moving.
    const listKey = `${view}|${subset ?? ""}|${statusFilter}|${propertyFilter}|${buildingFilter}`;
    const [draftSearch, setDraftSearch] = useState<{ listKey: string; base: string; text: string } | null>(null);
    const debouncedSearchQuery = listState.search;
    const typing = draftSearch !== null && draftSearch.listKey === listKey && draftSearch.base === debouncedSearchQuery;
    const searchQuery = typing ? draftSearch.text : debouncedSearchQuery;
    const setSearchQuery = (v: string) => setDraftSearch({ listKey, base: debouncedSearchQuery, text: v });
    const setStatusFilter = (status: LeaseStatus | "" | typeof WAITING_FOR_ACCOUNTS) => setUrlQuery(statusQuery(status));
    const selectView = (v: ContractView) => setUrlQuery(viewQuery(v));
    const setPropertyFilter = (id: string) => setUrlQuery({ propertyId: id || null, buildingId: null });
    const setBuildingFilter = (id: string) => setUrlQuery({ buildingId: id || null });
    // R1 P2-2: once the Tower select reports it isn't showing (no towers, or
    // GET /buildings/property/{id} refuses this role, e.g. ACCOUNTANT), any
    // buildingId left in the URL is dropped — an active filter must always
    // have a control that can clear it.
    const onTowerAvailability = (available: boolean) => {
        if (!available && buildingFilter) setBuildingFilter("");
    };
    const properties = useNameLookup("properties");
    const [pillCounts, setPillCounts] = useState<{ key: string; counts: Partial<Record<ContractView, string>> }>({ key: "", counts: {} });
    const [boundedCapped, setBoundedCapped] = useState(false);
    const [selected, setSelected] = useState<Set<string>>(new Set());
    const [postResults, setPostResults] = useState<PostResult[] | null>(null);
    /** The drafts the last bulk run tried, so "Retry failed" can send them again. */
    const [postTargets, setPostTargets] = useState<LeaseDetail[]>([]);
    const [postProgress, setPostProgress] = useState<{ done: number; total: number } | null>(null);
    const [chequeStats, setChequeStats] = useState<Record<string, LeaseChequeStats>>({});
    const [chequeStatsLoading, setChequeStatsLoading] = useState(false);
    const [loading, setLoading] = useState(true);
    const [actionLoading, setActionLoading] = useState<string | null>(null);
    const [editingLeaseId, setEditingLeaseId] = useState<string | null>(null);
    const [attachments, setAttachments] = useState<LeaseAttachment[]>([]);
    const [uploadingDoc, setUploadingDoc] = useState(false);
    const [docName, setDocName] = useState("");
    const [docsLeaseId, setDocsLeaseId] = useState<string | null>(null); // Standalone docs modal
    // Break-it R2 silent-mutation sweep: a refused upload/delete used to vanish without a word.
    const [docError, setDocError] = useState<string | null>(null);

    // ConfirmDialog state
    const [confirmOpen, setConfirmOpen] = useState(false);
    const [confirmConfig, setConfirmConfig] = useState<{
        title: string;
        description: string;
        confirmText: string;
        isDestructive: boolean;
        onConfirm: () => void;
    }>({ title: "", description: "", confirmText: "", isDestructive: false, onConfirm: () => {} });

    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    // Reading and drafting are different permissions: an ACCOUNTANT reaches
    // this list to post the contracts on it but never drafts one, which is what
    // POST/PUT/DELETE /leases admit.
    const canViewLeases = hasPermission(userRole, 'canViewLeases');
    const canManageLeases = hasPermission(userRole, 'canManageLeases');
    const canPostLeases = hasPermission(userRole, 'canPostLeases');
    // The Terminate affordance opens the termination page, whose read gate is
    // LeaseController#previewTermination (SA/TA/ACCOUNTANT/PM, :273-274) — not
    // canManageLeases, which is the SA/TA draft-lease key and has nothing to do
    // with ending a contract. The page itself re-gates the button that posts the
    // journals on canTerminateLeases (:287-288).
    const canPreviewTermination = hasPermission(userRole, 'canPreviewTermination');

    // The dashboard's "New lease" arrives as ?new=1: there is no /leases/new
    // page (drafting is this list's wizard modal), so open the wizard here and
    // drop the flag so a reload or Back doesn't reopen it (#91).
    useEffect(() => {
        if (!canManageLeases) return;
        const params = new URLSearchParams(window.location.search);
        if (params.get("new") !== "1") return;
        setEditingLeaseId(null);
        setWizardOpen(true);
        params.delete("new");
        const qs = params.toString();
        window.history.replaceState(null, "", window.location.pathname + (qs ? `?${qs}` : ""));
    }, [canManageLeases]);

    useEffect(() => {
        if (!typing) return;
        const timer = setTimeout(() => {
            const next = draftSearch.text.trim();
            if (next === debouncedSearchQuery) return;
            // The draft now belongs to the search it wrote (a trailing space being typed
            // survives); a link that changes the search — or, per #105 N2, anything else
            // about the list — leaves it behind (`typing` above already went false).
            setDraftSearch({ listKey, base: next, text: draftSearch.text });
            setUrlQuery({ search: next || null });
        }, 350);
        return () => clearTimeout(timer);
    }, [typing, draftSearch, debouncedSearchQuery, listKey]);

    useEffect(() => {
        setCurrentPage(1);
    }, [debouncedSearchQuery, itemsPerPage]);

    useEffect(() => {
        fetchLeases();
    }, [currentPage, itemsPerPage, debouncedSearchQuery, statusFilter, view, subset, propertyFilter, buildingFilter]);

    // Pill counts (spec §1a), from GET /leases/paged totals — size=1 each, plus the
    // bounded Expiring read the Home pipeline uses. The endpoint filters one status
    // at a time, so Ended is the four ended statuses summed.
    useEffect(() => {
        if (!canViewLeases) return;
        let alive = true;
        const key = `${propertyFilter}|${buildingFilter}`;
        const propertyId = propertyFilter || undefined;
        const buildingId = buildingFilter || undefined;
        const total = (status?: LeaseStatus) => leaseApi.paged({ status, propertyId, buildingId, size: 1 }).then(p => p.totalElements ?? 0);
        const put = (v: ContractView, n: string) => {
            if (alive) setPillCounts(prev => ({ key, counts: { ...(prev.key === key ? prev.counts : {}), [v]: n } }));
        };
        total().then(n => put("all", String(n))).catch(() => {});
        Promise.all(TO_POST.map(st => total(st))).then(ns => put("draft", String(ns.reduce((a, b) => a + b, 0)))).catch(() => {});
        total("ACTIVE").then(n => put("active", String(n))).catch(() => {});
        accountsReviewApi.queue({ propertyId, buildingId, size: 1 }).then(p => put("accounts", String(p.totalElements ?? 0))).catch(() => {});
        total("NOTICE_GIVEN").then(n => put("notice", String(n))).catch(() => {});
        Promise.all(ENDED.map(st => total(st))).then(ns => put("ended", String(ns.reduce((a, b) => a + b, 0)))).catch(() => {});
        leaseApi.paged({ status: "ACTIVE", propertyId, buildingId, sort: "endDate,asc", size: 100 })
            .then(page => {
                const e = expiringFrom(page, businessTodayIso());
                put("expiring", e.capped ? `${e.rows.length}+` : String(e.rows.length));
            })
            .catch(() => {});
        return () => { alive = false; };
    }, [propertyFilter, buildingFilter, canViewLeases, pillCountsVersion]);

    useEffect(() => {
        if (leases.length > 0) {
            fetchChequeStats(leases);
        }
        // eslint-disable-next-line react-hooks/exhaustive-deps -- mount/selection loads; the useLatestRequest gate is stable
    }, [leases]);

    // A status filter narrows what is on screen, so the page number it was
    // chosen on no longer means anything.
    useEffect(() => {
        setCurrentPage(1);
        setSelected(new Set());
    }, [statusFilter, view, subset, propertyFilter, buildingFilter]);

    // #105 N1: a request-sequence guard, the same pattern PR #373's R1 gave
    // Units and Tickets — the "multi" read (Draft, Ended) is two rounds
    // (totals, then a paged read per status), and with nothing to say "a
    // newer selection has since been made", a slower multi-round response
    // landing after a faster single-status one would overwrite it.
    // Break round 3, F1: useLatestRequest also retires the read on unmount, so a
    // read the user navigated away from never logs or sets state.
    const beginLeases = useLatestRequest();
    const beginChequeStats = useLatestRequest();
    const fetchLeases = async () => {
        const { isCurrent } = beginLeases();
        setLoading(true);
        try {
            const read = contractRead(listState);
            const common = { search: debouncedSearchQuery || undefined, propertyId: propertyFilter || undefined, buildingId: buildingFilter || undefined };
            if (read.kind === "accounts") {
                // Client answer #2: the queue accounts work from, oldest submission first.
                // The search box does not narrow it (the queue is short by nature).
                const data = await accountsReviewApi.queue({ propertyId: propertyFilter || undefined,
                    buildingId: buildingFilter || undefined, page: Math.max(currentPage - 1, 0), size: itemsPerPage });
                if (!isCurrent()) return;
                setLeases(data.content ?? []);
                setTotalItems(data.totalElements ?? 0);
            } else if (read.kind === "bounded") {
                // One bounded page sorted by date, narrowed to the stage (Expiring / Upcoming).
                const data = await leaseApi.paged({ ...common, status: read.status, sort: read.sort, page: 0, size: read.size });
                if (!isCurrent()) return;
                const cut = (read.which === "expiring" ? expiringFrom : upcomingFrom)(data, businessTodayIso());
                setLeases(cut.rows);
                setTotalItems(cut.rows.length);
                setBoundedCapped(cut.capped);
            } else if (read.kind === "multi") {
                // The endpoint filters one status at a time: read each status's total, then
                // the rows of this page from the statuses listed back to back (R1 P2-2).
                const totals = await Promise.all(read.statuses.map(st =>
                    leaseApi.paged({ ...common, status: st, size: 1 }).then(p => p.totalElements ?? 0)));
                if (!isCurrent()) return;
                const reads = segmentReads(read.statuses, totals, Math.max(currentPage - 1, 0), itemsPerPage);
                const pages = await Promise.all(reads.map(r => leaseApi.paged({ ...common, status: r.status, page: r.page, size: r.size })));
                if (!isCurrent()) return;
                setLeases(pages.flatMap((p, i) => (p.content ?? []).slice(reads[i].skip, reads[i].skip + reads[i].take)));
                setTotalItems(totals.reduce((x, y) => x + y, 0));
            } else {
                const data = await leaseApi.paged({ ...common, status: read.status, page: Math.max(currentPage - 1, 0), size: itemsPerPage });
                if (!isCurrent()) return;
                setLeases(data.content ?? []);
                setTotalItems(data.totalElements ?? 0);
            }
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            console.error(err);
        } finally {
            if (isCurrent()) setLoading(false);
        }
    };

    // Collection progress comes from the cheque register now: /v1/payments is
    // gone, and a lease's position is its cheques' -- how many have cleared and
    // how much is still due.
    // Break round 3, F1: a newer list supersedes the stats read of the old one —
    // a slow answer for the previous page would replace the map and blank the
    // progress of the rows now on screen.
    const fetchChequeStats = async (allLeases: Lease[]) => {
        const { isCurrent } = beginChequeStats();
        const ids = allLeases.filter(l => l.status === "ACTIVE" || l.status === "NOTICE_GIVEN").map(l => l.id);
        if (ids.length === 0) {
            setChequeStatsLoading(false);
            return;
        }

        setChequeStatsLoading(true);
        try {
            const stats = await chequeApi.statsByLeases(ids);
            if (!isCurrent()) return;
            const map: Record<string, LeaseChequeStats> = {};
            for (const s of stats) map[s.leaseId] = s;
            setChequeStats(map);
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            console.error(err);
        } finally {
            if (isCurrent()) setChequeStatsLoading(false);
        }
    };

    /**
     * Post drafts a few at a time and report each outcome on its own row
     * (scale spec #23: at 8,000 contracts a year one-by-one is too slow).
     *
     * Three at once, not more: the scale test saw posting endpoints return
     * 500s from lock contention at 8 threads. A post that loses such a race
     * (409, or a 500 naming a lock) is retried once after a short pause; if it
     * fails again it is listed as failed with its message and the rest carry
     * on. "Retry failed" re-runs just those. One 400 never stops the batch.
     * Results keep the order selected -- "3 of 7 posted" with no word on which
     * three is not an answer an accountant can act on.
     */
    const runBulkPost = async (targets: LeaseDetail[], keep: PostResult[] = []) => {
        if (targets.length === 0) return;
        setPostResults(null);
        setPostProgress({ done: 0, total: targets.length });
        const results = await runPool(targets, BULK_POST_CONCURRENCY, async (lease): Promise<PostResult> => {
            const label = `${t("unit")} ${lease.unitIdentifier ?? ""} — ${lease.renterName ?? ""}`.trim();
            try {
                // Break-it R2 F2: the version of the row the user selected; a draft changed since is
                // refused (409 lease.changed) and listed, never retried as contention.
                const res = await withOneRetry(() => leaseApi.post(lease.id, lease.version));
                return { leaseId: lease.id, label, ok: true, message: res.tcoEntryNumber };
            } catch (e) {
                if (isLeaseChanged(e)) {
                    // Common.errors.lease.changed, translated; listed, not retried (see PostResult.changed).
                    return { leaseId: lease.id, label, ok: false, changed: true, message: serverText(tCommon, e) || (e as ApiError).message };
                }
                // A coded refusal (e.g. "not submitted to accounts", client answer #2) in the user's language.
                return { leaseId: lease.id, label, ok: false, message: e instanceof ApiError ? serverText(tCommon, e) || e.message : tl("postFailed") };
            }
        }, done => setPostProgress({ done, total: targets.length }));
        setPostProgress(null);
        const retried = new Map(results.map(r => [r.leaseId, r]));
        setPostResults(keep.length ? keep.map(r => retried.get(r.leaseId) ?? r) : results);
        setPostTargets(prev => (keep.length ? prev : targets));
        setSelected(new Set());
        fetchLeases();
    };
    const handleBulkPost = () => runBulkPost(filteredLeases.filter(l => selected.has(l.id) && l.status === "DRAFT"));
    // Review A M5: only failures a second attempt can fix. A lease.changed row moved after it
    // was selected; retrying it — least of all with the version the re-read list shows —
    // would post figures nobody reviewed. Retries keep the version the user selected.
    const retryablePosts = (postResults ?? []).filter(r => !r.ok && !r.changed);
    const retryFailedPosts = () => {
        const failed = new Set(retryablePosts.map(r => r.leaseId));
        runBulkPost(postTargets.filter(l => failed.has(l.id)), postResults ?? []);
    };

    const toggleSelected = (id: string) =>
        setSelected(prev => {
            const next = new Set(prev);
            if (next.has(id)) next.delete(id); else next.add(id);
            return next;
        });

    const handleEditDraft = (lease: Lease) => {
        // The detail page is the single edit surface — it has the metadata
        // editor (mirroring all the inline form fields), the schedule editor,
        // attachments, documents, and contract-generation in one place.
        openContract(lease.id);
    };

    const handleDeleteDraft = (id: string) => {
        setConfirmConfig({
            title: t("deleteDraftTitle"),
            description: t("deleteDraftDescription"),
            confirmText: t("delete"),
            isDestructive: true,
            onConfirm: async () => {
                setActionLoading(`delete-${id}`);
                try {
                    const res = await fetch(`/api/proxy/v1/leases/${id}`, { method: "DELETE" });
                    if (res.ok) {
                        fetchLeases();
                    } else if (res.status === 403) {
                        alert(t("noPermissionDeleteLease"));
                    } else {
                        let detail: string | null = null;
                        try {
                            const body = await res.json();
                            detail = body?.message || body?.error || null;
                        } catch {}
                        alert(detail || t("failedDeleteDraft"));
                    }
                } catch (err) {
                    console.error(err);
                    alert("Network error while deleting the draft. Check your connection and try again.");
                } finally {
                    setActionLoading(null);
                    setConfirmOpen(false);
                }
            }
        });
        setConfirmOpen(true);
    };

    // PUT /leases/{id}/activate is gone. A contract used to become ACTIVE by a
    // status change with no journal behind it, so "active" and "on the books"
    // were two separate truths about the same contract. Post is the only path
    // now, and it lives on the detail page behind a dry run -- or here, in the
    // bulk run above.

    const router = useRouter();

    /**
     * Termination is a priced decision now, not a confirm dialog (spec §9.1):
     * `POST /leases/{id}/terminate` takes a date and a complete return/keep
     * answer for every uncleared instrument, so there is nothing a list row can
     * usefully send. It opens the termination page instead.
     *
     * What used to be here — `{notes: "…"}` posted straight at `/terminate`,
     * unreachable behind an early `return` — was already dead, and its body is
     * now a 400 ("A termination needs a date").
     */
    const handleTerminate = (id: string) => {
        router.push(`/dashboard/leases/${id}/terminate`);
    };

    const handleGenerateContract = async (id: string) => {
        setActionLoading(`generate-${id}`);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${id}/generate-contract`, { method: "POST" });
            if (res.ok) {
                fetchLeases();
            } else if (res.status === 403) {
                alert(t("noPermissionGenerateContract"));
            } else {
                let detail: string | null = null;
                try {
                    const body = await res.json();
                    detail = body?.message || body?.error || null;
                } catch {}
                alert(detail || t("failedGenerateContract"));
            }
        } catch (err) {
            console.error(err);
            alert("Network error while generating contract. Check your connection and try again.");
        } finally {
            setActionLoading(null);
        }
    };

    const handleDownloadContract = async (id: string) => {
        setActionLoading(`download-${id}`);
        try {
            // The executed copy when there is one, else the signed contract (#38).
            const pdfRes = await fetch(`/api/proxy/v1/leases/${id}/contract`);
            if (pdfRes.ok) {
                const blob = await pdfRes.blob();
                const url = URL.createObjectURL(blob);
                const a = document.createElement('a');
                a.href = url;
                a.download = `contract-${id}.pdf`;
                document.body.appendChild(a);
                a.click();
                document.body.removeChild(a);
                URL.revokeObjectURL(url);
            } else {
                // QA-01 review: every posted contract reaches this now; a refusal must say so.
                let detail: string | null = null;
                try {
                    const body = await pdfRes.json();
                    detail = body?.message || body?.error || null;
                } catch {}
                alert(detail || tl("contractDownloadFailed"));
            }
        } catch (err) {
            console.error(err);
            alert(tl("contractDownloadFailed"));
        } finally {
            setActionLoading(null);
        }
    };

    const openDocsModal = (leaseId: string) => {
        setDocsLeaseId(leaseId);
        setDocName("");
        setDocError(null);
        fetchAttachments(leaseId);
    };

    const closeDocsModal = () => {
        setDocsLeaseId(null);
        setAttachments([]);
        setDocName("");
        setDocError(null);
    };

    const fetchAttachments = async (leaseId: string) => {
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/attachments`);
            if (res.ok) setAttachments(await res.json());
        } catch {}
    };

    const handleDocUpload = async (leaseId: string, file: File) => {
        if (!docName.trim()) return;
        setUploadingDoc(true);
        setDocError(null);
        try {
            const formData = new FormData();
            formData.append("file", file);
            formData.append("name", docName);
            const res = await fetch(`/api/upload?path=/api/v1/leases/${leaseId}/attachments`, {
                method: "POST",
                body: formData,
            });
            if (res.ok) {
                setDocName("");
                fetchAttachments(leaseId);
            } else {
                setDocError(t("documentUploadFailed", { name: file.name }));
            }
        } catch {
            setDocError(t("documentUploadFailed", { name: file.name }));
        } finally {
            setUploadingDoc(false);
        }
    };

    const handleDocDelete = async (attachmentId: string, leaseId: string) => {
        setDocError(null);
        try {
            const res = await fetch(`/api/proxy/v1/leases/attachments/${attachmentId}`, { method: "DELETE" });
            // A refused delete keeps the row: the list is only re-read when it went.
            if (res.ok) fetchAttachments(leaseId);
            else setDocError(t("documentDeleteFailed"));
        } catch {
            setDocError(t("documentDeleteFailed"));
        }
    };

    const handleDocDownload = async (attachmentId: string, fileName: string) => {
        const res = await fetch(`/api/proxy/v1/leases/attachments/${attachmentId}/download`);
        // The server names the file: the document's name plus its extension ("aadhar.pdf").
        if (res.ok) await saveResponse(res, fileName);
    };

    // #79: a PENDING_SIGNATURE lease the renter has already accepted is ready to
    // post; without this the list cannot tell it from one still waiting on them.
    const acceptedBadge = (lease: Lease) => <>
        {lease.waitingForAccounts && (lease.status === "DRAFT" || lease.status === "PENDING_SIGNATURE") && (
            // Client answer #2: submitted by leasing, not yet approved or returned by accounts.
            <span data-testid="lease-waiting-for-accounts" className="mt-1 inline-flex items-center px-2 py-0.5 rounded-full text-[9px] font-semibold bg-warning/10 text-warning border border-warning/30">
                {tl("leaseStatus.WAITING_FOR_ACCOUNTS")}
            </span>
        )}
        {lease.status === "PENDING_SIGNATURE" && lease.renterAcceptedAt ? (
            <span data-testid="lease-renter-accepted" className="mt-1 inline-flex items-center px-2 py-0.5 rounded-full text-[9px] font-semibold bg-success/10 text-success border border-success/20">
                {tl("acceptedByRenter", { date: fmtIsoDate(lease.renterAcceptedAt, locale) })}
            </span>
        ) : null}
    </>;

    const getStatusColor = (status: string) => {
        switch (status) {
            case 'ACTIVE': return 'bg-success/10 text-success border border-success/20';
            case 'DRAFT': return 'bg-input text-muted border border-border';
            case 'PENDING_SIGNATURE': return 'bg-warning/10 text-warning border border-warning/20';
            case 'NOTICE_GIVEN': return 'bg-warning/10 text-warning border border-warning/20';
            case 'TERMINATED': return 'bg-error/10 text-error border border-error/20';
            case 'EXPIRED': return 'bg-warning/10 text-warning border border-warning/20';
            case 'CLOSED': return 'bg-input text-muted border border-border';
            default: return 'bg-info/10 text-info border border-info/20';
        }
    };

    const renderChequeProgress = (leaseId: string) => {
        const stats = chequeStats[leaseId];

        if (chequeStatsLoading && !stats) {
            return (
                <div className="mt-3 pt-3 border-t border-border">
                    <div className="h-1.5 bg-input rounded-full overflow-hidden animate-pulse" />
                    <div className="mt-1.5 h-3 w-24 bg-input rounded animate-pulse" />
                </div>
            );
        }

        if (!stats) return null;

        const progressPercent = stats.total > 0 ? Math.round((stats.cleared / stats.total) * 100) : 0;

        return (
            <div className="mt-3 pt-3 border-t border-border">
                <div className="h-1.5 bg-input rounded-full overflow-hidden">
                    <div className="h-full bg-success rounded-full transition-all duration-500" style={{ width: `${progressPercent}%` }} />
                </div>
                <div className="flex items-center gap-2 mt-1.5">
                    <span className="text-xs font-medium text-muted">
                        {stats.cleared}/{stats.total} {t("paymentsProgress")}
                    </span>
                    {stats.bounced > 0 && (
                        <span className="inline-flex items-center px-1.5 py-0.5 rounded-full text-[9px] font-bold bg-error/10 text-error border border-error/20">
                            {stats.bounced} {t("overduePayments")}
                        </span>
                    )}
                </div>
            </div>
        );
    };

    /**
     * Spec §7: a row's actions in one ⋯ menu, each behind the gate it had as a
     * button (the conditions below are the old ones, unchanged). View stays the
     * row's own click and the menu's first entry. Test ids: the ones that had
     * one keep it (lease-card-edit-, lease-list-terminate-, lease-card-terminate-);
     * the rest are lease-action-{action}-{id} (table) and lease-card-{action}-{id}
     * (cards) — not lease-row-…, which the list's tests read as "a row".
     */
    const leaseMenuItems = (lease: Lease, surface: "row" | "card"): ActionsMenuItem[] => {
        const id = (action: string) => `lease-${surface === "card" ? "card" : "action"}-${action}-${lease.id}`;
        const items: ActionsMenuItem[] = [
            { id: "view", label: t("view"), testId: id("view"), href: `/dashboard/leases/${lease.id}`, icon: Eye },
        ];
        if (lease.status === 'DRAFT' && canManageLeases) {
            items.push({ id: "edit", label: t("edit"), testId: surface === "card" ? `lease-card-edit-${lease.id}` : id("edit"), icon: Pencil, onSelect: () => handleEditDraft(lease) });
        }
        if (lease.status === 'DRAFT' && !lease.hasContract && canManageLeases) {
            items.push({ id: "generate", label: surface === "card" ? t("generateContract") : t("generate"), testId: id("generate"), icon: Sparkles, onSelect: () => handleGenerateContract(lease.id) });
        }
        if ((lease.status === 'DRAFT' || lease.status === 'PENDING_SIGNATURE') && canPostLeases) {
            items.push({ id: "post", label: tl("postLease"), testId: id("post"), icon: CheckCircle, href: `/dashboard/leases/${lease.id}` });
        }
        // QA-01: a posted contract downloads too; the server renders it when no PDF was stored.
        if ((lease.status === 'PENDING_SIGNATURE' && canManageLeases) || (lease.postedAt && canViewLeases)) {
            items.push({ id: "pdf", label: surface === "card" ? t("downloadContract") : "PDF", testId: id("pdf"), icon: Download, onSelect: () => handleDownloadContract(lease.id) });
        }
        if (lease.status === 'PENDING_SIGNATURE' && canManageLeases) {
            if (surface === "card") {
                items.push({ id: "regenerate", label: t("regenerateContract"), testId: id("regenerate"), icon: RefreshCw, onSelect: () => handleGenerateContract(lease.id) });
            }
        }
        if (TERMINABLE.includes(lease.status) && canPreviewTermination) {
            items.push({ id: "terminate", label: t("terminate"), testId: surface === "card" ? `lease-card-terminate-${lease.id}` : `lease-list-terminate-${lease.id}`, icon: Ban, onSelect: () => handleTerminate(lease.id), destructive: true });
        }
        items.push({ id: "docs", label: t("docs"), testId: id("docs"), icon: FileText, onSelect: () => openDocsModal(lease.id) });
        if (lease.status === 'DRAFT' && canManageLeases) {
            items.push({ id: "delete", label: t("deleteDraft"), testId: id("delete"), icon: Trash2, onSelect: () => handleDeleteDraft(lease.id), destructive: true });
        }
        return items;
    };
    const busyFor = (leaseId: string) => !!actionLoading && actionLoading.endsWith(`-${leaseId}`);

    const renderSkeletonCard = (compact = false) => (
        <div className={cn("bg-surface rounded-xl p-6 border border-border animate-pulse", compact && "p-4")}>
            <div className="flex items-center gap-3 mb-4">
                <div className={cn("bg-input rounded-xl", compact ? "w-8 h-8" : "w-10 h-10")} />
                <div className="flex-1">
                    <div className="h-3.5 bg-input rounded w-24 mb-1.5" />
                    <div className="h-2.5 bg-input rounded w-16" />
                </div>
                {!compact && <div className="h-5 bg-input rounded-full w-20" />}
            </div>
            <div className="space-y-3 mb-4">
                <div className={cn("bg-input rounded-xl border border-border", compact ? "h-10" : "h-14")} />
                <div className="h-4 bg-input rounded w-48 mx-1" />
            </div>
            <div className="border-t border-border pt-4">
                <div className="h-9 bg-input rounded-xl" />
            </div>
        </div>
    );

    const renderLeaseCard = (lease: Lease, compact = false) => (
        <div
            key={lease.id}
            role="button"
            tabIndex={0}
            aria-label={`${t("unit")} ${lease.unitIdentifier} — ${lease.renterName}`}
            // Workspace tabs Phase 0: Ctrl/Cmd-click and middle-click open the contract in a
            // new browser tab, as a link would. The card holds buttons, so it cannot be an <a>.
            onClick={(e) => (e.ctrlKey || e.metaKey ? openInNewTab(`/${locale}/dashboard/leases/${lease.id}`) : openContract(lease.id))}
            onAuxClick={(e) => { if (e.button === 1) openInNewTab(`/${locale}/dashboard/leases/${lease.id}`); }}
            onKeyDown={(e) => {
                if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    openContract(lease.id);
                }
            }}
            className={cn("bg-surface rounded-xl p-5 border border-border hover:shadow-md hover:border-primary/40 transition-all duration-200 flex flex-col justify-between cursor-pointer focus:outline-none focus:ring-2 focus:ring-primary/30", compact && "p-4")}>
            <div>
                <div className="flex justify-between items-start mb-4">
                    <div className="flex items-center gap-3">
                        <div className={cn("w-10 h-10 bg-primary/10 rounded-xl flex items-center justify-center text-primary border border-primary/20", compact && "w-8 h-8 rounded-lg")}>
                            <FileText size={compact ? 14 : 18} />
                        </div>
                        <div>
                            <h3 className={cn("font-bold text-foreground tracking-tight", compact ? "text-xs" : "text-sm")}>{t("unit")} {lease.unitIdentifier}</h3>
                            <p className="text-[10px] font-bold text-muted">{lease.renterName}</p>
                        </div>
                    </div>
                    {!compact && (
                        <div className="flex flex-col items-end gap-1">
                            <span className={cn("inline-flex items-center px-2.5 py-1 rounded-full text-[9px] font-bold uppercase tracking-widest border", getStatusColor(lease.status))}>
                                {tl(`leaseStatus.${lease.status}`)}
                            </span>
                            {acceptedBadge(lease)}
                        </div>
                    )}
                </div>

                <div className={cn("space-y-3", compact ? "mb-3" : "mb-6")}>
                    <div className={cn("flex justify-between items-center bg-input/70 rounded-xl border border-border", compact ? "p-2" : "p-3")}>
                        <div className="flex items-center gap-2">
                            <Banknote size={14} className="text-muted" />
                            <span className="text-[10px] font-semibold text-muted uppercase tracking-[0.15em]">{t("rentSummary")}</span>
                        </div>
                        <span className={cn("font-bold text-foreground text-right tabular-nums", compact ? "text-[10px]" : "text-xs")}>
                            {formatCurrencyCompact(lease.contractValue ?? 0)}
                            {!compact && <><br /><span className="text-[9px] text-muted font-medium">({lease.paymentTerms} {t("cheques")})</span></>}
                        </span>
                    </div>
                    <div className="flex items-center gap-3 px-1">
                        <Calendar size={14} className="text-muted" />
                        <span className="text-xs font-medium text-foreground">
                            {fmtIsoDate(lease.startDate, locale)} &rarr; {fmtIsoDate(lease.endDate, locale)}
                        </span>
                    </div>
                    {!compact && (lease.currentEjari || lease.ejariNumber) && (
                        <div className="flex items-center gap-3 px-1">
                            <Home size={14} className="text-muted" />
                            <span className="text-xs font-medium text-foreground">Ejari: {lease.currentEjari || lease.ejariNumber}</span>
                        </div>
                    )}
                </div>

                {!compact && (lease.status === 'ACTIVE' || lease.status === 'NOTICE_GIVEN') && renderChequeProgress(lease.id)}
            </div>

            {/*
              The card's action bar used to hang off `canManageLeases` alone, so
              every button inside it inherited the SA/TA draft-lease key —
              including Terminate, which belongs to canPreviewTermination, and
              Post, which belongs to canPostLeases. Each button now carries its
              own gate and the bar shows when any of them would.
            */}
            <div onClick={(e) => e.stopPropagation()} onKeyDown={(e) => e.stopPropagation()} className={cn("flex items-center justify-end gap-2 border-t border-border mt-auto", compact ? "pt-2" : "pt-3")}>
                {busyFor(lease.id) && <Loader2 size={14} className="animate-spin text-muted" />}
                <ActionsMenu
                    variant="icon"
                    label={tList("rowActions", { name: `${t("unit")} ${lease.unitIdentifier ?? ""}`.trim() })}
                    testId={`lease-card-menu-panel-${lease.id}`}
                    triggerTestId={`lease-card-menu-${lease.id}`}
                    items={leaseMenuItems(lease, "card")}
                />
            </div>
        </div>
    );

    // `status` is a server-side param on GET /leases/paged, so a filter change
    // is a re-fetch, not a re-slice — which is why it resets to page 1: the
    // page number it was chosen on no longer means anything against the new,
    // narrower total.
    if (userRole && !canViewLeases) {
        return (
            <div className="text-center py-24" data-testid="leases-access-denied">
                <p className="text-sm text-muted">{tl("accessDenied")}</p>
            </div>
        );
    }

    // `leases` is already the server's filtered page — `status` rode along on
    // the request above, so there is nothing left to filter client-side.
    const filteredLeases = leases;
    const listRead: ContractRead = contractRead(listState);
    const listBounded = listRead.kind === "bounded";
    // A status the Filters select narrowed a multi-status pill (or All) to, shown as a chip.
    const narrowed = statusFilter && (view === "all" || viewStatuses(listState).length > 1) ? statusFilter : "";
    const selectableDrafts = filteredLeases.filter(l => l.status === "DRAFT");

    return (
        <div>
            <div className="flex flex-col gap-4 mb-10">
                <div>
                    <h1 className="text-xl font-bold text-foreground tracking-tight mb-1">
                        {t("leases")}
                    </h1>
                    <p className="text-xs text-muted font-medium">
                        {t("manageLeases")}
                    </p>
                </div>
                {/* Spec §1a: status pills with counts, then the property filter and the search box. */}
                <nav aria-label={tc("pillsLabel")} className="flex flex-wrap gap-1.5" data-testid="contract-pills">
                    {CONTRACT_VIEWS.map(v => (
                        <button
                            key={v}
                            type="button"
                            data-testid={`contract-pill-${v}`}
                            aria-pressed={view === v}
                            onClick={() => selectView(v)}
                            className={cn(
                                "inline-flex items-center gap-1.5 rounded-full border px-3 py-1.5 text-xs font-medium cursor-pointer transition-colors",
                                view === v ? "border-[var(--ink-900)] bg-[var(--ink-900)] text-white" : "border-border bg-surface text-foreground hover:bg-input",
                            )}
                        >
                            {tc(PILL_LABEL[v])}
                            {pillCounts.key === `${propertyFilter}|${buildingFilter}` && pillCounts.counts[v] !== undefined && (
                                <span className={cn("rounded-full px-1.5 text-[10.5px] tabular-nums", view === v ? "bg-white/20" : "bg-input text-muted")}>
                                    {pillCounts.counts[v]}
                                </span>
                            )}
                        </button>
                    ))}
                </nav>
                <div className="flex flex-col md:flex-row md:flex-wrap md:items-center justify-between gap-3">
                    <div className="flex flex-wrap items-center gap-2 min-w-0">
                    <select
                        aria-label={t("property")}
                        data-testid="lease-property-filter"
                        value={propertyFilter}
                        onChange={(e) => setPropertyFilter(e.target.value)}
                        className="max-w-[14rem] bg-surface border border-border rounded-lg px-3 py-2 text-xs text-foreground cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none"
                    >
                        <option value="">{tList("allProperties")}</option>
                        {properties.options.map(o => <option key={o.id} value={o.id}>{o.label}</option>)}
                    </select>
                    <TowerSelect propertyId={propertyFilter} value={buildingFilter} onChange={setBuildingFilter} testId="lease-building-filter" onAvailabilityChange={onTowerAvailability} />
                    <div className="relative">
                        <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted" />
                        <input
                            type="text"
                            placeholder={t("search")}
                            aria-label={tList("search")}
                            data-testid="lease-search"
                            value={searchQuery}
                            onChange={(e) => setSearchQuery(e.target.value)}
                            className="ps-9 pe-4 py-2 bg-surface border border-border rounded-lg text-sm text-foreground placeholder:text-muted/50 focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none w-64 max-w-full transition-all"
                        />
                    </div>
                    <FiltersButton label={tList("filters")} activeCount={narrowed ? 1 : 0}>
                        <label className="block text-[11px] font-semibold text-muted">
                            {tc("statusFilter")}
                            <select
                                aria-label={t("status")}
                                data-testid="lease-status-filter"
                                value={view === "accounts" ? WAITING_FOR_ACCOUNTS : statusFilter}
                                onChange={(e) => setStatusFilter(e.target.value as LeaseStatus | "" | typeof WAITING_FOR_ACCOUNTS)}
                                className="mt-1 block w-full bg-surface border border-border rounded-lg px-3 py-2 text-xs text-foreground cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none"
                            >
                                <option value="">{tl("allStatuses")}</option>
                                {STATUSES.map((st) => (
                                    <option key={st} value={st}>{tl(`leaseStatus.${st}`)}</option>
                                ))}
                                <option value={WAITING_FOR_ACCOUNTS}>{tl("leaseStatus.WAITING_FOR_ACCOUNTS")}</option>
                            </select>
                        </label>
                    </FiltersButton>
                    {narrowed && (
                        <FilterChip
                            testId="lease-filter-chip-status"
                            label={tl(`leaseStatus.${narrowed}`)}
                            removeLabel={tList("removeFilter", { name: tl(`leaseStatus.${narrowed}`) })}
                            onRemove={() => (subset ? setUrlQuery({ status: null }) : selectView(view))}
                        />
                    )}
                    {subset && (
                        <FilterChip
                            testId={`lease-filter-chip-${subset}`}
                            label={tc(subset === "settlement" ? "chipSettlement" : "chipUpcoming")}
                            removeLabel={tList("removeFilter", { name: tc(subset === "settlement" ? "chipSettlement" : "chipUpcoming") })}
                            onRemove={() => selectView(view)}
                        />
                    )}
                    </div>
                    <div className="flex flex-wrap items-center gap-3">
                    <div className="flex items-center bg-input rounded-lg p-0.5 border border-border">
                        <button
                            data-testid="lease-view-table"
                            onClick={() => { setViewMode('table'); setCurrentPage(1); }}
                            className={cn(
                                "px-3 py-1.5 rounded-md text-xs font-medium transition-all cursor-pointer flex items-center gap-1.5",
                                viewMode === 'table' ? "bg-surface text-foreground shadow-sm border border-border" : "text-muted hover:text-foreground"
                            )}
                        >
                            <List size={13} />
                            {t("table")}
                        </button>
                        <button
                            data-testid="lease-view-cards"
                            onClick={() => { setViewMode('cards'); setCurrentPage(1); }}
                            className={cn(
                                "px-3 py-1.5 rounded-md text-xs font-medium transition-all cursor-pointer flex items-center gap-1.5",
                                viewMode === 'cards' ? "bg-surface text-foreground shadow-sm border border-border" : "text-muted hover:text-foreground"
                            )}
                        >
                            <LayoutGrid size={13} />
                            {t("cards")}
                        </button>
                        <button
                            data-testid="lease-view-board"
                            onClick={() => setViewMode('board')}
                            className={cn(
                                "px-3 py-1.5 rounded-md text-xs font-medium transition-all cursor-pointer flex items-center gap-1.5",
                                viewMode === 'board' ? "bg-surface text-foreground shadow-sm border border-border" : "text-muted hover:text-foreground"
                            )}
                        >
                            <Columns3 size={13} />
                            {t("board")}
                        </button>
                    </div>
                    {canPostLeases && selected.size > 0 && (
                        <button
                            onClick={handleBulkPost}
                            disabled={!!postProgress}
                            data-testid="bulk-post"
                            className="flex items-center gap-2 bg-accent text-accent-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:brightness-110 transition-all duration-200 cursor-pointer disabled:opacity-50 focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            {postProgress ? <Loader2 size={14} className="animate-spin" /> : <CheckCircle size={14} />}
                            {postProgress
                                ? tl("bulkPostRunning", { done: postProgress.done, total: postProgress.total })
                                : tl("bulkPost", { n: selected.size })}
                        </button>
                    )}
                    {canViewLeases && (
                        <Link
                            href="/dashboard/leases/renewals"
                            data-testid="lease-renewal-season"
                            className="flex items-center gap-2 bg-surface border border-border text-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:border-primary transition-all duration-200"
                        >
                            <Calendar size={14} />
                            {tc("renewalSeason")}
                        </Link>
                    )}
                    {canManageLeases && (
                        <button
                            data-testid="lease-new"
                            onClick={() => { setEditingLeaseId(null); setWizardOpen(true); }}
                            className="flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Plus size={14} />
                            {t("draftLease")}
                        </button>
                    )}
                    </div>
                </div>
            </div>

            {wizardOpen && (
                <LeaseWizard
                    open={wizardOpen}
                    onClose={() => { setWizardOpen(false); setPillCountsVersion(v => v + 1); }}
                    onCreated={() => { fetchLeases(); setPillCountsVersion(v => v + 1); }}
                />
            )}


            {listRead.kind === "bounded" && !loading && (
                <p className={cn("mb-3 text-[12px]", boundedCapped ? "text-warning" : "text-muted")} data-testid="lease-expiring-note" data-capped={boundedCapped || undefined}>
                    {listRead.which === "expiring"
                        ? (boundedCapped ? tc("expiringCapped", { count: leases.length }) : tc("expiringNote"))
                        : (boundedCapped ? tc("upcomingCapped", { count: leases.length }) : tc("upcomingNote"))}
                    {listRead.which === "expiring" && (
                        <>
                            {" "}
                            <Link href="/dashboard/leases/renewals" className="font-semibold text-primary hover:underline" data-testid="lease-expiring-queue">
                                {tc("workInQueue")}
                            </Link>
                        </>
                    )}
                </p>
            )}

            {/* Skeleton Loading */}
            {loading && (
                <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-6">
                    {[1, 2, 3, 4, 5, 6].map(i => (
                        <div key={i}>{renderSkeletonCard()}</div>
                    ))}
                </div>
            )}

            {/* Table View */}
            {!loading && viewMode === 'table' && leases.length > 0 && (() => {
                return (
                    <>
                        {/* Scrolls sideways on a phone rather than clipping the row menu column. */}
                        <div className="bg-surface rounded-xl border border-border overflow-x-auto">
                            <table className="w-full min-w-[860px]">
                                <thead>
                                    <tr className="bg-input/50">
                                        {canPostLeases && (
                                            <th className="px-4 py-3 w-8">
                                                <input
                                                    type="checkbox"
                                                    aria-label={tl("bulkPost", { n: selectableDrafts.length })}
                                                    data-testid="bulk-post-select-all"
                                                    disabled={selectableDrafts.length === 0}
                                                    checked={selectableDrafts.length > 0 && selectableDrafts.every(l => selected.has(l.id))}
                                                    onChange={e =>
                                                        setSelected(e.target.checked ? new Set(selectableDrafts.map(l => l.id)) : new Set())
                                                    }
                                                />
                                            </th>
                                        )}
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("unit")}</th>
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("renter")}</th>
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("property")}</th>
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("startDate")}</th>
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("endDate")}</th>
                                        <th className="text-end px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{tl("contractValueExclDeposit")}</th>
                                        <th className="text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{tl("chain")}</th>
                                        <th className="text-center px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("status")}</th>
                                        <th className="text-center px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider">{t("actions")}</th>
                                    </tr>
                                </thead>
                                <tbody>
                                    {filteredLeases.map(lease => {
                                        return (
                                            <tr
                                                key={lease.id}
                                                data-testid={`lease-row-${lease.id}`}
                                                onClick={(e) => (e.ctrlKey || e.metaKey ? openInNewTab(`/${locale}/dashboard/leases/${lease.id}`) : openContract(lease.id))}
                                                onAuxClick={(e) => { if (e.button === 1) openInNewTab(`/${locale}/dashboard/leases/${lease.id}`); }}
                                                className="border-b border-border hover:bg-input/30 transition-colors cursor-pointer"
                                            >
                                                {canPostLeases && (
                                                    <td className="px-4 py-3" onClick={(e) => e.stopPropagation()}>
                                                        {lease.status === 'DRAFT' && (
                                                            <input
                                                                type="checkbox"
                                                                aria-label={`${t("unit")} ${lease.unitIdentifier}`}
                                                                data-testid={`bulk-post-select-${lease.id}`}
                                                                checked={selected.has(lease.id)}
                                                                onChange={() => toggleSelected(lease.id)}
                                                            />
                                                        )}
                                                    </td>
                                                )}
                                                <td className="px-4 py-3 text-xs font-medium text-foreground">{lease.unitIdentifier}</td>
                                                <td className="px-4 py-3 text-xs text-foreground">{lease.renterName}</td>
                                                <td className="px-4 py-3 text-xs text-muted">{lease.propertyName}</td>
                                                <td className="px-4 py-3 text-xs text-foreground tabular-nums">{fmtIsoDate(lease.startDate, locale)}</td>
                                                <td className="px-4 py-3 text-xs text-foreground tabular-nums">{fmtIsoDate(lease.endDate, locale)}</td>
                                                <td className="px-4 py-3 text-xs font-medium text-foreground text-end tabular-nums">{formatCurrency(lease.contractValue ?? 0)}</td>
                                                {/* QA-20: a renewal or a new letting, not the first 8 characters of a chain id. */}
                                                <td className="px-4 py-3 text-[11px] text-muted" title={lease.chainId ?? undefined} data-testid="lease-kind">
                                                    {lease.renewedFromLeaseId ? (
                                                        <span className="text-primary">{tl("contractKindRenewal")} &#8599;</span>
                                                    ) : tl("contractKindNew")}
                                                </td>
                                                <td className="px-4 py-3 text-center">
                                                    <span className={cn("inline-flex items-center px-2 py-0.5 rounded-full text-[10px] font-semibold", getStatusColor(lease.status))}>
                                                        {tl(`leaseStatus.${lease.status}`)}
                                                    </span>
                                                    {acceptedBadge(lease)}
                                                </td>
                                                <td className="px-4 py-3 text-center" onClick={(e) => e.stopPropagation()}>
                                                    <div className="flex items-center justify-center gap-1.5">
                                                        {busyFor(lease.id) && <Loader2 size={12} className="animate-spin text-muted" />}
                                                        <ActionsMenu
                                                            variant="icon"
                                                            label={tList("rowActions", { name: `${t("unit")} ${lease.unitIdentifier ?? ""}`.trim() })}
                                                            testId={`lease-actions-menu-panel-${lease.id}`}
                                                            triggerTestId={`lease-actions-menu-${lease.id}`}
                                                            items={leaseMenuItems(lease, "row")}
                                                        />
                                                    </div>
                                                </td>
                                            </tr>
                                        );
                                    })}
                                </tbody>
                            </table>
                        </div>
                        {!listBounded && <Pagination
                            currentPage={currentPage}
                            totalItems={totalItems}
                            itemsPerPage={itemsPerPage}
                            onPageChange={setCurrentPage}
                            onItemsPerPageChange={(n) => { setItemsPerPage(n); setCurrentPage(1); }}
                        />}
                    </>
                );
            })()}

            {/* Cards View */}
            {!loading && viewMode === 'cards' && leases.length > 0 && (() => {
                return (
                    <>
                        <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-3 gap-6">
                            {filteredLeases.map(lease => renderLeaseCard(lease))}
                        </div>
                        {!listBounded && <Pagination
                            currentPage={currentPage}
                            totalItems={totalItems}
                            itemsPerPage={itemsPerPage}
                            onPageChange={setCurrentPage}
                            onItemsPerPageChange={(n) => { setItemsPerPage(n); setCurrentPage(1); }}
                        />}
                    </>
                );
            })()}

            {/* Board View */}
            {!loading && viewMode === 'board' && (
                <>
                    <div className="grid grid-cols-2 lg:grid-cols-4 gap-4 pb-4">
                        {BOARD_COLUMNS.map(col => {
                            const columnLeases = filteredLeases.filter(l => col.statuses.includes(l.status));
                            return (
                                <div key={col.key} className="min-w-0">
                                    <div className="flex items-center gap-2 mb-4 px-2">
                                        <div className={cn("w-2.5 h-2.5 rounded-full", col.color)} />
                                        <h3 className="text-xs font-bold text-foreground uppercase tracking-widest">{t(col.labelKey)}</h3>
                                        <span className="ml-auto text-[10px] font-bold text-muted bg-input px-2 py-0.5 rounded-full">{columnLeases.length}</span>
                                    </div>
                                    <div className="space-y-3 min-h-[200px] bg-background rounded-xl p-3 border border-border">
                                        {columnLeases.map(lease => renderLeaseCard(lease, true))}
                                        {columnLeases.length === 0 && (
                                            <div className="text-center py-8 text-[10px] text-muted font-bold uppercase tracking-widest">
                                                {t("noLeases")}
                                            </div>
                                        )}
                                    </div>
                                </div>
                            );
                        })}
                    </div>
                    {!listBounded && <Pagination
                        currentPage={currentPage}
                        totalItems={totalItems}
                        itemsPerPage={itemsPerPage}
                        onPageChange={setCurrentPage}
                        onItemsPerPageChange={(n) => { setItemsPerPage(n); setCurrentPage(1); }}
                    />}
                </>
            )}

            {!loading && leases.length === 0 && (
                <div className="text-center py-24 bg-background border border-dashed border-border rounded-xl flex flex-col items-center">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted shadow-sm mb-6">
                        <AlertCircle size={32} />
                    </div>
                    <p className="text-sm font-bold text-muted mb-6 uppercase tracking-widest">
                        {t("noLeasesFound")}
                    </p>
                    {canManageLeases && (
                        <button onClick={() => { setEditingLeaseId(null); setWizardOpen(true); }} className="text-xs font-bold text-foreground border-b-2 border-primary pb-0.5 hover:text-primary transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none">
                            {t("draftALease")}
                        </button>
                    )}
                </div>
            )}

            {/* Standalone Documents Modal */}
            {docsLeaseId && !editingLeaseId && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-6 max-w-lg w-full shadow-2xl border border-border relative max-h-[80vh] overflow-y-auto">
                        <button
                            onClick={closeDocsModal}
                            aria-label={t("close")}
                            className="absolute right-4 top-4 p-2 text-muted hover:text-foreground transition-all cursor-pointer rounded-lg"
                        >
                            <X size={18} />
                        </button>
                        <h2 className="text-lg font-bold text-foreground mb-1">{t("supportingDocuments")}</h2>
                        <p className="text-xs text-muted mb-5">{t("supportingDocumentsDesc")}</p>
                        {docError && (
                            <p role="alert" data-testid="leases-doc-error" className="mb-4 text-xs text-error">{docError}</p>
                        )}

                        {/* Existing attachments */}
                        {attachments.length > 0 && (
                            <div className="space-y-2 mb-4">
                                {attachments.map(doc => (
                                    <div key={doc.id} className="flex items-center justify-between bg-input/50 rounded-lg px-3 py-2.5 border border-border">
                                        <div className="flex items-center gap-2 min-w-0">
                                            <FileText size={14} className="text-muted shrink-0" />
                                            <div className="min-w-0">
                                                <p className="text-xs font-medium text-foreground truncate">{doc.name}</p>
                                                <p className="text-[10px] text-muted">{doc.fileType} &bull; {(doc.fileSize / 1024).toFixed(0)} KB</p>
                                            </div>
                                        </div>
                                        <div className="flex items-center gap-2 shrink-0">
                                            <button onClick={() => handleDocDownload(doc.id, doc.downloadName ?? doc.name)} className="text-[10px] font-semibold text-primary hover:text-primary/80 cursor-pointer">{t("download")}</button>
                                            <button onClick={() => handleDocDelete(doc.id, docsLeaseId)} className="text-[10px] font-semibold text-error hover:text-error/80 cursor-pointer">{t("delete")}</button>
                                        </div>
                                    </div>
                                ))}
                            </div>
                        )}

                        {attachments.length === 0 && (
                            <div className="text-center py-6 text-muted mb-4">
                                <FileText size={24} className="mx-auto mb-2 opacity-40" />
                                <p className="text-xs">{t("noDocumentsYet")}</p>
                            </div>
                        )}

                        {/* Upload new */}
                        <div className="pt-3 border-t border-border">
                            <p className="text-[10px] text-muted mb-2">{t("documentsHint")}</p>
                            <div className="flex items-center gap-2">
                                <input
                                    type="text"
                                    value={docName}
                                    onChange={(e) => setDocName(e.target.value)}
                                    placeholder={t("documentNamePlaceholder")}
                                    className="flex-1 border border-border rounded-lg bg-surface px-3 py-2 text-xs text-foreground placeholder:text-muted/50 focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                />
                                <label className={cn(
                                    "flex items-center gap-1.5 px-3 py-2 rounded-lg text-xs font-semibold transition-colors shrink-0",
                                    docName.trim() && !uploadingDoc
                                        ? "bg-primary text-primary-foreground hover:bg-primary/90 cursor-pointer"
                                        : "bg-input text-muted cursor-not-allowed"
                                )}>
                                    {uploadingDoc ? <Loader2 size={12} className="animate-spin" /> : <Upload size={12} />}
                                    {t("attachFile")}
                                    <input
                                        type="file"
                                        className="hidden"
                                        disabled={!docName.trim() || uploadingDoc}
                                        onChange={(e) => {
                                            const file = e.target.files?.[0];
                                            if (file && docsLeaseId) handleDocUpload(docsLeaseId, file);
                                            if (e.target) e.target.value = "";
                                        }}
                                    />
                                </label>
                            </div>
                        </div>
                    </div>
                </div>
            )}

            {/*
                The bulk run's outcome, row by row. "3 of 7 posted" with no word
                on which three is not an answer an accountant can act on, so a
                success carries the TCO number it was given and a failure carries
                the backend's own message.
            */}
            <LeaseDialog
                open={!!postResults}
                title={tl("bulkPostResults")}
                onClose={() => setPostResults(null)}
                onConfirm={() => setPostResults(null)}
                confirmText={tl("close")}
                cancelText={t("cancel")}
                confirmTestId="bulk-post-results-close"
                width="lg"
            >
                {(postResults ?? []).some(r => !r.ok) && (
                    <div className="mb-3 flex items-center justify-between gap-3 text-xs">
                        <span className="text-muted">{tl("bulkPostFailedCount", { n: (postResults ?? []).filter(r => !r.ok).length })}</span>
                        {retryablePosts.length > 0 && (
                            <button type="button" data-testid="bulk-post-retry-failed" onClick={retryFailedPosts} disabled={!!postProgress}
                                className="px-3 py-1.5 rounded-lg border border-border font-semibold hover:bg-input/40 cursor-pointer disabled:opacity-50">
                                {tl("bulkPostRetryFailed")}
                            </button>
                        )}
                    </div>
                )}
                <ul className="space-y-2 text-xs" data-testid="bulk-post-results">
                    {(postResults ?? []).map((r) => (
                        <li
                            key={r.leaseId}
                            data-testid={`bulk-post-result-${r.leaseId}`}
                            data-ok={r.ok ? "true" : "false"}
                            data-changed={r.changed ? "true" : undefined}
                            className={cn(
                                "flex items-start justify-between gap-3 rounded-lg border px-3 py-2",
                                r.ok ? "border-success/30 bg-success/5" : "border-error/30 bg-error/5",
                            )}
                        >
                            <span className="text-foreground">{r.label}</span>
                            <span className={cn("text-end font-semibold", r.ok ? "text-success" : "text-error")}>
                                {r.ok ? tl("postedBanner", { tco: r.message }) : r.message}
                            </span>
                        </li>
                    ))}
                </ul>
            </LeaseDialog>

            {/* Confirmation Dialog */}
            <ConfirmDialog
                isOpen={confirmOpen}
                onClose={() => setConfirmOpen(false)}
                onConfirm={confirmConfig.onConfirm}
                title={confirmConfig.title}
                description={confirmConfig.description}
                confirmText={confirmConfig.confirmText}
                cancelText={t("cancel")}
                isDestructive={confirmConfig.isDestructive}
            />
        </div>
    );
}
