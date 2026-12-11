import { test, expect, type Browser, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { execFileSync } from 'node:child_process';

/**
 * The move-out letter to the security team, a second PDF from an approved NOC
 * request: every flow exercised through the UI and recorded, the PDF downloaded
 * and its text asserted. A take is kept only when its test passed.
 *
 * Runs against the LOCAL recording stack (Next on 3017, backend on 8097) and
 * provisions ONE disposable organisation through the API: three staff, one building,
 * three vacated and settled contracts (fictional renters, @example.invalid).
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8097';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3017';
const TAKES_DIR = path.join(__dirname, 'takes', 'noc-security-letter');
const SUFFIX = Math.random().toString(36).slice(2, 7);
/**
 * The stack's super admin, from the environment only (never a literal in this public file):
 * WT_SUPERADMIN_EMAIL / WT_SUPERADMIN_PASSWORD, as `tutorials/recording-stack.sh seed` uses them.
 */
const SUPERADMIN_EMAIL = process.env.WT_SUPERADMIN_EMAIL || '';
const SUPERADMIN_PASSWORD = process.env.WT_SUPERADMIN_PASSWORD || '';
/** One throwaway password for the run's own users, random each run and never written anywhere. */
const RUN_PASSWORD = `${randomBytes(12).toString('base64url')}Aa9!`;

// ── dates ───────────────────────────────────────────────────────────────────

const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const NOW = new Date();
const today = () => iso(new Date());
const termStart = new Date(NOW.getFullYear(), NOW.getMonth() - 10, 1);
const TERM_START = iso(termStart);
const TERM_END = iso(new Date(termStart.getFullYear() + 1, termStart.getMonth(), 0));
/** The move-out of the vacated contracts: the end of last month. */
const MOVE_OUT = iso(new Date(NOW.getFullYear(), NOW.getMonth(), 0));

// ── provisioning client ─────────────────────────────────────────────────────

type Actor = { id: string; role: string; tenantId: string | null };

/**
 * The stack's internal-proxy secret, read from the clone's gitignored .env.backend
 * (or the environment) and held in memory only: once it is set, the backend lets
 * only the web proxy assert SUPER_ADMIN, and provisioning an organisation needs it.
 */
const INTERNAL_PROXY_SECRET = (() => {
    if (process.env.INTERNAL_PROXY_SECRET) return process.env.INTERNAL_PROXY_SECRET;
    try {
        const env = fs.readFileSync(path.join(__dirname, '..', '..', '.env.backend'), 'utf8');
        const line = env.split('\n').find(l => l.startsWith('INTERNAL_PROXY_SECRET='));
        return line ? line.slice('INTERNAL_PROXY_SECRET='.length).trim().replace(/^["']|["']$/g, '') : '';
    } catch {
        return '';
    }
})();

function headersFor(actor: Actor | null): Record<string, string> {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (actor?.role === 'SUPER_ADMIN' && INTERNAL_PROXY_SECRET) headers['X-Internal-Auth'] = INTERNAL_PROXY_SECRET;
    if (actor) {
        headers['X-User-Id'] = actor.id;
        headers['X-User-Role'] = actor.role;
        if (actor.tenantId) {
            headers['X-Tenant-Id'] = actor.tenantId;
            headers['X-User-Tenant-Id'] = actor.tenantId;
        }
    }
    return headers;
}

async function rawApi(actor: Actor | null, method: string, apiPath: string, body?: unknown) {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: headersFor(actor),
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    let parsed: unknown = text;
    try {
        parsed = JSON.parse(text);
    } catch {
        /* a non-JSON body is its own answer */
    }
    return { status: res.status, body: parsed as Record<string, unknown> };
}

async function api<T>(actor: Actor | null, method: string, apiPath: string, body?: unknown): Promise<T> {
    let res = await rawApi(actor, method, apiPath, body);
    // A contract's row lock is taken with NOWAIT; a background step that still
    // holds it answers "being posted by another request". Wait and ask again.
    for (let i = 0; i < 15 && res.status === 400 && /another request/.test(JSON.stringify(res.body)); i++) {
        await new Promise(r => setTimeout(r, 2000));
        res = await rawApi(actor, method, apiPath, body);
    }
    if (res.status >= 400) {
        throw new Error(`${method} ${apiPath} failed (${res.status}): ${JSON.stringify(res.body).slice(0, 600)}`);
    }
    return res.body as T;
}

type Cred = { id: string; email: string; password: string; name: string };
type ChequeRow = { id: string; seqNo: number; amount: number; status: string; chequeDate: string | null };

type Fixtures = {
    tenantId: string;
    admin: Cred;
    admin2: Cred;
    accountant: Cred;
    manager: Cred;
    leases: Record<'L1' | 'L2' | 'L3', { id: string; unitNumber: string }>;
};

let fx: Fixtures;
let adminActor: Actor;

const adminApi = <T>(method: string, apiPath: string, body?: unknown) => api<T>(adminActor, method, apiPath, body);

// ── recording ───────────────────────────────────────────────────────────────

type Take = { page: Page; close: (keep: boolean) => Promise<void> };

async function recorded(browser: Browser, takeName: string): Promise<Take> {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const context = await browser.newContext({
        baseURL: BASE_URL,
        viewport: { width: 1440, height: 900 },
        recordVideo: { dir: TAKES_DIR, size: { width: 1440, height: 900 } },
    });
    await context.addInitScript(() => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(['admin-onboarding']));
        } catch {
            /* storage unavailable */
        }
    });
    const page = await context.newPage();
    return {
        page,
        close: async (keep: boolean) => {
            const video = page.video();
            await context.close();
            if (!video) return;
            const raw = await video.path();
            // A failed flow's take is kept only for diagnosis, named so it can never pass for proof.
            fs.renameSync(raw, path.join(TAKES_DIR, keep ? `${takeName}.webm` : `${takeName}-FAILED.webm`));
        },
    };
}

/** Runs one flow in its own recorded context; the take is kept only if the flow passed. */
async function flow(browser: Browser, takeName: string, body: (page: Page) => Promise<void>) {
    const { page, close } = await recorded(browser, takeName);
    let ok = false;
    try {
        await body(page);
        ok = true;
    } finally {
        await close(ok);
    }
}

async function signIn(page: Page, who: Cred) {
    // Leave the app first: clearing the session under a live page makes it redirect
    // to the login on its own, racing (and aborting) the navigation below.
    await page.goto('about:blank');
    await page.context().clearCookies();
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(who.email);
    await page.locator('#login-password').fill(who.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await pause(page);
}

const pause = (page: Page, ms = 900) => page.waitForTimeout(ms);

/** The contract's Documents tab, where the NOC panel lives. */
async function openNocPanel(page: Page, leaseId: string) {
    await page.goto(`/en/dashboard/leases/${leaseId}?tab=documents`);
    const panel = page.getByTestId('noc-panel');
    await expect(panel).toBeVisible({ timeout: 30_000 });
    await panel.scrollIntoViewIfNeeded();
    await pause(page);
    return panel;
}

// ── fixture contracts ───────────────────────────────────────────────────────

let unitSeq = 0;
let renterSeq = 0;

async function renter(label: string) {
    renterSeq += 1;
    const name = `TEST-${label} ${SUFFIX}`;
    return api<{ id: string }>(adminActor, 'POST', '/api/v1/renters', {
        nameEn: name,
        nameAr: name,
        email: `noc-${label.toLowerCase()}-${SUFFIX}@example.invalid`,
        phone: `+9715000${String(Date.now()).slice(-3)}${pad(renterSeq)}`,
        primaryLanguage: 'EN',
        createPortalAccount: false,
    });
}

const chequesOf = (leaseId: string) => adminApi<ChequeRow[]>('GET', `/api/v1/leases/${leaseId}/cheques`);

async function postedLease(propertyId: string, renterId: string) {
    unitSeq += 1;
    const unitNumber = `N${SUFFIX.toUpperCase()}-${unitSeq}`;
    const unit = await adminApi<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId },
        unitNumber,
        type: 'BHK1',
        sizeSqft: 900,
        expectedRent: 60_000,
    });
    const draft = await adminApi<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id,
        renterId,
        contractDate: TERM_START,
        startDate: TERM_START,
        endDate: TERM_END,
        paymentTerms: 4,
        paymentMethod: 'CHEQUE',
        depositPaymentMethod: 'CHEQUE',
        lines: [
            { chargeTypeCode: 'RENT', grossAmount: 60_000 },
            { chargeTypeCode: 'SECURITY_DEPOSIT', grossAmount: 3_000 },
        ],
    });
    await adminApi('POST', `/api/v1/leases/${draft.id}/cheques/generate`, {
        installments: 4,
        foldDepositsAndFeesIntoFirst: false,
    });
    await adminApi('POST', `/api/v1/leases/${draft.id}/cheques/numbers`, { startingNumber: String(100_000 + unitSeq * 100), routingNumber: '033020515', accountNo: '0011223344556' });
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await adminApi('POST', `/api/v1/leases/${draft.id}/accounts/submit`, {});
    const posted = await adminApi<{ lease: { status: string } }>('POST', `/api/v1/leases/${draft.id}/post`);
    expect(posted.lease.status).toBe('ACTIVE');
    return { id: draft.id, unitNumber };
}

/** Banks every cheque dated on or before today, except the one the caller wants to bounce. */
async function clearPastCheques(leaseId: string, except?: string) {
    for (const c of await chequesOf(leaseId)) {
        if (c.id === except || !c.chequeDate || c.chequeDate > today()) continue;
        await adminApi('PUT', `/api/v1/cheques/${c.id}/deposit`, { date: c.chequeDate });
        await adminApi('PUT', `/api/v1/cheques/${c.id}/clear`, { date: c.chequeDate });
    }
}

async function terminate(leaseId: string) {
    const future = (await chequesOf(leaseId)).filter(c => c.chequeDate && c.chequeDate > MOVE_OUT && c.status !== 'CLEARED');
    await adminApi('POST', `/api/v1/leases/${leaseId}/terminate`, {
        terminationDate: MOVE_OUT,
        returnChequeIds: future.map(c => c.id),
        keepChequeIds: [],
        notes: 'TEST walkthrough move-out',
    });
}

async function finalise(leaseId: string, bankId: string) {
    await adminApi('POST', `/api/v1/leases/${leaseId}/settlement/draft`, { deductions: [] });
    const preview = await adminApi<{ netRefund: number }>('GET', `/api/v1/leases/${leaseId}/settlement/preview`);
    await adminApi('POST', `/api/v1/leases/${leaseId}/settlement/finalize`, {
        settlementDate: MOVE_OUT,
        refundBankAccountId: bankId,
        acknowledgeOutstanding: true,
        expectedNetRefund: preview.netRefund,
    });
}


/** The text of a downloaded PDF, whitespace folded. */
function pdfText(file: string): string {
    return execFileSync('pdftotext', ['-layout', file, '-'], { encoding: 'utf8' }).replace(/\s+/g, ' ');
}

/** The month's prefix of a letter reference, as the server forms it (Asia/Dubai calendar). */
const monthPrefix = () => {
    const d = new Date(new Date().toLocaleString('en-US', { timeZone: 'Asia/Dubai' }));
    return `${d.getFullYear()}/${pad(d.getMonth() + 1)}`;
};

const ORG_NAME_TAG = `WALKTHROUGH-LETTER ${today()} ${SUFFIX}`;

/** Request (manager), check (accountant), approve (admin) through the UI; returns the page on the issued panel. */
async function approveThroughUi(page: Page, leaseId: string) {
    await signIn(page, fx.manager);
    let panel = await openNocPanel(page, leaseId);
    await page.getByTestId('noc-request').click();
    await page.getByTestId('noc-submit').click();
    await expect(panel.getByTestId('noc-requested')).toBeVisible();
    await pause(page);
    await signIn(page, fx.accountant);
    panel = await openNocPanel(page, leaseId);
    await page.getByTestId('noc-check').click();
    await expect(panel.getByTestId('noc-checked')).toBeVisible();
    await pause(page);
    await signIn(page, fx.admin);
    panel = await openNocPanel(page, leaseId);
    await page.getByTestId('noc-approve').click();
    await expect(panel.getByTestId('noc-issued')).toBeVisible({ timeout: 30_000 });
    await pause(page);
    return panel;
}

async function downloadLetter(page: Page, takeFile: string) {
    const [download] = await Promise.all([page.waitForEvent('download'), page.getByTestId('noc-security-letter').click()]);
    const saved = path.join(TAKES_DIR, takeFile);
    await download.saveAs(saved);
    expect(fs.readFileSync(saved).subarray(0, 4).toString()).toBe('%PDF');
    return { saved, name: download.suggestedFilename() };
}

test.describe.configure({ mode: 'serial' });

test('00 provision an organisation, three staff and three vacated contracts', async () => {
    expect(SUPERADMIN_EMAIL && SUPERADMIN_PASSWORD, 'set WT_SUPERADMIN_EMAIL and WT_SUPERADMIN_PASSWORD').toBeTruthy();
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const su = await api<{ id: string; role: string }>(null, 'POST', '/api/auth/login', {
        email: SUPERADMIN_EMAIL,
        password: SUPERADMIN_PASSWORD,
    });
    const superAdmin: Actor = { id: su.id, role: su.role, tenantId: null };
    const tenant = await api<{ id: string }>(superAdmin, 'POST', '/api/admin/tenants', { name: ORG_NAME_TAG });
    // The letterhead and footer come from the organisation's settings.
    await api(superAdmin, 'PUT', `/api/admin/tenants/${tenant.id}`, {
        address: 'Office 12, Example Tower, Sample Street, Dubai, UAE',
        phone: '+971 4 000 0000',
    });
    const scoped: Actor = { ...superAdmin, tenantId: tenant.id };
    const password = RUN_PASSWORD;
    const make = async (role: string, slug: string, name: string): Promise<Cred> => {
        const email = `letter-${slug}-${SUFFIX}@example.invalid`;
        const user = await api<{ id: string }>(scoped, 'POST', '/api/admin/users', {
            name, email, password, role, tenantId: tenant.id,
        });
        return { id: user.id, email, password, name };
    };
    const admin = await make('TENANT_ADMIN', 'admin', 'Amal Admin');
    const accountant = await make('ACCOUNTANT', 'accountant', 'Carla Accountant');
    const manager = await make('PROPERTY_MANAGER', 'manager', 'Dev Manager');
    adminActor = { id: admin.id, role: 'TENANT_ADMIN', tenantId: tenant.id };

    await api(scoped, 'POST', '/api/v1/finance/accounts/seed');
    const property = await adminApi<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: `TEST Letter House ${SUFFIX}`,
        nameAr: `TEST Letter House ${SUFFIX}`,
        address: '1 Walkthrough Street, Dubai',
        emirate: 'DUBAI',
        type: 'RESIDENTIAL',
    });
    await api(scoped, 'POST', `/api/admin/users/${manager.id}/properties/${property.id}`);
    const mappings = await adminApi<{ role: string; accountId: string }[]>('GET', `/api/v1/properties/${property.id}/accounts`);
    const bankId = mappings.find(m => m.role === 'BANK')?.accountId;
    expect(bankId, 'the building has a bank account').toBeTruthy();

    const leases = [];
    for (const label of ['A', 'B', 'C']) {
        const r = await renter(label);
        const l = await postedLease(property.id, r.id);
        await clearPastCheques(l.id);
        leases.push(l);
    }
    await adminApi('POST', `/api/v1/finance/recognition/run?to=${MOVE_OUT}&preview=false`);
    for (const l of leases) await terminate(l.id);
    for (const l of leases) await finalise(l.id, bankId!);

    fx = { tenantId: tenant.id, admin, admin2: admin, accountant, manager, leases: { L1: leases[0], L2: leases[1], L3: leases[2] } };
    for (const l of leases) {
        expect(await adminApi<{ eligible: boolean }>('GET', `/api/v1/leases/${l.id}/noc/eligibility`)).toMatchObject({ eligible: true });
    }
});

test('01 approve a request, download the security letter, read its text', async ({ browser }) => {
    const { L1 } = fx.leases;
    await flow(browser, '01-letter', async page => {
        const panel = await approveThroughUi(page, L1.id);
        await expect(panel.getByTestId('noc-download')).toBeVisible();
        await expect(panel.getByTestId('noc-security-letter')).toHaveText('Security letter');
        const { saved, name } = await downloadLetter(page, '01-security-letter.pdf');
        expect(name).toBe(`NOC-security-letter-${monthPrefix().replace('/', '-')}-001.pdf`);
        const text = pdfText(saved);
        expect(text).toContain('Dear Security Team');
        expect(text).toContain(`Ref: ${monthPrefix()}/001`);
        expect(text).toContain(`TEST-A ${SUFFIX}`);
        expect(text).toContain(`TEST Letter House ${SUFFIX}`);
        expect(text).toContain(L1.unitNumber);
        expect(text).toContain(MOVE_OUT.split('-').reverse().join('-'));
        expect(text).toContain('All payments cleared');
        expect(text).toContain(`Verified: ${fx.accountant.name}`);
        expect(text).toContain(`Approved: ${fx.admin.name}`);
        expect(text).toContain(ORG_NAME_TAG);
        expect(text).toContain('Office 12, Example Tower');
        expect(text).toContain('+971 4 000 0000');
        await pause(page, 1500);
        // A second download is the same letter, the same number.
        const again = await downloadLetter(page, '01-security-letter-again.pdf');
        expect(pdfText(again.saved)).toContain(`Ref: ${monthPrefix()}/001`);
        await pause(page, 1500);
    });
});

test('02 a second approval gets the next reference number, from the list page too', async ({ browser }) => {
    const { L2 } = fx.leases;
    await flow(browser, '02-next-number', async page => {
        await approveThroughUi(page, L2.id);
        const { saved } = await downloadLetter(page, '02-security-letter.pdf');
        expect(pdfText(saved)).toContain(`Ref: ${monthPrefix()}/002`);
        expect(pdfText(saved)).toContain(`TEST-B ${SUFFIX}`);
        await pause(page, 1200);

        await page.goto('/en/dashboard/leases/noc');
        await page.getByTestId('noc-filter-status').selectOption('APPROVED');
        const row = page.getByRole('row').filter({ hasText: L2.unitNumber });
        await expect(row).toBeVisible();
        const [dl] = await Promise.all([page.waitForEvent('download'), row.getByTestId('noc-security-letter').click()]);
        const listSaved = path.join(TAKES_DIR, '02-security-letter-from-list.pdf');
        await dl.saveAs(listSaved);
        expect(pdfText(listSaved)).toContain(`Ref: ${monthPrefix()}/002`);
        await pause(page, 1500);
    });
});

test('03 a revoked request has no letter: no button, and the server refuses', async ({ browser }) => {
    const { L3 } = fx.leases;
    const actor = (c: Cred, role: string): Actor => ({ id: c.id, role, tenantId: fx.tenantId });
    // Approved by the API (three people), so the take shows what comes after.
    const r = await api<{ id: string }>(actor(fx.manager, 'PROPERTY_MANAGER'), 'POST', `/api/v1/leases/${L3.id}/noc`, { notes: 'TEST walkthrough' });
    await api(actor(fx.accountant, 'ACCOUNTANT'), 'POST', `/api/v1/noc-requests/${r.id}/check`, {});
    await api(actor(fx.admin, 'TENANT_ADMIN'), 'POST', `/api/v1/noc-requests/${r.id}/approve`, {});
    await flow(browser, '03-revoked', async page => {
        await signIn(page, fx.admin);
        const panel = await openNocPanel(page, L3.id);
        await expect(panel.getByTestId('noc-security-letter')).toBeVisible();
        await page.getByTestId('noc-revoke').click();
        await page.getByLabel('Reason for revoking (required)').fill('Issued on the wrong move-out date');
        await pause(page);
        await page.getByTestId('noc-revoke-confirm').click();
        await expect(panel.getByTestId('noc-last-revoked')).toBeVisible();
        await expect(panel.getByTestId('noc-security-letter')).toHaveCount(0);
        await expect(panel.getByTestId('noc-download')).toHaveCount(0);
        const refused = await rawApi(actor(fx.admin, 'TENANT_ADMIN'), 'GET', `/api/v1/noc-requests/${r.id}/security-letter`);
        expect(refused.status).toBeGreaterThanOrEqual(400);
        expect(refused.status).toBeLessThan(500);
        expect(JSON.stringify(refused.body)).toContain('noc.letterNotAvailable');
        await pause(page, 1800);

        await page.goto('/en/dashboard/leases/noc');
        await page.getByTestId('noc-filter-status').selectOption('REVOKED');
        const row = page.getByRole('row').filter({ hasText: L3.unitNumber });
        await expect(row).toContainText('Revoked');
        await expect(row.getByTestId('noc-security-letter')).toHaveCount(0);
        await pause(page, 1800);
    });
});
