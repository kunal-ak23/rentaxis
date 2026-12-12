"use client";

import { Suspense, lazy, useEffect, useMemo, useRef, useState } from "react";
import { useLocale, useTranslations } from "next-intl";
import { AlertTriangle, Plus, Trash2 } from "lucide-react";
import LeaseDialog from "./LeaseDialog";
import { wholeAed } from "@/components/rentalIndex/format";
import { serverText, codedOf } from "@/components/finance/bankrec/serverText";
import LeaseLinesGrid from "./LeaseLinesGrid";
import AdditionalParkingSection, { bayRowsAreValid } from "./AdditionalParkingSection";
import { bayRenewalAmount, defaultTermEnd, isOneOff, linesAreValid, renewalRows, sameTermEnd, splitLineErrors, toInputs, todayIso, withCarriedDeposit, type LineRow } from "./leaseMath";
import {
    ApiError, leaseApi, type ChargeType, type LeaseDetail, type LeaseLine, type LeaseLineInput,
    type RenewalPreview, type RentChangeMode,
} from "@/lib/api/leasing";
import { fmtAmount } from "@/lib/api/ledger";
import { moneyInputError, parseMoneyInput } from "@/lib/money";
import { MoneyFieldError } from "@/components/ui/NumberInput";
import { CONFIRM_TERM_YEARS, MAX_TERM_YEARS, termExceedsYears, termYears } from "@/lib/leaseTerm";
import { isBeyondManualPostingWindow, maxManualPostingDateIso } from "@/lib/businessDate";
import { formatDate } from "@/lib/format";

/**
 * Spec §4c: the one-off lines a renewal will not copy (an admin fee, last
 * year's renewal fee), so the dialog can say so — nothing is dropped silently.
 * Mirrors `LeaseRenewalService.copiedLines`.
 */
export function skippedOneOffCharges(lines: LeaseLine[]): LeaseLine[] {
    return lines.filter(l => !l.addendumId && isOneOff(l));
}

/**
 * Next year's contract, drafted from this one (spec 2026-09-24 §4a–§4d), in the
 * order the operator decides it: dates, rent change (with a live preview), the
 * deposit, the lines copied and the one-offs not copied, added charges (e.g. a
 * renewal fee), and the new Ejari.
 *
 * The successor is a DRAFT — renewal writes no journals. Leaving "copy the lines"
 * ticked sends no `lines`, which the backend reads as "carry the predecessor's
 * across" and applies the rent change to; untick it and the grid below is what
 * the new contract charges (a rent change is then typed into the grid).
 */

// Loaded only when the preview carries an index (the feature is on), so the flag-off dialog is unchanged.
const RentalIndexPanel = lazy(() => import("./RentalIndexPanel"));

const field =
    "w-full bg-input border border-border rounded-lg px-3 py-2 text-xs focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none transition-all duration-200";
const label = "block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5";

type Props = {
    open: boolean;
    lease: LeaseDetail;
    chargeTypes: ChargeType[];
    onClose: () => void;
    onRenewed: (successor: LeaseDetail) => void;
};

type Extra = { key: number; chargeTypeId: string; amount: string; vat: boolean };

/** The day after the current term ends — the only start that leaves no gap. */
function dayAfter(iso: string): string {
    const [y, m, d] = iso.slice(0, 10).split("-").map(Number);
    if (!y || !m || !d) return "";
    const next = new Date(y, m - 1, d + 1);
    const pad = (n: number) => String(n).padStart(2, "0");
    return `${next.getFullYear()}-${pad(next.getMonth() + 1)}-${pad(next.getDate())}`;
}

/** Amounts inside translated sentences stay LTR (the VoucherForm convention). */
const bdi = { n: (chunks: React.ReactNode) => <bdi dir="ltr">{chunks}</bdi> };

const num = (s: string): number | null => {
    const n = Number(s);
    return s.trim() !== "" && Number.isFinite(n) ? n : null;
};

/**
 * Break-it round 1 (money) F1/F2: an amount through the shared money parse — the
 * value, or null when blank or refused (0.001, 3 decimals, "1,5"). Null keeps the
 * confirm shut; `moneyError` says why under the field.
 */
const money = (s: string): number | null => {
    const r = parseMoneyInput(s);
    return r.ok ? r.value : null;
};
const moneyError = (s: string) => (s.trim() === "" ? null : moneyInputError(s));

export default function RenewLeaseDialog({ open, lease, chargeTypes, onClose, onRenewed }: Props) {
    const t = useTranslations("Leasing");
    const tr = useTranslations("Renewal");
    const tCommon = useTranslations("Common");
    const tIdx = useTranslations("RentalIndex");
    const locale = useLocale();
    const [contractDate, setContractDate] = useState(todayIso());
    const [startDate, setStartDate] = useState("");
    const [endDate, setEndDate] = useState("");
    // Owner request (2026-09-29): the proposed end follows the start until the user types one.
    const [autoEnd, setAutoEnd] = useState<string | null>(null);
    const [copyLines, setCopyLines] = useState(true);
    const [carryDeposit, setCarryDeposit] = useState(true);
    const [rows, setRows] = useState<LineRow[]>([]);
    /** Review M4: the fee last proposed for each copied bay row, by row key. */
    const proposedBay = useRef<Map<number, number>>(new Map());
    const [mode, setMode] = useState<RentChangeMode>("NONE");
    const [percent, setPercent] = useState("");
    const [amount, setAmount] = useState("");
    const [ejari, setEjari] = useState("");
    const [extras, setExtras] = useState<Extra[]>([]);
    const [preview, setPreview] = useState<RenewalPreview | null>(null);
    const [previewError, setPreviewError] = useState<string | null>(null);
    const [busy, setBusy] = useState(false);
    const [errors, setErrors] = useState<string[]>([]);
    /**
     * forms2 Finding 2: the wizard warns past `CONFIRM_TERM_YEARS` and hard-blocks
     * at `MAX_TERM_YEARS` (`web/src/lib/leaseTerm.ts`); this dialog had neither, so
     * a typo'd end date (`2999-06-01`) reached `LeaseRenewalService.requireSaneTerm`
     * with no warning on the way. `termAck` remembers which start/end pair the
     * operator has already clicked past — changing either date re-arms it.
     */
    const [termAck, setTermAck] = useState<string | null>(null);
    // Rental index: the override reason, the cap the server named when it asked for one (edited-lines mode,
    // where the preview computes no cap), and a counter that re-reads the preview after a DLD result is attached.
    const [indexReason, setIndexReason] = useState("");
    const [serverCap, setServerCap] = useState<string | null>(null);
    const [previewKey, setPreviewKey] = useState(0);

    const skipped = skippedOneOffCharges(lease.lines ?? []);
    const extraTypes = useMemo(
        () => chargeTypes.filter(c => c.active && (c.behaviour === "FEE" || c.behaviour === "DEPOSIT")),
        [chargeTypes],
    );
    const renewalFee = extraTypes.find(c => c.code === "RENEWAL_FEE") ?? extraTypes[0];

    // F15-05: as long as the current term (a year for a year), so "By percent" works as proposed.
    const proposeEnd = (start: string) =>
        lease.startDate && lease.endDate ? sameTermEnd(lease.startDate, lease.endDate, start) : defaultTermEnd(start);

    useEffect(() => {
        if (!open) return;
        const start = dayAfter(lease.endDate);
        setContractDate(todayIso());
        setStartDate(start);
        const proposedEnd = proposeEnd(start);
        setEndDate(proposedEnd);
        setAutoEnd(proposedEnd);
        setCopyLines(true);
        setCarryDeposit(true);
        proposedBay.current = new Map();
        setRows(renewalRows(lease.lines, lease.startDate, { carryDepositForward: true, newStart: start, newEnd: proposedEnd }));
        setMode("NONE");
        setPercent("");
        setAmount("");
        setEjari("");
        setExtras([]);
        setPreview(null);
        setPreviewError(null);
        setErrors([]);
        setTermAck(null);
        setIndexReason("");
        setServerCap(null);
        // eslint-disable-next-line react-hooks/exhaustive-deps -- proposeEnd reads only lease.startDate/endDate, listed
    }, [open, lease.startDate, lease.endDate, lease.lines]);

    // PR #533 review M4: a bay copied from the contract is priced at its day rate over the
    // new term, as the server proposes it, and re-priced when the term changes — until
    // the fee is edited by hand.
    useEffect(() => {
        if (!open || !startDate || !endDate || endDate < startDate) return;
        setRows(prev => prev.map(r => {
            if (!r.parkingSpotId || !r.id) return r;
            const line = (lease.lines ?? []).find(l => l.id === r.id);
            if (!line) return r;
            const was = proposedBay.current.get(r.key);
            if (was !== undefined && was !== r.grossAmount) return r;
            const next = bayRenewalAmount(line, startDate, endDate);
            proposedBay.current.set(r.key, next);
            return next === r.grossAmount ? r : { ...r, grossAmount: next };
        }));
    }, [open, startDate, endDate, lease.lines]);

    // The live preview of the rent change (spec §4a). Only with copied lines: a
    // hand-edited grid carries its own rent.
    useEffect(() => {
        if (!open || !copyLines || !startDate || !endDate || endDate <= startDate) return;
        let live = true;
        const handle = setTimeout(() => {
            leaseApi.renewalPreview(lease.id, {
                startDate, endDate, mode,
                percent: mode === "PERCENT" ? num(percent) : null,
                amount: mode === "AMOUNT" ? money(amount) : null,
                carryDeposit,
            }).then(p => {
                if (!live) return;
                setPreview(p);
                setPreviewError(null);
            }).catch(e => {
                if (!live) return;
                setPreview(null);
                setPreviewError(e instanceof ApiError ? e.message : tr("previewFailed"));
            });
        }, 250);
        return () => {
            live = false;
            clearTimeout(handle);
        };
    }, [open, copyLines, lease.id, startDate, endDate, mode, percent, amount, carryDeposit, tr, previewKey]);

    const { rest } = splitLineErrors(errors);

    const rentChangeReady = mode === "NONE"
        || (mode === "PERCENT" && num(percent) != null)
        || (mode === "AMOUNT" && (money(amount) ?? 0) > 0);
    const extrasReady = extras.every(x => x.chargeTypeId && (money(x.amount) ?? 0) > 0);

    // Same bounds and wording as the create wizard (`LeaseWizard.tsx`) and the
    // backend's `LeaseService.requireSaneTerm`, which the successor's own
    // start/end run through (`LeaseRenewalService.requireSaneTerm`, line 153).
    // Break-it R4 money4 F2: the contract date is the contract's posting date; the
    // server refuses one more than a year ahead (PostingDatePath.LEASE_POST).
    const contractDateTooFar = isBeyondManualPostingWindow(contractDate);
    const termTooLong = !!startDate && !!endDate && endDate > startDate
        && termExceedsYears(startDate, endDate, MAX_TERM_YEARS);
    const termKey = `${startDate}|${endDate}`;
    const termNeedsConfirm = !termTooLong && !!startDate && !!endDate && endDate > startDate
        && termExceedsYears(startDate, endDate, CONFIRM_TERM_YEARS) && termAck !== termKey;

    // The reason field: up front when the plan preview is above the cap; in edited-lines mode once the server asks.
    const reasonCap: string | null = copyLines && preview?.indexAboveCap && preview.indexCapRent != null
        ? wholeAed(preview.indexCapRent) : serverCap;
    const reasonShown = reasonCap !== null;
    const reasonMissing = reasonShown && indexReason.trim() === "";

    const submit = async () => {
        setBusy(true);
        setErrors([]);
        try {
            const additionalLines: LeaseLineInput[] = extras.map(x => ({
                chargeTypeId: x.chargeTypeId, grossAmount: money(x.amount) ?? 0, discountAmount: 0, vatApplicable: x.vat,
            }));
            const successor = await leaseApi.renew(lease.id, {
                contractDate: contractDate || null,
                startDate,
                endDate,
                lines: copyLines ? null : toInputs(rows, { keepPeriods: false }),
                carryDepositForward: carryDeposit,
                rentChange: copyLines && mode !== "NONE"
                    ? { mode, percent: mode === "PERCENT" ? num(percent) : null, newRentAmount: mode === "AMOUNT" ? money(amount) : null }
                    : null,
                ejariNumber: ejari.trim() || null,
                additionalLines: additionalLines.length ? additionalLines : null,
                ...(reasonShown && indexReason.trim() ? { indexOverrideReason: indexReason.trim() } : {}),
            });
            onRenewed(successor);
        } catch (e) {
            const c = codedOf(e);
            if (c.code === "renewal.indexOverrideRequired") {
                const cap = c.args?.cap;
                setServerCap(cap == null ? "" : typeof cap === "number" ? wholeAed(cap) : String(cap));
                setErrors([]);
            } else {
                setErrors(e instanceof ApiError ? [serverText(tCommon, e) || e.message] : [t("renewFailed")]);
            }
        } finally {
            setBusy(false);
        }
    };

    const nameOf = (l: { chargeTypeName: string | null; chargeTypeNameAr?: string | null }) =>
        (locale === "ar" ? l.chargeTypeNameAr : null) || l.chargeTypeName || "";
    const signed = (p: number) => `${p >= 0 ? "+" : ""}${p.toFixed(2)}%`;

    return (
        <LeaseDialog
            open={open}
            title={t("renew")}
            onClose={onClose}
            onConfirm={submit}
            confirmText={t("renew")}
            cancelText={t("cancel")}
            confirmDisabled={!startDate || !endDate || endDate <= startDate || (!copyLines && (!linesAreValid(rows) || !bayRowsAreValid(rows, startDate, endDate)))
                || (copyLines && !rentChangeReady) || !extrasReady || termTooLong || termNeedsConfirm
                || contractDateTooFar || reasonMissing}
            busy={busy}
            confirmTestId="renew-lease-confirm"
            width={copyLines ? "lg" : "xl"}
        >
            <div className="space-y-4">
                {/* 1. Dates */}
                <div className="grid grid-cols-1 md:grid-cols-3 gap-3">
                    <div>
                        <label className={label} htmlFor="renew-contract-date">{t("contractDate")}</label>
                        <input id="renew-contract-date" type="date" className={field} value={contractDate}
                            max={maxManualPostingDateIso()} aria-invalid={contractDateTooFar}
                            onChange={e => setContractDate(e.target.value)} />
                        {contractDateTooFar && (
                            <p role="alert" data-testid="renew-contract-date-too-far" className="text-[11px] font-semibold text-error mt-1">
                                {t("errContractDateTooFar", { max: formatDate(maxManualPostingDateIso()) })}
                            </p>
                        )}
                    </div>
                    <div>
                        <label className={label} htmlFor="renew-start-date">{t("startDate")}</label>
                        <input id="renew-start-date" data-testid="renew-start-date" type="date" className={field}
                            value={startDate} onChange={e => {
                                const next = e.target.value;
                                setStartDate(next);
                                if (!endDate || endDate === autoEnd) {
                                    const proposed = next ? proposeEnd(next) : "";
                                    setEndDate(proposed);
                                    setAutoEnd(proposed);
                                }
                            }} />
                    </div>
                    <div>
                        <label className={label} htmlFor="renew-end-date">{t("endDate")}</label>
                        <input id="renew-end-date" data-testid="renew-end-date" type="date" className={field}
                            value={endDate} onChange={e => { setEndDate(e.target.value); setAutoEnd(null); }} />
                    </div>
                </div>

                {termTooLong && (
                    <p role="alert" data-testid="renew-term-too-long" className="text-[11px] font-semibold text-error">
                        {t("errTermTooLong", { max: MAX_TERM_YEARS })}
                    </p>
                )}
                {termNeedsConfirm && (
                    <span className="inline-flex flex-wrap items-center gap-2 text-[11px] text-warning" role="alert"
                        data-testid="renew-long-term-confirm">
                        <AlertTriangle size={12} /> {t("longTermConfirm", { years: termYears(startDate, endDate) })}
                        <button type="button" data-testid="renew-long-term-continue"
                            onClick={() => setTermAck(termKey)}
                            className="px-2.5 py-1 rounded-md border border-warning/40 font-semibold text-foreground hover:bg-warning/10 cursor-pointer">
                            {t("longTermContinue")}
                        </button>
                    </span>
                )}

                <label className="flex items-center gap-2 text-xs text-foreground">
                    <input type="checkbox" data-testid="renew-copy-lines" checked={copyLines}
                        onChange={e => setCopyLines(e.target.checked)} />
                    {t("copyLines")}
                </label>

                {preview?.indexStatus && (
                    <Suspense fallback={null}>
                        <RentalIndexPanel lease={lease} preview={preview} onAttached={() => setPreviewKey(k => k + 1)} />
                    </Suspense>
                )}

                {/* 2. Rent change, with a live preview */}
                {copyLines && (
                    <div className="border border-border rounded-lg p-3 space-y-2" data-testid="renew-rent-change">
                        <div className={label}>{tr("rentChange")}</div>
                        <div className="flex flex-wrap items-center gap-3 text-xs">
                            {(["NONE", "PERCENT", "AMOUNT"] as RentChangeMode[]).map(m => (
                                <label key={m} className="flex items-center gap-1.5">
                                    <input type="radio" name="renew-rent-mode" data-testid={`renew-mode-${m}`}
                                        checked={mode === m} onChange={() => setMode(m)} />
                                    {tr(`modes.${m}`)}
                                </label>
                            ))}
                            {mode === "PERCENT" && (
                                <span className="inline-flex items-center gap-1">
                                    {/* QA-36: the value hugged the spinner. `field` carries w-full, so it is
                                        dropped here for one fixed width, with % after the box. */}
                                    <input aria-label={tr("percent")} data-testid="renew-percent" type="number" step="0.01" dir="ltr"
                                        className={`${field.replace("w-full ", "")} w-32 text-end`} value={percent} onChange={e => setPercent(e.target.value)} />
                                    <span className="text-xs text-muted">%</span>
                                </span>
                            )}
                            {mode === "AMOUNT" && (
                                <span className="inline-flex flex-col">
                                    <input aria-label={tr("newRent")} data-testid="renew-amount" type="text" inputMode="decimal" dir="ltr"
                                        aria-invalid={moneyError(amount) !== null}
                                        className={`${field} w-36 text-end`} value={amount} onChange={e => setAmount(e.target.value)} />
                                    {moneyError(amount) && <MoneyFieldError error={moneyError(amount)!} />}
                                </span>
                            )}
                        </div>
                        {/* PR #509: a shorter (or longer) term than the rent being renewed is compared on annual rents. */}
                        {preview && preview.annualBaseRent != null && preview.annualNewRent != null && preview.annualChangePercent != null && (
                            <p className="text-xs text-foreground tabular-nums" data-testid="renew-rent-preview" data-annual="true">
                                {tr.rich("rentPreviewAnnual", {
                                    ...bdi,
                                    from: fmtAmount(preview.annualBaseRent),
                                    to: fmtAmount(preview.annualNewRent),
                                    change: signed(preview.annualChangePercent),
                                })}
                            </p>
                        )}
                        {preview && preview.baseRent != null && preview.newRent != null && preview.annualChangePercent == null && (
                            <p className="text-xs text-foreground tabular-nums" data-testid="renew-rent-preview">
                                {tr.rich("rentPreview", {
                                    ...bdi,
                                    from: fmtAmount(preview.baseRent),
                                    to: fmtAmount(preview.newRent),
                                    change: signed(preview.changePercent ?? (preview.baseRent ? ((preview.newRent - preview.baseRent) * 100) / preview.baseRent : 0)),
                                })}
                            </p>
                        )}
                        {preview && (preview.droppedDiscount ?? 0) > 0 && (
                            <p className="text-[11px] text-muted" data-testid="renew-dropped-discount">
                                {tr.rich("droppedDiscount", { amount: fmtAmount(preview.droppedDiscount ?? 0), ...bdi })}
                            </p>
                        )}
                        {preview?.exceedsWarn && preview.warnPercent != null && !preview.indexAboveCap && (
                            <p role="note" data-testid="renew-rent-notice"
                                className="text-[11px] text-warning bg-warning/10 border border-warning/20 rounded-lg px-3 py-2">
                                {tr.rich("aboveNotice", { percent: preview.warnPercent, ...bdi })}
                            </p>
                        )}
                        {previewError && (
                            <p role="alert" data-testid="renew-preview-error" className="text-[11px] font-semibold text-error">{previewError}</p>
                        )}
                        <p className="text-[11px] text-muted">{tr("concessionsDoNotRenew")}</p>
                    </div>
                )}

                {/* Changeset 219: the additional bays the renewal carries over (untick "copy lines" to change them). */}
                {copyLines && (preview?.copiedLines ?? []).some(l => l.parkingSpotNumber) && (
                    <p role="note" data-testid="renew-parking-carried"
                        className="text-[11px] text-muted bg-input/40 border border-border rounded-lg px-3 py-2">
                        {t("additionalParking.carried")}{" "}
                        {(preview?.copiedLines ?? []).filter(l => l.parkingSpotNumber).map((l, i) => (
                            <span key={i}>
                                {i > 0 && ", "}
                                {t("additionalParking.bayLabel", { bay: l.parkingSpotNumber ?? "" })}{" "}
                                <bdi dir="ltr">{formatDate(l.periodStart)} – {formatDate(l.periodEnd)} · {fmtAmount(l.grossAmount)}</bdi>
                            </span>
                        ))}
                    </p>
                )}

                {reasonShown && (
                    <div className="space-y-1.5" data-testid="renew-index-section">
                        <p role="alert" data-testid="renew-index-above"
                            className="text-[11px] text-error bg-error/10 border border-error/20 rounded-lg px-3 py-2">
                            {reasonCap ? tIdx.rich("aboveCap", { cap: reasonCap, ...bdi }) : tIdx("aboveCapNoAmount")}
                        </p>
                        <label className={label} htmlFor="renew-index-reason">{tIdx("reasonLabel")}</label>
                        <textarea id="renew-index-reason" data-testid="renew-index-reason" className={field} rows={3} maxLength={500}
                            value={indexReason} onChange={e => setIndexReason(e.target.value)} />
                        <p className={`text-[11px] ${reasonMissing ? "text-error font-semibold" : "text-muted"}`}>
                            {reasonMissing ? tIdx("reasonNeeded") : tIdx("reasonCount", { n: indexReason.length })}
                        </p>
                    </div>
                )}

                {/* 3. Deposit */}
                <label className="flex items-center gap-2 text-xs text-foreground">
                    <input type="checkbox" data-testid="renew-carry-deposit" checked={carryDeposit}
                        onChange={e => {
                            // Last year's deposit line leaves the grid while the
                            // deposit is carried forward, and comes back when it
                            // is not — sending both would charge it twice (I2).
                            const carry = e.target.checked;
                            setCarryDeposit(carry);
                            setRows(prev => withCarriedDeposit(prev, lease.lines, lease.startDate, carry));
                        }} />
                    {t("carryDepositForward")}
                </label>

                {/* 4. Lines: the one-offs not copied */}
                {skipped.length > 0 && (
                    <p role="note" data-testid="renew-skipped-one-offs"
                        className="text-[11px] text-muted bg-input/40 border border-border rounded-lg px-3 py-2">
                        {tr("notCopied")}{" "}
                        {skipped.map((l, i) => (
                            <span key={l.id}>
                                {i > 0 && ", "}
                                {nameOf(l)} <bdi dir="ltr">{fmtAmount(l.netAmount)}</bdi>
                            </span>
                        ))}
                    </p>
                )}

                {!copyLines && (
                    <LeaseLinesGrid lines={rows} chargeTypes={chargeTypes} propertyId={lease.propertyId} editable
                        onChange={setRows} errors={errors} rentVat={!!lease.rentVatApplicable} />
                )}
                {/* Changeset 219: last term's additional bays, proposed for the new term and editable here. */}
                {!copyLines && (
                    <AdditionalParkingSection rows={rows} chargeTypes={chargeTypes} propertyId={lease.propertyId}
                        startDate={startDate} endDate={endDate} onChange={setRows} />
                )}

                {/* 5. Additional charges (spec §4d) */}
                <div className="space-y-2" data-testid="renew-extras">
                    <div className={label}>{tr("additionalCharges")}</div>
                    {extras.map((x, i) => (
                        <div key={x.key} className="grid grid-cols-[1.4fr_1fr_auto_auto] gap-2 items-center" data-testid="renew-extra-row">
                            <select aria-label={tr("chargeType")} data-testid={`renew-extra-type-${i}`} className={field}
                                value={x.chargeTypeId}
                                onChange={e => {
                                    const ct = extraTypes.find(c => c.id === e.target.value);
                                    setExtras(prev => prev.map(p => p.key === x.key
                                        ? { ...p, chargeTypeId: e.target.value, vat: !!ct?.vatApplicableDefault } : p));
                                }}>
                                {extraTypes.map(c => (
                                    <option key={c.id} value={c.id}>{(locale === "ar" ? c.nameAr : null) || c.nameEn}</option>
                                ))}
                            </select>
                            <span className="inline-flex flex-col">
                                <input aria-label={tr("amount")} data-testid={`renew-extra-amount-${i}`} type="text" inputMode="decimal" dir="ltr"
                                    aria-invalid={moneyError(x.amount) !== null}
                                    className={`${field} text-end`} value={x.amount}
                                    onChange={e => setExtras(prev => prev.map(p => p.key === x.key ? { ...p, amount: e.target.value } : p))} />
                                {moneyError(x.amount) && <MoneyFieldError error={moneyError(x.amount)!} />}
                            </span>
                            <label className="flex items-center gap-1 text-[11px] text-muted">
                                <input type="checkbox" checked={x.vat}
                                    onChange={e => setExtras(prev => prev.map(p => p.key === x.key ? { ...p, vat: e.target.checked } : p))} />
                                {tr("vat")}
                            </label>
                            <button type="button" aria-label={tr("removeCharge")}
                                onClick={() => setExtras(prev => prev.filter(p => p.key !== x.key))}
                                className="p-2 rounded-lg text-muted hover:text-error hover:bg-input cursor-pointer">
                                <Trash2 size={13} />
                            </button>
                        </div>
                    ))}
                    {renewalFee && (
                        <button type="button" data-testid="renew-add-charge"
                            onClick={() => setExtras(prev => [...prev, {
                                key: prev.reduce((m, p) => Math.max(m, p.key), 0) + 1,
                                chargeTypeId: renewalFee.id, amount: "", vat: !!renewalFee.vatApplicableDefault,
                            }])}
                            className="inline-flex items-center gap-1.5 px-2.5 py-1 rounded-lg text-[11px] font-semibold border border-border hover:bg-input/40 cursor-pointer">
                            <Plus size={12} /> {tr("addCharge")}
                        </button>
                    )}
                </div>

                {/* 6. Ejari */}
                <div>
                    <label className={label} htmlFor="renew-ejari">{tr("ejari")}</label>
                    <input id="renew-ejari" data-testid="renew-ejari" className={field} value={ejari}
                        placeholder={tr("ejariPlaceholder")} onChange={e => setEjari(e.target.value)} />
                </div>

                {rest.length > 0 && (
                    <ul className="text-[11px] text-error space-y-1" data-testid="renew-errors">
                        {rest.map((e, i) => (
                            <li key={i}>{e}</li>
                        ))}
                    </ul>
                )}
            </div>
        </LeaseDialog>
    );
}
