import { describe, expect, it } from "vitest";
import type { JWT } from "next-auth/jwt";
import { IDLE_SERVER_GRACE_MS, isIdleExpired, parseIdleMinutes } from "../idle";
import { resolveBackendIdentity } from "../backendIdentity";

const MIN = 60_000;
const NOW = 1_800_000_000_000;

describe("parseIdleMinutes", () => {
    it("defaults to 15, accepts a number, 0 disables, junk falls back", () => {
        expect(parseIdleMinutes(undefined)).toBe(15);
        expect(parseIdleMinutes("")).toBe(15);
        expect(parseIdleMinutes("30")).toBe(30);
        expect(parseIdleMinutes("0")).toBe(0);
        expect(parseIdleMinutes("abc")).toBe(15);
        expect(parseIdleMinutes("-5")).toBe(15);
        expect(parseIdleMinutes("0.5")).toBe(1);
        expect(parseIdleMinutes("7.9")).toBe(7);
    });
});

describe("isIdleExpired", () => {
    const staff = { role: "TENANT_ADMIN" };
    it("expires a staff token only after the window plus grace", () => {
        const idle = 15 * MIN;
        expect(isIdleExpired({ ...staff, activeAt: NOW - idle }, idle, NOW)).toBe(false);
        expect(isIdleExpired({ ...staff, activeAt: NOW - idle - IDLE_SERVER_GRACE_MS }, idle, NOW)).toBe(false);
        expect(isIdleExpired({ ...staff, activeAt: NOW - idle - IDLE_SERVER_GRACE_MS - 1 }, idle, NOW)).toBe(true);
    });
    it("spares renters, unstamped tokens, and a disabled timeout", () => {
        const old = NOW - 24 * 60 * MIN;
        expect(isIdleExpired({ role: "RENTER", activeAt: old }, 15 * MIN, NOW)).toBe(false);
        expect(isIdleExpired({ role: "SECURITY_GUARD", activeAt: old }, 15 * MIN, NOW)).toBe(false);
        expect(isIdleExpired(staff, 15 * MIN, NOW)).toBe(false);
        expect(isIdleExpired({ ...staff, activeAt: old }, 0, NOW)).toBe(false);
    });
});

describe("resolveBackendIdentity with the idle window", () => {
    const base = { cookieTenant: undefined, expectedTenant: null, method: "GET", internalProxySecret: undefined };
    it("ends an idle staff session, keeps an active one", () => {
        const tok = (activeAt: number, role = "TENANT_ADMIN") => ({ id: "u", role, tenantId: "t", activeAt }) as unknown as JWT;
        expect(resolveBackendIdentity({ ...base, token: tok(Date.now() - 20 * MIN) }).kind).toBe("session-ended");
        expect(resolveBackendIdentity({ ...base, token: tok(Date.now() - 1 * MIN) }).kind).toBe("ok");
        expect(resolveBackendIdentity({ ...base, token: tok(Date.now() - 600 * MIN, "RENTER") }).kind).toBe("ok");
    });
});
