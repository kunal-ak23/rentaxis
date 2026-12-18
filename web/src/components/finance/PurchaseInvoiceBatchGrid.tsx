"use client";

import { Fragment, useEffect, useMemo, useState } from "react";
import { useTranslations } from "next-intl";
import { CheckCircle, Copy, Loader2, Plus, Send, ShieldCheck, Trash2 } from "lucide-react";
import { Link } from "@/i18n/routing";
import AccountPicker from "@/components/finance/AccountPicker";
import { useNameLookup } from "@/components/finance/useNameLookup";
import { LoadErrorBanner } from "@/components/ui/LoadErrorBanner";
import { MoneyFieldError } from "@/components/ui/NumberInput";
import { serverText } from "@/components/finance/bankrec/serverText";
import { ApiError } from "@/lib/api/facilities";
import { fmtAmount } from "@/lib/api/ledger";
import { vatOf, voucherApi } from "@/lib/api/vouchers";
import { businessTodayIso } from "@/lib/businessDate";
import { moneyInputError, parseMoneyInput, round2 } from "@/lib/money";
import { ALLOWED_VAT_RATES, ATTACHMENT_ACCEPT, attachmentRefusal, lineAccountTypes } from "@/lib/voucherRules";
import {
    MAX_BATCH_ROWS,
    defaultExpenseFor,
    purchaseInvoiceBatchApi,
    type BatchRowError,
    type BatchRowInput,
    type PostedInvoice,
} from "@/lib/api/purchaseInvoiceBatch";

/**
 * Batch purchase invoices: many supplier invoices typed on one grid and posted
 * together, each becoming its own purchase invoice (PISR) with one line.
 *
 * The header vendor fills every row's vendor (one supplier's stack of bills);
 * each row keeps its own vendor cell, so a mixed stack works too. A row's
 * expense account starts on its vendor's default (changeset 229), resolved for
 * the row's property, until the user picks one. Validate asks the server for
 * every row's problems at once and shows them under their rows; Post all posts
 * every row or none. An attachment chosen on a row is uploaded to its invoice
 * once the batch has posted.
 */

/** The property cell's value for "Common" (spread equally over chosen properties); never sent as an id. */
const COMMON = "__common__";

type VendorRow = { id: string; nameEn: string; nameAr: string | null; active: boolean; trn?: string | null };

type GridRow = {
    key: string;
    vendorId: string;
    invoiceNumber: string;
    invoiceDate: string;
    /** Blank: the invoice date. */
    glDate: string;
    /** A property id, {@link COMMON}, or blank. */
    property: string;
    commonIds: string[];
    accountId: string | null;
    /** Picked by hand: the vendor's default no longer replaces it. */
    accountTouched: boolean;
    net: string;
    vatRate: string;
    description: string;
    file: File | null;
};

let rowSeq = 0;
const newRow = (vendorId = "", invoiceDate = ""): GridRow => ({
    key: `r${++rowSeq}`,
    vendorId,
    invoiceNumber: "",
    invoiceDate,
    glDate: "",
    property: "",
    commonIds: [],
    accountId: null,
    accountTouched: false,
    net: "",
    vatRate: "0",
    description: "",
    file: null,
});

function moneyOf(s: string): number | null {
    const r = parseMoneyInput(s);
    return r.ok ? r.value ?? null : null;
}

/** The request row for one grid row. */
export function toInput(r: GridRow): BatchRowInput {
    const common = r.property === COMMON;
    return {
        vendorId: r.vendorId || null,
        invoiceNumber: r.invoiceNumber,
        invoiceDate: r.invoiceDate || null,
        glDate: r.glDate || null,
        propertyId: !common && r.property ? r.property : null,
        commonPropertyIds: common ? r.commonIds : null,
        accountId: r.accountId,
        net: moneyOf(r.net),
        vatRate: Number(r.vatRate) || 0,
        description: r.description.trim() || null,
    };
}

const field =
    "w-full bg-input border border-border rounded-lg px-2 py-1.5 text-xs text-foreground focus:ring-2 focus:ring-primary/20 focus:border-primary focus:outline-none disabled:opacity-60 aria-[invalid=true]:border-error";
const th = "text-start px-2 py-2 text-[10px] font-semibold text-muted uppercase tracking-wider whitespace-nowrap";
const td = "px-2 py-1.5 align-top text-xs";

export default function PurchaseInvoiceBatchGrid() {
    const t = useTranslations("PurchaseBatch");
    const tv = useTranslations("Vouchers");
    const tCommon = useTranslations("Common");
    const properties = useNameLookup("properties");

    const [vendors, setVendors] = useState<VendorRow[]>([]);
    const [loadError, setLoadError] = useState<string | null>(null);
    const [headerVendor, setHeaderVendor] = useState("");
    const [rows, setRows] = useState<GridRow[]>(() => [newRow("", businessTodayIso())]);
    const [errors, setErrors] = useState<BatchRowError[] | null>(null);
    const [busy, setBusy] = useState<"validate" | "post" | null>(null);
    const [banner, setBanner] = useState<string | null>(null);
    const [posted, setPosted] = useState<PostedInvoice[] | null>(null);
    const [uploadFailures, setUploadFailures] = useState<number[]>([]);

    useEffect(() => {
        let alive = true;
        fetch("/api/proxy/v1/vendors")
            .then(res => {
                if (!res.ok) throw new Error(String(res.status));
                return res.json();
            })
            .then((list: VendorRow[]) => alive && setVendors(Array.isArray(list) ? list : []))
            .catch(() => alive && setLoadError(tCommon("loadFailed")));
        return () => {
            alive = false;
        };
    }, [tCommon]);

    const activeVendors = useMemo(() => vendors.filter(v => v.active), [vendors]);
    const vendorName = (id: string) => vendors.find(v => v.id === id)?.nameEn ?? "";

    /** Rows' account from their vendor's default, for each row the user has not picked one on. */
    const prefill = (targets: GridRow[]) => {
        const byVendor = new Map<string, GridRow[]>();
        for (const r of targets) {
            if (!r.vendorId || r.accountTouched) continue;
            byVendor.set(r.vendorId, [...(byVendor.get(r.vendorId) ?? []), r]);
        }
        byVendor.forEach((list, vendorId) => {
            defaultExpenseFor(vendorId, list.map(r => ({
                key: r.key,
                propertyId: r.property && r.property !== COMMON ? r.property : null,
                common: r.property === COMMON,
            }))).then(fills => {
                setRows(rs => rs.map(r => {
                    const asked = list.find(x => x.key === r.key);
                    // Only if the row still has the vendor and place it was asked for, and no hand-picked account.
                    if (!asked || r.accountTouched || r.vendorId !== vendorId || r.property !== asked.property) return r;
                    return { ...r, accountId: fills[r.key] ?? null };
                }));
            });
        });
    };

    /** `refill`: the vendor or the property changed, so the default account is looked up again. */
    const update = (key: string, patch: Partial<GridRow>, refill = false) => {
        setErrors(null);
        setRows(rs => rs.map(r => (r.key === key ? { ...r, ...patch } : r)));
        const current = rows.find(r => r.key === key);
        if (refill && current) prefill([{ ...current, ...patch }]);
    };

    const applyHeaderVendor = (vendorId: string) => {
        setHeaderVendor(vendorId);
        if (!vendorId) return;
        setErrors(null);
        setRows(rs => rs.map(r => ({ ...r, vendorId })));
        prefill(rows.map(r => ({ ...r, vendorId })));
    };

    const addRow = () => {
        if (rows.length >= MAX_BATCH_ROWS) return;
        const last = rows[rows.length - 1];
        const r = newRow(headerVendor || last?.vendorId || "", last?.invoiceDate || businessTodayIso());
        r.property = last && last.property !== COMMON ? last.property : "";
        setRows(rs => [...rs, r]);
        prefill([r]);
    };

    const duplicateRow = (key: string) => {
        if (rows.length >= MAX_BATCH_ROWS) return;
        setErrors(null);
        setRows(rs => {
            const i = rs.findIndex(r => r.key === key);
            if (i < 0) return rs;
            // The supplier's number is what makes an invoice; a copy starts without one and without the file.
            const copy: GridRow = { ...rs[i], key: `r${++rowSeq}`, invoiceNumber: "", file: null };
            return [...rs.slice(0, i + 1), copy, ...rs.slice(i + 1)];
        });
    };

    const removeRow = (key: string) => {
        setErrors(null);
        setRows(rs => (rs.length > 1 ? rs.filter(r => r.key !== key) : rs));
    };

    const totals = useMemo(() => {
        let net = 0;
        let vat = 0;
        for (const r of rows) {
            const n = moneyOf(r.net) ?? 0;
            net += n;
            vat += vatOf(n, Number(r.vatRate) || 0);
        }
        return { net: round2(net), vat: round2(vat), gross: round2(net + vat) };
    }, [rows]);

    const errorsOf = (i: number) => (errors ?? []).filter(e => e.row === i);
    const invalid = (i: number, f: string) => errorsOf(i).some(e => e.field === f);
    const errorText = (e: BatchRowError) => serverText(tCommon, e);

    const run = async (mode: "validate" | "post") => {
        setBusy(mode);
        setBanner(null);
        setUploadFailures([]);
        try {
            const input = rows.map(toInput);
            const res = mode === "validate"
                ? await purchaseInvoiceBatchApi.validate(input)
                : await purchaseInvoiceBatchApi.post(input);
            setErrors(res.errors);
            if (mode === "post" && res.valid && res.posted.length) {
                const failed: number[] = [];
                for (const p of res.posted) {
                    const file = rows[p.row]?.file;
                    if (!file) continue;
                    try {
                        await voucherApi.attachments.upload(p.voucherId, file.name, file);
                    } catch {
                        failed.push(p.row);
                    }
                }
                setUploadFailures(failed);
                setPosted(res.posted);
            }
        } catch (e) {
            setBanner(e instanceof ApiError ? serverText(tCommon, e) : tCommon("loadFailed"));
        } finally {
            setBusy(null);
        }
    };

    if (posted) {
        return (
            <div className="bg-surface rounded-xl border border-border p-6" data-testid="batch-posted">
                <div className="flex items-center gap-2 mb-4 text-success">
                    <CheckCircle size={18} />
                    <h2 className="text-sm font-bold">{t("postedTitle", { count: posted.length })}</h2>
                </div>
                {uploadFailures.length > 0 && (
                    <p className="text-xs text-warning mb-3" data-testid="batch-upload-failures">
                        {t("uploadFailed", { rows: uploadFailures.map(i => i + 1).join(", ") })}
                    </p>
                )}
                <ul className="divide-y divide-border text-xs mb-4">
                    {posted.map(p => (
                        <li key={p.voucherId} className="py-2 flex items-center justify-between gap-4">
                            <span>
                                {t("rowN", { n: p.row + 1 })} · {vendorName(rows[p.row]?.vendorId ?? "")} · {rows[p.row]?.invoiceNumber}
                            </span>
                            <Link
                                href={`/dashboard/finance/vouchers/purchase-invoice?id=${p.voucherId}`}
                                className="text-primary font-semibold tabular-nums"
                                dir="ltr"
                            >
                                {p.voucherNumber} · {fmtAmount(p.gross)}
                            </Link>
                        </li>
                    ))}
                </ul>
                <div className="flex gap-3">
                    <button
                        type="button"
                        data-testid="batch-new"
                        onClick={() => {
                            setPosted(null);
                            setErrors(null);
                            setHeaderVendor("");
                            setRows([newRow("", businessTodayIso())]);
                        }}
                        className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-bold cursor-pointer"
                    >
                        {t("newBatch")}
                    </button>
                    <Link href="/dashboard/finance/vouchers" className="border border-border px-4 py-2 rounded-lg text-xs font-bold">
                        {t("backToList")}
                    </Link>
                </div>
            </div>
        );
    }

    const errorCount = errors?.length ?? 0;

    return (
        <div>
            {loadError && <LoadErrorBanner message={loadError} />}
            {banner && (
                <div role="alert" data-testid="batch-banner" className="mb-4 rounded-lg border border-error/30 bg-error/10 px-4 py-3 text-xs text-error">
                    {banner}
                </div>
            )}

            <div className="flex flex-wrap items-end gap-4 mb-4">
                <div className="w-72">
                    <label htmlFor="batch-header-vendor" className="block text-[10px] font-semibold text-muted uppercase tracking-wider mb-1.5">
                        {t("headerVendor")}
                    </label>
                    <select
                        id="batch-header-vendor"
                        data-testid="batch-header-vendor"
                        className={field}
                        value={headerVendor}
                        onChange={e => applyHeaderVendor(e.target.value)}
                    >
                        <option value="">{t("headerVendorNone")}</option>
                        {activeVendors.map(v => (
                            <option key={v.id} value={v.id}>{v.nameEn}</option>
                        ))}
                    </select>
                    <p className="text-[10px] text-muted mt-1">{t("headerVendorHint")}</p>
                </div>
                {errors && (
                    <p
                        data-testid="batch-status"
                        role="status"
                        className={`text-xs font-semibold ${errorCount ? "text-error" : "text-success"}`}
                    >
                        {errorCount ? t("problems", { count: errorCount }) : t("allValid", { count: rows.length })}
                    </p>
                )}
            </div>

            <div className="bg-surface rounded-xl border border-border overflow-x-auto">
                <table className="w-full min-w-[1400px]" data-testid="batch-grid">
                    <thead className="bg-input/50 border-b border-border">
                        <tr>
                            <th className={th}>#</th>
                            <th className={th}>{tv("vendor")}</th>
                            <th className={th}>{t("invoiceNumber")}</th>
                            <th className={th}>{t("invoiceDate")}</th>
                            <th className={th}>{t("glDate")}</th>
                            <th className={th}>{tv("property")}</th>
                            <th className={`${th} min-w-[220px]`}>{t("expenseAccount")}</th>
                            <th className={`${th} text-end`}>{t("net")}</th>
                            <th className={`${th} text-end`}>{tv("vatRate")}</th>
                            <th className={`${th} text-end`}>{tv("vatAmount")}</th>
                            <th className={`${th} text-end`}>{t("gross")}</th>
                            <th className={th}>{tv("description")}</th>
                            <th className={th}>{t("attachment")}</th>
                            <th className={th} />
                        </tr>
                    </thead>
                    <tbody className="divide-y divide-border">
                        {rows.map((r, i) => {
                            const net = moneyOf(r.net) ?? 0;
                            const vat = vatOf(net, Number(r.vatRate) || 0);
                            const netError = r.net.trim() === "" ? null : moneyInputError(r.net);
                            const rowErrors = errorsOf(i);
                            const fileRefusal = r.file ? attachmentRefusal(r.file, 0) : null;
                            return (
                                <Fragment key={r.key}>
                                    <tr data-testid={`batch-row-${i}`} className={rowErrors.length ? "bg-error/5" : undefined}>
                                        <td className={`${td} text-muted tabular-nums`}>{i + 1}</td>
                                        <td className={td}>
                                            <select
                                                data-testid={`batch-vendor-${i}`}
                                                aria-label={tv("vendor")}
                                                aria-invalid={invalid(i, "vendorId")}
                                                className={`${field} w-44`}
                                                value={r.vendorId}
                                                onChange={e => update(r.key, { vendorId: e.target.value }, true)}
                                            >
                                                <option value="">{tv("selectVendor")}</option>
                                                {vendors.filter(v => v.active || v.id === r.vendorId).map(v => (
                                                    <option key={v.id} value={v.id}>{v.nameEn}</option>
                                                ))}
                                            </select>
                                        </td>
                                        <td className={td}>
                                            <input
                                                data-testid={`batch-invoice-${i}`}
                                                aria-label={t("invoiceNumber")}
                                                aria-invalid={invalid(i, "invoiceNumber")}
                                                dir="ltr"
                                                className={`${field} w-32`}
                                                value={r.invoiceNumber}
                                                onChange={e => update(r.key, { invoiceNumber: e.target.value })}
                                            />
                                        </td>
                                        <td className={td}>
                                            <input
                                                type="date"
                                                data-testid={`batch-invoice-date-${i}`}
                                                aria-label={t("invoiceDate")}
                                                aria-invalid={invalid(i, "invoiceDate")}
                                                className={`${field} w-36`}
                                                max={businessTodayIso()}
                                                value={r.invoiceDate}
                                                onChange={e => update(r.key, { invoiceDate: e.target.value })}
                                            />
                                        </td>
                                        <td className={td}>
                                            <input
                                                type="date"
                                                data-testid={`batch-gl-date-${i}`}
                                                aria-label={t("glDate")}
                                                aria-invalid={invalid(i, "glDate")}
                                                title={t("glDateHint")}
                                                className={`${field} w-36`}
                                                max={businessTodayIso()}
                                                value={r.glDate}
                                                onChange={e => update(r.key, { glDate: e.target.value })}
                                            />
                                        </td>
                                        <td className={td}>
                                            <select
                                                data-testid={`batch-property-${i}`}
                                                aria-label={tv("property")}
                                                aria-invalid={invalid(i, "propertyId")}
                                                className={`${field} w-40`}
                                                value={r.property}
                                                onChange={e => update(r.key, { property: e.target.value }, true)}
                                            >
                                                <option value="">{t("chooseProperty")}</option>
                                                <option value={COMMON}>{tv("commonSplit")}</option>
                                                {properties.options.map(p => (
                                                    <option key={p.id} value={p.id}>{p.label}</option>
                                                ))}
                                            </select>
                                            {r.property === COMMON && (
                                                <fieldset className="mt-1 max-h-28 overflow-auto rounded border border-border p-1" data-testid={`batch-common-${i}`}>
                                                    <legend className="sr-only">{t("commonProperties")}</legend>
                                                    {properties.options.map(p => (
                                                        <label key={p.id} className="flex items-center gap-1.5 text-[11px] py-0.5">
                                                            <input
                                                                type="checkbox"
                                                                checked={r.commonIds.includes(p.id)}
                                                                onChange={e => update(r.key, {
                                                                    commonIds: e.target.checked
                                                                        ? [...r.commonIds, p.id]
                                                                        : r.commonIds.filter(x => x !== p.id),
                                                                })}
                                                            />
                                                            {p.label}
                                                        </label>
                                                    ))}
                                                </fieldset>
                                            )}
                                        </td>
                                        <td className={td} data-testid={`batch-account-${i}`}>
                                            <div className={invalid(i, "accountId") ? "rounded-lg ring-1 ring-error" : undefined}>
                                            <AccountPicker
                                                value={r.accountId}
                                                onChange={id => update(r.key, { accountId: id, accountTouched: true })}
                                                accountTypes={lineAccountTypes("PISR")}
                                                propertyId={r.property && r.property !== COMMON ? r.property : null}
                                                placeholder={t("expenseAccount")}
                                            />
                                            </div>
                                        </td>
                                        <td className={`${td} text-end`}>
                                            <input
                                                data-testid={`batch-net-${i}`}
                                                aria-label={t("net")}
                                                aria-invalid={invalid(i, "net") || netError !== null}
                                                inputMode="decimal"
                                                dir="ltr"
                                                className={`${field} w-28 text-end tabular-nums`}
                                                value={r.net}
                                                onChange={e => update(r.key, { net: e.target.value })}
                                            />
                                            {netError && <MoneyFieldError error={netError} />}
                                        </td>
                                        <td className={`${td} text-end`}>
                                            <select
                                                data-testid={`batch-vat-rate-${i}`}
                                                aria-label={tv("vatRate")}
                                                aria-invalid={invalid(i, "vatRate") || invalid(i, "vatAmount")}
                                                className={`${field} w-20`}
                                                value={r.vatRate}
                                                onChange={e => update(r.key, { vatRate: e.target.value })}
                                            >
                                                {ALLOWED_VAT_RATES.map(rate => (
                                                    <option key={rate} value={String(rate)}>{rate}%</option>
                                                ))}
                                            </select>
                                        </td>
                                        <td className={`${td} text-end tabular-nums text-muted`} data-testid={`batch-vat-${i}`}>
                                            {fmtAmount(vat)}
                                        </td>
                                        <td className={`${td} text-end tabular-nums font-semibold`} data-testid={`batch-gross-${i}`}>
                                            {fmtAmount(round2(net + vat))}
                                        </td>
                                        <td className={td}>
                                            <input
                                                data-testid={`batch-description-${i}`}
                                                aria-label={tv("description")}
                                                className={`${field} w-40`}
                                                value={r.description}
                                                onChange={e => update(r.key, { description: e.target.value })}
                                            />
                                        </td>
                                        <td className={td}>
                                            <input
                                                type="file"
                                                accept={ATTACHMENT_ACCEPT}
                                                data-testid={`batch-file-${i}`}
                                                aria-label={t("attachment")}
                                                className="text-[10px] w-36"
                                                onChange={e => update(r.key, { file: e.target.files?.[0] ?? null })}
                                            />
                                            {fileRefusal && (
                                                <span className="block text-[10px] text-error">{tv(fileRefusal)}</span>
                                            )}
                                        </td>
                                        <td className={`${td} whitespace-nowrap`}>
                                            <button
                                                type="button"
                                                data-testid={`batch-duplicate-${i}`}
                                                aria-label={t("duplicateRow")}
                                                title={t("duplicateRow")}
                                                disabled={rows.length >= MAX_BATCH_ROWS}
                                                onClick={() => duplicateRow(r.key)}
                                                className="p-1.5 text-muted hover:text-primary disabled:opacity-30 cursor-pointer"
                                            >
                                                <Copy size={14} />
                                            </button>
                                            <button
                                                type="button"
                                                data-testid={`batch-remove-${i}`}
                                                aria-label={t("removeRow")}
                                                title={t("removeRow")}
                                                disabled={rows.length === 1}
                                                onClick={() => removeRow(r.key)}
                                                className="p-1.5 text-muted hover:text-error disabled:opacity-30 cursor-pointer"
                                            >
                                                <Trash2 size={14} />
                                            </button>
                                        </td>
                                    </tr>
                                    {rowErrors.length > 0 && (
                                        <tr data-testid={`batch-row-errors-${i}`} className="bg-error/5">
                                            <td />
                                            <td colSpan={13} className="px-2 pb-2">
                                                <ul className="list-disc ps-4 text-[11px] text-error space-y-0.5">
                                                    {rowErrors.map((e, k) => (
                                                        <li key={k}>{errorText(e)}</li>
                                                    ))}
                                                </ul>
                                            </td>
                                        </tr>
                                    )}
                                </Fragment>
                            );
                        })}
                    </tbody>
                    <tfoot className="border-t border-border bg-input/30">
                        <tr data-testid="batch-totals">
                            <td className={td} colSpan={7}>
                                <span className="text-muted">{t("rowsCount", { count: rows.length, max: MAX_BATCH_ROWS })}</span>
                            </td>
                            <td className={`${td} text-end tabular-nums font-semibold`} data-testid="batch-total-net">{fmtAmount(totals.net)}</td>
                            <td />
                            <td className={`${td} text-end tabular-nums font-semibold`} data-testid="batch-total-vat">{fmtAmount(totals.vat)}</td>
                            <td className={`${td} text-end tabular-nums font-bold`} data-testid="batch-total-gross">{fmtAmount(totals.gross)}</td>
                            <td colSpan={3} />
                        </tr>
                    </tfoot>
                </table>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-3 mt-4">
                <button
                    type="button"
                    data-testid="batch-add-row"
                    onClick={addRow}
                    disabled={rows.length >= MAX_BATCH_ROWS}
                    className="border border-border px-3 py-2 rounded-lg text-xs font-bold flex items-center gap-2 cursor-pointer disabled:opacity-40"
                >
                    <Plus size={14} />
                    {t("addRow")}
                </button>
                <div className="flex items-center gap-3">
                    <button
                        type="button"
                        data-testid="batch-validate"
                        onClick={() => run("validate")}
                        disabled={busy !== null}
                        className="border border-border px-4 py-2 rounded-lg text-xs font-bold flex items-center gap-2 cursor-pointer disabled:opacity-40"
                    >
                        {busy === "validate" ? <Loader2 size={14} className="animate-spin" /> : <ShieldCheck size={14} />}
                        {t("validate")}
                    </button>
                    <button
                        type="button"
                        data-testid="batch-post"
                        onClick={() => run("post")}
                        disabled={busy !== null}
                        className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-bold flex items-center gap-2 cursor-pointer disabled:opacity-40"
                    >
                        {busy === "post" ? <Loader2 size={14} className="animate-spin" /> : <Send size={14} />}
                        {t("postAll", { count: rows.length })}
                    </button>
                </div>
            </div>
            <p className="text-[10px] text-muted mt-2 text-end">{t("allOrNothing")}</p>
        </div>
    );
}
