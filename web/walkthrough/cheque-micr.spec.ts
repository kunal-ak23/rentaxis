import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * Cheque routing and account numbers from the MICR line (changeset 210, PR #526),
 * as the 7 Dec meeting asked and Kunal ruled: mandatory on the contract cheque grid
 * and in the imports.
 *
 *   01 the contract grid: a draft whose cheques lack the numbers saves, shows the
 *      amber "Rows …" line and is refused at post, one line per cheque; a malformed
 *      routing number blocks Save; "same as the row above"; then the post goes through
 *      and the posted grid shows both numbers
 *   02 "Generate cheque numbers" takes the cheque book's routing and account numbers
 *      and writes them on every row; the contract posts
 *   03 a stored cheque without the numbers (legacy): a date change saves without
 *      asking; typing one number asks for both; both save
 *   04 the cut-over import: a workbook from the older template is refused per cheque
 *      row; a routing number stored as an Excel number is refused; the new template
 *      imports unchanged
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh.
 * The seed manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local
 * test login, read here and never logged. Every visible step goes through the UI;
 * the API only builds the fixture. A take exists only because its assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8089';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3009';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const XLSX_TOOL = process.env.WT_MICR_XLSX_TOOL || path.join(__dirname, 'cheque-micr-xlsx.py');
const DB = process.env.WT_DB || 'rentaxis_wt_handover';
const TAKES_DIR = path.join(__dirname, 'takes', 'cheque-micr');
const FILES_DIR = path.join(__dirname, 'raw', 'cheque-micr', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();

const ROUTING = '033020515';
const ACCOUNT = '0011223344556';

const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const monthsFrom = (d: Date, m: number) => { const x = new Date(d); x.setMonth(x.getMonth() + m); return x; };

type Manifest = { adminLogin: { email: string; password: string } };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

let headers: Record<string, string> = {};

async function api<T = unknown>(method: string, apiPath: string, body?: unknown): Promise<T> {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: { 'Content-Type': 'application/json', ...headers },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    if (res.status >= 400) throw new Error(`${method} ${apiPath} failed (${res.status}): ${text.slice(0, 400)}`);
    try { return JSON.parse(text) as T; } catch { return text as T; }
}

async function signInApi() {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(manifest.adminLogin),
    });
    if (!res.ok) throw new Error(`admin login failed (${res.status})`);
    const u = await res.json();
    headers = { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) { headers['X-Tenant-Id'] = String(u.tenantId); headers['X-User-Tenant-Id'] = String(u.tenantId); }
    if (u.token) headers.Authorization = `Bearer ${u.token}`;
}

// ── fixture: one building, three draft contracts ────────────────────────────

let propertyId = '';
const leases: Record<'grid' | 'book' | 'legacy', string> = { grid: '', book: '', legacy: '' };
const START = new Date(); START.setHours(12, 0, 0, 0); START.setDate(START.getDate() + 5);
const RENT = 60000;

async function draftLease(key: string, i: number, numbered: boolean, micr: boolean) {
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber: `MICR-${SUFFIX}-${i}`, type: 'BHK1', sizeSqft: 800, expectedRent: RENT,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: `TEST-MICR Renter ${key} ${SUFFIX}`, email: `wt-micr-${key}-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const end = monthsFrom(START, 12); end.setDate(end.getDate() - 1);
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: iso(START), endDate: iso(end), agreementDate: iso(START), contractDate: iso(START),
        gracePeriodDays: 5, paymentTerms: 3, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CASH', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: RENT, discountAmount: 0, narration: '', vatApplicable: false }],
    });
    const rows = [0, 1, 2].map(n => {
        const d = iso(monthsFrom(START, n * 4));
        return {
            seqNo: n + 1, postingDate: d, chequeDate: d, payeeBank: 'Emirates NBD', amount: RENT / 3,
            narration: `Rent - instalment ${n + 1}`, mode: 'PDC',
            chequeNumber: numbered ? `${Date.now() % 100000}${n}` : null,
            ...(micr ? { routingNumber: ROUTING, draweeAccountNo: ACCOUNT } : {}),
        };
    });
    await api('PUT', `/api/v1/leases/${lease.id}/cheques`, rows);
    return lease.id;
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    // These takes record the Post button as it was; the accounts-approval flow (client answer #2) has its own walkthrough.
    await api('PUT', '/api/v1/settings/org/contract-approval', { enabled: false });
    const name = `TEST-MICR House ${SUFFIX}`;
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: name, nameAr: name, address: '9 Clearing Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    propertyId = property.id;
    leases.grid = await draftLease('grid', 1, true, false);
    leases.book = await draftLease('book', 2, false, false);
    // The legacy contract posts with the numbers, then they are wiped in the database:
    // what a cheque stored before changeset 210 looks like.
    leases.legacy = await draftLease('legacy', 3, true, true);
    await api('POST', `/api/v1/leases/${leases.legacy}/post`);
    execFileSync('psql', ['-h', '127.0.0.1', '-U', 'postgres', '-d', DB, '-v', 'ON_ERROR_STOP=1', '-c',
        `update cheques set routing_number = null, drawee_account_no = null where lease_id = '${leases.legacy}'`]);
    const legacy = await api<{ routingNumber: string | null; draweeAccountNo: string | null }[]>('GET', `/api/v1/leases/${leases.legacy}/cheques`);
    expect(legacy.every(c => !c.routingNumber && !c.draweeAccountNo), 'legacy cheques carry no MICR pair').toBe(true);
    fs.mkdirSync(FILES_DIR, { recursive: true });
});

// ── recording helpers ────────────────────────────────────────────────────────

type Take = { page: Page; close: () => Promise<void> };

async function recorded(browser: Browser, name: string): Promise<Take> {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const context = await browser.newContext({
        baseURL: BASE_URL,
        viewport: { width: 1440, height: 900 },
        recordVideo: { dir: TAKES_DIR, size: { width: 1440, height: 900 } },
    });
    await context.addInitScript(() => {
        try { window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(['admin-onboarding'])); } catch { /* none */ }
    });
    const page = await context.newPage();
    return {
        page,
        close: async () => {
            const video = page.video();
            await context.close();
            if (video) fs.renameSync(await video.path(), path.join(TAKES_DIR, `${name}.webm`));
        },
    };
}

const beat = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function signIn(page: Page) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(manifest.adminLogin.email);
    await page.locator('#login-password').fill(manifest.adminLogin.password);
    await page.locator('#login-password').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

async function openPayments(page: Page, leaseId: string) {
    await page.goto(`/en/dashboard/leases/${leaseId}`);
    await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
    await page.getByTestId('lease-tab-payments').click();
    const grid = page.getByTestId('cheque-grid');
    await expect(grid).toBeVisible();
    await grid.scrollIntoViewIfNeeded();
    await beat(page);
    return grid;
}

// ═════════════════════════════════════════════════════════════════════════════

test('01 the contract grid asks for both numbers before the contract posts', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-grid-and-post');
    try {
        await signIn(page);
        const grid = await openPayments(page, leases.grid);
        await expect(page.getByTestId('lease-status')).toHaveText(/Draft/i);

        // The draft saved without them: the amber line names every row.
        await expect(grid.getByRole('columnheader', { name: 'Routing no.' })).toBeVisible();
        await expect(grid.getByRole('columnheader', { name: 'Account no.' })).toBeVisible();
        const pending = page.getByTestId('cheque-grid-micr-pending');
        await expect(pending).toContainText('Rows 1, 2, 3: type the routing and account numbers');
        await expect(pending).toContainText('The contract cannot be posted without them.');
        await beat(page, 2500);

        // Post is refused: one line per cheque.
        await page.getByTestId('lease-post').click();
        const errors = page.getByTestId('post-dry-run-errors');
        await expect(errors).toBeVisible({ timeout: 30_000 });
        await expect(errors).toContainText('has no routing number');
        await expect(errors).toContainText('has no account number');
        await expect(errors.locator('li', { hasText: 'routing number' })).toHaveCount(3);
        await expect(page.getByTestId('post-lease-confirm')).toBeDisabled();
        await beat(page, 3000);
        await page.getByTestId('lease-dialog-cancel').click();

        // A malformed routing number: inline error, Save blocked.
        await page.getByTestId('cheque-routing-0').fill('12345');
        await expect(page.getByTestId('cheque-routing-0')).toHaveAttribute('aria-invalid', 'true');
        await expect(page.getByTestId('lease-save-cheques')).toBeDisabled();
        await beat(page, 2000);

        // The right pair on row 1, then "same as the row above" on rows 2 and 3.
        await page.getByTestId('cheque-routing-0').fill(ROUTING);
        await page.getByTestId('cheque-account-0').fill(ACCOUNT);
        await expect(page.getByTestId('cheque-routing-0')).not.toHaveAttribute('aria-invalid', 'true');
        await beat(page);
        await page.getByTestId('cheque-micr-copy-1').click();
        await expect(page.getByTestId('cheque-account-1')).toHaveValue(ACCOUNT);
        await page.getByTestId('cheque-micr-copy-2').click();
        await expect(page.getByTestId('cheque-routing-2')).toHaveValue(ROUTING);
        await expect(pending).toHaveCount(0);
        await beat(page, 1500);
        const saved = page.waitForResponse(r => r.request().method() === 'PUT' && /\/leases\/[^/]+\/cheques$/.test(r.url()));
        await page.getByTestId('lease-save-cheques').click();
        expect((await saved).status(), 'the grid saves').toBeLessThan(300);
        await beat(page, 1500);

        // Post goes through.
        await page.getByTestId('lease-post').click();
        await expect(page.getByTestId('post-dry-run-ok')).toBeVisible({ timeout: 30_000 });
        await beat(page, 1500);
        await page.getByTestId('post-lease-confirm').click();
        await expect(page.getByTestId('lease-status')).not.toHaveText(/Draft/i, { timeout: 60_000 });
        await page.getByTestId('lease-tab-payments').click();
        await expect(page.getByTestId('cheque-routing-view-0')).toHaveText(ROUTING);
        await expect(page.getByTestId('cheque-account-view-2')).toHaveText(ACCOUNT);
        await page.getByTestId('cheque-grid').scrollIntoViewIfNeeded();
        await beat(page, 3000);

        const stored = await api<{ routingNumber: string; draweeAccountNo: string }[]>('GET', `/api/v1/leases/${leases.grid}/cheques`);
        expect(stored.every(c => c.routingNumber === ROUTING && c.draweeAccountNo === ACCOUNT)).toBe(true);
    } finally { await close(); }
});

test('02 generate cheque numbers takes the cheque book\'s routing and account numbers', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-generate-numbers-with-book-micr');
    try {
        await signIn(page);
        const grid = await openPayments(page, leases.book);
        await expect(page.getByTestId('cheque-grid-micr-pending')).toContainText('Rows 1, 2, 3');
        await grid.getByTestId('cheque-grid-numbers').click();
        await grid.getByRole('textbox', { name: 'Starting cheque number' }).fill('810001');
        // Half a pair is refused before it is sent.
        await page.getByTestId('cheque-numbers-routing').fill(ROUTING);
        await expect(page.getByTestId('cheque-numbers-confirm')).toBeDisabled();
        await beat(page, 1500);
        await page.getByTestId('cheque-numbers-account').fill(ACCOUNT);
        await expect(page.getByTestId('cheque-numbers-confirm')).toBeEnabled();
        await beat(page);
        await page.getByTestId('cheque-numbers-confirm').click();
        await expect(page.getByTestId('cheque-routing-2')).toHaveValue(ROUTING, { timeout: 30_000 });
        await expect(page.getByTestId('cheque-account-0')).toHaveValue(ACCOUNT);
        await expect(page.getByTestId('cheque-grid-micr-pending')).toHaveCount(0);
        await beat(page, 2500);

        await page.getByTestId('lease-post').click();
        await expect(page.getByTestId('post-dry-run-ok')).toBeVisible({ timeout: 30_000 });
        await beat(page, 1500);
        await page.getByTestId('post-lease-confirm').click();
        await expect(page.getByTestId('lease-status')).not.toHaveText(/Draft/i, { timeout: 60_000 });
        await beat(page, 2000);
    } finally { await close(); }
});

test('03 a stored cheque without the numbers: other edits save, MICR asks for both', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-legacy-cheque-details');
    try {
        await signIn(page);
        await openPayments(page, leases.legacy);
        await expect(page.getByTestId('cheque-routing-view-0')).toHaveText('—');

        // A date change on a legacy cheque saves without asking for the numbers.
        await page.getByTestId('cheque-action-details-0').click();
        const date = page.locator('#cheque-detail-date');
        const moved = iso(new Date(START.getTime() + 2 * 86400000));
        await date.fill(moved);
        await beat(page);
        await page.getByTestId('cheque-details-confirm').click();
        await expect(page.getByTestId('cheque-details-confirm')).toHaveCount(0, { timeout: 30_000 });
        await beat(page, 1500);
        const afterDate = await api<{ seqNo: number; chequeDate: string; routingNumber: string | null }[]>('GET', `/api/v1/leases/${leases.legacy}/cheques`);
        const first = afterDate.sort((a, b) => a.seqNo - b.seqNo)[0];
        expect(first.chequeDate).toBe(moved);
        expect(first.routingNumber).toBeNull();

        // Typing one number asks for both.
        await page.getByTestId('cheque-action-details-0').click();
        await page.getByTestId('cheque-detail-routing').fill(ROUTING);
        await expect(page.getByTestId('cheque-detail-micr-required')).toBeVisible();
        await expect(page.getByTestId('cheque-details-confirm')).toBeDisabled();
        await beat(page, 2500);
        await page.getByTestId('cheque-detail-drawee').fill(ACCOUNT);
        await expect(page.getByTestId('cheque-detail-micr-required')).toHaveCount(0);
        await beat(page);
        await page.getByTestId('cheque-details-confirm').click();
        await expect(page.getByTestId('cheque-routing-view-0')).toHaveText(ROUTING, { timeout: 30_000 });
        await expect(page.getByTestId('cheque-account-view-0')).toHaveText(ACCOUNT);
        await expect(page.getByTestId('cheque-routing-view-1')).toHaveText('—');
        await page.getByTestId('cheque-grid').scrollIntoViewIfNeeded();
        await beat(page, 3000);
    } finally { await close(); }
});

test('04 the cut-over import asks for the numbers on every cheque row', async ({ browser }) => {
    const { page, close } = await recorded(browser, '04-cutover-import');
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/import-batches');
        const [dl] = await Promise.all([page.waitForEvent('download'), page.getByTestId('download-template').click()]);
        const template = path.join(FILES_DIR, `contract-import-template-${SUFFIX}.xlsx`);
        await dl.saveAs(template);
        const old = path.join(FILES_DIR, `old-template-${SUFFIX}.xlsx`);
        const numeric = path.join(FILES_DIR, `numeric-routing-${SUFFIX}.xlsx`);
        execFileSync('python3', ['-P', XLSX_TOOL, template, old, 'old']);
        execFileSync('python3', ['-P', XLSX_TOOL, template, numeric, 'numeric']);
        await beat(page);

        // A workbook from the older template: refused, one error per cheque row.
        await page.getByTestId('upload-cutover').setInputFiles(old);
        const table = page.getByTestId('import-errors-table');
        await expect(table).toBeVisible({ timeout: 180_000 });
        await expect(table).toContainText('has no RoutingNo and AccountNo columns, so it was made from an older template');
        await table.scrollIntoViewIfNeeded();
        await beat(page, 3500);

        // A routing number Excel holds as a number: refused, leading zeros are not padded back.
        await page.getByTestId('upload-cutover').setInputFiles(numeric);
        await expect(table).toContainText('RoutingNo is stored as a number in Excel, which drops leading zeros', { timeout: 180_000 });
        await table.scrollIntoViewIfNeeded();
        await beat(page, 3500);

        // The new template, unchanged, imports.
        await page.getByTestId('upload-cutover').setInputFiles(template);
        await expect(page.getByTestId('import-success')).toBeVisible({ timeout: 180_000 });
        await expect(page.getByTestId('import-errors-table')).toHaveCount(0);
        await page.getByTestId('import-success').scrollIntoViewIfNeeded();
        await beat(page, 3000);

        // Discard the draft batch so the template's sample property stays free.
        const view = page.locator('[data-testid^="import-view-batch-"]');
        const batchId = (await view.getAttribute('data-testid'))!.replace('import-view-batch-', '');
        await page.getByTestId(`discard-batch-${batchId}`).click();
        await page.getByTestId('confirm-discard-batch').click();
        await expect(page.getByTestId(`batch-status-${batchId}`)).toHaveAttribute('data-status', 'DISCARDED', { timeout: 60_000 });
        await beat(page, 1500);
    } finally { await close(); }
});
