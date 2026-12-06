"use client";

import { useEffect, useState } from "react";
import Link from "next/link";
import { useSession } from "next-auth/react";
import { useTranslations } from "next-intl";
import { FileMinus2, Loader2, Search } from "lucide-react";
import CreditNoteDialog from "@/components/finance/CreditNoteDialog";
import { AccessDeniedState } from "@/components/ui/PageStates";
import { leaseApi, type LeaseDetail, type TenantCreditNote } from "@/lib/api/leasing";
import { takesCharges } from "@/lib/leases/leaseActions";
import { hasPermission, type UserRole } from "@/lib/rbac";

const field =
    "w-full bg-input border border-border rounded-lg ps-9 pe-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const th = "text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const td = "px-4 py-3 text-xs text-foreground";

/** LeaseVat.isVatLease: VAT on the rent, by the flag or on a rent line. */
const isVatLease = (l: LeaseDetail) =>
    !!l.rentVatApplicable || (l.lines ?? []).some(x => x.vatApplicable && x.behaviour === "RENT");

/**
 * Accounting › Receivables › Tenant credit note: find the contract, then the
 * contract's own "Credit note" dialog posts it (`POST /finance/credit-notes/lease/{id}`:
 * Dr the income account picked [+ Output VAT], Cr the contract's receivable), exactly
 * as from the contract page. Only posted contracts that can still be credited are
 * offered; the others in a search are counted, never silently dropped.
 */
type Found = { q: string; results: LeaseDetail[]; skipped: number; failed: boolean };

export default function TenantCreditNotePage() {
    const t = useTranslations("CreditNote");
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;

    const [query, setQuery] = useState("");
    // The last search's answer, keyed by the text it answered: a stale answer is never shown.
    const [found, setFound] = useState<Found | null>(null);
    const [lease, setLease] = useState<LeaseDetail | null>(null);
    const [posted, setPosted] = useState<{ leaseId: string; label: string; cn: TenantCreditNote } | null>(null);

    const q = query.trim();
    useEffect(() => {
        if (q.length < 2) return;
        let live = true;
        const timer = window.setTimeout(() => {
            leaseApi.paged({ search: q, size: 20 }).then(
                page => {
                    if (!live) return;
                    const usable = page.content.filter(l => !!l.postedAt && takesCharges(l.status));
                    setFound({ q, results: usable, skipped: page.content.length - usable.length, failed: false });
                },
                () => { if (live) setFound({ q, results: [], skipped: 0, failed: true }); },
            );
        }, 250);
        return () => {
            live = false;
            window.clearTimeout(timer);
        };
    }, [q]);

    const current = q.length >= 2 && found?.q === q ? found : null;
    const searching = q.length >= 2 && !current;
    const results = current?.results ?? [];
    const skipped = current?.skipped ?? 0;
    const failed = current?.failed ?? false;

    if (!userRole) {
        return (
            <div className="flex items-center justify-center h-64">
                <Loader2 size={24} className="animate-spin text-muted" />
            </div>
        );
    }
    if (!hasPermission(userRole, "canManageVouchers")) return <AccessDeniedState message={t("notAllowed")} />;

    const label = (l: LeaseDetail) => [l.displayContractNumber, l.unitIdentifier, l.renterName].filter(Boolean).join(" · ");

    return (
        <div className="max-w-5xl">
            <div className="mb-6">
                <h1 className="text-xl font-bold text-foreground tracking-tight mb-1 flex items-center gap-2">
                    <FileMinus2 size={20} className="text-primary shrink-0" aria-hidden />
                    {t("pageTitle")}
                </h1>
                <p className="text-xs text-muted font-medium">{t("pageDesc")}</p>
            </div>

            {posted && (
                <p role="status" data-testid="credit-note-posted" className="mb-4 rounded-xl border border-success/30 bg-success/10 px-4 py-2 text-xs font-medium text-success">
                    {t("posted", { number: posted.cn.entryNumber, contract: posted.label })}{" "}
                    <Link href={`/dashboard/finance/journals/${posted.cn.journalId}`} className="underline">{t("openJournal")}</Link>
                    {" · "}
                    <Link href={`/dashboard/leases/${posted.leaseId}`} className="underline">{t("openContract")}</Link>
                </p>
            )}

            <div className="relative mb-4 max-w-md">
                <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted" aria-hidden />
                <input
                    data-testid="credit-note-search"
                    aria-label={t("searchLabel")}
                    className={field}
                    placeholder={t("searchPlaceholder")}
                    value={query}
                    onChange={e => setQuery(e.target.value)}
                />
            </div>

            {searching && <p className="text-[11px] text-muted mb-2">…</p>}
            {failed && <p role="alert" className="text-[11px] text-error mb-2">{t("searchFailed")}</p>}
            {!searching && skipped > 0 && (
                <p className="text-[11px] text-muted mb-2" data-testid="credit-note-skipped">{t("skipped", { count: skipped })}</p>
            )}

            {q.length < 2 ? (
                <p className="text-xs text-muted" data-testid="credit-note-hint">{t("searchHint")}</p>
            ) : searching || failed ? null : results.length === 0 ? (
                <p className="text-xs text-muted" data-testid="credit-note-none">{t("none")}</p>
            ) : (
                <div className="bg-surface border border-border rounded-xl overflow-x-auto">
                    <table className="w-full" data-testid="credit-note-results">
                        <thead>
                            <tr className="border-b border-border">
                                <th className={th}>{t("colContract")}</th>
                                <th className={th}>{t("colUnit")}</th>
                                <th className={th}>{t("colTenant")}</th>
                                <th className={th}>{t("colProperty")}</th>
                                <th className={th}><span className="sr-only">{t("colAction")}</span></th>
                            </tr>
                        </thead>
                        <tbody className="divide-y divide-border">
                            {results.map(l => (
                                <tr key={l.id}>
                                    <td className={td}><bdi dir="ltr">{l.displayContractNumber ?? "—"}</bdi></td>
                                    <td className={td}><bdi dir="ltr">{l.unitIdentifier ?? "—"}</bdi></td>
                                    <td className={td}><bdi>{l.renterName ?? "—"}</bdi></td>
                                    <td className={td}><bdi>{l.propertyName ?? "—"}</bdi></td>
                                    <td className={`${td} text-end`}>
                                        <button
                                            type="button"
                                            data-testid={`credit-note-pick-${l.id}`}
                                            onClick={() => { setPosted(null); setLease(l); }}
                                            className="px-3 py-1.5 rounded-lg bg-primary text-primary-foreground text-[11px] font-bold cursor-pointer focus:ring-2 focus:ring-primary/20 focus:outline-none"
                                        >
                                            {t("raise")}
                                        </button>
                                    </td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}

            {lease && (
                <CreditNoteDialog
                    open
                    leaseId={lease.id}
                    propertyId={lease.propertyId}
                    vatLease={isVatLease(lease)}
                    onClose={() => setLease(null)}
                    onPosted={cn => {
                        setPosted({ leaseId: lease.id, label: label(lease), cn });
                        setLease(null);
                    }}
                />
            )}
        </div>
    );
}
