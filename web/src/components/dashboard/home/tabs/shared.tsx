"use client";

import type { ReactNode } from "react";
import { useTranslations } from "next-intl";
import { TrendingDown, TrendingUp, type LucideIcon } from "lucide-react";
import { Link } from "@/i18n/routing";
import { cn } from "@/lib/utils";
import { propertyName } from "@/lib/dashboard/portfolio";
import { tdClass } from "../SectionCard";

export const NUM = new Intl.NumberFormat("en-US");
export const num = (v: number | null | undefined) => <bdi dir="ltr">{NUM.format(v ?? 0)}</bdi>;

/** A card's empty, loading and failed states, one line each. */
export function CardState({ state, empty, testId }: { state: "loading" | "failed" | "empty"; empty?: string; testId?: string }) {
    const t = useTranslations("HomeTabs");
    if (state === "failed") {
        return <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" role="alert" data-testid={testId}>{t("loadFailed")}</p>;
    }
    if (state === "loading") {
        return <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" data-testid={testId}>{t("loading")}</p>;
    }
    return <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" data-testid={testId}>{empty}</p>;
}

/** A building's name, a link to its page when the caller may open it. */
export function BuildingCell({ id, nameEn, nameAr, locale, canOpen }: {
    id: string | null; nameEn: string | null; nameAr: string | null; locale: string; canOpen: boolean;
}) {
    const name = propertyName({ nameEn, nameAr }, locale);
    return (
        <td className={cn(tdClass, "font-medium")}>
            {id && canOpen ? (
                <Link href={`/dashboard/properties/${id}`} className="hover:underline text-foreground" data-testid={`building-link-${id}`}>{name}</Link>
            ) : name}
        </td>
    );
}

/** A headline figure with an optional change against the start of the month. */
export function KpiCard({ icon: Icon, label, value, sub, delta, deltaGood, testId, tone = "ink" }: {
    icon: LucideIcon;
    label: string;
    value: ReactNode;
    sub?: ReactNode;
    /** e.g. "+2.1%", with its tooltip; null hides it. */
    delta?: { text: string; title: string; up: boolean } | null;
    /** Whether up is good for this figure (occupancy) or bad (vacancy, returns). */
    deltaGood?: "up" | "down";
    testId: string;
    tone?: "ink" | "green" | "amber" | "red";
}) {
    const iconTone = {
        ink: "bg-[var(--ink-900)] text-[var(--gold-500)]",
        green: "bg-[var(--green-600)] text-white",
        amber: "bg-[var(--amber-600)] text-white",
        red: "bg-[var(--red-600)] text-white",
    }[tone];
    const good = delta ? (deltaGood === "down" ? !delta.up : delta.up) : true;
    return (
        <div data-testid={testId} className="h-full bg-surface border border-border rounded-[var(--radius-lg)] p-3.5 flex items-start gap-3 shadow-[var(--shadow-sm)]">
            <span className={cn("shrink-0 grid place-items-center w-10 h-10 rounded-full", iconTone)} aria-hidden><Icon size={18} /></span>
            <div className="min-w-0 flex-1">
                <div className="flex items-start justify-between gap-2">
                    <span className="text-[12px] font-semibold text-[var(--ink-600)] leading-snug">{label}</span>
                    {delta && (
                        <span title={delta.title} data-testid={`${testId}-delta`}
                            className={cn("inline-flex items-center gap-0.5 rounded-full px-1.5 py-0.5 text-[11px] font-semibold shrink-0",
                                good ? "bg-[var(--green-100)] text-[var(--green-600)]" : "bg-[var(--red-100)] text-[var(--red-600)]")}>
                            {delta.up ? <TrendingUp size={11} aria-hidden /> : <TrendingDown size={11} aria-hidden />}
                            <bdi dir="ltr">{delta.text}</bdi>
                        </span>
                    )}
                </div>
                <div className="font-serif text-[21px] font-semibold tracking-tight leading-tight text-foreground">{value}</div>
                {sub && <div className="text-[11.5px] text-[var(--ink-500)] leading-snug">{sub}</div>}
            </div>
        </div>
    );
}

/** "+2.1%" / "-0.8 pts" from a number, or null. */
export function signed(v: number | null, unit: "%" | "pts"): { text: string; up: boolean } | null {
    if (v == null || Number.isNaN(v)) return null;
    const s = `${v > 0 ? "+" : ""}${v.toFixed(1)}${unit === "%" ? "%" : " pts"}`;
    return { text: s, up: v >= 0 };
}
