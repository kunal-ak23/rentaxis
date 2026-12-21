"use client";

import { useEffect, useState } from "react";
import Link from "next/link";
import { useStableRole } from "@/lib/session/useStableRole";
import { useTranslations } from "next-intl";
import { FilePlus2, Loader2, Search } from "lucide-react";
import JournalVoucherDialog from "@/components/penalties/JournalVoucherDialog";
import { AccessDeniedState } from "@/components/ui/PageStates";
import { leaseApi, type LeaseDetail } from "@/lib/api/leasing";
import { ledgerApi } from "@/lib/api/ledger";
import { takesCharges } from "@/lib/leases/leaseActions";
import { isVatLease } from "@/lib/leases/leaseVat";
import { hasPermission } from "@/lib/rbac";

const field =
    "w-full bg-input border border-border rounded-lg ps-9 pe-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const th = "text-start px-4 py-3 text-[11px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const td = "px-4 py-3 text-xs text-foreground";

/**
 * Accounting › Accounts Receivable › Debit note: charge a tenant's contract a
 * one-off amount. Find the contract, then the contract's own "Raise debit
 * note" dialog posts it (`POST /penalties/lease/{id}/journal-voucher`: Dr the
 * contract's receivable, Cr the account picked), exactly as from the contract
 * page. Nothing is posted here that the contract page could not post.
 *
 * VAT follows the contract page's rule (`isVatLease`, the backend's `LeaseVat.isVatLease`), on the
 * contract read in full when it is picked.
 *
 * Only contracts that take charges are offered (the contract page's own rule);
 * the others in a search are counted, never silently dropped.
 */
type Found = { q: string; results: LeaseDetail[]; skipped: number; failed: boolean };

export default function DebitNotePage() {
    const t = useTranslations("DebitNote");
    // Review r1 (PR #558): the last role seen, so a failed session refetch never unmounts the form.
    const userRole = useStableRole();

    const [query, setQuery] = useState("");
    // The last search's answer, keyed by the text it answered: a stale answer is never shown.
    const [found, setFound] = useState<Found | null>(null);
    // The contract picked, read in full (its lines decide VAT); `opening` while that read runs.
    const [lease, setLease] = useState<LeaseDetail | null>(null);
    const [opening, setOpening] = useState<string | null>(null);
    const [openFailed, setOpenFailed] = useState(false);
    const [posted, setPosted] = useState<{ leaseId: string; label: string; number?: string } | null>(null);

    const q = query.trim();
    useEffect(() => {
        if (q.length < 2) return;
        let live = true;
        const timer = window.setTimeout(() => {
            leaseApi.paged({ search: q, size: 20 }).then(
                page => {
                    if (!live) return;
                    const usable = page.content.filter(l => takesCharges(l.status));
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

    const pick = (l: LeaseDetail) => {
        setPosted(null);
        setOpenFailed(false);
        setOpening(l.id);
        leaseApi.get(l.id).then(
            full => { setOpening(null); setLease(full); },
            () => { setOpening(null); setOpenFailed(true); },
        );
    };

    const label = (l: LeaseDetail) => [l.displayContractNumber, l.unitIdentifier, l.renterName].filter(Boolean).join(" · ");

    return (
        <div className="max-w-5xl">
            <div className="mb-6">
                <h1 className="text-xl font-bold text-foreground tracking-tight mb-1 flex items-center gap-2">
                    <FilePlus2 size={20} className="text-primary shrink-0" aria-hidden />
                    {t("title")}
                </h1>
                <p className="text-xs text-muted font-medium">{t("desc")}</p>
            </div>

            {posted && (
                <p role="status" data-testid="debit-note-posted" className="mb-4 rounded-xl border border-success/30 bg-success/10 px-4 py-2 text-xs font-medium text-success">
                    {posted.number ? t("postedNumber", { number: posted.number, contract: posted.label }) : t("posted", { contract: posted.label })}{" "}
                    <Link href={`/dashboard/leases/${posted.leaseId}`} className="underline">{t("openContract")}</Link>
                </p>
            )}

            <div className="relative mb-4 max-w-md">
                <Search size={14} className="absolute start-3 top-1/2 -translate-y-1/2 text-muted" aria-hidden />
                <input
                    data-testid="debit-note-search"
                    aria-label={t("searchLabel")}
                    className={field}
                    placeholder={t("searchPlaceholder")}
                    value={query}
                    onChange={e => setQuery(e.target.value)}
                />
            </div>

            {searching && <p className="text-[11px] text-muted mb-2">…</p>}
            {failed && <p role="alert" className="text-[11px] text-error mb-2">{t("searchFailed")}</p>}
            {openFailed && <p role="alert" className="text-[11px] text-error mb-2" data-testid="debit-note-open-failed">{t("openFailed")}</p>}
            {!searching && skipped > 0 && (
                <p className="text-[11px] text-muted mb-2" data-testid="debit-note-skipped">{t("skipped", { count: skipped })}</p>
            )}

            {q.length < 2 ? (
                <p className="text-xs text-muted" data-testid="debit-note-hint">{t("hint")}</p>
            ) : results.length === 0 && !searching ? (
                <p className="text-xs text-muted" data-testid="debit-note-none">{t("none")}</p>
            ) : (
                <div className="bg-surface border border-border rounded-xl overflow-x-auto">
                    <table className="w-full" data-testid="debit-note-results">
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
                                            data-testid={`debit-note-pick-${l.id}`}
                                            disabled={opening !== null}
                                            onClick={() => pick(l)}
                                            className="px-3 py-1.5 rounded-lg bg-primary text-primary-foreground text-[11px] font-bold cursor-pointer disabled:opacity-60 focus:ring-2 focus:ring-primary/20 focus:outline-none"
                                        >
                                            {opening === l.id ? <Loader2 size={12} className="animate-spin" aria-hidden /> : t("raise")}
                                        </button>
                                    </td>
                                </tr>
                            ))}
                        </tbody>
                    </table>
                </div>
            )}

            {lease && (
                <JournalVoucherDialog
                    open
                    leaseId={lease.id}
                    propertyId={lease.propertyId}
                    vatLease={isVatLease(lease)}
                    onClose={() => setLease(null)}
                    onPosted={charge => {
                        const done = { leaseId: lease.id, label: label(lease) };
                        setPosted(done);
                        setLease(null);
                        // The debit note is posted either way; its number only names it.
                        if (charge.journalId) {
                            ledgerApi.journals.get(charge.journalId).then(
                                j => setPosted(p => (p === done ? { ...done, number: j.entryNumber } : p)),
                                () => { /* the message stands without the number */ },
                            );
                        }
                    }}
                />
            )}
        </div>
    );
}
