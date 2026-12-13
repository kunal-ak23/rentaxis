import { test, expect, type Page, type Response } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';

/**
 * Header-trust P0 — the backend on APP_AUTH_LEGACY_HEADERS=internal. The proof
 * and the recording are the same run.
 *
 *   1. The website still works: the web server authenticates to the backend with
 *      the legacy headers plus X-Internal-Auth, so a tenant admin's dashboard,
 *      contracts, a contract, accounting reports and a property's parking tab all
 *      load with data and not one 401; then a renter's portal does too.
 *   2. The hole is closed: three direct calls to the backend port (no web server
 *      in between), asserted on their real status codes and shown on screen:
 *      forged real-user headers with no token, the same with a valid Bearer, and
 *      forged headers with a wrong X-Internal-Auth.
 *   3. A mobile-style client: API login as a renter, then the token plus the old
 *      headers (what rentaxis_core's AuthInterceptor sends) on a renter endpoint.
 *
 * Runs against the local recording stack (web 3012, backend 8092 by default)
 * started with APP_AUTH_LEGACY_HEADERS=internal and seeded with the fictional
 * "Oasis Crest Properties". Logins come from the seed manifest
 * (TUTORIAL_SEED_MANIFEST, gitignored). No password, token or secret is written
 * to disk or put on screen: probe pages show "Bearer <redacted>".
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8092';
const MANIFEST_PATH = process.env.TUTORIAL_SEED_MANIFEST
    || path.join(__dirname, '..', '..', 'tutorials', 'work', 'seed', 'authp2.out.json');
const TAKES = path.join(__dirname, 'takes', 'auth-internal');

type Login = { email: string; password: string };
type Manifest = {
    tenant: { id: string; name: string };
    adminLogin: Login;
    renterLogins: { name: string; email: string; password: string }[];
    properties: Record<string, string>;
    parkingSpotNumber: string;
    leases: Record<string, string>;
    leaseStatus: Record<string, string>;
};

const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

type Identity = { id: string; role: string; tenantId: string; token: string };

async function apiLogin(login: Login): Promise<Identity> {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: login.email, password: login.password }),
    });
    expect(res.status, 'API login').toBe(200);
    const u = await res.json();
    expect(u.token, 'login issues a bearer token (APP_AUTH_TOKEN_SECRET is set)').toBeTruthy();
    return { id: String(u.id), role: u.role, tenantId: String(u.tenantId), token: u.token };
}

function legacyHeaders(who: Identity): Record<string, string> {
    return {
        'X-User-Id': who.id,
        'X-User-Role': who.role,
        'X-Tenant-Id': who.tenantId,
        'X-User-Tenant-Id': who.tenantId,
    };
}

type Probe = {
    title: string;
    path: string;
    shown: string[];
    expected: number;
    status: number;
    reason: string | null;
    summary: string;
};

async function probe(title: string, apiPath: string, headers: Record<string, string>, expected: number): Promise<Probe> {
    const res = await fetch(`${BACKEND}${apiPath}`, { headers });
    const text = await res.text();
    let summary = '';
    if (res.ok) {
        try {
            const body = JSON.parse(text);
            const rows = Array.isArray(body) ? body : (body.content ?? body.items ?? []);
            summary = `${Array.isArray(rows) ? rows.length : '?'} record(s) returned`;
        } catch {
            summary = `${text.length} bytes returned`;
        }
    } else {
        summary = 'no data returned';
    }
    const shown = Object.entries(headers).map(([k, v]) =>
        k === 'Authorization' ? `${k}: Bearer <redacted>`
            : k === 'X-Internal-Auth' ? `${k}: <wrong value>`
                : `${k}: ${v}`);
    return {
        title, path: apiPath, shown, expected, status: res.status,
        reason: res.headers.get('X-Auth-Reason'), summary,
    };
}

const esc = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');

/** A terminal-style page of probe results, for the video. The assertions come from the calls. */
async function showProbes(page: Page, heading: string, intro: string, probes: Probe[]) {
    const rows = probes.map((p, i) => {
        const pass = p.status === p.expected;
        return `<section class="${pass ? 'ok' : 'bad'}" data-testid="probe-${i + 1}">
<h2>${i + 1}. ${esc(p.title)}</h2>
<pre>$ curl ${esc(BACKEND + p.path)} \\
${p.shown.map(h => `    -H '${esc(h)}'`).join(' \\\n')}</pre>
<p class="result">HTTP <b data-testid="probe-${i + 1}-status">${p.status}</b>${p.reason ? ` &nbsp;X-Auth-Reason: ${esc(p.reason)}` : ''}
 &nbsp;·&nbsp; ${esc(p.summary)} &nbsp;·&nbsp; expected ${p.expected} &nbsp;<span class="verdict">${pass ? 'PASS' : 'FAIL'}</span></p>
</section>`;
    }).join('\n');
    const html = `<!doctype html><html><head><meta charset="utf-8"><title>${esc(heading)}</title><style>
body{background:#111;color:#eee;font:15px/1.45 ui-monospace,Menlo,Consolas,monospace;margin:0;padding:28px 40px}
h1{color:#EEC046;font-size:22px;margin:0 0 6px} .intro{color:#aaa;margin:0 0 18px}
section{border:1px solid #333;border-left:6px solid #555;border-radius:6px;padding:10px 16px;margin:0 0 14px;background:#1b1b1b}
section.ok{border-left-color:#3fb950} section.bad{border-left-color:#f85149}
h2{font-size:16px;margin:0 0 6px;color:#fff} pre{margin:0 0 6px;color:#9cdcfe;white-space:pre-wrap}
.result b{font-size:18px} .ok .verdict{color:#3fb950;font-weight:bold} .bad .verdict{color:#f85149;font-weight:bold}
</style></head><body><h1>${esc(heading)}</h1><p class="intro">${esc(intro)}</p>${rows}</body></html>`;
    await page.goto(`data:text/html;charset=utf-8,${encodeURIComponent(html)}`);
    for (let i = 0; i < probes.length; i++) {
        await expect(page.getByTestId(`probe-${i + 1}-status`)).toHaveText(String(probes[i].status));
        await page.waitForTimeout(1500);
    }
    await page.waitForTimeout(2500);
}

// ── UI helpers ──────────────────────────────────────────────────────────────

/** Every backend answer the browser sees through the web proxy; a 401 fails the flow. */
function watch401s(page: Page): string[] {
    const seen: string[] = [];
    page.on('response', (res: Response) => {
        const url = res.url();
        if (url.includes('/api/proxy/') && res.status() === 401) {
            seen.push(`${res.status()} ${new URL(url).pathname}`);
        }
    });
    return seen;
}

async function signIn(page: Page, login: Login, landing: RegExp) {
    await page.addInitScript(() => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed',
                JSON.stringify(['admin-onboarding', 'renter-onboarding']));
        } catch {
            /* storage unavailable */
        }
    });
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(login.email);
    // A password input: the video shows dots, never the value.
    await expect(page.locator('#login-password')).toHaveAttribute('type', 'password');
    await page.locator('#login-password').fill(login.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(landing, { timeout: 60_000 });
}

async function settle(page: Page, ms = 1500) {
    await page.waitForLoadState('networkidle').catch(() => { /* long-polling pages never idle */ });
    await page.waitForTimeout(ms);
}

async function expectNoErrorBanner(page: Page) {
    await expect(page.getByText(/unauthori[sz]ed|session (has )?ended|sign in again/i)).toHaveCount(0);
}

test.beforeAll(() => {
    fs.mkdirSync(TAKES, { recursive: true });
});

// ── 1. The website still works ──────────────────────────────────────────────

test('1 the website still works: admin dashboard, contracts, reports, parking; renter portal', async ({ page }) => {
    const unauthorized = watch401s(page);

    await signIn(page, manifest.adminLogin, /\/dashboard/);
    await settle(page);
    await expect(page.getByRole('heading').first()).toBeVisible();
    await expect(page.getByText(manifest.tenant.name).first()).toBeVisible();
    await expectNoErrorBanner(page);

    // Contracts list, then one contract: an ACTIVE seeded one, found by its renter's name.
    const [leaseKey, leaseId] = Object.entries(manifest.leases).find(([k]) => manifest.leaseStatus[k] === 'ACTIVE')!;
    const leaseRenter = manifest.renterLogins.find(r => r.name.toLowerCase().includes(leaseKey.toLowerCase()))!;
    await page.goto('/en/dashboard/leases');
    await settle(page);
    await expect(page.getByText(leaseRenter.name).first()).toBeVisible();
    await expectNoErrorBanner(page);
    // The row's "View" action sits in a menu; open the contract by its URL.
    await page.goto(`/en/dashboard/leases/${leaseId}`);
    await settle(page);
    await expect(page.getByText(leaseRenter.name).first()).toBeVisible();
    await expect(page.getByText(/AED/).first()).toBeVisible();
    await expectNoErrorBanner(page);

    // Accounting reports: the company P&L and the balance sheet.
    await page.goto('/en/dashboard/finance/reports/company-pl');
    await settle(page);
    await expect(page.getByText(/revenue|income/i).first()).toBeVisible();
    await expectNoErrorBanner(page);
    await page.goto('/en/dashboard/finance/reports/balance-sheet');
    await settle(page);
    await expect(page.getByText(/assets/i).first()).toBeVisible();
    await expectNoErrorBanner(page);

    // A property's parking tab.
    const propertyId = Object.values(manifest.properties)[0];
    await page.goto(`/en/dashboard/properties/${propertyId}`);
    await settle(page);
    await page.getByRole('button', { name: /^parking$/i }).first().click();
    await settle(page);
    await expect(page.getByText(manifest.parkingSpotNumber, { exact: true }).first()).toBeVisible();
    await expectNoErrorBanner(page);

    expect(unauthorized, 'no backend 401 behind the admin pages').toEqual([]);

    // The renter's portal, in a fresh session.
    await page.context().clearCookies();
    const renter = manifest.renterLogins[0];
    await signIn(page, renter, /\/dashboard\/renter-portal/);
    await settle(page, 2500);
    // Data, not navigation: the renter's own contract amounts.
    await expect(page.getByText(/AED\s?[\d,]+/).first()).toBeVisible({ timeout: 30_000 });
    await expectNoErrorBanner(page);
    await page.goto('/en/dashboard/renter-portal/payments');
    await settle(page, 2500);
    await expect(page.getByText(/AED\s?[\d,]+/).first()).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText(/Rent - 1st Installment/i).first()).toBeVisible();
    await expectNoErrorBanner(page);

    expect(unauthorized, 'no backend 401 behind any page').toEqual([]);
});

// ── 2. The hole is closed ───────────────────────────────────────────────────

test('2 the hole is closed: direct backend probes', async ({ page }) => {
    const admin = await apiLogin(manifest.adminLogin);
    const forged = legacyHeaders(admin);

    const probes = [
        await probe('Forged real-user headers, no token (the P0 exploit)',
            '/api/v1/properties', forged, 401),
        await probe('The same headers with a valid Bearer token',
            '/api/v1/properties', { ...forged, Authorization: `Bearer ${admin.token}` }, 200),
        await probe('Forged headers with a wrong X-Internal-Auth',
            '/api/v1/properties', { ...forged, 'X-Internal-Auth': 'not-the-web-servers-secret' }, 401),
    ];

    expect(probes[0].status).toBe(401);
    expect(probes[0].reason).toBe('LEGACY_DENIED');
    expect(probes[1].status).toBe(200);
    expect(probes[1].summary).toMatch(/^[1-9]\d* record/);
    expect(probes[2].status).toBe(401);
    expect(probes[2].reason).toBe('LEGACY_DENIED');

    await showProbes(page,
        'Backend :8092 — APP_AUTH_LEGACY_HEADERS=internal',
        `Direct calls to the backend, bypassing the web server. The X-User-Id and tenant are the real ids of the `
        + `tenant admin of ${manifest.tenant.name}.`,
        probes);
});

// ── 3. Mobile-style client ──────────────────────────────────────────────────

test('3 a mobile-style client: renter token plus the old headers', async ({ page }) => {
    const renter = await apiLogin(manifest.renterLogins[0]);
    expect(renter.role).toBe('RENTER');

    const probes = [
        await probe('Renter app after login: Bearer token plus the old X-User-* headers',
            '/api/v1/leases/my-leases', { Authorization: `Bearer ${renter.token}`, ...legacyHeaders(renter) }, 200),
        await probe('Renter app, same call for payments',
            '/api/v1/online-payments/my-payments', { Authorization: `Bearer ${renter.token}`, ...legacyHeaders(renter) }, 200),
        await probe('An old build with no token (logged in before 24 Sep 2026): one 401, then it signs in again',
            '/api/v1/leases/my-leases', legacyHeaders(renter), 401),
    ];

    expect(probes[0].status).toBe(200);
    expect(probes[0].summary).toMatch(/^[1-9]\d* record/);
    expect(probes[1].status).toBe(200);
    expect(probes[2].status).toBe(401);
    expect(probes[2].reason).toBe('LEGACY_DENIED');

    await showProbes(page,
        'Mobile-style client — renter of ' + manifest.tenant.name,
        'What rentaxis_core AuthInterceptor sends: Authorization: Bearer plus the legacy headers.',
        probes);
});
