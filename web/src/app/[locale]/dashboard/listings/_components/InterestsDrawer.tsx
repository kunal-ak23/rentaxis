"use client";

import { useState, useEffect, useCallback } from "react";
import { useTranslations, useLocale } from "next-intl";
import { fmtIsoDate } from "@/components/leases/leaseMath";
import { useSession } from "next-auth/react";

import { X, Download, Loader2, ChevronLeft, ChevronRight, Users } from "lucide-react";
import { cn } from "@/lib/utils";
import { downloadCsv } from "@/lib/csv";
import { interestsCsv } from "./interestsCsv";
import { createLeaseFromInterest, fetchInterests } from "@/lib/api/listings";
import { ApiError } from "@/lib/api/facilities";
import { codedOf, serverText } from "@/components/finance/bankrec/serverText";
import { contactProblem, sentPhone } from "@/components/renters/contactRules";
import { Link, useRouter } from "@/i18n/routing";
import type { InterestDTO, InterestStatus } from "@/types/listing";

interface InterestsDrawerProps {
  listingId: string;
  listingTitle: string;
  onClose: () => void;
}

function getInterestStatusClass(status: InterestStatus) {
  switch (status) {
    case 'ACTIVE':    return 'bg-success/10 text-success border border-success/20';
    case 'NOTIFIED':  return 'bg-blue-50 text-blue-600 border border-blue-200';
    case 'WITHDRAWN': return 'bg-input text-muted border border-border';
    case 'CONVERTED': return 'bg-success/10 text-success border border-success/30';
    default:          return 'bg-input text-muted border border-border';
  }
}

function getInitials(name: string | null): string {
  if (!name) return '?';
  const parts = name.trim().split(/\s+/);
  if (parts.length >= 2) return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
  return name.slice(0, 2).toUpperCase();
}

export function InterestsDrawer({ listingId, listingTitle, onClose }: InterestsDrawerProps) {
  const t = useTranslations('Listings');
  const locale = useLocale();
  const tCommon = useTranslations('Common');
  const { data: session } = useSession();
  const token = (session?.user as { accessToken?: string })?.accessToken;
  const router = useRouter();
  const tMaster = useTranslations('MasterData');
  const [creating, setCreating] = useState<string | null>(null);
  const [createError, setCreateError] = useState<string | null>(null);
  // Client request 2026-10-29: every tenant has a mobile. When the server says this
  // enquirer has none, the enquiry asks for it here and the next Create sends it.
  const [mobileFor, setMobileFor] = useState<string | null>(null);
  const [mobile, setMobile] = useState("");
  const createLease = async (interestId: string) => {
    const asked = mobileFor === interestId;
    if (asked) {
      // Only the mobile is asked for here: the enquirer's account always has an email.
      const problem = contactProblem("-", mobile);
      if (problem) {
        setCreateError(tMaster(problem));
        return;
      }
    }
    setCreating(interestId);
    setCreateError(null);
    try {
      const lease = asked
        ? await createLeaseFromInterest(listingId, interestId, token, sentPhone(mobile))
        : await createLeaseFromInterest(listingId, interestId, token);
      router.push(`/dashboard/leases/${lease.id}`);
    } catch (e) {
      const code = codedOf(e).code;
      if (code === 'listing.tenantMobileRequired' || code === 'listing.tenantMobileInvalid') {
        if (!asked) setMobile("");
        setMobileFor(interestId);
      }
      setCreateError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t('createLeaseFailed'));
    } finally {
      setCreating(null);
    }
  };
  const [interests, setInterests] = useState<InterestDTO[]>([]);
  const [totalElements, setTotalElements] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [currentPage, setCurrentPage] = useState(0);
  const [loading, setLoading] = useState(true);
  const [exporting, setExporting] = useState(false);

  const load = useCallback(async (page: number) => {
    setLoading(true);
    try {
      const data = await fetchInterests(listingId, token, page);
      setInterests(data.content);
      setTotalElements(data.totalElements);
      setTotalPages(data.totalPages);
      setCurrentPage(data.number);
    } catch {
      // silent
    } finally {
      setLoading(false);
    }
  }, [listingId, token]);

  useEffect(() => { load(0); }, [load]);

  // Close on Escape
  useEffect(() => {
    const handler = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose(); };
    document.addEventListener('keydown', handler);
    return () => document.removeEventListener('keydown', handler);
  }, [onClose]);

  async function exportCsv() {
    setExporting(true);
    try {
      const all = await fetchInterests(listingId, token, 0, 1000);
      downloadCsv(`interests-${listingId}.csv`, interestsCsv(all.content, t));
    } catch {
      // silent — user can retry
    } finally {
      setExporting(false);
    }
  }

  function getStatusLabel(status: InterestStatus) {
    switch (status) {
      case 'ACTIVE':    return t('interestStatusActive');
      case 'NOTIFIED':  return t('interestStatusNotified');
      case 'WITHDRAWN': return t('interestStatusWithdrawn');
      case 'CONVERTED': return t('interestStatusConverted');
      default:          return status;
    }
  }

  return (
    <>
      {/* Overlay */}
      <div
        className="fixed inset-0 bg-black/20 backdrop-blur-sm z-[100]"
        onClick={onClose}
        aria-hidden="true"
      />

      {/* Drawer */}
      <div
        className="fixed inset-y-0 right-0 w-full max-w-md bg-surface shadow-2xl z-[101] flex flex-col border-l border-border"
        role="dialog"
        aria-modal="true"
        aria-label={t('interestsDrawerTitle')}
      >
        {/* Header */}
        <div className="flex items-center justify-between px-6 py-4 border-b border-border shrink-0">
          <div className="flex items-center gap-3">
            <div className="w-8 h-8 rounded-lg bg-primary/10 flex items-center justify-center">
              <Users size={16} className="text-primary" />
            </div>
            <div>
              <h2 className="text-sm font-bold text-foreground">{t('interestsDrawerTitle')}</h2>
              <p className="text-[11px] text-muted truncate max-w-[220px]">{listingTitle}</p>
            </div>
          </div>
          <div className="flex items-center gap-2">
            {totalElements > 0 && (
              <button
                onClick={exportCsv}
                disabled={exporting}
                className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-xs font-semibold bg-input text-foreground hover:bg-input/80 transition-colors cursor-pointer focus:outline-none focus:ring-2 focus:ring-primary/30 disabled:opacity-60"
              >
                {exporting ? <Loader2 size={13} className="animate-spin" /> : <Download size={13} />}
                {exporting ? t('loadingText') : t('exportCsv')}
              </button>
            )}
            <button
              onClick={onClose}
              className="p-2 text-muted hover:text-foreground rounded-lg transition-colors cursor-pointer focus:outline-none focus:ring-2 focus:ring-primary/30"
              aria-label="Close"
            >
              <X size={18} />
            </button>
          </div>
        </div>

        {/* Content */}
        <div className="flex-1 overflow-y-auto">
          {loading ? (
            <div className="flex flex-col items-center justify-center h-48 gap-3">
              <Loader2 size={24} className="animate-spin text-muted" />
              <p className="text-xs text-muted">{t('loadingText')}</p>
            </div>
          ) : interests.length === 0 ? (
            <div className="flex flex-col items-center justify-center h-64 gap-3">
              <div className="w-14 h-14 rounded-2xl bg-input flex items-center justify-center">
                <Users size={24} className="text-muted/50" />
              </div>
              <p className="text-sm text-muted font-medium">{t('noInterestsYet')}</p>
            </div>
          ) : (
            <div className="divide-y divide-border">
              {createError && <p role="alert" className="px-6 py-2 text-xs text-error">{createError}</p>}
              {interests.map(interest => (
                <div key={interest.id} className="px-6 py-4 hover:bg-input/30 transition-colors">
                  <div className="flex items-start gap-3">
                    {/* Avatar */}
                    <div className="w-9 h-9 rounded-full bg-primary/10 text-primary flex items-center justify-center text-xs font-bold shrink-0 select-none">
                      {getInitials(interest.renterName)}
                    </div>
                    {/* Info */}
                    <div className="flex-1 min-w-0">
                      <div className="flex items-center justify-between gap-2 mb-1">
                        <span className="text-sm font-semibold text-foreground truncate">
                          {interest.renterName ?? '—'}
                        </span>
                        <span className={cn("inline-flex items-center px-2 py-0.5 rounded-full text-[10px] font-semibold shrink-0", getInterestStatusClass(interest.status))}>
                          {getStatusLabel(interest.status)}
                        </span>
                      </div>
                      {interest.renterEmail && (
                        <a
                          href={`mailto:${interest.renterEmail}`}
                          className="text-xs text-primary hover:underline block truncate"
                        >
                          {interest.renterEmail}
                        </a>
                      )}
                      {interest.renterPhone && (
                        <a
                          href={`tel:${interest.renterPhone}`}
                          className="text-xs text-foreground hover:text-primary transition-colors block"
                        >
                          {interest.renterPhone}
                        </a>
                      )}
                      {interest.note && (
                        <p className="text-xs text-muted mt-1 italic line-clamp-2">&ldquo;{interest.note}&rdquo;</p>
                      )}
                      <p className="text-[10px] text-muted mt-1.5">
                        {fmtIsoDate(interest.createdAt, locale)}
                      </p>
                      {/* F14-51: turn the enquiry into a draft lease. */}
                      {interest.status === 'CONVERTED' && interest.leaseId && (
                        <Link href={`/dashboard/leases/${interest.leaseId}`} data-testid={`interest-lease-${interest.id}`}
                              className="mt-2 inline-block text-xs font-semibold text-primary hover:underline">
                          {t('leaseCreated')}
                        </Link>
                      )}
                      {mobileFor === interest.id && interest.status !== 'CONVERTED' && (
                        <label className="mt-2 block">
                          <span className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1">{tMaster('phone')}</span>
                          <input
                            type="tel"
                            inputMode="tel"
                            dir="ltr"
                            aria-required="true"
                            data-testid={`interest-mobile-${interest.id}`}
                            placeholder="+971 50 123 4567"
                            value={mobile}
                            onChange={e => setMobile(e.target.value)}
                            className="w-full bg-input border border-border rounded-lg px-3 py-1.5 text-xs focus:ring-2 focus:ring-primary/20 focus:outline-none"
                          />
                        </label>
                      )}
                      {interest.status !== 'WITHDRAWN' && interest.status !== 'CONVERTED' && (
                        <button
                          type="button"
                          data-testid={`interest-create-lease-${interest.id}`}
                          disabled={creating === interest.id}
                          onClick={() => createLease(interest.id)}
                          className="mt-2 px-3 py-1.5 rounded-lg text-xs font-semibold border border-border hover:bg-input disabled:opacity-50"
                        >
                          {t('createLease')}
                        </button>
                      )}
                    </div>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>

        {/* Footer pagination */}
        {totalPages > 1 && (
          <div className="shrink-0 px-6 py-3 border-t border-border flex items-center justify-between bg-input/30">
            <span className="text-xs text-muted">
              {totalElements} {t('interests')}
            </span>
            <div className="flex items-center gap-1">
              <button
                onClick={() => load(currentPage - 1)}
                disabled={currentPage === 0 || loading}
                className="p-1.5 rounded-md text-muted hover:bg-input hover:text-foreground disabled:opacity-30 disabled:cursor-not-allowed transition-colors cursor-pointer"
                aria-label="Previous page"
              >
                <ChevronLeft size={14} />
              </button>
              <span className="text-xs text-muted px-2">
                {currentPage + 1} / {totalPages}
              </span>
              <button
                onClick={() => load(currentPage + 1)}
                disabled={currentPage >= totalPages - 1 || loading}
                className="p-1.5 rounded-md text-muted hover:bg-input hover:text-foreground disabled:opacity-30 disabled:cursor-not-allowed transition-colors cursor-pointer"
                aria-label="Next page"
              >
                <ChevronRight size={14} />
              </button>
            </div>
          </div>
        )}
      </div>
    </>
  );
}
