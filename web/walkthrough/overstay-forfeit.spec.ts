import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * Client answers of 11 Dec 2026, #14 and #15 (changeset 217).
 *
 *   01 overstay: a contract on hold whose tenant left. The move-out dialog shows the rent the
 *      day rate came from, the day rate, the days and the computed charge; the amount is
 *      changed, which asks for a reason and sends the charge for approval. On the contract's
 *      charges list the row shows its basis and the change; the admin who changed it cannot
 *      approve it; an accountant can.
 *   02 termination: an early-termination fee, then "Forfeit the security deposit" keeps what
 *      the fee leaves of the deposit; finalise posts it to forfeited income, and the settlement
 *      statement PDF shows the forfeited line.
 *
 * Runs against the local recording stack (tutorials/recording-stack.sh). The seed manifest
 * (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test login, read here and never
 * logged; the accountant is created here with a random password. The API and SQL only build
 * the fixture (a contract already on hold, a contract already terminated); every step the
 * takes show goes through the UI. A take exists only because its assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8098';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3018';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const DB = process.env.WT_DB || 'rentaxis_wt_noc217';
const TAKES_DIR = path.join(__dirname, 'takes', 'overstay-forfeit');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();
const RENT = 60000;

const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const addDays = (d: Date, n: number) => { const x = new Date(d); x.setDate(x.getDate() + n); return x; };
const addMonths = (d: Date, n: number) => { const x = new Date(d); x.setMonth(x.getMonth() + n); return x; };

type Login = { email: string; password: string };
type Manifest = { adminLogin: Login };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));
const accountant: Login = {
    email: `wt-accountant-${SUFFIX.toLowerCase()}@example.invalid`,
    password: `Wt!${randomBytes(9).toString('base64url')}9a`,
};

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

/** Retries a call refused while the contract's posting is still finishing in the background. */
async function apiWhenPosted<T = unknown>(method: string, apiPath: string, body?: unknown): Promise<T> {
    for (let i = 0; ; i++) {
        try {
            return await api<T>(method, apiPath, body);
        } catch (e) {
            if (i > 60 || !String(e).includes('being posted')) throw e;
            await new Promise(r => setTimeout(r, 2000));
        }
    }
}

/** Waits until the background posting has finished: the contract is no longer a draft. */
async function waitPosted(leaseId: string) {
    for (let i = 0; i < 90; i++) {
        const l = await api<{ status: string; postingJournalId: string | null }>('GET', `/api/v1/leases/${leaseId}`);
        if (l.postingJournalId && l.status !== 'DRAFT') return;
        await new Promise(r => setTimeout(r, 2000));
    }
    throw new Error('contract never finished posting');
}

function sql(statement: string) {
    execFileSync('psql', ['-h', '127.0.0.1', '-U', 'postgres', '-d', DB, '-v', 'ON_ERROR_STOP=1', '-c', statement]);
}

// ── fixture ─────────────────────────────────────────────────────────────────

const TODAY = new Date(); TODAY.setHours(12, 0, 0, 0);
let propertyId = '';
const leases = { overstay: '', terminated: '', pending: '' };

type ChequeRow = { id: string; chequeDate: string; amount: number; status: string };

async function postedLease(key: string, start: Date, deposit: number) {
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber: `OF-${SUFFIX}-${key}`, type: 'BHK1', sizeSqft: 800, expectedRent: RENT,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: `TEST-OF Tenant ${key} ${SUFFIX}`, email: `wt-of-${key}-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const end = addDays(addMonths(start, 12), -1);
    const lines: unknown[] = [{ chargeTypeCode: 'RENT', grossAmount: RENT, discountAmount: 0, narration: '', vatApplicable: false }];
    if (deposit > 0) lines.push({ chargeTypeCode: 'SECURITY_DEPOSIT', grossAmount: deposit, discountAmount: 0, narration: '', vatApplicable: false });
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: iso(start), endDate: iso(end), agreementDate: iso(start),
        contractDate: iso(start), gracePeriodDays: 5, paymentTerms: 4, paymentMethod: 'CHEQUE',
        depositPaymentMethod: 'CHEQUE', rentVatApplicable: false, lines,
    });
    const rows = [0, 1, 2, 3].map(n => {
        const d = iso(addMonths(start, n * 3));
        return {
            seqNo: n + 1, postingDate: iso(start), chequeDate: d, payeeBank: 'Emirates NBD', amount: RENT / 4,
            narration: `Rent - instalment ${n + 1}`, mode: 'PDC', chequeNumber: `${100100 + n}${key.length}`,
            routingNumber: '033020515', draweeAccountNo: '0011223344556',
        };
    });
    if (deposit > 0) {
        rows.push({
            seqNo: 5, postingDate: iso(start), chequeDate: iso(start), payeeBank: 'Emirates NBD', amount: deposit,
            narration: 'Security deposit', mode: 'PDC', chequeNumber: `1001099${key.length}`,
            routingNumber: '033020515', draweeAccountNo: '0011223344556',
        });
    }
    await api('PUT', `/api/v1/leases/${lease.id}/cheques`, rows);
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await api('POST', `/api/v1/leases/${lease.id}/accounts/submit`, {});
    await api('POST', `/api/v1/leases/${lease.id}/post`);
    return lease.id;
}

async function clearCheque(c: ChequeRow) {
    await apiWhenPosted('PUT', `/api/v1/cheques/${c.id}/deposit`, { date: c.chequeDate });
    await apiWhenPosted('PUT', `/api/v1/cheques/${c.id}/clear`, { date: c.chequeDate });
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    const name = `TEST-OF Residences ${SUFFIX}`;
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: name, nameAr: name, address: '14 Harbour Road, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    propertyId = property.id;
    await api('POST', '/api/admin/users', {
        email: accountant.email, password: accountant.password, name: `TEST-OF Accountant ${SUFFIX}`, role: 'ACCOUNTANT',
    });

    // (01) A contract whose term ended about six weeks ago, still on hold: posted on today's
    // dates, then moved back a year in the database (the state the expiry sweep leaves).
    const holdStart = new Date(TODAY.getFullYear() - 1, TODAY.getMonth() - 1, 1, 12);
    const holdEnd = addDays(addMonths(holdStart, 12), -1);
    leases.overstay = await postedLease('hold', addDays(TODAY, 3), 0);
    await waitPosted(leases.overstay);
    sql(`update lease_lines set period_start = null, period_end = null where lease_id = '${leases.overstay}';
         update leases set start_date = '${iso(holdStart)}', end_date = '${iso(holdEnd)}', original_end_date = '${iso(holdEnd)}',
                status = 'ON_HOLD' where id = '${leases.overstay}'`);

    // (03) Another contract on hold, moved out with a changed overstay by the admin: the
    // charge waits for another approver (review #534 I1).
    leases.pending = await postedLease('wait', addDays(TODAY, 4), 0);
    await waitPosted(leases.pending);
    sql(`update lease_lines set period_start = null, period_end = null where lease_id = '${leases.pending}';
         update leases set start_date = '${iso(holdStart)}', end_date = '${iso(holdEnd)}', original_end_date = '${iso(holdEnd)}',
                status = 'ON_HOLD' where id = '${leases.pending}'`);
    const movedOut = iso(addDays(TODAY, -6));
    const preview = await api<{ amount: number }>('GET', `/api/v1/leases/${leases.pending}/holdover/vacate-preview?movedOutOn=${movedOut}`);
    await api('POST', `/api/v1/leases/${leases.pending}/holdover/vacate`, {
        movedOutOn: movedOut, expectedAmount: preview.amount, amount: 4000, reason: 'Agreed with the tenant at the handover',
    });

    // (02) A contract that started on the 1st of last month with a 5,000 deposit: the deposit
    // and the first quarter clear, recognition runs, and it is terminated yesterday, the
    // later cheques handed back.
    const start = new Date(TODAY.getFullYear(), TODAY.getMonth() - 1, 1, 12);
    leases.terminated = await postedLease('term', start, 5000);
    const register = await api<ChequeRow[]>('GET', `/api/v1/leases/${leases.terminated}/cheques`);
    for (const c of register.filter(c => c.chequeDate === iso(start))) await clearCheque(c);
    const later = register.filter(c => c.chequeDate !== iso(start)).map(c => c.id);
    await apiWhenPosted('POST', `/api/v1/leases/${leases.terminated}/terminate`, {
        terminationDate: iso(addDays(TODAY, -1)), returnChequeIds: later, keepChequeIds: [], notes: 'Tenant leaving early',
    });
    await apiWhenPosted('POST', `/api/v1/leases/${leases.terminated}/recognition/run`);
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

async function signIn(page: Page, login: Login) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(login.email);
    await page.locator('#login-password').fill(login.password);
    await page.locator('#login-password').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

async function chargesSection(page: Page, leaseId: string) {
    await page.goto(`/en/dashboard/leases/${leaseId}?tab=payments`);
    await expect(page.getByTestId('lease-status')).toBeVisible({ timeout: 30_000 });
    await page.getByTestId('lease-tab-payments').click();
    const queue = page.getByTestId('penalty-queue');
    await expect(queue).toBeVisible({ timeout: 30_000 });
    await queue.scrollIntoViewIfNeeded();
    await beat(page);
    return queue;
}

/** A PDF shown in the take: rendered to PNG (pdftoppm), since headless Chrome has no viewer. */
async function showPdf(page: Page, file: string, title: string) {
    const dir = fs.mkdtempSync(path.join(TAKES_DIR, 'render-'));
    execFileSync('pdftoppm', ['-r', '110', '-png', '-f', '1', '-l', '1', file, path.join(dir, 'p')]);
    const png = fs.readdirSync(dir).find(f => f.endsWith('.png'))!;
    const data = fs.readFileSync(path.join(dir, png)).toString('base64');
    await page.setContent(`<!doctype html><html><body style="margin:0;background:#2b2b2b;font-family:sans-serif;color:#fff">
        <div style="padding:16px 24px;font-size:20px"><b>${path.basename(file)}</b> &middot; ${title}</div>
        <div style="text-align:center;padding:0 24px 24px"><img id="pdf" src="data:image/png;base64,${data}" style="width:1000px;background:#fff"/></div>
        </body></html>`);
    await expect(page.locator('#pdf')).toBeVisible();
    await beat(page, 2500);
    await page.mouse.wheel(0, 500);
    await beat(page, 2500);
    await page.mouse.wheel(0, 600);
    await beat(page, 3000);
    fs.rmSync(dir, { recursive: true, force: true });
}

// ═════════════════════════════════════════════════════════════════════════════

test('01 overstay: the basis is shown, a changed amount needs a reason and another approver', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-overstay-edited-then-approved');
    try {
        await signIn(page, manifest.adminLogin);
        await page.goto(`/en/dashboard/leases/${leases.overstay}`);
        await expect(page.getByTestId('lease-status')).toHaveText(/hold/i, { timeout: 30_000 });
        await beat(page, 1500);

        const vacate = page.getByTestId('lease-holdover-vacate');
        if (!(await vacate.isVisible())) await page.getByTestId('lease-more-actions').click();
        await vacate.click();
        const dialog = page.getByTestId('holdover-vacate');
        await expect(dialog).toBeVisible();
        const movedOut = iso(addDays(TODAY, -6));
        await page.getByTestId('holdover-moved-out-on').fill(movedOut);
        await expect(page.getByTestId('holdover-basis-rent')).toContainText('60,000.00');
        await expect(page.getByTestId('holdover-basis-rate')).toContainText('164.38');
        const computed = (await page.getByTestId('holdover-total').innerText()).trim();
        await expect(page.getByTestId('holdover-amount')).toHaveValue(computed.replace(/,/g, ''));
        await beat(page, 3000);

        // Changed: a reason is asked for, and the charge will wait for approval.
        await page.getByTestId('holdover-amount').fill('4000');
        await expect(page.getByTestId('holdover-needs-approval')).toContainText(computed);
        await expect(page.getByTestId('holdover-vacate-confirm')).toBeDisabled();
        await beat(page, 1500);
        await page.getByTestId('holdover-reason').pressSequentially('Agreed with the tenant at the handover', { delay: 25 });
        await expect(page.getByTestId('holdover-vacate-confirm')).toBeEnabled();
        await beat(page);
        await page.getByTestId('holdover-vacate-confirm').click();
        await expect(page.getByTestId('lease-status')).toHaveText(/expired/i, { timeout: 30_000 });
        await beat(page, 1500);

        // The charges list: PROPOSED at 4,000 with its basis and the change.
        const queue = await chargesSection(page, leases.overstay);
        await expect(queue.getByTestId('penalty-basis-0')).toContainText('60,000.00');
        await expect(queue.getByTestId('penalty-basis-0')).toContainText(computed);
        await expect(queue.getByTestId('penalty-basis-changed-0')).toContainText('Agreed with the tenant');
        await expect(queue.getByTestId('penalty-row-0')).toContainText('4,000.00');
        await queue.getByTestId('penalty-basis-0').hover();
        await beat(page, 3000);

        // The admin who changed it cannot approve it.
        await queue.getByTestId('penalty-approve-0').click();
        await page.getByTestId('penalty-approve-confirm').click();
        await expect(page.getByTestId('penalty-dialog-error')).toContainText('another admin or accountant');
        await beat(page, 3500);
        await page.getByTestId('lease-dialog-cancel').click();
        await beat(page);

        // An accountant can.
        await page.context().clearCookies();
        await signIn(page, accountant);
        const q2 = await chargesSection(page, leases.overstay);
        await expect(q2.getByTestId('penalty-basis-changed-0')).toBeVisible();
        await q2.getByTestId('penalty-approve-0').click();
        await expect(page.getByTestId('penalty-approve-breakdown')).toContainText('4,000.00');
        await beat(page, 1500);
        await page.getByTestId('penalty-approve-confirm').click();
        await expect(q2.getByTestId('penalty-row-0')).toHaveCount(0, { timeout: 20_000 });
        await q2.getByTestId('penalty-tab-APPROVED').click();
        await expect(q2.getByTestId('penalty-row-0')).toContainText('4,000.00');
        await expect(q2.getByTestId('penalty-basis-changed-0')).toContainText('Agreed with the tenant');
        await beat(page, 3500);
    } finally {
        await close();
    }
});

test('02 termination: the deposit left after the fee is forfeited, and the statement shows it', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-termination-deposit-forfeit-and-pdf');
    try {
        await signIn(page, manifest.adminLogin);
        await page.goto(`/en/dashboard/leases/${leases.terminated}/settlement`);
        await expect(page.getByTestId('settlement-deposits-held')).toContainText('5,000.00', { timeout: 30_000 });
        await beat(page, 2000);

        // The early-termination fee first.
        await page.getByTestId('settlement-add-deduction').click();
        const rows = page.locator('[data-testid^="settlement-line-"]');
        const last = (await rows.count()) - 1;
        await page.getByTestId(`settlement-category-${last}`).selectOption('EARLY_TERMINATION_FEE');
        await page.getByTestId(`settlement-description-${last}`).fill('Early termination fee (two months)');
        await page.getByTestId(`settlement-amount-${last}`).fill('10000');
        await page.getByTestId(`settlement-amount-${last}`).press('Tab');
        await page.getByTestId('settlement-before-deposit').scrollIntoViewIfNeeded();
        await beat(page, 2000);

        // Then forfeit what the fee leaves of the deposit.
        await page.getByTestId('settlement-forfeit-deposit').check();
        await expect(page.getByTestId('settlement-apply-deposit')).toBeChecked();
        const forfeited = page.getByTestId('settlement-deposit-forfeited');
        await expect(forfeited).toBeVisible();
        await expect(page.getByTestId('settlement-forfeit-hint')).toBeVisible();
        await beat(page, 3000);
        await page.getByTestId('settlement-save-draft').click();
        await expect(page.getByTestId('settlement-unsaved')).toHaveCount(0, { timeout: 20_000 });
        await expect(page.getByTestId('settlement-net-refund')).toContainText('0.00');
        const kept = (await forfeited.innerText()).replace(/[^0-9.,]/g, '');
        await beat(page, 2000);

        // Finalise.
        await page.getByTestId('settlement-finalize').scrollIntoViewIfNeeded();
        await page.getByTestId('settlement-finalize').click();
        // Review #534 m3: the confirm names the forfeit before the STL posts.
        await expect(page.getByTestId('settlement-finalize-forfeited')).toContainText(kept);
        await beat(page, 3000);
        await page.getByTestId('settlement-finalize-confirm').click();
        await expect(page.getByTestId('settlement-status')).toContainText(/final/i, { timeout: 30_000 });
        await expect(page.getByTestId('settlement-deposit-forfeited')).toContainText(kept);
        await beat(page, 3000);

        // The statement PDF, as the print link downloads it.
        const res = await fetch(`${BACKEND}/api/v1/leases/${leases.terminated}/settlement/statement.pdf`, { headers });
        expect(res.status).toBe(200);
        const file = path.join(TAKES_DIR, `settlement-statement-${SUFFIX}.pdf`);
        fs.writeFileSync(file, Buffer.from(await res.arrayBuffer()));
        const text = execFileSync('pdftotext', ['-layout', file, '-']).toString();
        expect(text).toContain('Security deposit forfeited');
        expect(text).toContain(kept);
        await showPdf(page, file, 'settlement statement, finalised');
    } finally {
        await close();
    }
});

test('03 settlement: an overstay waiting for approval holds up finalising until it is approved', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-settlement-waits-for-overstay-approval');
    try {
        await signIn(page, manifest.adminLogin);
        await page.goto(`/en/dashboard/leases/${leases.pending}/settlement`);
        const notice = page.getByTestId('settlement-overstay-pending');
        await expect(notice).toContainText('4,000.00', { timeout: 30_000 });
        await notice.scrollIntoViewIfNeeded();
        await expect(page.getByTestId('settlement-finalize')).toBeDisabled();
        await page.getByTestId('settlement-finalize').hover();
        await beat(page, 4000);

        // The server refuses it too, in so many words.
        const refused = await fetch(`${BACKEND}/api/v1/leases/${leases.pending}/settlement/finalize`, {
            method: 'POST', headers: { ...headers, 'Content-Type': 'application/json' },
            body: JSON.stringify({ settlementDate: iso(TODAY), acknowledgeOutstanding: true }),
        });
        const body = await refused.json();
        expect(refused.status).toBeGreaterThanOrEqual(400);
        expect(body.code).toBe('settlement.overstayPending');

        // An accountant approves the changed overstay; finalising is then allowed.
        await page.context().clearCookies();
        await signIn(page, accountant);
        const queue = await chargesSection(page, leases.pending);
        await expect(queue.getByTestId('penalty-row-0')).toContainText('4,000.00');
        await queue.getByTestId('penalty-approve-0').click();
        await beat(page);
        await page.getByTestId('penalty-approve-confirm').click();
        await expect(queue.getByTestId('penalty-row-0')).toHaveCount(0, { timeout: 20_000 });
        await beat(page);

        await page.goto(`/en/dashboard/leases/${leases.pending}/settlement`);
        await expect(page.getByTestId('settlement-earned-rent')).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('settlement-overstay-pending')).toHaveCount(0);
        await page.getByTestId('settlement-finalize').scrollIntoViewIfNeeded();
        const finalize = page.getByTestId('settlement-finalize');
        if (await page.getByTestId('settlement-acknowledge').count()) await page.getByTestId('settlement-acknowledge').check();
        await expect(finalize).toBeEnabled();
        await beat(page, 2000);
        await finalize.click();
        await beat(page, 2000);
        await page.getByTestId('settlement-finalize-confirm').click();
        await expect(page.getByTestId('settlement-status')).toContainText(/final/i, { timeout: 30_000 });
        await beat(page, 3000);
    } finally {
        await close();
    }
});
