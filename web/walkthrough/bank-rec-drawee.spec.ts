import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * Bank reconciliation with the drawee account (changeset 208), the client's flow end
 * to end (gap note 5 Dec 2026, General Ledger, "Bank reconciliation"), as the
 * accountant:
 *
 *   01 bulk deposit: four matured PDCs banked in one act from the collection page
 *   02 the next day's statement: the mapping wizard finds the drawee account column;
 *      two credits carry the same cheque number and amount, and each is paired with
 *      its own payer's cheque by the account it was drawn on; the clearings are
 *      posted; "Bank GL balance vs statement balance" shows a zero difference
 *   03 a returned-cheque charges line on the following statement: one unmatched line,
 *      and the difference it makes, shown and explained
 *   04 a credit whose drawee account is not the deposited cheque's: never suggested,
 *      and the clear dialog says the cheque is drawn on another account
 *   05 the same page in Arabic: no raw keys, amounts left to right
 *
 * Runs against the local recording stack seeded with "Oasis Crest Properties"
 * (tutorials/recording-stack.sh). The seed manifest (WT_SEED_MANIFEST, gitignored)
 * holds the tenant admin's local test login, read here and never logged. The seed
 * has no accountant: beforeAll creates one through the admin API with a random
 * password made in this run, and every take signs in as that accountant through the
 * login form.
 *
 * beforeAll also adds what the flow needs through the API: a new building (so its
 * bank ledger starts empty and the GL and statement balances are this story's
 * alone), its bank account, and four one-cheque contracts whose cheques carry the
 * account they are drawn on (typed on the cheque's details, as the bulk upload or
 * the details dialog would).
 *
 * The recording and the proof are the same run: each step asserts what the screen
 * shows, and a take exists only because those assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8094';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3014';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'bank-rec-drawee');
const FILES_DIR = path.join(__dirname, 'raw', 'bank-rec-drawee', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();

const pad = (n: number) => String(n).padStart(2, '0');
const iso = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const dmy = (d: Date) => `${pad(d.getDate())}/${pad(d.getMonth() + 1)}/${d.getFullYear()}`;
const daysAgo = (n: number) => { const d = new Date(); d.setHours(12, 0, 0, 0); d.setDate(d.getDate() - n); return d; };
const nf = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });

const CHEQUE_DATE = daysAgo(9);
const DEPOSIT_DATE = daysAgo(3);
const STATEMENT_1 = daysAgo(2);
const STATEMENT_2 = daysAgo(1);
const STATEMENT_3 = daysAgo(0);

type Manifest = { adminLogin: { email: string; password: string } };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

// ── API client (setup only; every visible step goes through the UI) ───────────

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
        body: JSON.stringify({ email: manifest.adminLogin.email, password: manifest.adminLogin.password }),
    });
    if (!res.ok) throw new Error(`admin login failed (${res.status})`);
    const u = await res.json();
    headers = { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) { headers['X-Tenant-Id'] = String(u.tenantId); headers['X-User-Tenant-Id'] = String(u.tenantId); }
    if (u.token) headers.Authorization = `Bearer ${u.token}`;
    return u as { tenantId: string };
}

// ── the story's fixture ──────────────────────────────────────────────────────

type Payer = { key: string; renter: string; amount: number; chequeNo: string; drawee: string; chequeId: string };
const accountant = { email: '', password: '' };
let propertyId = '';
let bankAccountId = '';
let accountNumber = '';
const payers: Payer[] = [];
const payer = (key: string) => payers.find(p => p.key === key)!;

// Two payers' cheques carry the same number and amount: only the account they are
// drawn on tells their credits apart. A third is an ordinary cheque; the fourth
// comes back on a credit whose drawee account is not its own (flow 04).
const SAME_NO = `5${String(Date.now() % 100000).padStart(5, '0')}`;
const PLAN = [
    { key: 'A', renter: `TEST-Drawee Payer A ${SUFFIX}`, amount: 20000, chequeNo: SAME_NO, drawee: '0111-222333-001' },
    { key: 'B', renter: `TEST-Drawee Payer B ${SUFFIX}`, amount: 20000, chequeNo: SAME_NO, drawee: '0444-555666-002' },
    { key: 'C', renter: `TEST-Drawee Payer C ${SUFFIX}`, amount: 15000, chequeNo: `${SAME_NO}1`, drawee: '0777-888999-003' },
    { key: 'D', renter: `TEST-Drawee Payer D ${SUFFIX}`, amount: 18000, chequeNo: `${SAME_NO}2`, drawee: '0123-456789-004' },
];

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    const admin = await signInApi();

    // The accountant: a real ACCOUNTANT login, password made here, never printed.
    accountant.email = `wt-bankrec-accountant-${SUFFIX.toLowerCase()}@example.invalid`;
    accountant.password = `Wt!${randomBytes(9).toString('base64url')}9a`;
    await api('POST', '/api/admin/users', {
        name: `Walkthrough Accountant ${SUFFIX}`, email: accountant.email, password: accountant.password,
        role: 'ACCOUNTANT', tenantId: admin.tenantId,
    });

    // A building of its own: its BANK leaf starts at zero.
    const propertyName = `TEST-Drawee House ${SUFFIX}`;
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: propertyName, nameAr: propertyName, address: '1 Clearing Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    propertyId = property.id;
    const mappings = await api<{ role: string; accountId: string | null }[]>('GET', `/api/v1/properties/${propertyId}/accounts`);
    const bankLeaf = mappings.find(m => m.role === 'BANK')?.accountId;
    expect(bankLeaf, 'the new building has its own BANK leaf').toBeTruthy();

    accountNumber = `0099${SUFFIX}`;
    const bank = await api<{ id: string }>('POST', '/api/v1/bank-accounts', {
        bankName: 'Sample Islamic Bank', accountNumber, iban: null, branchName: 'Business Bay', currency: 'AED',
        property: { id: propertyId }, coaAccount: { id: bankLeaf }, isDefault: false, active: true,
    });
    bankAccountId = bank.id;
    await api('PUT', `/api/v1/finance/bank-reconciliation/bank-accounts/${bankAccountId}/ledgers`, { accountIds: [bankLeaf] });

    const start = iso(CHEQUE_DATE);
    const endD = new Date(CHEQUE_DATE); endD.setFullYear(endD.getFullYear() + 1); endD.setDate(endD.getDate() - 1);
    for (const [i, p] of PLAN.entries()) {
        const unit = await api<{ id: string }>('POST', '/api/v1/units', {
            property: { id: propertyId }, unitNumber: `DR-${SUFFIX}-${i + 1}`, type: 'BHK1', sizeSqft: 800, expectedRent: p.amount,
        });
        const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
            nameEn: p.renter, email: `wt-drawee-${p.key.toLowerCase()}-${SUFFIX.toLowerCase()}@example.invalid`,
            phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
        });
        const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
            unitId: unit.id, renterId: renter.id, startDate: start, endDate: iso(endD), agreementDate: start, contractDate: start,
            gracePeriodDays: 5, paymentTerms: 1, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', rentVatApplicable: false,
            lines: [{ chargeTypeCode: 'RENT', grossAmount: p.amount, discountAmount: 0, narration: '', vatApplicable: false }],
        });
        await api('PUT', `/api/v1/leases/${lease.id}/cheques`, [{
            seqNo: 1, postingDate: start, chequeNumber: p.chequeNo, chequeDate: start, payeeBank: 'Emirates NBD',
            amount: p.amount, narration: 'Rent - 1st Installment', mode: 'PDC',
            // MICR line (changeset 210): routing and account are required on every cheque row.
            routingNumber: '302620122', draweeAccountNo: p.drawee,
        }]);
        // Accounts approval (client answer #2): submit, then the post is the approval.
        await api('POST', `/api/v1/leases/${lease.id}/accounts/submit`, {});
        await api('POST', `/api/v1/leases/${lease.id}/post`);
        const cheques = await api<{ id: string; status: string; draweeAccountNo: string | null }[]>('GET', `/api/v1/leases/${lease.id}/cheques`);
        expect(cheques, `contract ${p.key} has its one cheque`).toHaveLength(1);
        const chequeId = cheques[0].id;
        // The account the cheque is drawn on went in with the grid row; it is stored without the separators.
        expect(cheques[0].draweeAccountNo).toBe(p.drawee.replace(/[\s-]+/g, ''));
        payers.push({ ...p, chequeId });
    }
    fs.mkdirSync(FILES_DIR, { recursive: true });
});

// ── statement files: a generic CSV with a drawee account column ───────────────

type Row = { date: Date; narration: string; chequeNo?: string; drawee?: string; debit?: number; credit?: number; balance: number };
function statement(name: string, rows: Row[]) {
    const q = (s: string) => `"${s.replace(/"/g, '""')}"`;
    const lines = [
        'Transaction Date,Narration,Cheque No,Drawee Account,Debit,Credit,Running Balance',
        ...rows.map(r => [dmy(r.date), q(r.narration), r.chequeNo ?? '', r.drawee ?? '',
            r.debit ? q(nf.format(r.debit)) : '', r.credit ? q(nf.format(r.credit)) : '', q(nf.format(r.balance))].join(',')),
    ];
    const file = path.join(FILES_DIR, `${name}-${SUFFIX}.csv`);
    fs.writeFileSync(file, lines.join('\n') + '\n');
    return file;
}

const CREDIT_B = `INWARD CLG CHQ ${SAME_NO} REF ${SUFFIX}01`;
const CREDIT_A = `INWARD CLG CHQ ${SAME_NO} REF ${SUFFIX}02`;
const CREDIT_C = `INWARD CLG CHQ ${SAME_NO}1 REF ${SUFFIX}03`;
const CHARGES = `RETURNED CHQ CHARGES ${SUFFIX}`;
const CREDIT_D = `INWARD CLG CHQ ${SAME_NO}2 REF ${SUFFIX}04`;
const WRONG_DRAWEE = '0999-000111-777';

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

async function signIn(page: Page, locale: 'en' | 'ar' = 'en') {
    await page.goto(`/${locale}/auth/login`);
    await page.locator('#login-email').fill(accountant.email);
    await page.locator('#login-password').fill(accountant.password);
    await page.locator('#login-password').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

async function openWorkspace(page: Page, locale: 'en' | 'ar' = 'en') {
    await page.goto(`/${locale}/dashboard/finance/bank-reconciliation/${bankAccountId}`);
    await expect(page.getByTestId('pane-statement')).toBeVisible({ timeout: 30_000 });
    await expect(page.getByTestId('gl-summary')).toBeVisible();
    await beat(page);
}

/** Uploads a statement from the bank reconciliation list; the mapping is the saved one after the first file. */
async function importStatement(page: Page, file: string, firstTime: boolean) {
    await page.goto('/en/dashboard/finance/bank-reconciliation');
    const row = page.getByTestId(`bankrec-row-${accountNumber}`);
    await expect(row).toBeVisible({ timeout: 30_000 });
    await beat(page);
    await row.getByTestId(`import-${accountNumber}`).click();
    await page.getByTestId('import-file').setInputFiles(file);
    if (firstTime) {
        // The wizard: the drawee account column is found by its header, beside the cheque number.
        await expect(page.getByTestId('mapping-wizard')).toBeVisible();
        await expect(page.getByTestId('map-chequeNo')).toHaveValue('Cheque No');
        await expect(page.getByTestId('map-draweeAccount')).toHaveValue('Drawee Account');
        await page.getByTestId('map-draweeAccount').scrollIntoViewIfNeeded();
        await beat(page, 1500);
        await expect(page.getByTestId('import-preview')).toBeVisible();
        await page.getByTestId('map-save').click();
    }
    await expect(page.getByTestId('import-preview')).toBeVisible();
    await beat(page, 1500);
    return row;
}

async function commitImport(page: Page, fresh: number) {
    await page.getByTestId('import-commit').click();
    await expect(page.getByTestId('import-done')).toContainText(`Imported: ${fresh} new`);
    await beat(page, 1200);
}

// ── 01 ────────────────────────────────────────────────────────────────────────

test('01 bulk deposit: four matured cheques banked in one act', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-bulk-deposit');
    try {
        await signIn(page);
        // Cheque / Cash Collection, "To deposit": every matured cheque not yet banked.
        await page.goto('/en/dashboard/collections?tab=deposit');
        for (const p of payers) await expect(page.getByTestId(`cheque-row-${p.chequeId}`)).toBeVisible({ timeout: 30_000 });
        await beat(page);
        for (const p of payers) {
            await page.getByTestId(`collection-select-${p.chequeId}`).check();
            await beat(page, 400);
        }
        await expect(page.getByTestId('collection-selected-total')).toContainText(nf.format(73000));
        await page.getByTestId('collection-deposit-selected').click();
        await expect(page.getByTestId('deposit-batch-total')).toContainText('4');
        await page.getByTestId('deposit-batch-date').fill(iso(DEPOSIT_DATE));
        await beat(page);
        await page.getByTestId('deposit-batch-confirm').click();
        // Banked: they leave the to-deposit list.
        for (const p of payers) await expect(page.getByTestId(`cheque-row-${p.chequeId}`)).toHaveCount(0);
        await beat(page, 1500);
        const statuses = await Promise.all(payers.map(p => api<{ status: string }>('GET', `/api/v1/cheques/${p.chequeId}`)));
        expect(statuses.map(s => s.status)).toEqual(['DEPOSITED', 'DEPOSITED', 'DEPOSITED', 'DEPOSITED']);
    } finally {
        await close();
    }
});

// ── 02 ────────────────────────────────────────────────────────────────────────

test('02 next-day statement: drawee-aware pairing, the clearings posted, GL agrees with the statement', async ({ browser }) => {
    const A = payer('A'), B = payer('B'), C = payer('C');
    // B's credit comes first: number and amount alone would hand it A's cheque.
    const file = statement('statement-1', [
        { date: STATEMENT_1, narration: CREDIT_B, chequeNo: SAME_NO, drawee: B.drawee, credit: 20000, balance: 20000 },
        { date: STATEMENT_1, narration: CREDIT_A, chequeNo: SAME_NO, drawee: A.drawee, credit: 20000, balance: 40000 },
        { date: STATEMENT_1, narration: CREDIT_C, chequeNo: C.chequeNo, drawee: C.drawee, credit: 15000, balance: 55000 },
    ]);
    const { page, close } = await recorded(browser, '02-statement-match-clear-gl-zero');
    try {
        await signIn(page);
        await importStatement(page, file, true);
        // The preview carries each line's drawee account.
        await expect(page.getByTestId('import-preview')).toContainText(B.drawee);
        await expect(page.getByTestId('import-preview')).toContainText(A.drawee);
        await commitImport(page, 3);

        await openWorkspace(page);
        await expect(page.getByTestId(`sl-${CREDIT_B}`)).toContainText(B.drawee);
        await page.getByTestId('auto-match').click();
        await expect(page.getByTestId('ws-notice')).toContainText('3 deposited cheques to clear');
        await beat(page, 1200);

        // Each credit is offered its own payer's cheque, on the account it was drawn on.
        const panel = page.getByTestId('clear-suggestions');
        await panel.scrollIntoViewIfNeeded();
        await expect(page.getByTestId('clear-suggestion-1')).toContainText(CREDIT_B);
        await expect(page.getByTestId('clear-cheques-1')).toHaveText(`${SAME_NO} ${B.renter}`);
        await expect(page.getByTestId('clear-suggestion-2')).toContainText(CREDIT_A);
        await expect(page.getByTestId('clear-cheques-2')).toHaveText(`${SAME_NO} ${A.renter}`);
        await expect(page.getByTestId('clear-cheques-3')).toHaveText(`${C.chequeNo} ${C.renter}`);
        for (const n of [1, 2]) await expect(page.getByTestId(`clear-suggestion-${n}`)).toContainText('Cheque no., amount and drawee account');
        for (const n of [1, 2, 3]) await expect(page.getByTestId(`clear-confidence-${n}`)).toHaveText('High');
        await beat(page, 2500);

        // Post the clearing: the existing clear-cheques posting, one CRT per cheque.
        await page.getByTestId('post-high-clearings').click();
        await expect(page.getByTestId('ws-notice')).toContainText('3 clearings posted');
        await expect(page.getByTestId('clear-suggestions')).toHaveCount(0);
        await beat(page, 1500);
        const statuses = await Promise.all([A, B, C].map(p => api<{ status: string }>('GET', `/api/v1/cheques/${p.chequeId}`)));
        expect(statuses.map(s => s.status)).toEqual(['CLEARED', 'CLEARED', 'CLEARED']);

        // Bank GL balance vs statement balance.
        const gl = page.getByTestId('gl-summary');
        await gl.scrollIntoViewIfNeeded();
        await expect(gl.getByTestId('gl-statement')).toHaveText(nf.format(55000));
        await expect(gl.getByTestId('gl-gl')).toHaveText(nf.format(55000));
        await expect(gl.getByTestId('gl-difference')).toHaveText('0.00');
        await expect(gl.getByTestId('gl-agrees')).toBeVisible();
        await beat(page, 3000);
    } finally {
        await close();
    }
});

// ── 03 ────────────────────────────────────────────────────────────────────────

test('03 a returned-cheque charges line: one unmatched line and the difference it makes', async ({ browser }) => {
    const file = statement('statement-2', [
        { date: STATEMENT_2, narration: CHARGES, debit: 52.5, balance: 54947.5 },
    ]);
    const { page, close } = await recorded(browser, '03-unmatched-line-difference');
    try {
        await signIn(page);
        await importStatement(page, file, false);
        await commitImport(page, 1);
        await openWorkspace(page);
        const gl = page.getByTestId('gl-summary');
        await expect(gl.getByTestId('gl-statement')).toHaveText(nf.format(54947.5));
        await expect(gl.getByTestId('gl-gl')).toHaveText(nf.format(55000));
        await expect(gl.getByTestId('gl-difference')).toHaveText('-52.50');
        await expect(gl.getByTestId('gl-unmatched-lines')).toHaveText('-52.50');
        await expect(gl.getByTestId('gl-unexplained')).toHaveText('0.00');
        await expect(gl.getByTestId('gl-explained')).toBeVisible();
        await expect(gl.getByTestId('gl-agrees')).toHaveCount(0);
        await beat(page, 1500);
        await gl.getByTestId('gl-toggle-items').click();
        await expect(gl.getByTestId('gl-lines')).toContainText(CHARGES);
        await expect(gl.getByTestId('gl-lines').locator('tbody tr')).toHaveCount(1);
        await beat(page, 2000);
        // As of the day before, the books still agree.
        await gl.getByTestId('gl-as-of').fill(iso(STATEMENT_1));
        await expect(gl.getByTestId('gl-difference')).toHaveText('0.00');
        await beat(page, 2500);
    } finally {
        await close();
    }
});

// ── 04 ────────────────────────────────────────────────────────────────────────

test('04 a credit on another drawee account is never paired automatically', async ({ browser }) => {
    const D = payer('D');
    const file = statement('statement-3', [
        { date: STATEMENT_3, narration: CREDIT_D, chequeNo: D.chequeNo, drawee: WRONG_DRAWEE, credit: 18000, balance: 72947.5 },
    ]);
    const { page, close } = await recorded(browser, '04-drawee-mismatch-refused');
    try {
        await signIn(page);
        await importStatement(page, file, false);
        await commitImport(page, 1);
        await openWorkspace(page);
        await expect(page.getByTestId(`sl-${CREDIT_D}`)).toContainText(WRONG_DRAWEE);
        await page.getByTestId('auto-match').click();
        await expect(page.getByTestId('ws-notice')).toContainText('no deposited cheque to clear');
        // Same number, same amount, another account: no suggestion, no match.
        await expect(page.getByTestId('clear-suggestions')).toHaveCount(0);
        await expect(page.getByTestId('post-high-clearings')).toBeDisabled();
        await beat(page, 1500);

        // The clear dialog lists the cheque, says it is drawn on another account, and leaves it unticked.
        const lineRow = page.getByTestId(`sl-${CREDIT_D}`);
        const lineId = (await lineRow.locator('[data-testid^="sl-actions-"]').getAttribute('data-testid'))!.replace('sl-actions-', '');
        // Settle the page first: the row menu closes when the page scrolls under it.
        await lineRow.scrollIntoViewIfNeeded();
        await beat(page);
        await expect(async () => {
            if (!(await page.getByTestId(`act-${CREDIT_D}`).isVisible())) await page.getByTestId(`row-menu-${lineId}`).click();
            await expect(page.getByTestId(`act-${CREDIT_D}`)).toBeVisible({ timeout: 2_000 });
        }).toPass({ timeout: 20_000 });
        await page.getByTestId(`act-${CREDIT_D}`).click();
        await page.getByTestId('tab-clear').click();
        await expect(page.getByTestId(`cand-drawee-${D.chequeId}`)).toContainText('Different drawee account');
        await expect(page.getByTestId('candidates')).toContainText(D.drawee);
        await expect(page.getByTestId(`cand-${D.chequeNo}`)).not.toBeChecked();
        await beat(page, 3000);
        await page.getByTestId('line-action').getByRole('button', { name: 'Cancel', exact: true }).click();
        await expect(page.getByTestId('line-action')).toHaveCount(0);
        await beat(page);

        const gl = page.getByTestId('gl-summary');
        await gl.scrollIntoViewIfNeeded();
        await expect(gl.getByTestId('gl-difference')).toHaveText(nf.format(18000 - 52.5));
        const status = await api<{ status: string }>('GET', `/api/v1/cheques/${D.chequeId}`);
        expect(status.status, 'the cheque stays deposited').toBe('DEPOSITED');
        await beat(page, 2000);
    } finally {
        await close();
    }
});

// ── 05 ────────────────────────────────────────────────────────────────────────

test('05 the same page in Arabic: no raw keys, amounts left to right', async ({ browser }) => {
    const { page, close } = await recorded(browser, '05-arabic');
    try {
        await signIn(page, 'ar');
        await openWorkspace(page, 'ar');
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        const gl = page.getByTestId('gl-summary');
        await expect(gl).toContainText('رصيد');
        await expect(gl.getByTestId('gl-difference')).toHaveText(nf.format(18000 - 52.5));
        await expect(gl.getByTestId('gl-difference')).toHaveAttribute('dir', 'ltr');
        await gl.getByTestId('gl-toggle-items').click();
        await expect(gl.getByTestId('gl-lines')).toContainText(CHARGES);
        await beat(page, 2000);
        const text = await page.locator('body').innerText();
        expect(text, 'no raw message keys on the Arabic page').not.toMatch(/BankRec\.|clearMethod_|drawee_(SAME|DIFFERENT)|\bgl[A-Z]\w+/);
        await page.getByTestId(`sl-${CREDIT_D}`).scrollIntoViewIfNeeded();
        await expect(page.getByTestId(`sl-${CREDIT_D}`)).toContainText(WRONG_DRAWEE);
        await beat(page, 2500);
    } finally {
        await close();
    }
});
