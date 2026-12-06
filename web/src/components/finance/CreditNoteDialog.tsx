"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { serverText } from "@/components/finance/bankrec/serverText";
import AccountPicker from "@/components/finance/AccountPicker";
import LeaseDialog from "@/components/leases/LeaseDialog";
import { NumberInput } from "@/components/ui/NumberInput";
import { businessTodayIso } from "@/lib/businessDate";
import { ApiError, creditNoteApi, type TenantCreditNote } from "@/lib/api/leasing";
import { fmtAmount } from "@/lib/api/ledger";

/**
 * "Credit note": credit a tenant on a contract — a goodwill rent reduction, or a
 * charge raised in error taken back. The mirror of the journal voucher dialog.
 *
 * `POST /finance/credit-notes/lease/{id}` posts an SCN journal at once: Dr the
 * income account picked (the contract property's own or a shared one), Dr Output
 * VAT when the credit carries VAT (with a tax credit note), Cr the contract's
 * receivable. It lowers the tenant's balance in the ledger; registered cheques keep
 * their amounts, and the credit is settled at move-out or against a later payment
 * (allocation to instalments comes with receipt allocation). VAT is credited only up
 * to the VAT already declared on the contract. It is reversed from the journal like
 * any manual voucher, while the contract is still open.
 */

const field = "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1";

type Props = {
    open: boolean;
    leaseId: string;
    propertyId?: string | null;
    /** False on a contract without VAT: the server refuses VAT there, so the option is not offered. */
    vatLease?: boolean;
    onClose: () => void;
    onPosted: (cn: TenantCreditNote) => void;
};

export default function CreditNoteDialog({ open, leaseId, propertyId, vatLease = true, onClose, onPosted }: Props) {
    const t = useTranslations("CreditNote");
    const tCommon = useTranslations("Common");
    const [accountId, setAccountId] = useState<string | null>(null);
    const [amount, setAmount] = useState(0);
    const [entryDate, setEntryDate] = useState(businessTodayIso());
    const [narration, setNarration] = useState("");
    const [vat, setVat] = useState<"no" | "yes">(vatLease ? "yes" : "no");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);

    useEffect(() => {
        if (open) {
            setAccountId(null);
            setAmount(0);
            setEntryDate(businessTodayIso());
            setNarration("");
            setVat(vatLease ? "yes" : "no");
            setError(null);
        }
    }, [open, vatLease]);

    const invalid = !accountId || amount <= 0 || !entryDate || !narration.trim();
    const vatAmount = vatLease && vat === "yes" ? Math.round(amount * 5) / 100 : 0;

    const submit = async () => {
        if (!accountId) return;
        setBusy(true);
        setError(null);
        try {
            const posted = await creditNoteApi.post(leaseId, {
                entryDate, accountId, amount, narration: narration.trim(), vatable: vatLease && vat === "yes",
            });
            onPosted(posted);
        } catch (e) {
            setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("failed"));
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("title")}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("confirm")}
            cancelText={t("cancel")}
            confirmDisabled={invalid}
            busy={busy}
            confirmTestId="credit-note-confirm"
        >
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                <div className="sm:col-span-2" data-testid="credit-note-account">
                    <span className={label}>{t("account")}</span>
                    <AccountPicker value={accountId} onChange={setAccountId} accountType="INCOME" propertyId={propertyId ?? null} />
                </div>
                <div>
                    <label className={label} htmlFor="credit-note-amount">{t("amount")}</label>
                    <NumberInput id="credit-note-amount" money className={`${field} text-end tabular-nums`} value={amount} onChange={setAmount} />
                </div>
                <div>
                    <label className={label} htmlFor="credit-note-vat">{t("vat")}</label>
                    <select id="credit-note-vat" data-testid="credit-note-vat" className={field} value={vatLease ? vat : "no"} disabled={!vatLease}
                        onChange={e => setVat(e.target.value as "no" | "yes")}>
                        <option value="no">{t("vatNo")}</option>
                        {vatLease && <option value="yes">{t("vatYes")}</option>}
                    </select>
                </div>
                <div>
                    <label className={label} htmlFor="credit-note-date">{t("date")}</label>
                    <input id="credit-note-date" type="date" className={field} value={entryDate} onChange={e => setEntryDate(e.target.value)} />
                </div>
                <div>
                    <span className={label}>{t("total")}</span>
                    <p className="px-3 py-2 text-xs tabular-nums text-end" data-testid="credit-note-total">
                        {/* Grouped like the register and the refusals: 200,000.00. */}
                        <bdi dir="ltr">{fmtAmount(amount + vatAmount)}</bdi>
                    </p>
                </div>
                <div className="sm:col-span-2">
                    <label className={label} htmlFor="credit-note-narration">{t("narration")}</label>
                    <input id="credit-note-narration" className={field} value={narration}
                        placeholder={t("narrationPlaceholder")} onChange={e => setNarration(e.target.value)} />
                </div>
            </div>
            <p className="mt-3 text-[11px] text-muted">{t("hint")}</p>
            {error && <p role="alert" data-testid="credit-note-error" className="mt-3 text-[11px] text-error bg-error/10 rounded-lg px-3 py-2">{error}</p>}
        </LeaseDialog>
    );
}
