import { expect, test, type BrowserContext, type Page } from '@playwright/test';
import crypto from 'node:crypto';
import fs from 'node:fs';

/**
 * Leasing-to-accounts handover of the contract file (client item B1), one take per flow:
 *
 *   01  a contract's file moves through every stage, each step by the role that owns it
 *       (property manager submits; the accountant verifies, sends the cheques, files);
 *   02  the contract-files list, opening on the files still with leasing; a contract
 *       posted before go-live is Filed, with the "Filed before handover tracking" line;
 *   03  refusals: incomplete checklist, an unknown checklist item (server), wrong role
 *       (UI and server), a step out of order (server, and a stale screen in the UI), and
 *       a return without a note;
 *   04  the renter portal shows none of it, and the renter's API calls are refused.
 *
 * Credentials come from the seed manifest at run time (never written anywhere); the
 * accountant the seed lacks is created here with a random password held in memory.
 *
 * Go-live as the record script sets it up: changeset 207's backfill SQL ran over the seed
 * (every posted contract Filed), then the main and refusal contracts' rows were cleared so
 * they stand for contracts posted after go-live. The older one keeps its backfilled file.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8089';
const MANIFEST = process.env.WT_SEED_MANIFEST;
const PAUSE = Number(process.env.WT_PAUSE ?? 800);

type Login = { email: string; password: string };
type Actor = { id: string; role: string; tenantId: string; token?: string };
type Handover = { stage: string; expectedChequeCount: number; history: { toStage: string; systemNote?: string | null }[] };

// One ordered story: a failure stops the run (and the retake starts from reset tables),
// rather than restarting the worker and re-running beforeAll against a half-moved file.
test.describe.configure({ mode: 'serial' });

let admin: Actor;
let manager: Login;
let managerName = '';
let accountant: Login;
const accountantName = 'TEST-Huda Accounts';
let renter: Login;
let leases: { main: string; refusal: string; older: string };
let renterNames: { main: string; refusal: string; older: string };
let expectedCheques = 0;

function headers(actor: Actor | null): Record<string, string> {
    const h: Record<string, string> = { 'Content-Type': 'application/json' };
    if (actor) {
        h['X-User-Id'] = actor.id;
        h['X-User-Role'] = actor.role;
        h['X-Tenant-Id'] = actor.tenantId;
        h['X-User-Tenant-Id'] = actor.tenantId;
        if (actor.token) h['Authorization'] = `Bearer ${actor.token}`;
    }
    return h;
}

async function api<T>(actor: Actor | null, method: string, path: string, body?: unknown): Promise<{ status: number; body: T }> {
    const res = await fetch(`${BACKEND}${path}`, {
        method, headers: headers(actor), ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    let parsed: unknown = text;
    try { parsed = JSON.parse(text); } catch { /* not JSON */ }
    return { status: res.status, body: parsed as T };
}

async function signIn(page: Page, who: Login) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(who.email);
    await page.locator('#login-password').fill(who.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await page.waitForTimeout(PAUSE);
}

async function switchUser(context: BrowserContext, page: Page, who: Login) {
    await context.clearCookies();
    await signIn(page, who);
}

async function openPanel(page: Page, leaseId: string) {
    await page.goto(`/en/dashboard/leases/${leaseId}?tab=handover`);
    const panel = page.getByTestId('handover-panel');
    await expect(panel).toBeVisible();
    await panel.scrollIntoViewIfNeeded();
    await page.waitForTimeout(PAUSE);
    return panel;
}

async function expectStage(page: Page, stage: string) {
    await expect(page.getByTestId(`handover-step-${stage}`)).toHaveAttribute('aria-current', 'step');
}

async function tick(page: Page, items: string[]) {
    for (const item of items) {
        await page.getByTestId(`handover-check-${item}`).check();
        await page.waitForTimeout(300);
    }
}

test.beforeAll(async () => {
    expect(MANIFEST, 'WT_SEED_MANIFEST must name the seed manifest').toBeTruthy();
    const m = JSON.parse(fs.readFileSync(MANIFEST!, 'utf8'));
    const tenantId: string = m.tenant.id;

    const login = await api<{ id: string; role: string; token?: string }>(null, 'POST', '/api/auth/login', m.adminLogin);
    expect(login.status, 'tenant admin signs in').toBe(200);
    admin = { id: login.body.id, role: login.body.role, tenantId, token: login.body.token };
    expect(admin.role).toBe('TENANT_ADMIN');

    manager = m.operatorLogins.find((o: { role: string }) => o.role === 'PROPERTY_MANAGER');
    expect(manager, 'seed has a property manager').toBeTruthy();
    const users = await api<{ email: string; name: string }[]>(admin, 'GET', '/api/admin/users');
    managerName = users.body.find(u => u.email === manager.email)!.name;

    // The seed has no accountant: one per run, random password kept in memory only.
    const suffix = crypto.randomBytes(4).toString('hex');
    accountant = { email: `test-handover-accountant-${suffix}@example.invalid`, password: `Wt!${crypto.randomBytes(9).toString('base64url')}9a` };
    const created = await api(admin, 'POST', '/api/admin/users', {
        email: accountant.email, password: accountant.password, name: accountantName, role: 'ACCOUNTANT', tenantId,
    });
    expect(created.status, 'accountant created').toBeLessThan(300);

    // Three posted contracts in the manager's building: two posted after go-live, still with
    // leasing; the older one filed by the go-live backfill, with its one system entry.
    leases = { main: m.leases.ahmed, refusal: m.leases.fatima, older: m.leases.rajesh };
    renterNames = { main: '', refusal: '', older: '' };
    for (const [key, id] of Object.entries(leases) as [keyof typeof leases, string][]) {
        const lease = await api<{ status: string; propertyId: string; renterName: string }>(admin, 'GET', `/api/v1/leases/${id}`);
        expect(lease.body.propertyId, `${key} is in the managed building`).toBe(m.properties.tower);
        renterNames[key] = lease.body.renterName;
        const h = await api<Handover>(admin, 'GET', `/api/v1/leases/${id}/handover`);
        expect(h.status).toBe(200);
        if (key === 'older') {
            expect(h.body.stage, 'the older contract was filed at go-live (run the backfill before a retake)').toBe('FILED');
            expect(h.body.history.map(e => e.systemNote)).toEqual(['FILED_BEFORE_TRACKING']);
            continue;
        }
        expect(h.body.stage, `${key}'s file starts with leasing (reset the handover tables before a retake)`).toBe('WITH_LEASING');
        if (key === 'main') expectedCheques = h.body.expectedChequeCount;
    }
    expect(expectedCheques).toBeGreaterThan(0);

    const r = m.renterLogins.find((x: { name: string }) => x.name === renterNames.main);
    expect(r, 'the main contract\'s renter has a portal login').toBeTruthy();
    renter = { email: r.email, password: r.password };
});

test('01 a contract file moves through every stage, each step by its owner', async ({ page, context }) => {
    // Leasing: the property manager submits the file.
    await signIn(page, manager);
    await openPanel(page, leases.main);
    await expectStage(page, 'WITH_LEASING');
    await expect(page.getByTestId('handover-held-by')).toContainText('Leasing');
    await expect(page.getByTestId('handover-no-history')).toBeVisible();
    const submit = page.getByTestId('handover-advance');
    await expect(submit).toHaveText('Submit to accounts');
    await expect(submit).toBeDisabled();
    await tick(page, ['SIGNED_CONTRACT', 'CHEQUES_COLLECTED', 'TENANT_DOCUMENTS']);
    await page.getByTestId('handover-note').fill('TEST-file in the blue folder');
    await page.waitForTimeout(PAUSE);
    await submit.click();
    await expectStage(page, 'SUBMITTED_TO_ACCOUNTS');
    await expect(page.getByTestId('handover-history')).toContainText('Moved to Submitted to accounts');
    await expect(page.getByTestId('handover-history')).toContainText(managerName);
    await expect(page.getByTestId('handover-history')).toContainText('TEST-file in the blue folder');
    await expect(page.getByTestId('handover-next')).toContainText('waiting for Accounts');
    await expect(page.getByTestId('handover-advance')).toHaveCount(0);
    await page.waitForTimeout(PAUSE * 2);

    // Accounts: verify against the expected cheque count, send the cheques, file.
    await switchUser(context, page, accountant);
    await openPanel(page, leases.main);
    await expectStage(page, 'SUBMITTED_TO_ACCOUNTS');
    await expect(page.getByTestId('handover-expected-cheques')).toContainText(`Cheques on the contract's schedule: ${expectedCheques}`);
    await expect(page.getByText(`(expected: ${expectedCheques})`)).toBeVisible();
    await tick(page, ['LEDGER_CHECKED', 'DOCUMENTS_COMPLETE', 'CHEQUE_COUNT_MATCHES']);
    await page.getByTestId('handover-advance').click();
    await expectStage(page, 'VERIFIED_BY_ACCOUNTS');
    await page.waitForTimeout(PAUSE);

    await expect(page.getByTestId('handover-advance')).toHaveText('Mark cheques sent to bank');
    await tick(page, ['CHEQUES_SCANNED', 'CHEQUES_SENT_TO_BANK']);
    await page.getByTestId('handover-advance').click();
    await expectStage(page, 'CHEQUES_SENT_TO_BANK');
    await page.waitForTimeout(PAUSE);

    await expect(page.getByTestId('handover-advance')).toHaveText('Mark filed');
    await tick(page, ['FILE_ARCHIVED']);
    await page.getByTestId('handover-advance').click();
    await expectStage(page, 'FILED');
    await expect(page.getByTestId('handover-done')).toContainText('The file is filed.');
    const history = page.getByTestId('handover-history').locator('li');
    await expect(history).toHaveCount(4);
    await expect(history.nth(0)).toContainText('Moved to Filed');
    await expect(history.nth(0)).toContainText(accountantName);
    await expect(history.nth(3)).toContainText(managerName);
    await page.waitForTimeout(PAUSE * 2);

    const after = await api<Handover>(admin, 'GET', `/api/v1/leases/${leases.main}/handover`);
    expect(after.body.history.map(h => h.toStage))
        .toEqual(['SUBMITTED_TO_ACCOUNTS', 'VERIFIED_BY_ACCOUNTS', 'CHEQUES_SENT_TO_BANK', 'FILED']);
});

test('02 the contract-files list opens on the files still with leasing', async ({ page }) => {
    await signIn(page, accountant);
    // The rail's Leasing section opens its panel; Contract files is one of its items.
    await page.getByRole('navigation').first().getByRole('link', { name: 'Leasing' }).click();
    await page.waitForTimeout(PAUSE);
    await page.getByTestId('sidebar-contract-files').click();
    await page.waitForURL(/\/dashboard\/leases\/handover/);
    await expect(page.getByTestId('contract-files-page')).toBeVisible();
    await expect(page.getByTestId('handover-stage-WITH_LEASING')).toHaveAttribute('aria-pressed', 'true');
    await expect(page.getByTestId(`handover-row-${leases.refusal}`)).toBeVisible();
    await expect(page.getByTestId(`handover-row-${leases.main}`)).toHaveCount(0);
    await expect(page.getByTestId(`handover-row-${leases.older}`), 'filed at go-live, not with leasing').toHaveCount(0);
    await page.waitForTimeout(PAUSE * 2);

    await page.getByTestId('handover-stage-FILED').click();
    await expect(page.getByTestId(`handover-row-${leases.main}`)).toBeVisible();
    await expect(page.getByTestId(`handover-row-${leases.main}`)).toContainText('Filed');
    await expect(page.getByTestId(`handover-row-${leases.older}`)).toBeVisible();
    await expect(page.getByTestId(`handover-row-${leases.older}`)).toContainText('Filed');
    await expect(page.getByTestId(`handover-row-${leases.refusal}`)).toHaveCount(0);
    await page.waitForTimeout(PAUSE * 2);

    // Search narrows the filed list to the older contract.
    await page.getByTestId('handover-search').fill(renterNames.older.split(' ')[0]);
    await expect(page.getByTestId(`handover-row-${leases.older}`)).toBeVisible();
    await expect(page.getByTestId(`handover-row-${leases.main}`)).toHaveCount(0);
    await page.waitForTimeout(PAUSE * 2);

    // Its panel: Filed, with the go-live line and no person named.
    await page.getByTestId(`handover-row-${leases.older}`).getByRole('link').click();
    await page.waitForURL(new RegExp(`/dashboard/leases/${leases.older}`));
    await expect(page.getByTestId('handover-panel')).toBeVisible();
    await expectStage(page, 'FILED');
    await expect(page.getByTestId('handover-done')).toBeVisible();
    await expect(page.getByTestId('handover-system-note')).toHaveText('Filed before handover tracking');
    await expect(page.getByTestId('handover-history')).not.toContainText('A former user');
    await page.getByTestId('handover-system-note').scrollIntoViewIfNeeded();
    await page.waitForTimeout(PAUSE * 3);
});

test('03 refusals: incomplete checklist, wrong role, out of order, return without a note', async ({ page, context }) => {
    // Incomplete checklist: the button stays off.
    await signIn(page, manager);
    await openPanel(page, leases.refusal);
    await tick(page, ['SIGNED_CONTRACT', 'CHEQUES_COLLECTED']);
    await expect(page.getByTestId('handover-advance')).toBeDisabled();
    await expect(page.getByText('Tick every item to move the file on.')).toBeVisible();
    await page.waitForTimeout(PAUSE * 2);

    // An item that is not on this step's checklist is refused, not dropped.
    const unknown = await page.request.post(`/api/proxy/v1/leases/${leases.refusal}/handover/submit`, {
        data: { fromStage: 'WITH_LEASING', checkedItems: ['SIGNED_CONTRACT', 'CHEQUES_COLLECTED', 'TENANT_DOCUMENTS', 'NOT_A_CHECKLIST_ITEM'] },
    });
    expect(unknown.status(), 'submitting with an unknown checklist item').toBe(400);
    expect((await unknown.json()).code).toBe('HANDOVER_CHECKLIST_UNKNOWN_ITEM');
    await openPanel(page, leases.refusal);
    await expectStage(page, 'WITH_LEASING');
    await tick(page, ['SIGNED_CONTRACT', 'CHEQUES_COLLECTED']);

    await tick(page, ['TENANT_DOCUMENTS']);
    await page.getByTestId('handover-advance').click();
    await expectStage(page, 'SUBMITTED_TO_ACCOUNTS');

    // Wrong role: the property manager cannot verify, in the UI or at the server.
    await expect(page.getByTestId('handover-next')).toContainText('waiting for Accounts');
    await expect(page.getByTestId('handover-advance')).toHaveCount(0);
    await expect(page.getByTestId('handover-return')).toHaveCount(0);
    const pmVerify = await page.request.post(`/api/proxy/v1/leases/${leases.refusal}/handover/verify`, {
        data: { fromStage: 'SUBMITTED_TO_ACCOUNTS', checkedItems: ['LEDGER_CHECKED', 'DOCUMENTS_COMPLETE', 'CHEQUE_COUNT_MATCHES'] },
    });
    expect(pmVerify.status(), 'property manager verifying').toBe(403);
    await page.waitForTimeout(PAUSE * 2);

    // Out of order at the server: accounts cannot file a file that is only submitted.
    await switchUser(context, page, accountant);
    const skip = await page.request.post(`/api/proxy/v1/leases/${leases.refusal}/handover/file`, {
        data: { fromStage: 'SUBMITTED_TO_ACCOUNTS', checkedItems: ['FILE_ARCHIVED'] },
    });
    expect(skip.status(), 'filing a submitted file').toBe(400);
    expect((await skip.json()).code).toBe('HANDOVER_OUT_OF_ORDER');

    // Out of order on a stale screen: someone verifies it while this screen is open.
    await openPanel(page, leases.refusal);
    await expectStage(page, 'SUBMITTED_TO_ACCOUNTS');
    await tick(page, ['LEDGER_CHECKED', 'DOCUMENTS_COMPLETE', 'CHEQUE_COUNT_MATCHES']);
    const meanwhile = await api(admin, 'POST', `/api/v1/leases/${leases.refusal}/handover/verify`, {
        fromStage: 'SUBMITTED_TO_ACCOUNTS', checkedItems: ['LEDGER_CHECKED', 'DOCUMENTS_COMPLETE', 'CHEQUE_COUNT_MATCHES'],
    });
    expect(meanwhile.status).toBe(200);
    await page.getByTestId('handover-advance').click();
    await expect(page.getByTestId('handover-error')).toContainText('Someone else moved this file meanwhile');
    await expectStage(page, 'VERIFIED_BY_ACCOUNTS');
    await page.waitForTimeout(PAUSE * 2);

    // Return: the note is required; with it the file goes back one stage.
    await page.getByTestId('handover-return').click();
    await expect(page.getByTestId('handover-return-confirm')).toBeDisabled();
    await page.waitForTimeout(PAUSE);
    await page.getByTestId('handover-return-note').fill('TEST-cheque count short by one');
    await page.getByTestId('handover-return-confirm').click();
    await expectStage(page, 'SUBMITTED_TO_ACCOUNTS');
    const latest = page.getByTestId('handover-history').locator('li').first();
    await expect(latest).toContainText('Returned to Submitted to accounts');
    await expect(latest).toContainText('TEST-cheque count short by one');
    await expect(latest).toContainText(accountantName);
    await page.waitForTimeout(PAUSE * 2);

    const noNote = await page.request.post(`/api/proxy/v1/leases/${leases.refusal}/handover/return`, {
        data: { fromStage: 'SUBMITTED_TO_ACCOUNTS', note: ' ' },
    });
    expect(noNote.status()).toBe(400);
    expect((await noNote.json()).code).toBe('HANDOVER_RETURN_NOTE_REQUIRED');
});

test('04 the renter portal does not show the file status', async ({ page }) => {
    await signIn(page, renter);
    await expect(page).toHaveURL(/renter-portal|\/dashboard/);
    await page.goto('/en/dashboard/renter-portal');
    await expect(page.locator('main')).toBeVisible();
    await page.waitForTimeout(PAUSE * 2);
    const text = await page.locator('body').innerText();
    for (const s of ['Contract file', 'With leasing', 'Submitted to accounts', 'Verified by accounts', 'Cheques sent to bank', 'Contract files']) {
        expect(text, `renter portal must not show "${s}"`).not.toContain(s);
    }
    expect(text).not.toMatch(/\bFiled\b/);

    // The staff list is not theirs, and neither are the endpoints.
    await page.goto('/en/dashboard/leases/handover');
    await page.waitForTimeout(PAUSE * 2);
    await expect(page.getByTestId('contract-files-page')).toHaveCount(0);
    const panel = await page.request.get(`/api/proxy/v1/leases/${leases.main}/handover`);
    expect(panel.status(), 'renter reading the file status').toBe(403);
    const list = await page.request.get('/api/proxy/v1/contract-handovers');
    expect(list.status(), 'renter reading the contract-files list').toBe(403);
});
