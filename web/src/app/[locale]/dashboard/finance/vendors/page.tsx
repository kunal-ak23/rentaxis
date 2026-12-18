"use client";

import { useState, useEffect, useCallback } from "react";
import { useTranslations, useLocale } from "next-intl";
import { accountName } from "@/lib/api/ledger";
import { Plus, Pencil, Trash2, X, Loader2, Package, Search, AlertCircle, BookOpen, ListChecks } from "lucide-react";
import { fmtAmount } from "@/lib/api/ledger";
import { overdueOf, payablesApi, type AgingFigures } from "@/lib/api/payables";
import { Link } from "@/i18n/routing";
import { Pagination } from "@/components/ui/Pagination";
import { ConfirmDialog } from "@/components/ui/confirm-dialog";
import { ApiError, throwIfNotOk } from "@/lib/api/facilities";
import { serverText } from "@/components/finance/bankrec/serverText";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import AccountPicker from "@/components/finance/AccountPicker";
import { useLatestRequest } from "@/hooks/useLatestRequest";
import { isAbortError } from "@/lib/api/abort";
import type { Page } from "@/lib/api/ledger";

type Account = {
    id: string;
    code: string;
    name: string;
    nameAr?: string | null;
    accountType: string;
};

type Vendor = {
    id: string;
    /** Set by the database on insert; the list sorts oldest first. */
    createdAt?: string | null;
    nameEn: string;
    nameAr: string;
    tradeLicenseNumber: string;
    trn: string;
    email: string;
    phone: string;
    contactPerson: string;
    address: string;
    bankName: string;
    bankAccountNumber: string;
    iban: string;
    payableAccount: Account | null;
    notes: string;
    active: boolean;
    /** Finance-ops spec §2: a PISR's due date defaults to its supplier date plus these days. */
    paymentTermsDays?: number | null;
    /** Changeset 229: the expense account a new purchase invoice line for this vendor starts on. */
    defaultExpenseAccountId?: string | null;
};

const emptyForm = {
    nameEn: "",
    nameAr: "",
    tradeLicenseNumber: "",
    trn: "",
    email: "",
    phone: "",
    contactPerson: "",
    address: "",
    bankName: "",
    bankAccountNumber: "",
    iban: "",
    notes: "",
    active: true,
    paymentTermsDays: "30",
    defaultExpenseAccountId: "",
};

export default function VendorsPage() {
    const t = useTranslations("Vendors");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const [vendors, setVendors] = useState<Vendor[]>([]);
    const [loading, setLoading] = useState(true);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [showModal, setShowModal] = useState(false);
    const [editingVendor, setEditingVendor] = useState<Vendor | null>(null);
    const [submitting, setSubmitting] = useState(false);
    const [formData, setFormData] = useState(emptyForm);
    const [searchQuery, setSearchQuery] = useState("");
    /** The term the server is asked for: the box, trimmed, once typing pauses. */
    const [q, setQ] = useState("");
    const [currentPage, setCurrentPage] = useState(1);
    const [itemsPerPage, setItemsPerPage] = useState(25);
    const [totalItems, setTotalItems] = useState(0);
    const [confirmDialog, setConfirmDialog] = useState<{
        title: string;
        description: string;
        confirmText: string;
        isDestructive: boolean;
        onConfirm: () => void;
    } | null>(null);
    const [formError, setFormError] = useState<string | null>(null);
    const [errorBanner, setErrorBanner] = useState<string | null>(null);
    /** Open, overdue and advance per vendor, from payables aging as of today (spec §2). */
    const [ap, setAp] = useState<Record<string, AgingFigures>>({});

    useEffect(() => {
        const id = setTimeout(() => {
            setQ(searchQuery.trim());
            setCurrentPage(1);
        }, 250);
        return () => clearTimeout(id);
    }, [searchQuery]);

    useEffect(() => {
        payablesApi
            .aging({})
            .then(r => setAp(Object.fromEntries(r.rows.map(row => [row.vendorId, row.figures]))))
            .catch(() => {});
    }, []);

    // Break round 3, F1: a refresh supersedes the read in flight; unmount aborts it, silently.
    // Scale follow-up: one page from GET /vendors/paged, searched on the server (names, TRN,
    // email, phone, contact person — the fields this box always searched) and ordered oldest
    // first there, the house rule for entity lists (tutorial 19).
    const beginVendors = useLatestRequest();
    const fetchVendors = useCallback(async () => {
        const { signal, isCurrent } = beginVendors();
        try {
            const sp = new URLSearchParams({ order: "oldest", page: String(currentPage - 1), size: String(itemsPerPage) });
            if (q) sp.set("q", q);
            const res = await fetch(`/api/proxy/v1/vendors/paged?${sp.toString()}`, { signal });
            if (res.ok) {
                const data: Page<Vendor> = await res.json();
                if (!isCurrent()) return;
                const total = data.totalElements ?? 0;
                const lastPage = Math.max(1, Math.ceil(total / itemsPerPage));
                // A page past the end (the last row on it was just deleted) steps back instead of showing nothing.
                if ((data.content?.length ?? 0) === 0 && total > 0 && currentPage > lastPage) {
                    setCurrentPage(lastPage);
                    return;
                }
                setVendors(data.content ?? []);
                setTotalItems(total);
                setLoadError(null);
            } else if (isCurrent()) {
                // A non-2xx used to leave the state at its initial empty
                // value, so a failed request rendered as "nothing here".
                setLoadError(tCommon("loadFailedVendors"));
            }
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            // A real network failure is a failed load, not "no vendors".
            console.error(err);
            setLoadError(tCommon("loadFailedVendors"));
        } finally {
            if (isCurrent()) setLoading(false);
        }
    }, [q, currentPage, itemsPerPage, tCommon, beginVendors]);

    useEffect(() => {
        fetchVendors();
    }, [fetchVendors]);

    const openAddModal = () => {
        setEditingVendor(null);
        setFormData(emptyForm);
        setFormError(null);
        setShowModal(true);
    };

    const openEditModal = (vendor: Vendor) => {
        setEditingVendor(vendor);
        setFormData({
            nameEn: vendor.nameEn || "",
            nameAr: vendor.nameAr || "",
            tradeLicenseNumber: vendor.tradeLicenseNumber || "",
            trn: vendor.trn || "",
            email: vendor.email || "",
            phone: vendor.phone || "",
            contactPerson: vendor.contactPerson || "",
            address: vendor.address || "",
            bankName: vendor.bankName || "",
            bankAccountNumber: vendor.bankAccountNumber || "",
            iban: vendor.iban || "",
            notes: vendor.notes || "",
            active: vendor.active,
            paymentTermsDays: String(vendor.paymentTermsDays ?? 30),
            defaultExpenseAccountId: vendor.defaultExpenseAccountId ?? "",
        });
        setFormError(null);
        setShowModal(true);
    };

    const handleSubmit = async (ev: React.FormEvent) => {
        ev.preventDefault();
        setSubmitting(true);
        setFormError(null);
        try {
            const body: Record<string, unknown> = {
                nameEn: formData.nameEn,
                nameAr: formData.nameAr,
                tradeLicenseNumber: formData.tradeLicenseNumber,
                trn: formData.trn,
                email: formData.email,
                phone: formData.phone,
                contactPerson: formData.contactPerson,
                address: formData.address,
                bankName: formData.bankName,
                bankAccountNumber: formData.bankAccountNumber,
                iban: formData.iban,
                notes: formData.notes,
                active: formData.active,
                paymentTermsDays: formData.paymentTermsDays === "" ? null : Number(formData.paymentTermsDays),
                // Always sent: the server takes null as "no default".
                defaultExpenseAccountId: formData.defaultExpenseAccountId || null,
            };

            const url = editingVendor
                ? `/api/proxy/v1/vendors/${editingVendor.id}`
                : "/api/proxy/v1/vendors";
            const method = editingVendor ? "PUT" : "POST";

            const res = await fetch(url, {
                method,
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(body),
            });

            await throwIfNotOk(res);
            setShowModal(false);
            setEditingVendor(null);
            setFormData(emptyForm);
            fetchVendors();
        } catch (err) {
            console.error(err);
            setFormError(err instanceof ApiError ? serverText(tCommon, err) : t("saveFailed"));
        } finally {
            setSubmitting(false);
        }
    };

    const showErrorBanner = (message: string) => {
        setErrorBanner(message);
        setTimeout(() => setErrorBanner(null), 5000);
    };

    const handleDelete = (vendor: Vendor) => {
        setConfirmDialog({
            title: t("deleteVendor"),
            description: t("confirmDelete"),
            confirmText: t("delete"),
            isDestructive: true,
            onConfirm: async () => {
                setConfirmDialog(null);
                try {
                    const res = await fetch(`/api/proxy/v1/vendors/${vendor.id}`, {
                        method: "DELETE",
                    });
                    await throwIfNotOk(res);
                    fetchVendors();
                } catch (err) {
                    console.error(err);
                    showErrorBanner(err instanceof ApiError ? serverText(tCommon, err) : t("deleteFailed"));
                }
            },
        });
    };

    const vendorName = (v: Vendor) =>
        locale === "ar" ? v.nameAr || v.nameEn : v.nameEn || v.nameAr;

    // The server searched and paged; this is the page on screen.
    const paginatedVendors = vendors;

    const reload = () => {
        setLoadError(null);
        fetchVendors();
    };

    return (
        <div>
            {loadError && <LoadErrorBanner message={loadError} onRetry={reload} />}
            {/* Header */}
            <div className="flex flex-wrap items-center justify-between gap-3 mb-8">
                <div>
                    <h1 className="mb-1">{t("title")}</h1>
                    <p className="text-sm text-muted">{t("description")}</p>
                </div>
                <div className="flex items-center gap-3 w-full sm:w-auto">
                    <div className="relative flex-1 sm:flex-none">
                        <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted" />
                        <input
                            type="text"
                            placeholder={t("search")}
                            value={searchQuery}
                            onChange={(e) => setSearchQuery(e.target.value)}
                            className="ps-9 pe-4 py-2 bg-surface border border-border rounded-lg text-sm text-foreground placeholder:text-muted/50 focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none w-full sm:w-64 transition-all"
                        />
                    </div>
                    <button
                        onClick={openAddModal}
                        className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:bg-primary/90 transition-all cursor-pointer flex items-center gap-2"
                    >
                        <Plus size={14} />
                        {t("addVendor")}
                    </button>
                </div>
            </div>

            {/* Loading Skeleton */}
            {loading && (
                <div className="space-y-3 animate-pulse">
                    {[1, 2, 3, 4].map((i) => (
                        <div key={i} className="bg-input rounded-xl h-16" />
                    ))}
                </div>
            )}

            {/* Empty State */}
            {!loading && totalItems === 0 && (
                <div className="text-center py-24 bg-background border border-dashed border-border rounded-xl flex flex-col items-center">
                    <div className="w-16 h-16 bg-surface rounded-xl flex items-center justify-center text-muted shadow-sm mb-6">
                        <Package size={28} />
                    </div>
                    <h3 className="text-sm font-bold text-foreground mb-1">
                        {t("noVendorsFound")}
                    </h3>
                    <p className="text-xs text-muted font-medium">
                        {t("createVendorProfile")}
                    </p>
                </div>
            )}

            {/* Vendors Table */}
            {!loading && totalItems > 0 && (
                <div className="bg-surface border border-border rounded-xl overflow-hidden shadow-sm">
                    <div className="overflow-x-auto">
                        <table className="w-full">
                            <thead>
                                <tr className="bg-input/50">
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {locale === "ar" ? t("nameAr") : t("nameEn")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("trn")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("contactPerson")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("phone")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("payableAccount")}
                                    </th>
                                    <th className="text-end px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("open")}
                                    </th>
                                    <th className="text-end px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("overdue")}
                                    </th>
                                    <th className="text-end px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("advance")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("status")}
                                    </th>
                                    <th className="text-start px-5 py-3.5 text-[11px] font-semibold text-muted uppercase tracking-wider">
                                        {t("actions")}
                                    </th>
                                </tr>
                            </thead>
                            <tbody className="divide-y divide-border">
                                {paginatedVendors.map((vendor) => (
                                    <tr
                                        key={vendor.id}
                                        className="hover:bg-input/30 transition-colors"
                                    >
                                        <td className="px-5 py-3 text-xs text-foreground font-medium">
                                            {vendorName(vendor)}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-foreground font-medium">
                                            {vendor.trn || "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-foreground font-medium">
                                            {vendor.contactPerson || "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-foreground font-medium">
                                            {vendor.phone || "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-foreground font-medium">
                                            {vendor.payableAccount
                                                ? `${vendor.payableAccount.code} - ${accountName(vendor.payableAccount, locale)}`
                                                : "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-end tabular-nums" data-testid={`vendor-open-${vendor.id}`}>
                                            {ap[vendor.id]?.openTotal ? <bdi dir="ltr">{fmtAmount(ap[vendor.id].openTotal)}</bdi> : "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-end tabular-nums text-error">
                                            {ap[vendor.id] && overdueOf(ap[vendor.id]) > 0 ? <bdi dir="ltr">{fmtAmount(overdueOf(ap[vendor.id]))}</bdi> : "\u2014"}
                                        </td>
                                        <td className="px-5 py-3 text-xs text-end tabular-nums">
                                            {ap[vendor.id]?.advances ? <bdi dir="ltr">{fmtAmount(ap[vendor.id].advances ?? 0)}</bdi> : "\u2014"}
                                        </td>
                                        <td className="px-5 py-3">
                                            {vendor.active ? (
                                                <span className="bg-success/10 text-success border border-success/20 px-2.5 py-1 rounded-lg text-[10px] font-bold">
                                                    {t("active")}
                                                </span>
                                            ) : (
                                                <span className="bg-input text-muted border border-border px-2.5 py-1 rounded-lg text-[10px] font-bold">
                                                    {t("inactive")}
                                                </span>
                                            )}
                                        </td>
                                        <td className="px-5 py-3">
                                            <div className="flex items-center gap-2">
                                                <Link
                                                    href={`/dashboard/finance/vendors/${vendor.id}`}
                                                    className="p-1.5 text-muted hover:text-primary rounded-lg hover:bg-primary/5 transition-all cursor-pointer"
                                                    aria-label={t("openItems")}
                                                    title={t("openItems")}
                                                    data-testid={`vendor-account-${vendor.id}`}
                                                >
                                                    <ListChecks size={14} />
                                                </Link>
                                                <Link
                                                    href={`/dashboard/finance/general-ledger?vendorId=${vendor.id}`}
                                                    className="p-1.5 text-muted hover:text-primary rounded-lg hover:bg-primary/5 transition-all cursor-pointer"
                                                    aria-label={t("viewLedger")}
                                                    title={t("viewLedger")}
                                                >
                                                    <BookOpen size={14} />
                                                </Link>
                                                <button
                                                    onClick={() => openEditModal(vendor)}
                                                    className="p-1.5 text-muted hover:text-primary rounded-lg hover:bg-primary/5 transition-all cursor-pointer"
                                                    aria-label={t("editVendor")}
                                                >
                                                    <Pencil size={14} />
                                                </button>
                                                <button
                                                    onClick={() => handleDelete(vendor)}
                                                    className="p-1.5 text-muted hover:text-error rounded-lg hover:bg-error/10 transition-all cursor-pointer"
                                                    aria-label={t("deleteVendor")}
                                                >
                                                    <Trash2 size={14} />
                                                </button>
                                            </div>
                                        </td>
                                    </tr>
                                ))}
                            </tbody>
                        </table>
                    </div>
                    <div className="px-5 pb-4">
                        <Pagination
                            currentPage={currentPage}
                            totalItems={totalItems}
                            itemsPerPage={itemsPerPage}
                            onPageChange={setCurrentPage}
                            onItemsPerPageChange={(n) => { setItemsPerPage(n); setCurrentPage(1); }}
                        />
                    </div>
                </div>
            )}

            {/* Add/Edit Modal */}
            {showModal && (
                <div className="fixed inset-0 bg-foreground/40 backdrop-blur-sm z-50 flex items-start justify-center pt-20">
                    <div className="bg-surface rounded-xl p-8 w-full max-w-2xl shadow-2xl border border-border relative max-h-[80vh] overflow-y-auto">
                        <button
                            onClick={() => {
                                setShowModal(false);
                                setEditingVendor(null);
                            }}
                            className="absolute end-6 top-6 p-2 text-muted hover:text-foreground cursor-pointer transition-all duration-200 rounded-lg"
                            aria-label={t("close")}
                        >
                            <X size={18} />
                        </button>
                        <h2 className="text-lg font-bold text-foreground mb-1">
                            {editingVendor ? t("editVendor") : t("addVendor")}
                        </h2>
                        <p className="text-xs text-muted mb-6">
                            {t("description")}
                        </p>

                        <form onSubmit={handleSubmit} className="grid grid-cols-2 gap-5">
                            <div>
                                <label htmlFor="vendor-field-nameEn" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("nameEn")}
                                </label>
                                <input id="vendor-field-nameEn"
                                    required
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.nameEn}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, nameEn: ev.target.value })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-nameAr" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("nameAr")}
                                </label>
                                <input id="vendor-field-nameAr"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.nameAr}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, nameAr: ev.target.value })
                                    }
                                    dir="rtl"
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-tradeLicense" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("tradeLicense")}
                                </label>
                                <input id="vendor-field-tradeLicense"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.tradeLicenseNumber}
                                    onChange={(ev) =>
                                        setFormData({
                                            ...formData,
                                            tradeLicenseNumber: ev.target.value,
                                        })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-trn" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("trn")}
                                </label>
                                <input id="vendor-field-trn"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.trn}
                                    inputMode="numeric"
                                    dir="ltr"
                                    data-testid="vendor-trn"
                                    aria-describedby="vendor-trn-hint"
                                    onChange={(ev) =>
                                        setFormData({ ...formData, trn: ev.target.value })
                                    }
                                />
                                <p id="vendor-trn-hint" className="text-[10px] text-muted mt-1 ms-1">{t("trnHint")}</p>
                            </div>
                            <div>
                                <label htmlFor="vendor-field-paymentTerms" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("paymentTerms")}
                                </label>
                                <input id="vendor-field-paymentTerms"
                                    type="number"
                                    min={0}
                                    max={365}
                                    data-testid="vendor-terms"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.paymentTermsDays}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, paymentTermsDays: ev.target.value })
                                    }
                                />
                            </div>
                            <div className="col-span-2" data-testid="vendor-default-expense">
                                <span className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("defaultExpenseAccount")}
                                </span>
                                <div className="flex items-center gap-2">
                                    <div className="flex-1">
                                        <AccountPicker
                                            value={formData.defaultExpenseAccountId || null}
                                            onChange={id => setFormData({ ...formData, defaultExpenseAccountId: id })}
                                            accountType="EXPENSE"
                                            placeholder={t("defaultExpenseAccount")}
                                        />
                                    </div>
                                    {formData.defaultExpenseAccountId && (
                                        <button
                                            type="button"
                                            data-testid="vendor-default-expense-clear"
                                            onClick={() => setFormData({ ...formData, defaultExpenseAccountId: "" })}
                                            className="text-[11px] text-muted hover:text-error px-2 py-1 cursor-pointer"
                                        >
                                            {t("clearDefaultExpenseAccount")}
                                        </button>
                                    )}
                                </div>
                                <p className="text-[10px] text-muted mt-1 ms-1">{t("defaultExpenseAccountHint")}</p>
                            </div>
                            <div>
                                <label htmlFor="vendor-field-email" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("email")}
                                </label>
                                <input id="vendor-field-email"
                                    type="email"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.email}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, email: ev.target.value })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-phone" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("phone")}
                                </label>
                                <input id="vendor-field-phone"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.phone}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, phone: ev.target.value })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-contactPerson" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("contactPerson")}
                                </label>
                                <input id="vendor-field-contactPerson"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.contactPerson}
                                    onChange={(ev) =>
                                        setFormData({
                                            ...formData,
                                            contactPerson: ev.target.value,
                                        })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-bankName" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("bankName")}
                                </label>
                                <input id="vendor-field-bankName"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.bankName}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, bankName: ev.target.value })
                                    }
                                />
                            </div>
                            <div className="col-span-2">
                                <label htmlFor="vendor-field-address" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("address")}
                                </label>
                                <textarea id="vendor-field-address"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none h-20 resize-none"
                                    value={formData.address}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, address: ev.target.value })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-accountNumber" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("accountNumber")}
                                </label>
                                <input id="vendor-field-accountNumber"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.bankAccountNumber}
                                    onChange={(ev) =>
                                        setFormData({
                                            ...formData,
                                            bankAccountNumber: ev.target.value,
                                        })
                                    }
                                />
                            </div>
                            <div>
                                <label htmlFor="vendor-field-iban" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("iban")}
                                </label>
                                <input id="vendor-field-iban"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none"
                                    value={formData.iban}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, iban: ev.target.value })
                                    }
                                />
                            </div>
                            {/* The payable account is created and remapped by the ledger
                                itself, so it is shown here but never chosen by hand —
                                repointing a vendor's payable mid-life orphans its posted
                                entries. */}
                            <div>
                                <span className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("payableAccount")}
                                </span>
                                <p className="w-full border border-border rounded-lg bg-input p-3 text-xs text-muted">
                                    {editingVendor?.payableAccount
                                        ? `${editingVendor.payableAccount.code} - ${accountName(editingVendor.payableAccount, locale)}`
                                        : t("payableAccountManaged")}
                                </p>
                            </div>
                            <div className="flex items-center gap-3 pt-5">
                                <label className="flex items-center gap-2 cursor-pointer">
                                    <input
                                        type="checkbox"
                                        className="rounded border-border"
                                        checked={formData.active}
                                        onChange={(ev) =>
                                            setFormData({
                                                ...formData,
                                                active: ev.target.checked,
                                            })
                                        }
                                    />
                                    <span className="text-xs font-bold text-muted">
                                        {t("active")}
                                    </span>
                                </label>
                            </div>
                            <div className="col-span-2">
                                <label htmlFor="vendor-field-notes" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5 ms-1">
                                    {t("notes")}
                                </label>
                                <textarea id="vendor-field-notes"
                                    className="w-full border border-border rounded-lg bg-surface p-3 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none h-20 resize-none"
                                    value={formData.notes}
                                    onChange={(ev) =>
                                        setFormData({ ...formData, notes: ev.target.value })
                                    }
                                />
                            </div>
                            {formError && (
                                <div className="col-span-2 flex items-center gap-2 bg-error/10 border border-error/30 text-error rounded-lg px-4 py-3 text-xs font-medium">
                                    <AlertCircle size={14} className="shrink-0" />
                                    <span>{formError}</span>
                                </div>
                            )}
                            <div className="col-span-2 flex justify-end gap-3 mt-2">
                                <button
                                    type="button"
                                    onClick={() => {
                                        setShowModal(false);
                                        setEditingVendor(null);
                                    }}
                                    className="bg-surface text-foreground border border-border px-4 py-2 rounded-lg text-xs font-semibold hover:bg-input transition-all cursor-pointer"
                                >
                                    {t("cancel")}
                                </button>
                                <button
                                    type="submit"
                                    disabled={submitting}
                                    className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:bg-primary/90 transition-all cursor-pointer disabled:opacity-50 flex items-center gap-2"
                                >
                                    {submitting && (
                                        <Loader2 size={14} className="animate-spin" />
                                    )}
                                    {editingVendor ? t("editVendor") : t("addVendor")}
                                </button>
                            </div>
                        </form>
                    </div>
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
            {errorBanner && (
                <div className="fixed bottom-6 left-1/2 -translate-x-1/2 z-[110] bg-error/10 border border-error/30 text-error px-4 py-2 rounded-lg text-xs font-semibold shadow-lg">
                    {errorBanner}
                </div>
            )}
        </div>
    );
}
