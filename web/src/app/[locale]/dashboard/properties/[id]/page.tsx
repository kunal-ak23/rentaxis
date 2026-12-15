"use client";

import { useState, useEffect } from "react";
import { useParams, useRouter } from "next/navigation";
import { useTranslations, useLocale } from "next-intl";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { Link } from "@/i18n/routing";
import { Building2, Home, FileText, ArrowLeft, Plus, MapPin, Upload, Calendar, Banknote, Settings, Wrench, Zap, Hammer, Shield, Hospital, Pill, Siren, HelpCircle, Phone, Mail, Pencil, Trash2, Dumbbell, Car, BookOpen, TrendingUp, Download } from "lucide-react";
import { AmenitiesTab } from "./_components/AmenitiesTab";
import { ParkingTab } from "./_components/ParkingTab";
import { OverviewCounts } from "./_components/OverviewCounts";
import { RentalIndexTab } from "./_components/RentalIndexTab";
import { rentalIndexTabVisible, useRentalIndexEnabled } from "@/components/rentalIndex/useRentalIndexEnabled";
import PropertyAccountsTab from "@/components/finance/PropertyAccountsTab";
import { cn } from "@/lib/utils";
import { useSession } from "next-auth/react";
import { hasPermission, canConfigureRentSettings, type UserRole } from "@/lib/rbac";
import { formatCurrency, formatCurrencyCompact } from "@/lib/format";
import { ApiError, throwIfNotOk } from "@/lib/api/facilities";
import { NumberInput, MoneyTextInput, focusFirstInvalidMoney } from "@/components/ui/NumberInput";
import { MONEY_MAX_12_2, moneyValueOrNull } from "@/lib/money";
import { AccessDeniedState, LoadFailedState, NotFoundState } from "@/components/ui/PageStates";
import { BUILDING_FLOORS_MAX, BUILDING_FLOORS_MIN, floorsInRange, refusalOf, sizeIsValid } from "@/lib/units/unitRules";
import { AREA_UNITS, type AreaUnit, formatArea, toSqft } from "@/lib/units/area";
import { useLatestRequest, type RequestTicket } from "@/hooks/useLatestRequest";
import { isAbortError } from "@/lib/api/abort";
import { Pagination } from "@/components/ui/Pagination";
import { useTabTitle } from "@/components/workspace/WorkspaceContext";
import { ExpectedRentCell } from "@/components/units/ExpectedRentCell";
import { BulkExpectedRentDialog } from "@/components/units/BulkExpectedRentDialog";
import { ImportPreviewPanel } from "@/components/import/ImportPreviewPanel";
import { importPreviewApi, refusalCode, type ImportPreview } from "@/lib/api/importPreview";
import { DeletePortfolioDialog } from "@/components/properties/DeletePortfolioDialog";
import { Toast, useToast } from "@/components/ui/Toast";

type PropertyContact = {
    id: string;
    propertyId: string;
    category: string;
    customLabel?: string;
    name: string;
    phone: string;
    email?: string;
    address?: string;
    notes?: string;
    sortOrder: number;
};

const CONTACT_CATEGORIES = [
    { value: 'PLUMBER', label: 'Plumber', icon: 'Wrench' },
    { value: 'ELECTRICIAN', label: 'Electrician', icon: 'Zap' },
    { value: 'HANDYMAN', label: 'Handyman', icon: 'Hammer' },
    { value: 'SECURITY', label: 'Security', icon: 'Shield' },
    { value: 'HOSPITAL_CLINIC', label: 'Hospital / Clinic', icon: 'Hospital' },
    { value: 'PHARMACY', label: 'Pharmacy', icon: 'Pill' },
    { value: 'BUILDING_MAINTENANCE', label: 'Building Maintenance', icon: 'Building2' },
    { value: 'CIVIL_DEFENSE', label: 'Civil Defense', icon: 'Siren' },
    { value: 'OTHER', label: 'Other', icon: 'HelpCircle' },
] as const;

function getCategoryIcon(category: string) {
    const map: Record<string, React.ElementType> = {
        PLUMBER: Wrench,
        ELECTRICIAN: Zap,
        HANDYMAN: Hammer,
        SECURITY: Shield,
        HOSPITAL_CLINIC: Hospital,
        PHARMACY: Pill,
        BUILDING_MAINTENANCE: Building2,
        CIVIL_DEFENSE: Siren,
        OTHER: HelpCircle,
    };
    return map[category] || HelpCircle;
}

function getCategoryLabel(category: string, customLabel: string | undefined, tc: (key: string) => string, has: (key: string) => boolean) {
    if (category === 'OTHER' && customLabel) return customLabel;
    // The category's translated name; its English label only for a value the catalog does not know.
    const key = `categories.${category}`;
    return has(key) ? tc(key) : CONTACT_CATEGORIES.find(c => c.value === category)?.label || category;
}

const EMPTY_CONTACT_FORM = { category: 'PLUMBER', customLabel: '', name: '', phone: '', email: '', address: '', notes: '' };

/** QA-07: "Dubai Marina, Dubai, Dubai" — skip the emirate when the address already ends with it. */
function formatAddressWithEmirate(address: string | null | undefined, emirate: string | null | undefined, emirateLabel: string): string {
    const trimmed = (address ?? "").trim();
    if (!trimmed) return emirateLabel;
    if (!emirateLabel.trim()) return trimmed;
    const norm = (v: string) => v.trim().replace(/[\s.,;:!-]+$/u, "").toLowerCase();
    const tail = norm(trimmed);
    const names = [emirateLabel, (emirate ?? "").replace(/_/g, " ")].map(norm).filter(Boolean);
    if (names.some((n) => tail === n || tail.endsWith(` ${n}`) || tail.endsWith(`,${n}`))) return trimmed;
    return `${trimmed}, ${emirateLabel}`;
}

export default function PropertyDetailPage() {
    const params = useParams();
    const router = useRouter();
    const t = useTranslations("MasterData");
    const e = useTranslations("Emirates");
    const tOnlinePayments = useTranslations("OnlinePayments");
    const tFacilities = useTranslations("Facilities");
    const tLedger = useTranslations("Ledger");
    const tRentalIndex = useTranslations("RentalIndex");
    const tNav = useTranslations("Navigation");
    const tState = useTranslations("PageState");
    const tc = useTranslations("PropertyContacts");
    const categoryLabel = (category: string, customLabel?: string) =>
        getCategoryLabel(category, customLabel, (k) => tc(k as never), (k) => tc.has(k as never));
    const locale = useLocale();
    const propertyId = params.id as string;

    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;
    const canCreate = hasPermission(userRole, 'canCreateProperties');
    const canManageRentSettings = userRole ? canConfigureRentSettings(userRole) : false;
    const canManageFacilities = hasPermission(userRole, 'canManageFacilities');
    const canManageAccountSetup = hasPermission(userRole, 'canManageAccountSetup');
    // PropertyController's managers endpoint stays SA/TA/PM-only even though
    // ACCOUNTANT now reads the property itself — see rbac.ts's
    // canViewPropertyManagers. Gate both the fetch and the card on it so an
    // ACCOUNTANT visit doesn't log a 403 on every load.
    const canViewManagers = hasPermission(userRole, 'canViewPropertyManagers');
    // Safe delete / archive (changeset 227): admins only, as the endpoints are.
    const canDelete = hasPermission(userRole, 'canDeleteProperties');
    const tSafe = useTranslations("SafeDelete");
    const { toast, showToast } = useToast();
    const [showDelete, setShowDelete] = useState(false);

    const [activeTab, setActiveTab] = useState<"overview" | "buildings" | "units" | "leases" | "amenities" | "parking" | "accounts" | "rentalIndex">("overview");
    const [property, setProperty] = useState<any>(null);
    // Workspace tabs §6: the tab and the browser tab name the project.
    useTabTitle(property ? ((locale === "ar" && property.nameAr ? property.nameAr : property.nameEn) || null) : null);
    const rentalIndexEnabled = useRentalIndexEnabled();
    const showRentalIndex = rentalIndexTabVisible(rentalIndexEnabled, property?.emirate);
    const [propertyLoad, setPropertyLoad] = useState<"loading" | "ok" | "notFound" | "forbidden" | "failed">("loading");
    const [buildings, setBuildings] = useState<any[]>([]);
    const [units, setUnits] = useState<any[]>([]);
    const [managers, setManagers] = useState<any[]>([]);
    const [contacts, setContacts] = useState<PropertyContact[]>([]);
    const [contactDeleteError, setContactDeleteError] = useState(false);
    const [showContactForm, setShowContactForm] = useState(false);
    const [editingContact, setEditingContact] = useState<PropertyContact | null>(null);
    const [contactFormData, setContactFormData] = useState(EMPTY_CONTACT_FORM);
    const [contactSubmitting, setContactSubmitting] = useState(false);
    const [contactFormError, setContactFormError] = useState<string | null>(null);

    useEffect(() => {
        fetchProperty();
        fetchBuildings();
        fetchUnits();
        if (canViewManagers) fetchManagers();
        fetchContacts();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [propertyId, canViewManagers]);

    // Break round 1, F5: a 404/403/500 (or a network failure) used to leave
    // `property` null, and the page kept its skeleton forever. The load now
    // ends in one of: loaded, not found, access denied, or failed (retry).
    // Break round 3, F1: each load is aborted on unmount and superseded by a
    // newer one, silently; a real failure still lands in its state.
    const beginProperty = useLatestRequest();
    const beginBuildings = useLatestRequest();
    const beginUnits = useLatestRequest();
    const beginManagers = useLatestRequest();
    const beginContacts = useLatestRequest();

    const fetchProperty = async () => {
        const { signal, isCurrent } = beginProperty();
        setPropertyLoad("loading");
        try {
            const res = await fetch(`/api/proxy/v1/properties/${propertyId}`, { signal });
            if (!isCurrent()) return;
            if (res.ok) {
                const body = await res.json();
                if (!isCurrent()) return;
                setProperty(body);
                setPropertyLoad("ok");
            } else if (res.status === 404 || res.status === 400) {
                setPropertyLoad("notFound");
            } else if (res.status === 403) {
                setPropertyLoad("forbidden");
            } else {
                setPropertyLoad("failed");
            }
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            setPropertyLoad("failed");
        }
    };

    // Secondary reads: a failure leaves the tab empty rather than breaking the page.
    const fetchList = async <T,>(ticket: RequestTicket, url: string, set: (rows: T[]) => void) => {
        const { signal, isCurrent } = ticket;
        try {
            const res = await fetch(url, { signal });
            if (!res.ok) return;
            const rows = await res.json();
            if (isCurrent()) set(rows);
        } catch (err) {
            if (isAbortError(err) || !isCurrent()) return;
            console.error("Failed to fetch", url, err);
        }
    };

    const fetchBuildings = () => fetchList(beginBuildings(), `/api/proxy/v1/buildings/property/${propertyId}`, setBuildings);

    const fetchUnits = () => fetchList(beginUnits(), `/api/proxy/v1/units/property/${propertyId}`, setUnits);

    // The card is "Property Manager": the server lists only PROPERTY_MANAGER
    // assignees, and a row carrying another role (a security guard assigned to
    // the building) is never shown under that heading.
    const propertyManagers = managers.filter(m => !m.role || m.role === "PROPERTY_MANAGER");
    const fetchManagers = () => fetchList(beginManagers(), `/api/proxy/v1/properties/${propertyId}/managers`, setManagers);

    const fetchContacts = () => fetchList<PropertyContact>(beginContacts(), `/api/proxy/v1/properties/${propertyId}/contacts`, setContacts);

    const openAddContact = () => {
        setEditingContact(null);
        setContactFormData(EMPTY_CONTACT_FORM);
        setContactFormError(null);
        setShowContactForm(true);
    };

    const openEditContact = (contact: PropertyContact) => {
        setEditingContact(contact);
        setContactFormData({
            category: contact.category,
            customLabel: contact.customLabel || '',
            name: contact.name,
            phone: contact.phone,
            email: contact.email || '',
            address: contact.address || '',
            notes: contact.notes || '',
        });
        setContactFormError(null);
        setShowContactForm(true);
    };

    const handleContactSubmit = async (e: React.FormEvent) => {
        e.preventDefault();
        setContactSubmitting(true);
        setContactFormError(null);
        try {
            const payload = {
                ...contactFormData,
                propertyId,
                sortOrder: editingContact ? editingContact.sortOrder : contacts.length,
            };
            const url = editingContact
                ? `/api/proxy/v1/properties/${propertyId}/contacts/${editingContact.id}`
                : `/api/proxy/v1/properties/${propertyId}/contacts`;
            const res = await fetch(url, {
                method: editingContact ? 'PUT' : 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(payload),
            });
            await throwIfNotOk(res);
            setShowContactForm(false);
            setEditingContact(null);
            setContactFormData(EMPTY_CONTACT_FORM);
            fetchContacts();
        } catch (err) {
            setContactFormError(err instanceof ApiError ? err.message : tc("saveFailed"));
        } finally {
            setContactSubmitting(false);
        }
    };

    const handleDeleteContact = async (contactId: string) => {
        if (!confirm(tc("deleteConfirm"))) return;
        // Break-it R2 sweep: a refused delete used to leave the card with no word.
        setContactDeleteError(false);
        try {
            const res = await fetch(`/api/proxy/v1/properties/${propertyId}/contacts/${contactId}`, { method: 'DELETE' });
            if (res.ok) fetchContacts();
            else setContactDeleteError(true);
        } catch {
            setContactDeleteError(true);
        }
    };

    if (propertyLoad === "notFound") {
        return <NotFoundState message={tState("propertyNotFound")} backHref="/dashboard/properties" backLabel={tState("backToProperties")} />;
    }
    if (propertyLoad === "forbidden") return <AccessDeniedState />;
    if (propertyLoad === "failed") return <LoadFailedState onRetry={fetchProperty} />;

    if (!property) return (
        <div className="p-8 max-w-7xl mx-auto space-y-6">
            <div className="h-4 w-32 bg-input rounded animate-pulse" />
            <div className="bg-surface rounded-xl p-8 border border-border">
                <div className="h-6 w-64 bg-input rounded animate-pulse mb-3" />
                <div className="h-4 w-48 bg-background rounded animate-pulse" />
            </div>
            <div className="flex gap-6 border-b border-border pb-4">
                {[1, 2, 3, 4].map(i => (
                    <div key={i} className="h-4 w-20 bg-input rounded animate-pulse" />
                ))}
            </div>
            <div className="grid grid-cols-3 gap-4">
                {[1, 2, 3].map(i => (
                    <div key={i} className="h-24 bg-background rounded-xl animate-pulse" />
                ))}
            </div>
        </div>
    );

    const displayName = locale === "ar" && property.nameAr ? property.nameAr : property.nameEn;

    return (
        <div className="p-8 max-w-7xl mx-auto">
            <button
                onClick={() => router.back()}
                className="flex items-center gap-2 text-xs font-bold text-muted hover:text-foreground mb-6 transition-colors cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded"
            >
                <ArrowLeft size={14} /> Back to Projects
            </button>

            <div className="bg-surface rounded-xl p-8 border border-border mb-8">
                <div className="flex items-start justify-between">
                    <div>
                        <div className="flex items-center gap-3 mb-2">
                            <h1 className="text-2xl font-bold text-foreground tracking-tight">{displayName}</h1>
                            {property.archivedAt && (
                                <span data-testid="property-archived-badge" className="text-[10px] font-bold uppercase tracking-widest px-3 py-1 bg-warning/10 text-warning rounded-lg border border-warning/30">
                                    {tSafe("archived")}
                                </span>
                            )}
                            <span className="text-[10px] font-bold uppercase tracking-widest px-3 py-1 bg-primary/10 text-primary rounded-lg border border-primary/20">
                                {property.type && t.has(`propertyType${property.type}`) ? t(`propertyType${property.type}`) : property.type}
                            </span>
                        </div>
                        <p className="text-sm font-medium text-muted flex items-center gap-2">
                            <MapPin size={14} className="text-muted" />
                            {formatAddressWithEmirate(property.address, property.emirate, property.emirate ? e(property.emirate) : "")}
                            {property.makaniNumber && ` • Makani: ${property.makaniNumber}`}
                        </p>
                    </div>
                    {canManageRentSettings && (
                        <Link
                            href="/dashboard/settings?section=rent"
                            className="flex items-center gap-2 px-4 py-2 rounded-xl text-xs font-bold border border-border text-muted hover:bg-background hover:text-foreground transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Settings size={14} />
                            {tOnlinePayments("rentSettings")}
                        </Link>
                    )}
                </div>
            </div>

            {/* Tabs */}
            <div className="flex items-center gap-6 mb-8 border-b border-border">
                {[
                    { id: "overview", label: t("tabOverview"), icon: Home },
                    { id: "buildings", label: t("tabBuildings"), icon: Building2 },
                    { id: "units", label: t("tabUnits"), icon: Home },
                    { id: "leases", label: t("tabContracts"), icon: FileText },
                    // Gated behind the same canManageFacilities flag passed as
                    // `canManage` to AmenitiesTab/ParkingTab below, so the nav
                    // tabs and the in-tab edit controls can't drift out of sync.
                    ...(canManageFacilities ? [
                        { id: "amenities", label: tFacilities("amenitiesTab"), icon: Dumbbell },
                        { id: "parking", label: tFacilities("parkingTab"), icon: Car },
                    ] : []),
                    // Same flag the AccountController/PropertyAccountController
                    // enforce — a role that can't read the mappings shouldn't be
                    // offered a tab that only 403s.
                    ...(canManageAccountSetup ? [
                        { id: "accounts", label: tLedger("propertyAccounts"), icon: BookOpen },
                    ] : []),
                    // RENTAL_INDEX flag on, a viewing role and a Dubai property; the endpoints 404 otherwise.
                    ...(showRentalIndex ? [
                        { id: "rentalIndex", label: tRentalIndex("tab"), icon: TrendingUp },
                    ] : []),
                ].map(tab => {
                    const Icon = tab.icon;
                    const isActive = activeTab === tab.id;
                    return (
                        <button
                            key={tab.id}
                            onClick={() => setActiveTab(tab.id as any)}
                            className={cn(
                                "flex items-center gap-2 pb-4 text-sm font-bold transition-all duration-200 relative cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded",
                                isActive ? "text-primary" : "text-muted hover:text-foreground"
                            )}
                        >
                            <Icon size={16} />
                            {tab.label}
                            {isActive && (
                                <div className="absolute bottom-0 left-0 right-0 h-0.5 bg-primary rounded-t-full" />
                            )}
                        </button>
                    );
                })}
            </div>

            {/* Content areas */}
            {activeTab === "overview" && (<>
                <OverviewCounts units={units} propertyId={propertyId} showParking={canManageFacilities} />
                {canViewManagers && (
                    <div className="grid grid-cols-1 md:grid-cols-3 gap-6">
                        <div className="bg-background rounded-xl p-6 border border-border col-span-1 md:col-span-2">
                            <p className="text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-4 flex items-center gap-2">
                                <Building2 size={12} className="text-primary/40" />
                                {t("propertyManager")}
                            </p>
                            <div className="grid grid-cols-1 sm:grid-cols-2 gap-4">
                                {propertyManagers.length > 0 ? propertyManagers.map(m => (
                                    <div key={m.id} className="bg-surface p-4 rounded-xl border border-border hover:shadow-md transition-all duration-200 flex flex-col gap-1">
                                        <p className="text-sm font-bold text-foreground">{m.name}</p>
                                        <p className="text-[11px] font-bold text-muted">{m.email}</p>
                                        {m.phoneNumber && (
                                            <p className="text-[11px] font-bold text-primary/70 font-mono mt-1">{m.phoneNumber}</p>
                                        )}
                                    </div>
                                )) : (
                                    <p className="text-xs font-medium text-muted italic">{t("noManagersAssigned")}</p>
                                )}
                            </div>
                        </div>
                    </div>
                )}

                {/* Key Contacts Section */}
                <div className="mt-6">
                    <div className="bg-background rounded-xl p-6 border border-border">
                        <div className="flex items-center justify-between mb-4">
                            <p className="text-xs font-semibold text-muted uppercase tracking-[0.15em] flex items-center gap-2">
                                <Phone size={12} className="text-primary/40" />
                                {tc("title")}
                            </p>
                            {canCreate && (
                                <button
                                    onClick={openAddContact}
                                    className="flex items-center gap-2 bg-primary text-primary-foreground px-3 py-1.5 rounded-full text-[11px] font-bold hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                >
                                    <Plus size={12} /> {tc("add")}
                                </button>
                            )}
                        </div>

                        {contactDeleteError && (
                            <p role="alert" className="mb-3 text-xs text-error">{t("contactDeleteFailed")}</p>
                        )}
                        {contacts.length > 0 ? (
                            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 gap-4">
                                {contacts.map(contact => {
                                    const CategoryIcon = getCategoryIcon(contact.category);
                                    return (
                                        <div key={contact.id} className="bg-surface p-4 rounded-xl border border-border hover:shadow-md transition-all duration-200 flex flex-col gap-2">
                                            <div className="flex items-center justify-between">
                                                <div className="flex items-center gap-2">
                                                    <CategoryIcon size={14} className="text-primary/60" />
                                                    <span className="text-[10px] font-bold uppercase tracking-widest text-muted">
                                                        {categoryLabel(contact.category, contact.customLabel)}
                                                    </span>
                                                </div>
                                                {canCreate && (
                                                    <div className="flex items-center gap-1">
                                                        <button
                                                            onClick={() => openEditContact(contact)}
                                                            aria-label={tc("edit")}
                                                            className="p-1 rounded hover:bg-background text-muted hover:text-foreground transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                                        >
                                                            <Pencil size={12} />
                                                        </button>
                                                        <button
                                                            onClick={() => handleDeleteContact(contact.id)}
                                                            aria-label={tc("delete")}
                                                            className="p-1 rounded hover:bg-error/10 text-muted hover:text-error transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                                                        >
                                                            <Trash2 size={12} />
                                                        </button>
                                                    </div>
                                                )}
                                            </div>
                                            <p className="text-sm font-bold text-foreground">{contact.name}</p>
                                            <a href={`tel:${contact.phone}`} className="text-[11px] font-bold text-primary/70 font-mono flex items-center gap-1 hover:text-primary transition-colors">
                                                <Phone size={11} /> {contact.phone}
                                            </a>
                                            {contact.email && (
                                                <a href={`mailto:${contact.email}`} className="text-[11px] font-medium text-muted flex items-center gap-1 hover:text-foreground transition-colors">
                                                    <Mail size={11} /> {contact.email}
                                                </a>
                                            )}
                                            {contact.address && (
                                                <p className="text-[10px] text-muted flex items-center gap-1">
                                                    <MapPin size={10} /> {contact.address}
                                                </p>
                                            )}
                                            {contact.notes && (
                                                <p className="text-[10px] text-muted italic mt-1">{contact.notes}</p>
                                            )}
                                        </div>
                                    );
                                })}
                            </div>
                        ) : (
                            <p className="text-xs font-medium text-muted italic">{tc("empty")}</p>
                        )}
                    </div>
                </div>

                {canDelete && (
                    <div className="mt-6 bg-background rounded-xl p-6 border border-error/30" data-testid="property-danger-zone">
                        <p className="text-xs font-semibold text-error uppercase tracking-[0.15em] mb-2 flex items-center gap-2">
                            <Trash2 size={12} />
                            {tSafe("dangerZone")}
                        </p>
                        <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-3">
                            <p className="text-xs text-muted">{tSafe("dangerZoneHint")}</p>
                            <button
                                type="button"
                                data-testid="property-delete"
                                onClick={() => setShowDelete(true)}
                                className="flex items-center gap-2 px-4 py-2 rounded-xl text-xs font-bold border border-error/40 text-error hover:bg-error/10 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-error/30 focus:outline-none"
                            >
                                <Trash2 size={14} />
                                {tSafe("deleteOrArchive")}
                            </button>
                        </div>
                    </div>
                )}

                {/* Contact Form Modal */}
                {showContactForm && (
                    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40" onClick={() => setShowContactForm(false)} onKeyDown={(e) => { if (e.key === 'Escape') setShowContactForm(false); }}>
                        <div className="bg-surface rounded-xl border border-border shadow-xl w-full max-w-lg mx-4 p-6" onClick={(e) => e.stopPropagation()}>
                            <h3 className="text-lg font-bold text-foreground mb-4">
                                {editingContact ? tc("edit") : tc("add")}
                            </h3>
                            <form onSubmit={handleContactSubmit} className="space-y-4">
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("category")}</label>
                                    <select
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                        value={contactFormData.category}
                                        onChange={e => setContactFormData({ ...contactFormData, category: e.target.value })}
                                    >
                                        {CONTACT_CATEGORIES.map(c => (
                                            <option key={c.value} value={c.value}>{categoryLabel(c.value)}</option>
                                        ))}
                                    </select>
                                </div>
                                {contactFormData.category === 'OTHER' && (
                                    <div>
                                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("customLabel")}</label>
                                        <input
                                            className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                            placeholder={tc("customLabelPlaceholder")}
                                            value={contactFormData.customLabel}
                                            onChange={e => setContactFormData({ ...contactFormData, customLabel: e.target.value })}
                                        />
                                    </div>
                                )}
                                <div className="grid grid-cols-2 gap-4">
                                    <div>
                                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("name")}</label>
                                        <input
                                            required
                                            className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                            placeholder={tc("namePlaceholder")}
                                            value={contactFormData.name}
                                            onChange={e => setContactFormData({ ...contactFormData, name: e.target.value })}
                                        />
                                    </div>
                                    <div>
                                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("phone")}</label>
                                        <input
                                            required
                                            className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                            placeholder="+971 50 123 4567"
                                            value={contactFormData.phone}
                                            onChange={e => setContactFormData({ ...contactFormData, phone: e.target.value })}
                                        />
                                    </div>
                                </div>
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("email")}</label>
                                    <input
                                        type="email"
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200"
                                        placeholder="email@example.com"
                                        value={contactFormData.email}
                                        onChange={e => setContactFormData({ ...contactFormData, email: e.target.value })}
                                    />
                                </div>
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("address")}</label>
                                    <textarea
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 resize-none"
                                        rows={2}
                                        placeholder={tc("addressPlaceholder")}
                                        value={contactFormData.address}
                                        onChange={e => setContactFormData({ ...contactFormData, address: e.target.value })}
                                    />
                                </div>
                                <div>
                                    <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{tc("notes")}</label>
                                    <textarea
                                        className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 resize-none"
                                        rows={2}
                                        placeholder={tc("notesPlaceholder")}
                                        value={contactFormData.notes}
                                        onChange={e => setContactFormData({ ...contactFormData, notes: e.target.value })}
                                    />
                                </div>
                                {contactFormError && (
                                    <div className="bg-error/10 border border-error/30 rounded-lg px-4 py-3 text-xs text-error">
                                        {contactFormError}
                                    </div>
                                )}
                                <div className="flex justify-end gap-2 pt-2">
                                    <button
                                        type="button"
                                        onClick={() => { setShowContactForm(false); setEditingContact(null); }}
                                        className="px-4 py-2 text-xs font-bold text-muted cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg transition-all duration-200"
                                    >
                                        {tc("cancel")}
                                    </button>
                                    <button
                                        type="submit"
                                        disabled={contactSubmitting}
                                        className="px-4 py-2 bg-primary text-white rounded-lg text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed"
                                    >
                                        {contactSubmitting ? tc("saving") : (editingContact ? tc("update") : tc("save"))}
                                    </button>
                                </div>
                            </form>
                        </div>
                    </div>
                )}
            </>)}

            {activeTab === "buildings" && (
                <BuildingsTab buildings={buildings} propertyId={propertyId} canCreate={canCreate} onUpdate={fetchBuildings}
                    canDelete={canDelete} onToast={showToast} onUnitsChanged={fetchUnits} />
            )}

            {activeTab === "units" && (
                <>
                    {/* The occupancy view (reserved / maintenance, incoming tenant) had no inbound link. */}
                    <div className="flex justify-end mb-3">
                        <Link href={`/dashboard/properties/${propertyId}/units`} data-testid="property-units-page-link"
                            className="text-xs font-semibold text-primary hover:underline">
                            {tNav("openUnitsPage")}
                        </Link>
                    </div>
                    <UnitsTab units={units} buildings={buildings} propertyId={propertyId} canCreate={canCreate} onUpdate={fetchUnits} />
                </>
            )}

            {activeTab === "leases" && (
                <LeasesTab propertyId={propertyId} />
            )}

            {activeTab === "amenities" && (
                <AmenitiesTab propertyId={propertyId} buildings={buildings} canManage={canManageFacilities} />
            )}

            {activeTab === "parking" && (
                <ParkingTab propertyId={propertyId} buildings={buildings} canManage={canManageFacilities} />
            )}

            {activeTab === "accounts" && canManageAccountSetup && (
                <PropertyAccountsTab propertyId={propertyId} />
            )}

            {activeTab === "rentalIndex" && showRentalIndex && (
                <RentalIndexTab propertyId={propertyId} buildings={buildings} emirate={property?.emirate} />
            )}

            {canDelete && (
                <DeletePortfolioDialog
                    kind="property"
                    id={propertyId}
                    displayName={displayName}
                    open={showDelete}
                    onClose={() => setShowDelete(false)}
                    onDeleted={() => { setShowDelete(false); router.push("/dashboard/properties"); }}
                    onArchivedChange={(archivedAt) => setProperty((p: any) => (p ? { ...p, archivedAt } : p))}
                    onToast={showToast}
                />
            )}
            <Toast toast={toast} />
        </div>
    );
}

// ------ BUILDINGS TAB SUB-COMPONENT ------

function BuildingsTab({ buildings, propertyId, canCreate, onUpdate, canDelete, onToast, onUnitsChanged }: any) {
    const t = useTranslations("MasterData");
    const tSafe = useTranslations("SafeDelete");
    const locale = useLocale();
    // Archived buildings are left out of the list the rest of the page (unit forms,
    // amenities, parking) uses; this tab can show them on request, badged.
    const [showArchived, setShowArchived] = useState(false);
    const [withArchived, setWithArchived] = useState<any[] | null>(null);
    const [deleting, setDeleting] = useState<any | null>(null);
    const loadWithArchived = async () => {
        try {
            const res = await fetch(`/api/proxy/v1/buildings/property/${propertyId}?includeArchived=true`);
            if (res.ok) setWithArchived(await res.json());
        } catch {
            // the live list stays on screen
        }
    };
    useEffect(() => {
        if (showArchived) loadWithArchived();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [showArchived, propertyId]);
    const shown: any[] = showArchived && withArchived ? withArchived : buildings;
    const refresh = () => {
        onUpdate();
        onUnitsChanged?.();
        if (showArchived) loadWithArchived();
    };
    const [showForm, setShowForm] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [formError, setFormError] = useState<string | null>(null);
    const [formData, setFormData] = useState({ nameEn: "", nameAr: "", floors: 1 });

    const handleSubmit = async (e: any) => {
        e.preventDefault();
        // Break-it R3 ops3 F3: -3, 0 and 99 999 floors were saved as typed.
        if (!floorsInRange(formData.floors)) {
            setFormError(t("floorsRange", { min: BUILDING_FLOORS_MIN, max: BUILDING_FLOORS_MAX }));
            return;
        }
        setSubmitting(true);
        setFormError(null);
        try {
            const res = await fetch("/api/proxy/v1/buildings", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ ...formData, property: { id: propertyId } })
            });
            await throwIfNotOk(res);
            setShowForm(false);
            setFormData({ nameEn: "", nameAr: "", floors: 1 });
            onUpdate();
        } catch (err) {
            const refusal = err instanceof ApiError ? refusalOf(err.body) : null;
            setFormError(refusal?.code === "building.floorsOutOfRange"
                ? t("floorsRange", { min: BUILDING_FLOORS_MIN, max: BUILDING_FLOORS_MAX })
                : err instanceof ApiError ? err.message : t("buildingSaveFailed"));
        } finally {
            setSubmitting(false);
        }
    };

    return (
        <div>
            <div className="flex justify-between items-center mb-6">
                <h2 className="text-lg font-bold">{t("tabBuildings")}</h2>
                <div className="flex items-center gap-4">
                {canDelete && (
                    <label className="flex items-center gap-2 text-xs font-semibold text-muted cursor-pointer">
                        <input type="checkbox" data-testid="buildings-show-archived" checked={showArchived}
                            onChange={ev => setShowArchived(ev.target.checked)} className="accent-primary" />
                        {tSafe("showArchived")}
                    </label>
                )}
                {canCreate && (
                    <button
                        onClick={() => setShowForm(true)}
                        className="flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-full text-xs font-bold hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                    >
                        <Plus size={14} /> {t("addBuilding")}
                    </button>
                )}
                </div>
            </div>

            {showForm && (
                <form onSubmit={handleSubmit} className="bg-surface p-6 rounded-xl border border-border mb-6 grid grid-cols-3 gap-4">
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("nameEn")}</label>
                        <input required className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.nameEn} onChange={e => setFormData({ ...formData, nameEn: e.target.value })} />
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1 text-right">{t("nameAr")}</label>
                        <input className="w-full bg-input border border-border rounded-lg p-2 text-xs text-right focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.nameAr} onChange={e => setFormData({ ...formData, nameAr: e.target.value })} dir="rtl" />
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("floors")}</label>
                        <NumberInput required min={BUILDING_FLOORS_MIN} max={BUILDING_FLOORS_MAX} step={1} className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={formData.floors} onChange={(v) => setFormData({ ...formData, floors: v })} />
                    </div>
                    {formError && (
                        <div className="col-span-3 bg-error/10 border border-error/30 rounded-lg px-4 py-3 text-xs text-error">
                            {formError}
                        </div>
                    )}
                    <div className="col-span-3 flex justify-end gap-2 mt-2">
                        <button type="button" onClick={() => setShowForm(false)} className="px-4 py-2 text-xs font-bold text-muted cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg transition-all duration-200">{t("cancel")}</button>
                        <button type="submit" disabled={submitting} className="px-4 py-2 bg-primary text-white rounded-lg text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed">{submitting ? t("saving") : t("save")}</button>
                    </div>
                </form>
            )}

            <div className="grid grid-cols-3 gap-4">
                {shown.map((b: any) => (
                    <div key={b.id} data-testid={`building-card-${b.id}`} className={cn("bg-surface rounded-xl p-4 border border-border flex justify-between items-center gap-2 hover:shadow-md transition-all duration-200", b.archivedAt && "opacity-70")}>
                        <div className="min-w-0">
                            <p className="font-bold text-sm text-foreground flex items-center gap-2">
                                {b.nameEn}
                                {b.archivedAt && (
                                    <span data-testid="building-archived-badge" className="text-[9px] font-bold uppercase tracking-widest px-2 py-0.5 bg-warning/10 text-warning rounded border border-warning/30">
                                        {tSafe("archived")}
                                    </span>
                                )}
                            </p>
                            {b.nameAr && <p className="text-xs text-muted font-medium" dir="rtl">{b.nameAr}</p>}
                        </div>
                        <div className="flex items-center gap-2 shrink-0">
                            <div className="text-xs font-bold text-muted bg-background px-2 py-1 rounded-md border border-border">
                                {t("buildingFloorsCount", { count: b.floors })}
                            </div>
                            {canDelete && (
                                <button
                                    type="button"
                                    data-testid={`building-delete-${b.id}`}
                                    aria-label={tSafe("deleteBuilding", { name: b.nameEn })}
                                    title={tSafe("deleteBuilding", { name: b.nameEn })}
                                    onClick={() => setDeleting(b)}
                                    className="p-1.5 rounded-lg text-muted hover:text-error hover:bg-error/10 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-error/30 focus:outline-none"
                                >
                                    <Trash2 size={14} />
                                </button>
                            )}
                        </div>
                    </div>
                ))}
                {shown.length === 0 && !showForm && (
                    <div className="col-span-3 text-center py-12 text-muted font-medium text-xs">{t("noBuildingsYet")}</div>
                )}
            </div>
            {canDelete && deleting && (
                <DeletePortfolioDialog
                    kind="building"
                    id={deleting.id}
                    displayName={(locale === "ar" && deleting.nameAr) || deleting.nameEn}
                    open
                    onClose={() => setDeleting(null)}
                    onDeleted={() => { setDeleting(null); refresh(); }}
                    onArchivedChange={() => refresh()}
                    onToast={onToast}
                />
            )}
        </div>
    );
}

// ------ UNITS TAB SUB-COMPONENT ------

// The bulk upload's column headers (read by name, any order; only UnitNumber is required).
// Client demo 2026-12-01: Building, ParkingSpots and DewaPremiseNo are optional; the sample
// CSV next to the upload shows every column. PR #524 review: AreaUnit (SQFT / SQM, blank
// SQFT) says what Size is in; the older SizeSqft header is still read.
const UNIT_CSV_COLUMNS = "Building, UnitNumber, UnitType, Size, AreaUnit, ExpectedRent, Status, ParkingSpots, DewaPremiseNo";
const UNIT_STATUS_KEY: Record<string, string> = {
    VACANT: "vacant", OCCUPIED: "occupied", RESERVED: "reservedStatus", MAINTENANCE: "maintenanceStatus",
};

function UnitsTab({ units, buildings, propertyId, canCreate, onUpdate }: any) {
    const t = useTranslations("MasterData");
    const locale = useLocale();
    const buildingLabel = (b: any) => (b ? (locale === "ar" && b.nameAr ? b.nameAr : b.nameEn) : "");
    const [showForm, setShowForm] = useState(false);
    const [showBulkUpload, setShowBulkUpload] = useState(false);
    const [showBulkRent, setShowBulkRent] = useState(false);
    const [submitting, setSubmitting] = useState(false);
    const [bulkError, setBulkError] = useState<string | null>(null);
    // Ruling 10 Dec 2026: the CSV is previewed, then approved.
    const [unitsPreview, setUnitsPreview] = useState<ImportPreview | null>(null);
    const [unitsApproving, setUnitsApproving] = useState(false);
    const [unitsPreviewError, setUnitsPreviewError] = useState<string | null>(null);
    const [unitsImported, setUnitsImported] = useState<string | null>(null);
    const tImportErr = useTranslations("ImportErrors");
    const [addUnitError, setAddUnitError] = useState<string | null>(null);
    const [file, setFile] = useState<File | null>(null);
    const [uploadBuildingId, setUploadBuildingId] = useState<string>("");
    const [unitForm, setUnitForm] = useState({
        unitNumber: "", type: "STUDIO", sizeSqft: "", areaUnit: "SQFT" as AreaUnit, expectedRent: "", buildingId: ""
    });

    const unitTypes = ["STUDIO", "BHK1", "BHK2", "BHK3", "PENTHOUSE", "RETAIL", "OFFICE"];

    const handleAddUnit = async (e: any) => {
        e.preventDefault();
        if (focusFirstInvalidMoney(e.currentTarget)) return;
        // Break-it R3 ops3 F2: the rule the server applies to every unit, said here first.
        if (!sizeIsValid(unitForm.sizeSqft)) {
            setAddUnitError(t("unitSizePositive"));
            return;
        }
        setSubmitting(true);
        setAddUnitError(null);
        try {
            const body: any = {
                unitNumber: unitForm.unitNumber,
                type: unitForm.type,
                // Changeset 209: sizeSqft is always square feet; areaUnit is what was typed.
                sizeSqft: unitForm.sizeSqft ? toSqft(Number(unitForm.sizeSqft), unitForm.areaUnit) : null,
                areaUnit: unitForm.areaUnit,
                expectedRent: moneyValueOrNull(unitForm.expectedRent, { allowZero: true, max: MONEY_MAX_12_2 }),
                status: "VACANT",
                property: { id: propertyId },
            };
            if (unitForm.buildingId) {
                body.building = { id: unitForm.buildingId };
            }
            const res = await fetch("/api/proxy/v1/units", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(body),
            });
            await throwIfNotOk(res);
            setShowForm(false);
            setUnitForm({ unitNumber: "", type: "STUDIO", sizeSqft: "", areaUnit: "SQFT", expectedRent: "", buildingId: "" });
            onUpdate();
        } catch (err) {
            // Break-it R3 ops3 F1: "Unit 101 already exists in Tower A", in the user's language.
            const refusal = err instanceof ApiError ? refusalOf(err.body) : null;
            setAddUnitError(refusal?.code === "unit.numberTaken"
                ? t("unitNumberTaken", { unitNumber: String(refusal.args.unitNumber ?? unitForm.unitNumber), place: String((locale === "ar" && refusal.args.placeAr) || refusal.args.place || "") })
                : err instanceof ApiError ? err.message : t("unitSaveFailed"));
        } finally {
            setSubmitting(false);
        }
    };

    const [sampleError, setSampleError] = useState<string | null>(null);
    // The sample CSV for the upload (lost in a UI change; client demo 2026-12-01).
    const downloadSample = async () => {
        setSampleError(null);
        try {
            const res = await fetch("/api/proxy/v1/units/import/template");
            if (!res.ok) {
                setSampleError(t("templateDownloadFailed"));
                return;
            }
            const blob = await res.blob();
            const url = URL.createObjectURL(blob);
            const a = document.createElement("a");
            a.href = url;
            a.download = "units-import-sample.csv";
            a.click();
            URL.revokeObjectURL(url);
        } catch {
            setSampleError(t("templateDownloadFailed"));
        }
    };

    // B3 (2026-12-06): an .xlsx dropped here used to come back as one "unit number too
    // long" per row. Refused by name before the upload; the server refuses by content.
    const isCsvName = (f: File) => f.name.toLowerCase().endsWith(".csv");

    const handleBulkUpload = async (e: any) => {
        e.preventDefault();
        if (!file) return;
        if (!isCsvName(file)) {
            setBulkError(t("unitCsvNotCsv"));
            return;
        }
        setSubmitting(true);
        setBulkError(null);
        try {
            const formData = new FormData();
            formData.append("file", file);
            formData.append("propertyId", propertyId);
            if (uploadBuildingId) formData.append("buildingId", uploadBuildingId);

            // The dry run: what the file would create, reuse or refuse; nothing is saved yet.
            const res = await fetch("/api/proxy/v1/units/bulk/preview", {
                method: "POST",
                body: formData,
            });

            if (res.ok) {
                setUnitsPreview(await res.json());
                setUnitsPreviewError(null);
                setUnitsImported(null);
            } else {
                // Backend returns { message, errors: ["Row N: ..."] } for invalid CSVs,
                // and { message, code: "import.notCsv" } for a workbook or binary file.
                const data = await res.json().catch(() => null);
                const rows = Array.isArray(data?.errors) ? data.errors : [];
                setBulkError(
                    data?.code === "import.notCsv"
                        ? t("unitCsvNotCsv")
                        : rows.length > 0
                        ? rows.join("\n")
                        : data?.message ?? t("uploadFailedStatus", { status: res.status }),
                );
            }
        } catch {
            setBulkError(t("uploadFailedRetry"));
        } finally {
            setSubmitting(false);
        }
    };

    const approveUnitsPreview = async () => {
        if (!unitsPreview || unitsApproving) return;
        setUnitsApproving(true);
        setUnitsPreviewError(null);
        try {
            const r = await importPreviewApi.unitsCsv.approve(unitsPreview.previewId);
            setUnitsPreview(null);
            setShowBulkUpload(false);
            setFile(null);
            setUnitsImported(t("unitsCsvImported", { created: r.unitsCreated, reused: r.unitsReused }));
            onUpdate();
        } catch (err) {
            const code = refusalCode(err);
            const key = code ? code.replace(/\./g, "_") : null;
            let rows: string[] = [];
            if (err instanceof ApiError && err.body) {
                try {
                    const parsed = JSON.parse(err.body);
                    if (Array.isArray(parsed?.errors)) rows = parsed.errors;
                } catch { /* not JSON */ }
            }
            setUnitsPreviewError(key && tImportErr.has(key) ? tImportErr(key)
                : rows.length > 0 ? rows.join("\n")
                : err instanceof ApiError ? err.message : t("uploadFailedRetry"));
        } finally {
            setUnitsApproving(false);
        }
    };

    const cancelUnitsPreview = () => {
        if (unitsPreview) importPreviewApi.unitsCsv.cancel(unitsPreview.previewId).catch(() => undefined);
        setUnitsPreview(null);
        setUnitsPreviewError(null);
    };

    return (
        <div>
            <div className="flex justify-between items-center mb-6">
                <h2 className="text-lg font-bold">{t("tabUnits")}</h2>
                {canCreate && (
                    <div className="flex items-center gap-2">
                        <button
                            onClick={() => { setShowForm(true); setShowBulkUpload(false); setAddUnitError(null); }}
                            className="flex items-center gap-2 bg-primary text-primary-foreground px-4 py-2 rounded-full text-xs font-bold hover:opacity-90 transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Plus size={14} /> {t("addUnit")}
                        </button>
                        <button
                            onClick={() => { setShowBulkUpload(!showBulkUpload); setShowForm(false); setBulkError(null); }}
                            className="flex items-center gap-2 bg-background text-foreground px-4 py-2 rounded-full text-xs font-bold hover:bg-input transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Upload size={14} /> {t("bulkUploadCsv")}
                        </button>
                        <button
                            onClick={() => setShowBulkRent(true)}
                            data-testid="units-bulk-rent"
                            className="flex items-center gap-2 bg-background text-foreground px-4 py-2 rounded-full text-xs font-bold hover:bg-input transition-all duration-200 cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none"
                        >
                            <Banknote size={14} /> {t("bulkEditRent")}
                        </button>
                    </div>
                )}
            </div>

            {showBulkRent && (
                <BulkExpectedRentDialog
                    open
                    onClose={() => setShowBulkRent(false)}
                    onDone={onUpdate}
                    projects={[{ id: propertyId, label: "" }]}
                    fixedProjectId={propertyId}
                    buildings={(buildings as { id: string; nameEn: string; nameAr?: string }[]).map(b => ({ id: b.id, label: buildingLabel(b) }))}
                    units={units}
                />
            )}

            {showForm && (
                <form onSubmit={handleAddUnit} className="bg-surface p-6 rounded-xl border border-border mb-6 grid grid-cols-2 md:grid-cols-5 gap-4">
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("unitNumber")}</label>
                        <input required className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" placeholder={t("unitNumberPlaceholder")} value={unitForm.unitNumber} onChange={e => setUnitForm({ ...unitForm, unitNumber: e.target.value })} />
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("type")}</label>
                        <select className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={unitForm.type} onChange={e => setUnitForm({ ...unitForm, type: e.target.value })}>
                            {unitTypes.map(ut => <option key={ut} value={ut}>{t.has(`unitType${ut}`) ? t(`unitType${ut}`) : ut}</option>)}
                        </select>
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("sizeSqft")}</label>
                        <div className="flex gap-2">
                            <input type="number" min={0.01} step="any" className="w-full min-w-0 bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" placeholder={t("sizeSqftPlaceholder")} value={unitForm.sizeSqft} onChange={e => setUnitForm({ ...unitForm, sizeSqft: e.target.value })} />
                            <select data-testid="unit-area-unit" aria-label={t("areaUnit")} className="bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none" value={unitForm.areaUnit} onChange={e => setUnitForm({ ...unitForm, areaUnit: e.target.value as AreaUnit })}>
                                {AREA_UNITS.map(au => <option key={au} value={au}>{t(`areaUnit${au}`)}</option>)}
                            </select>
                        </div>
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("expectedRent")}</label>
                        <MoneyTextInput options={{ allowZero: true, max: MONEY_MAX_12_2 }} className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" placeholder={t("expectedRentPlaceholder")} value={unitForm.expectedRent} onChange={v => setUnitForm({ ...unitForm, expectedRent: v })} />
                    </div>
                    <div>
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("building")}</label>
                        <select className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={unitForm.buildingId} onChange={e => setUnitForm({ ...unitForm, buildingId: e.target.value })}>
                            <option value="">{t("noBuilding")}</option>
                            {buildings.map((b: any) => <option key={b.id} value={b.id}>{buildingLabel(b)}</option>)}
                        </select>
                    </div>
                    {addUnitError && (
                        <div className="col-span-2 md:col-span-5 bg-error/10 border border-error/30 rounded-lg px-4 py-3 text-xs text-error">
                            {addUnitError}
                        </div>
                    )}
                    <div className="col-span-2 md:col-span-5 flex justify-end gap-2 mt-2">
                        <button type="button" onClick={() => setShowForm(false)} className="px-4 py-2 text-xs font-bold text-muted cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded-lg transition-all duration-200">{t("cancel")}</button>
                        <button type="submit" disabled={submitting} className="px-4 py-2 bg-primary text-white rounded-lg text-xs font-bold cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed">{submitting ? t("saving") : t("saveUnit")}</button>
                    </div>
                </form>
            )}

            {showBulkUpload && (
                <form onSubmit={handleBulkUpload} className="bg-surface p-6 rounded-xl border border-border mb-6 flex flex-wrap items-end gap-4">
                    <div className="flex-1 min-w-[16rem]">
                        <div className="flex items-center justify-between gap-2 mb-1">
                            <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em]">{t("csvFile")}</label>
                            <button type="button" onClick={downloadSample} data-testid="units-download-sample"
                                    className="flex items-center gap-1.5 text-xs font-semibold text-primary hover:text-primary/80 transition-colors cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none rounded">
                                <Download size={12} /> {t("downloadSampleCsv")}
                            </button>
                        </div>
                        <input type="file" accept=".csv,text/csv" required data-testid="units-csv-file"
                               onChange={e => {
                                   const f = e.target.files?.[0] || null;
                                   setFile(f);
                                   setBulkError(f && !isCsvName(f) ? t("unitCsvNotCsv") : null);
                               }}
                               className="w-full text-xs" />
                        <p className="text-[10px] text-muted mt-1"><span dir="ltr">{t("csvColumns", { columns: UNIT_CSV_COLUMNS })}</span></p>
                        <p className="text-[10px] text-muted mt-1" data-testid="units-csv-help">{t("unitCsvHelp")}</p>
                        {sampleError && <p className="text-[10px] font-semibold text-error mt-1" role="alert">{sampleError}</p>}
                    </div>
                    <div className="flex-1">
                        <label className="block text-xs font-semibold text-muted uppercase tracking-[0.15em] mb-1">{t("assignToBuildingOptional")}</label>
                        <select className="w-full bg-input border border-border rounded-lg p-2 text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200" value={uploadBuildingId} onChange={e => setUploadBuildingId(e.target.value)}>
                            <option value="">{t("noBuildingDirect")}</option>
                            {buildings.map((b: any) => <option key={b.id} value={b.id}>{buildingLabel(b)}</option>)}
                        </select>
                    </div>
                    <button type="submit" disabled={submitting} className="px-6 py-2 bg-primary text-white rounded-lg text-xs font-bold mb-[2px] cursor-pointer focus:ring-2 focus:ring-primary/30 focus:outline-none transition-all duration-200 disabled:opacity-50 disabled:cursor-not-allowed">{submitting ? t("uploading") : t("previewUpload")}</button>
                </form>
            )}

            {showBulkUpload && bulkError && (
                <div role="alert" data-testid="units-bulk-error" className="bg-error/10 border border-error/30 rounded-lg px-4 py-3 mb-6 text-xs text-error whitespace-pre-line">
                    {bulkError}
                </div>
            )}

            {showBulkUpload && unitsPreview?.plan && (
                <div className="bg-surface p-6 rounded-xl border border-border mb-6" data-testid="units-preview">
                    <ImportPreviewPanel
                        plan={unitsPreview.plan}
                        fileName={unitsPreview.fileName}
                        approving={unitsApproving}
                        error={unitsPreviewError}
                        onApprove={approveUnitsPreview}
                        onCancel={cancelUnitsPreview}
                    />
                </div>
            )}

            {unitsImported && (
                <div role="status" data-testid="units-imported" className="bg-success/10 border border-success/30 rounded-lg px-4 py-3 mb-6 text-xs text-success">
                    {unitsImported}
                </div>
            )}

            <div className="bg-surface border border-border rounded-xl overflow-hidden">
                <table className="w-full text-start text-sm">
                    <thead className="bg-background text-muted text-xs font-semibold uppercase tracking-[0.15em]">
                        <tr>
                            <th className="px-6 py-4 text-start">{t("unitNumberShort")}</th>
                            <th className="px-6 py-4 text-start">{t("building")}</th>
                            <th className="px-6 py-4 text-start">{t("type")}</th>
                            <th className="px-6 py-4 text-start">{t("status")}</th>
                            <th className="px-6 py-4 text-start">{t("sizeSqft")}</th>
                            <th className="px-6 py-4 text-end">{t("rent")}</th>
                        </tr>
                    </thead>
                    <tbody className="divide-y divide-border">
                        {units.map((u: any) => (
                            <tr key={u.id} className="hover:bg-background/50 transition-all duration-200">
                                <td className="px-6 py-4 font-bold text-foreground">{u.unitNumber}</td>
                                <td className="px-6 py-4 text-muted font-medium">
                                    {buildingLabel(buildings.find((b: any) => b.id === u.building?.id)) || t("notAvailable")}
                                </td>
                                <td className="px-6 py-4">
                                    <span className="px-2 py-1 text-[10px] font-bold uppercase tracking-widest bg-background rounded-md">
                                        {u.type && t.has(`unitType${u.type}`) ? t(`unitType${u.type}`) : u.type}
                                    </span>
                                </td>
                                <td className="px-6 py-4">
                                    <span className={cn(
                                        "px-2 py-1 text-[10px] font-bold uppercase tracking-widest rounded-md",
                                        u.status === "VACANT" ? "bg-success/10 text-success" : "bg-info/10 text-info"
                                    )}>
                                        {UNIT_STATUS_KEY[u.status] ? t(UNIT_STATUS_KEY[u.status]) : u.status}
                                    </span>
                                </td>
                                <td className="px-6 py-4 text-muted"><bdi dir="ltr">{formatArea(u.sizeSqft, u.areaUnit, au => t(`areaUnit${au}`))}</bdi></td>
                                <td className="px-6 py-4 text-end font-bold">
                                    <ExpectedRentCell unitId={u.id} value={u.expectedRent} canEdit={canCreate} onSaved={() => onUpdate()} />
                                </td>
                            </tr>
                        ))}
                    </tbody>
                </table>
                {units.length === 0 && (
                    <div className="text-center py-12 text-muted font-medium text-xs">{t("noUnitsFound")}</div>
                )}
            </div>
        </div>
    );
}

// ------ LEASES TAB SUB-COMPONENT ------

function LeasesTab({ propertyId }: { propertyId: string }) {
    const t = useTranslations("MasterData");
    const locale = useLocale();
    const [leases, setLeases] = useState<any[]>([]);
    const [page, setPage] = useState(1);
    const [size, setSize] = useState(25);
    const [total, setTotal] = useState(0);
    const begin = useLatestRequest();

    // Scale follow-up: a page of the property's contracts from GET /leases/paged?propertyId=,
    // not every contract the building ever had. Oldest first, the house order for entity
    // lists (review P3-4): leases carry no createdAt, and the old /leases/property list had
    // no order at all, so the start date stands in (the server breaks ties by id).
    useEffect(() => {
        const { signal, isCurrent } = begin();
        const sp = new URLSearchParams({ propertyId, page: String(page - 1), size: String(size), sort: "startDate,asc" });
        fetch(`/api/proxy/v1/leases/paged?${sp.toString()}`, { signal })
            .then(res => (res.ok ? res.json() : null))
            .then(body => {
                if (!body || !isCurrent()) return;
                setLeases(body.content ?? []);
                setTotal(body.totalElements ?? 0);
            })
            .catch(err => {
                if (isAbortError(err) || !isCurrent()) return;
                console.error(err);
            });
    }, [propertyId, page, size, begin]);

    const getStatusColor = (status: string) => {
        switch (status) {
            case 'ACTIVE': return 'bg-success/10 text-success';
            case 'DRAFT': return 'bg-background text-muted';
            case 'PENDING_SIGNATURE': return 'bg-warning/10 text-warning';
            case 'TERMINATED': return 'bg-error/10 text-error';
            case 'EXPIRED': return 'bg-warning/10 text-warning';
            default: return 'bg-info/10 text-info';
        }
    };

    return (
        <div>
            <h2 className="text-lg font-bold mb-6">{t("leases")}</h2>
            <div className="bg-surface border border-border rounded-xl overflow-x-auto">
                <table className="w-full text-start text-sm">
                    <thead className="bg-background text-muted text-xs font-semibold uppercase tracking-[0.15em]">
                        <tr>
                            <th className="px-6 py-4 text-start">{t("unit")}</th>
                            <th className="px-6 py-4 text-start">{t("renter")}</th>
                            <th className="px-6 py-4 text-start">{t("status")}</th>
                            <th className="px-6 py-4 text-start">{t("contractPeriod")}</th>
                            <th className="px-6 py-4 text-end">{t("rentAed")}</th>
                        </tr>
                    </thead>
                    <tbody className="divide-y divide-border">
                        {leases.map((l: any) => (
                            <tr key={l.id} className="hover:bg-background/50 transition-all duration-200">
                                <td className="px-6 py-4 font-bold text-foreground flex items-center gap-2">
                                    <FileText size={14} className="text-muted" />
                                    {t("unit")} {l.unitIdentifier}
                                </td>
                                <td className="px-6 py-4 text-muted font-medium">{l.renterName}</td>
                                <td className="px-6 py-4">
                                    <span className={cn("px-2 py-1 text-[10px] font-bold uppercase tracking-widest rounded-md", getStatusColor(l.status))}>
                                        {l.status.replace('_', ' ')}
                                    </span>
                                </td>
                                <td className="px-6 py-4 text-muted text-xs flex items-center gap-1">
                                    <Calendar size={12} className="text-muted" />
                                    {fmtIsoDate(l.startDate, locale)} - {fmtIsoDate(l.endDate, locale)}
                                </td>
                                <td className="px-6 py-4 text-end font-bold flex items-center justify-end gap-1">
                                    <Banknote size={12} className="text-muted" />
                                    {formatCurrencyCompact(l.rentAmount)}
                                </td>
                            </tr>
                        ))}
                    </tbody>
                </table>
                {leases.length === 0 && (
                    <div className="text-center py-12 text-muted font-medium text-xs">{t("noContractsForProperty")}</div>
                )}
            </div>
            <Pagination
                currentPage={page}
                totalItems={total}
                itemsPerPage={size}
                onPageChange={setPage}
                onItemsPerPageChange={n => { setSize(n); setPage(1); }}
            />
        </div>
    );
}
