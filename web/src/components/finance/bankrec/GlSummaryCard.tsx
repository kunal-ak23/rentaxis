"use client";

import { useCallback, useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { CheckCircle2, Scale } from "lucide-react";
import { bankRecApi, dmy, type GlSummary, type RecItem } from "@/lib/api/bankRec";
import { Money } from "./Money";
import { serverText } from "./serverText";
import { field, label, panel, small, td, th } from "./styles";

/**
 * "Bank GL balance vs statement balance" (client gap note 5 Dec 2026): live as of a
 * day (the last statement line's by default), without starting a reconciliation.
 * The difference is statement − GL; the unmatched statement lines and book items
 * beneath it are what makes it up, and whatever they do not explain is shown apart.
 */
export function GlSummaryCard({ bankAccountId, refreshKey }: { bankAccountId: string; refreshKey?: number }) {
    const t = useTranslations("BankRec");
    const [asOf, setAsOf] = useState("");
    const [g, setG] = useState<GlSummary | null>(null);
    const [error, setError] = useState<string | null>(null);
    const [open, setOpen] = useState(false);

    const load = useCallback(async () => {
        setError(null);
        try {
            const r = await bankRecApi.glSummary(bankAccountId, asOf ? { asOf } : {});
            // A server without the endpoint (or a reply of another shape) shows nothing rather than breaking the page.
            setG(r && Array.isArray(r.unmatchedLines) && Array.isArray(r.unmatchedBookItems) ? r : null);
        } catch (err) {
            setError(serverText(t, err));
        }
    }, [bankAccountId, asOf, t]);

    useEffect(() => { load(); }, [load, refreshKey]);

    const unexplained = g?.unexplained ?? null;
    const zero = g?.difference != null && Math.round(g.difference * 100) === 0;
    return (
        <section className={`${panel} p-3 space-y-3`} data-testid="gl-summary">
            <div className="flex flex-wrap items-end justify-between gap-2">
                <h2 className="text-sm font-bold flex items-center gap-2"><Scale size={14} />{t("glTitle")}</h2>
                <label className="text-xs"><span className={`${label} block mb-1`}>{t("glAsOf")}</span>
                    <input type="date" className={field} value={asOf || g?.asOf || ""} data-testid="gl-as-of"
                           onChange={e => setAsOf(e.target.value)} /></label>
            </div>
            {error && <div role="alert" className="text-xs text-error bg-error/10 rounded-lg px-3 py-2">{error}</div>}
            {g && (
                <>
                    <div className="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-2">
                        <Figure k="glStatementBalance" v={g.statementBalance} testId="gl-statement" />
                        <Figure k="glBalance" v={g.glBalance} testId="gl-gl" />
                        <Figure k="glDifference" v={g.difference} testId="gl-difference" strong tone={g.difference == null ? "" : zero ? "ok" : "bad"} />
                        <Figure k="glUnmatchedLines" v={g.unmatchedLinesTotal} testId="gl-unmatched-lines" note={t("itemCount", { count: g.unmatchedLines.length })} />
                        <Figure k="glUnmatchedBook" v={g.unmatchedBookTotal} testId="gl-unmatched-book" note={t("itemCount", { count: g.unmatchedBookItems.length })} />
                        <Figure k="glUnexplained" v={unexplained} testId="gl-unexplained" tone={unexplained != null && Math.round(unexplained * 100) !== 0 ? "bad" : ""} />
                    </div>
                    <div className="flex flex-wrap items-center gap-3 text-xs text-muted">
                        <span>{t("glFrom", { date: dmy(g.from) })}</span>
                        {g.statementBalance == null && <span className="text-warning">{t("glNoBalance")}</span>}
                        {zero && g.unmatchedLines.length === 0 && g.unmatchedBookItems.length === 0 && (
                            <span className="text-success flex items-center gap-1" data-testid="gl-agrees"><CheckCircle2 size={12} />{t("glAgrees")}</span>
                        )}
                        {!zero && unexplained != null && Math.round(unexplained * 100) === 0 && (
                            <span data-testid="gl-explained">{t("glExplained")}</span>
                        )}
                        {(g.unmatchedLines.length > 0 || g.unmatchedBookItems.length > 0) && (
                            <button type="button" className={small} data-testid="gl-toggle-items" onClick={() => setOpen(o => !o)}>
                                {open ? t("glHideItems") : t("glShowItems")}
                            </button>
                        )}
                    </div>
                    {open && (
                        <div className="grid grid-cols-1 lg:grid-cols-2 gap-3">
                            <Items title={t("glUnmatchedLines")} items={g.unmatchedLines} testId="gl-lines" />
                            <Items title={t("glUnmatchedBook")} items={g.unmatchedBookItems} testId="gl-book" />
                        </div>
                    )}
                </>
            )}
        </section>
    );
}

function Figure({ k, v, testId, strong, tone, note }: {
    k: string; v: number | null; testId: string; strong?: boolean; tone?: "ok" | "bad" | ""; note?: string;
}) {
    const t = useTranslations("BankRec");
    const bg = tone === "bad" ? "bg-error/10" : tone === "ok" ? "bg-success/10" : "bg-input";
    return (
        <div className={`rounded-lg px-3 py-2 ${bg}`}>
            <span className={`${label} block`}>{t(k)}</span>
            <Money v={v} strong={strong} testId={testId} />
            {note && <span className="block text-[10px] text-muted">{note}</span>}
        </div>
    );
}

function Items({ title, items, testId }: { title: string; items: RecItem[]; testId: string }) {
    const t = useTranslations("BankRec");
    return (
        <div className="overflow-x-auto" data-testid={testId}>
            <div className={`${label} mb-1`}>{title}</div>
            {items.length === 0 ? <p className="text-xs text-muted">{t("noItems")}</p> : (
                <table className="w-full">
                    <thead className="bg-input"><tr>
                        <th className={th}>{t("date")}</th><th className={th}>{t("docNumber")}</th><th className={th}>{t("narration")}</th>
                        <th className={th}>{t("chequeNo")}</th><th className={`${th} text-end`}>{t("amount")}</th>
                    </tr></thead>
                    <tbody className="divide-y divide-border">
                        {items.map(i => (
                            <tr key={`${i.kind}-${i.id}`} data-testid={`gl-item-${i.id}`}>
                                <td className={td}><bdi dir="ltr">{dmy(i.date)}</bdi></td>
                                <td className={td}>{i.kind === "OPENING" ? t("openingItem") : i.document ?? ""}</td>
                                <td className={td}>{i.narration ?? ""}</td>
                                <td className={td}>{i.chequeNo ?? ""}</td>
                                <td className={`${td} text-end`}><Money v={i.amount} /></td>
                            </tr>
                        ))}
                    </tbody>
                </table>
            )}
        </div>
    );
}
