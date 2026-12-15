"use client";

import { useTranslations } from "next-intl";
import { Plus, Trash2 } from "lucide-react";
import { NumberInput } from "@/components/ui/NumberInput";
import SettlementAccountPicker from "@/components/finance/SettlementAccountPicker";
import { fmtAmount } from "@/lib/api/ledger";
import { round2, todayIso } from "@/components/leases/leaseMath";
import { TYPEABLE_MODES, accountIsValid, newChequeRowsErrors, routingIsValid } from "@/components/cheques/chequeRowRules";
import type { ChequeMode, ChequeRowInput } from "@/lib/api/leasing";
import { chequeGridHandlers, type GridField } from "./chequeGridKeys";
import PasteReport, { usePasteReport } from "./PasteReport";
import LastBankDetailsOffer from "./LastBankDetailsOffer";
import { applyWithBankPrefill, bankDetailsFrom } from "@/lib/cheques/bankPrefill";

// The MICR pair last, so a block pasted in the old column order still lands where it did.
const GRID_FIELDS: GridField[] = ["postingDate", "chequeNumber", "chequeDate", "payeeBank", "debitAccountId", "amount", "mode",
    "routingNumber", "draweeAccountNo"];

/**
 * The cheque rows that pay for a charge added to a posted lease — an
 * extension's or an addendum's. They register the moment the dialog posts, so
 * the grid shows whether Σ rows equals what the lines charge (VAT included),
 * the same figure the server compares. Every cheque row also needs the routing
 * and account numbers from its MICR line (client ruling 9 Dec 2026): they
 * register at once, so there is no later post to ask for them.
 */

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const td = "px-2 py-1.5 text-xs";
const micrField = `${field} font-mono tabular-nums`;
const MODES: ChequeMode[] = TYPEABLE_MODES;

/** A row of the grid. `key` is React's, not the server's. */
export type ChequeDraft = ChequeRowInput & { key: number };

/**
 * A PDC needs the date written on it (ChequeRowRules.java:140-141), so the
 * date it is expected on starts equal to its posting date rather than empty.
 */
export function blankChequeRow(key: number): ChequeDraft {
    const today = todayIso();
    return { key, amount: 0, mode: "PDC", postingDate: today, chequeDate: today };
}

export function stripKey(row: ChequeDraft): ChequeRowInput {
    const copy: Partial<ChequeDraft> = { ...row };
    delete copy.key;
    return copy as ChequeRowInput;
}

export function chequeTotalOf(rows: ChequeDraft[]): number {
    return rows.reduce((s, c) => round2(s + (c.amount || 0)), 0);
}

type Props = {
    rows: ChequeDraft[];
    onChange: (rows: ChequeDraft[]) => void;
    propertyId: string | null;
    /** What the lines charge including VAT; Σ rows must equal it. */
    expectedTotal: number;
    /** `extend` keeps the test ids ExtendLeaseDialog's tests already use. */
    testIdPrefix: string;
    /** The lease the rows are for: offers its renter's last-used bank details (client ask 14 Dec 2026). */
    leaseId?: string;
    /**
     * Client ask 14 Dec 2026 (add a charge only): a total that differs from the charge is
     * allowed once the user ticks "I understand". Without these the totals must agree.
     */
    mismatchAccepted?: boolean;
    onMismatchAcceptedChange?: (accepted: boolean) => void;
};

export default function ChequeRowsEditor({ rows, onChange, propertyId, expectedTotal, testIdPrefix, leaseId,
                                           mismatchAccepted, onMismatchAcceptedChange }: Props) {
    const t = useTranslations("Leasing");
    const tc = useTranslations("Cheques");
    const total = chequeTotalOf(rows);
    const matches = Math.abs(round2(total - expectedTotal)) < 0.005;
    const errors = newChequeRowsErrors(rows.map(stripKey));
    /** An untouched default row is not a mistake yet; its "amount must be positive" (and its MICR pair) waits. */
    const shown = errors.map((errs, i) => (rows[i]?.amount ? errs
        : errs.filter(e => e.code !== "amountPositive" && e.code !== "routingRequired" && e.code !== "accountRequired")));
    // Client ask 14 Dec 2026: the first cheque's bank and MICR numbers fill the rows after it.
    const patch = (key: number, next: Partial<ChequeDraft>) =>
        onChange(applyWithBankPrefill(rows, rows.findIndex(c => c.key === key), next));
    const nextKey = () => rows.reduce((m, c) => Math.max(m, c.key), -1) + 1;
    const allowMismatch = onMismatchAcceptedChange !== undefined;
    const difference = round2(total - expectedTotal);
    // Keyboard-first entry (scale #19); a pasted block longer than the grid adds rows.
    const paste = usePasteReport();
    const gridKeys = chequeGridHandlers<ChequeDraft>({
        rows, fields: GRID_FIELDS, onChange, modeLabel: m => t(`mode.${m}`),
        addRow: i => ({ ...blankChequeRow(nextKey() + i), ...bankDetailsFrom(rows[0]) }),
        onPasted: paste.onPasted,
    });
    const flag = (i: number, f: GridField) => (paste.isBad(i, f) ? " ring-2 ring-warning rounded-lg" : "");

    return (
        <>
            {leaseId && <LastBankDetailsOffer leaseId={leaseId} rows={rows} onChange={onChange} testIdPrefix={testIdPrefix} />}
            <div className="bg-surface border border-border rounded-xl overflow-x-auto">
                <PasteReport report={paste.report} onDismiss={paste.dismiss} testId={`${testIdPrefix}-paste-report`} />
                <table className="w-full min-w-[960px]" data-testid={`${testIdPrefix}-cheque-grid`} onKeyDown={gridKeys.onKeyDown} onPaste={gridKeys.onPaste} onInput={paste.clearEdited} onChange={paste.clearEdited}>
                    <thead>
                        <tr className="bg-input/50">
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("sno")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("postingDate")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("chequeNo")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("chequeDate")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("payeeBank")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("debitAccount")}</th>
                            <th className={`${td} text-end text-[10px] font-semibold text-muted uppercase`}>{t("amount")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("chequeMode")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("routingNo")}</th>
                            <th className={`${td} text-start text-[10px] font-semibold text-muted uppercase`}>{t("accountNo")}</th>
                            <th className={td} />
                        </tr>
                    </thead>
                    <tbody>
                        {rows.map((c, i) => (
                            <tr key={c.key} data-grid-row={i} className="border-t border-border">
                                <td className={`${td} text-muted`}>{i + 1}</td>
                                <td className={`${td}${flag(i, "postingDate")}`} data-grid-field="postingDate" data-paste-invalid={paste.isBad(i, "postingDate") || undefined}>
                                    <input
                                        type="date"
                                        aria-label={`${t("postingDate")} ${i + 1}`}
                                        className={field}
                                        value={c.postingDate ?? ""}
                                        onChange={e => patch(c.key, { postingDate: e.target.value })}
                                    />
                                </td>
                                <td className={`${td}${flag(i, "chequeNumber")}`} data-grid-field="chequeNumber" data-paste-invalid={paste.isBad(i, "chequeNumber") || undefined}>
                                    <input
                                        aria-label={`${t("chequeNo")} ${i + 1}`}
                                        className={field}
                                        value={c.chequeNumber ?? ""}
                                        onChange={e => patch(c.key, { chequeNumber: e.target.value })}
                                    />
                                </td>
                                <td className={`${td}${flag(i, "chequeDate")}`} data-grid-field="chequeDate" data-paste-invalid={paste.isBad(i, "chequeDate") || undefined}>
                                    <input
                                        type="date"
                                        aria-label={`${t("chequeDate")} ${i + 1}`}
                                        className={field}
                                        value={c.chequeDate ?? ""}
                                        onChange={e => patch(c.key, { chequeDate: e.target.value })}
                                    />
                                </td>
                                <td className={`${td}${flag(i, "payeeBank")}`} data-grid-field="payeeBank" data-paste-invalid={paste.isBad(i, "payeeBank") || undefined}>
                                    <input
                                        aria-label={`${t("payeeBank")} ${i + 1}`}
                                        className={field}
                                        value={c.payeeBank ?? ""}
                                        onChange={e => patch(c.key, { payeeBank: e.target.value })}
                                    />
                                </td>
                                <td className={`${td}${flag(i, "debitAccountId")}`} data-grid-field="debitAccountId" data-paste-invalid={paste.isBad(i, "debitAccountId") || undefined}>
                                    <SettlementAccountPicker
                                        value={c.debitAccountId ?? null}
                                        onChange={id => { patch(c.key, { debitAccountId: id }); paste.clear(i, "debitAccountId"); }}
                                        propertyId={propertyId}
                                        placeholder={t("debitAccount")}
                                    />
                                </td>
                                <td className={`${td} text-end${flag(i, "amount")}`} data-grid-field="amount" data-paste-invalid={paste.isBad(i, "amount") || undefined}>
                                    <NumberInput
                                        aria-label={`${t("amount")} ${i + 1}`}
                                        money
                                        className={`${field} text-end tabular-nums`}
                                        value={c.amount}
                                        onChange={v => patch(c.key, { amount: v })}
                                    />
                                </td>
                                <td className={`${td}${flag(i, "mode")}`} data-grid-field="mode" data-paste-invalid={paste.isBad(i, "mode") || undefined}>
                                    <select
                                        aria-label={`${t("chequeMode")} ${i + 1}`}
                                        className={field}
                                        value={c.mode ?? "PDC"}
                                        onChange={e => {
                                            const mode = e.target.value as ChequeMode;
                                            // Only a cheque carries the MICR pair (ChequeMicr.forMode).
                                            patch(c.key, mode === "PDC" ? { mode } : { mode, routingNumber: null, draweeAccountNo: null });
                                        }}
                                    >
                                        {MODES.map(m => (
                                            <option key={m} value={m}>
                                                {t(`mode.${m}`)}
                                            </option>
                                        ))}
                                    </select>
                                </td>
                                <td className={`${td}${flag(i, "routingNumber")}`} data-grid-field="routingNumber" data-paste-invalid={paste.isBad(i, "routingNumber") || undefined}>
                                    {(c.mode ?? "PDC") === "PDC" ? (
                                        <input
                                            dir="ltr"
                                            inputMode="numeric"
                                            maxLength={11}
                                            data-testid={`${testIdPrefix}-routing-${i}`}
                                            aria-label={`${t("routingNo")} ${i + 1}`}
                                            aria-invalid={!routingIsValid(c.routingNumber) || undefined}
                                            placeholder={t("micrRequired")}
                                            className={`${micrField}${routingIsValid(c.routingNumber) ? "" : " border-error"}`}
                                            value={c.routingNumber ?? ""}
                                            onChange={e => patch(c.key, { routingNumber: e.target.value })}
                                        />
                                    ) : (
                                        <span className="text-muted">—</span>
                                    )}
                                </td>
                                <td className={`${td}${flag(i, "draweeAccountNo")}`} data-grid-field="draweeAccountNo" data-paste-invalid={paste.isBad(i, "draweeAccountNo") || undefined}>
                                    {(c.mode ?? "PDC") === "PDC" ? (
                                        <input
                                            dir="ltr"
                                            inputMode="numeric"
                                            maxLength={30}
                                            data-testid={`${testIdPrefix}-account-${i}`}
                                            aria-label={`${t("accountNo")} ${i + 1}`}
                                            aria-invalid={!accountIsValid(c.draweeAccountNo) || undefined}
                                            placeholder={t("micrRequired")}
                                            className={`${micrField}${accountIsValid(c.draweeAccountNo) ? "" : " border-error"}`}
                                            value={c.draweeAccountNo ?? ""}
                                            onChange={e => patch(c.key, { draweeAccountNo: e.target.value })}
                                        />
                                    ) : (
                                        <span className="text-muted">—</span>
                                    )}
                                </td>
                                <td className={td}>
                                    <button
                                        type="button"
                                        aria-label={`${t("removeLine")} ${i + 1}`}
                                        onClick={() => onChange(rows.filter(x => x.key !== c.key))}
                                        className="p-1 rounded-md text-error hover:bg-error/10 cursor-pointer"
                                    >
                                        <Trash2 size={13} />
                                    </button>
                                </td>
                            </tr>
                        ))}
                    </tbody>
                </table>
                <p className="px-3 pt-2 text-[10.5px] text-muted" data-testid={`${testIdPrefix}-grid-keys-hint`}>{tc("gridKeysHint")}</p>
                <div className="px-3 py-2 border-t border-border flex items-center justify-between gap-3">
                    <button
                        type="button"
                        data-testid={`${testIdPrefix}-add-cheque`}
                        onClick={() =>
                            onChange([
                                ...rows,
                                { ...blankChequeRow(rows.reduce((m, c) => Math.max(m, c.key), -1) + 1), ...bankDetailsFrom(rows[0]) },
                            ])
                        }
                        className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg text-[11px] font-semibold border border-border text-foreground hover:bg-input/40 cursor-pointer"
                    >
                        <Plus size={12} /> {t("addCheque")}
                    </button>
                    <span
                        data-testid={`${testIdPrefix}-match`}
                        data-match={matches ? "true" : "false"}
                        className={`text-[11px] font-semibold ${matches ? "text-success" : allowMismatch ? "text-warning" : "text-error"}`}
                    >
                        {matches
                            ? t("chequesMatch", { contract: fmtAmount(expectedTotal) })
                            : t("chequesMustEqual", {
                                  cheques: fmtAmount(total),
                                  contract: fmtAmount(expectedTotal),
                              })}
                    </span>
                </div>
            </div>
            {allowMismatch && !matches && (
                <div role="alert" data-testid={`${testIdPrefix}-mismatch`}
                     className="mt-2 rounded-lg border border-warning/30 bg-warning/10 px-3 py-2 text-[11px] text-foreground space-y-1.5">
                    <p data-testid={`${testIdPrefix}-mismatch-text`}>
                        {t(difference > 0 ? "chequeMismatchMore" : "chequeMismatchLess", {
                            cheques: fmtAmount(total),
                            contract: fmtAmount(expectedTotal),
                            diff: fmtAmount(Math.abs(difference)),
                        })}
                    </p>
                    <label className="flex items-start gap-2 font-semibold cursor-pointer">
                        <input type="checkbox" className="mt-0.5" data-testid={`${testIdPrefix}-mismatch-ack`}
                               checked={!!mismatchAccepted}
                               onChange={e => onMismatchAcceptedChange?.(e.target.checked)} />
                        <span>{t("chequeMismatchConfirm")}</span>
                    </label>
                </div>
            )}
            {shown.some(e => e.length > 0) && (
                <ul className="mt-2 text-[11px] text-error space-y-0.5" data-testid={`${testIdPrefix}-cheque-row-errors`}>
                    {shown.flatMap((errs, i) =>
                        errs.map(e => (
                            <li key={`${i}-${e.code}`}>
                                {tc(`rowError.${e.code}`, { row: i + 1, number: e.number ?? "" })}
                            </li>
                        )),
                    )}
                </ul>
            )}
        </>
    );
}
