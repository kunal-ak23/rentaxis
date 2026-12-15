"use client";

import { useLocale, useTranslations } from "next-intl";
import { PieChart } from "lucide-react";
import type { DashboardVacancy } from "@/lib/api/portfolioDashboard";
import { pct1, propertyName } from "@/lib/dashboard/portfolio";
import SectionCard from "./SectionCard";

const COLORS = {
    occupied: "var(--green-600)",
    vacant: "var(--teal-600)",
    reserved: "var(--gold-500)",
    maintenance: "var(--red-600)",
} as const;

const NUM = new Intl.NumberFormat("en-US");

/**
 * "Building-wise Vacancy" (client mockup, 15 Dec 2026): a donut of the portfolio's units with
 * the vacancy in its centre and a legend, and a bar per building of its vacancy with the
 * percentage above it. Figures are `GET /dashboard/vacancy`'s, the Unit Status card's own.
 */
export default function VacancyCard({ data }: { data: DashboardVacancy | null | "failed" }) {
    const t = useTranslations("HomeCards");
    const locale = useLocale();
    return (
        <SectionCard testId="home-vacancy" icon={PieChart} title={t("vacancyTitle")} help={t("vacancyHelp")}>
            {data === "failed" ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-5 text-center" role="alert">{t("loadFailed")}</p>
            ) : !data ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-6 text-center">{t("loading")}</p>
            ) : data.totalUnits === 0 ? (
                <p className="text-[12.5px] text-[var(--ink-500)] py-6 text-center" data-testid="home-vacancy-empty">{t("noUnits")}</p>
            ) : (
                <div className="grid gap-4 md:grid-cols-[260px_minmax(0,1fr)] items-center">
                    <Donut data={data} label={t("overallVacancy")} legend={{
                        occupied: t("occupied"), vacant: t("vacant"), reserved: t("reserved"), maintenance: t("maintenance"),
                    }} />
                    <Bars data={data} locale={locale} label={t("vacancyByBuilding")} />
                </div>
            )}
        </SectionCard>
    );
}

function Donut({ data, label, legend }: {
    data: DashboardVacancy;
    label: string;
    legend: Record<keyof typeof COLORS, string>;
}) {
    const parts = ([
        ["occupied", data.occupiedUnits],
        ["vacant", data.vacantUnits],
        ["reserved", data.reservedUnits],
        ["maintenance", data.maintenanceUnits],
    ] as const).filter(([k, n]) => n > 0 || k !== "maintenance");
    const r = 15.915;          // circumference 100: dash lengths are percentages
    let offset = 25;           // start at 12 o'clock
    return (
        <div className="flex items-center gap-4">
            <div className="relative w-[108px] h-[108px] shrink-0">
                <svg viewBox="0 0 42 42" className="w-full h-full" role="img" aria-label={`${label}: ${pct1(data.vacancyRate)}`}>
                    <circle cx="21" cy="21" r={r} fill="none" stroke="var(--ink-100)" strokeWidth="5" />
                    {parts.map(([k, n]) => {
                        const len = (n / data.totalUnits) * 100;
                        const seg = (
                            <circle key={k} cx="21" cy="21" r={r} fill="none" stroke={COLORS[k]} strokeWidth="5"
                                strokeDasharray={`${len} ${100 - len}`} strokeDashoffset={offset} data-testid={`donut-${k}`} />
                        );
                        offset -= len;
                        return seg;
                    })}
                </svg>
                <div className="absolute inset-0 grid place-items-center text-center leading-tight" aria-hidden>
                    <div>
                        <div className="text-[17px] font-semibold text-foreground" data-testid="home-vacancy-rate"><bdi dir="ltr">{pct1(data.vacancyRate)}</bdi></div>
                        <div className="text-[10px] text-[var(--ink-500)] max-w-[64px]">{label}</div>
                    </div>
                </div>
            </div>
            <ul className="m-0 p-0 list-none grid gap-1.5 text-[12.5px] min-w-0" data-testid="home-vacancy-legend">
                {parts.map(([k, n]) => (
                    <li key={k} className="flex items-center gap-2">
                        <span className="w-2.5 h-2.5 rounded-full shrink-0" style={{ background: COLORS[k] }} aria-hidden />
                        <span className="text-[var(--ink-700)]">{legend[k]}</span>
                        <span className="ms-auto ps-3 font-semibold text-foreground" data-testid={`legend-${k}`}><bdi dir="ltr">{NUM.format(n)}</bdi></span>
                    </li>
                ))}
            </ul>
        </div>
    );
}

function Bars({ data, locale, label }: { data: DashboardVacancy; locale: string; label: string }) {
    const { top, ticks } = vacancyAxis(data.buildings.map(b => b.vacancyRate));
    return (
        <div className="flex gap-2 min-w-0" role="img" aria-label={label}>
            <div className="flex flex-col justify-between h-[118px] pb-[18px] text-[10px] text-[var(--ink-400)] shrink-0 text-end" aria-hidden>
                {ticks.map(v => <span key={v} className="leading-none"><bdi dir="ltr">{v}%</bdi></span>)}
            </div>
            <div className="flex-1 min-w-0 overflow-x-auto thinscroll">
                <ul className="m-0 p-0 list-none flex items-end gap-2 h-[118px] min-w-full" data-testid="home-vacancy-bars">
                    {data.buildings.map(b => {
                        const name = propertyName(b, locale);
                        return (
                            <li key={b.propertyId} className="flex flex-col items-center justify-end h-full flex-1 min-w-[52px] max-w-[88px]"
                                data-testid={`vacancy-bar-${b.propertyId}`} title={`${name}: ${pct1(b.vacancyRate)}`}>
                                <span className="text-[10.5px] font-semibold text-[var(--ink-700)] mb-0.5"><bdi dir="ltr">{pct1(b.vacancyRate)}</bdi></span>
                                <span className="w-full max-w-[40px] rounded-t-[3px] bg-[var(--teal-600)]"
                                    style={{ height: `${(b.vacancyRate / top) * 82}px`, minHeight: b.vacancyRate > 0 ? 2 : 0 }} aria-hidden />
                                <span className="mt-1 h-[14px] w-full truncate text-center text-[10.5px] text-[var(--ink-500)]">{name}</span>
                            </li>
                        );
                    })}
                </ul>
            </div>
        </div>
    );
}

/** Whole-number steps: four of the last reach 100%, so every tick sits exactly where its label says. */
const AXIS_STEPS = [1, 2, 5, 10, 15, 20, 25];

/**
 * The bars' axis: four equal whole-number steps from 0 to the first top at or above the highest
 * rate (100% at most), so the labels are exact rather than rounded fractions of the top.
 */
export function vacancyAxis(rates: number[]): { top: number; ticks: number[] } {
    const max = Math.max(0, ...rates.filter(r => Number.isFinite(r)));
    const step = AXIS_STEPS.find(s => s * 4 >= max) ?? 25;
    return { top: step * 4, ticks: [4, 3, 2, 1, 0].map(i => i * step) };
}
