import { expect, test, type Page } from '@playwright/test';
import fs from 'node:fs';
import en from '../messages/en.json';
import ar from '../messages/ar.json';

/**
 * A contract is posted only from Pending Signature (owner, 7 Dec 2026), one silent take per flow:
 *
 *   01  a hand-drafted contract: Post is not offered on the draft (list menu, header, More
 *       actions); Generate contract → Confirm & Save → Pending Signature → Post → Active;
 *   02  a draft with no cheque grid: Generate contract (Arabic, RTL) sends the user to the
 *       Cheques tab with the reason; the grid is generated there and the contract then
 *       generates (Pending Signature);
 *   03  posting a draft straight through the API is refused with the coded message, its
 *       dry run says the contract is required, and the contract is still a draft.
 *
 * Signed in through the UI as the seed's Company Admin (TENANT_ADMIN), whose credentials
 * come from the seed manifest at run time (never written anywhere).
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8097';
const MANIFEST = process.env.WT_SEED_MANIFEST;
const PAUSE = Number(process.env.WT_PAUSE ?? 900);

type Login = { email: string; password: string };
type Actor = { id: string; role: string; tenantId: string; token?: string };

test.describe.configure({ mode: 'serial' });

let admin: Actor;
let adminLogin: Login;
let mainDraft: string;      // the seed's Sara draft: hand-drafted, with its grid
let noGridDraft: string;    // created here: no cheque grid
let apiDraft: string;       // created here: with its grid, never generated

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

const iso = (d: Date) => d.toISOString().slice(0, 10);

async function draft(unitId: string, renterId: string, rent: number): Promise<string> {
    const start = new Date();
    start.setUTCDate(1);
    start.setUTCMonth(start.getUTCMonth() + 1);
    const end = new Date(start);
    end.setUTCFullYear(end.getUTCFullYear() + 1);
    end.setUTCDate(end.getUTCDate() - 1);
    const today = iso(new Date());
    const created = await api<{ id: string; status: string }>(admin, 'POST', '/api/v1/leases', {
        unitId, renterId, startDate: iso(start), endDate: iso(end), agreementDate: today, contractDate: today,
        gracePeriodDays: 5, paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: rent, discountAmount: 0, narration: '', vatApplicable: false }],
    });
    expect(created.status, `draft on ${unitId}`).toBeLessThan(300);
    expect(created.body.status).toBe('DRAFT');
    return created.body.id;
}

test.beforeAll(async () => {
    expect(MANIFEST, 'WT_SEED_MANIFEST must name the seed manifest').toBeTruthy();
    const m = JSON.parse(fs.readFileSync(MANIFEST!, 'utf8'));
    adminLogin = m.adminLogin;
    const login = await api<{ id: string; role: string; token?: string }>(null, 'POST', '/api/auth/login', m.adminLogin);
    expect(login.status, 'tenant admin signs in').toBe(200);
    admin = { id: login.body.id, role: login.body.role, tenantId: m.tenant.id, token: login.body.token };
    expect(admin.role).toBe('TENANT_ADMIN');

    mainDraft = m.leases.sara;
    const sara = await api<{ status: string; renewedFromLeaseId: string | null; transferredFromLeaseId?: string | null }>(
        admin, 'GET', `/api/v1/leases/${mainDraft}`);
    expect(sara.body.status, 'the seed leaves Sara\'s contract a hand-drafted DRAFT').toBe('DRAFT');
    expect(sara.body.renewedFromLeaseId).toBeNull();
    const saraGrid = await api<unknown[]>(admin, 'GET', `/api/v1/leases/${mainDraft}/cheques`);
    expect(saraGrid.body.length, 'Sara\'s draft has its cheque grid').toBeGreaterThan(0);

    noGridDraft = await draft(m.units.a201, m.renterIds.rajesh, 88000);
    apiDraft = await draft(m.units.m803, m.renterIds.fatima, 78000);
    const gen = await api(admin, 'POST', `/api/v1/leases/${apiDraft}/cheques/generate`,
        { installments: 4, foldDepositsAndFeesIntoFirst: false, payeeBank: 'Emirates NBD', mode: 'PDC' });
    expect(gen.status, 'grid on the API draft').toBeLessThan(300);
    const nums = await api(admin, 'POST', `/api/v1/leases/${apiDraft}/cheques/numbers`, { startingNumber: '700100' });
    expect(nums.status, 'numbers on the API draft').toBeLessThan(300);
});

async function primaryIds(page: Page) {
    return page.getByTestId('lease-actions-primary').locator('[data-testid]').evaluateAll(
        els => els.map(e => e.getAttribute('data-testid')));
}

test('01 a hand-drafted contract: no Post on the draft; Generate contract, Pending Signature, Post, Active', async ({ page }) => {
    await signIn(page, adminLogin);

    // The leases list: the draft's row menu offers Generate, not Post.
    await page.goto('/en/dashboard/leases');
    const row = page.getByTestId(`lease-row-${mainDraft}`);
    await expect(row).toBeVisible({ timeout: 30_000 });
    await row.scrollIntoViewIfNeeded();
    await row.getByTestId(`lease-actions-menu-${mainDraft}`).click();
    await expect(page.getByTestId(`lease-action-generate-${mainDraft}`)).toBeVisible();
    await expect(page.getByTestId(`lease-action-post-${mainDraft}`)).toHaveCount(0);
    // Nor can it be ticked for the bulk post.
    await expect(page.getByTestId(`bulk-post-select-${mainDraft}`)).toHaveCount(0);
    await page.waitForTimeout(PAUSE * 2);
    await page.keyboard.press('Escape');

    // The contract page: Draft, led by Edit and Generate contract; no Post anywhere.
    await page.goto(`/en/dashboard/leases/${mainDraft}`);
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.DRAFT);
    expect(await primaryIds(page)).toEqual(['lease-edit', 'lease-generate-contract']);
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    await page.getByTestId('lease-more-actions').click();
    await page.waitForTimeout(PAUSE);
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    await page.keyboard.press('Escape');
    await page.waitForTimeout(PAUSE);

    // Generate contract: the preview, then Confirm & Save.
    await page.getByTestId('lease-generate-contract').click();
    const confirm = page.getByRole('button', { name: en.MasterData.confirmAndSave });
    await expect(confirm).toBeVisible({ timeout: 60_000 });
    await page.waitForTimeout(PAUSE * 2);
    await confirm.click();
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.PENDING_SIGNATURE, { timeout: 60_000 });
    await expect(page.getByTestId('lease-banner')).toHaveText(en.Leasing.contractGeneratedBanner);
    await page.waitForTimeout(PAUSE * 2);

    // Pending Signature: Post is offered now. The dry run is clean; posting makes it Active.
    expect(await primaryIds(page)).toEqual(['lease-edit', 'lease-post']);
    await page.getByTestId('lease-post').click();
    await expect(page.getByTestId('post-dry-run-ok')).toBeVisible({ timeout: 30_000 });
    await page.waitForTimeout(PAUSE * 2);
    await page.getByTestId('post-lease-confirm').click();
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.ACTIVE, { timeout: 60_000 });
    await expect(page.getByTestId('lease-banner')).toContainText('Posted as');
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    await page.waitForTimeout(PAUSE * 3);
});

test('02 no cheque grid: Generate contract sends the user to the Cheques tab, then generates', async ({ page }) => {
    await signIn(page, adminLogin);

    // Arabic, right to left: the draft offers إنشاء العقد, and without a grid it says why.
    await page.goto(`/ar/dashboard/leases/${noGridDraft}`);
    await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
    await expect(page.getByTestId('lease-status')).toHaveText(ar.Leasing.leaseStatus.DRAFT);
    const generateAr = page.getByTestId('lease-generate-contract');
    await expect(generateAr).toHaveText(new RegExp(ar.MasterData.generateContract));
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    await page.waitForTimeout(PAUSE);
    await generateAr.click();
    await expect(page.getByTestId('cheque-grid-error')).toHaveText(ar.Common.errors.lease.contractNeedsGrid);
    await expect(page).toHaveURL(/tab=payments/);
    await expect(page.getByTestId('lease-status')).toHaveText(ar.Leasing.leaseStatus.DRAFT);
    await page.waitForTimeout(PAUSE * 3);

    // English: the same refusal, then the grid is generated on the Cheques tab.
    await page.goto(`/en/dashboard/leases/${noGridDraft}`);
    await page.getByTestId('lease-generate-contract').click();
    await expect(page.getByTestId('cheque-grid-error')).toHaveText(en.Common.errors.lease.contractNeedsGrid);
    await page.waitForTimeout(PAUSE * 2);
    await page.getByTestId('cheque-grid-generate').click();
    await page.waitForTimeout(PAUSE);
    await page.getByTestId('cheque-generate-confirm').click();
    await expect(page.getByTestId('cheque-grid-error')).toHaveCount(0, { timeout: 30_000 });
    await expect(page.getByTestId('cheque-grid').locator('tbody tr').first()).toBeVisible();
    await page.waitForTimeout(PAUSE * 2);

    // With its grid, Generate contract opens the preview and saves it: Pending Signature.
    await page.getByTestId('lease-generate-contract').click();
    const confirm = page.getByRole('button', { name: en.MasterData.confirmAndSave });
    await expect(confirm).toBeVisible({ timeout: 60_000 });
    await page.waitForTimeout(PAUSE * 2);
    await confirm.click();
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.PENDING_SIGNATURE, { timeout: 60_000 });
    await expect(page.getByTestId('lease-post')).toBeVisible();
    // End on the status and the Post button (the recording trails the test by a second or two).
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.getByTestId('lease-status').scrollIntoViewIfNeeded();
    await page.waitForTimeout(PAUSE * 5);
});

test('03 posting a draft through the API is refused with the message; it stays a draft', async ({ page }) => {
    await signIn(page, adminLogin);
    await page.goto(`/en/dashboard/leases/${apiDraft}`);
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.DRAFT);
    await page.waitForTimeout(PAUSE);

    // The same endpoint the Post dialog calls, through the app's proxy with this session.
    const result = await page.evaluate(async id => {
        const post = await fetch(`/api/proxy/v1/leases/${id}/post`, { method: 'POST' });
        const dry = await fetch(`/api/proxy/v1/leases/${id}/post?dryRun=true`, { method: 'POST' });
        return { status: post.status, body: await post.json(), dry: await dry.json() };
    }, apiDraft);
    expect(result.status).toBe(400);
    expect(result.body.code).toBe('lease.contractNotGenerated');
    expect(result.body.message).toBe('Generate the contract first: the contract goes to Pending Signature, and then it can be posted.');
    expect(result.dry.ok).toBe(false);
    expect(result.dry.contractRequired).toBe(true);

    // Shown on screen for the recording.
    await page.evaluate(r => {
        const box = document.createElement('pre');
        box.setAttribute('data-testid', 'wt-api-result');
        box.style.cssText = 'position:fixed;left:40px;right:40px;bottom:40px;z-index:99999;padding:20px;'
            + 'background:#1B1B1B;color:#EEC046;font:15px/1.5 monospace;border-radius:12px;white-space:pre-wrap';
        box.textContent = `POST /api/v1/leases/{id}/post  ->  HTTP ${r.status}\n`
            + `code:    ${r.body.code}\nmessage: ${r.body.message}\n\n`
            + `POST /api/v1/leases/{id}/post?dryRun=true  ->  ok: ${r.dry.ok}, contractRequired: ${r.dry.contractRequired}`;
        document.body.appendChild(box);
    }, result);
    await expect(page.getByTestId('wt-api-result')).toContainText('HTTP 400');
    await expect(page.getByTestId('wt-api-result')).toContainText('Generate the contract first');
    await page.waitForTimeout(PAUSE * 5);

    // Nothing was written: still a draft, still no Post.
    await page.reload();
    await expect(page.getByTestId('lease-status')).toHaveText(en.Leasing.leaseStatus.DRAFT);
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    const after = await api<{ status: string; postingJournalId: string | null }>(admin, 'GET', `/api/v1/leases/${apiDraft}`);
    expect(after.body.status).toBe('DRAFT');
    expect(after.body.postingJournalId).toBeNull();
    // End on the reloaded draft (the recording trails the test by a second or two).
    await expect(page.getByTestId('lease-generate-contract')).toBeVisible();
    await page.waitForTimeout(PAUSE * 5);
});
