"use client";

import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import LeaseDialog from "@/components/leases/LeaseDialog";
import SettlementAccountPicker from "@/components/finance/SettlementAccountPicker";
import { NumberInput } from "@/components/ui/NumberInput";
import { businessTodayIso, isAfterBusinessToday } from "@/lib/businessDate";
import { fmtAmount } from "@/lib/api/ledger";
import { serverText } from "@/components/finance/bankrec/serverText";
import { useStatementCoverGuard } from "@/lib/statementCoverGuard";
import { StatementCoverNotice } from "@/components/finance/StatementCoverNotice";
import { ApiError, settlementApi, type Cheque, type SettlementPaymentInput } from "@/lib/api/leasing";
import { accountIsValid, normalizeMicr, routingIsValid } from "@/components/cheques/chequeRowRules";

/**
 * Plan A7: **Record settlement payment.** Finalising a settlement posts the charges
 * and leaves what the tenant owes on the rent receivable; this records the money when
 * it arrives — cash or a bank transfer (received at once into the account chosen) or a
 * cheque (registered, then deposited and cleared from the cheque register).
 *
 * The amount defaults to, and may not exceed, what is still open on the settlement's
 * balance-due row (`SettlementResponse.receivableOutstanding`); the server checks it
 * again. A part payment leaves the rest open on that row.
 *
 * A cash or transfer receipt dated inside an imported bank statement is refused
 * with `bank.statementCovers` (F14-20); the dialog then shows the same "not on the
 * statement" confirmation the register's receive dialog does.
 *
 * A cheque is new paper: it needs the routing and account numbers from its MICR
 * line (client ruling 9 Dec 2026), and the server refuses one without them.
 */

type Mode = SettlementPaymentInput["mode"];
const MODES: Mode[] = ["CASH", "TRANSFER", "PDC"];

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type Props = {
    open: boolean;
    leaseId: string;
    propertyId?: string | null;
    outstanding: number;
    onClose: () => void;
    onDone: (row: Cheque) => void;
};

export default function RecordSettlementPaymentDialog({ open, leaseId, propertyId, outstanding, onClose, onDone }: Props) {
    const t = useTranslations("Settlement");
    const tl = useTranslations("Leasing");
    const tCommon = useTranslations("Common");

    const [mode, setMode] = useState<Mode>("TRANSFER");
    const [amount, setAmount] = useState(outstanding);
    const [date, setDate] = useState(businessTodayIso());
    const [accountId, setAccountId] = useState<string | null>(null);
    const [chequeNumber, setChequeNumber] = useState("");
    const [chequeDate, setChequeDate] = useState(businessTodayIso());
    const [bankName, setBankName] = useState("");
    const [routingNumber, setRoutingNumber] = useState("");
    const [accountNo, setAccountNo] = useState("");
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    const cover = useStatementCoverGuard(tCommon);

    useEffect(() => {
        if (!open) return;
        setMode("TRANSFER");
        setAmount(outstanding);
        setDate(businessTodayIso());
        setAccountId(null);
        setChequeNumber("");
        setChequeDate(businessTodayIso());
        setBankName("");
        setRoutingNumber("");
        setAccountNo("");
        setError(null);
        cover.reset();
        // eslint-disable-next-line react-hooks/exhaustive-deps -- reset when the dialog opens
    }, [open, outstanding]);

    const cheque = mode === "PDC";
    const dateAfterToday = isAfterBusinessToday(date);
    const tooMuch = amount > outstanding + 0.0001;
    const micrOk = normalizeMicr(routingNumber) != null && normalizeMicr(accountNo) != null
        && routingIsValid(routingNumber) && accountIsValid(accountNo);
    const disabled = amount <= 0 || tooMuch || !date || dateAfterToday || (cheque && (!chequeNumber.trim() || !micrOk));

    const submit = async () => {
        setBusy(true);
        setError(null);
        try {
            const row = await settlementApi.recordPayment(leaseId, {
                mode,
                amount,
                date,
                accountId: cheque ? null : accountId,
                chequeNumber: cheque ? chequeNumber.trim() : null,
                chequeDate: cheque ? chequeDate : null,
                bankName: bankName.trim() || null,
                routingNumber: cheque ? routingNumber.trim() : null,
                accountNo: cheque ? accountNo.trim() : null,
                notOnStatement: !cheque && cover.notOnStatement ? true : undefined,
            });
            onDone(row);
        } catch (e) {
            if (!cheque && cover.catchStatementCover(e)) {
                // The notice and its checkbox are showing; the user resubmits.
            } else {
                setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("paymentFailed"));
            }
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("recordPayment")}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("recordPayment")}
            cancelText={tl("cancel")}
            busy={busy}
            confirmDisabled={disabled}
            confirmTestId="settlement-payment-confirm"
        >
            <div className="space-y-3">
                <p className="text-[11px] text-muted" data-testid="settlement-payment-outstanding">
                    {t("paymentOutstanding", { amount: fmtAmount(outstanding) })}
                </p>
                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                    <div>
                        <label className={label} htmlFor="settlement-payment-mode">{tl("chequeMode")}</label>
                        <select
                            id="settlement-payment-mode"
                            data-testid="settlement-payment-mode"
                            className={field}
                            value={mode}
                            onChange={e => setMode(e.target.value as Mode)}
                        >
                            {MODES.map(m => (
                                <option key={m} value={m}>{t(`paymentMode.${m}`)}</option>
                            ))}
                        </select>
                    </div>
                    <div>
                        <label className={label} htmlFor="settlement-payment-date">{t("paymentDate")}</label>
                        <input
                            id="settlement-payment-date"
                            data-testid="settlement-payment-date"
                            type="date"
                            className={field}
                            value={date}
                            max={businessTodayIso()}
                            aria-invalid={dateAfterToday}
                            onChange={e => setDate(e.target.value)}
                        />
                    </div>
                    <div>
                        <label className={label} htmlFor="settlement-payment-amount">{tl("amount")}</label>
                        <NumberInput
                            id="settlement-payment-amount"
                            data-testid="settlement-payment-amount"
                            money
                            className={`${field} text-end tabular-nums`}
                            value={amount}
                            onChange={setAmount}
                        />
                        {tooMuch && (
                            <p role="alert" data-testid="settlement-payment-too-much" className="mt-1 text-[11px] text-error">
                                {t("paymentTooMuch", { amount: fmtAmount(outstanding) })}
                            </p>
                        )}
                    </div>
                    {cheque ? (
                        <div>
                            <label className={label} htmlFor="settlement-payment-cheque-no">{t("chequeNumber")}</label>
                            <input
                                id="settlement-payment-cheque-no"
                                data-testid="settlement-payment-cheque-no"
                                className={field}
                                value={chequeNumber}
                                onChange={e => setChequeNumber(e.target.value)}
                            />
                        </div>
                    ) : (
                        <div>
                            <label className={label}>{tl("debitAccount")}</label>
                            <SettlementAccountPicker
                                value={accountId}
                                onChange={setAccountId}
                                propertyId={propertyId}
                                placeholder={t("paymentAccountDefault")}
                            />
                        </div>
                    )}
                    {cheque && (
                        <div>
                            <label className={label} htmlFor="settlement-payment-routing">{tl("routingNo")}</label>
                            <input
                                id="settlement-payment-routing"
                                data-testid="settlement-payment-routing"
                                dir="ltr"
                                inputMode="numeric"
                                maxLength={11}
                                placeholder={tl("micrRequired")}
                                aria-invalid={!routingIsValid(routingNumber) || undefined}
                                className={`${field} font-mono tabular-nums${routingIsValid(routingNumber) ? "" : " border-error"}`}
                                value={routingNumber}
                                onChange={e => setRoutingNumber(e.target.value)}
                            />
                        </div>
                    )}
                    {cheque && (
                        <div>
                            <label className={label} htmlFor="settlement-payment-account">{tl("accountNo")}</label>
                            <input
                                id="settlement-payment-account"
                                data-testid="settlement-payment-account"
                                dir="ltr"
                                inputMode="numeric"
                                maxLength={30}
                                placeholder={tl("micrRequired")}
                                aria-invalid={!accountIsValid(accountNo) || undefined}
                                className={`${field} font-mono tabular-nums${accountIsValid(accountNo) ? "" : " border-error"}`}
                                value={accountNo}
                                onChange={e => setAccountNo(e.target.value)}
                            />
                        </div>
                    )}
                    {cheque && (
                        <div>
                            <label className={label} htmlFor="settlement-payment-cheque-date">{t("chequeDate")}</label>
                            <input
                                id="settlement-payment-cheque-date"
                                data-testid="settlement-payment-cheque-date"
                                type="date"
                                className={field}
                                value={chequeDate}
                                onChange={e => setChequeDate(e.target.value)}
                            />
                        </div>
                    )}
                    <div>
                        <label className={label} htmlFor="settlement-payment-bank">{t("drawerBank")}</label>
                        <input
                            id="settlement-payment-bank"
                            data-testid="settlement-payment-bank"
                            className={field}
                            value={bankName}
                            onChange={e => setBankName(e.target.value)}
                        />
                    </div>
                </div>
                {cheque && <p className="text-[11px] text-muted">{t("paymentChequeHint")}</p>}
                {!cheque && cover.notice && (
                    <StatementCoverNotice
                        notice={cover.notice}
                        checked={cover.notOnStatement}
                        onChange={cover.setNotOnStatement}
                        testIdPrefix="settlement-payment-cover"
                    />
                )}
                {error && <p role="alert" className="text-[11px] text-error" data-testid="settlement-payment-error">{error}</p>}
            </div>
        </LeaseDialog>
    );
}
