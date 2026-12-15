import type React from "react";

/**
 * Rows and cards that open a record on click (client ask 14 Dec 2026: Ctrl/Cmd+click
 * and middle-click must open a new tab, as on a link).
 *
 * A row holds buttons and checkboxes, so it cannot itself be an `<a>`. Instead the
 * row's main label is a real link (the browser then does Ctrl/Cmd/Shift-click,
 * middle-click and "Open in new tab" natively), and these handlers give the rest of
 * the row the same behaviour:
 *
 * - a plain click opens the record in place (or in a workspace tab);
 * - Ctrl/Cmd/Shift-click opens it in a new browser tab;
 * - a middle click opens it in a new browser tab. Its mousedown default is
 *   prevented, because on Windows a middle press on anything that is not a link
 *   starts auto-scroll and the click that should follow is lost;
 * - a click that lands on a link inside the row is left to that link.
 */

type ClickLike = { ctrlKey: boolean; metaKey: boolean; shiftKey: boolean; button: number };

/** A click the browser would open in a new tab (or window), were its target a link. */
export function wantsNewTab(e: ClickLike): boolean {
    return e.button === 1 || e.ctrlKey || e.metaKey || e.shiftKey;
}

/** True when the event started inside an `<a>` (or a button, input or label) within the row. */
export function insideOwnControl(target: EventTarget | null, row: Element): boolean {
    const el = target instanceof Element ? target.closest("a, button, input, select, textarea, label") : null;
    return !!el && el !== row && row.contains(el);
}

export function openInNewTab(href: string): void {
    window.open(href, "_blank", "noopener");
}

/**
 * The row's handlers.
 *
 * @param href the record's full path, locale included, for a new tab
 * @param open opens the record in this tab (router push or workspace tab)
 */
export function rowNavHandlers(href: string, open: () => void) {
    return {
        onClick: (e: React.MouseEvent<HTMLElement>) => {
            if (insideOwnControl(e.target, e.currentTarget)) return;
            if (wantsNewTab(e)) openInNewTab(href);
            else open();
        },
        onMouseDown: (e: React.MouseEvent<HTMLElement>) => {
            if (e.button === 1 && !insideOwnControl(e.target, e.currentTarget)) e.preventDefault();
        },
        onAuxClick: (e: React.MouseEvent<HTMLElement>) => {
            if (e.button !== 1 || insideOwnControl(e.target, e.currentTarget)) return;
            e.preventDefault();
            openInNewTab(href);
        },
    };
}

/**
 * For the real link inside the row: a plain left click opens the record through
 * `open` (so the workspace can give it a tab); anything else is the browser's.
 */
export function linkClickThrough(open: () => void) {
    return (e: React.MouseEvent<HTMLAnchorElement>) => {
        if (e.button !== 0 || wantsNewTab(e)) return;
        e.preventDefault();
        open();
    };
}
