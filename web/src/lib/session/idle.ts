/**
 * Idle timeout for the staff web session (PR F, client feedback 14 Dec 2026).
 *
 * Browser and server share this file. The browser warns and signs out after
 * `idleMs` without activity; the server (jwt callback, proxy) refuses a token
 * whose last reported activity is older than `idleMs` plus a grace period, so
 * a closed or frozen tab cannot keep the session alive.
 *
 * Only staff roles are subject to it. Renters, guards and promoters share the
 * NextAuth cookie but keep the long session (mobile apps never use it).
 */

export const DEFAULT_IDLE_MINUTES = 15;
/** How long before the sign-out the warning appears. */
export const IDLE_WARNING_MS = 60_000;
/** Slack the server adds for the client's throttled activity reports. */
export const IDLE_SERVER_GRACE_MS = 90_000;
/** The client tells the server about activity at most this often. */
export const ACTIVITY_REPORT_INTERVAL_MS = 30_000;
/** localStorage key holding the last activity time (ms since epoch), shared by every tab. */
export const LAST_ACTIVITY_KEY = "miftah.lastActivityAt";

export const IDLE_ROLES: ReadonlySet<string> = new Set([
    "SUPER_ADMIN",
    "TENANT_ADMIN",
    "PROPERTY_MANAGER",
    "ACCOUNTANT",
    "TENANT_USER",
]);

/**
 * Minutes from SESSION_IDLE_TIMEOUT_MINUTES. Blank, negative or non-numeric is the
 * default 15; 0 turns the timeout off; a fraction is floored to whole minutes, at
 * least 1 (so 0.5 means 1, 7.9 means 7).
 */
export function parseIdleMinutes(raw: string | undefined | null): number {
    if (raw === undefined || raw === null || raw.trim() === "") return DEFAULT_IDLE_MINUTES;
    const n = Number(raw);
    if (!Number.isFinite(n) || n < 0) return DEFAULT_IDLE_MINUTES;
    if (n === 0) return 0;
    return Math.max(1, Math.floor(n));
}

/** Start a fresh idle window for every tab (sign-in). Never removes the key: a missing stamp means no information. */
export function touchLastActivity(): void {
    try {
        window.localStorage.setItem(LAST_ACTIVITY_KEY, String(Date.now()));
    } catch {
        // Storage blocked: each tab keeps its own clock.
    }
}

/** Forget the shared last-activity time (sign-out, sign-in). */
export function clearLastActivity(): void {
    try {
        window.localStorage.removeItem(LAST_ACTIVITY_KEY);
    } catch {
        // Storage blocked: nothing to clear.
    }
}

/** Idle window in ms (0 = disabled), read from the server environment at run time. */
export function serverIdleMs(): number {
    return parseIdleMinutes(process.env.SESSION_IDLE_TIMEOUT_MINUTES) * 60_000;
}

/** True when a staff token's last reported activity is older than the idle window plus grace. */
export function isIdleExpired(
    token: { role?: unknown; activeAt?: unknown },
    idleMs: number,
    now = Date.now(),
): boolean {
    if (idleMs <= 0) return false;
    if (typeof token.role !== "string" || !IDLE_ROLES.has(token.role)) return false;
    // A token issued before this shipped has no stamp; the jwt callback gives it one.
    if (typeof token.activeAt !== "number") return false;
    return now - token.activeAt > idleMs + IDLE_SERVER_GRACE_MS;
}
