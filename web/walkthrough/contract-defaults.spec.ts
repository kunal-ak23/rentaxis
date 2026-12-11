import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * The client's answers of 11 Dec 2026, #1 and #3.1:
 *
 *   01 Settings › Organisation › Contract defaults reads 5% and AED 1,500; the new-contract
 *      wizard prefills a 3,000 deposit (5% of 60,000, no VAT) and a 1,500 admin fee + VAT, and the
 *      deposit follows the rent (72,000 → 3,600) until it is changed by hand
 *   02 a renewal of a residential contract opens with the Renewal Fee at 1,500 and VAT
 *      ticked; the successor posts; the VAT run posts the fee's tax point and the contract
 *      shows its tax invoice (taxable 1,500, VAT 75) — the exempt rent has none
 *   03 the contract PDF prints "1 Bedroom + Hall (1BHK)", in English and Arabic
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh. The seed
 * manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test login, read
 * here and never logged. The API only builds the fixture.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8127';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3127';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'contract-defaults');
const FILES_DIR = path.join(__dirname, 'raw', 'contract-defaults', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();

const ROUTING = '033020515';
const ACCOUNT = '0011223344556';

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

async function apiBytes(method: string, apiPath: string): Promise<Buffer> {
    const res = await fetch(`${BACKEND}${apiPath}`, { method, headers });
    if (res.status >= 400) throw new Error(`${method} ${apiPath} failed (${res.status})`);
    return Buffer.from(await res.arrayBuffer());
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

// ── fixture ──────────────────────────────────────────────────────────────────

let propertyId = '';
let wizardUnit = '';
let wizardRenter = '';
let oldLeaseId = '';
let pdfLeaseId = '';

// The seeded books are locked through 31/12/2025, and the VAT run refuses a future date:
// the contract being renewed runs six months to 30/06/2026, so the renewal (and its fee
// cheque) is dated 01/07/2026, on or before today, and the VAT run can post its tax point.
const OLD_START = '2026-01-01';
const OLD_END = '2026-06-30';
const NEW_START = '2026-07-01';

async function unit(n: string) {
    return api<{ id: string; unitNumber: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber: `CD-${SUFFIX}-${n}`, type: 'BHK1', sizeSqft: 800, expectedRent: 60000,
    });
}
async function renter(n: string) {
    return api<{ id: string; nameEn: string }>('POST', '/api/v1/renters', {
        nameEn: `TEST-CD Tenant ${n} ${SUFFIX}`, email: `wt-cd-${n}-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
}
let chequeNo = 400000 + Math.floor(Math.random() * 100000);
const row = (seqNo: number, date: string, amount: number, narration: string, rowKind: string) => ({
    seqNo, postingDate: date, chequeDate: date, payeeBank: 'Emirates NBD', amount, narration, mode: 'PDC',
    chequeNumber: String(chequeNo++), routingNumber: ROUTING, draweeAccountNo: ACCOUNT, rowKind,
});

/** A residential contract on the books: 15,000 rent a quarter (VAT exempt), one cheque each. */
async function postedResidential(n: string, start: string, end: string, quarters = 4) {
    const u = await unit(n);
    const r = await renter(n);
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: u.id, renterId: r.id, startDate: start, endDate: end, agreementDate: start, contractDate: start,
        paymentTerms: quarters, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: 15000 * quarters, discountAmount: 0, narration: '', vatApplicable: false }],
    });
    const d = new Date(`${start}T12:00:00Z`);
    const dates = Array.from({ length: quarters }, (_, i) => i * 3).map(m => { const x = new Date(d); x.setUTCMonth(x.getUTCMonth() + m); return x.toISOString().slice(0, 10); });
    await api('PUT', `/api/v1/leases/${lease.id}/cheques`, dates.map((dt, i) => row(i + 1, dt, 15000, `Rent - instalment ${i + 1}`, 'RENT')));
    await api('POST', `/api/v1/leases/${lease.id}/post`);
    return lease.id;
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    const name = `TEST-CD Residences ${SUFFIX}`;
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: name, nameAr: name, address: '11 Default Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    propertyId = property.id;
    wizardUnit = (await unit('NEW')).unitNumber;
    wizardRenter = (await renter('NEW')).nameEn;
    oldLeaseId = await postedResidential('RENEW', OLD_START, OLD_END, 2);
    pdfLeaseId = await postedResidential('PDF', '2027-01-01', '2027-12-31');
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

async function pickAsync(page: Page, testId: string, query: string) {
    await page.getByTestId(testId).click();
    const search = page.locator('input[role="combobox"]').last();
    await search.fill(query);
    await page.getByRole('option').filter({ hasText: query }).first().click();
    await beat(page, 600);
}

async function action(page: Page, testId: string) {
    const direct = page.getByTestId(testId);
    if (await direct.isVisible().catch(() => false)) { await direct.click(); return; }
    await page.getByTestId('lease-more-actions').click();
    await page.getByTestId(testId).click();
}

/** Shows a PNG full width in the recording, scrolled to {@code fraction} of its height. */
async function showImage(page: Page, png: string, caption: string, fraction: number) {
    const b64 = fs.readFileSync(png).toString('base64');
    await page.setContent(`<html><body style="margin:0;background:#555;font-family:sans-serif">
        <div style="position:fixed;top:0;left:0;right:0;background:#1B1B1B;color:#EEC046;padding:10px 16px;font-size:16px;z-index:2">${caption}</div>
        <img id="p" src="data:image/png;base64,${b64}" style="display:block;width:1400px;margin:48px auto 0"></body></html>`);
    await page.waitForFunction(() => (document.getElementById('p') as HTMLImageElement)?.complete);
    await page.evaluate(f => window.scrollTo(0, document.body.scrollHeight * f), fraction);
    await beat(page, 3500);
}

// ═════════════════════════════════════════════════════════════════════════════

test('01 a new contract prefills the deposit and the admin fee', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-new-contract-defaults');
    try {
        await signIn(page);
        await page.goto('/en/dashboard/settings?section=organisation');
        const settings = page.getByTestId('contract-defaults-settings');
        await settings.scrollIntoViewIfNeeded();
        await expect(page.getByTestId('contract-defaults-percent')).toHaveValue('5');
        await expect(page.getByTestId('contract-defaults-fee')).toHaveValue('1500');
        await beat(page, 2500);

        await page.goto('/en/dashboard/leases');
        await page.getByTestId('lease-new').click();
        const wizard = page.getByTestId('lease-wizard');
        await expect(wizard).toBeVisible();
        await pickAsync(page, 'wizard-unit', wizardUnit);
        await pickAsync(page, 'wizard-renter', wizardRenter);
        await wizard.getByTestId('wizard-next').click();
        await expect(wizard.getByTestId('wizard-start-date')).toBeVisible();
        await wizard.getByTestId('wizard-start-date').fill('2027-01-01');
        await beat(page, 600);
        await wizard.getByTestId('wizard-rent').fill('60000');
        await beat(page);
        await wizard.getByTestId('wizard-next').click();

        await expect(wizard.getByTestId('lease-lines-grid')).toBeVisible();
        await expect(wizard.getByTestId('lease-line-net-0')).toContainText('60,000.00');
        await expect(wizard.getByTestId('lease-line-net-1')).toContainText('3,000.00');
        await expect(wizard.getByTestId('lease-line-net-2')).toContainText('1,500.00');
        await expect(wizard.getByTestId('lease-line-vat-1')).not.toBeChecked();
        // The admin fee carries 5% VAT (the catalogue's default since changeset 216).
        await expect(wizard.getByTestId('lease-line-vat-2')).toBeChecked();
        await expect(wizard.getByTestId('wizard-defaults-hint')).toContainText('5% of the annual rent');
        await wizard.getByTestId('wizard-defaults-hint').scrollIntoViewIfNeeded();
        await beat(page, 3000);

        // The rent changes: the deposit follows.
        await wizard.getByRole('button', { name: 'Back' }).click();
        await wizard.getByTestId('wizard-rent').fill('72000');
        await beat(page);
        await wizard.getByTestId('wizard-next').click();
        await expect(wizard.getByTestId('lease-line-net-1')).toContainText('3,600.00');
        await expect(wizard.getByTestId('lease-line-net-2')).toContainText('1,500.00');
        await beat(page, 3000);
    } finally {
        await close();
    }
});

test('02 a renewal with the fee issues a tax invoice', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-renewal-fee-tax-invoice');
    try {
        await signIn(page);
        await page.goto(`/en/dashboard/leases/${oldLeaseId}`);
        await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
        await beat(page);
        await action(page, 'lease-renew');

        // The dialog opens with the Renewal Fee at the organisation's admin fee, VAT ticked.
        const amount = page.getByTestId('renew-extra-amount-0');
        await expect(amount).toHaveValue('1500');
        const extra = page.getByTestId('renew-extra-row');
        await expect(extra.getByRole('checkbox')).toBeChecked();
        await extra.scrollIntoViewIfNeeded();
        await beat(page, 3000);
        await page.getByTestId('renew-lease-confirm').click();
        await page.waitForURL(url => !url.pathname.endsWith(oldLeaseId), { timeout: 30_000 });
        const successorId = page.url().split('/').pop()!.split('?')[0];
        await expect(page.getByTestId('lease-status')).toHaveText(/Draft/i);
        await beat(page, 1500);

        // The fixture: the successor's cheques (two rent cheques and the fee's), then Post in the UI.
        await api('PUT', `/api/v1/leases/${successorId}/cheques`, [
            row(1, NEW_START, 1575, 'Renewal fee', 'FEE'),
            ...[0, 3].map((m, i) => {
                const x = new Date(`${NEW_START}T12:00:00Z`); x.setUTCMonth(x.getUTCMonth() + m);
                return row(i + 2, x.toISOString().slice(0, 10), 15000, `Rent - instalment ${i + 1}`, 'RENT');
            }),
        ]);
        await page.reload();
        await expect(page.getByTestId('lease-status')).toHaveText(/Draft/i);
        await action(page, 'lease-post');
        await expect(page.getByTestId('post-lease-confirm')).toBeEnabled({ timeout: 30_000 });
        await beat(page, 1500);
        await page.getByTestId('post-lease-confirm').click();
        await expect(page.getByTestId('lease-status')).toHaveText(/Active|Posted/i, { timeout: 30_000 });
        await beat(page);

        // The VAT run (Finance › Recognition) posts what has fallen due.
        await page.goto('/en/dashboard/finance/recognition');
        const panel = page.getByTestId('vat-run-panel');
        await panel.scrollIntoViewIfNeeded();
        await beat(page);
        // Preview first (the panel only posts what a preview showed), then post.
        await panel.getByTestId('vat-run-preview').click();
        await expect(panel.getByTestId('vat-run-post')).toBeEnabled({ timeout: 30_000 });
        await beat(page, 2000);
        await panel.getByTestId('vat-run-post').click();
        await expect(panel.getByTestId('vat-run-post')).toBeDisabled({ timeout: 30_000 });
        await expect(page.getByTestId('vat-run-result')).toBeVisible({ timeout: 30_000 });
        await beat(page, 2000);

        // The contract: one tax point, the fee's, posted with its tax invoice.
        // (Payments tab, VAT section: open by its link.)
        await page.goto(`/en/dashboard/leases/${successorId}?tab=payments&section=vat`);
        await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
        const schedule = page.getByTestId('vat-schedule');
        await expect(schedule).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('vat-point-0')).toContainText('75.00');
        await expect(page.getByTestId('vat-point-1')).toHaveCount(0);
        const invoices = page.getByTestId('tax-invoices');
        await expect(page.getByTestId('tax-invoice-0')).toContainText('1,500.00');
        await expect(page.getByTestId('tax-invoice-0')).toContainText('75.00');
        await expect(page.getByTestId('tax-invoice-1')).toHaveCount(0);
        await schedule.scrollIntoViewIfNeeded();
        await beat(page, 2500);
        await invoices.scrollIntoViewIfNeeded();
        await beat(page, 3000);

        // The invoice itself.
        const list = await api<{ id: string; invoiceNumber: string; taxableAmount: number; vatAmount: number }[]>(
            'GET', `/api/v1/leases/${successorId}/tax-invoices`);
        expect(list).toHaveLength(1);
        const pdf = path.join(FILES_DIR, 'renewal-fee-invoice.pdf');
        fs.writeFileSync(pdf, await apiBytes('GET', `/api/v1/tax-invoices/${list[0].id}/pdf`));
        const text = execFileSync('pdftotext', ['-layout', pdf, '-']).toString();
        expect(text).toContain('1,500.00');
        expect(text).toContain('75.00');
        const stem = `invoice-${Date.now()}`;
        execFileSync('pdftoppm', ['-png', '-r', '110', '-f', '1', '-l', '1', pdf, path.join(FILES_DIR, stem)]);
        const png = fs.readdirSync(FILES_DIR).find(f => f.startsWith(`${stem}-`) && f.endsWith('.png'))!;
        await showImage(page, path.join(FILES_DIR, png), `Tax invoice ${list[0].invoiceNumber}: renewal fee 1,500.00 + VAT 75.00`, 0);
    } finally {
        await close();
    }
});

test('03 the contract PDF prints 1 Bedroom + Hall (1BHK)', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-contract-pdf-unit-type');
    try {
        await signIn(page);
        await page.goto(`/en/dashboard/leases/${pdfLeaseId}`);
        await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
        await beat(page, 1500);

        // The same PDF the contract page previews (Generate contract).
        const pdf = path.join(FILES_DIR, 'contract.pdf');
        fs.writeFileSync(pdf, await apiBytes('POST', `/api/v1/leases/${pdfLeaseId}/generate-contract/preview`));
        const text = execFileSync('pdftotext', ['-layout', pdf, '-']).toString();
        expect(text).toContain('1 Bedroom + Hall (1BHK)');
        expect(text).toContain('Unit Type : 1 Bedroom + Hall (1BHK)');
        // A fresh stem per run, so an older run's pages are never picked up (and nothing is deleted).
        const stem = `contract-${Date.now()}`;
        execFileSync('pdftoppm', ['-png', '-r', '110', pdf, path.join(FILES_DIR, stem)]);
        const pages = fs.readdirSync(FILES_DIR).filter(f => f.startsWith(`${stem}-`) && f.endsWith('.png')).sort();
        // Page 1: the DLD form's Property Type box, English and Arabic.
        await showImage(page, path.join(FILES_DIR, pages[0]), 'Contract page 1 — Property Type: 1 Bedroom + Hall (1BHK) / غرفة نوم وصالة (1BHK)', 0.38);
        // The lease agreement: "Unit Type :".
        const scheduleIdx = pages.findIndex((_, i) => execFileSync('pdftotext', ['-f', String(i + 1), '-l', String(i + 1), '-layout', pdf, '-'])
            .toString().includes('Unit Type : 1 Bedroom + Hall (1BHK)'));
        expect(scheduleIdx).toBeGreaterThanOrEqual(0);
        await showImage(page, path.join(FILES_DIR, pages[scheduleIdx]), 'Lease agreement — Unit Type : 1 Bedroom + Hall (1BHK)', 0.1);
    } finally {
        await close();
    }
});
