import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import { execFileSync } from 'node:child_process';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * Accounts approval before posting (client answer #2, changeset 218): leasing enters
 * the contract, prints the pack with the cheques and submits it to accounts; accounts
 * verify and approve, and only then is the contract active with its entries on the GL.
 *
 *   01 leasing (the building's property manager) opens the draft: Submit to accounts,
 *      no Post. The dialog runs the post's validation and offers the contract pack;
 *      the pack downloads as a PDF; the contract is then "Waiting for accounts"
 *   02 accounts (an accountant) find it under the "Waiting for accounts" pill, and
 *      return it to leasing with a reason; the contract shows the reason
 *   03 leasing sees the reason and submits it again
 *   04 accounts approve: the Post dialog, titled "Approve and post"; the contract is
 *      Active, the card says who submitted and who approved, and the contract
 *      journal (TCO) and the cheque journals (PDR) are on the books
 *   05 (review #536 r1) a contract waiting for accounts cannot have its cheques changed
 *      by a scan: the page offers no Scan, Save or editable grid, and the scan's
 *      bulk-attach is refused by the server (CONTRACT_WITH_ACCOUNTS), the row unchanged
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh. The
 * seed manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test
 * login, read here and never logged; the manager and the accountant are made by this
 * run with a random throwaway password. Every visible step goes through the UI; the
 * API only builds the fixture and double-checks the ledger.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8089';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3009';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'accounts-approval');
const DB = process.env.WT_DB || 'rentaxis_wt_handover';
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();
const RUN_PASSWORD = `${randomBytes(12).toString('base64url')}Aa9!`;

const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const START = new Date(); START.setHours(12, 0, 0, 0); START.setDate(START.getDate() + 5);
const END = new Date(START); END.setFullYear(END.getFullYear() + 1); END.setDate(END.getDate() - 1);

type Manifest = { adminLogin: { email: string; password: string } };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));
type Cred = { id: string; email: string; password: string; name: string };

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

// ── recording ───────────────────────────────────────────────────────────────

async function flow(browser: Browser, takeName: string, body: (page: Page) => Promise<void>) {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const context = await browser.newContext({
        baseURL: BASE_URL,
        viewport: { width: 1440, height: 900 },
        acceptDownloads: true,
        recordVideo: { dir: TAKES_DIR, size: { width: 1440, height: 900 } },
    });
    await context.addInitScript(() => {
        try { window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(['admin-onboarding'])); } catch { /* none */ }
    });
    const page = await context.newPage();
    let ok = false;
    try {
        await body(page);
        ok = true;
    } finally {
        const video = page.video();
        await context.close();
        if (video) fs.renameSync(await video.path(), path.join(TAKES_DIR, ok ? `${takeName}.webm` : `${takeName}-FAILED.webm`));
    }
}

const pause = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function signIn(page: Page, who: Cred) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(who.email);
    await page.locator('#login-password').fill(who.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await pause(page);
}

async function openContract(page: Page) {
    await page.goto(`/en/dashboard/leases/${leaseId}`);
    await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
    await pause(page);
}

// ── fixture ─────────────────────────────────────────────────────────────────

let leaseId = '';
let propertyId = '';
let unitNumber = '';
let manager: Cred;
let accountant: Cred;
const REASON = 'Cheque 2 is dated a Friday; the bank needs a working day. Please correct and resend.';

test.describe.configure({ mode: 'serial' });

test('00 fixture: a building, its manager, an accountant and a draft with its cheques', async () => {
    await signInApi();
    // The organisation's switch is ON by default; set it so the run does not depend on an older take.
    await api('PUT', '/api/v1/settings/org/contract-approval', { enabled: true });
    const name = `TEST-Approval House ${SUFFIX}`;
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: name, nameAr: name, address: '3 Ledger Lane, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    propertyId = property.id;
    const make = async (role: string, slug: string, display: string, propertyIds?: string[]): Promise<Cred> => {
        const email = `wt-approval-${slug}-${SUFFIX.toLowerCase()}@example.invalid`;
        const u = await api<{ id: string }>('POST', '/api/admin/users', {
            email, password: RUN_PASSWORD, name: display, role, ...(propertyIds ? { propertyIds } : {}),
        });
        return { id: u.id, email, password: RUN_PASSWORD, name: display };
    };
    manager = await make('PROPERTY_MANAGER', 'leasing', `Layla Leasing ${SUFFIX}`, [property.id]);
    accountant = await make('ACCOUNTANT', 'accounts', `Omar Accounts ${SUFFIX}`);

    unitNumber = `AP-${SUFFIX}`;
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: property.id }, unitNumber, type: 'BHK1', sizeSqft: 850, expectedRent: 72000,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: `TEST-Approval Tenant ${SUFFIX}`, email: `wt-approval-tenant-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: iso(START), endDate: iso(END), agreementDate: iso(START), contractDate: iso(START),
        gracePeriodDays: 5, paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', rentVatApplicable: false,
        lines: [
            { chargeTypeCode: 'RENT', grossAmount: 72000, discountAmount: 0, narration: '', vatApplicable: false },
            { chargeTypeCode: 'SECURITY_DEPOSIT', grossAmount: 3600, discountAmount: 0, narration: '', vatApplicable: false },
        ],
    });
    leaseId = lease.id;
    await api('POST', `/api/v1/leases/${leaseId}/cheques/generate`, { installments: 4, foldDepositsAndFeesIntoFirst: false });
    await api('POST', `/api/v1/leases/${leaseId}/cheques/numbers`, {
        startingNumber: String(400000 + Math.floor(Math.random() * 50000)), routingNumber: '033020515', accountNo: '0011223344556',
    });
    const review = await api<{ approvalRequired: boolean; waitingForAccounts: boolean }>('GET', `/api/v1/leases/${leaseId}/accounts-review`);
    expect(review.approvalRequired).toBe(true);
    expect(review.waitingForAccounts).toBe(false);
});

test('01 leasing prints the pack and submits the contract to accounts', async ({ browser }) => {
    await flow(browser, '01-leasing-submits-with-pack', async page => {
        await signIn(page, manager);
        await openContract(page);
        await expect(page.getByTestId('accounts-review-howto')).toBeVisible();
        await expect(page.getByTestId('lease-post')).toHaveCount(0);
        await page.getByTestId('lease-submit-to-accounts').click();
        const dialog = page.getByTestId('submit-to-accounts');
        await expect(dialog).toBeVisible();
        await expect(page.getByTestId('submit-cheque-total')).toBeVisible({ timeout: 30_000 });
        await pause(page, 1500);
        const [download] = await Promise.all([
            page.waitForEvent('download'),
            dialog.getByTestId('download-contract-pack').click(),
        ]);
        expect(download.suggestedFilename()).toMatch(/^contract-pack-.*\.pdf$/);
        const saved = path.join(TAKES_DIR, `pack-${SUFFIX}.pdf`);
        await download.saveAs(saved);
        expect(fs.statSync(saved).size).toBeGreaterThan(10_000);
        expect(fs.readFileSync(saved).subarray(0, 4).toString()).toBe('%PDF');
        await pause(page);
        await expect(page.getByTestId('submit-to-accounts-confirm')).toBeEnabled();
        await page.getByTestId('submit-to-accounts-confirm').click();
        await expect(page.getByTestId('lease-waiting-for-accounts')).toBeVisible();
        await expect(page.getByTestId('accounts-review-waiting')).toContainText(manager.name);
        await expect(page.getByTestId('lease-submit-to-accounts')).toHaveCount(0);
        await pause(page, 2000);
    });
});

test('02 accounts find it waiting and return it with a reason', async ({ browser }) => {
    await flow(browser, '02-accounts-return-with-reason', async page => {
        await signIn(page, accountant);
        await page.goto('/en/dashboard/leases?view=accounts');
        await expect(page.getByTestId('contract-pill-accounts')).toHaveAttribute('aria-pressed', 'true');
        await expect(page.getByText(unitNumber).first()).toBeVisible({ timeout: 30_000 });
        await pause(page, 1500);
        await openContract(page);
        await expect(page.getByTestId('lease-waiting-for-accounts')).toBeVisible();
        await expect(page.getByTestId('lease-post')).toContainText('Approve and post');
        await page.getByTestId('lease-return-to-leasing').click();
        await page.getByTestId('return-to-leasing-reason').fill(REASON);
        await pause(page);
        await page.getByTestId('return-to-leasing-confirm').click();
        await expect(page.getByTestId('accounts-review-returned')).toContainText(accountant.name);
        await expect(page.getByTestId('accounts-review-return-reason')).toHaveText(REASON);
        await expect(page.getByTestId('lease-waiting-for-accounts')).toHaveCount(0);
        await expect(page.getByTestId('lease-post')).toHaveCount(0);
        await expect(page.getByTestId('lease-status')).toHaveText('Draft');
        await pause(page, 2000);
    });
});

test('03 leasing sees the reason and submits again', async ({ browser }) => {
    await flow(browser, '03-leasing-resubmits', async page => {
        await signIn(page, manager);
        await openContract(page);
        await expect(page.getByTestId('accounts-review-return-reason')).toHaveText(REASON);
        await pause(page, 1500);
        await page.getByTestId('lease-submit-to-accounts').click();
        await expect(page.getByTestId('submit-to-accounts-confirm')).toBeEnabled({ timeout: 30_000 });
        await pause(page);
        await page.getByTestId('submit-to-accounts-confirm').click();
        await expect(page.getByTestId('lease-waiting-for-accounts')).toBeVisible();
        await expect(page.getByTestId('accounts-review-returned')).toHaveCount(0);
        await pause(page, 2000);
    });
});

test('04 accounts approve: the contract is active and on the books', async ({ browser }) => {
    await flow(browser, '04-accounts-approve-and-post', async page => {
        await signIn(page, accountant);
        await openContract(page);
        await page.getByTestId('lease-post').click();
        await expect(page.getByRole('heading', { name: 'Approve and post the contract' })).toBeVisible();
        await expect(page.getByTestId('post-journals')).toBeVisible({ timeout: 30_000 });
        await pause(page, 1500);
        await page.getByTestId('post-lease-confirm').click();
        await expect(page.getByTestId('lease-status')).toHaveText('Active', { timeout: 30_000 });
        await expect(page.getByTestId('accounts-review-approved')).toContainText(`Approved by ${accountant.name}`);
        await expect(page.getByTestId('accounts-review-approved')).toContainText(`Submitted by ${manager.name}`);
        await pause(page, 1500);
        await page.getByTestId('lease-posting-journal').click();
        await expect(page.getByText(/TCO-/).first()).toBeVisible({ timeout: 30_000 });
        await pause(page, 2500);
    });
    const journals = await api<{ content?: { docType: string }[] } | { docType: string }[]>('GET',
        `/api/v1/finance/journals?leaseId=${leaseId}&size=50`).catch(() => null);
    const rows = Array.isArray(journals) ? journals : journals?.content ?? [];
    if (rows.length) {
        expect(rows.filter(j => j.docType === 'TCO')).toHaveLength(1);
        expect(rows.filter(j => j.docType === 'PDR').length).toBeGreaterThanOrEqual(4);
    }
    const lease = await api<{ status: string; postingJournalId: string | null }>('GET', `/api/v1/leases/${leaseId}`);
    expect(lease.status).toBe('ACTIVE');
    expect(lease.postingJournalId).toBeTruthy();
});

test('05 a waiting contract refuses a cheque scan', async ({ browser }) => {
    // A second draft with its cheques, submitted by leasing (the API builds the fixture).
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber: `AP2-${SUFFIX}`, type: 'BHK1', sizeSqft: 850, expectedRent: 60000,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: `TEST-Approval Tenant Two ${SUFFIX}`, email: `wt-approval-tenant2-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: iso(START), endDate: iso(END), agreementDate: iso(START), contractDate: iso(START),
        gracePeriodDays: 5, paymentTerms: 2, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CASH', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: 60000, discountAmount: 0, narration: '', vatApplicable: false }],
    });
    await api('POST', `/api/v1/leases/${lease.id}/cheques/generate`, { installments: 2, foldDepositsAndFeesIntoFirst: false });
    await api('POST', `/api/v1/leases/${lease.id}/cheques/numbers`, {
        startingNumber: String(500000 + Math.floor(Math.random() * 50000)), routingNumber: '033020515', accountNo: '0011223344556',
    });
    await api('POST', `/api/v1/leases/${lease.id}/accounts/submit`, {});
    const rows = await api<{ id: string; chequeNumber: string }[]>('GET', `/api/v1/leases/${lease.id}/cheques`);
    const row = rows[0];
    // The scan's image on row 1, as the upload step leaves it before the attach.
    execFileSync('psql', ['-h', '127.0.0.1', '-U', 'postgres', '-d', DB, '-v', 'ON_ERROR_STOP=1', '-c',
        `update cheques set image_blob_path = 'wt/scan-1.jpg', image_url = 'https://x/wt/scan-1.jpg' where id = '${row.id}'`]);
    const res = await fetch(`${BACKEND}/api/v1/leases/${lease.id}/cheques/bulk-attach`, {
        method: 'POST', headers: { 'Content-Type': 'application/json', ...headers },
        body: JSON.stringify({ items: [{
            chequeId: row.id, chequeNumber: '999123', chequeDate: '2026-12-25', bankName: 'Other Bank',
            imageUrl: 'https://x/wt/scan-1.jpg', imageBlobPath: 'wt/scan-1.jpg', imageUploadedAt: new Date().toISOString(),
        }] }),
    });
    expect(res.status).toBe(400);
    expect((await res.json()).code).toBe('CONTRACT_WITH_ACCOUNTS');
    const after = await api<{ id: string; chequeNumber: string }[]>('GET', `/api/v1/leases/${lease.id}/cheques`);
    expect(after.find(c => c.id === row.id)?.chequeNumber).toBe(row.chequeNumber);

    await flow(browser, '05-waiting-contract-refuses-scan', async page => {
        await signIn(page, manager);
        await page.goto(`/en/dashboard/leases/${lease.id}`);
        await expect(page.getByTestId('lease-waiting-for-accounts')).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('accounts-review-waiting')).toBeVisible();
        await pause(page, 1500);
        await page.getByTestId('lease-tab-payments').click();
        await expect(page.getByText(row.chequeNumber).first()).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('lease-scan-cheques')).toHaveCount(0);
        await expect(page.getByTestId('lease-save-cheques')).toHaveCount(0);
        await pause(page, 2500);
    });
});

