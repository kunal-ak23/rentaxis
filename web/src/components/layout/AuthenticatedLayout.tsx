"use client";

import MvpSidebar from "@/components/ui/MvpSidebar";
import { usePathname } from "next/navigation";
import { useSession } from "next-auth/react";
import { useRouter } from "@/i18n/routing";
import { useEffect, useRef, useState } from "react";
import { Loader2 } from "lucide-react";
import { TopHeader } from "@/components/ui/TopHeader";
import TourProvider from "@/components/tour/TourProvider";
import HelpFAB from "@/components/help/HelpFAB";
import { NavShellProvider } from "@/components/nav/NavShellContext";
import type { UserRole } from "@/lib/rbac";
import IdleTimeout from "@/components/layout/IdleTimeout";
import { SessionGuards } from "@/components/layout/SessionGuards";
import { AccessDeniedState, SelectOrgState } from "@/components/ui/PageStates";
import { homeRedirect, isDashboardHome, routeDecision } from "@/lib/nav/routeGuard";
import { readActiveOrgCookie } from "@/lib/session/orgSync";
import { setAccountsScope } from "@/components/finance/AccountPicker";
import WorkspaceHost from "@/components/workspace/WorkspaceHost";
import { buildNav } from "@/lib/nav/navModel";
import { useTenantFeatures } from "@/hooks/useTenantFeatures";
import { useMediaQuery } from "@/hooks/useMediaQuery";

/** How long to wait before asking the server again when a session check could not reach it (QA-38). */
export const SESSION_RECHECK_MS = 5000;
/** The longest wait between checks: the delay doubles from SESSION_RECHECK_MS up to this. */
export const SESSION_RECHECK_MAX_MS = 60000;

/**
 * QA-38: next-auth v4 reports "unauthenticated" whenever a session refetch
 * FAILS (laptop waking with no network yet, a 502 while the web restarts), not
 * only when the cookie is gone. Ask the server once more: true only when it
 * answers and the answer has no user; null when it could not be reached.
 */
export async function serverSaysSignedOut(): Promise<boolean | null> {
    try {
        const res = await fetch("/api/auth/session", { cache: "no-store", credentials: "same-origin" });
        if (!res.ok) return null;
        const body = await res.json().catch(() => null);
        if (body === null || typeof body !== "object") return null;
        return !(body as { user?: unknown }).user;
    } catch {
        return null;
    }
}

/**
 * Make next-auth fetch the session again and publish it to every useSession().
 * Its own update() does nothing once the session is null, and focus/poll
 * refetches skip a null session too; only a cross-tab "session" broadcast
 * refetches unconditionally (next-auth v4 react `broadcast.receive` ->
 * `_getSession({ event: "storage" })`). This raises that event in this tab.
 */
export function refetchSessionFromServer(): void {
    window.dispatchEvent(new StorageEvent("storage", {
        key: "nextauth.message",
        newValue: JSON.stringify({ event: "session", data: { trigger: "getSession" }, timestamp: Date.now() }),
    }));
}

/** Roles that get workspace tabs (spec §12); renters, guards and promoters have a handful of pages. */
const WORKSPACE_ROLES: ReadonlySet<UserRole> = new Set<UserRole>(["SUPER_ADMIN", "TENANT_ADMIN", "PROPERTY_MANAGER", "ACCOUNTANT", "TENANT_USER"]);

export default function AuthenticatedLayout({
    children,
    idleMs = 0,
}: {
    children: React.ReactNode;
    /** Idle window for staff sessions in ms; 0 (the default) mounts no idle timeout. */
    idleMs?: number;
}) {
    const pathname = usePathname();
    const { data: liveSession, status } = useSession();
    const router = useRouter();
    // QA-38: keep showing the page with the last good session while a failed
    // refetch is checked, so a network blip neither blanks the page (losing
    // what the user typed) nor sends them to sign in.
    const [lastSession, setLastSession] = useState(liveSession);
    if (liveSession && liveSession !== lastSession) setLastSession(liveSession);
    const session = liveSession ?? (status === "unauthenticated" ? lastSession : null);
    const [recheck, setRecheck] = useState(0);
    // Checks since the session was last seen; the wait between them doubles.
    const attempts = useRef(0);

    useEffect(() => {
        if (status !== "unauthenticated") {
            attempts.current = 0;
            return;
        }
        let cancelled = false;
        let timer: ReturnType<typeof setTimeout> | undefined;
        void serverSaysSignedOut().then(signedOut => {
            if (cancelled) return;
            if (signedOut) {
                // Workspace tabs §4: come back to the page (and its tab) after signing in, as the fetch guard does.
                const back = `${window.location.pathname}${window.location.search}`;
                router.push(`/auth/login?callbackUrl=${encodeURIComponent(back)}`);
                return;
            }
            // The cookie is still good: have next-auth fetch it again. Either way,
            // look again shortly; a restored session ends this effect first.
            if (signedOut === false) refetchSessionFromServer();
            const wait = Math.min(SESSION_RECHECK_MS * 2 ** attempts.current, SESSION_RECHECK_MAX_MS);
            attempts.current += 1;
            timer = setTimeout(() => setRecheck(n => n + 1), wait);
        });
        return () => {
            cancelled = true;
            if (timer) clearTimeout(timer);
        };
    }, [status, router, recheck]);

    // Review fix 5: a super admin with no organisation selected who opens the
    // dashboard home (e.g. straight after sign-in) lands on the organisation
    // list rather than a bare "Select an organisation" card.
    const role = session?.user?.role as UserRole | undefined;
    // PR #398 R1-P3-3: the account pickers' shared list belongs to this user and organisation.
    // Set during render (not in an effect) so a picker mounting in the same pass already sees it.
    setAccountsScope(`${session?.user?.id ?? ""}|${role ?? ""}|${session?.user?.tenantId ?? ""}`);
    const decision = session && role
        ? routeDecision(pathname, role, readActiveOrgCookie() !== "")
        : "allow";
    const landOnOrgList = decision === "selectOrg" && isDashboardHome(pathname);
    useEffect(() => {
        if (landOnOrgList) router.replace("/superadmin/tenants");
    }, [landOnOrgList, router]);
    // Break-it R3 portal3 F10: a renter never mounts the staff dashboard; nor
    // does a security guard, whose home is the gate desk.
    const renterHome = session ? homeRedirect(pathname, role) : null;
    useEffect(() => {
        if (renterHome) router.replace(renterHome);
    }, [renterHome, router]);

    // Workspace tabs (spec §13): on when the organisation's flag is on, the role is
    // staff, the screen is at least 768 px wide and the page is not a superadmin
    // page. Global View (a super admin with no organisation) has no workspace.
    const { isEnabled, tenantSlug } = useTenantFeatures();
    const wide = useMediaQuery("(min-width: 768px)");
    const orgId = role === "SUPER_ADMIN" ? readActiveOrgCookie() : (session?.user?.tenantId ?? "");
    const workspaceOn = !!role && WORKSPACE_ROLES.has(role) && isEnabled("WORKSPACE_TABS") && wide && !!orgId
        && !/^\/(en|ar)\/superadmin(\/|$)/.test(pathname) && decision === "allow";
    const rail = buildNav({ role, isEnabled, tenantSlug, booksLive: true });

    // A session being checked (QA-38) with no earlier one to show waits like a
    // first load does, rather than leaving the page blank.
    // Only with no session to show: next-auth also reports "loading" during an update().
    if ((status === "loading" && !session) || (status === "unauthenticated" && !session)) {
        return (
            <div className="min-h-screen bg-background flex items-center justify-center">
                <div className="flex flex-col items-center gap-3">
                    <Loader2 className="w-8 h-8 animate-spin text-primary opacity-60" />
                    <span className="text-xs text-muted font-medium tracking-wide">Loading...</span>
                </div>
            </div>
        );
    }

    if (!session) return null;

    // Break round 1: the route registry's role rules for every page (F8), and
    // a super admin in Global View is asked to pick an organisation rather
    // than mounting a page whose org-scoped calls fail or aggregate every
    // organisation (F7). The shell stays so the user can navigate or switch.
    const content = decision === "denied" ? <AccessDeniedState />
        : landOnOrgList || renterHome ? null
        : decision === "selectOrg" ? <SelectOrgState />
        : children;

    return (
        <>
        {/* Shell level, outside SessionGuards' inert wrapper: survives denied/select-org/redirect
            states and workspace tab remounts, and "Stay signed in" stays clickable under an org notice. */}
        <IdleTimeout idleMs={idleMs} role={role} />
        <SessionGuards role={session.user?.role} homeTenantId={session.user?.tenantId}>
        <TourProvider role={role} autoStart={decision === "allow"}>
            <NavShellProvider>
            <div className="flex h-screen overflow-hidden bg-background">
                <MvpSidebar />
                <div className="flex flex-col flex-1 min-w-0">
                    <TopHeader />
                    {/*
                      * Extra bottom padding, distinct from the top's, so the
                      * last row of page content (e.g. a Post button pinned at
                      * the bottom-right of a form) can always scroll clear of
                      * HelpFAB (#44) — a fixed circular button (h-12 = 48px)
                      * offset bottom-6 right-6 (24px) that otherwise sits on
                      * top of it. pb-24 (96px) covers the button's height
                      * plus its own margin plus a small gap. Padding-bottom
                      * is direction-independent, so this needs no RTL
                      * variant even though the FAB itself is pinned to a
                      * physical corner.
                      */}
                    <WorkspaceHost
                        enabled={workspaceOn}
                        userId={session.user?.id ?? ""}
                        orgId={orgId}
                        role={role}
                        rail={rail}
                        mainClassName="flex-1 overflow-y-auto thinscroll bg-background px-6 pt-6 pb-24 lg:px-8 lg:pt-7 lg:pb-28"
                    >
                        {content}
                    </WorkspaceHost>
                </div>
            </div>
            </NavShellProvider>
            <HelpFAB />
        </TourProvider>
        </SessionGuards>
        </>
    );
}
