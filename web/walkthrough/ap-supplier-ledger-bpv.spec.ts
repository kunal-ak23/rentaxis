import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';
import { execFileSync } from 'node:child_process';

/**
 * Accounts Payable (client request, Dec 2026): "Supplier General Ledger required. Bank Payment Voucher: show all
 * the open invoices for the vendor, then give an option to allocate. When the voucher prints, it must show the
 * allocated invoice details as well."
 *
 *   01 a payment voucher: the form says to pick the supplier first, then lists the supplier's open invoices; the
 *      payment is allocated in full to one invoice and in part to another, the rest left on account, and posted
 *   02 the posted voucher prints, in English from its own page and in Arabic from the vouchers list, with the
 *      allocated invoices (gross, allocated now, balance remaining) reconciled to the amount paid
 *   03 the Supplier Ledger from Accounts Payable: pick the supplier and the period; brought forward, every entry
 *      with its voucher and the supplier's invoice or payment reference, running and closing balance; exported
 *      to Excel, CSV and an Arabic PDF
 *
 * Fixture (synthetic): a new supplier with three posted purchase invoices of 2,000, 1,500 and 800 (T−20, T−15,
 * T−12). The payment of 3,200 is made in the UI.
 *
 * Runs against the local recording stack (tutorials/recording-stack.sh). The seed manifest (WT_SEED_MANIFEST,
 * gitignored) holds the tenant admin's local test login, read here and never logged. Every visible step goes
 * through the UI; the API only builds the fixture and cross-checks the screen.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8091';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3011';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'ap-supplier-ledger-bpv');
const FILES_DIR = path.join(__dirname, 'raw', 'ap-supplier-ledger-bpv', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();

const SUPPLIER = `TEST-AP Coastline Maintenance ${SUFFIX}`;
const SUPPLIER_AR = `الساحل للصيانة ${SUFFIX}`;
const INV = [1, 2, 3].map(i => `CM-${SUFFIX}-0${i}`);
const PAY_REF = `TRF-${SUFFIX}`;

const TODAY = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Dubai', year: 'numeric', month: '2-digit', day: '2-digit' })
    .format(new Date());
const T = (days: number) => {
    const [y, m, d] = TODAY.split('-').map(Number);
    return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
};
/** dd/MM/yyyy, as the screens print a day. */
const screenDate = (iso: string) => `${iso.slice(8, 10)}/${iso.slice(5, 7)}/${iso.slice(0, 4)}`;
const amt = (s: string | undefined) => (s && s.trim() ? Number(s.replace(/[^0-9.-]/g, '')) : 0);

// ── fixture client ──────────────────────────────────────────────────────────

type Manifest = { adminLogin: { email: string; password: string } };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));
let headers: Record<string, string> = {};

async function api<R = unknown>(method: string, apiPath: string, body?: unknown): Promise<R> {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: { 'Content-Type': 'application/json', ...headers },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    if (res.status >= 400) throw new Error(`${method} ${apiPath} failed (${res.status}): ${text.slice(0, 400)}`);
    try { return JSON.parse(text) as R; } catch { return text as R; }
}

async function signInApi() {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(manifest.adminLogin),
    });
    if (!res.ok) throw new Error(`admin login failed (${res.status})`);
    const u = await res.json();
    headers = { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) { headers['X-Tenant-Id'] = String(u.tenantId); headers['X-User-Tenant-Id'] = String(u.tenantId); }
    if (u.token) headers.Authorization = `Bearer ${u.token}`;
}

type Account = { id: string; code: string; name: string; group: boolean; active: boolean; accountSubType: string | null;
    accountType: string; propertyId: string | null };
type Vendor = { id: string; payableAccount: { id: string; code: string; name: string } | null };
type VoucherRow = { id: string; voucherNumber: string | null; invoiceNumber: string | null };
type Allocation = { id: string; live: boolean; invoiceNumber: string | null; amount: number };

let vendor: Vendor;
let bank: Account;
const invoices: VoucherRow[] = [];
let paymentId = '';
let paymentNumber = '';

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    fs.mkdirSync(FILES_DIR, { recursive: true });
    const accounts = await api<Account[]>('GET', '/api/v1/finance/accounts');
    const expense = accounts.find(a => !a.group && a.active && a.accountType === 'EXPENSE' && a.propertyId === null)
        ?? accounts.find(a => !a.group && a.active && a.accountType === 'EXPENSE');
    bank = accounts.find(a => !a.group && a.active && a.accountSubType === 'BANK')!;
    expect(expense && bank, 'an expense and a bank account').toBeTruthy();

    const created = await api<{ id: string }>('POST', '/api/v1/vendors', {
        nameEn: SUPPLIER, nameAr: SUPPLIER_AR, paymentTermsDays: 30, email: `wt-ap-${SUFFIX.toLowerCase()}@example.invalid`,
    });
    vendor = await api<Vendor>('GET', `/api/v1/vendors/${created.id}`);
    expect(vendor.payableAccount, 'the supplier has its payable account').toBeTruthy();

    const book = async (invoiceNumber: string, day: string, amount: number) => {
        const draft = await api<{ id: string }>('POST', '/api/v1/finance/vouchers', {
            docType: 'PISR', docDate: day, vendorId: vendor.id, invoiceNumber, supplierInvoiceDate: day,
            narration: `AC maintenance ${invoiceNumber}`,
            lines: [{ accountId: expense!.id, description: 'AC maintenance', amount, vatRate: 0, propertyId: expense!.propertyId }],
        });
        return api<VoucherRow>('POST', `/api/v1/finance/vouchers/${draft.id}/post`);
    };
    invoices.push(await book(INV[0], T(-20), 2000));
    invoices.push(await book(INV[1], T(-15), 1500));
    invoices.push(await book(INV[2], T(-12), 800));
});

// ── recording helpers ────────────────────────────────────────────────────────

type Take = { page: Page; close: () => Promise<void> };

async function recorded(browser: Browser, name: string): Promise<Take> {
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

/** Opens an Accounts Payable item from the Accounting menu, as a user would. */
async function payableMenu(page: Page, testId: string, locale: 'en' | 'ar' = 'en') {
    await page.goto(`/${locale}/dashboard/finance/journals`);
    const toggle = page.getByTestId('panel-group-toggle-payable');
    await expect(toggle).toBeVisible({ timeout: 30_000 });
    if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
    const link = page.getByTestId(testId);
    await expect(link).toBeVisible();
    await beat(page, 700);
    await link.click();
}

/** The text of a downloaded PDF, whitespace folded. */
function pdfText(file: string): string {
    return execFileSync('pdftotext', ['-layout', file, '-'], { encoding: 'utf8' }).replace(/\s+/g, ' ');
}

/** Saves one choice of an export-style menu (`trigger`) and returns the saved file. */
async function download(page: Page, trigger: string, item: string, name: string): Promise<string> {
    await page.getByTestId(trigger).click();
    await beat(page, 600);
    const [dl] = await Promise.all([page.waitForEvent('download'), page.getByRole('menuitem', { name: item, exact: true }).click()]);
    const file = path.join(FILES_DIR, name);
    await dl.saveAs(file);
    expect(fs.readFileSync(file).subarray(0, 2).length).toBe(2);
    return file;
}

/** Shows page 1 of a PDF in the recorded page, so the take shows what was printed. */
async function showPdf(page: Page, file: string, ms = 4500) {
    const prefix = file.replace(/\.pdf$/, '');
    execFileSync('pdftoppm', ['-png', '-r', '90', '-f', '1', '-l', '1', '-singlefile', file, prefix]);
    const png = fs.readFileSync(`${prefix}.png`).toString('base64');
    await page.setContent(`<html><body style="margin:0;background:#525659;display:flex;justify-content:center">
        <img src="data:image/png;base64,${png}" style="height:100vh;box-shadow:0 0 12px #000"/></body></html>`);
    await beat(page, ms);
    await page.mouse.wheel(0, 400);
    await beat(page, 800);
}

type Grid = { headers: string[]; rows: Record<string, string>[]; bands: string[]; total: Record<string, string>; openings: string[] };

/** The table off the screen: headers, data rows keyed by header, bands, the REPORT TOTAL keyed by header. */
async function readGrid(page: Page): Promise<Grid> {
    const total = page.getByTestId('grid-total');
    await expect(total).toHaveCount(1);
    const table = page.locator('table').filter({ has: total });
    const hs = (await table.locator('thead th').allTextContents()).map(s => s.trim());
    const items = await table.locator('tbody > tr').evaluateAll(trs => trs.map(tr => ({
        kind: tr.getAttribute('data-testid') ?? '',
        text: (tr.textContent ?? '').trim(),
        cells: Array.from(tr.querySelectorAll(':scope > td')).map(td => ({
            text: (td.textContent ?? '').trim(), span: Number(td.getAttribute('colspan') ?? 1),
        })),
    })));
    const rows: Record<string, string>[] = [];
    const bands: string[] = [];
    const openings: string[] = [];
    let totalRow: Record<string, string> = {};
    for (const it of items) {
        const flat = it.cells.flatMap(c => [c.text, ...Array(Math.max(0, c.span - 1)).fill('')]);
        const keyed = Object.fromEntries(hs.map((h, i) => [h, flat[i] ?? '']));
        if (it.kind.startsWith('grid-band')) bands.push(it.cells[0]?.text ?? '');
        else if (it.kind === 'grid-row') rows.push(keyed);
        else if (it.kind === 'grid-total') totalRow = keyed;
        else if (it.kind.includes('opening')) openings.push(it.text);
    }
    return { headers: hs, rows, bands, total: totalRow, openings };
}

// ═════════════════════════════════════════════════════════════════════════════

test('01 payment voucher: the supplier\'s open invoices, allocated in full and in part, then posted', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-bpv-open-invoices-allocate');
    try {
        await signIn(page);
        await payableMenu(page, 'sidebar-payment-voucher');
        await expect(page.getByRole('heading', { name: 'Payment Voucher' })).toBeVisible({ timeout: 30_000 });
        // Before a supplier is picked the form says where the invoices will come from.
        await expect(page.getByTestId('allocate-pick-vendor')).toBeVisible();
        await expect(page.getByTestId('allocate-panel')).toHaveCount(0);
        await beat(page, 1500);

        await page.getByTestId('vendor').selectOption(vendor.id);
        const panel = page.getByTestId('allocate-panel');
        await expect(panel).toBeVisible();
        for (const n of INV) await expect(panel.getByTestId(`allocate-row-${n}`)).toBeVisible();
        await expect(panel.getByTestId(`allocate-row-${INV[0]}`)).toContainText('2,000.00');
        await expect(panel.getByTestId(`allocate-row-${INV[1]}`)).toContainText('1,500.00');
        await expect(panel.getByTestId(`allocate-row-${INV[2]}`)).toContainText('800.00');
        await expect(page.getByTestId('allocate-pick-vendor')).toHaveCount(0);
        await panel.scrollIntoViewIfNeeded();
        await beat(page, 1500);

        // Paid from the bank by transfer, 3,200 on the supplier's account.
        await page.getByRole('textbox', { name: 'Select a bank or cash account' }).fill(bank.code);
        await page.getByRole('button', { name: new RegExp(bank.code) }).first().click();
        await page.getByTestId('payment-method').selectOption('TRANSFER');
        await page.getByTestId('payment-reference').fill(PAY_REF);
        const line = page.getByTestId('voucher-line-0');
        await line.getByRole('textbox', { name: 'Account', exact: true }).fill(vendor.payableAccount!.code);
        await line.getByRole('button', { name: new RegExp(vendor.payableAccount!.code) }).first().click();
        await page.getByTestId('line-amount-0').fill('3200');
        await beat(page);

        // 2,000 settles the first invoice, 1,000 part of the second; 200 stays on account.
        await page.getByTestId(`allocate-amount-${INV[0]}`).fill('2000');
        await page.getByTestId(`allocate-amount-${INV[1]}`).fill('1000');
        await expect(page.getByTestId('allocate-summary')).toContainText('3,000.00');
        await expect(page.getByTestId('allocate-summary')).toContainText('200.00');
        await page.getByTestId('allocate-summary').scrollIntoViewIfNeeded();
        await beat(page, 2000);

        await page.getByTestId('post-voucher').click();
        await page.getByTestId('confirm-post').click();
        const allowNegative = page.getByTestId('voucher-allow-negative-cash');
        await Promise.race([
            page.waitForURL(/\/dashboard\/finance\/vouchers(\?|$)/, { timeout: 30_000 }),
            allowNegative.waitFor({ timeout: 30_000 }),
        ]);
        if (await allowNegative.isVisible().catch(() => false)) {
            await allowNegative.check();
            await page.getByTestId('confirm-post').click();
            await page.waitForURL(/\/dashboard\/finance\/vouchers(\?|$)/, { timeout: 30_000 });
        }
        await beat(page, 1200);

        // Cross-check: the payment settles exactly those two amounts.
        const list = await api<{ content: (VoucherRow & { paymentReference?: string })[] }>('GET',
            `/api/v1/finance/vouchers?docType=BPV&vendorId=${vendor.id}`);
        expect(list.content).toHaveLength(1);
        paymentId = list.content[0].id;
        paymentNumber = list.content[0].voucherNumber!;
        const allocs = (await api<Allocation[]>('GET', `/api/v1/finance/vouchers/${paymentId}/allocations`)).filter(a => a.live);
        expect(allocs.map(a => [a.invoiceNumber, a.amount]).sort()).toEqual([[INV[0], 2000], [INV[1], 1000]]);
        await expect(page.getByTestId(`voucher-row-${paymentId}`)).toContainText(paymentNumber);
        await beat(page, 1500);
    } finally { await close(); }
});

test('02 the printed payment voucher, English and Arabic, with its allocated invoices', async ({ browser }) => {
    expect(paymentId, 'flow 01 posted the payment').toBeTruthy();
    const { page, close } = await recorded(browser, '02-bpv-print-en-ar');
    try {
        await signIn(page);
        await page.goto(`/en/dashboard/finance/vouchers/payment?id=${paymentId}`);
        await expect(page.getByTestId('voucher-number')).toHaveText(paymentNumber, { timeout: 30_000 });
        const settles = page.getByTestId('settlements-panel');
        await expect(settles).toContainText(INV[0]);
        await expect(settles).toContainText(INV[1]);
        await settles.scrollIntoViewIfNeeded();
        await beat(page, 1500);
        await page.getByTestId('print-voucher').scrollIntoViewIfNeeded();

        const en = await download(page, 'print-voucher', 'PDF — English', `payment-voucher-${SUFFIX}-en.pdf`);
        const enText = pdfText(en);
        for (const s of ['Payment Voucher', paymentNumber, SUPPLIER, PAY_REF, 'Allocated invoices', INV[0], INV[1],
            invoices[0].voucherNumber!, invoices[1].voucherNumber!, '2,000.00', '1,500.00', '1,000.00', '500.00',
            '3,000.00', 'On account / advance', '200.00', '3,200.00', 'AED Three Thousand Two Hundred Only',
            'Prepared by', 'Checked by', 'Approved by', 'Received by']) {
            expect(enText, s).toContain(s);
        }
        expect(enText).not.toContain(INV[2]);
        expect(enText).not.toContain('DRAFT');
        await showPdf(page, en);

        // The Arabic print, from the payment's row on the vouchers list.
        await page.goto('/en/dashboard/finance/vouchers');
        const row = page.getByTestId(`voucher-row-${paymentId}`);
        await expect(row).toBeVisible({ timeout: 30_000 });
        await row.scrollIntoViewIfNeeded();
        await beat(page);
        const ar = await download(page, `print-voucher-${paymentId}`, 'PDF — Arabic', `payment-voucher-${SUFFIX}-ar.pdf`);
        const arText = pdfText(ar).normalize('NFKC');
        for (const s of [paymentNumber, INV[0], INV[1], '2,000.00', '1,000.00', '500.00', '200.00', '3,200.00']) {
            expect(arText, s).toContain(s);
        }
        expect(arText, 'Arabic labels').toMatch(/[؀-ۿ]/);
        await showPdf(page, ar, 5000);
    } finally { await close(); }
});

test('03 the Supplier Ledger from Accounts Payable, with its exports', async ({ browser }) => {
    expect(paymentId, 'flow 01 posted the payment').toBeTruthy();
    const { page, close } = await recorded(browser, '03-supplier-ledger');
    try {
        await signIn(page);
        await payableMenu(page, 'sidebar-supplier-ledger');
        await expect(page.getByRole('heading', { name: 'Supplier Ledger' })).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('report-idle')).toContainText('Pick a supplier');
        await beat(page, 1200);

        await page.getByTestId('summary-supplier').selectOption(vendor.id);
        await page.locator('#sr-from').fill(T(-30));
        await page.locator('#sr-to').fill(TODAY);
        await beat(page, 500);
        await page.getByTestId('summary-apply').click();
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await beat(page, 1500);

        const g = await readGrid(page);
        expect(g.headers).toEqual(['Doc Date', 'Doc Type', 'Voucher No', 'Supplier Invoice / Ref', 'Description', 'Debit',
            'Credit', 'Balance']);
        expect(g.bands.join(' ')).toContain(SUPPLIER);
        expect(g.rows.map(r => r['Supplier Invoice / Ref'])).toEqual([...INV, PAY_REF]);
        expect(g.rows.map(r => r['Doc Type'])).toEqual(['Purchase invoice', 'Purchase invoice', 'Purchase invoice', 'Payment voucher']);
        expect(g.rows[3]['Voucher No']).toBe(paymentNumber);
        expect(g.rows[0]['Doc Date']).toBe(screenDate(T(-20)));
        expect(g.rows.map(r => Math.abs(amt(r['Balance'])))).toEqual([2000, 3500, 4300, 1100]);
        expect(amt(g.total['Debit'])).toBe(3200);
        expect(amt(g.total['Credit'])).toBe(4300);
        expect(Math.abs(amt(g.total['Balance']))).toBe(1100);

        // It ties to the supplier's open invoices less the advance: 500 + 800 − 200 = 1,100 owed.
        const items = await api<{ open: number }[]>('GET', `/api/v1/finance/vendors/${vendor.id}/open-items`);
        const advances = await api<{ unallocated: number }[]>('GET', `/api/v1/finance/vouchers/advances?vendorId=${vendor.id}`);
        expect(items.reduce((s, i) => s + i.open, 0) - advances.reduce((s, a) => s + a.unallocated, 0)).toBe(1100);
        await page.locator('table').first().scrollIntoViewIfNeeded();
        await beat(page, 2500);

        const csv = fs.readFileSync(await download(page, 'report-export', 'CSV', `supplier-ledger-${SUFFIX}.csv`), 'utf8');
        for (const s of [...INV, PAY_REF, paymentNumber, 'Balance brought forward', '-1100.00']) expect(csv, s).toContain(s);
        const xlsx = await download(page, 'report-export', 'Excel', `supplier-ledger-${SUFFIX}.xlsx`);
        expect(fs.readFileSync(xlsx).subarray(0, 2).toString()).toBe('PK');
        const pdf = await download(page, 'report-export', 'PDF — Arabic', `supplier-ledger-${SUFFIX}-ar.pdf`);
        const arText = pdfText(pdf).normalize('NFKC');
        for (const s of [...INV, PAY_REF, '3,200.00', '4,300.00', '1,100.00']) expect(arText, s).toContain(s);
        expect(arText).toMatch(/[؀-ۿ]/);
        await showPdf(page, pdf, 4000);

        // The same ledger in Arabic, right to left, opened from the address with the supplier named.
        await page.goto(`/ar/dashboard/finance/payables/supplier-ledger?vendorId=${vendor.id}&from=${T(-30)}&to=${TODAY}`);
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(page.getByTestId('summary-supplier')).toHaveValue(vendor.id);
        const ga = await readGrid(page);
        expect(ga.rows.map(r => Object.values(r).join(' ')).join(' ')).toContain(PAY_REF);
        await beat(page, 3000);
    } finally { await close(); }
});
