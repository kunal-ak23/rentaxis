"use client";

import { useCallback, useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { Download, FileCheck2, FileText, Loader2, Save, Stamp } from "lucide-react";

type ContractDocument = { id: string; type: string; label?: string; createdAt?: string | null;
    /** A parking contract's number and bay, e.g. "12-P1 · B-07" (changeset 219). */
    reference?: string | null };

/**
 * The contract's document history (Kunal, 2026-09-28, "Executed copy at
 * posting"): the signed contract the renter agreed to, and — once the lease is
 * posted and the organisation has a stamp — the executed copy, the same contract
 * with the digital stamp. The signed PDF is never changed; downloads default to
 * the executed copy (`GET /leases/{id}/contract`).
 *
 * `canIssue` (an admin on a posted lease) offers "Issue executed copy" when none
 * exists: the automatic issue at posting never blocks posting, so a failure there
 * (or a stamp added later) is put right here.
 *
 * 27 Nov (owner): a signed lease with no saved contract (posted before contracts
 * were saved at posting) offers "Save signed contract", which keeps the contract as
 * it stands now so later changes to the lease or the template never alter it.
 */
export function ContractDocuments({ leaseId, canIssue, leaseStatus, refreshKey }: {
    leaseId: string;
    canIssue: boolean;
    leaseStatus?: string;
    /**
     * tutorials/bugs/11: moves whenever the lease does (generate, accept, post,
     * any edit). A new value fetches the list again — it used to be fetched once
     * per lease id, so a contract generated on this page stayed unlisted until a reload.
     */
    refreshKey?: string | number;
}) {
    const t = useTranslations("ContractDocuments");
    const locale = useLocale();
    const [docs, setDocs] = useState<ContractDocument[] | null>(null);
    const [issuing, setIssuing] = useState(false);
    const [message, setMessage] = useState<string | null>(null);

    const load = useCallback(async () => {
        const res = await fetch(`/api/proxy/v1/leases/${leaseId}/documents`);
        if (!res.ok) { setDocs([]); return; }
        const all = (await res.json()) as ContractDocument[];
        // The NOC (issued on approval of a NOC request) is one of the contract's documents too.
        // So is each additional bay's parking contract (changeset 219).
        setDocs(all.filter(d => d.type === "CONTRACT" || d.type === "EXECUTED_COPY" || d.type === "NOC" || d.type === "NOC_REVOKED"
                || d.type === "PARKING_CONTRACT")
            .sort((a, b) => (a.type === "EXECUTED_COPY" ? -1 : 0) - (b.type === "EXECUTED_COPY" ? -1 : 0)));
    }, [leaseId]);

    useEffect(() => {
        void load();
        // The executed copy is issued just after the post commits, off the request
        // (ExecutedContractCopyService); look once more a moment later so it shows
        // up on the page that posted, not only after a reload.
        if (!canIssue) return;
        const again = setTimeout(() => { void load(); }, 4000);
        return () => clearTimeout(again);
    }, [load, refreshKey, canIssue]);

    const download = async (doc: ContractDocument) => {
        setMessage(null);
        // Break-it R4 layout4 F1 / brand4 F3: a failed download (an unreadable file,
        // a 5xx, the network) used to do nothing at all. Say so.
        let res: Response;
        try {
            res = await fetch(`/api/proxy/v1/leases/documents/${doc.id}/download`);
        } catch {
            setMessage(t("downloadFailed"));
            return;
        }
        if (!res.ok) {
            setMessage(t("downloadFailed"));
            return;
        }
        const href = URL.createObjectURL(await res.blob());
        const a = document.createElement("a");
        a.href = href;
        a.download = doc.type === "PARKING_CONTRACT"
            ? `parking-contract-${(doc.reference ?? leaseId.slice(0, 8)).split(" ")[0]}.pdf`
            : `${doc.type === "EXECUTED_COPY" ? "executed-copy" : doc.type === "NOC" ? "noc" : doc.type === "NOC_REVOKED" ? "noc-revoked" : "signed-contract"}-${leaseId.slice(0, 8)}.pdf`;
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        URL.revokeObjectURL(href);
    };

    const issue = async () => {
        setIssuing(true);
        setMessage(null);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/executed-copy`, { method: "POST" });
            if (res.ok) await load();
            else setMessage(res.status === 409 ? t("notDue") : t("issueFailed"));
        } finally {
            setIssuing(false);
        }
    };

    const saveSigned = async () => {
        setIssuing(true);
        setMessage(null);
        try {
            const res = await fetch(`/api/proxy/v1/leases/${leaseId}/contract/save-signed`, { method: "POST" });
            if (res.ok) await load();
            else setMessage(t("saveFailed"));
        } catch {
            setMessage(t("saveFailed"));
        } finally {
            setIssuing(false);
        }
    };

    if (docs === null) return null;
    // Not "signed" while nobody has signed it yet (R3 minor 4).
    const unsigned = leaseStatus === "DRAFT" || leaseStatus === "PENDING_SIGNATURE";
    const nameOf = (doc: ContractDocument) =>
        doc.type === "PARKING_CONTRACT"
            ? (doc.reference ? t("parkingContractRef", { ref: doc.reference }) : t("parkingContract"))
            : doc.type === "EXECUTED_COPY" ? t("executedCopy") : doc.type === "NOC" ? t("noc") : doc.type === "NOC_REVOKED" ? t("nocRevoked") : unsigned ? t("contract") : t("signedContract");
    const hasSigned = docs.some(d => d.type === "CONTRACT");
    const hasExecuted = docs.some(d => d.type === "EXECUTED_COPY");
    if (!hasSigned && !hasExecuted) {
        if (!canIssue) return null;
        return (
            <div data-testid="contract-documents" className="space-y-2">
                <p className="text-[10px] font-semibold uppercase tracking-wider text-muted">{t("title")}</p>
                <p className="text-xs text-muted" data-testid="save-signed-hint">{t("saveSignedHint")}</p>
                <button type="button" onClick={saveSigned} disabled={issuing} data-testid="save-signed-contract"
                    className="inline-flex items-center gap-2 rounded-xl border border-border px-3 py-1.5 text-xs font-semibold text-foreground hover:bg-input disabled:opacity-50">
                    {issuing ? <Loader2 size={14} className="animate-spin" /> : <Save size={14} />}
                    {t("saveSigned")}
                </button>
                {message && <p role="alert" className="text-xs text-error">{message}</p>}
            </div>
        );
    }

    return (
        <div data-testid="contract-documents" className="space-y-2">
            <p className="text-[10px] font-semibold uppercase tracking-wider text-muted">{t("title")}</p>
            <ul className="space-y-2">
                {docs.map(doc => (
                    <li key={doc.id} data-testid={`contract-doc-${doc.type}`}
                        className="flex items-center gap-3 rounded-lg border border-border px-3 py-2">
                        {doc.type === "EXECUTED_COPY"
                            ? <FileCheck2 size={16} className="shrink-0 text-[var(--gold-500)]" />
                            : <FileText size={16} className="shrink-0 text-muted" />}
                        <div className="min-w-0 flex-1">
                            <p className="truncate text-sm font-medium text-foreground">
                                {nameOf(doc)}
                            </p>
                            {doc.createdAt && (
                                <p className="text-[11px] text-muted">
                                    {new Date(doc.createdAt).toLocaleDateString(locale === "ar" ? "ar-AE" : "en-GB")}
                                </p>
                            )}
                        </div>
                        <button type="button" onClick={() => download(doc)}
                            aria-label={`${t("download")} — ${nameOf(doc)}`}
                            className="inline-flex items-center gap-1.5 rounded-lg px-2.5 py-1.5 text-xs font-semibold text-primary hover:bg-primary/5">
                            <Download size={14} /> {t("download")}
                        </button>
                    </li>
                ))}
            </ul>
            {canIssue && hasSigned && !hasExecuted && (
                <button type="button" onClick={issue} disabled={issuing} data-testid="issue-executed-copy"
                    className="inline-flex items-center gap-2 rounded-xl border border-border px-3 py-1.5 text-xs font-semibold text-foreground hover:bg-input disabled:opacity-50">
                    {issuing ? <Loader2 size={14} className="animate-spin" /> : <Stamp size={14} />}
                    {t("issue")}
                </button>
            )}
            {message && <p role="alert" className="text-xs text-error">{message}</p>}
        </div>
    );
}
