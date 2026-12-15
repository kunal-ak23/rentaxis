import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const signOut = vi.fn();
const heartbeat = vi.fn(() => Promise.resolve(new Response("{}")));
let role: string | undefined = "TENANT_ADMIN";

vi.mock("next-auth/react", () => ({
    signOut: (...a: unknown[]) => signOut(...a),
    getCsrfToken: () => Promise.resolve("csrf"),
}));
vi.mock("next-intl", () => ({
    useTranslations: () => (k: string, v?: Record<string, unknown>) => (v ? `${k}:${v.seconds}` : k),
}));

import IdleTimeout from "../IdleTimeout";
import { LAST_ACTIVITY_KEY } from "@/lib/session/idle";

const MIN = 60_000;
const IDLE = 15 * MIN;

const advance = (ms: number) => act(() => { vi.advanceTimersByTime(ms); });

beforeEach(() => {
    vi.useFakeTimers();
    vi.setSystemTime(new Date("2026-12-15T10:00:00Z"));
    window.localStorage.clear();
    window.history.pushState({}, "", "/ar/dashboard/finance?x=1");
    signOut.mockClear();
    heartbeat.mockClear();
    role = "TENANT_ADMIN";
    vi.stubGlobal("fetch", heartbeat);
});
afterEach(() => { cleanup(); vi.useRealTimers(); vi.unstubAllGlobals(); });

describe("IdleTimeout", () => {
    it("shows nothing while active, warns in the last 60 s, then signs out to login with callbackUrl", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE - MIN - 5000);
        expect(screen.queryByRole("alertdialog")).toBeNull();
        advance(6000);
        expect(screen.getByRole("alertdialog")).toBeInTheDocument();
        expect(signOut).not.toHaveBeenCalled();
        advance(MIN);
        expect(signOut).toHaveBeenCalledTimes(1);
        expect(signOut).toHaveBeenCalledWith({
            callbackUrl: `/ar/auth/login?callbackUrl=${encodeURIComponent("/ar/dashboard/finance?x=1")}`,
        });
    });

    it("a stale stamp from an earlier session does not sign a fresh page out", () => {
        window.localStorage.setItem(LAST_ACTIVITY_KEY, String(Date.now() - 3 * 60 * MIN));
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(5000);
        expect(signOut).not.toHaveBeenCalled();
        expect(screen.queryByRole("alertdialog")).toBeNull();
        expect(Number(window.localStorage.getItem(LAST_ACTIVITY_KEY))).toBeGreaterThan(Date.now() - 10_000);
    });

    it("a stamp removed while mounted (another tab signed in) does not sign out", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(2000);
        window.localStorage.removeItem(LAST_ACTIVITY_KEY);
        advance(5000);
        expect(signOut).not.toHaveBeenCalled();
        expect(window.localStorage.getItem(LAST_ACTIVITY_KEY)).not.toBeNull();
    });

    it("unreadable storage does not loop sign-outs; the tab times out on its own clock", () => {
        const get = vi.spyOn(Storage.prototype, "getItem").mockImplementation(() => { throw new Error("blocked"); });
        const set = vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => { throw new Error("blocked"); });
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(5 * MIN);
        expect(signOut).not.toHaveBeenCalled();
        advance(IDLE);
        expect(signOut).toHaveBeenCalledTimes(1);
        get.mockRestore();
        set.mockRestore();
    });

    it("clears the shared stamp before signing out", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE);
        expect(signOut).toHaveBeenCalledTimes(1);
        expect(window.localStorage.getItem(LAST_ACTIVITY_KEY)).toBeNull();
    });

    it("activity before the warning restarts the window", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(10 * MIN);
        fireEvent.keyDown(window);
        advance(10 * MIN);
        expect(screen.queryByRole("alertdialog")).toBeNull();
        expect(signOut).not.toHaveBeenCalled();
        advance(5 * MIN);
        expect(signOut).toHaveBeenCalledTimes(1);
    });

    it("Stay signed in dismisses the warning and tells the server", async () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        await act(async () => { await Promise.resolve(); });
        advance(IDLE - 30_000);
        heartbeat.mockClear();
        fireEvent.click(screen.getByText("stay"));
        await act(async () => { await Promise.resolve(); });
        expect(screen.queryByRole("alertdialog")).toBeNull();
        expect(heartbeat).toHaveBeenCalledTimes(1);
        advance(IDLE - MIN);
        expect(signOut).not.toHaveBeenCalled();
    });

    it("passive input does not dismiss the warning", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE - 30_000);
        fireEvent.mouseMove(window);
        advance(2000);
        expect(screen.getByRole("alertdialog")).toBeInTheDocument();
    });

    it("activity in another tab (shared timestamp) postpones this tab and clears its warning", () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE - 30_000);
        expect(screen.getByRole("alertdialog")).toBeInTheDocument();
        window.localStorage.setItem(LAST_ACTIVITY_KEY, String(Date.now()));
        advance(2000);
        expect(screen.queryByRole("alertdialog")).toBeNull();
        advance(10 * MIN);
        expect(signOut).not.toHaveBeenCalled();
    });

    it("reports activity to the server at most every 30 s", async () => {
        render(<IdleTimeout idleMs={IDLE} role={role} />);
        await act(async () => { await Promise.resolve(); });
        heartbeat.mockClear();
        for (let i = 0; i < 5; i++) { advance(2000); fireEvent.keyDown(window); }
        expect(heartbeat).not.toHaveBeenCalled();
        advance(30_000);
        fireEvent.keyDown(window);
        await act(async () => { await Promise.resolve(); });
        expect(heartbeat).toHaveBeenCalledTimes(1);
    });

    it("does nothing for a renter, a signed-out user, or when disabled", () => {
        role = "RENTER";
        const { unmount } = render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE + MIN);
        unmount();
        role = undefined;
        const b = render(<IdleTimeout idleMs={IDLE} role={role} />);
        advance(IDLE + MIN);
        b.unmount();
        role = "TENANT_ADMIN";
        render(<IdleTimeout idleMs={0} role={role} />);
        advance(IDLE + MIN);
        expect(signOut).not.toHaveBeenCalled();
    });
});
