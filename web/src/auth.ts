import { NextAuthOptions } from "next-auth";
import CredentialsProvider from "next-auth/providers/credentials";
import { isIdleExpired, serverIdleMs } from "@/lib/session/idle";

/** Error codes authorize() surfaces to the login page (besides LOGIN_AMBIGUOUS). */
const LOGIN_ERROR_CODES = ["ACCOUNT_INACTIVE", "ORG_INACTIVE", "RATE_LIMITED"];

/** Error codes the guard phone provider surfaces to /auth/guard. */
const GUARD_ERROR_CODES = ["RATE_LIMITED", "GUARD_PHONE_UNAVAILABLE"];

/** A request header from NextAuth's req, whose headers may be a Headers or a plain record. */
function headerValue(headers: unknown, name: string): string | undefined {
    if (!headers) return undefined;
    if (typeof (headers as Headers).get === "function") {
        return (headers as Headers).get(name) ?? undefined;
    }
    const record = headers as Record<string, string | string[] | undefined>;
    const value = record[name] ?? record[name.toLowerCase()];
    return Array.isArray(value) ? value[0] : value;
}

/** How often an existing session is re-checked against current user state. */
export const REVALIDATE_INTERVAL_MS = Number(
    process.env.SESSION_REVALIDATE_INTERVAL_MS ?? 5 * 60 * 1000,
);

/** Upper bound on how long a session survives without any successful re-check. */
export const SESSION_MAX_AGE_SECONDS = Number(
    process.env.SESSION_MAX_AGE_SECONDS ?? 12 * 60 * 60,
);

export function shouldRevalidate(revalidatedAt: number | undefined, now = Date.now()): boolean {
    // No stamp means a token issued before this shipped — check it immediately.
    if (typeof revalidatedAt !== "number") return true;
    return now - revalidatedAt >= REVALIDATE_INTERVAL_MS;
}

type CurrentUser =
    | { status: "ok"; role: string; tenantId?: string }
    | { status: "revoked" }
    | { status: "unavailable" };

/**
 * Reads the user's *current* role and tenant from the backend.
 *
 * A 404 means the account is gone, which is the revocation signal. So is a 401
 * to a request that carried the full identity: since break round 1 (F1) the
 * backend checks the named user against their stored row before the controller
 * runs, and answers 401 for a deleted or deactivated user. Anything else — a
 * network failure, a 5xx — is reported as unavailable so the caller can fail
 * open: a backend blip must not sign every user out.
 */
export async function fetchCurrentUser(
    userId: string | undefined,
    role?: string,
    homeTenantId?: string,
): Promise<CurrentUser> {
    if (!userId) return { status: "unavailable" };

    const base = process.env.BACKEND_URL || "http://localhost:8080";
    try {
        // /api/auth/me reads the caller from the backend's verified principal
        // (PR #342). On the legacy path ApiSecurityFilter takes the user's role,
        // status and organisations from the database, not from these headers,
        // and on /api/auth/me* it skips the organisation checks, so a session
        // whose home tenant is stale (the user was moved) still gets its answer
        // — with the current role and tenant — rather than a 403.
        const res = await fetch(`${base}/api/auth/me`, {
            headers: {
                "X-User-Id": userId,
                ...(role ? { "X-User-Role": role } : {}),
                ...(homeTenantId ? { "X-User-Tenant-Id": homeTenantId } : {}),
                ...(process.env.INTERNAL_PROXY_SECRET
                    ? { "X-Internal-Auth": process.env.INTERNAL_PROXY_SECRET }
                    : {}),
            },
            cache: "no-store",
        });

        if (res.status === 404) return { status: "revoked" };
        // Without a role header the backend never authenticates the request, so
        // its 401 would say nothing about the user. And only the user's own
        // state revokes: X-Auth-Reason USER_INACTIVE (or no header, from a backend
        // older than the reason codes). With app.auth.legacy-headers=deny every
        // header-authenticated call 401s with LEGACY_DENIED; that must not sign
        // every web session out.
        if (res.status === 401 && role) {
            const reason = res.headers?.get?.("X-Auth-Reason") ?? null;
            if (reason === null || reason === "USER_INACTIVE") return { status: "revoked" };
            return { status: "unavailable" };
        }
        if (!res.ok) return { status: "unavailable" };

        const profile = await res.json();
        if (!profile?.role) return { status: "unavailable" };
        return { status: "ok", role: profile.role, tenantId: profile.tenantId ?? undefined };
    } catch {
        return { status: "unavailable" };
    }
}

export const authOptions: NextAuthOptions = {
    providers: [
        CredentialsProvider({
            name: "Credentials",
            credentials: {
                email: { label: "Email", type: "email" },
                password: { label: "Password", type: "password" },
            },
            async authorize(credentials, req) {
                if (!credentials?.email || !credentials?.password) return null;

                try {
                    // tenantId is optional; the login page resubmits with it
                    // set after the user picks an org from the 409 picker.
                    // NextAuth's CredentialsConfig types `credentials` from
                    // the `credentials:` field above (email, password) — we
                    // accept an extra field at runtime via an unknown cast.
                    const tenantId = (credentials as unknown as { tenantId?: string }).tenantId;
                    const body: Record<string, string> = {
                        email: credentials.email,
                        password: credentials.password,
                    };
                    if (tenantId) body.tenantId = tenantId;
                    // The backend rate-limits login per client IP. This call
                    // comes from the web server, so without the browser's
                    // address every web login would share one bucket.
                    const headers: Record<string, string> = { "Content-Type": "application/json" };
                    const forwardedFor = headerValue(req?.headers, "x-forwarded-for");
                    if (forwardedFor) headers["X-Forwarded-For"] = forwardedFor;
                    const res = await fetch(`${process.env.BACKEND_URL || "http://localhost:8080"}/api/auth/login`, {
                        method: "POST",
                        headers,
                        body: JSON.stringify(body),
                    });

                    if (res.ok) {
                        const user = await res.json();
                        // user object from backend: {id, email, name, role, tenantId, tenantIds}
                        return {
                            id: user.id,
                            email: user.email,
                            name: user.name,
                            role: user.role,
                            tenantId: user.tenantId,
                            tenantIds: user.tenantIds || [],
                        };
                    }

                    // 409 — email is registered in multiple tenants and the
                    // submitted password matched in more than one. The body
                    // carries the candidate list; surface it to the login
                    // page so the user can pick a tenant. NextAuth's
                    // credentials provider can't return structured data, so
                    // we encode the picker payload in the thrown error
                    // message — the login page parses it back out.
                    if (res.status === 409) {
                        const body = await res.json().catch(() => ({ tenants: [] }));
                        // Error code prefix recognized by /auth/login page.
                        throw new Error("LOGIN_AMBIGUOUS:" + JSON.stringify(body.tenants ?? []));
                    }
                    // 403 after a correct password: the account or its
                    // organisation is deactivated. 429: too many attempts.
                    if (res.status === 403) {
                        const body = await res.json().catch(() => ({}));
                        if (body?.error === "ACCOUNT_INACTIVE" || body?.error === "ORG_INACTIVE") {
                            throw new Error(body.error);
                        }
                    }
                    if (res.status === 429) {
                        throw new Error("RATE_LIMITED");
                    }
                } catch (e) {
                    // Re-throw the structured signals; swallow anything else
                    // (network, JSON parse) as a generic 401.
                    if (e instanceof Error && (e.message.startsWith("LOGIN_AMBIGUOUS:")
                        || LOGIN_ERROR_CODES.includes(e.message))) {
                        throw e;
                    }
                    console.error("Auth Exception:", e);
                }

                return null;
            },
        }),
        // Security guards sign in with their phone (tutorial 25): password login
        // refuses them by design (AuthController), and the web had no other way
        // in, so the gate desk was unreachable. The browser verifies the SMS code
        // with Firebase — exactly as the Security app does — and hands over the
        // resulting ID token; the backend checks it and maps the phone to one
        // active guard (/api/v1/auth/firebase, rate-limited per client IP).
        CredentialsProvider({
            id: "guard-phone",
            name: "Guard phone",
            credentials: { idToken: { label: "Firebase ID token", type: "text" } },
            async authorize(credentials, req) {
                const idToken = credentials?.idToken;
                if (!idToken) return null;
                try {
                    const headers: Record<string, string> = { "Content-Type": "application/json" };
                    const forwardedFor = headerValue(req?.headers, "x-forwarded-for");
                    if (forwardedFor) headers["X-Forwarded-For"] = forwardedFor;
                    const res = await fetch(`${process.env.BACKEND_URL || "http://localhost:8080"}/api/v1/auth/firebase`, {
                        method: "POST",
                        headers,
                        body: JSON.stringify({ idToken }),
                    });
                    if (res.ok) {
                        const user = await res.json();
                        // Only a guard comes back from this endpoint; refuse anything else.
                        if (user?.role !== "SECURITY_GUARD") return null;
                        return {
                            id: user.id,
                            email: user.email,
                            name: user.name,
                            role: user.role,
                            tenantId: user.tenantId,
                            tenantIds: user.tenantIds || [],
                        };
                    }
                    if (res.status === 429) throw new Error("RATE_LIMITED");
                    if (res.status === 503) throw new Error("GUARD_PHONE_UNAVAILABLE");
                } catch (e) {
                    if (e instanceof Error && GUARD_ERROR_CODES.includes(e.message)) throw e;
                    console.error("Guard auth exception:", e);
                }
                return null;
            },
        }),
    ],
    callbacks: {
        async jwt({ token, user, trigger }) {
            if (user) {
                token.activeAt = Date.now();
                token.tenantId = user.tenantId;
                token.role = user.role;
                token.id = user.id;
                token.tenantIds = user.tenantIds || [];
                token.revalidatedAt = Date.now();
                return token;
            }

            // Idle timeout (PR F): a staff session whose last reported activity
            // is older than the idle window ends here, before anything can
            // refresh it. Sticky: revoked stays set, so no later update revives it.
            if (token.idleExpired === true || isIdleExpired(token, serverIdleMs())) {
                token.idleExpired = true;
                token.revoked = true;
                return token;
            }
            // The browser reports activity through useSession().update().
            if (trigger === "update" || typeof token.activeAt !== "number") {
                token.activeAt = Date.now();
            }

            // Re-validate an existing session against current user state.
            //
            // The session is a JWT with no server-side lookup, so changing a
            // user's role, deactivating them, or removing a membership did not
            // touch an already-issued browser session: the old role kept
            // working for the life of the token, and the proxy forwarded it to
            // the backend verbatim. A demoted PROPERTY_MANAGER or an offboarded
            // TENANT_ADMIN kept full prior access — financial screens included —
            // long after an admin believed it was revoked.
            //
            // Checked at most once per REVALIDATE_INTERVAL_MS so this costs one
            // backend call per user per interval, not one per request.
            if (!shouldRevalidate(token.revalidatedAt as number | undefined)) {
                return token;
            }

            const current = await fetchCurrentUser(
                token.id as string | undefined,
                token.role as string | undefined,
                token.tenantId as string | undefined,
            );

            if (current.status === "revoked") {
                // The user no longer exists. Mark the token; proxy.ts refuses
                // every API call carrying a revoked token, and the session
                // callback surfaces it so the UI can sign out.
                token.revoked = true;
                token.revalidatedAt = Date.now();
                return token;
            }

            if (current.status === "ok") {
                token.role = current.role;
                if (current.tenantId) token.tenantId = current.tenantId;
                token.revoked = false;
                token.revalidatedAt = Date.now();
                return token;
            }

            // status === "unavailable": a transient backend/network failure.
            // Leave the token untouched AND leave revalidatedAt alone, so the
            // next request retries rather than waiting out another full
            // interval. Deliberately fail-open: a backend blip must not sign
            // every user out.
            return token;
        },
        async session({ session, token }) {
            if (token) {
                session.user.tenantId = token.tenantId as string;
                session.user.role = token.role as string;
                session.user.id = token.id as string;
                session.user.tenantIds = (token.tenantIds as string[]) || [];
                // Surfaced so the client can sign the user out rather than
                // leaving them on a dashboard whose every request 401s.
                session.revoked = token.revoked === true;
            }
            return session;
        },
    },
    pages: {
        // IMPORTANT: callers must invoke signIn("credentials", { ..., redirect: false }).
        // The credentials provider's authorize() throws `LOGIN_AMBIGUOUS:<json>`
        // for the multi-tenant disambiguation case. If `redirect: true` (the
        // NextAuth default) reaches this page, that error string — including
        // tenant IDs and names — is encoded into `?error=...` in the URL and
        // ends up in browser history, referer headers, and proxy/CDN logs.
        // The login page at this route uses `redirect: false`; new callers
        // must too.
        signIn: "/auth/login",
    },
    session: {
        strategy: "jwt",
        // NextAuth's default is 30 days. Combined with the revalidation above
        // this bounds how long a stale session can survive a total backend
        // outage, which is the only window where revalidation fails open.
        maxAge: SESSION_MAX_AGE_SECONDS,
    },
};
