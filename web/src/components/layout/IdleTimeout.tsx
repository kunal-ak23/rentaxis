"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { getCsrfToken, signOut } from "next-auth/react";
import { useTranslations } from "next-intl";
import { Clock } from "lucide-react";
import { loginUrlFor } from "@/lib/session/proxyFetchGuard";
import {
    ACTIVITY_REPORT_INTERVAL_MS,
    IDLE_ROLES,
    IDLE_WARNING_MS,
    LAST_ACTIVITY_KEY,
    clearLastActivity,
} from "@/lib/session/idle";

const ACTIVITY_EVENTS = ["mousemove", "mousedown", "keydown", "touchstart", "scroll", "wheel"] as const;
/** Mouse moves and scrolls fire constantly; writing storage more than once a second is waste. */
const WRITE_THROTTLE_MS = 1000;
const TICK_MS = 1000;

/** The shared stamp, or null when it is missing or unreadable ("no information", never "idle forever"). */
function readLast(): number | null {
    try {
        const raw = window.localStorage.getItem(LAST_ACTIVITY_KEY);
        if (raw === null) return null;
        const n = Number(raw);
        return Number.isFinite(n) && n > 0 ? n : null;
    } catch {
        return null;
    }
}

function writeLast(at: number): void {
    try {
        window.localStorage.setItem(LAST_ACTIVITY_KEY, String(at));
    } catch {
        // Storage blocked: this tab still times out on its own clock.
    }
}

/**
 * Signs a staff user out after `idleMs` without input. A warning with a
 * "Stay signed in" button shows for the last minute. Activity in any tab of
 * the browser counts: the last-activity time lives in localStorage, which every
 * tab reads on its own tick. While the warning is up, passive input does not
 * dismiss it; only the button (in any tab) does.
 */
export default function IdleTimeout({ idleMs, role }: { idleMs: number; role?: string }) {
    const t = useTranslations("IdleTimeout");
    const active = idleMs > 0 && !!role && IDLE_ROLES.has(role);

    const [secondsLeft, setSecondsLeft] = useState<number | null>(null);
    const warningRef = useRef(false);
    const lastWrite = useRef(0);
    /** This tab's own latest activity: the fallback when the shared stamp is missing or storage throws. */
    const ownLast = useRef(0);
    const lastReport = useRef(0);
    const endedRef = useRef(false);

    // Heartbeat: the same POST useSession().update() sends (the jwt callback runs with
    // trigger "update" and the cookie is re-issued), made by hand because update() flips
    // the provider to "loading", which unmounts the page.
    const report = useCallback((now: number) => {
        lastReport.current = now;
        void (async () => {
            const csrfToken = await getCsrfToken();
            if (!csrfToken) return;
            await fetch("/api/auth/session", {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                credentials: "same-origin",
                body: JSON.stringify({ csrfToken, data: {} }),
            });
        })().catch(() => undefined);
    }, []);

    const markActive = useCallback((force: boolean) => {
        const now = Date.now();
        if (!force && (warningRef.current || now - lastWrite.current < WRITE_THROTTLE_MS)) return;
        lastWrite.current = now;
        ownLast.current = now;
        writeLast(now);
        if (force || now - lastReport.current >= ACTIVITY_REPORT_INTERVAL_MS) report(now);
        if (force) {
            warningRef.current = false;
            setSecondsLeft(null);
        }
    }, [report]);

    useEffect(() => {
        if (!active) return;
        const start = Date.now();
        ownLast.current = start;
        // Mounting is activity: the user just loaded a page. A stale stamp from an
        // earlier session must not end this one; the server ends truly idle sessions.
        lastWrite.current = start;
        writeLast(start);
        report(start);

        const onActivity = () => markActive(false);
        for (const e of ACTIVITY_EVENTS) window.addEventListener(e, onActivity, { passive: true, capture: true });

        const tick = window.setInterval(() => {
            if (endedRef.current) return;
            let last = readLast();
            if (last === null) {
                // Stamp removed (another tab signed in) or storage blocked: use this tab's own
                // activity, and put it back so other tabs have it too.
                last = ownLast.current;
                writeLast(last);
            }
            const left = idleMs - (Date.now() - last);
            if (left <= 0) {
                endedRef.current = true;
                clearLastActivity();
                const url = loginUrlFor(window.location) ?? "/en/auth/login";
                void signOut({ callbackUrl: url });
                return;
            }
            if (left <= IDLE_WARNING_MS) {
                warningRef.current = true;
                setSecondsLeft(Math.ceil(left / 1000));
            } else if (warningRef.current) {
                // Another tab answered the warning.
                warningRef.current = false;
                setSecondsLeft(null);
            }
        }, TICK_MS);

        return () => {
            for (const e of ACTIVITY_EVENTS) window.removeEventListener(e, onActivity, { capture: true });
            window.clearInterval(tick);
        };
    }, [active, idleMs, markActive, report]);

    if (!active || secondsLeft === null) return null;

    return (
        <div className="fixed inset-0 z-[10001] flex items-center justify-center bg-black/50 px-4">
            <div
                role="alertdialog"
                aria-modal="true"
                aria-labelledby="idle-title"
                aria-describedby="idle-body"
                className="w-full max-w-sm rounded-2xl bg-surface p-6 text-center shadow-xl"
            >
                <Clock className="mx-auto mb-3 h-8 w-8 text-primary" aria-hidden />
                <h2 id="idle-title" className="text-base font-bold text-foreground">{t("title")}</h2>
                <p id="idle-body" className="mt-2 text-sm text-muted">{t("body", { seconds: secondsLeft })}</p>
                <button
                    type="button"
                    autoFocus
                    onClick={() => markActive(true)}
                    className="mt-5 inline-flex items-center justify-center rounded-lg bg-primary px-4 py-2 text-sm font-semibold text-primary-foreground"
                >
                    {t("stay")}
                </button>
            </div>
        </div>
    );
}
