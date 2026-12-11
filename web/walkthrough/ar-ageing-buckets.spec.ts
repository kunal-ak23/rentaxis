import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * AR Ageing by open invoice in 30-day buckets to a year, and total debit / total credit
 * on the Tenant Outstanding (client WhatsApp, 10 Dec 2026):
 *
 *   01 the AR Ageing opens by invoice date, 30-day buckets to a year, one row per
 *      tenant: each open debit in the bucket of its invoice day (an instalment's is
 *      its cheque's date, so a bounce keeps its age); a credit balance negative in
 *      0-30; an instalment past due from its own date
 *   02 the due-date basis; the standard buckets fold the year into Over 90; by invoice
 *      date their first column reads "Today or later"; the totals never move
 *   03 the Tenant Outstanding: total debit, total credit, ledger balance (their
 *      difference), PDCs and net due
 *   04 both reports in Arabic, right to left
 *
 * Fixture (synthetic, its own building), dates counted back from today (T):
 *   TEST-AGE Invoice: a contract of 12,000 in four cheques (T−330, T−240, T−150, T−60).
 *     The T−240 cheque was banked late and returned on T−200; the others cleared.
 *     Charges of 800 (T−338), 1,000 (T−45) and 500 (T−10); a part payment of 300 (T−5)
 *     settles the oldest open debit first, so 500 of the 800 is still open.
 *   TEST-AGE Credit: a contract of 6,000 in two cheques: T−300 cleared, T−100 never
 *     banked (past due, no grace); a payment of 750 (T−20) with nothing to settle.
 *
 * The seeded books are locked through 31 Dec 2025, so nothing posts before 2026: the
 * oldest open debit here is 338 days old (331-360). A debt over a year old is held by
 * ReceivablesInvoiceAgeingIT.
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh. The
 * seed manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test
 * login, read here and never logged. Every visible step goes through the UI; the API
 * only builds the fixture and cross-checks the screen.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8098';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3018';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES_DIR = path.join(__dirname, 'takes', 'ar-ageing-buckets');
const FILES_DIR = path.join(__dirname, 'raw', 'ar-ageing-buckets', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();

const ROUTING = '033020515';
const ACCOUNT = '0011223344556';
const INVOICE = `TEST-AGE Invoice ${SUFFIX}`;
const CREDIT = `TEST-AGE Credit ${SUFFIX}`;

// ── dates ───────────────────────────────────────────────────────────────────

const TODAY = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Dubai', year: 'numeric', month: '2-digit', day: '2-digit' })
    .format(new Date());
const T = (days: number) => {
    const [y, m, d] = TODAY.split('-').map(Number);
    return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
};

/** The 30-day bucket an age in days falls in (ReceivableAgeing.Buckets.MONTHLY). */
const monthly = (days: number) => {
    if (days <= 30) return '0-30 days';
    if (days > 360) return 'Over 360 days';
    const k = Math.ceil(days / 30) - 1;
    return `${30 * k + 1}-${30 * (k + 1)} days`;
};
const MONTHLY = ['0-30 days', ...Array.from({ length: 11 }, (_, i) => `${30 * (i + 1) + 1}-${30 * (i + 2)} days`), 'Over 360 days'];
const STANDARD = ['Current', '1-30 days', '31-60 days', '61-90 days', 'Over 90 days'];

/** A money cell as a number; a blank cell is nil. */
const amt = (s: string | undefined) => (s && s.trim() ? Number(s.replace(/,/g, '')) : 0);

// ── fixture client ──────────────────────────────────────────────────────────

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
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(manifest.adminLogin),
    });
    if (!res.ok) throw new Error(`admin login failed (${res.status})`);
    const u = await res.json();
    headers = { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) { headers['X-Tenant-Id'] = String(u.tenantId); headers['X-User-Tenant-Id'] = String(u.tenantId); }
    if (u.token) headers.Authorization = `Bearer ${u.token}`;
}

type Cheque = { id: string; seqNo: number; chequeDate: string };
type Account = { id: string; group: boolean; active: boolean; accountSubType: string | null; accountType: string; propertyId: string | null; name: string };
type Party = { leaseId: string; renterId: string; unitId: string; rows: Cheque[] };

let propertyId = '';
let chq = 400_000 + Math.floor(Math.random() * 500_000);

async function contract(name: string, slug: string, unitNumber: string, contractDate: string, start: string, rent: number,
    dates: string[]): Promise<Party> {
    const unit = await api<{ id: string }>('POST', '/api/v1/units', {
        property: { id: propertyId }, unitNumber, type: 'BHK1', sizeSqft: 900, expectedRent: rent,
    });
    const renter = await api<{ id: string }>('POST', '/api/v1/renters', {
        nameEn: name, nameAr: name, email: `wt-age-${slug}-${SUFFIX.toLowerCase()}@example.invalid`,
        phone: `+97150${String(1_000_000 + Math.floor(Math.random() * 8_999_999))}`, primaryLanguage: 'EN', createPortalAccount: false,
    });
    const [sy, sm, sd] = start.split('-').map(Number);
    const end = new Date(Date.UTC(sy + 1, sm - 1, sd - 1)).toISOString().slice(0, 10);
    const lease = await api<{ id: string }>('POST', '/api/v1/leases', {
        unitId: unit.id, renterId: renter.id, startDate: start, endDate: end, agreementDate: contractDate, contractDate,
        gracePeriodDays: 0, paymentTerms: dates.length, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CASH', rentVatApplicable: false,
        lines: [{ chargeTypeCode: 'RENT', grossAmount: rent, discountAmount: 0, narration: '', vatApplicable: false }],
    });
    await api('PUT', `/api/v1/leases/${lease.id}/cheques`, dates.map((d, i) => ({
        seqNo: i + 1, postingDate: contractDate, chequeDate: d, payeeBank: 'Sample Bank', amount: rent / dates.length,
        narration: `Rent - instalment ${i + 1}`, mode: 'PDC', chequeNumber: String(chq++),
        routingNumber: ROUTING, draweeAccountNo: ACCOUNT,
    })));
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await api('POST', `/api/v1/leases/${lease.id}/accounts/submit`, {});
    await api('POST', `/api/v1/leases/${lease.id}/post`);
    const rows = (await api<Cheque[]>('GET', `/api/v1/leases/${lease.id}/cheques`)).sort((a, b) => a.seqNo - b.seqNo);
    return { leaseId: lease.id, renterId: renter.id, unitId: unit.id, rows };
}

async function clear(c: Cheque) {
    await api('POST', '/api/v1/cheques/deposit-batch', { chequeIds: [c.id], date: c.chequeDate });
    await api('PUT', `/api/v1/cheques/${c.id}/clear`, { date: c.chequeDate });
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    await signInApi();
    fs.mkdirSync(FILES_DIR, { recursive: true });
    const name = `TEST-AGE House ${SUFFIX}`;
    propertyId = (await api<{ id: string }>('POST', '/api/v1/properties', {
        nameEn: name, nameAr: name, address: '3 Ledger Lane, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
    })).id;

    const a = await contract(INVOICE, 'inv', `AGE-${SUFFIX}-1`, T(-340), T(-330), 12_000, [T(-330), T(-240), T(-150), T(-60)]);
    for (const i of [0, 2, 3]) await clear(a.rows[i]);
    await api('POST', '/api/v1/cheques/deposit-batch', { chequeIds: [a.rows[1].id], date: T(-200) });
    await api('PUT', `/api/v1/cheques/${a.rows[1].id}/bounce`, { date: T(-200), failureReason: 'BOUNCE', notes: 'TEST banked late, returned' });

    const b = await contract(CREDIT, 'cr', `AGE-${SUFFIX}-2`, T(-300), T(-300), 6_000, [T(-300), T(-100)]);
    await clear(b.rows[0]);

    const accounts = await api<Account[]>('GET', '/api/v1/finance/accounts');
    const receivable = accounts.find(x => !x.group && x.accountSubType === 'RECEIVABLE' && x.propertyId === propertyId);
    expect(receivable, 'the building has its own rent receivable').toBeTruthy();
    const incomes = accounts.filter(x => !x.group && x.active && x.accountType === 'INCOME' && (x.propertyId === null || x.propertyId === propertyId));
    const income = incomes.find(x => /other|misc/i.test(x.name)) ?? incomes[0];
    const bank = accounts.find(x => !x.group && x.active && x.accountSubType === 'BANK');
    expect(income && bank, 'an income and a bank account').toBeTruthy();
    const post = (day: string, amount: number, to: Party, charge: boolean, narration: string) =>
        api('POST', '/api/v1/finance/journals', {
            entryDate: day, narration: `TEST ${narration} ${SUFFIX}`, propertyId,
            lines: [
                { accountId: receivable!.id, debit: charge ? amount : null, credit: charge ? null : amount, narration,
                    unitId: to.unitId, leaseId: to.leaseId, renterId: to.renterId },
                { accountId: charge ? income!.id : bank!.id, debit: charge ? null : amount, credit: charge ? amount : null,
                    narration, unitId: to.unitId, leaseId: null, renterId: null },
            ],
        });
    await post(T(-338), 800, a, true, 'Old maintenance charge');
    await post(T(-45), 1000, a, true, 'Maintenance charge');
    await post(T(-10), 500, a, true, 'Key replacement');
    await post(T(-5), 300, a, false, 'Part payment');
    await post(T(-20), 750, b, false, 'Payment in advance');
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

type Grid = { headers: string[]; rows: Record<string, string>[]; bands: string[]; total: Record<string, string> };

/** The table off the screen: headers, data rows keyed by header, bands, and the REPORT TOTAL keyed by header. */
async function readGrid(page: Page): Promise<Grid> {
    const total = page.getByTestId('grid-total');
    await expect(total).toHaveCount(1);
    const table = page.locator('table').filter({ has: total });
    const hs = (await table.locator('thead th').allTextContents()).map(s => s.trim());
    const items = await table.locator('tbody > tr').evaluateAll(trs => trs.map(tr => ({
        kind: tr.getAttribute('data-testid') ?? '',
        cells: Array.from(tr.querySelectorAll(':scope > td')).map(td => ({
            text: (td.textContent ?? '').trim(), span: Number(td.getAttribute('colspan') ?? 1),
        })),
    })));
    const rows: Record<string, string>[] = [];
    const bands: string[] = [];
    let totalRow: Record<string, string> = {};
    for (const it of items) {
        // A label cell may span the leading columns: expand spans so cells line up with the headers.
        const flat = it.cells.flatMap(c => [c.text, ...Array(Math.max(0, c.span - 1)).fill('')]);
        const keyed = Object.fromEntries(hs.map((h, i) => [h, flat[i] ?? '']));
        if (it.kind.startsWith('grid-band')) bands.push(it.cells[0]?.text ?? '');
        else if (it.kind === 'grid-row') rows.push(keyed);
        else if (it.kind === 'grid-total') totalRow = keyed;
    }
    return { headers: hs, rows, bands, total: totalRow };
}

const rowOf = (g: Grid, label: string, tenant: string) => {
    const found = g.rows.filter(r => r[label] === tenant);
    expect(found, `one row for ${tenant}`).toHaveLength(1);
    return found[0];
};

/** Each bucket header with a non-zero figure, and that figure. */
const nonZero = (row: Record<string, string>, buckets: string[]) =>
    Object.fromEntries(buckets.filter(b => amt(row[b]) !== 0).map(b => [b, amt(row[b])]));

async function apply(page: Page) {
    await beat(page, 500);
    await page.getByTestId('summary-apply').click();
    await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
    await beat(page, 1200);
}

async function openAgeing(page: Page, locale: 'en' | 'ar' = 'en') {
    await page.goto(`/${locale}/dashboard/finance/receivables/ageing`);
    await expect(page.getByTestId('summary-filters')).toBeVisible({ timeout: 30_000 });
    await page.locator('#sr-property').selectOption(propertyId);
    await apply(page);
}

const BUCKETS_SUM = (row: Record<string, string>, buckets: string[]) =>
    Math.round(buckets.reduce((s, b) => s + amt(row[b]), 0) * 100) / 100;

// ═════════════════════════════════════════════════════════════════════════════

test('01 AR Ageing by invoice date, 30-day buckets to a year, one row per tenant', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-invoice-basis-monthly-by-tenant');
    try {
        await signIn(page);
        await openAgeing(page);
        await expect(page.getByTestId('ageing-basis')).toHaveValue('INVOICE');
        await expect(page.getByTestId('ageing-buckets')).toHaveValue('MONTHLY');
        await expect(page.getByTestId('ageing-view')).toHaveValue('TENANT');
        const g = await readGrid(page);
        expect(g.headers).toEqual(['Tenant', ...MONTHLY, 'Net due', 'Instalments past due (not received)', 'Total']);
        expect(g.bands, 'one row per tenant, no bands').toEqual([]);

        // Raised T−10 and T−45; the bounce from its cheque's date (T−240), not its return (T−200);
        // what is left of the T−338 charge.
        const inv = rowOf(g, 'Tenant', INVOICE);
        expect(nonZero(inv, MONTHLY)).toEqual({
            [monthly(10)]: 500, [monthly(45)]: 1000, [monthly(240)]: 3000, [monthly(338)]: 500,
        });
        expect(amt(inv['Total'])).toBe(5000);
        expect(BUCKETS_SUM(inv, MONTHLY)).toBe(5000);
        // The credit balance in 0-30, negative; the instalment past due from its own date.
        const cr = rowOf(g, 'Tenant', CREDIT);
        expect(nonZero(cr, MONTHLY)).toEqual({ '0-30 days': -750, [monthly(100)]: 3000 });
        expect(amt(cr['Net due'])).toBe(-750);
        expect(amt(cr['Total'])).toBe(2250);
        expect(BUCKETS_SUM(g.total, MONTHLY)).toBe(7250);
        expect(amt(g.total['Total'])).toBe(7250);
        await page.locator('table').first().evaluate(el => el.parentElement?.scrollBy({ left: 600 }));
        await beat(page, 2500);
        await page.locator('table').first().evaluate(el => el.parentElement?.scrollBy({ left: 2000 }));
        await beat(page, 2500);

        // The same report from the server, and the Excel file carries the 13 bucket headers.
        const json = await api<{ items: { type: string; cells: Record<string, string> }[] }>('GET',
            `/api/v1/finance/reports/ar-ageing?asOf=${TODAY}&propertyId=${propertyId}`);
        expect(json.items.at(-1)?.cells.total).toBe('7250.00');
        await page.getByRole('button', { name: 'Export', exact: true }).click();
        await beat(page, 800);
        const [dl] = await Promise.all([page.waitForEvent('download'), page.getByRole('menuitem', { name: 'CSV', exact: true }).click()]);
        const file = path.join(FILES_DIR, `ar-ageing-${SUFFIX}.csv`);
        await dl.saveAs(file);
        const csv = fs.readFileSync(file, 'utf8');
        expect(csv).toContain(`Tenant,${MONTHLY.join(',')}`);
        expect(csv).toContain(INVOICE);
        await beat(page, 1200);
    } finally { await close(); }
});

test('02 the due-date basis and the standard buckets: the totals stay the same', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-due-basis-standard-buckets');
    try {
        await signIn(page);
        await openAgeing(page);
        const before = await readGrid(page);

        // By due date the late-banked bounce ages from its cheque's date (T−240) too: the same buckets.
        await page.getByTestId('ageing-basis').selectOption('DUE');
        await apply(page);
        await expect(page).toHaveURL(/basis=DUE/);
        const due = await readGrid(page);
        const inv = rowOf(due, 'Tenant', INVOICE);
        expect(nonZero(inv, MONTHLY)).toEqual({
            [monthly(10)]: 500, [monthly(45)]: 1000, [monthly(240)]: 3000, [monthly(338)]: 500,
        });
        expect(nonZero(inv, MONTHLY)).toEqual(nonZero(rowOf(before, 'Tenant', INVOICE), MONTHLY));
        expect(due.total['Total']).toBe(before.total['Total']);
        expect(due.total['Net due']).toBe(before.total['Net due']);
        await page.locator('table').first().evaluate(el => el.parentElement?.scrollBy({ left: 900 }));
        await beat(page, 2500);

        // The standard buckets: everything older than 90 days in one column.
        await page.getByTestId('ageing-buckets').selectOption('STANDARD');
        await apply(page);
        const std = await readGrid(page);
        expect(std.headers).toEqual(['Tenant', ...STANDARD, 'Net due', 'Instalments past due (not received)', 'Total']);
        expect(nonZero(rowOf(std, 'Tenant', INVOICE), STANDARD)).toEqual({ '1-30 days': 500, '31-60 days': 1000, 'Over 90 days': 3500 });
        expect(nonZero(rowOf(std, 'Tenant', CREDIT), STANDARD)).toEqual({ 'Current': -750, 'Over 90 days': 3000 });
        expect(std.total['Total']).toBe(before.total['Total']);
        expect(BUCKETS_SUM(std.total, STANDARD)).toBe(amt(before.total['Total']));
        await beat(page, 2500);

        // The standard buckets by invoice date: the first column is what is invoiced today or later.
        await page.getByTestId('ageing-basis').selectOption('INVOICE');
        await apply(page);
        const stdInv = await readGrid(page);
        expect(stdInv.headers).toEqual(['Tenant', 'Today or later', ...STANDARD.slice(1), 'Net due',
            'Instalments past due (not received)', 'Total']);
        expect(nonZero(rowOf(stdInv, 'Tenant', CREDIT), ['Today or later', ...STANDARD.slice(1)]))
            .toEqual({ 'Today or later': -750, 'Over 90 days': 3000 });
        expect(stdInv.total['Total']).toBe(before.total['Total']);
        await beat(page, 2500);

        // By contract: a band per tenant, the same figures.
        await page.getByTestId('ageing-view').selectOption('CONTRACT');
        await apply(page);
        const byContract = await readGrid(page);
        expect(byContract.bands.some(b => b.includes(INVOICE))).toBe(true);
        expect(byContract.total['Total']).toBe(before.total['Total']);
        await beat(page, 2500);
    } finally { await close(); }
});

test('03 Tenant Outstanding: total debit, total credit, PDCs and net due', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-outstanding-debit-credit');
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/receivables/tenant-outstanding');
        await expect(page.getByTestId('summary-filters')).toBeVisible({ timeout: 30_000 });
        await page.locator('#sr-property').selectOption(propertyId);
        await apply(page);
        const g = await readGrid(page);
        const at = (h: string) => g.headers.indexOf(h);
        expect(at('Total debit')).toBeGreaterThan(-1);
        expect(at('Total debit')).toBeLessThan(at('Total credit'));
        expect(at('Total credit')).toBeLessThan(at('Ledger balance'));
        expect(at('Ledger balance')).toBeLessThan(at('Uncleared PDCs'));
        expect(at('Uncleared PDCs')).toBeLessThan(at('Net due'));

        const inv = rowOf(g, 'Tenant', INVOICE);
        expect([amt(inv['Total debit']), amt(inv['Total credit']), amt(inv['Ledger balance']), amt(inv['Uncleared PDCs']),
            amt(inv['Net due'])]).toEqual([14300, 9300, 5000, 0, 5000]);
        const cr = rowOf(g, 'Tenant', CREDIT);
        expect([amt(cr['Total debit']), amt(cr['Total credit']), amt(cr['Ledger balance']), amt(cr['Uncleared PDCs']),
            amt(cr['Net due'])]).toEqual([6000, 3750, 2250, 3000, -750]);
        for (const r of [...g.rows, g.total]) {
            expect(Math.round((amt(r['Total debit']) - amt(r['Total credit'])) * 100) / 100, 'debit − credit = ledger balance')
                .toBe(amt(r['Ledger balance']));
        }
        await beat(page, 4000);
    } finally { await close(); }
});

test('04 in Arabic, right to left', async ({ browser }) => {
    const { page, close } = await recorded(browser, '04-arabic');
    try {
        await signIn(page);
        await openAgeing(page, 'ar');
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(page.locator('label[for="sr-basis"]')).toHaveText('التقادم حسب');
        await expect(page.getByTestId('ageing-basis').locator('option:checked')).toHaveText('تاريخ الفاتورة');
        const g = await readGrid(page);
        expect(g.headers).toContain('0-30 يومًا');
        expect(g.headers).toContain('أكثر من 360 يومًا');
        expect(amt(g.total[g.headers.at(-1)!])).toBe(7250);
        await beat(page, 3000);

        await page.goto('/ar/dashboard/finance/receivables/tenant-outstanding');
        await expect(page.getByTestId('summary-filters')).toBeVisible({ timeout: 30_000 });
        await page.locator('#sr-property').selectOption(propertyId);
        await apply(page);
        const o = await readGrid(page);
        expect(o.headers).toContain('إجمالي المدين');
        expect(o.headers).toContain('إجمالي الدائن');
        expect(amt(rowOf(o, 'المستأجر', INVOICE)['إجمالي المدين'])).toBe(14300);
        await beat(page, 3000);
    } finally { await close(); }
});
