import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import * as zlib from 'node:zlib';

/**
 * Revenue recognition reconciliation (the accountant's "Revenue recurring
 * reconciliation"): per contract, the rent the ledger recognised before, in and to
 * the end of a period and what it still defers, against the per-day rule, with the
 * two tie-outs to the general ledger above the table. One take per flow; the
 * recording and the proof are the same run, so a take only exists because the
 * assertions in it passed.
 *
 * Runs against the LOCAL recording stack (WT_BASE_URL / WT_BACKEND_URL) and
 * provisions one disposable tenant of its own through the API, with synthetic data
 * only (renters "TEST-…", e-mails "@example.invalid"). The super admin's password
 * comes from WT_SUPERADMIN_PASSWORD (the local DataInitializer default), the
 * internal proxy secret, when the stack sets one, from WT_INTERNAL_AUTH; neither is
 * written anywhere. User passwords are random per run.
 *
 * The story, reported for November 2026 after the month-end run to 30 Nov:
 *   Harbour View (the manager's building)
 *     TEST-Amal 101: 36,500 for 2026 (100 a day). Nov 3,000; before 30,400; deferred 3,100.
 *     TEST-Badr 102: 18,250 for 1 Jul 2026 – 30 Jun 2027 (50 a day). Nov 1,500; before 6,150; deferred 10,600.
 *   Garden Court
 *     TEST-Chen 201: 36,500 for 2026. Nov 3,000; deferred 3,100.
 *     TEST-Dana 202: 36,500 for 2027, signed 20 Nov. Not started; all 36,500 deferred.
 *   The general ledger: rental income moved 7,500 in November (4,500 in Harbour View);
 *   advance rent stands at 53,300 on 30 Nov (13,700 in Harbour View).
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8093';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3013';
const SUPERADMIN_EMAIL = process.env.WT_SUPERADMIN_EMAIL || 'admin@rentaxis.com';
const SUPERADMIN_PASSWORD = process.env.WT_SUPERADMIN_PASSWORD || '';
const INTERNAL_AUTH = process.env.WT_INTERNAL_AUTH;

const SLUG = 'revenue-recognition';
const TAKES_DIR = path.join(__dirname, 'takes', SLUG);
const RAW_DIR = path.join(__dirname, 'raw', SLUG);
const SUFFIX = Math.random().toString(36).slice(2, 7);

const P1 = `TEST-Harbour View ${SUFFIX}`;
const P2 = `TEST-Garden Court ${SUFFIX}`;
const U = { amal: `HV-${SUFFIX}-101`, badr: `HV-${SUFFIX}-102`, chen: `GC-${SUFFIX}-201`, dana: `GC-${SUFFIX}-202` };
const CHQ_BASE = 300_000 + (parseInt(SUFFIX, 36) % 600_000);

const FROM = '2026-11-01';
const TO = '2026-11-30';

const nf = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const money = (n: number) => nf.format(n);
const amt = (s: string | undefined) => (s && s.trim() ? Number(s.replace(/,/g, '')) : 0);

// ── provisioning client ─────────────────────────────────────────────────────

type Actor = { id: string; role: string; tenantId: string | null; token?: string };
type Cred = { id: string; email: string; password: string };

function headersFor(actor: Actor | null): Record<string, string> {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (INTERNAL_AUTH) headers['X-Internal-Auth'] = INTERNAL_AUTH;
    if (actor) {
        headers['X-User-Id'] = actor.id;
        headers['X-User-Role'] = actor.role;
        if (actor.tenantId) {
            headers['X-Tenant-Id'] = actor.tenantId;
            headers['X-User-Tenant-Id'] = actor.tenantId;
        }
        // Since the header-trust fix the backend wants the login's bearer token; the X-User-* headers alone are refused.
        if (actor.token) headers.Authorization = `Bearer ${actor.token}`;
    }
    return headers;
}

async function api<T>(actor: Actor | null, method: string, apiPath: string, body?: unknown): Promise<T> {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: headersFor(actor),
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    let parsed: unknown = text;
    try {
        parsed = JSON.parse(text);
    } catch {
        /* a non-JSON body is its own answer */
    }
    if (res.status >= 400) throw new Error(`${method} ${apiPath} failed (${res.status}): ${text.slice(0, 600)}`);
    return parsed as T;
}

async function login(email: string, password: string, tenantId: string): Promise<Actor> {
    const who = await api<{ id: string; role: string; token?: string }>(null, 'POST', '/api/auth/login', { email, password });
    return { id: who.id, role: who.role, tenantId, token: who.token };
}

type Cheque = {
    id: string; seqNo: number; postingDate: string | null; chequeDate: string | null; debitAccountId: string | null;
    payerName: string | null; amount: number; narration: string | null; rowKind: string | null; vatAmount: number | null;
};

type Fixtures = { accountant: Cred; manager: Cred; p1: string; p2: string };
let fx: Fixtures;

// ── recording ───────────────────────────────────────────────────────────────

const TOURS_DONE = ['admin-onboarding', 'company-user-onboarding', 'finance-overview', 'lease-workflow', 'property-workflow',
    'renter-portal', 'super-admin'];

/** Runs one flow in its own recorded context; a failed flow leaves no take behind. */
async function flow(browser: Browser, takeName: string, body: (page: Page) => Promise<void>) {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const viewport = { width: 1440, height: 900 };
    const context = await browser.newContext({
        baseURL: BASE_URL, viewport, acceptDownloads: true, recordVideo: { dir: TAKES_DIR, size: viewport },
    });
    await context.addInitScript((done: string[]) => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(done));
        } catch {
            /* storage unavailable */
        }
    }, TOURS_DONE);
    const page = await context.newPage();
    const video = page.video();
    let ok = false;
    try {
        await body(page);
        ok = true;
    } finally {
        await context.close();
        if (video) {
            const file = await video.path();
            if (ok) {
                fs.renameSync(file, path.join(TAKES_DIR, `${takeName}.webm`));
                console.log(`  take saved: ${takeName}.webm`);
            } else fs.rmSync(file, { force: true });
        }
    }
}

const hold = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function signIn(page: Page, cred: Cred) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(cred.email);
    await page.locator('#login-password').fill(cred.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
}

// ── reading the report off the screen ───────────────────────────────────────

type Grid = { headers: string[]; rows: Record<string, string>[]; total: string[] };

async function readGrid(page: Page): Promise<Grid> {
    const total = page.getByTestId('grid-total');
    await expect(total).toHaveCount(1);
    const table = page.locator('table').filter({ has: total });
    const headers = (await table.locator('thead th').allTextContents()).map(s => s.trim());
    const items = await table.locator('tbody > tr').evaluateAll(trs =>
        trs.map(tr => ({
            kind: tr.getAttribute('data-testid') ?? '',
            cells: Array.from(tr.querySelectorAll(':scope > td')).map(td => (td.textContent ?? '').trim()),
        })),
    );
    const rows = items.filter(i => i.kind === 'grid-row').map(i => Object.fromEntries(headers.map((h, n) => [h, i.cells[n] ?? ''])));
    return { headers, rows, total: items.find(i => i.kind === 'grid-total')?.cells ?? [] };
}

const rowOf = (g: Grid, unit: string) => {
    const found = g.rows.filter(r => r['Unit'] === unit);
    expect(found, `exactly one row for ${unit}`).toHaveLength(1);
    return found[0];
};

async function expectTies(page: Page, income: number, deferred: number) {
    await expect(page.getByTestId('rr-tie-income-status')).toHaveText('Ties to GL: yes', { timeout: 30_000 });
    await expect(page.getByTestId('rr-tie-deferred-status')).toHaveText('Ties to GL: yes');
    await expect(page.getByTestId('rr-tie-income-report')).toHaveText(money(income));
    await expect(page.getByTestId('rr-tie-income-gl')).toHaveText(money(income));
    await expect(page.getByTestId('rr-tie-deferred-report')).toHaveText(money(deferred));
    await expect(page.getByTestId('rr-tie-deferred-gl')).toHaveText(money(deferred));
    await expect(page.getByTestId('rr-flagged')).toHaveText('No contract differs from the per-day rule');
}

/** Opens the report through Accounting › General Ledger, as a user would, and asks for November. */
async function openNovember(page: Page) {
    await page.goto('/en/dashboard/finance/journals');
    const toggle = page.getByTestId('panel-group-toggle-generalLedger');
    await expect(toggle).toBeVisible();
    if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
    const link = page.getByTestId('sidebar-revenue-recognition');
    await expect(link).toHaveText('Revenue recognition reconciliation');
    await hold(page, 700);
    await link.click();
    await expect(page.getByRole('heading', { level: 1, name: 'Revenue recognition reconciliation' })).toBeVisible();
    await expect(page.locator('#sr-from')).toBeVisible();
    await hold(page);
    await page.locator('#sr-from').fill(FROM);
    await page.locator('#sr-to').fill(TO);
    await hold(page, 500);
    await page.getByTestId('summary-apply').click();
    await expect(page).toHaveURL(new RegExp(`from=${FROM}.*to=${TO}`));
    await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
    await expect(page.getByTestId('rr-expected-through')).toContainText('30/11/2026');
}

/** Every entry of a .xlsx (a ZIP), inflated, as one text. */
function xlsxText(bytes: Buffer): string {
    let eocd = bytes.length - 22;
    while (eocd >= 0 && bytes.readUInt32LE(eocd) !== 0x06054b50) eocd--;
    expect(eocd, 'the workbook is a ZIP').toBeGreaterThanOrEqual(0);
    const count = bytes.readUInt16LE(eocd + 10);
    let at = bytes.readUInt32LE(eocd + 16);
    const parts: string[] = [];
    for (let i = 0; i < count; i++) {
        const method = bytes.readUInt16LE(at + 10);
        const size = bytes.readUInt32LE(at + 20);
        const nameLen = bytes.readUInt16LE(at + 28);
        const extraLen = bytes.readUInt16LE(at + 30);
        const commentLen = bytes.readUInt16LE(at + 32);
        const local = bytes.readUInt32LE(at + 42);
        const data = local + 30 + bytes.readUInt16LE(local + 26) + bytes.readUInt16LE(local + 28);
        const raw = bytes.subarray(data, data + size);
        parts.push((method === 8 ? zlib.inflateRawSync(raw) : raw).toString('utf8'));
        at += 46 + nameLen + extraLen + commentLen;
    }
    return parts.join('\n');
}

// ── 00 ──────────────────────────────────────────────────────────────────────

test.describe.configure({ mode: 'serial' });

test('00 provision a tenant, two buildings, four contracts and the month-end run to 30 Nov', async () => {
    expect(SUPERADMIN_PASSWORD, 'WT_SUPERADMIN_PASSWORD must be set').not.toBe('');
    const su = await api<{ id: string; role: string; token?: string }>(null, 'POST', '/api/auth/login', {
        email: SUPERADMIN_EMAIL, password: SUPERADMIN_PASSWORD,
    });
    const superAdmin: Actor = { id: su.id, role: su.role, tenantId: null, token: su.token };
    const tenant = await api<{ id: string }>(superAdmin, 'POST', '/api/admin/tenants', { name: `WALKTHROUGH-REVREC ${SUFFIX}` });
    const scoped: Actor = { ...superAdmin, tenantId: tenant.id };
    const password = `Walk!${SUFFIX}${Math.random().toString(36).slice(2, 8)}9`;
    const make = async (role: string, slug: string, name: string): Promise<Cred> => {
        const email = `wtrr-${slug}-${SUFFIX}@example.invalid`;
        const user = await api<{ id: string }>(scoped, 'POST', '/api/admin/users', { name, email, password, role, tenantId: tenant.id });
        return { id: user.id, email, password };
    };
    const admin = await make('TENANT_ADMIN', 'admin', `TEST Admin ${SUFFIX}`);
    const accountant = await make('ACCOUNTANT', 'accountant', `TEST Accountant ${SUFFIX}`);
    const manager = await make('PROPERTY_MANAGER', 'manager', `TEST Manager ${SUFFIX}`);
    await api(scoped, 'POST', '/api/v1/finance/accounts/seed');

    const property = (nameEn: string) =>
        api<{ id: string }>(scoped, 'POST', '/api/v1/properties', {
            nameEn, nameAr: nameEn, address: '1 Sample Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
        }).then(p => p.id);
    const p1 = await property(P1);
    const p2 = await property(P2);
    await api(scoped, 'POST', `/api/admin/users/${manager.id}/properties/${p1}`);

    const adminActor = await login(admin.email, admin.password, tenant.id);
    const adminApi = <T>(method: string, apiPath: string, body?: unknown) => api<T>(adminActor, method, apiPath, body);

    let chq = CHQ_BASE;
    /** A posted contract in four post-dated cheques. */
    const contract = async (propertyId: string, unitNumber: string, name: string, slug: string,
        rent: number, contractDate: string, start: string, end: string) => {
        const unit = await adminApi<{ id: string }>('POST', '/api/v1/units', {
            property: { id: propertyId }, unitNumber, type: 'BHK1', sizeSqft: 900, expectedRent: rent,
        });
        const renter = await adminApi<{ id: string }>('POST', '/api/v1/renters', {
            nameEn: name, nameAr: name, email: `wtrr-${slug}-${SUFFIX}@example.invalid`,
            phone: `+97150${String(1_000_000 + Math.floor(Math.random() * 8_999_999))}`,
            primaryLanguage: 'EN', createPortalAccount: false,
        });
        const draft = await adminApi<{ id: string }>('POST', '/api/v1/leases', {
            unitId: unit.id, renterId: renter.id, startDate: start, endDate: end, contractDate, firstDueDate: start,
            paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', gracePeriodDays: 0,
            lines: [{ chargeTypeCode: 'RENT', grossAmount: rent }],
        });
        await adminApi('POST', `/api/v1/leases/${draft.id}/cheques/generate`, { installments: 4, firstDueDate: start, payeeBank: 'Sample Bank' });
        const rows = (await adminApi<Cheque[]>('GET', `/api/v1/leases/${draft.id}/cheques`)).sort((a, b) => a.seqNo - b.seqNo);
        await adminApi('PUT', `/api/v1/leases/${draft.id}/cheques`, rows.map(c => ({
            id: c.id, seqNo: c.seqNo, postingDate: c.postingDate, amount: c.amount, narration: c.narration,
            debitAccountId: c.debitAccountId, payerName: c.payerName, rowKind: c.rowKind, vatAmount: c.vatAmount,
            mode: 'PDC', chequeNumber: String(chq++), chequeDate: c.chequeDate, payeeBank: 'Sample Bank',
            // Synthetic MICR fields: every cheque carries a routing and an account number since #526.
            routingNumber: '099000001', draweeAccountNo: '0000000000001',
        })));
        // Accounts approval (client answer #2): submit, then the post is the approval.
        await adminApi('POST', `/api/v1/leases/${draft.id}/accounts/submit`, {});
        const posted = await adminApi<{ lease: { status: string } }>('POST', `/api/v1/leases/${draft.id}/post`);
        expect(posted.lease.status).toBe('ACTIVE');
    };
    await contract(p1, U.amal, `TEST-Amal ${SUFFIX}`, 'amal', 36_500, '2025-12-20', '2026-01-01', '2026-12-31');
    await contract(p1, U.badr, `TEST-Badr ${SUFFIX}`, 'badr', 18_250, '2026-06-20', '2026-07-01', '2027-06-30');
    await contract(p2, U.chen, `TEST-Chen ${SUFFIX}`, 'chen', 36_500, '2025-12-20', '2026-01-01', '2026-12-31');
    await contract(p2, U.dana, `TEST-Dana ${SUFFIX}`, 'dana', 36_500, '2026-11-20', '2027-01-01', '2027-12-31');

    // The month-end recognition run to 30 November, as Accounting › Revenue recognition posts it.
    const run = await adminApi<{ failed: number }>('POST', `/api/v1/finance/recognition/run?to=${TO}`);
    expect(run.failed).toBe(0);

    fx = { accountant, manager, p1, p2 };
});

// ── 01 ──────────────────────────────────────────────────────────────────────

test('01 an accountant opens November: each contract from the ledger, both totals tie to the GL', async ({ browser }) => {
    await flow(browser, '01-month-ties-to-gl', async page => {
        await signIn(page, fx.accountant);
        await hold(page);
        await openNovember(page);
        await expectTies(page, 7_500, 53_300);

        const g = await readGrid(page);
        expect(g.rows.map(r => r['Unit'])).toEqual([U.chen, U.dana, U.amal, U.badr]);
        const amal = rowOf(g, U.amal);
        expect(amal['Building']).toBe(P1);
        expect(amal['Term start']).toBe('01/01/2026');
        expect(amal['Term end']).toBe('31/12/2026');
        expect(amt(amal['Contract rent'])).toBe(36_500);
        expect(amt(amal['Recognised before period'])).toBe(30_400);
        expect(amt(amal['Recognised in period'])).toBe(3_000);
        expect(amt(amal['Recognised to period end'])).toBe(33_400);
        expect(amt(amal['RRA (rent received in advance)'])).toBe(3_100);
        expect(amt(amal['Expected recognised to date'])).toBe(33_400);
        expect(amt(amal['Difference'])).toBe(0);
        expect(amal['Recognition check']).toBe('OK');
        expect(amal['Status']).toBe('Active');
        const badr = rowOf(g, U.badr);
        expect([amt(badr['Recognised before period']), amt(badr['Recognised in period']), amt(badr['RRA (rent received in advance)'])])
            .toEqual([6_150, 1_500, 10_600]);
        const dana = rowOf(g, U.dana);
        expect(dana['Status']).toBe('Not started');
        expect([amt(dana['Recognised in period']), amt(dana['RRA (rent received in advance)'])]).toEqual([0, 36_500]);
        await page.getByTestId('grid-total').scrollIntoViewIfNeeded();
        await hold(page, 2000);
    });
});

// ── 02 ──────────────────────────────────────────────────────────────────────

test('02 one building: its contracts only, still tied; exported to Excel with the tie-out lines', async ({ browser }) => {
    await flow(browser, '02-building-and-xlsx', async page => {
        await signIn(page, fx.accountant);
        await openNovember(page);
        await page.locator('#sr-property').selectOption(fx.p1);
        await hold(page, 500);
        await page.getByTestId('summary-apply').click();
        await expect(page).toHaveURL(new RegExp(`propertyId=${fx.p1}`));
        await expectTies(page, 4_500, 13_700);
        const g = await readGrid(page);
        expect(g.rows.map(r => r['Unit'])).toEqual([U.amal, U.badr]);
        await hold(page, 1500);

        const trigger = page.getByTestId('report-export');
        await expect(trigger).toBeEnabled();
        await trigger.click();
        await hold(page, 700);
        const [download] = await Promise.all([
            page.waitForEvent('download', { timeout: 90_000 }),
            page.getByRole('menuitem', { name: /excel/i }).click(),
        ]);
        expect(await download.failure()).toBeNull();
        expect(download.suggestedFilename()).toBe(`revenue-recognition-${FROM}-${TO}.xlsx`);
        fs.mkdirSync(RAW_DIR, { recursive: true });
        const target = path.join(RAW_DIR, download.suggestedFilename());
        await download.saveAs(target);
        const text = xlsxText(fs.readFileSync(target));
        expect(text).toContain('Revenue recognition reconciliation');
        expect(text).toContain(`Ties to GL: yes (GL ${money(4_500)})`);
        expect(text).toContain(`Ties to GL: yes (GL ${money(13_700)})`);
        expect(text).toContain(U.amal);
        expect(text).toContain(U.badr);
        expect(text).not.toContain(U.chen);
        await hold(page, 1500);
    });
});

// ── 03 ──────────────────────────────────────────────────────────────────────

test('03 a property manager: not in the menu, refused by URL and by the server', async ({ browser }) => {
    await flow(browser, '03-property-manager-refused', async page => {
        await signIn(page, fx.manager);
        await hold(page);
        await page.getByRole('navigation').first().getByRole('link', { name: 'Accounting' }).click();
        const panel = page.getByTestId('nav-panel');
        await expect(panel).toBeVisible();
        for (const g of await panel.locator('[data-testid^="panel-group-toggle-"]').all()) {
            if ((await g.getAttribute('aria-expanded')) !== 'true') await g.click();
        }
        await hold(page, 1200);
        await expect(panel.getByTestId('sidebar-revenue-recognition')).toHaveCount(0);

        await page.goto(`/en/dashboard/finance/revenue-recognition?from=${FROM}&to=${TO}`);
        await expect(page.getByTestId('page-access-denied')).toBeVisible();
        await expect(page.getByTestId('grid-total')).toHaveCount(0);
        await expect(page.getByTestId('rr-tie-out')).toHaveCount(0);
        await hold(page, 1500);

        for (const p of ['', '/tie-out', '.xlsx']) {
            const res = await page.request.get(`/api/proxy/v1/finance/reports/revenue-recognition${p}?from=${FROM}&to=${TO}`);
            expect(res.status(), `revenue-recognition${p}`).toBe(403);
        }
    });
});

// ── 04 ──────────────────────────────────────────────────────────────────────

test('04 in Arabic: right to left, every label translated, the same figures', async ({ browser }) => {
    await flow(browser, '04-arabic', async page => {
        const ar = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'messages', 'ar.json'), 'utf8')) as Record<string, Record<string, string>>;
        const intlErrors: string[] = [];
        page.on('console', msg => {
            if (msg.type() === 'error' && /MISSING_MESSAGE|IntlError|next-intl/i.test(msg.text())) intlErrors.push(msg.text());
        });
        await signIn(page, fx.accountant);
        await page.goto(`/ar/dashboard/finance/revenue-recognition?from=${FROM}&to=${TO}`);
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(page.getByRole('heading', { level: 1, name: ar.Reports.revenueRecognition })).toBeVisible();
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await expect(page.getByTestId('rr-tie-income-status')).toHaveText(ar.Reports.rrTiesYes);
        await expect(page.getByTestId('rr-tie-deferred-status')).toHaveText(ar.Reports.rrTiesYes);
        await expect(page.getByTestId('rr-tie-income-gl')).toHaveText(money(7_500));
        await expect(page.getByTestId('rr-tie-deferred-gl')).toHaveText(money(53_300));
        const body = page.locator('body');
        for (const text of [ar.Reports.rrTieIncome, ar.Reports.rrTieDeferred, ar.Reports.periodFrom, ar.Reports.contractSearch,
            'المُثبت في الفترة', 'الإيجار المقبوض مقدمًا (RRA)', 'لم يبدأ']) {
            await expect(body).toContainText(text);
        }
        const RAW_KEY = /\b(Reports|Ledger|AccountingNav|Common|Navigation|revrec|col|leaseStatus)\.[a-zA-Z]/;
        expect((await body.innerText()).match(RAW_KEY)?.[0] ?? null, 'no raw translation key on the page').toBeNull();
        await hold(page, 2500);
        expect(intlErrors).toEqual([]);
    });
});
