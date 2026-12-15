"use client";

import { useEffect, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import LeaseDialog from "./LeaseDialog";
import LeaseLinesGrid from "./LeaseLinesGrid";
import ChequeRowsEditor, { blankChequeRow, chequeTotalOf, stripKey, type ChequeDraft } from "@/components/cheques/ChequeRowsEditor";
import { blankLine, fmtIsoDate, linesAreValid, round2, splitLineErrors, toInputs, todayIso, totalsOf, type LineRow } from "./leaseMath";
import { newChequeRowsAreValid } from "@/components/cheques/chequeRowRules";
import { ApiError, leaseApi, type AddendumResponse, type ChargeType, type LeaseDetail } from "@/lib/api/leasing";

/**
 * Client ask 14 Dec 2026: the charge usually starts today, so the date starts there
 * when today is inside the contract term; outside it, the field starts empty and
 * says which dates it takes.
 */
export function defaultEffectiveFrom(lease: Pick<LeaseDetail, "startDate" | "endDate">, today = todayIso()): string {
    return lease.startDate <= today && today <= lease.endDate ? today : "";
}

/**
 * Add a charge to a posted lease mid-term — a parking bay, a storage room — as
 * a numbered addendum. It posts immediately: a further TCO for the new lines
 * only and a PDR per new cheque. Cheques that do not total the charge are
 * allowed once the user has read the difference and ticked "I understand"
 * (client ask 14 Dec 2026): a shortfall stays owed, an excess is the tenant's
 * credit. The end date does not move; a rent line runs from the effective date
 * to the lease's end. Ejari may be left blank and recorded later.
 */

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type Props = {
    open: boolean;
    lease: LeaseDetail;
    chargeTypes: ChargeType[];
    onClose: () => void;
    onAdded: (res: AddendumResponse) => void;
};

export default function AddChargeDialog({ open, lease, chargeTypes, onClose, onAdded }: Props) {
    const t = useTranslations("Leasing");
    const locale = useLocale();
    const [effectiveFrom, setEffectiveFrom] = useState(() => defaultEffectiveFrom(lease));
    const [contractDate, setContractDate] = useState(todayIso());
    const [ejariNumber, setEjariNumber] = useState("");
    const [reason, setReason] = useState("");
    const [rows, setRows] = useState<LineRow[]>([]);
    const [cheques, setCheques] = useState<ChequeDraft[]>([]);
    const [busy, setBusy] = useState(false);
    const [errors, setErrors] = useState<string[]>([]);
    /**
     * The charge lines and cheque rows the user confirmed the difference for. Any edit
     * to either makes new arrays, so the confirmation has to be given again.
     */
    const [mismatchAckFor, setMismatchAckFor] = useState<{ rows: LineRow[]; cheques: ChequeDraft[] } | null>(null);

    useEffect(() => {
        if (!open) return;
        setEffectiveFrom(defaultEffectiveFrom(lease));
        setMismatchAckFor(null);
        setContractDate(todayIso());
        setEjariNumber("");
        setReason("");
        setRows([blankLine(0)]);
        setCheques([blankChequeRow(0)]);
        setErrors([]);
    }, [open]);

    const totals = totalsOf(rows, chargeTypes);
    const difference = round2(chequeTotalOf(cheques) - totals.inclVat);
    const matches = Math.abs(difference) < 0.005;
    const mismatchAccepted = !matches && mismatchAckFor?.rows === rows && mismatchAckFor?.cheques === cheques;
    const chequeRows = cheques.map(stripKey);
    const inTenancy = !!effectiveFrom && effectiveFrom >= lease.startDate && effectiveFrom <= lease.endDate;
    const term = { start: fmtIsoDate(lease.startDate, locale), end: fmtIsoDate(lease.endDate, locale) };
    const { rest } = splitLineErrors(errors);

    const submit = async () => {
        setBusy(true);
        setErrors([]);
        try {
            const res = await leaseApi.addCharge(lease.id, {
                effectiveFrom,
                contractDate: contractDate || null,
                ejariNumber: ejariNumber.trim() || null,
                reason: reason.trim() || null,
                lines: toInputs(rows),
                cheques: chequeRows,
                acceptChequeMismatch: mismatchAccepted,
            });
            onAdded(res);
        } catch (e) {
            setErrors(e instanceof ApiError ? [e.message] : [t("addChargeFailed")]);
        } finally {
            setBusy(false);
        }
    };

    return (
        <LeaseDialog
            open={open}
            title={t("addCharge")}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("addCharge")}
            cancelText={t("cancel")}
            confirmDisabled={!inTenancy || (!matches && !mismatchAccepted) || !linesAreValid(rows) || !newChequeRowsAreValid(chequeRows)}
            busy={busy}
            confirmTestId="add-charge-confirm"
            width="xl"
        >
            <div className="space-y-4">
                <div className="grid grid-cols-1 md:grid-cols-2 gap-3">
                    <div>
                        <label className={label} htmlFor="add-charge-effective-from">{t("effectiveFrom")}</label>
                        <input id="add-charge-effective-from" data-testid="add-charge-effective-from" type="date"
                               min={lease.startDate} max={lease.endDate} className={field}
                               aria-invalid={(!!effectiveFrom && !inTenancy) || undefined}
                               aria-describedby="add-charge-effective-from-note"
                               value={effectiveFrom} onChange={e => setEffectiveFrom(e.target.value)} />
                        {/* Client ask 14 Dec 2026: say which dates the field takes, and why a date is refused. */}
                        <p id="add-charge-effective-from-note" data-testid="add-charge-effective-from-note"
                           className={`mt-1 text-[11px] ${effectiveFrom && !inTenancy ? "text-error" : "text-muted"}`}>
                            {!effectiveFrom
                                ? t("addChargeEffectiveRequired", term)
                                : inTenancy ? t("addChargeEffectiveHint", term) : t("addChargeEffectiveOutside", term)}
                        </p>
                    </div>
                    <div>
                        <label className={label} htmlFor="add-charge-contract-date">{t("contractDate")}</label>
                        <input id="add-charge-contract-date" type="date" className={field}
                               value={contractDate} onChange={e => setContractDate(e.target.value)} />
                    </div>
                    <div>
                        <label className={label} htmlFor="add-charge-ejari">{t("ejariNumberOptional")}</label>
                        <input id="add-charge-ejari" className={field}
                               value={ejariNumber} onChange={e => setEjariNumber(e.target.value)} />
                    </div>
                    <div>
                        <label className={label} htmlFor="add-charge-reason">{t("addendumReason")}</label>
                        <input id="add-charge-reason" className={field}
                               value={reason} onChange={e => setReason(e.target.value)} />
                    </div>
                </div>

                <section>
                    <h4 className="text-[11px] font-semibold text-muted uppercase tracking-wider mb-2">{t("addendumLines")}</h4>
                    <LeaseLinesGrid lines={rows} chargeTypes={chargeTypes} propertyId={lease.propertyId}
                                    editable onChange={setRows} errors={errors}
                                    rentVat={!!lease.rentVatApplicable} />
                </section>

                <section>
                    <h4 className="text-[11px] font-semibold text-muted uppercase tracking-wider mb-2">{t("addendumCheques")}</h4>
                    <ChequeRowsEditor rows={cheques} onChange={setCheques} propertyId={lease.propertyId}
                                      expectedTotal={totals.inclVat} testIdPrefix="add-charge" leaseId={lease.id}
                                      mismatchAccepted={mismatchAccepted}
                                      onMismatchAcceptedChange={ok => setMismatchAckFor(ok ? { rows, cheques } : null)} />
                </section>

                {rest.length > 0 && (
                    <ul className="text-[11px] text-error space-y-1" data-testid="add-charge-errors">
                        {rest.map((e, i) => <li key={i}>{e}</li>)}
                    </ul>
                )}
            </div>
        </LeaseDialog>
    );
}
