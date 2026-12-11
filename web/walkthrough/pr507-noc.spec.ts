import { test, expect, type Browser, type Page } from '@playwright/test';
import { randomBytes } from 'node:crypto';
import * as fs from 'node:fs';
import * as path from 'node:path';

/**
 * PR #507 — the NOC request on a contract, every new flow exercised through the
 * UI and recorded. The recording and the proof are the same run: each test
 * asserts what is on screen after each step, and a take is kept only when the
 * test passed.
 *
 * Runs against the LOCAL recording stack (Next on 3005, backend on 8085) and
 * provisions ONE disposable organisation of its own through the API: a tenant
 * admin, a second tenant admin, an accountant and a property manager assigned to
 * the first building only, six fictional renters (TEST-…, @example.invalid) and
 * eight contracts, each set up so the gate has one story to tell:
 *
 *   L1 (renter A)  vacated at the end of last month, settled and finalised: eligible.
 *   L2 (renter B)  vacated the same day, settlement NOT finalised: NOT_SETTLED.
 *   L3a (renter C) vacated and finalised, but renter C's other contract L3b has
 *                  an unreplaced bounced cheque: OTHER_CONTRACTS names L3b.
 *   L4 (renter D)  still running, every cheque so far cleared: NOT_SETTLED and
 *                  NOT_MOVED_OUT (its move-out date, the end date, is ahead).
 *   L5 (renter E)  renewed into a successor contract: RENEWED.
 *   L6a (renter F) vacated and finalised, but renter F's other contract L6b, in a
 *                  second building the manager is NOT assigned to, has an unreplaced
 *                  bounce: the manager is blocked and told only "1 other contract in
 *                  a building you do not manage owes money"; the admin sees L6b named.
 *
 * Every date is derived from the wall clock: each term starts on the first of the
 * month ten months ago, so its first four quarterly cheques are all in the past.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8085';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3005';
const TAKES_DIR = path.join(__dirname, 'takes', 'pr507-noc');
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
/** The successor of the renewed contract runs a year from the day after. */
const RENEWAL_START = iso(new Date(termStart.getFullYear() + 1, termStart.getMonth(), 1));
const RENEWAL_END = iso(new Date(termStart.getFullYear() + 2, termStart.getMonth(), 0));
/** The move-out of the vacated contracts: the end of last month. */
const MOVE_OUT = iso(new Date(NOW.getFullYear(), NOW.getMonth(), 0));
const ddmmyyyy = (s: string) => s.split('-').reverse().join('/');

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
    leases: Record<'L1' | 'L2' | 'L3a' | 'L3b' | 'L4' | 'L5' | 'L6a' | 'L6b', { id: string; unitNumber: string }>;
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
    await adminApi('POST', `/api/v1/leases/${draft.id}/cheques/numbers`, { startingNumber: String(100_000 + unitSeq * 100) });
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

const eligibility = (leaseId: string) =>
    adminApi<{ eligible: boolean; blockers: { code: string }[] }>('GET', `/api/v1/leases/${leaseId}/noc/eligibility`);
const codes = async (leaseId: string) => (await eligibility(leaseId)).blockers.map(b => b.code).sort();

// ── 00 ──────────────────────────────────────────────────────────────────────

test.describe.configure({ mode: 'serial' });

test('00 provision an organisation, four staff and eight contracts with a story each', async () => {
    expect(SUPERADMIN_EMAIL && SUPERADMIN_PASSWORD, 'set WT_SUPERADMIN_EMAIL and WT_SUPERADMIN_PASSWORD').toBeTruthy();
    const su = await api<{ id: string; role: string }>(null, 'POST', '/api/auth/login', {
        email: SUPERADMIN_EMAIL,
        password: SUPERADMIN_PASSWORD,
    });
    const superAdmin: Actor = { id: su.id, role: su.role, tenantId: null };
    const tenant = await api<{ id: string }>(superAdmin, 'POST', '/api/admin/tenants', {
        name: `WALKTHROUGH-NOC ${today()} ${SUFFIX}`,
    });
    const scoped: Actor = { ...superAdmin, tenantId: tenant.id };
    const password = RUN_PASSWORD;
    const make = async (role: string, slug: string, name: string): Promise<Cred> => {
        const email = `noc-${slug}-${SUFFIX}@example.invalid`;
        const user = await api<{ id: string }>(scoped, 'POST', '/api/admin/users', {
            name, email, password, role, tenantId: tenant.id,
        });
        return { id: user.id, email, password, name };
    };
    const admin = await make('TENANT_ADMIN', 'admin', 'Amal Admin');
    const admin2 = await make('TENANT_ADMIN', 'admin2', 'Bilal Admin');
    const accountant = await make('ACCOUNTANT', 'accountant', 'Carla Accountant');
    const manager = await make('PROPERTY_MANAGER', 'manager', 'Dev Manager');
    adminActor = { id: admin.id, role: 'TENANT_ADMIN', tenantId: tenant.id };

    await api(scoped, 'POST', '/api/v1/finance/accounts/seed');
    const property = await adminApi<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: `TEST NOC House ${SUFFIX}`,
        nameAr: `TEST NOC House ${SUFFIX}`,
        address: '1 Walkthrough Street, Dubai',
        emirate: 'DUBAI',
        type: 'RESIDENTIAL',
    });
    await api(scoped, 'POST', `/api/admin/users/${manager.id}/properties/${property.id}`);
    const mappings = await adminApi<{ role: string; accountId: string }[]>('GET', `/api/v1/properties/${property.id}/accounts`);
    const bankId = mappings.find(m => m.role === 'BANK')?.accountId;
    expect(bankId, 'the building has a bank account').toBeTruthy();

    // A second building the manager is not assigned to.
    const tower = await adminApi<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: `TEST NOC Tower ${SUFFIX}`,
        nameAr: `TEST NOC Tower ${SUFFIX}`,
        address: '2 Walkthrough Street, Dubai',
        emirate: 'DUBAI',
        type: 'RESIDENTIAL',
    });

    const [rA, rB, rC, rD, rE] = [await renter('A'), await renter('B'), await renter('C'), await renter('D'), await renter('E')];
    const rF = await renter('F');
    const L1 = await postedLease(property.id, rA.id);
    const L2 = await postedLease(property.id, rB.id);
    const L3a = await postedLease(property.id, rC.id);
    const L3b = await postedLease(property.id, rC.id);
    const L4 = await postedLease(property.id, rD.id);
    const L5 = await postedLease(property.id, rE.id);
    const L6a = await postedLease(property.id, rF.id);
    const L6b = await postedLease(tower.id, rF.id);

    // L3b and L6b: the latest cheque bounces and is not replaced.
    for (const l of [L1, L2, L3a, L4, L5, L6a]) await clearPastCheques(l.id);
    for (const l of [L3b, L6b]) {
        const past = (await chequesOf(l.id)).filter(c => c.chequeDate && c.chequeDate <= today());
        const bounced = past.sort((a, b) => (a.chequeDate! < b.chequeDate! ? 1 : -1))[0];
        await clearPastCheques(l.id, bounced.id);
        await adminApi('PUT', `/api/v1/cheques/${bounced.id}/deposit`, { date: bounced.chequeDate });
        await adminApi('PUT', `/api/v1/cheques/${bounced.id}/bounce`, { date: bounced.chequeDate, failureReason: 'BOUNCE' });
    }

    // Month-end recognition through the move-out, then the move-outs.
    await adminApi('POST', `/api/v1/finance/recognition/run?to=${MOVE_OUT}&preview=false`);
    for (const l of [L1, L2, L3a, L6a]) await terminate(l.id);
    for (const l of [L1, L3a, L6a]) await finalise(l.id, bankId!);

    // L5: renewed into a successor that goes on the books.
    const successor = await adminApi<{ id: string }>('POST', `/api/v1/leases/${L5.id}/renew`, {
        startDate: RENEWAL_START,
        endDate: RENEWAL_END,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: 60_000 }],
        carryDepositForward: true,
    });
    await adminApi('POST', `/api/v1/leases/${successor.id}/cheques/generate`, { installments: 4, foldDepositsAndFeesIntoFirst: false });
    await adminApi('POST', `/api/v1/leases/${successor.id}/cheques/numbers`, { startingNumber: '900000' });
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await adminApi('POST', `/api/v1/leases/${successor.id}/accounts/submit`, {});
    await adminApi('POST', `/api/v1/leases/${successor.id}/post`);

    fx = { tenantId: tenant.id, admin, admin2, accountant, manager, leases: { L1, L2, L3a, L3b, L4, L5, L6a, L6b } };

    // The gate, read through the API, before any screen is recorded.
    expect(await eligibility(L1.id)).toMatchObject({ eligible: true });
    expect(await codes(L2.id)).toEqual(['NOT_SETTLED']);
    expect(await codes(L3a.id)).toEqual(['OTHER_CONTRACTS']);
    expect(await codes(L4.id)).toEqual(['NOT_MOVED_OUT', 'NOT_SETTLED']);
    expect(await codes(L5.id)).toContain('RENEWED');
    expect(await codes(L6a.id)).toEqual(['OTHER_CONTRACTS']);

    // As the manager, the request is refused, and the refusal never names the other building's contract.
    const managerActor: Actor = { id: manager.id, role: 'PROPERTY_MANAGER', tenantId: tenant.id };
    const refused = await rawApi(managerActor, 'POST', `/api/v1/leases/${L6a.id}/noc`, { notes: 'TEST walkthrough' });
    expect(refused.status).toBe(400);
    const refusal = JSON.stringify(refused.body);
    expect(refusal).toContain('in a building you do not manage');
    expect(refusal).not.toContain(L6b.id);
    expect(refusal).not.toContain(L6b.unitNumber);
});

// ── 01 ──────────────────────────────────────────────────────────────────────

test('01 lifecycle: the manager requests, the accountant checks, the admin approves and downloads', async ({ browser }) => {
    const { L1 } = fx.leases;
    await flow(browser, '01-lifecycle', async page => {
        await signIn(page, fx.manager);
        let panel = await openNocPanel(page, L1.id);
        await expect(panel.getByTestId('noc-eligible')).toBeVisible();
        await page.getByTestId('noc-request').click();
        await expect(page.getByTestId('noc-request-form')).toBeVisible();
        await expect(page.getByTestId('noc-reason')).toHaveValue('TERMINATION');
        await page.locator('textarea').last().fill('Keys returned at the end of last month.');
        await pause(page);
        await page.getByTestId('noc-submit').click();
        await expect(panel.getByTestId('noc-requested')).toBeVisible();
        await expect(panel.getByTestId('noc-trail')).toContainText(`Requested by ${fx.manager.name}`);
        await expect(panel.getByTestId('noc-check')).toHaveCount(0);
        await pause(page, 1500);

        await signIn(page, fx.accountant);
        panel = await openNocPanel(page, L1.id);
        await expect(panel.getByTestId('noc-requested')).toBeVisible();
        await page.getByTestId('noc-check').click();
        await expect(panel.getByTestId('noc-checked')).toBeVisible();
        await expect(panel.getByTestId('noc-trail')).toContainText(`Checked by ${fx.accountant.name}`);
        await expect(panel.getByTestId('noc-approve')).toHaveCount(0);
        await pause(page, 1500);

        await signIn(page, fx.admin);
        panel = await openNocPanel(page, L1.id);
        await expect(panel.getByTestId('noc-checked')).toBeVisible();
        await page.getByTestId('noc-approve').click();
        const issued = panel.getByTestId('noc-issued');
        await expect(issued).toBeVisible({ timeout: 30_000 });
        await expect(issued).toContainText(/NOC-\d{2}\/1 issued on/);
        await expect(panel.getByTestId('noc-trail')).toContainText(`Approved by ${fx.admin.name}`);
        await pause(page);
        const [download] = await Promise.all([page.waitForEvent('download'), page.getByTestId('noc-download').click()]);
        expect(download.suggestedFilename()).toMatch(/^NOC-\d{2}-1\.pdf$/);
        const saved = path.join(TAKES_DIR, `01-${download.suggestedFilename()}`);
        await download.saveAs(saved);
        expect(fs.statSync(saved).size).toBeGreaterThan(5_000);
        expect(fs.readFileSync(saved).subarray(0, 4).toString()).toBe('%PDF');
        // The certificate is one of the contract's documents too.
        await expect(page.getByTestId('contract-doc-NOC')).toBeVisible();
        await page.getByTestId('contract-doc-NOC').scrollIntoViewIfNeeded();
        await pause(page, 1500);
    });
});

// ── 02 ──────────────────────────────────────────────────────────────────────

test('02 the gate refuses and says why: not settled, not moved out, the other contract, renewed, another building', async ({ browser }) => {
    const { L2, L3a, L3b, L4, L5, L6a, L6b } = fx.leases;
    await flow(browser, '02-gate-refusals', async page => {
        await signIn(page, fx.admin);

        let panel = await openNocPanel(page, L2.id);
        await expect(panel.getByTestId('noc-blocked')).toBeVisible();
        await expect(panel.getByTestId('noc-blocker-NOT_SETTLED')).toHaveText('The move-out settlement has not been finalised.');
        await expect(panel.getByTestId('noc-request')).toHaveCount(0);
        await pause(page, 1800);

        panel = await openNocPanel(page, L4.id);
        await expect(panel.getByTestId('noc-blocker-NOT_SETTLED')).toBeVisible();
        await expect(panel.getByTestId('noc-blocker-NOT_MOVED_OUT')).toHaveText(
            `The move-out date ${ddmmyyyy(TERM_END)} has not been reached.`);
        await expect(panel.getByTestId('noc-request')).toHaveCount(0);
        await pause(page, 1800);

        panel = await openNocPanel(page, L3a.id);
        const other = panel.getByTestId('noc-blocker-OTHER_CONTRACTS');
        await expect(other).toContainText('1 other contract of this tenant owes money');
        await expect(other).toContainText(`Unit ${L3b.unitNumber}`);
        await expect(other).toContainText('1 bounced cheque not replaced');
        await expect(panel.getByTestId('noc-request')).toHaveCount(0);
        await pause(page, 1800);

        panel = await openNocPanel(page, L5.id);
        await expect(panel.getByTestId('noc-blocker-RENEWED')).toContainText('The contract was renewed');
        await expect(panel.getByTestId('noc-request')).toHaveCount(0);
        await pause(page, 1800);

        // Renter F's other contract is in a building the manager does not manage: blocked, but not named.
        panel = await openNocPanel(page, L6a.id);
        let elsewhere = panel.getByTestId('noc-blocker-OTHER_CONTRACTS');
        await expect(elsewhere.getByTestId('noc-other-contract')).toContainText(`Unit ${L6b.unitNumber}`);
        await pause(page, 1500);

        await signIn(page, fx.manager);
        panel = await openNocPanel(page, L6a.id);
        elsewhere = panel.getByTestId('noc-blocker-OTHER_CONTRACTS');
        await expect(elsewhere).toContainText('1 other contract of this tenant owes money');
        await expect(elsewhere.getByTestId('noc-other-elsewhere')).toHaveText(
            '1 other contract in a building you do not manage owes money');
        await expect(elsewhere.getByTestId('noc-other-contract')).toHaveCount(0);
        await expect(elsewhere).not.toContainText(L6b.unitNumber);
        await expect(panel.getByTestId('noc-request')).toHaveCount(0);
        await pause(page, 2200);
    });
});

// ── 03 ──────────────────────────────────────────────────────────────────────

test('03 an admin revokes the issued NOC with a reason; the list shows it Revoked', async ({ browser }) => {
    const { L1 } = fx.leases;
    await flow(browser, '03-revoke', async page => {
        await signIn(page, fx.admin);
        const panel = await openNocPanel(page, L1.id);
        await expect(panel.getByTestId('noc-issued')).toBeVisible();
        await page.getByTestId('noc-revoke').click();
        const confirm = page.getByTestId('noc-revoke-confirm');
        await expect(confirm).toBeDisabled();
        await page.getByLabel('Reason for revoking (required)').fill('Issued on the wrong move-out date');
        await pause(page);
        await expect(confirm).toBeEnabled();
        await confirm.click();
        const note = panel.getByTestId('noc-last-revoked');
        await expect(note).toContainText(/NOC-\d{2}\/1 was revoked by Amal Admin/);
        await expect(note).toContainText('Issued on the wrong move-out date');
        await expect(panel.getByTestId('noc-eligible')).toBeVisible();
        await expect(panel.getByTestId('noc-request')).toBeVisible();
        await expect(page.getByTestId('contract-doc-NOC_REVOKED')).toContainText('No objection certificate (revoked)');
        await pause(page, 1500);

        await page.goto('/en/dashboard/leases/noc');
        await page.getByTestId('noc-filter-status').selectOption('REVOKED');
        await expect(page.getByRole('row').filter({ hasText: L1.unitNumber })).toContainText('Revoked');
        await pause(page, 1800);
    });
});

// ── 04 ──────────────────────────────────────────────────────────────────────

test('04 one person, one step: the requester cannot check, the checker cannot approve', async ({ browser }) => {
    const { L1 } = fx.leases;
    await flow(browser, '04-maker-checker', async page => {
        await signIn(page, fx.admin);
        let panel = await openNocPanel(page, L1.id);
        await page.getByTestId('noc-request').click();
        await page.getByTestId('noc-submit').click();
        await expect(panel.getByTestId('noc-requested')).toBeVisible();
        await expect(panel.getByTestId('noc-not-yours')).toHaveText(
            'Waiting for another person: whoever requested a NOC cannot check it, and whoever checked it cannot approve it.');
        await expect(panel.getByTestId('noc-check')).toHaveCount(0);
        // The server says the same thing to a direct call.
        const open = await adminApi<{ id: string; status: string }[]>('GET', `/api/v1/leases/${L1.id}/noc`);
        const requestId = open.find(r => r.status === 'REQUESTED')!.id;
        const refused = await rawApi(adminActor, 'POST', `/api/v1/noc-requests/${requestId}/check`, {});
        expect(refused.status).toBe(400);
        expect(JSON.stringify(refused.body)).toContain('checkerIsRequester');
        await pause(page, 1800);

        await signIn(page, fx.admin2);
        panel = await openNocPanel(page, L1.id);
        await page.getByTestId('noc-check').click();
        await expect(panel.getByTestId('noc-checked')).toBeVisible();
        await expect(panel.getByTestId('noc-not-yours')).toBeVisible();
        await expect(panel.getByTestId('noc-approve')).toHaveCount(0);
        const admin2: Actor = { id: fx.admin2.id, role: 'TENANT_ADMIN', tenantId: fx.tenantId };
        const refusedApproval = await rawApi(admin2, 'POST', `/api/v1/noc-requests/${requestId}/approve`, {});
        expect(refusedApproval.status).toBe(400);
        expect(JSON.stringify(refusedApproval.body)).toContain('approverIsChecker');
        await pause(page, 1800);
    });
});
