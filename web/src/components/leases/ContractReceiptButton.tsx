"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { FileText, Loader2 } from "lucide-react";
import { chequeApi } from "@/lib/api/leasing";
import { saveResponse } from "@/lib/download";

/**
 * Plan A6: one receipt, as a table, for every instrument the tenant handed over when
 * this contract was posted (its cheques, and any cash or transfer received with them).
 * On a renewal's page it is the renewal's set. The per-row combined receipt stays on
 * the grid for reprinting cleared receipts.
 */
export default function ContractReceiptButton({ leaseId }: { leaseId: string }) {
    const t = useTranslations("Cheques");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    const download = async () => {
        setError(null);
        setBusy(true);
        try {
            const res = await chequeApi.contractReceipt(leaseId);
            if (!res.ok) {
                const body = await res.json().catch(() => null) as { message?: string } | null;
                setError(body?.message || t("contractReceiptFailed"));
                return;
            }
            await saveResponse(res, "contract-receipt.pdf");
        } catch {
            setError(t("contractReceiptFailed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <div className="flex flex-wrap items-center gap-3 text-[11px]" data-testid="contract-receipt-bar">
            <button
                type="button"
                data-testid="contract-receipt-download"
                disabled={busy}
                onClick={() => { void download(); }}
                className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer disabled:opacity-50"
            >
                {busy ? <Loader2 size={12} className="animate-spin" /> : <FileText size={12} />}
                {t("contractReceipt")}
            </button>
            <span className="text-muted">{t("contractReceiptHint")}</span>
            {error && <span className="text-error" role="alert" data-testid="contract-receipt-error">{error}</span>}
        </div>
    );
}
