"use client";

import type { ReactNode } from "react";
import { Info, type LucideIcon } from "lucide-react";
import { cn } from "@/lib/utils";

/**
 * Home's lower cards (client mockup, 15 Dec 2026): a dark header bar with an icon and
 * a white title, an optional help tip and a link on the far side, over a white body.
 * Dense by design: the client reads Home at 100% zoom on a 1366×768 laptop.
 */
export default function SectionCard({ id, testId, icon: Icon, title, help, action, children, bodyClassName }: {
    id?: string;
    testId: string;
    icon: LucideIcon;
    title: ReactNode;
    /** What the card counts, in a tooltip beside the title (also read out to screen readers). */
    help?: string;
    /** A link or button at the end of the bar ("View All →"). */
    action?: ReactNode;
    children: ReactNode;
    bodyClassName?: string;
}) {
    const titleId = `${testId}-title`;
    return (
        <section id={id} data-testid={testId} aria-labelledby={titleId}
            className="scroll-mt-6 bg-surface border border-border rounded-[var(--radius-lg)] shadow-[var(--shadow-sm)] overflow-hidden">
            <div className="flex items-center gap-2 h-9 px-3.5 bg-[var(--ink-900)] text-white">
                <Icon size={15} className="shrink-0 text-[var(--gold-500)]" aria-hidden />
                <h2 id={titleId} className="m-0 text-[13.5px] font-semibold tracking-tight truncate text-white">{title}</h2>
                {help && (
                    <span className="relative inline-flex group" data-testid={`${testId}-help`}>
                        <button type="button" aria-label={help} title={help}
                            className="grid place-items-center w-5 h-5 rounded-full text-white/60 hover:text-white focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--gold-500)] cursor-help">
                            <Info size={13} aria-hidden />
                        </button>
                        <span role="tooltip"
                            className="pointer-events-none absolute top-6 start-0 z-20 hidden w-72 rounded-[var(--radius)] bg-[var(--ink-800)] p-2.5 text-[11.5px] font-normal leading-snug text-white shadow-[var(--shadow)] group-hover:block group-focus-within:block">
                            {help}
                        </span>
                    </span>
                )}
                {action && <span className="ms-auto shrink-0">{action}</span>}
            </div>
            <div className={cn("p-3", bodyClassName)}>{children}</div>
        </section>
    );
}

/** The bar's "View All →" link style, for `Link` or `a`. */
export const barLinkClass =
    "inline-flex items-center gap-1 text-[12px] font-semibold text-white/90 hover:text-[var(--gold-400)] focus:outline-none focus-visible:ring-2 focus-visible:ring-[var(--gold-500)] rounded";

/** A light header row and compact cells, shared by the cards' tables. */
export const tableClass = "w-full text-[12.5px] border-collapse";
export const thClass = "text-start font-semibold text-[var(--ink-700)] bg-[var(--sand-100)] px-3 py-1.5 border-b border-border";
export const tdClass = "px-3 py-1.5 border-b border-border text-foreground align-top";
