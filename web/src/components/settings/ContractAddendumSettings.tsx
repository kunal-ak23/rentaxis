"use client";
import { useEffect, useState } from "react";
import { useTranslations } from "next-intl";
import { ArrowDown, ArrowUp, Plus, Trash2 } from "lucide-react";

export type AddendumClause = { en: string; ar: string };
type AddendumSettings = {
    clauses: AddendumClause[];
    graceClauseEn: string;
    graceClauseAr: string;
    clausesCustomized: boolean;
    graceClauseCustomized: boolean;
};

const ENDPOINT = "/api/proxy/v1/settings/contract-addendum";
/** The server's limits (ContractAddendumService). */
export const MAX_CLAUSE_LENGTH = 4000;
export const MAX_GRACE_CLAUSE_LENGTH = 1000;
const TOKENS = { startToken: "{start}", endToken: "{end}" };

type Problem =
    | { key: "addendumInvalidEmpty" }
    | { key: "addendumInvalidBlank"; n: number }
    | { key: "addendumInvalidTooLong"; n: number; max: number }
    | { key: "addendumInvalidPlaceholders" };

/** What stops a save, the server's rules: clauses with both texts, within the limit; grace clauses with both dates. */
export function addendumProblem(clauses: AddendumClause[], graceEn: string, graceAr: string): Problem | null {
    if (clauses.length === 0) return { key: "addendumInvalidEmpty" };
    for (let i = 0; i < clauses.length; i++) {
        const c = clauses[i];
        if (!c.en.trim() || !c.ar.trim()) return { key: "addendumInvalidBlank", n: i + 1 };
        if (c.en.trim().length > MAX_CLAUSE_LENGTH || c.ar.trim().length > MAX_CLAUSE_LENGTH) {
            return { key: "addendumInvalidTooLong", n: i + 1, max: MAX_CLAUSE_LENGTH };
        }
    }
    for (const g of [graceEn, graceAr]) {
        if (!g.includes("{start}") || !g.includes("{end}")) return { key: "addendumInvalidPlaceholders" };
    }
    return null;
}

/**
 * Settings › Contract addendum (client meeting 1 Dec 2026): the organisation's
 * numbered additional terms, English and Arabic, printed after the tenancy form,
 * and the grace clause a contract can add to them. Add, remove, reorder, edit;
 * "Reset to default" goes back to the built-in text. Plain text — the contract
 * escapes it. Company Admin only (the section's gate and the API's).
 */
export default function ContractAddendumSettings() {
    const t = useTranslations("SettingsPage");
    const [clauses, setClauses] = useState<AddendumClause[]>([]);
    const [graceEn, setGraceEn] = useState("");
    const [graceAr, setGraceAr] = useState("");
    const [customized, setCustomized] = useState(false);
    const [loaded, setLoaded] = useState(false);
    const [loadFailed, setLoadFailed] = useState(false);
    const [busy, setBusy] = useState(false);
    const [status, setStatus] = useState<"saved" | null>(null);
    const [error, setError] = useState<string | null>(null);

    const adopt = (s: AddendumSettings) => {
        setClauses(s.clauses.map(c => ({ en: c.en, ar: c.ar })));
        setGraceEn(s.graceClauseEn);
        setGraceAr(s.graceClauseAr);
        setCustomized(s.clausesCustomized || s.graceClauseCustomized);
    };

    useEffect(() => {
        let live = true;
        fetch(ENDPOINT)
            .then(r => (r.ok ? r.json() : Promise.reject(new Error(String(r.status)))))
            .then((s: AddendumSettings) => {
                if (!live) return;
                adopt(s);
                setLoaded(true);
            })
            .catch(() => { if (live) setLoadFailed(true); });
        return () => { live = false; };
    }, []);

    const edited = () => { setStatus(null); setError(null); };
    const setClause = (i: number, next: Partial<AddendumClause>) => {
        setClauses(prev => prev.map((c, j) => (j === i ? { ...c, ...next } : c)));
        edited();
    };
    const move = (i: number, by: -1 | 1) => {
        setClauses(prev => {
            const j = i + by;
            if (j < 0 || j >= prev.length) return prev;
            const next = [...prev];
            [next[i], next[j]] = [next[j], next[i]];
            return next;
        });
        edited();
    };

    const send = async (method: "PUT" | "DELETE") => {
        setBusy(true);
        setStatus(null);
        setError(null);
        try {
            const res = await fetch(ENDPOINT, method === "PUT" ? {
                method,
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ clauses, graceClauseEn: graceEn, graceClauseAr: graceAr }),
            } : { method });
            if (!res.ok) {
                const body = await res.json().catch(() => null) as { message?: string } | null;
                setError(body?.message || t("addendumSaveFailed"));
                return;
            }
            adopt(await res.json());
            setStatus("saved");
        } catch {
            setError(t("addendumSaveFailed"));
        } finally {
            setBusy(false);
        }
    };

    const save = () => {
        const p = addendumProblem(clauses, graceEn, graceAr);
        if (p) {
            setError(t(p.key, { ...TOKENS, ...("n" in p ? { n: p.n } : {}), ...("max" in p ? { max: p.max } : {}) }));
            return;
        }
        void send("PUT");
    };

    const reset = () => {
        if (!window.confirm(t("addendumResetConfirm"))) return;
        void send("DELETE");
    };

    if (loadFailed) return <p className="text-xs text-error" role="alert">{t("addendumLoadFailed")}</p>;

    const area = "w-full bg-input border border-border px-3 py-2 rounded-lg text-xs focus:ring-2 focus:ring-primary/30 focus:outline-none";
    const iconBtn = "p-1.5 rounded-md border border-border text-muted hover:text-foreground hover:bg-input/40 disabled:opacity-40 cursor-pointer";
    return (
        <section className="bg-surface rounded-xl border border-border p-5 space-y-4" data-testid="contract-addendum-settings" aria-busy={!loaded}>
            <div className="flex flex-wrap items-start justify-between gap-2">
                <div>
                    <h2 className="text-sm font-bold text-foreground">{t("addendumHeading")}</h2>
                    <p className="text-xs text-muted mt-1 max-w-2xl">{t("addendumHint")}</p>
                </div>
                {loaded && (
                    <span data-testid="addendum-state" className="text-[11px] text-muted">
                        {customized ? t("addendumCustomized") : t("addendumBuiltIn")}
                    </span>
                )}
            </div>

            <ol className="space-y-3" data-testid="addendum-clauses">
                {clauses.map((c, i) => {
                    const n = i + 1;
                    return (
                        <li key={i} className="rounded-lg border border-border p-3 space-y-2" data-testid={`addendum-clause-${n}`}>
                            <div className="flex items-center justify-between gap-2">
                                <span className="text-[11px] font-semibold text-muted">{t("addendumClauseLabel", { n })}</span>
                                <div className="flex items-center gap-1">
                                    <button type="button" className={iconBtn} disabled={busy || i === 0}
                                        aria-label={t("addendumMoveUp", { n })} data-testid={`addendum-up-${n}`}
                                        onClick={() => move(i, -1)}><ArrowUp size={12} /></button>
                                    <button type="button" className={iconBtn} disabled={busy || i === clauses.length - 1}
                                        aria-label={t("addendumMoveDown", { n })} data-testid={`addendum-down-${n}`}
                                        onClick={() => move(i, 1)}><ArrowDown size={12} /></button>
                                    <button type="button" className={iconBtn} disabled={busy}
                                        aria-label={t("addendumRemove", { n })} data-testid={`addendum-remove-${n}`}
                                        onClick={() => { setClauses(prev => prev.filter((_, j) => j !== i)); edited(); }}>
                                        <Trash2 size={12} />
                                    </button>
                                </div>
                            </div>
                            <div className="grid grid-cols-1 md:grid-cols-2 gap-2">
                                <textarea dir="ltr" rows={3} maxLength={MAX_CLAUSE_LENGTH} className={area}
                                    aria-label={`${t("addendumClauseLabel", { n })} · ${t("addendumEnglish")}`}
                                    data-testid={`addendum-en-${n}`} value={c.en}
                                    onChange={e => setClause(i, { en: e.target.value })} />
                                <textarea dir="rtl" lang="ar" rows={3} maxLength={MAX_CLAUSE_LENGTH} className={area}
                                    aria-label={`${t("addendumClauseLabel", { n })} · ${t("addendumArabic")}`}
                                    data-testid={`addendum-ar-${n}`} value={c.ar}
                                    onChange={e => setClause(i, { ar: e.target.value })} />
                            </div>
                        </li>
                    );
                })}
            </ol>
            <button type="button" disabled={!loaded || busy} data-testid="addendum-add"
                onClick={() => { setClauses(prev => [...prev, { en: "", ar: "" }]); edited(); }}
                className="inline-flex items-center gap-1.5 px-3 py-1.5 rounded-lg border border-border text-xs font-semibold text-foreground hover:bg-input/40 disabled:opacity-50 cursor-pointer">
                <Plus size={12} /> {t("addendumAdd")}
            </button>

            <div className="space-y-2 border-t border-border pt-4">
                <h3 className="text-xs font-bold text-foreground">{t("addendumGraceHeading")}</h3>
                <p className="text-[11px] text-muted">{t("addendumGraceHint", TOKENS)}</p>
                <div className="grid grid-cols-1 md:grid-cols-2 gap-2">
                    <textarea dir="ltr" rows={3} maxLength={MAX_GRACE_CLAUSE_LENGTH} className={area}
                        aria-label={`${t("addendumGraceHeading")} · ${t("addendumEnglish")}`}
                        data-testid="addendum-grace-en" value={graceEn}
                        onChange={e => { setGraceEn(e.target.value); edited(); }} />
                    <textarea dir="rtl" lang="ar" rows={3} maxLength={MAX_GRACE_CLAUSE_LENGTH} className={area}
                        aria-label={`${t("addendumGraceHeading")} · ${t("addendumArabic")}`}
                        data-testid="addendum-grace-ar" value={graceAr}
                        onChange={e => { setGraceAr(e.target.value); edited(); }} />
                </div>
            </div>

            <div className="flex flex-wrap items-center justify-end gap-3">
                {status === "saved" && <span className="text-xs text-success" role="status">{t("addendumSaved")}</span>}
                {error && <span className="text-xs text-error" role="alert" data-testid="addendum-error">{error}</span>}
                <button type="button" onClick={reset} disabled={!loaded || busy} data-testid="addendum-reset"
                    className="px-4 py-2 rounded-lg text-xs font-semibold border border-border text-foreground hover:bg-input/40 disabled:opacity-50 cursor-pointer">
                    {t("addendumReset")}
                </button>
                <button type="button" onClick={save} disabled={!loaded || busy} data-testid="addendum-save"
                    className="bg-primary text-primary-foreground px-4 py-2 rounded-lg text-xs font-semibold hover:bg-primary/90 disabled:opacity-50 cursor-pointer">
                    {t("addendumSave")}
                </button>
            </div>
        </section>
    );
}
