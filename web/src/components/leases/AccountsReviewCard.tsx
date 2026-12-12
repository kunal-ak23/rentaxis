"use client";

import { useLocale, useTranslations } from "next-intl";
import { CheckCircle2, Clock, Undo2, Info } from "lucide-react";
import type { AccountsReview } from "@/lib/api/accountsReview";
import { ContractPackDownload } from "@/components/leases/ContractPackDownload";

export function fmtDateTime(iso: string | null | undefined, locale: string): string {
    if (!iso) return "—";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString(locale === "ar" ? "ar-AE" : "en-GB", { dateStyle: "medium", timeStyle: "short" });
}

/**
 * Where the contract is in accounts' approval (client answer #2): waiting for accounts (who
 * submitted it, when), returned to leasing (by whom, why), or approved (who submitted, who
 * approved). The contract pack, with its cheque list, is printable here for leasing (to hand
 * in) and accounts (to check against). The moves themselves are the header's actions.
 */
export default function AccountsReviewCard({ review, drafting, canPrintPack }: {
    review: AccountsReview;
    drafting: boolean;
    canPrintPack: boolean;
}) {
    const t = useTranslations("AccountsReview");
    const locale = useLocale();
    const who = (name: string | null) => name ?? t("someone");

    let body: React.ReactNode = null;
    let tone = "border-border bg-input/30";
    if (review.waitingForAccounts) {
        tone = "border-warning/40 bg-warning/10";
        body = (
            <p className="flex items-center gap-2 text-xs" data-testid="accounts-review-waiting">
                <Clock size={14} className="shrink-0 text-warning" aria-hidden />
                <span>
                    <span className="font-semibold">{t("waiting")}</span>
                    {" · "}
                    {t("submittedBy", { name: who(review.submittedByName), date: fmtDateTime(review.submittedAt, locale) })}
                    {" · "}
                    <span className="text-muted">{t("frozen")}</span>
                </span>
            </p>
        );
    } else if (drafting && review.returnedAt) {
        tone = "border-error/30 bg-error/5";
        body = (
            <div className="space-y-1 text-xs" data-testid="accounts-review-returned">
                <p className="flex items-center gap-2">
                    <Undo2 size={14} className="shrink-0 text-error" aria-hidden />
                    <span className="font-semibold">
                        {review.returnedByTenant
                            ? t("returnedByTenant", { date: fmtDateTime(review.returnedAt, locale) })
                            : t("returnedBy", { name: who(review.returnedByName), date: fmtDateTime(review.returnedAt, locale) })}
                    </span>
                </p>
                {review.submittedByName && (
                    <p className="ps-6 text-muted" data-testid="accounts-review-returned-submitter">
                        {t("submittedByOnly", { name: review.submittedByName })}
                    </p>
                )}
                {review.returnReason && (
                    <p className="ps-6 whitespace-pre-wrap" data-testid="accounts-review-return-reason">{review.returnReason}</p>
                )}
                <p className="ps-6 text-muted">{t("returnedNext")}</p>
            </div>
        );
    } else if (review.approvedAt) {
        tone = "border-success/30 bg-success/5";
        body = (
            <p className="flex items-center gap-2 text-xs" data-testid="accounts-review-approved">
                <CheckCircle2 size={14} className="shrink-0 text-success" aria-hidden />
                <span>
                    {review.submittedAt && (
                        <>{t("submittedBy", { name: who(review.submittedByName), date: fmtDateTime(review.submittedAt, locale) })}{" · "}</>
                    )}
                    <span className="font-semibold">
                        {t("approvedBy", { name: who(review.approvedByName), date: fmtDateTime(review.approvedAt, locale) })}
                    </span>
                </span>
            </p>
        );
    } else if (drafting && review.approvalRequired) {
        body = (
            <p className="flex items-center gap-2 text-xs text-muted" data-testid="accounts-review-howto">
                <Info size={14} className="shrink-0" aria-hidden />
                {t("howTo")}
            </p>
        );
    }
    if (!body) return null;

    return (
        <div className={`rounded-xl border px-4 py-3 flex flex-wrap items-center gap-3 justify-between ${tone}`} data-testid="accounts-review-card">
            <div className="min-w-0 flex-1">{body}</div>
            {drafting && canPrintPack && <ContractPackDownload leaseId={review.leaseId} />}
        </div>
    );
}
