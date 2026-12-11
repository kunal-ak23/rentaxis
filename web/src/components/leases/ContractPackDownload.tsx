"use client";

import { useState } from "react";
import { useTranslations } from "next-intl";
import { Files, Loader2 } from "lucide-react";

/**
 * "Download all" (client, 5 Dec 2026): the contract as one pack — the tenancy
 * form, the addendum and the lease agreement, then the approval form (new lease or
 * renewal) and the lease checklist, filled from the system
 * (`GET /leases/{id}/contract-pack`). The approval form and checklist are internal
 * paper, so only staff are offered it: admins on the contract header, and leasing
 * and accounts on the accounts-review card (client answer #2; a property manager
 * only for their buildings). The renter's contract downloads are unchanged.
 */
/** The file name the server gives the pack (`contract-pack-<number>.pdf`), if any. */
export function packFileName(disposition: string | null): string | null {
    const m = disposition?.match(/filename="?([^";]+)"?/i);
    const name = m?.[1]?.trim();
    // Only a plain file name: never a path.
    return name && /^[\w.-]+$/.test(name) ? name : null;
}

export function ContractPackDownload({ leaseId }: { leaseId: string }) {
    const t = useTranslations("ContractDocuments");
    const [busy, setBusy] = useState(false);
    const [failed, setFailed] = useState(false);

    const download = async () => {
        setBusy(true);
        setFailed(false);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/contract-pack`);
            if (!res.ok) {
                setFailed(true);
                return;
            }
            const href = URL.createObjectURL(await res.blob());
            const a = document.createElement("a");
            a.href = href;
            a.download = packFileName(res.headers.get("Content-Disposition")) ?? `contract-pack-${leaseId.slice(0, 8)}.pdf`;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
            URL.revokeObjectURL(href);
        } catch {
            setFailed(true);
        } finally {
            setBusy(false);
        }
    };

    return (
        <div className="inline-flex flex-col gap-1">
            <button type="button" onClick={download} disabled={busy} data-testid="download-contract-pack"
                title={t("downloadPackHint")}
                className="inline-flex items-center gap-2 px-4 py-2 rounded-xl text-sm font-semibold border border-border text-foreground hover:bg-input transition-colors cursor-pointer disabled:opacity-50">
                {busy ? <Loader2 size={14} className="animate-spin" /> : <Files size={14} />}
                {t("downloadPack")}
            </button>
            {failed && <p role="alert" className="text-xs text-error">{t("downloadPackFailed")}</p>}
        </div>
    );
}
