"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import LeaseDialog from "@/components/leases/LeaseDialog";
import SettlementAccountPicker from "@/components/finance/SettlementAccountPicker";
import { NumberInput } from "@/components/ui/NumberInput";
import { fmtAmount, ledgerApi } from "@/lib/api/ledger";
import { businessTodayIso, isAfterBusinessToday } from "@/lib/businessDate";
import { formatDate } from "@/lib/format";
import {
    ApiError,
    chequeApi,
    leaseApi,
    vatApi,
    type Cheque,
    type ChequeFailureReason,
    type SettlementOption,
    type SettlementTarget,
} from "@/lib/api/leasing";
import { vatMoveFor, type VatMove } from "./vatMove";
import type { RegisterAction } from "./registerActions";
import { accountIsValid, chequeRowIsValid, normalizeMicr, routingIsValid } from "./chequeRowRules";
import { chequeTitle } from "./chequeLabel";
import { useStatementCoverGuard } from "@/lib/statementCoverGuard";
import { serverText } from "@/components/finance/bankrec/serverText";
import { StatementCoverNotice } from "@/components/finance/StatementCoverNotice";

/**
 * Deposit, receive, correct or cancel one cheque — the register's own
 * single-row actions that need nothing more than a date, a note and
 * (for deposit) an optional debit-account override.
 *
 * Task 14 built this against the lease page's own cheque grid (deposit /
 * clear / receive / bounce / details / a single-row replace). The register
 * (Task 15) reuses it for the same shapes rather than forking a second
 * dialog, and both screens now offer the same actions, from the same
 * `registerActionsFor` table — including `cancel`, which reverses the
 * registering journal and is gated separately (`canCancelCheques`, narrower
 * than `canManageCheques`). Bounce and a multi-row replace get their own
 * dedicated dialogs on the register (`BounceChequeDialog`,
 * `ReplaceChequeDialog`) — a bounce needs a clearer failure-reason +
 * debit-account-override story than fits here, and a replace can be more than
 * one instrument — but this dialog keeps handling both for the lease page's
 * simpler single-row case.
 */

/**
 * Break-it R2 money2 F1/F2 + R3 money3 N2: actions that record something that has
 * already happened — a bank event, money received, a cheque cancelled — which
 * cannot be dated after today (the server's EVENT class, `PostingDatePath`).
 */
const BANK_EVENTS = new Set<string>(["deposit", "clear", "bounce", "receive", "cancel", "withdraw"]);

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

const FAILURE_REASONS: ChequeFailureReason[] = ["BOUNCE", "SIGNATURE_MISMATCH", "ACCOUNT_CLOSED", "STOPPED_PAYMENT", "TECHNICAL_RETURN"];

/**
 * Every row action this dialog can carry out: the register's whole set bar
 * `receipt`, which is a download rather than a form and is opened directly by
 * whichever screen offered it.
 */
export type ChequeAction = Exclude<RegisterAction, "receipt">;

type Props = {
    action: ChequeAction | null;
    cheque: Cheque | null;
    propertyId?: string | null;
    onClose: () => void;
    onDone: () => void;
};

export default function ChequeActionDialog({ action, cheque, propertyId, onClose, onDone }: Props) {
    const t = useTranslations("Cheques");
    const tl = useTranslations("Leasing");
    const tCommon = useTranslations("Common");
    const locale = useLocale();
    const cover = useStatementCoverGuard(tCommon);
    const accountLabel = (o: SettlementOption) => {
        const name = locale === "ar" && o.nameAr ? o.nameAr : o.name;
        const kind = o.kind === "CASH" ? t("cashInHand") : o.bankAccount ?? t("bankAccountKind");
        return `${o.code ? o.code + " " : ""}${name} · ${kind}`;
    };

    const [date, setDate] = useState(businessTodayIso());
    const [notes, setNotes] = useState("");
    const [failureReason, setFailureReason] = useState<ChequeFailureReason | "">("");
    const [debitAccountId, setDebitAccountId] = useState<string | null>(null);
    const [chequeNumber, setChequeNumber] = useState("");
    const [chequeDate, setChequeDate] = useState("");
    const [payeeBank, setPayeeBank] = useState("");
    const [draweeAccountNo, setDraweeAccountNo] = useState("");
    const [routingNumber, setRoutingNumber] = useState("");
    const [amount, setAmount] = useState(0);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState<string | null>(null);
    // Cancelling a REGISTERED row with undeclared VAT: where that VAT goes.
    const [vatMove, setVatMove] = useState<VatMove | null>(null);
    const [moveVatTo, setMoveVatTo] = useState("");

    useEffect(() => {
        if (!action || !cheque) return;
        setDate(businessTodayIso());
        setNotes("");
        setFailureReason("");
        // A receive starts with no account: the server's settlement target fills it
        // (R2 N-3), and a failed lookup must not fall back to the row's stamped leaf.
        setDebitAccountId(action === "receive" ? null : cheque.debitAccountId);
        // A replacement is a NEW instrument, so it starts without a number:
        // `ChequeService.takenNumbers` (:1096-1104) collects from every row of
        // the lease whatever its status, the bounced one included, so seeding
        // the bounced cheque's own number made "cheque number 100041 is already
        // used on this lease" the guaranteed answer.
        setChequeNumber(action === "replace" ? "" : cheque.chequeNumber ?? "");
        setChequeDate((cheque.chequeDate ?? "").slice(0, 10));
        setPayeeBank(cheque.payeeBank ?? "");
        setDraweeAccountNo(cheque.draweeAccountNo ?? "");
        setRoutingNumber(cheque.routingNumber ?? "");
        setAmount(cheque.amount);
        setError(null);
        setVatMove(null);
        setMoveVatTo("");
        cover.reset();
        // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [action, cheque]);

    // The server refuses to cancel a row whose VAT is still to be declared unless
    // another pending instalment takes it (VatTaxPointService.beforeCancel), so the
    // dialog asks which one up front. A CONTRACT-timed lease has no schedule and
    // never gets here; a schedule the user may not read leaves the server to say so.
    useEffect(() => {
        if (action !== "cancel" || !cheque || cheque.status !== "REGISTERED") return;
        let live = true;
        Promise.all([
            vatApi.schedule(cheque.leaseId),
            leaseApi.cheques(cheque.leaseId),
            // The lock date only narrows the list; a failure to read it must not hide it.
            ledgerApi.fiscal.get().then(f => f.booksLockedThrough ?? null).catch(() => null),
        ])
            .then(([schedule, rows, lockedThrough]) => {
                if (!live) return;
                const move = vatMoveFor(cheque, rows, schedule, lockedThrough);
                setVatMove(move);
                setMoveVatTo(move?.defaultId ?? "");
            })
            .catch(() => {});
        return () => {
            live = false;
        };
    }, [action, cheque]);

    // Where a receipt (or clearing) posts, asked of the server (R1 P2-2/P2-3):
    // `target` is exactly the account a post with no override lands in — cash in
    // hand for a CASH row, the reconcilable bank leaf otherwise — and `options`
    // are the cash and bank-account leaves any staff role may choose. The dialog
    // shows the target and always sends the account shown, so what it displays is
    // what posts. A failed lookup is shown, never swallowed.
    const [settlement, setSettlement] = useState<SettlementTarget | null>(null);
    const [settlementError, setSettlementError] = useState<string | null>(null);
    useEffect(() => {
        if ((action !== "receive" && action !== "clear") || !cheque) return;
        let live = true;
        setSettlement(null);
        setSettlementError(null);
        chequeApi
            .settlementTarget(cheque.id)
            .then(res => {
                if (!live) return;
                setSettlement(res);
                if (action === "receive") setDebitAccountId(res.target?.id ?? null);
            })
            .catch(e => {
                if (live) setSettlementError(e instanceof ApiError ? e.message : t("settlementTargetFailed"));
            });
        return () => {
            live = false;
        };
    }, [action, cheque, t]);

    if (!action || !cheque) return null;

    /**
     * The replacement row exactly as it will be sent, judged by the client
     * mirror of `ChequeRowRules.validateRow` — so this dialog cannot offer a
     * Replace whose row the server refuses (a blank date on a PDC being the
     * one that used to get through).
     */
    const replacementRow = {
        chequeNumber: chequeNumber || null,
        chequeDate: chequeDate || null,
        amount,
        mode: cheque.mode,
    };

    // Plan A4 (owner default): before deposit, a cheque is replaced for exactly its amount.
    const replaceMustMatch = action === "replace" && cheque.status !== "BOUNCED"
        && Math.abs((amount || 0) - cheque.amount) > 0.005;

    // A MICR field counts as changed when it differs from what the cheque has stored.
    const accountChanged = draweeAccountNo.trim() !== (cheque.draweeAccountNo ?? "").trim();
    const routingChanged = routingNumber.trim() !== (cheque.routingNumber ?? "").trim();
    const micrChanged = accountChanged || routingChanged;

    const submit = async () => {
        setBusy(true);
        setError(null);
        try {
            switch (action) {
                case "deposit":
                    await chequeApi.deposit(cheque.id, { date, notes: notes || null, debitAccountId });
                    break;
                case "withdraw":
                    // Plan A4: back from the bank to REGISTERED; the note is the reason. No journal.
                    await chequeApi.withdraw(cheque.id, { date, notes: notes || null });
                    break;
                case "clear":
                    await chequeApi.clear(cheque.id, { date, notes: notes || null, notOnStatement: cover.notOnStatement || undefined });
                    break;
                case "receive":
                    // The account shown is the account sent: the server's own target
                    // unless the user picked another (R1 P2-3).
                    await chequeApi.receive(cheque.id, { date, notes: notes || null, debitAccountId, notOnStatement: cover.notOnStatement || undefined });
                    break;
                case "bounce":
                    await chequeApi.bounce(cheque.id, { date, notes: notes || null, failureReason: failureReason as ChequeFailureReason });
                    break;
                case "cancel":
                    await chequeApi.cancel(cheque.id, { date, notes: notes || null }, vatMove ? moveVatTo || null : null);
                    break;
                case "releaseOnline":
                    await chequeApi.releaseOnline(cheque.id, { date, notes: notes || null });
                    break;
                case "details":
                    await chequeApi.updateDetails(cheque.id, {
                        id: cheque.id,
                        seqNo: cheque.seqNo,
                        postingDate: cheque.postingDate,
                        chequeNumber: chequeNumber || null,
                        chequeDate: chequeDate || null,
                        payeeBank: payeeBank || null,
                        payerName: cheque.payerName,
                        debitAccountId,
                        amount: cheque.amount,
                        narration: cheque.narration,
                        mode: cheque.mode,
                        // Only a MICR field the user changed is sent: null tells the server
                        // "leave it", so a date or bank edit on a cheque stored without the
                        // numbers saves as it did. "" clears a stored number typed by mistake.
                        // Changeset 210: when either is sent the server requires both on a PDC.
                        draweeAccountNo: accountChanged ? draweeAccountNo.trim() : null,
                        routingNumber: routingChanged ? routingNumber.trim() : null,
                    });
                    break;
                case "replace":
                    await chequeApi.replace(cheque.id, {
                        date,
                        notes: notes || null,
                        replacements: [
                            {
                                ...replacementRow,
                                postingDate: date,
                                payeeBank: payeeBank || null,
                                debitAccountId,
                                // The field is labelled Narration: what was typed names the new
                                // cheque; left blank, the new cheque keeps the old one's.
                                narration: notes.trim() || cheque.narration || null,
                            },
                        ],
                    });
                    break;
            }
            onDone();
        } catch (e) {
            if ((action === "clear" || action === "receive") && cover.catchStatementCover(e)) {
                // The notice + checkbox is now showing; the user resubmits.
            } else {
                // A coded refusal (e.g. F14-64 cheque.depositBeforeBooked) in the user's language.
                setError(e instanceof ApiError ? serverText(tCommon, e) || e.message : t("actionFailed"));
            }
        } finally {
            setBusy(false);
        }
    };

    const title = chequeTitle(t(action), cheque, fmtAmount(cheque.amount));

    // Break-it R2 money2 F1/F2: the bank has already done what these record.
    const bankDateAfterToday = BANK_EVENTS.has(action) && isAfterBusinessToday(date);
    // Changeset 210 (ChequeDetailsService): saving a cheque's details asks for both MICR
    // fields, well formed. A cash or transfer receipt has no MICR line.
    // Asked only when the user changed a MICR field: a legacy cheque stored without them
    // can still have its date, bank or number edited (the server leaves them alone).
    const micrApplies = action === "details" && cheque.mode === "PDC";
    const micrIncomplete = micrApplies && micrChanged && (
        normalizeMicr(routingNumber) == null || normalizeMicr(draweeAccountNo) == null
        || !routingIsValid(routingNumber) || !accountIsValid(draweeAccountNo));

    return (
        <LeaseDialog
            open
            title={title}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t(action)}
            cancelText={tl("cancel")}
            busy={busy}
            destructive={action === "bounce" || action === "cancel"}
            confirmDisabled={
                (action === "replace" && !chequeRowIsValid(replacementRow))
                || replaceMustMatch
                || (action === "cancel" && vatMove !== null && !moveVatTo)
                // R2 N-3: nothing to confirm until the server has said where it posts.
                || (action === "receive" && !settlement)
                || bankDateAfterToday
                || (action === "bounce" && !failureReason)
                || micrIncomplete
            }
            confirmTestId={`cheque-${action}-confirm`}
        >
            <div className="space-y-3">
                {action !== "details" && (
                    <div>
                        <label className={label} htmlFor="cheque-action-date">
                            {/*
                              * Every non-bounce action used to read "Deposit Date",
                              * including Clear — where the field is not the deposit
                              * date at all but the value date of the CRT that moves
                              * the money into the bank. An accountant reading it as
                              * "when it went to the bank" was choosing which period
                              * the cash lands in without knowing.
                              */}
                            {action === "bounce" ? t("bounceDate")
                                : action === "clear" ? t("clearingDate")
                                : action === "receive" ? t("receiptDate")
                                : action === "withdraw" ? t("withdrawalDate")
                                : t("depositDate")}
                        </label>
                        <input
                            id="cheque-action-date"
                            data-testid="cheque-action-date"
                            type="date"
                            className={field}
                            value={date}
                            max={BANK_EVENTS.has(action) ? businessTodayIso() : undefined}
                            aria-invalid={bankDateAfterToday}
                            onChange={e => setDate(e.target.value)}
                        />
                        {bankDateAfterToday && (
                            <p role="alert" className="mt-1 text-[11px] text-error" data-testid="cheque-action-date-error">
                                {action === "receive" || action === "cancel"
                                    ? t("eventAfterToday", { today: formatDate(businessTodayIso()) })
                                    : t("dateAfterToday")}
                            </p>
                        )}
                    </div>
                )}

                {action === "cancel" && vatMove && (
                    <div data-testid="cheque-move-vat">
                        {vatMove.candidates.length === 0 ? (
                            <p className="text-[11px] text-error" data-testid="cheque-move-vat-none">
                                {t("moveVatToNone", { vat: fmtAmount(vatMove.pendingVat) })}
                            </p>
                        ) : (
                            <>
                                <label className={label} htmlFor="cheque-move-vat-to">
                                    {t("moveVatTo")}
                                </label>
                                <select
                                    id="cheque-move-vat-to"
                                    data-testid="cheque-move-vat-to"
                                    className={field}
                                    value={moveVatTo}
                                    onChange={e => setMoveVatTo(e.target.value)}
                                >
                                    {vatMove.candidates.map(c => (
                                        <option key={c.id} value={c.id}>
                                            {t("moveVatOption", {
                                                label: c.chequeNumber || `#${c.seqNo}`,
                                                date: (c.chequeDate ?? "").slice(0, 10),
                                                amount: fmtAmount(c.amount),
                                            })}
                                        </option>
                                    ))}
                                </select>
                                <p className="text-[11px] text-muted mt-1" data-testid="cheque-move-vat-hint">
                                    {t("moveVatToHint", { vat: fmtAmount(vatMove.pendingVat) })}
                                </p>
                            </>
                        )}
                    </div>
                )}

                {action === "releaseOnline" && (
                    <p className="text-[11px] text-muted" data-testid="release-online-hint">
                        {t("releaseOnlineHint")}
                    </p>
                )}

                {action === "bounce" && (
                    <div>
                        <label className={label} htmlFor="cheque-failure-reason">
                            {t("failureReason")}
                        </label>
                        <select
                            id="cheque-failure-reason"
                            data-testid="cheque-failure-reason"
                            className={field}
                            value={failureReason}
                            onChange={e => setFailureReason(e.target.value as ChequeFailureReason)}
                        >
                            <option value="" disabled>{t("chooseFailureReason")}</option>
                            {FAILURE_REASONS.map(r => (
                                <option key={r} value={r}>
                                    {t(`failureReasons.${r}`)}
                                </option>
                            ))}
                        </select>
                    </div>
                )}

                {action === "deposit" && (
                    <div>
                        <label className={label}>{tl("debitAccount")}</label>
                        <SettlementAccountPicker
                            value={debitAccountId}
                            onChange={setDebitAccountId}
                            propertyId={propertyId}
                            placeholder={tl("debitAccount")}
                        />
                    </div>
                )}

                {action === "receive" && (
                    <div>
                        <label className={label} htmlFor="cheque-receive-account">{t("receivedInto")}</label>
                        <select
                            id="cheque-receive-account"
                            data-testid="cheque-receive-account"
                            className={field}
                            value={debitAccountId ?? ""}
                            disabled={!settlement}
                            onChange={e => setDebitAccountId(e.target.value || null)}
                        >
                            {!settlement?.target && <option value="">{t("receivedIntoDefault")}</option>}
                            {(settlement?.options ?? []).map(o => (
                                <option key={o.id} value={o.id}>
                                    {accountLabel(o)}
                                </option>
                            ))}
                        </select>
                        <p className="text-[11px] text-muted mt-1" data-testid="cheque-received-into-hint">
                            {t("receivedIntoHint")}
                        </p>
                    </div>
                )}

                {action === "clear" && settlement?.target && (
                    <p className="text-xs text-muted" data-testid="cheque-cleared-into">
                        {t("clearedInto", { account: accountLabel(settlement.target) })}
                    </p>
                )}

                {settlementError && (action === "receive" || action === "clear") && (
                    <p className="text-xs text-danger" role="alert" data-testid="cheque-settlement-error">
                        {settlementError}
                    </p>
                )}

                {(action === "details" || action === "replace") && (
                    <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                        <div>
                            <label className={label} htmlFor="cheque-detail-number">{tl("chequeNo")}</label>
                            <input
                                id="cheque-detail-number"
                                data-testid="cheque-detail-number"
                                className={field}
                                value={chequeNumber}
                                onChange={e => setChequeNumber(e.target.value)}
                            />
                        </div>
                        <div>
                            <label className={label} htmlFor="cheque-detail-date">{tl("chequeDate")}</label>
                            <input
                                id="cheque-detail-date"
                                type="date"
                                className={field}
                                value={chequeDate}
                                onChange={e => setChequeDate(e.target.value)}
                            />
                        </div>
                        <div>
                            <label className={label} htmlFor="cheque-detail-bank">{tl("payeeBank")}</label>
                            <input
                                id="cheque-detail-bank"
                                className={field}
                                value={payeeBank}
                                onChange={e => setPayeeBank(e.target.value)}
                            />
                        </div>
                        {action === "details" && (
                            <div>
                                <label className={label} htmlFor="cheque-detail-drawee">{tl("draweeAccountNo")}</label>
                                <input
                                    id="cheque-detail-drawee"
                                    data-testid="cheque-detail-drawee"
                                    dir="ltr"
                                    inputMode="numeric"
                                    className={`${field} font-mono tabular-nums`}
                                    value={draweeAccountNo}
                                    maxLength={50}
                                    onChange={e => setDraweeAccountNo(e.target.value)}
                                />
                                <p className="mt-1 text-[11px] text-muted">{tl("draweeAccountNoHint")}</p>
                            </div>
                        )}
                        {micrApplies && (
                            <div>
                                <label className={label} htmlFor="cheque-detail-routing">{tl("routingNo")}</label>
                                <input
                                    id="cheque-detail-routing"
                                    data-testid="cheque-detail-routing"
                                    dir="ltr"
                                    inputMode="numeric"
                                    className={`${field} font-mono tabular-nums`}
                                    aria-invalid={!routingIsValid(routingNumber) || undefined}
                                    value={routingNumber}
                                    maxLength={11}
                                    onChange={e => setRoutingNumber(e.target.value)}
                                />
                                <p className="mt-1 text-[11px] text-muted">{tl("routingNumberHint")}</p>
                            </div>
                        )}
                        {micrIncomplete && (
                            <p role="alert" className="md:col-span-2 text-[11px] text-error" data-testid="cheque-detail-micr-required">
                                {tl("micrDetailsRequired")}
                            </p>
                        )}
                        {action === "replace" && (
                            <div>
                                <label className={label} htmlFor="cheque-detail-amount">{tl("amount")}</label>
                                <NumberInput
                                    id="cheque-detail-amount"
                                    money
                                    className={`${field} text-end tabular-nums`}
                                    value={amount}
                                    onChange={setAmount}
                                />
                                {replaceMustMatch && (
                                    <p role="alert" className="mt-1 text-[11px] text-error" data-testid="cheque-replace-must-match">
                                        {t("replaceMustMatch", { amount: fmtAmount(cheque.amount) })}
                                    </p>
                                )}
                            </div>
                        )}
                    </div>
                )}

                {action !== "details" && (
                    <div>
                        <label className={label} htmlFor="cheque-action-notes">
                            {action === "withdraw" ? t("withdrawalReason") : tl("narration")}
                        </label>
                        <input
                            id="cheque-action-notes"
                            className={field}
                            value={notes}
                            onChange={e => setNotes(e.target.value)}
                        />
                    </div>
                )}

                {cover.notice && (action === "clear" || action === "receive") && (
                    <StatementCoverNotice
                        notice={cover.notice}
                        checked={cover.notOnStatement}
                        onChange={cover.setNotOnStatement}
                        testIdPrefix={`cheque-${action}`}
                    />
                )}

                {error && (
                    <p className="text-[11px] text-error" data-testid="cheque-action-error">
                        {error}
                    </p>
                )}
            </div>
        </LeaseDialog>
    );
}
