"use client";

import { Suspense, useState, useEffect, useRef } from "react";
import { useTranslations, useLocale } from "next-intl";
import { Plus, MapPin, Building2, Hash, ArrowRight, X, Users, Banknote, PieChart, Activity, List, LayoutGrid, Search, AlertCircle, RefreshCw, Upload, FileSpreadsheet, CheckCircle2, Loader2, Download } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { importErrorText, type CodedMessage } from "@/lib/importErrorText";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import ActionsMenu from "@/components/ui/ActionsMenu";
import { useSession } from "next-auth/react";
import { hasPermission, type UserRole } from "@/lib/rbac";
import { BulkExpectedRentDialog } from "@/components/units/BulkExpectedRentDialog";
import { AiFormatPanel } from "@/components/import/AiFormatPanel";
import { ImportPreviewPanel } from "@/components/import/ImportPreviewPanel";
import { importPreviewApi, refusalCode, waitForPreview, type ImportPreview } from "@/lib/api/importPreview";
import { formatCurrency, formatCurrencyCompact } from "@/lib/format";
import { Pagination } from "@/components/ui/Pagination";
import { ApiError, throwIfNotOk } from "@/lib/api/facilities";
import { NumberInput } from "@/components/ui/NumberInput";
import { MONEY_MAX_12_2 } from "@/lib/money";
import { useUrlState } from "@/hooks/useUrlState";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { isAbortError } from "@/lib/api/abort";
import { AREA_UNITS, type AreaUnit, toSqft } from "@/lib/units/area";

type Property = {
    id: string;
    nameEn: string;
    nameAr: string;
    emirate: string;
    address: string;
    makaniNumber: string;
    type: string;
    fixedExpenses?: number;
};

type PropertyManager = {
    id: string;
    name: string;
    phoneNumber?: string;
};

type PropertyStats = {
    property: Property;
    propertyCount: number;
    revenueAtCapacity: number;
    actualRevenue: number;
    vacancies: number;
    assignedManagers: PropertyManager[];
};

function getOccupancy(s: PropertyStats) {
    const totalUnits = s.propertyCount;
    const occupiedUnits = totalUnits - s.vacancies;
    if (totalUnits <= 0) return null;
    return Math.round((occupiedUnits / totalUnits) * 100);
}

function getOccupancyColor(pct: number) {
    if (pct >= 80) return "bg-success";
    if (pct >= 50) return "bg-warning";
    return "bg-error";
}

function getOccupancyTextColor(pct: number) {
    if (pct >= 80) return "text-success";
    if (pct >= 50) return "text-warning";
    return "text-error";
}

export default function PropertiesPage() {
    return (
        <Suspense fallback={null}>
            <PropertiesPageInner />
        </Suspense>
    );
}

function PropertiesPageInner() {
    const t = useTranslations("MasterData");
    const tList = useTranslations("ListActions");
    const e = useTranslations("Emirates");
    const tCommon = useTranslations("Common");
    const tImportErr = useTranslations("ImportErrors");
    // Enum codes to labels; an unknown code falls back to its readable form.
    const propertyTypeLabel = (code: string | null | undefined) =>
        code && t.has(`propertyType${code}`) ? t(`propertyType${code}`) : (code ?? "").replace(/_/g, " ");
    const unitTypeLabel = (code: string) =>
        t.has(`unitType${code}`) ? t(`unitType${code}`) : code.replace("BHK", "BHK ");
    const sheetLabel = (sheet: string) => (sheet === "General" ? t("sheetGeneral") : sheet);
    const rowLabel = (row: number | null) => (row == null ? t("rowFile") : t("rowNumber", { row }));
    const locale = useLocale();
    const [stats, setStats] = useState<PropertyStats[]>([]);
    const [loading, setLoading] = useState(true);
    const [error, setError] = useState<string | null>(null);
    const [showProjectForm, setShowProjectForm] = useState(false);
    const [showPropertyForm, setShowPropertyForm] = useState(false);
    const [showBulkRent, setShowBulkRent] = useState(false);
    const [projectFormError, setProjectFormError] = useState<string | null>(null);
    const [propertyFormError, setPropertyFormError] = useState<string | null>(null);
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const canCreate = hasPermission(userRole, 'canCreateProperties');

    // Scale PR B2 task 7: search, page, size and the table/cards view toggle
    // live in the URL via the shared `useUrlState` hook (same pattern as the
    // Renters/Tickets lists) — this list is small and stays client-side, so
    // only the bookmark shape changes, not the fetch.
    const [viewModeParam, setViewModeParam] = useUrlState("view", "table");
    const viewMode = viewModeParam === "cards" ? "cards" : "table";
    const setViewMode = (v: "table" | "cards") => setViewModeParam(v);
    const [pageParam, setPageParam] = useUrlState("page", "1");
    const [sizeParam, setSizeParam] = useUrlState("size", "25");
    // A negative or zero page (a hand-edited or otherwise malformed bookmark,
    // e.g. `?page=-3`) is clamped to 1 rather than passed through.
    const currentPage = Math.max(1, parseInt(pageParam, 10) || 1);
    // A hand-edited or bookmarked size outside the API's accepted range
    // (`?size=1000` — the API caps a page at 200 — or `?size=-5`) is clamped
    // rather than passed through, so the page-count math never goes negative
    // or silently exceeds what the server will actually return.
    const itemsPerPage = Math.min(200, Math.max(1, parseInt(sizeParam, 10) || 25));
    const [searchQuery, setSearchQueryParam] = useUrlState("q", "");
    const setSearchQuery = (v: string) => { setSearchQueryParam(v); setPageParam("1"); };
    const [confirmDialog, setConfirmDialog] = useState<{
        title: string;
        description: string;
        confirmText: string;
        isDestructive: boolean;
        onConfirm: () => void;
    } | null>(null);

    const [projectFormData, setProjectFormData] = useState({
        nameEn: "",
        nameAr: "",
        emirate: "DUBAI",
        address: "",
        makaniNumber: "",
        type: "RESIDENTIAL",
        fixedExpenses: 0
    });

    const [propertyFormData, setPropertyFormData] = useState({
        propertyId: "",
        unitNumber: "",
        type: "BHK1",
        sizeSqft: 0,
        areaUnit: "SQFT" as AreaUnit,
        expectedRent: 0,
        actualRent: 0,
        status: "VACANT",
        currentTenantName: ""
    });

    const [showImportForm, setShowImportForm] = useState(false);
    const [importFile, setImportFile] = useState<File | null>(null);
    const [importPreview, setImportPreview] = useState<string[][]>([]);
    const [importLoading, setImportLoading] = useState(false);
    const [importResult, setImportResult] = useState<any>(null);
    const [importFormData, setImportFormData] = useState({
        nameEn: "", nameAr: "", emirate: "DUBAI", address: "", type: "RESIDENTIAL", makaniNumber: ""
    });

    // Portfolio Import state
    const [showPortfolioImport, setShowPortfolioImport] = useState(false);
    const [portfolioFile, setPortfolioFile] = useState<File | null>(null);
    // Ruling 10 Dec 2026: upload → preview → Approve (or Cancel) → processing → result.
    const [portfolioStep, setPortfolioStep] = useState<"upload" | "previewing" | "preview" | "processing" | "result">("upload");
    const [portfolioPreview, setPortfolioPreview] = useState<ImportPreview | null>(null);
    const [portfolioApproving, setPortfolioApproving] = useState(false);
    const [portfolioPreviewError, setPortfolioPreviewError] = useState<string | null>(null);
    const [portfolioJobId, setPortfolioJobId] = useState<string | null>(null);
    const [portfolioResult, setPortfolioResult] = useState<any>(null);
    const [portfolioUploading, setPortfolioUploading] = useState(false);
    const [portfolioTemplateError, setPortfolioTemplateError] = useState<string | null>(null);
    const pollingRef = useRef<NodeJS.Timeout | null>(null);

    useEffect(() => {
        fetchStats();
        const onVisibilityChange = () => {
            if (document.visibilityState === "visible") fetchStats();
        };
        document.addEventListener("visibilitychange", onVisibilityChange);
        return () => document.removeEventListener("visibilitychange", onVisibilityChange);
    }, []);

    // Break round 3, F1: a refresh (tab back in view, after a save) supersedes
    // the one in flight, and unmount aborts it — silently.
    const beginStats = useLatestRequest();
    const fetchStats = async () => {
        const { signal, isCurrent } = beginStats();
        try {
            const res = await fetch("/api/proxy/v1/properties", { signal });
            if (res.ok) {
                const data = await res.json();
                if (!isCurrent()) return;
                setStats(data);
                setError(null);
            } else if (isCurrent()) {
                setError(tCommon("loadFailedProperties"));
            }
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            console.error(err);
            setError(tCommon("loadFailedProperties"));
        } finally {
            if (isCurrent()) setLoading(false);
        }
    };

    const handleProjectSubmit = async (ev: React.FormEvent) => {
        ev.preventDefault();
        setProjectFormError(null);
        try {
            const res = await fetch("/api/proxy/v1/properties", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(projectFormData)
            });
            await throwIfNotOk(res);
            setShowProjectForm(false);
            fetchStats();
            setProjectFormData({
                nameEn: "",
                nameAr: "",
                emirate: "DUBAI",
                address: "",
                makaniNumber: "",
                type: "RESIDENTIAL",
                fixedExpenses: 0
            });
        } catch (err) {
            console.error(err);
            setProjectFormError(
                err instanceof ApiError
                    ? (/^Validation failed/.test(err.message)
                        // Keep the server's reason, without the "Validation failed: field:" prefix.
                        ? (err.message.includes("nameEn") ? t("projectNameRequired")
                            : err.message.replace(/^Validation failed:?\s*(\w+:\s*)?/, "") || t("projectCreateFailed"))
                        : err.message)
                    : t("projectCreateFailed")
            );
        }
    };

    const handlePropertySubmit = async (ev: React.FormEvent) => {
        ev.preventDefault();
        setPropertyFormError(null);
        try {
            const res = await fetch("/api/proxy/v1/units", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({
                    property: { id: propertyFormData.propertyId },
                    unitNumber: propertyFormData.unitNumber,
                    type: propertyFormData.type,
                    // Changeset 209: sizeSqft is always square feet; areaUnit is what was typed.
                    sizeSqft: propertyFormData.sizeSqft ? toSqft(propertyFormData.sizeSqft, propertyFormData.areaUnit) : propertyFormData.sizeSqft,
                    areaUnit: propertyFormData.areaUnit,
                    expectedRent: propertyFormData.expectedRent,
                    actualRent: propertyFormData.actualRent,
                    status: propertyFormData.status,
                    currentTenantName: propertyFormData.currentTenantName
                })
            });
            await throwIfNotOk(res);
            setShowPropertyForm(false);
            fetchStats();
            setPropertyFormData({
                propertyId: "",
                unitNumber: "",
                type: "BHK1",
                sizeSqft: 0,
                areaUnit: "SQFT" as AreaUnit,
                expectedRent: 0,
                actualRent: 0,
                status: "VACANT",
                currentTenantName: ""
            });
        } catch (err) {
            console.error(err);
            setPropertyFormError(err instanceof ApiError ? err.message : t("propertyCreateFailed"));
        }
    };

    const handleFileSelect = (file: File) => {
        setImportFile(file);
        const reader = new FileReader();
        reader.onload = (e) => {
            const text = e.target?.result as string;
            const rows = text.split("\n").filter(r => r.trim()).map(r => r.split(","));
            setImportPreview(rows.slice(0, 6)); // header + 5 rows
        };
        reader.readAsText(file);
    };

    const handlePortfolioUpload = async () => {
        if (!portfolioFile) return;
        setPortfolioUploading(true);
        try {
            const formData = new FormData();
            formData.append("file", portfolioFile);
            // The dry run first: nothing is imported until the preview is approved.
            const res = await fetch("/api/proxy/v1/import/portfolio/preview", { method: "POST", body: formData });
            const data = await res.json();
            if (res.ok && data.previewId) {
                setPortfolioJobId(data.jobId);
                setPortfolioPreviewError(null);
                setPortfolioStep("previewing");
                const ready = await waitForPreview(importPreviewApi.portfolio.get, data.previewId);
                if (ready.status !== "READY" || !ready.plan) {
                    setPortfolioResult({ status: "FAILED", errors: [{ sheet: "General", row: 0, field: "", message: t("uploadFailed") }] });
                    setPortfolioStep("result");
                    return;
                }
                setPortfolioPreview(ready);
                setPortfolioStep("preview");
            } else {
                setPortfolioResult({ status: "FAILED", errors: [{ sheet: "General", row: 0, field: "", message: data.error || t("uploadFailed") }] });
                setPortfolioStep("result");
            }
        } catch (err) {
            setPortfolioResult({ status: "FAILED", errors: [{ sheet: "General", row: 0, field: "", message: t("networkError") }] });
            setPortfolioStep("result");
        } finally {
            setPortfolioUploading(false);
        }
    };

    const approvePortfolioPreview = async () => {
        if (!portfolioPreview || portfolioApproving) return;
        setPortfolioApproving(true);
        setPortfolioPreviewError(null);
        try {
            const { jobId } = await importPreviewApi.portfolio.approve(portfolioPreview.previewId);
            setPortfolioJobId(jobId);
            setPortfolioStep("processing");
            pollPortfolioStatus(jobId);
        } catch (err) {
            const code = refusalCode(err);
            setPortfolioPreviewError(code && tImportErr.has(code.replace(/\./g, "_"))
                ? tImportErr(code.replace(/\./g, "_"))
                : err instanceof ApiError ? err.message : t("networkError"));
        } finally {
            setPortfolioApproving(false);
        }
    };

    const cancelPortfolioPreview = () => {
        if (portfolioPreview) importPreviewApi.portfolio.cancel(portfolioPreview.previewId).catch(() => undefined);
        setPortfolioPreview(null);
        setPortfolioPreviewError(null);
        setPortfolioStep("upload");
    };

    useEffect(() => {
        return () => {
            if (pollingRef.current) clearInterval(pollingRef.current);
        };
    }, []);

    const pollPortfolioStatus = (jobId: string) => {
        const maxPolls = 150; // ~5 minutes at 2s per poll
        let polls = 0;
        const stopWithError = (message: string) => {
            if (pollingRef.current) clearInterval(pollingRef.current);
            pollingRef.current = null;
            setPortfolioResult({ status: "FAILED", errors: [{ sheet: "General", row: 0, field: "", message }] });
            setPortfolioStep("result");
        };
        const interval = setInterval(async () => {
            polls += 1;
            try {
                const res = await fetch(`/api/proxy/v1/import/portfolio/${jobId}/status`);
                if (res.status === 401 || res.status === 403) {
                    stopWithError(t("importSessionExpired"));
                    return;
                }
                if (res.status === 404) {
                    stopWithError(t("importJobNotFound"));
                    return;
                }
                if (!res.ok) {
                    if (polls >= maxPolls) stopWithError(t("importStatusFailed"));
                    return;
                }
                const data = await res.json();
                if (data.status === "COMPLETED" || data.status === "VALIDATION_FAILED" || data.status === "FAILED") {
                    clearInterval(interval);
                    pollingRef.current = null;
                    setPortfolioResult(data);
                    setPortfolioStep("result");
                    if (data.status === "COMPLETED") fetchStats();
                } else if (polls >= maxPolls) {
                    stopWithError(t("importTimedOut"));
                }
            } catch {
                if (polls >= maxPolls) stopWithError(t("importStatusNetworkError"));
            }
        }, 2000);
        pollingRef.current = interval;
    };

    const downloadPortfolioTemplate = async () => {
        setPortfolioTemplateError(null);
        try {
            const res = await fetch("/api/proxy/v1/import/portfolio/template");
            if (!res.ok) {
                setPortfolioTemplateError(t("templateDownloadFailed"));
                return;
            }
            const blob = await res.blob();
            const url = URL.createObjectURL(blob);
            const a = document.createElement("a");
            a.href = url;
            a.download = "portfolio-import-template.xlsx";
            a.click();
            URL.revokeObjectURL(url);
        } catch {
            setPortfolioTemplateError(t("templateDownloadFailed"));
        }
    };

    const resetPortfolioImport = () => {
        if (pollingRef.current) {
            clearInterval(pollingRef.current);
            pollingRef.current = null;
        }
        setShowPortfolioImport(false);
        setPortfolioFile(null);
        setPortfolioStep("upload");
        setPortfolioJobId(null);
        setPortfolioResult(null);
        setPortfolioUploading(false);
        setPortfolioTemplateError(null);
        setPortfolioPreview(null);
        setPortfolioPreviewError(null);
    };

    const downloadTemplate = async () => {
        const res = await fetch("/api/proxy/v1/properties/import/template");
        const blob = await res.blob();
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = "property-import-template.csv";
        a.click();
        URL.revokeObjectURL(url);
    };

    const handleImportSubmit = async (ev: React.FormEvent) => {
        ev.preventDefault();
        if (!importFile) return;
        setImportLoading(true);
        try {
            const formData = new FormData();
            formData.append("file", importFile);
            formData.append("nameEn", importFormData.nameEn);
            formData.append("nameAr", importFormData.nameAr);
            formData.append("emirate", importFormData.emirate);
            formData.append("address", importFormData.address);
            formData.append("type", importFormData.type);
            formData.append("makaniNumber", importFormData.makaniNumber);

            const res = await fetch("/api/proxy/v1/properties/import", {
                method: "POST",
                body: formData,
            });
            const data = await res.json().catch(() => ({ error: true, message: t("importFailedStatus", { status: res.status }) }));
            setImportResult(data);
            if (res.ok) fetchStats();
        } catch (err) {
            console.error(err);
            setImportResult({ error: true, message: t("importNetworkError") });
        } finally {
            setImportLoading(false);
        }
    };

    const filteredStats = stats.filter(s => {
        // A whitespace-only search (typed and not yet cleared, or a stray
        // bookmarked `?q=%20`) is treated as no search — trimmed to empty —
        // rather than excluding every property.
        if (!searchQuery.trim()) return true;
        const q = searchQuery.trim().toLowerCase();
        return (
            s.property.nameEn?.toLowerCase().includes(q) ||
            s.property.nameAr?.toLowerCase().includes(q) ||
            s.property.address?.toLowerCase().includes(q) ||
            s.property.emirate?.toLowerCase().includes(q) ||
            s.property.type?.toLowerCase().includes(q)
        );
    });
    const totalItems = filteredStats.length;
    const totalPages = Math.max(1, Math.ceil(totalItems / itemsPerPage));
    // Controller ruling (Scale PR B2 task 7): a bookmarked page beyond the
    // last page for the current (filtered) result set — e.g. a stale
    // `?page=9`, or the last property on the last page got deleted — clamps
    // to the last page instead of rendering a blank table. This list is
    // client-side, so the ruling is against the filtered count, not a server
    // response.
    useEffect(() => {
        if (totalItems > 0 && currentPage > totalPages) setPageParam(String(totalPages));
    }, [totalItems, totalPages, currentPage, setPageParam]);
    const paginatedItems = filteredStats.slice((currentPage - 1) * itemsPerPage, currentPage * itemsPerPage);

    if (loading) {
        return (
            <div>
                <div className="flex flex-col md:flex-row md:items-center justify-between gap-4 mb-10">
                    <div>
                        <div className="h-6 w-40 bg-input rounded-lg animate-pulse mb-2" />
                        <div className="h-4 w-72 bg-background rounded-lg animate-pulse" />
                    </div>
                    <div className="flex gap-3">
                        <div className="h-10 w-32 bg-input rounded-lg animate-pulse" />
                        <div className="h-10 w-32 bg-background rounded-lg animate-pulse" />
                    </div>
                </div>
                <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-8">
                    {[...Array(6)].map((_, i) => (
                        <div key={i} className="bg-surface rounded-xl p-6 border border-border">
                            <div className="flex justify-between items-start mb-6">
                                <div className="w-12 h-12 bg-background rounded-xl animate-pulse" />
                                <div className="h-5 w-20 bg-background rounded-lg animate-pulse" />
                            </div>
                            <div className="h-5 w-36 bg-input rounded-lg animate-pulse mb-2" />
                            <div className="h-3 w-28 bg-background rounded animate-pulse mb-4" />
                            <div className="grid grid-cols-2 gap-4 mt-4">
                                <div className="bg-background rounded-xl p-3 border border-border">
                                    <div className="h-2 w-16 bg-background rounded animate-pulse mb-2" />
                                    <div className="h-4 w-8 bg-input rounded animate-pulse" />
                                </div>
                                <div className="bg-background rounded-xl p-3 border border-border">
                                    <div className="h-2 w-16 bg-background rounded animate-pulse mb-2" />
                                    <div className="h-4 w-8 bg-input rounded animate-pulse" />
                                </div>
                            </div>
                        </div>
                    ))}
                </div>
            </div>
        );
    }

    return (
        <div>
            {/* Error Banner */}
            {error && (
                <div className="mb-6 flex items-center justify-between gap-3 bg-error/10 border border-error/30 text-error rounded-xl px-5 py-3">
                    <div className="flex items-center gap-2">
                        <AlertCircle size={16} />
                        <span className="text-sm font-medium">{error}</span>
                    </div>
                    <button
                        onClick={() => { setError(null); setLoading(true); fetchStats(); }}
                        className="cursor-pointer flex items-center gap-1.5 text-xs font-semibold bg-error/10 hover:bg-error/20 px-3 py-1.5 rounded-lg transition-colors"
                    >
                        <RefreshCw size={12} />
                        {t("retry")}
                    </button>
                </div>
            )}

            <div className="flex flex-col gap-4 mb-10">
                <div data-tour="properties-header">
                    <h1 className="text-xl font-bold text-foreground tracking-tight mb-1">
                        {t("projects")}
                    </h1>
                    <p className="text-xs text-muted font-medium">
                        {t("projectsDescription")}
                    </p>
                </div>
                <div className="flex flex-col md:flex-row md:items-center justify-between gap-3">
                    <div className="relative">
                        <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted" />
                        <input
                            type="text"
                            placeholder={t("search")}
                            value={searchQuery}
                            onChange={(e) => setSearchQuery(e.target.value)}
                            className="ps-9 pe-4 py-2 bg-surface border border-border rounded-lg text-sm text-foreground placeholder:text-muted/50 focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none w-64 transition-all"
                        />
                    </div>
                    <div className="flex flex-wrap items-center gap-3">
                    <div className="flex items-center bg-input rounded-lg p-0.5 border border-border">
                        <button
                            onClick={() => setViewMode("table")}
                            className={cn(
                                "px-3 py-1.5 rounded-md text-xs font-medium transition-all cursor-pointer flex items-center gap-1.5",
                                viewMode === "table" ? "bg-surface text-foreground shadow-sm border border-border" : "text-muted hover:text-foreground"
                            )}
                        >
                            <List size={13} /> {t("table")}
                        </button>
                        <button
                            onClick={() => setViewMode("cards")}
                            className={cn(
                                "px-3 py-1.5 rounded-md text-xs font-medium transition-all cursor-pointer flex items-center gap-1.5",
                                viewMode === "cards" ? "bg-surface text-foreground shadow-sm border border-border" : "text-muted hover:text-foreground"
                            )}
                        >
                            <LayoutGrid size={13} /> {t("cards")}
                        </button>
                    </div>
                    {canCreate && (
                        <>
                            <button
                                onClick={() => {
                                    if (stats.length === 0) {
                                        setConfirmDialog({
                                            title: t("noProjects"),
                                            description: t("addProjectFirst"),
                                            // QA-04: the way forward, not a dead end.
                                            confirmText: t("addProject"),
                                            isDestructive: false,
                                            onConfirm: () => { setConfirmDialog(null); setProjectFormError(null); setShowProjectForm(true); },
                                        });
                                        return;
                                    }
                                    setPropertyFormData(prev => ({ ...prev, propertyId: stats[0].property.id }));
                                    setPropertyFormError(null);
                                    setShowPropertyForm(true);
                                }}
                                data-tour="add-property-btn"
                                data-testid="properties-add-property"
                                className="cursor-pointer flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:opacity-90 transition-all duration-200 active:scale-95 focus:ring-2 focus:ring-primary/30 focus:outline-none"
                            >
                                <Plus size={14} />
                                {t("addProperty")}
                            </button>
                            {/* Spec §7: one primary create action; the rarer ones under More. */}
                            <ActionsMenu
                                label={tList("more")}
                                testId="properties-more-menu"
                                triggerTestId="properties-more"
                                items={[
                                    { id: "project", label: t("addProject"), testId: "properties-add-project", icon: Plus, onSelect: () => { setProjectFormError(null); setShowProjectForm(true); } },
                                    { id: "import", label: t("importProperty"), testId: "properties-import", icon: Upload, onSelect: () => setShowImportForm(true) },
                                    { id: "portfolio", label: t("importPortfolio"), testId: "properties-import-portfolio", icon: FileSpreadsheet, onSelect: () => setShowPortfolioImport(true) },
                                    ...(stats.length > 0 ? [{ id: "bulk-rent", label: t("bulkEditRent"), testId: "properties-bulk-rent", icon: Banknote, onSelect: () => setShowBulkRent(true) }] : []),
                                ]}
                            />
                        </>
                    )}
                    </div>
                </div>
            </div>

            {/* Project Form Modal */}
            {showBulkRent && (
                <BulkExpectedRentDialog
                    open
                    onClose={() => setShowBulkRent(false)}
                    onDone={fetchStats}
                    projects={stats.map(s => ({ id: s.property.id, label: (locale === "ar" && s.property.nameAr) || s.property.nameEn }))}
                />
            )}

            {showProjectForm && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-8 max-w-xl w-full shadow-2xl border border-border relative">
                        <button onClick={() => setShowProjectForm(false)} aria-label={t("close")} className="cursor-pointer absolute end-6 top-6 p-2 text-muted hover:text-foreground transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg"><X size={18} /></button>
                        <h2 className="text-lg font-bold mb-1">{t("addProject")}</h2>
                        <p className="text-xs text-muted mb-8 font-medium">
                            {t("addProjectDescription")}
                        </p>
                        <form onSubmit={handleProjectSubmit} className="grid grid-cols-2 gap-5">
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("nameEn")}</label>
                                <input required placeholder={t("projectNamePlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.nameEn} onChange={ev => setProjectFormData({ ...projectFormData, nameEn: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("nameAr")}</label>
                                <input dir="rtl" placeholder="اسم المشروع بالعربية" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.nameAr} onChange={ev => setProjectFormData({ ...projectFormData, nameAr: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("emirate")}</label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.emirate} onChange={ev => setProjectFormData({ ...projectFormData, emirate: ev.target.value })}>
                                    {["DUBAI", "ABU_DHABI", "SHARJAH", "AJMAN", "UMM_AL_QUWAIN", "RAS_AL_KHAIMAH", "FUJAIRAH"].map(opt => (
                                        <option key={opt} value={opt}>{e(opt)}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("type")}
                                </label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.type} onChange={ev => setProjectFormData({ ...projectFormData, type: ev.target.value })}>
                                    {["RESIDENTIAL", "COMMERCIAL", "MIXED"].map(opt => (
                                        <option key={opt} value={opt}>{propertyTypeLabel(opt)}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-2">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("address")}
                                </label>
                                <input placeholder={t("addressPlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.address} onChange={ev => setProjectFormData({ ...projectFormData, address: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("makaniNumber")}
                                </label>
                                <input placeholder={t("makaniPlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.makaniNumber} onChange={ev => setProjectFormData({ ...projectFormData, makaniNumber: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("fixedExpenses")}
                                </label>
                                <NumberInput money={{ allowZero: true, max: MONEY_MAX_12_2 }} showZero placeholder="0" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={projectFormData.fixedExpenses} onChange={(v) => setProjectFormData({ ...projectFormData, fixedExpenses: v })} />
                            </div>
                            {projectFormError && (
                                <div className="col-span-2 flex items-center gap-2 bg-error/10 border border-error/30 text-error rounded-xl px-4 py-3 text-xs font-medium">
                                    <AlertCircle size={14} className="shrink-0" />
                                    <span>{projectFormError}</span>
                                </div>
                            )}
                            <div className="col-span-2 flex justify-end gap-3 mt-4">
                                <button type="button" onClick={() => setShowProjectForm(false)} className="cursor-pointer px-6 py-3 text-xs font-bold text-muted transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg">{t("cancel")}</button>
                                <button type="submit" className="cursor-pointer px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none">{t("create")}</button>
                            </div>
                        </form>
                    </div>
                </div>
            )}

            {/* Property Form Modal */}
            {showPropertyForm && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-8 max-w-xl w-full shadow-2xl border border-border relative">
                        <button onClick={() => setShowPropertyForm(false)} aria-label={t("close")} className="cursor-pointer absolute end-6 top-6 p-2 text-muted hover:text-foreground transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg"><X size={18} /></button>
                        <h2 className="text-lg font-bold mb-1">{t("addProperty")}</h2>
                        <p className="text-xs text-muted mb-8 font-medium">
                            {t("addPropertyDescription")}
                        </p>
                        <form onSubmit={handlePropertySubmit} className="grid grid-cols-2 gap-5">
                            <div className="col-span-2">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("selectProject")}
                                </label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.propertyId} onChange={ev => setPropertyFormData({ ...propertyFormData, propertyId: ev.target.value })}>
                                    {stats.map(s => (
                                        <option key={s.property.id} value={s.property.id}>{locale === 'ar' ? s.property.nameAr : s.property.nameEn}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("unitNumber")}</label>
                                <input required placeholder={t("unitNumberPlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.unitNumber} onChange={ev => setPropertyFormData({ ...propertyFormData, unitNumber: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("type")}
                                </label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.type} onChange={ev => setPropertyFormData({ ...propertyFormData, type: ev.target.value })}>
                                    {["STUDIO", "BHK1", "BHK2", "BHK3", "PENTHOUSE", "RETAIL", "OFFICE"].map(opt => (
                                        <option key={opt} value={opt}>{unitTypeLabel(opt)}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("sizeSqft")}
                                </label>
                                <div className="flex gap-2">
                                    <NumberInput placeholder="0" className="w-full min-w-0 bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.sizeSqft} onChange={(v) => setPropertyFormData({ ...propertyFormData, sizeSqft: v })} />
                                    <select data-testid="unit-area-unit" aria-label={t("areaUnit")} className="bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.areaUnit} onChange={ev => setPropertyFormData({ ...propertyFormData, areaUnit: ev.target.value as AreaUnit })}>
                                        {AREA_UNITS.map(au => <option key={au} value={au}>{t(`areaUnit${au}`)}</option>)}
                                    </select>
                                </div>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("status")}
                                </label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.status} onChange={ev => setPropertyFormData({ ...propertyFormData, status: ev.target.value })}>
                                    <option value="VACANT">{t("vacant")}</option>
                                    <option value="OCCUPIED">{t("occupied")}</option>
                                </select>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("expectedRent")}</label>
                                <NumberInput money={{ allowZero: true, max: MONEY_MAX_12_2 }} showZero placeholder="50000" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.expectedRent} onChange={(v) => setPropertyFormData({ ...propertyFormData, expectedRent: v })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">
                                    {t("actualRent")}
                                </label>
                                <NumberInput money={{ allowZero: true, max: MONEY_MAX_12_2 }} showZero placeholder="0" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={propertyFormData.actualRent} onChange={(v) => setPropertyFormData({ ...propertyFormData, actualRent: v })} />
                            </div>
                            {propertyFormError && (
                                <div className="col-span-2 flex items-center gap-2 bg-error/10 border border-error/30 text-error rounded-xl px-4 py-3 text-xs font-medium">
                                    <AlertCircle size={14} className="shrink-0" />
                                    <span>{propertyFormError}</span>
                                </div>
                            )}
                            <div className="col-span-2 flex justify-end gap-3 mt-4">
                                <button type="button" onClick={() => setShowPropertyForm(false)} className="cursor-pointer px-6 py-3 text-xs font-bold text-muted transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg">{t("cancel")}</button>
                                <button type="submit" className="cursor-pointer px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none">{t("create")}</button>
                            </div>
                        </form>
                    </div>
                </div>
            )}

            {/* Portfolio Import Modal */}
            {showPortfolioImport && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-8 max-w-2xl w-full shadow-2xl border border-border relative max-h-[90vh] overflow-y-auto">
                        <button onClick={resetPortfolioImport} aria-label={t("close")} className="cursor-pointer absolute end-6 top-6 p-2 text-muted hover:text-foreground transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg">
                            <X size={18} />
                        </button>

                        {/* Step: Upload */}
                        {portfolioStep === "upload" && (
                            <div>
                                <div className="flex items-center gap-3 mb-1">
                                    <div className="w-10 h-10 bg-primary/10 rounded-xl flex items-center justify-center text-primary border border-primary/20">
                                        <FileSpreadsheet size={20} />
                                    </div>
                                    <div>
                                        <h2 className="text-lg font-bold">{t("importPortfolio")}</h2>
                                        <p className="text-xs text-muted font-medium">{t("portfolioImportDesc")}</p>
                                    </div>
                                </div>

                                <div className="mt-6 mb-4 flex items-center justify-between">
                                    <span className="text-xs font-semibold text-muted uppercase tracking-[0.15em]">{t("excelFile")}</span>
                                    <button type="button" onClick={downloadPortfolioTemplate} className="cursor-pointer flex items-center gap-1.5 text-xs font-semibold text-primary hover:text-primary/80 transition-colors">
                                        <Download size={12} />
                                        {t("downloadTemplate")}
                                    </button>
                                </div>

                                {portfolioTemplateError && (
                                    <div className="mb-4 flex items-center gap-2 bg-error/10 border border-error/30 text-error rounded-xl px-4 py-3 text-xs font-medium">
                                        <AlertCircle size={14} className="shrink-0" />
                                        <span>{portfolioTemplateError}</span>
                                    </div>
                                )}

                                <div
                                    className={cn(
                                        "border-2 border-dashed rounded-xl p-10 text-center transition-colors",
                                        portfolioFile ? "border-primary/40 bg-primary/5" : "border-border hover:border-primary/30"
                                    )}
                                    onDragOver={(e) => { e.preventDefault(); e.stopPropagation(); }}
                                    onDrop={(e) => {
                                        e.preventDefault();
                                        e.stopPropagation();
                                        const file = e.dataTransfer.files?.[0];
                                        if (file && file.name.toLowerCase().endsWith(".xlsx")) setPortfolioFile(file);
                                    }}
                                >
                                    {portfolioFile ? (
                                        <div className="flex items-center justify-center gap-3">
                                            <FileSpreadsheet size={18} className="text-primary" />
                                            <span className="text-sm font-semibold text-foreground">{portfolioFile.name}</span>
                                            <span className="text-xs text-muted">({t("fileSizeKb", { size: (portfolioFile.size / 1024).toFixed(1) })})</span>
                                            <button type="button" onClick={() => setPortfolioFile(null)} className="cursor-pointer text-muted hover:text-error transition-colors ms-2">
                                                <X size={14} />
                                            </button>
                                        </div>
                                    ) : (
                                        <label className="cursor-pointer">
                                            <div className="flex flex-col items-center gap-3">
                                                <Upload size={28} className="text-muted" />
                                                <span className="text-xs text-muted font-medium">{t("dropXlsx")}</span>
                                                <span className="text-[10px] text-muted/60">{t("portfolioSheets")}</span>
                                            </div>
                                            <input
                                                type="file"
                                                accept=".xlsx"
                                                className="hidden"
                                                onChange={(e) => {
                                                    const file = e.target.files?.[0];
                                                    if (file) setPortfolioFile(file);
                                                }}
                                            />
                                        </label>
                                    )}
                                </div>

                                <div className="flex justify-end gap-3 mt-6">
                                    <button type="button" onClick={resetPortfolioImport} className="cursor-pointer px-6 py-3 text-xs font-bold text-muted transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg">{t("cancel")}</button>
                                    <button
                                        type="button"
                                        onClick={handlePortfolioUpload}
                                        disabled={!portfolioFile || portfolioUploading}
                                        className={cn(
                                            "cursor-pointer px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none flex items-center gap-2",
                                            (!portfolioFile || portfolioUploading) && "opacity-50 cursor-not-allowed"
                                        )}
                                    >
                                        {portfolioUploading ? <><Loader2 size={14} className="animate-spin" /> {t("uploading")}</> : <>{t("uploadAndPreview")}</>}
                                    </button>
                                </div>

                                {/* 9 Dec: any file in, this template out — the user reviews and uploads it above. */}
                                <AiFormatPanel />
                            </div>
                        )}

                        {/* Step: the dry run (ruling 10 Dec 2026) */}
                        {portfolioStep === "previewing" && (
                            <div className="text-center py-8" data-testid="portfolio-previewing">
                                <Loader2 size={40} className="animate-spin text-primary mx-auto mb-6" />
                                <h2 className="text-lg font-bold mb-2">{t("previewingImport")}</h2>
                                <p className="text-xs text-muted font-medium">{t("previewingImportDesc")}</p>
                            </div>
                        )}
                        {portfolioStep === "preview" && portfolioPreview?.plan && (
                            <ImportPreviewPanel
                                plan={portfolioPreview.plan}
                                fileName={portfolioPreview.fileName}
                                approving={portfolioApproving}
                                error={portfolioPreviewError}
                                onApprove={approvePortfolioPreview}
                                onCancel={cancelPortfolioPreview}
                            />
                        )}

                        {/* Step: Processing */}
                        {portfolioStep === "processing" && (
                            <div className="text-center py-8">
                                <Loader2 size={40} className="animate-spin text-primary mx-auto mb-6" />
                                <h2 className="text-lg font-bold mb-2">{t("processingImport")}</h2>
                                <p className="text-xs text-muted font-medium mb-1">{t("processingImportDesc")}</p>
                                <p className="text-[10px] text-muted/60">{t("processingImportHint")}</p>
                            </div>
                        )}

                        {/* Step: Result */}
                        {portfolioStep === "result" && portfolioResult && (
                            <div>
                                {portfolioResult.status === "COMPLETED" ? (
                                    <>
                                        <div className="flex items-center gap-3 mb-6">
                                            <div className="w-10 h-10 bg-success/10 rounded-xl flex items-center justify-center text-success border border-success/20">
                                                <CheckCircle2 size={20} />
                                            </div>
                                            <div>
                                                <h2 className="text-lg font-bold text-success">{t("importSuccessful")}</h2>
                                                <p className="text-xs text-muted font-medium">{t("portfolioImported")}</p>
                                            </div>
                                        </div>

                                        <div className="grid grid-cols-3 gap-3 mb-6">
                                            {[
                                                { label: t("resultProperties"), count: portfolioResult.propertiesCreated },
                                                { label: t("resultBuildings"), count: portfolioResult.buildingsCreated },
                                                { label: t("resultUnits"), count: portfolioResult.unitsCreated },
                                                { label: t("resultRenters"), count: portfolioResult.rentersCreated },
                                                { label: t("resultLeases"), count: portfolioResult.leasesCreated },
                                                // ACTIVE rows actually posted (on the books); any that could
                                                // not post are DRAFT and listed below as "Imported as draft".
                                                { label: t("resultLeasesPosted"), count: portfolioResult.leasesPosted ?? 0 },
                                                { label: t("resultCheques"), count: portfolioResult.chequesCreated ?? portfolioResult.paymentSchedulesCreated ?? 0 },
                                                ...(portfolioResult.chequesFromSheet > 0
                                                    ? [{ label: t("resultChequesFromSheet"), count: portfolioResult.chequesFromSheet }]
                                                    : []),
                                                ...(portfolioResult.bookingDepositsCreated > 0
                                                    ? [{ label: t("resultBookingDeposits"), count: portfolioResult.bookingDepositsCreated }]
                                                    : []),
                                                // Optional Parking sheet; an older server omits both counts.
                                                ...(portfolioResult.parkingBaysCreated > 0
                                                    ? [{ label: t("resultParkingBaysCreated"), count: portfolioResult.parkingBaysCreated }]
                                                    : []),
                                                ...(portfolioResult.parkingBaysUpdated > 0
                                                    ? [{ label: t("resultParkingBaysUpdated"), count: portfolioResult.parkingBaysUpdated }]
                                                    : []),
                                            ].map(item => (
                                                <div key={item.label} className="bg-input/50 rounded-lg p-3 border border-border text-center">
                                                    <p className="text-lg font-bold text-foreground tabular-nums">{item.count}</p>
                                                    <p className="text-[10px] font-semibold text-muted uppercase tracking-wider">{item.label}</p>
                                                </div>
                                            ))}
                                        </div>

                                        {portfolioResult.warnings && portfolioResult.warnings.length > 0 && (
                                            <div className="mb-6 max-h-64 overflow-y-auto">
                                                <h4 className="text-xs font-semibold text-warning mb-2 flex items-center gap-1.5">
                                                    <AlertCircle size={12} />
                                                    {t("warnings")}
                                                    <span className="text-[10px] font-medium text-muted">
                                                        ({portfolioResult.warnings.length})
                                                    </span>
                                                </h4>
                                                <div className="space-y-1">
                                                    {(portfolioResult.warnings as Array<{ sheet: string; row: number | null; field: string; message: string }>).map((w, i) => (
                                                        <div key={i} className="flex items-start gap-2 text-xs bg-warning/5 border border-warning/20 rounded-lg px-3 py-2">
                                                            <span className="text-[10px] font-mono text-muted shrink-0">{sheetLabel(w.sheet)}</span>
                                                            <span className="text-[10px] font-mono text-muted shrink-0">
                                                                {rowLabel(w.row)}
                                                            </span>
                                                            {w.field && <span className="text-[10px] font-semibold text-warning shrink-0">{w.field}:</span>}
                                                            <span className="text-foreground">{w.message}</span>
                                                        </div>
                                                    ))}
                                                </div>
                                            </div>
                                        )}
                                    </>
                                ) : (
                                    <>
                                        <div className="flex items-center gap-3 mb-6">
                                            <div className="w-10 h-10 bg-error/10 rounded-xl flex items-center justify-center text-error border border-error/20">
                                                <AlertCircle size={20} />
                                            </div>
                                            <div>
                                                <h2 className="text-lg font-bold text-error">
                                                    {portfolioResult.status === "VALIDATION_FAILED" ? t("validationFailed") : t("importFailed")}
                                                </h2>
                                                <p className="text-xs text-muted font-medium">
                                                    {portfolioResult.status === "VALIDATION_FAILED"
                                                        ? t("fixErrorsReupload")
                                                        : t("unexpectedImportError")}
                                                </p>
                                            </div>
                                        </div>

                                        {portfolioResult.errors && portfolioResult.errors.length > 0 && (
                                            <div className="mb-6 max-h-64 overflow-y-auto">
                                                {/* Group errors by sheet */}
                                                {Object.entries(
                                                    (portfolioResult.errors as Array<{ sheet: string; row: number | null; field: string; message: string }>)
                                                        .reduce((acc: Record<string, Array<{ row: number | null; field: string; message: string }>>, err) => {
                                                            (acc[err.sheet] = acc[err.sheet] || []).push(err);
                                                            return acc;
                                                        }, {})
                                                ).map(([sheet, errors]) => (
                                                    <div key={sheet} className="mb-3">
                                                        <h4 className="text-xs font-semibold text-foreground mb-1.5 flex items-center gap-1.5">
                                                            <FileSpreadsheet size={12} className="text-muted" />
                                                            {sheetLabel(sheet)}
                                                            <span className="text-[10px] text-error font-medium">({t("errorCount", { count: (errors as Array<{ row: number | null; field: string; message: string }>).length })})</span>
                                                        </h4>
                                                        <div className="space-y-1">
                                                            {(errors as Array<{ row: number | null; field: string; message: string }>).map((err, i) => (
                                                                <div key={i} className="flex items-start gap-2 text-xs bg-error/5 border border-error/10 rounded-lg px-3 py-2">
                                                                    {/* Null is a file-level problem, not row zero. */}
                                                                    <span className="text-[10px] font-mono text-muted shrink-0">
                                                                        {rowLabel(err.row)}
                                                                    </span>
                                                                    {err.field && <span className="text-[10px] font-semibold text-error shrink-0">{err.field}:</span>}
                                                                    <span className="text-foreground">{importErrorText(tImportErr, err as CodedMessage)}</span>
                                                                </div>
                                                            ))}
                                                        </div>
                                                    </div>
                                                ))}
                                            </div>
                                        )}
                                    </>
                                )}

                                <div className="flex justify-end gap-3">
                                    {portfolioResult.status !== "COMPLETED" && (
                                        <button
                                            type="button"
                                            onClick={() => { setPortfolioStep("upload"); setPortfolioFile(null); setPortfolioResult(null); }}
                                            className="cursor-pointer px-6 py-3 text-xs font-bold text-primary transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg"
                                        >
                                            {t("tryAgain")}
                                        </button>
                                    )}
                                    <button
                                        type="button"
                                        onClick={resetPortfolioImport}
                                        className="cursor-pointer px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                    >
                                        {t("close")}
                                    </button>
                                </div>
                            </div>
                        )}
                    </div>
                </div>
            )}

            {/* Import Property Modal */}
            {showImportForm && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm flex items-center justify-center p-4 z-[100]">
                    <div className="bg-surface rounded-xl p-8 max-w-2xl w-full shadow-2xl border border-border relative max-h-[90vh] overflow-y-auto">
                        <button onClick={() => { setShowImportForm(false); setImportFile(null); setImportPreview([]); setImportResult(null); }} aria-label={t("close")} className="cursor-pointer absolute end-6 top-6 p-2 text-muted hover:text-foreground transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg"><X size={18} /></button>
                        <h2 className="text-lg font-bold mb-1">{t("importProperty")}</h2>
                        <p className="text-xs text-muted mb-8 font-medium">
                            {t("importPropertyDesc")}
                        </p>

                        {/* Import Result */}
                        {importResult && (() => {
                            // Success bodies (BulkPropertyImportResultDTO) always carry `errors: []`,
                            // so gate on length, not truthiness. Global-handler failures carry
                            // `{error: true, message}` — render the message, never the boolean flag.
                            const errorList: string[] = Array.isArray(importResult.errors)
                                ? importResult.errors
                                : importResult.errors != null ? [String(importResult.errors)] : [];
                            const failed = errorList.length > 0 || Boolean(importResult.error);
                            return (
                                <div className={cn(
                                    "mb-6 rounded-xl px-5 py-4 border text-sm",
                                    failed
                                        ? "bg-error/10 border-error/30 text-error"
                                        : "bg-success/10 border-success/30 text-success"
                                )}>
                                    {errorList.length > 0 ? (
                                        <div>
                                            <p className="font-semibold mb-2">{t("importFailedList")}</p>
                                            <ul className="list-disc list-inside space-y-1 text-xs">
                                                {errorList.map((err: string, i: number) => (
                                                    <li key={i}>{err}</li>
                                                ))}
                                            </ul>
                                        </div>
                                    ) : failed ? (
                                        <p className="font-semibold">
                                            {typeof importResult.message === "string" && importResult.message
                                                ? importResult.message
                                                : typeof importResult.error === "string"
                                                    ? importResult.error
                                                    : t("importCheckFile")}
                                        </p>
                                    ) : (
                                        <div>
                                            <p className="font-semibold mb-1">{t("importSuccessfulExcl")}</p>
                                            <p className="text-xs">
                                                {importResult.buildingsCreated !== undefined && `${t("buildingsCreated", { count: importResult.buildingsCreated })} `}
                                                {importResult.unitsCreated !== undefined && t("unitsCreated", { count: importResult.unitsCreated })}
                                            </p>
                                        </div>
                                    )}
                                </div>
                            );
                        })()}

                        <form onSubmit={handleImportSubmit} className="grid grid-cols-2 gap-5">
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("nameEn")} *</label>
                                <input required placeholder={t("projectNamePlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.nameEn} onChange={ev => setImportFormData({ ...importFormData, nameEn: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("nameAr")}</label>
                                <input dir="rtl" placeholder="اسم المشروع بالعربية" className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.nameAr} onChange={ev => setImportFormData({ ...importFormData, nameAr: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("emirate")}</label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.emirate} onChange={ev => setImportFormData({ ...importFormData, emirate: ev.target.value })}>
                                    {["DUBAI", "ABU_DHABI", "SHARJAH", "AJMAN", "UMM_AL_QUWAIN", "RAS_AL_KHAIMAH", "FUJAIRAH"].map(opt => (
                                        <option key={opt} value={opt}>{e(opt)}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("type")}</label>
                                <select className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.type} onChange={ev => setImportFormData({ ...importFormData, type: ev.target.value })}>
                                    {["RESIDENTIAL", "COMMERCIAL", "MIXED"].map(opt => (
                                        <option key={opt} value={opt}>{propertyTypeLabel(opt)}</option>
                                    ))}
                                </select>
                            </div>
                            <div className="col-span-2">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("address")}</label>
                                <input placeholder={t("addressPlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.address} onChange={ev => setImportFormData({ ...importFormData, address: ev.target.value })} />
                            </div>
                            <div className="col-span-1">
                                <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1.5 ms-1">{t("makaniNumber")}</label>
                                <input placeholder={t("makaniPlaceholder")} className="w-full bg-input border border-border p-3 rounded-xl text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={importFormData.makaniNumber} onChange={ev => setImportFormData({ ...importFormData, makaniNumber: ev.target.value })} />
                            </div>

                            {/* CSV Upload Section */}
                            <div className="col-span-2 mt-2">
                                <div className="flex items-center justify-between mb-2">
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] ms-1">{t("csvFile")} *</label>
                                    <button type="button" onClick={downloadTemplate} data-testid="properties-import-template" className="cursor-pointer text-xs font-semibold text-primary hover:text-primary/80 transition-colors">
                                        {t("downloadTemplate")}
                                    </button>
                                </div>
                                <p className="text-[10px] text-muted mb-2 ms-1" data-testid="properties-import-csv-help">{t("projectCsvHelp")}</p>
                                <div
                                    className={cn(
                                        "border-2 border-dashed rounded-xl p-6 text-center transition-colors",
                                        importFile ? "border-primary/40 bg-primary/5" : "border-border hover:border-primary/30"
                                    )}
                                    onDragOver={(e) => { e.preventDefault(); e.stopPropagation(); }}
                                    onDrop={(e) => {
                                        e.preventDefault();
                                        e.stopPropagation();
                                        const file = e.dataTransfer.files?.[0];
                                        if (file && file.name.endsWith(".csv")) handleFileSelect(file);
                                    }}
                                >
                                    {importFile ? (
                                        <div className="flex items-center justify-center gap-2">
                                            <Upload size={14} className="text-primary" />
                                            <span className="text-xs font-semibold text-foreground">{importFile.name}</span>
                                            <button type="button" onClick={() => { setImportFile(null); setImportPreview([]); }} className="cursor-pointer text-muted hover:text-error transition-colors ms-2">
                                                <X size={14} />
                                            </button>
                                        </div>
                                    ) : (
                                        <label className="cursor-pointer">
                                            <div className="flex flex-col items-center gap-2">
                                                <Upload size={20} className="text-muted" />
                                                <span className="text-xs text-muted font-medium">{t("dropCsv")}</span>
                                            </div>
                                            <input
                                                type="file"
                                                accept=".csv"
                                                className="hidden"
                                                onChange={(e) => {
                                                    const file = e.target.files?.[0];
                                                    if (file) handleFileSelect(file);
                                                }}
                                            />
                                        </label>
                                    )}
                                </div>
                            </div>

                            {/* CSV Preview */}
                            {importPreview.length > 0 && (
                                <div className="col-span-2 mt-1">
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-2 ms-1">{t("preview")}</label>
                                    <div className="overflow-x-auto rounded-lg border border-border">
                                        <table className="w-full text-xs">
                                            <thead>
                                                <tr className="bg-input/50">
                                                    {importPreview[0]?.map((header, i) => (
                                                        <th key={i} className="px-3 py-2 text-start text-[10px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap">{header.trim()}</th>
                                                    ))}
                                                </tr>
                                            </thead>
                                            <tbody>
                                                {importPreview.slice(1).map((row, ri) => (
                                                    <tr key={ri} className="border-t border-border">
                                                        {row.map((cell, ci) => (
                                                            <td key={ci} className="px-3 py-1.5 text-foreground whitespace-nowrap">{cell.trim()}</td>
                                                        ))}
                                                    </tr>
                                                ))}
                                            </tbody>
                                        </table>
                                    </div>
                                </div>
                            )}

                            <div className="col-span-2 flex justify-end gap-3 mt-4">
                                <button type="button" onClick={() => { setShowImportForm(false); setImportFile(null); setImportPreview([]); setImportResult(null); }} className="cursor-pointer px-6 py-3 text-xs font-bold text-muted transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg">{t("cancel")}</button>
                                <button
                                    type="submit"
                                    disabled={importLoading || !importFile || !importFormData.nameEn}
                                    className={cn(
                                        "cursor-pointer px-8 py-3 bg-primary text-primary-foreground rounded-xl text-xs font-bold transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none",
                                        (importLoading || !importFile || !importFormData.nameEn) && "opacity-50 cursor-not-allowed"
                                    )}
                                >
                                    {importLoading ? t("importing") : t("import")}
                                </button>
                            </div>
                        </form>
                    </div>
                </div>
            )}

            {stats.length > 0 && (
                <>
                    {viewMode === "table" ? (
                        <div data-tour="properties-table" className="bg-surface rounded-xl border border-border overflow-hidden">
                            <div className="overflow-x-auto">
                                <table className="w-full">
                                    <thead>
                                        <tr className="bg-input/50">
                                            <th className="px-5 py-3 text-start text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("name")}
                                            </th>
                                            <th className="px-5 py-3 text-start text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("location")}
                                            </th>
                                            <th className="px-5 py-3 text-start text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("type")}
                                            </th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("unitsCount")}
                                            </th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("vacant")}
                                            </th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("occupancy")}
                                            </th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">{t("revenueAtCapacity")}</th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">{t("actualRevenue")}</th>
                                            <th className="px-5 py-3 text-end text-[11px] font-semibold text-muted uppercase tracking-wider">
                                                {t("actions")}
                                            </th>
                                        </tr>
                                    </thead>
                                    <tbody>
                                        {paginatedItems.map(s => {
                                            const occupancyPct = getOccupancy(s);
                                            return (
                                                <tr key={s.property.id} className="border-b border-border hover:bg-input/30 transition-colors">
                                                    <td className="px-5 py-3.5 text-sm text-foreground font-medium">
                                                        {locale === 'ar' && s.property.nameAr ? s.property.nameAr : s.property.nameEn}
                                                    </td>
                                                    <td className="px-5 py-3.5 text-sm text-foreground">
                                                        {s.property.address || e(s.property.emirate)}
                                                    </td>
                                                    <td className="px-5 py-3.5">
                                                        <span className="text-[10px] font-semibold uppercase tracking-widest px-2.5 py-1 bg-input text-muted rounded-md border border-border">
                                                            {propertyTypeLabel(s.property.type)}
                                                        </span>
                                                    </td>
                                                    <td className="px-5 py-3.5 text-sm text-foreground text-end tabular-nums">{s.propertyCount}</td>
                                                    <td className="px-5 py-3.5 text-sm text-end tabular-nums">
                                                        <span className={cn(s.vacancies > 0 ? "text-warning" : "text-success", "font-medium")}>{s.vacancies}</span>
                                                    </td>
                                                    <td className="px-5 py-3.5 text-end">
                                                        {occupancyPct === null ? (
                                                            <span className="text-xs text-muted">—</span>
                                                        ) : (
                                                            <span className={cn(
                                                                "text-xs font-semibold px-2 py-0.5 rounded-md",
                                                                occupancyPct >= 80 ? "bg-success/10 text-success" :
                                                                occupancyPct >= 50 ? "bg-warning/10 text-warning" :
                                                                "bg-error/10 text-error"
                                                            )}>
                                                                {occupancyPct}%
                                                            </span>
                                                        )}
                                                    </td>
                                                    <td className="px-5 py-3.5 text-sm text-foreground text-end tabular-nums">{formatCurrency(s.revenueAtCapacity)}</td>
                                                    <td className="px-5 py-3.5 text-sm text-foreground text-end tabular-nums">{formatCurrency(s.actualRevenue)}</td>
                                                    <td className="px-5 py-3.5 text-end">
                                                        <Link
                                                            href={`/dashboard/properties/${s.property.id}`}
                                                            className="text-xs font-semibold text-primary hover:text-primary/80 transition-colors"
                                                        >
                                                            {t("manage")}
                                                        </Link>
                                                    </td>
                                                </tr>
                                            );
                                        })}
                                    </tbody>
                                </table>
                            </div>
                        </div>
                    ) : (
                        <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-6">
                            {paginatedItems.map(s => {
                                const occupancyPct = getOccupancy(s);
                                return (
                                    <Link
                                        key={s.property.id}
                                        href={`/dashboard/properties/${s.property.id}`}
                                        className="group bg-surface rounded-xl border border-border hover:shadow-lg hover:border-primary/30 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none overflow-hidden"
                                    >
                                        {/* Header */}
                                        <div className="p-5 pb-4">
                                            <div className="flex justify-between items-start mb-4">
                                                <div className="w-11 h-11 bg-primary/10 rounded-xl flex items-center justify-center text-primary border border-primary/20">
                                                    <Building2 size={20} />
                                                </div>
                                                <span className="text-[10px] font-semibold uppercase tracking-widest px-2.5 py-1 bg-input text-muted rounded-md border border-border">
                                                    {propertyTypeLabel(s.property.type)}
                                                </span>
                                            </div>
                                            <h3 className="text-base font-bold text-foreground tracking-tight mb-1">
                                                {locale === 'ar' && s.property.nameAr ? s.property.nameAr : s.property.nameEn}
                                            </h3>
                                            <p className="text-xs text-muted font-medium flex items-center gap-1.5">
                                                <MapPin size={11} className="text-muted/50" />
                                                {s.property.address || e(s.property.emirate)}
                                            </p>
                                        </div>

                                        {/* Stats Row */}
                                        <div className="grid grid-cols-3 border-t border-border">
                                            <div className="px-5 py-3 border-e border-border">
                                                <p className="text-[10px] font-semibold text-muted uppercase tracking-wider mb-0.5">
                                                    {t("unitsCount")}
                                                </p>
                                                <p className="text-sm font-bold text-foreground tabular-nums">{s.propertyCount}</p>
                                            </div>
                                            <div className="px-5 py-3 border-e border-border">
                                                <p className="text-[10px] font-semibold text-muted uppercase tracking-wider mb-0.5">
                                                    {t("vacant")}
                                                </p>
                                                <p className={cn("text-sm font-bold tabular-nums", s.vacancies > 0 ? "text-warning" : "text-success")}>{s.vacancies}</p>
                                            </div>
                                            <div className="px-5 py-3">
                                                <p className="text-[10px] font-semibold text-muted uppercase tracking-wider mb-0.5">
                                                    {t("revenue")}
                                                </p>
                                                <p className="text-sm font-bold text-foreground tabular-nums">{formatCurrencyCompact(s.actualRevenue)}</p>
                                            </div>
                                        </div>

                                        {/* Occupancy Progress Bar */}
                                        <div className="px-5 py-3 border-t border-border">
                                            <div className="flex justify-between items-center mb-1.5">
                                                <span className="text-[10px] font-semibold text-muted uppercase tracking-wider">
                                                    {t("occupancy")}
                                                </span>
                                                {occupancyPct === null ? (
                                                    <span className="text-xs font-bold text-muted">—</span>
                                                ) : (
                                                    <span className={cn("text-xs font-bold tabular-nums", getOccupancyTextColor(occupancyPct))}>
                                                        {occupancyPct}%
                                                    </span>
                                                )}
                                            </div>
                                            <div className="w-full h-1.5 bg-input rounded-full overflow-hidden">
                                                {occupancyPct !== null && (
                                                    <div
                                                        className={cn("h-full rounded-full transition-all", getOccupancyColor(occupancyPct))}
                                                        style={{ width: `${occupancyPct}%` }}
                                                    />
                                                )}
                                            </div>
                                        </div>

                                        {/* Financial Details */}
                                        <div className="px-5 py-3 bg-input/50 border-t border-border space-y-2">
                                            <div className="flex justify-between items-center">
                                                <span className="text-[11px] text-muted font-medium">{t("revenueAtCapacity")}</span>
                                                <span className="text-[11px] font-semibold text-foreground tabular-nums">{formatCurrencyCompact(s.revenueAtCapacity)}</span>
                                            </div>
                                            {(s.property.fixedExpenses ?? 0) > 0 && (
                                                <div className="flex justify-between items-center">
                                                    <span className="text-[11px] text-muted font-medium">{t("fixedExpenses")}</span>
                                                    <span className="text-[11px] font-semibold text-error tabular-nums">{formatCurrencyCompact(s.property.fixedExpenses)}</span>
                                                </div>
                                            )}
                                            {s.assignedManagers && s.assignedManagers.length > 0 && (
                                                <div className="flex justify-between items-center">
                                                    <span className="text-[11px] text-muted font-medium">{t("propertyManager")}</span>
                                                    <span className="text-[11px] font-semibold text-foreground">{s.assignedManagers.map(m => m.name).join(', ')}</span>
                                                </div>
                                            )}
                                        </div>

                                        {/* Footer CTA */}
                                        <div className="px-5 py-3 border-t border-border flex items-center justify-between">
                                            <span className="text-xs font-semibold text-primary">
                                                {t("manageProperty")}
                                            </span>
                                            <ArrowRight size={14} className="text-primary rtl:rotate-180 group-hover:translate-x-1 rtl:group-hover:-translate-x-1 transition-transform" />
                                        </div>
                                    </Link>
                                );
                            })}
                        </div>
                    )}

                    <Pagination
                        currentPage={currentPage}
                        totalItems={totalItems}
                        itemsPerPage={itemsPerPage}
                        onPageChange={(p) => setPageParam(String(p))}
                        onItemsPerPageChange={(n) => { setSizeParam(String(n)); setPageParam("1"); }}
                    />
                </>
            )}

            {stats.length === 0 && !showProjectForm && (
                <div className="text-center py-24 bg-background border border-dashed border-border rounded-xl flex flex-col items-center">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted mb-6">
                        <Building2 size={32} />
                    </div>
                    <p className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-6">
                        {canCreate ? t("noProjectsFound") : t("noPropertiesAssigned")}
                    </p>
                    {canCreate && (
                        <button onClick={() => setShowProjectForm(true)} className="cursor-pointer text-xs font-bold text-foreground border-b-2 border-primary pb-0.5 hover:text-primary transition-all duration-200 focus:ring-2 focus:ring-primary/30 focus:outline-none">
                            {t("addProject")}
                        </button>
                    )}
                </div>
            )}

            <ConfirmDialog
                isOpen={confirmDialog !== null}
                onClose={() => setConfirmDialog(null)}
                onConfirm={confirmDialog?.onConfirm || (() => {})}
                title={confirmDialog?.title || ""}
                description={confirmDialog?.description}
                confirmText={confirmDialog?.confirmText || "Confirm"}
                isDestructive={confirmDialog?.isDestructive || false}
            />
        </div>
    );
}
