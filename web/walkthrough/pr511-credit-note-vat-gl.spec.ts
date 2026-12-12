import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';

/**
 * PR #511: tenant credit note (SCN), VAT return over a free date range, and the
 * General Ledger's "Export all accounts". Every new flow, one take each:
 *
 *   01 credit note from the contract's More actions, no VAT, then its SCN journal
 *   02 credit note from the Accounting menu, with VAT, on a contract whose first
 *      instalment's VAT is declared (its tax invoice issued)
 *   03 the refusals: VAT over what is declared, an amount over what the contract
 *      charged, and a contract whose settlement is finalised
 *   04 reversing the credit note of 01 from the journal screen
 *   05 the VAT return over a custom range (cannot file) and over a quarter (can file)
 *   06 "Export all accounts": CSV and XLSX, an opening-only account in the file, and
 *      the button disabled while a contract or hide-reversed filter is on
 *
 * Runs against the local recording stack seeded with "Oasis Crest Properties"
 * (tutorials/recording-stack.sh). The seed manifest (WT_SEED_MANIFEST, gitignored)
 * holds the tenant admin's local test login; it is read here and never logged.
 * Signs in through the login form as the tenant admin, who raises credit notes in
 * a small landlord's office.
 *
 * beforeAll adds what the seed lacks, through the API: a VAT contract with its first
 * instalment's tax point posted, and an ended contract whose settlement is finalised.
 * The second needs EXPIRED, which only the midnight expiry sweep sets (it is off in a
 * recording stack, and there is no endpoint for it), so that one status is written
 * straight to this stack's own database, as the sweep would.
 *
 * The recording and the proof are the same run: each step asserts what the screen
 * shows, and a take exists only because those assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8088';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3008';
const DB = process.env.WT_DB || 'rentaxis_wt_fin';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'pr511-credit-note-vat-gl');
const DOWNLOADS_DIR = path.join(__dirname, 'raw', 'pr511', 'downloads');
const SUFFIX = Math.random().toString(36).slice(2, 6).toUpperCase();

const YEAR = new Date().getFullYear();
const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const TODAY = iso(new Date());
const D = (m: number, d: number) => `${YEAR}-${pad(m)}-${pad(d)}`;
const nf = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });

type Manifest = {
    tenant: { id: string };
    adminLogin: { email: string; password: string };
    properties: { tower: string; marina: string };
    units: Record<string, string>;
    leases: Record<string, string>;
    accounts: { tower: Record<string, string>; marina: Record<string, string> };
};
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

// ── API client (setup only; every visible step goes through the UI) ───────────

let headers: Record<string, string> = {};

async function rawApi(method: string, apiPath: string, body?: unknown) {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: { 'Content-Type': 'application/json', ...headers },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    let parsed: unknown = text;
    try { parsed = JSON.parse(text); } catch { /* not JSON */ }
    return { status: res.status, body: parsed as unknown };
}

async function api<T = unknown>(method: string, apiPath: string, body?: unknown): Promise<T> {
    const res = await rawApi(method, apiPath, body);
    if (res.status >= 400) throw new Error(`${method} ${apiPath} failed (${res.status}): ${JSON.stringify(res.body).slice(0, 400)}`);
    return res.body as T;
}

async function signInApi() {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: manifest.adminLogin.email, password: manifest.adminLogin.password }),
    });
    if (!res.ok) throw new Error(`admin login failed (${res.status})`);
    const u = await res.json();
    headers = { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) { headers['X-Tenant-Id'] = String(u.tenantId); headers['X-User-Tenant-Id'] = String(u.tenantId); }
    if (u.token) headers.Authorization = `Bearer ${u.token}`;
}

type Account = { id: string; code: string; name: string };
let accounts: Account[] = [];
const account = (id: string) => {
    const a = accounts.find(x => x.id === id);
    if (!a) throw new Error(`account ${id} not in the chart`);
    return a;
};

async function renter(name: string) {
    const email = `${name.toLowerCase().replace(/[^a-z0-9]+/g, '-')}-${SUFFIX.toLowerCase()}@example.invalid`;
    const phone = `+97150${String(Math.floor(1000000 + Math.random() * 8999999))}`;
    return api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: `${name} ${SUFFIX}`, email, phone, primaryLanguage: 'EN', createPortalAccount: false,
    });
}

type Line = { chargeTypeCode: string; grossAmount: number; discountAmount: number; narration: string; vatApplicable: boolean };
const line = (code: string, gross: number, vat = false): Line =>
    ({ chargeTypeCode: code, grossAmount: gross, discountAmount: 0, narration: '', vatApplicable: vat });

async function postedLease(o: { unitId: string; renterId: string; start: string; end: string; vat: boolean; lines: Line[];
    cheques: { date: string; amount: number }[] }) {
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: o.unitId, renterId: o.renterId, startDate: o.start, endDate: o.end,
        agreementDate: o.start, contractDate: o.start, gracePeriodDays: 5,
        paymentTerms: o.cheques.length, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE',
        rentVatApplicable: o.vat, lines: o.lines,
    });
    await api('PUT', `/api/v1/leases/${lease.id}/cheques`, o.cheques.map((c, i) => ({
        seqNo: i + 1, postingDate: o.start, chequeNumber: `7${SUFFIX.charCodeAt(0)}${i}${Date.now() % 10000}`,
        chequeDate: c.date, payeeBank: 'Emirates NBD', amount: c.amount, narration: `Rent - instalment ${i + 1}`, mode: 'PDC',
        routingNumber: '302620122', draweeAccountNo: '1012345678901', // MICR line, required to post
    })));
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await api('POST', `/api/v1/leases/${lease.id}/accounts/submit`, {});
    await api('POST', `/api/v1/leases/${lease.id}/post`);
    return lease.id;
}

/** A unit of the tower (whose income account the dialog offers) with no contract on it. */
async function freeUnit(taken: Set<string>) {
    const leases = await api<{ unitId: string; status: string }[]>('GET', '/api/v1/leases');
    const busy = new Set(leases.filter(l => l.status !== 'CLOSED').map(l => l.unitId));
    const tower = Object.entries(manifest.units).filter(([key]) => key.startsWith('a')).map(([, id]) => id);
    const id = tower.find(u => !busy.has(u) && !taken.has(u));
    if (!id) throw new Error('no free unit left in the seed; reset the stack');
    taken.add(id);
    return id;
}

// ── scenario state ───────────────────────────────────────────────────────────

const RENT_INCOME = () => account(manifest.accounts.tower.RENTAL_INCOME);
let vatLeaseId = '';
let vatRenterName = '';
let declaredVat = 0;
let settledLeaseId = '';
let scnJournalId = '';
let scnNumber = '';

// One ordered story on one seeded tenant: a failed flow stops the rest instead of
// re-running the setup in a new worker.
test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    accounts = await api<Account[]>('GET', '/api/v1/finance/accounts');
    const taken = new Set<string>();

    // A VAT contract (5% on the rent) running the whole year, four quarterly cheques.
    // Its first instalment's tax point is posted by the VAT run up to 31 January: the
    // tax invoice for January exists, the other three are still planned.
    const vatRenter = await renter('TEST-VAT Tenant');
    vatRenterName = `TEST-VAT Tenant ${SUFFIX}`;
    vatLeaseId = await postedLease({
        unitId: await freeUnit(taken), renterId: vatRenter.id, start: D(1, 1), end: D(12, 31), vat: true,
        lines: [line('RENT', 100000, true)],
        cheques: [D(1, 1), D(4, 1), D(7, 1), D(10, 1)].map(date => ({ date, amount: 26250 })),
    });
    await api('POST', `/api/v1/finance/vat/tax-points/run?to=${D(1, 31)}`);
    type Point = { status: string; vatAmount?: number | string };
    const schedule = await api<Point[] | { points?: Point[]; rows?: Point[] }>('GET', `/api/v1/leases/${vatLeaseId}/vat-schedule`);
    const points: Point[] = Array.isArray(schedule) ? schedule : (schedule.points ?? schedule.rows ?? []);
    declaredVat = points.filter(p => p.status === 'POSTED').reduce((s, p) => s + Number(p.vatAmount ?? 0), 0);
    expect(declaredVat, 'one instalment of VAT declared').toBeGreaterThan(1000);
    expect(declaredVat).toBeLessThan(1500);

    // A contract that ran January to June, ended, and was settled with a balance still
    // due, so it stays EXPIRED (CLOSED only when nothing is left to collect).
    const settledRenter = await renter('TEST-Settled Tenant');
    settledLeaseId = await postedLease({
        unitId: await freeUnit(taken), renterId: settledRenter.id, start: D(1, 1), end: D(6, 30), vat: false,
        lines: [line('RENT', 40000)],
        cheques: [D(1, 1), D(4, 1)].map(date => ({ date, amount: 20000 })),
    });
    execFileSync('psql', ['-h', '127.0.0.1', '-U', 'postgres', '-d', DB, '-qc',
        `update leases set status = 'EXPIRED' where id = '${settledLeaseId}' and status = 'ACTIVE'`]);
    await api('POST', `/api/v1/leases/${settledLeaseId}/settlement/draft`, { deductions: [], applyDeposit: false, notes: 'Moved out' });
    await api('POST', `/api/v1/leases/${settledLeaseId}/settlement/finalize`, { settlementDate: TODAY });
    const settled = await api<{ status: string }>('GET', `/api/v1/leases/${settledLeaseId}`);
    expect(settled.status, 'a balance is still due, so the contract stays EXPIRED').toBe('EXPIRED');
});

// ── recording helpers ────────────────────────────────────────────────────────

type Take = { page: Page; close: () => Promise<void> };

async function recorded(browser: Browser, name: string): Promise<Take> {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const context = await browser.newContext({
        baseURL: BASE_URL,
        viewport: { width: 1440, height: 900 },
        recordVideo: { dir: TAKES_DIR, size: { width: 1440, height: 900 } },
        acceptDownloads: true,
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
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

async function openContract(page: Page, leaseId: string) {
    await page.goto(`/en/dashboard/leases/${leaseId}`);
    await expect(page.getByTestId('lease-more-actions')).toBeVisible({ timeout: 30_000 });
    await beat(page);
}

async function openCreditNoteFromContract(page: Page) {
    await page.getByTestId('lease-more-actions').click();
    await beat(page, 600);
    await page.getByTestId('lease-credit-note').click();
    await expect(page.getByRole('heading', { name: 'Credit note', level: 3 })).toBeVisible();
    await beat(page, 600);
}

async function fillCreditNote(page: Page, o: { amount: string; narration: string; vat?: 'yes' | 'no' }) {
    const income = RENT_INCOME();
    const picker = page.getByTestId('credit-note-account').locator('input');
    await picker.click();
    await picker.pressSequentially(income.code, { delay: 60 });
    await page.getByTestId('credit-note-account').getByRole('button', { name: new RegExp(income.code) }).first().click();
    await expect(picker).toHaveValue(new RegExp(income.code));
    await beat(page, 600);
    const amount = page.locator('#credit-note-amount');
    await amount.click();
    await amount.fill('');
    await amount.pressSequentially(o.amount, { delay: 60 });
    if (o.vat) await page.getByTestId('credit-note-vat').selectOption(o.vat);
    await page.locator('#credit-note-narration').pressSequentially(o.narration, { delay: 25 });
    await beat(page, 700);
}

/**
 * What a downloaded file holds, laid over the page for a few seconds so the take shows the
 * result and not only a click. The lines are read from the downloaded file itself.
 */
async function showFile(page: Page, name: string, lines: string[]) {
    await page.evaluate(({ name, lines }) => {
        const box = document.createElement('div');
        box.id = 'wt-file-view';
        box.style.cssText = 'position:fixed;inset:120px 160px auto 360px;z-index:99999;background:#fffdf7;border:1px solid #d6cfbf;'
            + 'border-radius:12px;box-shadow:0 12px 40px rgba(0,0,0,.25);padding:24px;font:13px system-ui;max-height:640px;overflow:auto';
        const h = document.createElement('h3');
        h.textContent = `Downloaded: ${name}`;
        h.style.cssText = 'margin:0 0 12px;font-size:16px';
        box.appendChild(h);
        for (const l of lines) {
            const p = document.createElement('p');
            p.textContent = l;
            p.style.cssText = 'margin:6px 0;font-family:ui-monospace,monospace;font-size:12px';
            box.appendChild(p);
        }
        document.body.appendChild(box);
    }, { name, lines });
    await page.waitForTimeout(4000);
    await page.evaluate(() => document.getElementById('wt-file-view')?.remove());
    await beat(page, 600);
}

// ── 01 ───────────────────────────────────────────────────────────────────────

test('01 credit note from the contract, no VAT, then its journal', async ({ browser }) => {
    const take = await recorded(browser, '01-contract-credit-note-no-vat');
    const { page } = take;
    try {
        await signIn(page);
        await openContract(page, manifest.leases.ahmed);
        await openCreditNoteFromContract(page);
        // No VAT on this contract: the VAT choice is fixed at "No VAT".
        await expect(page.getByTestId('credit-note-vat')).toBeDisabled();
        await expect(page.getByTestId('credit-note-vat')).toHaveValue('no');
        await fillCreditNote(page, { amount: '500', narration: 'Goodwill: lift out of service for a week' });
        await expect(page.getByTestId('credit-note-total')).toHaveText('500.00');
        await page.getByTestId('credit-note-confirm').click();
        const banner = page.getByTestId('lease-banner');
        await expect(banner).toContainText(/Credit note SCN\S* posted\. The tenant's ledger balance is lower; registered cheques keep their amounts\./);
        scnNumber = (await banner.textContent())!.match(/Credit note (\S+) posted/)![1];
        await beat(page, 1800);

        // The SCN in the journal list, then the journal itself.
        await page.goto('/en/dashboard/finance/journals');
        await page.locator('#jv-doc-type').selectOption('SCN');
        await page.getByRole('button', { name: 'Apply' }).click();
        const row = page.getByRole('link', { name: scnNumber, exact: true });
        await expect(row).toBeVisible();
        await beat(page);
        await row.click();
        await expect(page.getByText(scnNumber).first()).toBeVisible();
        await expect(page.getByText('Posted', { exact: true }).first()).toBeVisible();
        const income = RENT_INCOME();
        await expect(page.getByText(income.name).first()).toBeVisible();
        await expect(page.getByText(/Rent Receivable/).first()).toBeVisible();
        await expect(page.getByText('500.00').first()).toBeVisible();
        await expect(page.getByText('Output VAT')).toHaveCount(0);
        scnJournalId = page.url().split('/').pop()!;
        await beat(page, 2200);
    } finally {
        await take.close();
    }
});

// ── 02 ───────────────────────────────────────────────────────────────────────

test('02 credit note from the Accounting menu, with VAT, on a declared contract', async ({ browser }) => {
    const take = await recorded(browser, '02-accounting-credit-note-with-vat');
    const { page } = take;
    try {
        await signIn(page);
        // #508's Accounting menu: Accounts Receivable, Tenant credit note right after Debit note.
        await page.getByTestId('rail-accounting').click();
        await expect(page).toHaveURL(/\/dashboard\/finance\//);
        const panel = page.getByTestId('nav-panel');
        const toggle = panel.getByTestId('panel-group-toggle-receivable');
        await expect(toggle).toHaveText('Accounts Receivable');
        if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
        await expect(toggle).toHaveAttribute('aria-expanded', 'true');
        const receivable = panel.getByTestId('panel-group-items-receivable');
        const labels = (await receivable.locator('a').allTextContents()).map(x => x.trim());
        expect(labels.indexOf('Tenant credit note'), 'Tenant credit note follows Debit note').toBe(labels.indexOf('Debit note') + 1);
        await beat(page);
        await receivable.getByTestId('sidebar-tenant-credit-note').click();
        await expect(page.getByTestId('credit-note-search')).toBeVisible();
        await beat(page);
        await page.getByTestId('credit-note-search').pressSequentially('TEST-VAT', { delay: 70 });
        const pick = page.getByTestId(`credit-note-pick-${vatLeaseId}`);
        await expect(pick).toBeVisible();
        await expect(page.getByTestId('credit-note-results')).toContainText(vatRenterName);
        await beat(page);
        await pick.click();
        // A VAT contract: VAT is offered and on by default.
        await expect(page.getByTestId('credit-note-vat')).toBeEnabled();
        await expect(page.getByTestId('credit-note-vat')).toHaveValue('yes');
        await fillCreditNote(page, { amount: '1000', narration: 'Rent reduction agreed for January repairs' });
        await expect(page.getByTestId('credit-note-total')).toHaveText('1,050.00');
        await page.getByTestId('credit-note-confirm').click();
        const posted = page.getByTestId('credit-note-posted');
        await expect(posted).toContainText(/Credit note SCN\S* posted on/);
        await beat(page, 1500);
        await posted.getByRole('link', { name: 'Open journal' }).click();
        await expect(page.getByText(/Output VAT/).first()).toBeVisible();
        await expect(page.getByText('50.00').first()).toBeVisible();
        await expect(page.getByText('1,050.00').first()).toBeVisible();
        await beat(page, 2500);
    } finally {
        await take.close();
    }
});

// ── 03 ───────────────────────────────────────────────────────────────────────

test('03 refusals: VAT over declared, over the contract, settled contract', async ({ browser }) => {
    const take = await recorded(browser, '03-credit-note-refusals');
    const { page } = take;
    try {
        await signIn(page);

        // VAT over what is declared: left is the first instalment's VAT less the 50 credited in 02.
        const left = Math.round((declaredVat - 50) * 100) / 100;
        await openContract(page, vatLeaseId);
        await openCreditNoteFromContract(page);
        await fillCreditNote(page, { amount: '30000', narration: 'Too much VAT for what is declared' });
        await page.getByTestId('credit-note-confirm').click();
        const error = page.getByTestId('credit-note-error');
        await expect(error).toContainText('of VAT is declared on this contract and not yet credited');
        await expect(error).toContainText(nf.format(left));
        await expect(error).toContainText('1,500.00');
        await beat(page, 2500);
        await page.getByRole('button', { name: 'Cancel', exact: true }).last().click();

        // More than the contract charged: Fatima's contract charged 78,000 on its receivable,
        // 16,000 of it the deposit the settlement refunds, so 62,000 is creditable.
        await openContract(page, manifest.leases.fatima);
        await openCreditNoteFromContract(page);
        await fillCreditNote(page, { amount: '200000', narration: 'More than the contract charged' });
        // The total is grouped like the register.
        await expect(page.getByTestId('credit-note-total')).toHaveText('200,000.00');
        await page.getByTestId('credit-note-confirm').click();
        await expect(error).toContainText('is more than the contract has charged and not yet credited');
        await expect(error).toContainText('200,000.00');
        await expect(error).toContainText('(62,000.00)');
        await beat(page, 2500);
        await page.getByRole('button', { name: 'Cancel', exact: true }).last().click();

        // A contract whose settlement is finalised.
        await openContract(page, settledLeaseId);
        await openCreditNoteFromContract(page);
        await fillCreditNote(page, { amount: '100', narration: 'After the settlement' });
        await page.getByTestId('credit-note-confirm').click();
        await expect(error).toContainText("This contract's settlement is finalised; nothing more can be credited on it.");
        await beat(page, 2500);
    } finally {
        await take.close();
    }
});

// ── 04 ───────────────────────────────────────────────────────────────────────

test('04 reverse the credit note from the journal screen', async ({ browser }) => {
    expect(scnJournalId, 'flow 01 posted a credit note').not.toBe('');
    const take = await recorded(browser, '04-reverse-credit-note');
    const { page } = take;
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/journals');
        await page.locator('#jv-doc-type').selectOption('SCN');
        await page.getByRole('button', { name: 'Apply' }).click();
        await page.getByRole('link', { name: scnNumber, exact: true }).click();
        await expect(page.getByTestId('reverse-journal')).toBeVisible();
        await beat(page);
        await page.getByTestId('reverse-journal').click();
        await expect(page.getByText(`Post a reversing entry for ${scnNumber}?`)).toBeVisible();
        await page.locator('#jv-reverse-reason').pressSequentially('Raised on the wrong contract', { delay: 30 });
        await beat(page, 700);
        await page.getByRole('dialog').getByRole('button', { name: 'Reverse' }).click();
        // The screen moves to the reversing entry: the mirror of the credit note, posted, linked back to it.
        const back = page.getByRole('link', { name: `Reversal of ${scnNumber}` });
        await expect(back).toBeVisible();
        await expect(page.getByText('500.00').first()).toBeVisible();
        await expect(page.getByTestId('reverse-journal')).toHaveCount(0);
        await beat(page, 2000);
        // The credit note itself now reads Reversed, with no Reverse button left.
        await back.click();
        await expect(page.getByText('Reversed', { exact: true }).first()).toBeVisible();
        await expect(page.getByText(/Reversed by /).first()).toBeVisible();
        await expect(page.getByTestId('reverse-journal')).toHaveCount(0);
        await beat(page, 2200);
    } finally {
        await take.close();
    }
});

// ── 05 ───────────────────────────────────────────────────────────────────────

test('05 VAT return over a custom range, then over a quarter', async ({ browser }) => {
    const take = await recorded(browser, '05-vat-return-range');
    const { page } = take;
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/reports/vat-return');
        await expect(page.getByTestId('vat-from')).toBeVisible();
        await beat(page);

        await page.getByTestId('vat-from').fill(D(1, 15));
        await page.getByTestId('vat-to').fill(D(3, 20));
        await expect(page.getByTestId('vat-status')).toHaveText('Date range (not a filing period)');
        await expect(page.getByTestId('vat-quarter')).toHaveValue('');
        await expect(page.getByText('A date range that is not a whole quarter is for reading only')).toBeVisible();
        await expect(page.getByTestId('vat-file')).toHaveCount(0);
        await expect(page.getByTestId('vat-boxes')).toBeVisible();
        await beat(page, 1500);
        await page.getByText('A date range that is not a whole quarter is for reading only').scrollIntoViewIfNeeded();
        await beat(page, 2000);
        await page.evaluate(() => window.scrollTo(0, 0));

        await page.getByTestId('vat-from').fill(D(1, 1));
        await page.getByTestId('vat-to').fill(D(3, 31));
        await expect(page.getByTestId('vat-status')).toHaveText('Not filed');
        await expect(page.getByTestId('vat-quarter')).toHaveValue(D(1, 1));
        await expect(page.getByTestId('vat-file')).toBeVisible();
        await expect(page.getByTestId('vat-file')).toBeEnabled();
        await beat(page, 1500);
        await page.getByTestId('vat-file').scrollIntoViewIfNeeded();
        await beat(page, 2500);
    } finally {
        await take.close();
    }
});

// ── 06 ───────────────────────────────────────────────────────────────────────

test('06 Export all accounts: CSV and XLSX, opening-only accounts, disabled under a contract filter', async ({ browser }) => {
    const take = await recorded(browser, '06-gl-export-all');
    const { page } = take;
    fs.mkdirSync(DOWNLOADS_DIR, { recursive: true });
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/general-ledger');
        await expect(page.getByTestId('ledger-export-all')).toBeVisible();
        await beat(page);
        // November: accounts that last moved before it (deposits, say) come in as a balance brought forward only.
        const from = D(11, 1);
        const to = D(11, 30);
        await page.locator('#ledger-from').fill(from);
        await page.locator('#ledger-to').fill(to);
        await page.getByRole('button', { name: 'Apply' }).click();
        const all = page.getByTestId('ledger-export-all');
        await expect(all).toBeEnabled();
        await beat(page);

        // CSV
        await all.click();
        await beat(page, 600);
        const [csv] = await Promise.all([
            page.waitForEvent('download'),
            page.getByRole('menuitem', { name: /CSV/ }).click(),
        ]);
        const csvPath = path.join(DOWNLOADS_DIR, csv.suggestedFilename());
        await csv.saveAs(csvPath);
        expect(csv.suggestedFilename()).toMatch(/\.csv$/);
        const rows = fs.readFileSync(csvPath, 'utf8').replace(/^﻿/, '').trim().split(/\r?\n/).slice(1).map(l => l.split(','));
        const byAccount = new Map<string, string[][]>();
        for (const r of rows) byAccount.set(`${r[0]}|${r[1]}`, [...(byAccount.get(`${r[0]}|${r[1]}`) ?? []), r]);
        const openingOnly = [...byAccount.entries()].filter(([, rs]) =>
            rs.length === 1 && rs[0][4] === 'Balance brought forward' && Number(rs[0][7]) !== 0);
        expect(openingOnly.length, 'accounts listed with only their balance brought forward').toBeGreaterThan(0);
        console.log(`  opening-only accounts in the file: ${openingOnly.length}`);
        const closing = [...byAccount.values()].reduce((s, rs) => s + Number(rs[rs.length - 1][7]), 0);
        expect(Math.abs(closing), 'every account\'s closing balance adds up to zero').toBeLessThan(0.005);
        await showFile(page, csv.suggestedFilename(), [
            `${rows.length} rows, ${byAccount.size} accounts; the closing balances add up to ${nf.format(Math.abs(closing))}.`,
            `${openingOnly.length} accounts did not move in the range; each is listed with its balance brought forward only:`,
            ...openingOnly.map(([, rs]) => `${rs[0][0]}  ${rs[0][1]}  ·  ${rs[0][4]}  ${rs[0][7]} ${rs[0][8]}`),
        ]);

        // XLSX
        await all.click();
        await beat(page, 600);
        const [xlsx] = await Promise.all([
            page.waitForEvent('download'),
            page.getByRole('menuitem', { name: /Excel/ }).click(),
        ]);
        const xlsxPath = path.join(DOWNLOADS_DIR, xlsx.suggestedFilename());
        await xlsx.saveAs(xlsxPath);
        expect(xlsx.suggestedFilename()).toMatch(/\.xlsx$/);
        const bytes = fs.readFileSync(xlsxPath);
        expect(bytes.subarray(0, 2).toString('latin1')).toBe('PK');
        expect(bytes.length).toBeGreaterThan(2000);
        await showFile(page, xlsx.suggestedFilename(), [`An Excel workbook (${nf.format(bytes.length / 1024)} KB) of the same rows as the CSV.`]);

        // Hide reversed pairs on: the export would not match the screen, so it is disabled and says why.
        await page.getByLabel('Hide reversed pairs').check();
        await page.getByRole('button', { name: 'Apply' }).click();
        await expect(all).toBeDisabled();
        await expect(all.locator('..')).toHaveAttribute('title', /Clear the unit, contract and hide-reversed filters/);
        await all.hover({ force: true });
        await beat(page, 1800);
        await page.getByLabel('Hide reversed pairs').uncheck();
        await page.getByRole('button', { name: 'Apply' }).click();
        await expect(all).toBeEnabled();
        await beat(page);

        // The contract's Ledger link opens the ledger narrowed to that contract: disabled again.
        const receivable = manifest.accounts.tower.RENT_RECEIVABLE;
        await page.goto(`/en/dashboard/finance/general-ledger?accountIds=${receivable}&leaseId=${manifest.leases.fatima}&from=${D(1, 1)}&to=${to}`);
        await expect(page.getByTestId('ledger-contract-filter')).toBeVisible();
        await expect(all).toBeDisabled();
        await expect(all.locator('..')).toHaveAttribute('title', /Clear the unit, contract and hide-reversed filters/);
        await beat(page, 1500);
        await page.getByTestId('ledger-contract-filter-clear').click();
        await expect(page.getByTestId('ledger-contract-filter')).toHaveCount(0);
        await expect(all).toBeEnabled();
        await beat(page, 2000);
    } finally {
        await take.close();
    }
});
