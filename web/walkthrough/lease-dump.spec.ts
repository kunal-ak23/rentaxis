import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * The Lease Dump report (the accountant's 9 Dec 2026 request): every contract ever
 * created, one row each, with a building and a status filter and a download of all
 * of it.
 *
 *   01 open the report from the Reports menu, see the contracts, filter by building
 *      and by status
 *   02 download the Excel file and check its header and its row count against the
 *      server's own count
 *   03 the page in Arabic: right to left, Arabic headers and status labels
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh. The seed
 * manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test login, read
 * here and never logged. The API only builds the fixture (a second building with two
 * draft contracts next to the seeded portfolio); every visible step goes through the UI.
 * A take exists only because its assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8095';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3015';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const XLSX_TOOL = path.join(__dirname, 'lease-dump-xlsx.py');
const TAKES_DIR = path.join(__dirname, 'takes', 'lease-dump');
const FILES_DIR = path.join(__dirname, 'raw', 'lease-dump', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();
const ANNEX = `TEST-LD Annex ${SUFFIX}`;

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

// ── fixture: a second building with two draft contracts (a new one and a renewal-sized one) ──

const START = new Date(); START.setHours(12, 0, 0, 0); START.setDate(START.getDate() + 5);
const TENANTS = [`TEST-LD Renter A ${SUFFIX}`, `TEST-LD Renter B ${SUFFIX}`];

async function draftLease(propertyId: string, i: number, rent: number) {
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber: `LD-${SUFFIX}-${i}`, type: i === 1 ? 'BHK1' : 'BHK2', sizeSqft: 800, expectedRent: rent,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: TENANTS[i - 1], email: `wt-ld-${i}-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1000000 + Math.floor(Math.random() * 8999999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const end = monthsFrom(START, 12); end.setDate(end.getDate() - 1);
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: iso(START), endDate: iso(end), agreementDate: iso(START), contractDate: iso(START),
        gracePeriodDays: 5, paymentTerms: 3, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CASH', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: rent, discountAmount: i === 2 ? 1000 : 0, narration: '', vatApplicable: false }],
    });
    return lease.id;
}

type Grid = { page: { totalRows: number }; items: { type: string; cells: Record<string, string> }[] };
const dump = (query = '') => api<Grid>('GET', `/api/v1/finance/reports/lease-dump${query}`);

let annexId = '';
let totalAtStart = 0;

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    const property = await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: ANNEX, nameAr: ANNEX, address: '12 Records Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    });
    annexId = property.id;
    await draftLease(annexId, 1, 54000);
    await draftLease(annexId, 2, 72000);
    const all = await dump();
    totalAtStart = all.page.totalRows;
    expect(totalAtStart, 'the seeded portfolio and the two new contracts are in the dump').toBeGreaterThan(2);
    expect((await dump(`?propertyId=${annexId}`)).page.totalRows).toBe(2);
    fs.mkdirSync(FILES_DIR, { recursive: true });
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

const rowsOnScreen = (page: Page) => page.getByTestId('grid-row');

// ═════════════════════════════════════════════════════════════════════════════

test('01 open the report from the Reports menu, see every contract, filter by building and status', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-open-and-filter');
    try {
        await signIn(page);
        // Through the menu: Accounting › Reports › Contract Dump.
        await page.goto('/en/dashboard/finance/trial-balance');
        await page.getByTestId('sidebar-lease-dump').click();
        await expect(page).toHaveURL(/\/dashboard\/finance\/reports\/lease-dump/);
        await expect(page.getByRole('heading', { name: 'Contract Dump' })).toBeVisible({ timeout: 30_000 });
        await expect(rowsOnScreen(page).first()).toBeVisible({ timeout: 30_000 });

        for (const name of ['Contract No.', 'Renewal of', 'New / Renewal', 'Status', 'Building', 'Unit', 'Tenant',
            'Start date', 'End date', 'Contract amount', 'VAT', 'Security deposit', 'Instalments / cheques']) {
            await expect(page.getByRole('columnheader', { name })).toBeVisible();
        }
        // Every contract, from the beginning: the screen says how many and shows the new ones.
        await expect(page.getByText(`Contracts 1–${Math.min(totalAtStart, 200)} of ${totalAtStart}`)).toBeVisible();
        for (const t of TENANTS) await expect(page.getByRole('cell', { name: t })).toBeVisible();
        await expect(page.getByRole('cell', { name: 'Draft' }).first()).toBeVisible();
        await beat(page, 3000);

        // Filter by building: only the annex's two contracts remain.
        await page.getByLabel('Property').selectOption({ label: ANNEX });
        await page.getByTestId('summary-apply').click();
        await expect(rowsOnScreen(page)).toHaveCount(2, { timeout: 30_000 });
        await expect(page.getByText(`Contracts 1–2 of 2`)).toBeVisible();
        for (const t of TENANTS) await expect(page.getByRole('cell', { name: t })).toBeVisible();
        await expect(page).toHaveURL(/propertyId=/);
        await beat(page, 3000);

        // A status that none of them has: nothing matches. Back to Draft: both.
        await page.getByLabel('Contract status').selectOption('TERMINATED');
        await page.getByTestId('summary-apply').click();
        await expect(page.getByTestId('report-empty')).toBeVisible({ timeout: 30_000 });
        await beat(page, 2000);
        await page.getByLabel('Contract status').selectOption('DRAFT');
        await page.getByTestId('summary-apply').click();
        await expect(rowsOnScreen(page)).toHaveCount(2, { timeout: 30_000 });
        await beat(page, 2500);

        // The server agrees with the screen.
        expect((await dump(`?propertyId=${annexId}&status=DRAFT`)).page.totalRows).toBe(2);
    } finally {
        await close();
    }
});

test('02 download the Excel file: its header and its row count match the report', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-download-xlsx');
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/reports/lease-dump');
        await expect(rowsOnScreen(page).first()).toBeVisible({ timeout: 30_000 });
        await beat(page, 1500);

        // The download is the whole report, not the filtered page: filter first to show it is not.
        await page.getByLabel('Property').selectOption({ label: ANNEX });
        await page.getByTestId('summary-apply').click();
        await expect(rowsOnScreen(page)).toHaveCount(2, { timeout: 30_000 });
        const filteredName = path.join(FILES_DIR, 'filtered.xlsx');
        const filtered = await download(page);
        await filtered.saveAs(filteredName);
        const small = readXlsx(filteredName, 'Contract No.', 'Tenant');
        expect(small.contractRows, 'the filtered file holds the annex only').toBe(2);
        expect(small.tenants.sort()).toEqual([...TENANTS].sort());
        await beat(page, 1500);

        // Clear the building: the file holds every contract.
        await page.getByLabel('Property').selectOption('');
        await page.getByTestId('summary-apply').click();
        await expect(page.getByText(`of ${totalAtStart}`)).toBeVisible({ timeout: 30_000 });
        const file = path.join(FILES_DIR, 'lease-dump.xlsx');
        const all = await download(page);
        expect(all.suggestedFilename()).toMatch(/^lease-dump-\d{4}-\d{2}-\d{2}\.xlsx$/);
        await all.saveAs(file);
        const book = readXlsx(file, 'Contract No.', 'Tenant');
        expect(book.header.slice(0, 5)).toEqual(['Contract No.', 'Previous system ref.', 'Renewal of', 'New / Renewal', 'Status']);
        expect(book.header).toContain('Total contract value');
        expect(book.header).toContain('Ejari / DLD ref.');
        expect(book.rtl).toBe(false);
        expect(book.contractRows, 'one row per contract, the server count').toBe(totalAtStart);
        for (const t of TENANTS) expect(book.tenants).toContain(t);
        await beat(page, 3000);
    } finally {
        await close();
    }
});

test('03 the page in Arabic', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-arabic');
    try {
        await signIn(page);
        await page.goto('/ar/dashboard/finance/reports/lease-dump');
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(page.getByRole('heading', { name: 'تفريغ العقود' })).toBeVisible({ timeout: 30_000 });
        await expect(rowsOnScreen(page).first()).toBeVisible({ timeout: 30_000 });
        for (const name of ['رقم العقد', 'الحالة', 'المبنى', 'المستأجر', 'تاريخ البدء', 'تاريخ الانتهاء', 'قيمة العقد']) {
            await expect(page.getByRole('columnheader', { name })).toBeVisible();
        }
        await expect(page.getByRole('cell', { name: 'مسودة' }).first()).toBeVisible();
        await expect(page.getByLabel('حالة العقد')).toBeVisible();
        await beat(page, 3500);

        // The Arabic file: right to left, Arabic headers, the same row count.
        const file = path.join(FILES_DIR, 'lease-dump-ar.xlsx');
        const dl = await download(page);
        expect(dl.suggestedFilename()).toMatch(/-ar\.xlsx$/);
        await dl.saveAs(file);
        const book = readXlsx(file, 'رقم العقد', 'المستأجر');
        expect(book.rtl).toBe(true);
        expect(book.contractRows).toBe(totalAtStart);
        await beat(page, 2000);
    } finally {
        await close();
    }
});

// ── helpers ──────────────────────────────────────────────────────────────────

/** Opens the export menu and takes the Excel file (the menu item is localised: the first item is Excel). */
async function download(page: Page) {
    const waiting = page.waitForEvent('download', { timeout: 60_000 });
    await page.getByRole('button', { name: /Export|تصدير/ }).click();
    await page.getByRole('menuitem').first().click();
    return waiting;
}

function readXlsx(file: string, first: string, tenant: string) {
    const out = execFileSync('python3', ['-I', XLSX_TOOL, file, first, tenant], { encoding: 'utf8' });
    return JSON.parse(out) as { header: string[]; contractRows: number; tenants: string[]; rtl: boolean };
}
