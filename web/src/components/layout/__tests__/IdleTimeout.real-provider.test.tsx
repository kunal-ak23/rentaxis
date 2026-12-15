import { render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import * as useReactRef from "react";
import { SessionProvider } from "next-auth/react";

vi.mock("next-intl", () => ({ useTranslations: () => (k: string) => k }));
vi.mock("next/navigation", () => ({ usePathname: () => "/en/dashboard", useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock("@/i18n/routing", () => ({ useRouter: () => ({ push: vi.fn(), replace: vi.fn() }) }));
vi.mock("@/components/ui/MvpSidebar", () => ({ default: () => null }));
vi.mock("@/components/ui/TopHeader", () => ({ TopHeader: () => null }));
vi.mock("@/components/tour/TourProvider", () => ({ default: ({ children }: { children: React.ReactNode }) => <>{children}</> }));
vi.mock("@/components/help/HelpFAB", () => ({ default: () => null }));
vi.mock("@/components/layout/SessionGuards", () => ({ SessionGuards: ({ children }: { children: React.ReactNode }) => <>{children}</> }));
vi.mock("@/components/workspace/WorkspaceHost", () => ({ default: ({ children }: { children: React.ReactNode }) => <>{children}</> }));
vi.mock("@/hooks/useTenantFeatures", () => ({ useTenantFeatures: () => ({ isEnabled: () => false, tenantSlug: "" }) }));
vi.mock("@/hooks/useMediaQuery", () => ({ useMediaQuery: () => false }));
vi.mock("@/components/nav/NavShellContext", () => ({ NavShellProvider: ({ children }: { children: React.ReactNode }) => <>{children}</> }));
vi.mock("@/components/finance/AccountPicker", () => ({ setAccountsScope: () => undefined }));

import AuthenticatedLayout from "../AuthenticatedLayout";
import { LAST_ACTIVITY_KEY } from "@/lib/session/idle";

const session = { user: { id: "u1", role: "TENANT_ADMIN", tenantId: "t1" }, expires: "2999-01-01T00:00:00.000Z" };
let posts = 0;
let signouts = 0;
const delay = (ms: number) => new Promise(r => setTimeout(r, ms));
let mounts = 0;

function Page() {
    // Counts real mounts of the page: a remount loop would make this climb.
    useReactRef.useEffect(() => { mounts += 1; }, []);
    return <div>page</div>;
}

beforeEach(() => {
    // Real async timing: with microtask-fast fetches and batched act updates the
    // "loading" flicker of update() never shows, and the loop this guards went unnoticed.
    (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = false;
    posts = 0;
    signouts = 0;
    mounts = 0;
    window.localStorage.clear();
    window.localStorage.setItem(LAST_ACTIVITY_KEY, String(Date.now() - 5 * 60 * 60_000));
    vi.stubGlobal("fetch", vi.fn(async (url: string, init?: RequestInit) => {
        const u = String(url);
        if (u.includes("/api/auth/signout")) { signouts += 1; return new Response("{}"); }
        if (u.includes("/api/auth/csrf")) return new Response(JSON.stringify({ csrfToken: "c" }));
        if (u.includes("/api/auth/session")) {
            if (init?.method === "POST") posts += 1;
            await delay(20);
            return new Response(JSON.stringify(session));
        }
        return new Response("{}");
    }));
});
afterEach(() => {
    vi.unstubAllGlobals();
    (globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }).IS_REACT_ACT_ENVIRONMENT = true;
});

describe("IdleTimeout inside AuthenticatedLayout with the real SessionProvider", () => {
    it("heartbeat does not loop or remount the page, and a stale stamp does not sign out", async () => {
        render(
            <SessionProvider>
                <AuthenticatedLayout idleMs={15 * 60_000}><Page /></AuthenticatedLayout>
            </SessionProvider>,
        );
        await screen.findByText("page");
        await new Promise(r => setTimeout(r, 1500));
        expect(mounts).toBe(1);
        expect(posts).toBeLessThanOrEqual(2);
        await waitFor(() => expect(screen.queryByRole("alertdialog")).toBeNull());
        expect(signouts).toBe(0);
    });
});
