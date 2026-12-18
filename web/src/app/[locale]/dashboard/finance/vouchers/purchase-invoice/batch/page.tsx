"use client";

import { useSession } from "next-auth/react";
import { useTranslations } from "next-intl";
import { ArrowLeft, Loader2, ShieldCheck } from "lucide-react";
import { Link } from "@/i18n/routing";
import PurchaseInvoiceBatchGrid from "@/components/finance/PurchaseInvoiceBatchGrid";
import { hasPermission, type UserRole } from "@/lib/rbac";

/**
 * Batch purchase invoices: many supplier invoices on one grid, posted together,
 * each its own purchase invoice. Same role gate as the single invoice page
 * (`VoucherController` and `PurchaseInvoiceBatchController` refuse the rest).
 */
export default function PurchaseInvoiceBatchPage() {
    const t = useTranslations("PurchaseBatch");
    const tv = useTranslations("Vouchers");
    const tLedger = useTranslations("Ledger");
    const { data: session } = useSession();
    const userRole = session?.user?.role as UserRole | undefined;

    if (!userRole) {
        return (
            <div className="flex items-center justify-center h-64" data-testid="batch-page-loading">
                <Loader2 size={24} className="animate-spin text-muted" />
            </div>
        );
    }

    if (!hasPermission(userRole, "canManageVouchers")) {
        return (
            <div className="max-w-4xl" data-testid="voucher-access-denied">
                <div className="bg-surface rounded-xl p-12 shadow-sm border border-border text-center">
                    <ShieldCheck size={48} className="mx-auto text-muted mb-4" />
                    <h2 className="text-lg font-bold text-foreground mb-2">{tLedger("accessDeniedTitle")}</h2>
                    <p className="text-sm text-muted">{tv("notAllowed")}</p>
                </div>
            </div>
        );
    }

    return (
        <div>
            <Link
                href="/dashboard/finance/vouchers"
                className="inline-flex items-center gap-1.5 text-xs font-semibold text-muted hover:text-foreground mb-4 cursor-pointer"
            >
                <ArrowLeft size={13} className="rtl:rotate-180" />
                {tv("vouchers")}
            </Link>
            <div className="mb-6">
                <h1 className="text-xl font-bold text-foreground tracking-tight mb-1">{t("title")}</h1>
                <p className="text-sm text-muted">{t("description")}</p>
            </div>
            <PurchaseInvoiceBatchGrid />
        </div>
    );
}
