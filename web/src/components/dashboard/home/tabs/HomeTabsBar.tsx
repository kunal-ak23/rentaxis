"use client";

import { useTranslations } from "next-intl";
import { Banknote, LayoutDashboard, RefreshCcw } from "lucide-react";
import { cn } from "@/lib/utils";
import { HOME_TABS, type HomeTab } from "@/lib/dashboard/brief";

const ICONS = { brief: LayoutDashboard, leasing: RefreshCcw, cheques: Banknote } as const;

/** Home's tabs (client meeting, 16 Dec 2026): Brief, Leasing & renewals, Cheque returns. */
export default function HomeTabsBar({ active, onSelect }: { active: HomeTab; onSelect: (tab: HomeTab) => void }) {
    const t = useTranslations("HomeTabs");
    return (
        <div role="tablist" aria-label={t("tabsLabel")} className="flex gap-1 border-b border-border overflow-x-auto" data-testid="home-tabs">
            {HOME_TABS.map(id => {
                const Icon = ICONS[id];
                const selected = id === active;
                return (
                    <button key={id} type="button" role="tab" id={`home-tab-${id}`} aria-selected={selected}
                        aria-controls={`home-panel-${id}`} data-testid={`home-tab-${id}`} onClick={() => onSelect(id)}
                        className={cn("inline-flex items-center gap-1.5 h-9 px-3.5 -mb-px text-[13px] font-semibold whitespace-nowrap border-b-2 cursor-pointer focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--gold-500)]/40",
                            selected ? "border-[var(--gold-500)] text-foreground" : "border-transparent text-[var(--ink-500)] hover:text-foreground")}>
                        <Icon size={14} aria-hidden /> {t(`tab.${id}`)}
                    </button>
                );
            })}
        </div>
    );
}
