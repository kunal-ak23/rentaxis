import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import * as zlib from 'node:zlib';

/**
 * Revenue recognition reconciliation, round 2: the accountant's "Revenue vs advance
 * rent reconciliation as on 31/12" sheet. A calendar year picked in one click, the
 * day columns (total days, revenue days in the period, RRA days after it), the lease
 * type, the deferred balance named RRA (rent received in advance), and the grouping
 * by building with each building's own tie-outs to the general ledger. One take per
 * flow; a take only exists because the assertions in it passed.
 *
 * Runs against the LOCAL recording stack (WT_BASE_URL / WT_BACKEND_URL) and
 * provisions one disposable tenant of its own through the API, with synthetic data
 * only (renters "TEST-…", e-mails "@example.invalid"). The super admin's password
 * comes from WT_SUPERADMIN_PASSWORD, the internal proxy secret, when the stack sets
 * one, from WT_INTERNAL_AUTH; neither is written anywhere.
 *
 * The story, the calendar year 2025 after the year-end run to 31 Dec 2025. Every
 * rent is a round day rate, so rent ÷ total days × days is checkable by hand:
 *   Marina Point
 *     TEST-Faris 101 (1 BHK): 36,500 for 1 Jul 2025 – 30 Jun 2026 (100 a day).
 *       365 days; 184 in 2025 → revenue 18,400; 181 after → RRA 18,100.
 *     TEST-Hala 102 (Office): 73,000 for 2025 (200 a day), terminated 15 Apr 2025.
 *       365 days; 105 in 2025 → revenue 21,000; nothing after → RRA 0.
 *   Palm Court
 *     TEST-Ines 201 (1 BHK): 36,500 for 2025. 365 days, all in 2025 → 36,500; RRA 0.
 *     TEST-Jad 202 (1 BHK): 54,750 for 1 Apr 2025 – 31 Mar 2026 (150 a day).
 *       365 days; 275 in 2025 → 41,250; 90 after → RRA 13,500.
 *   The general ledger: rental income 117,150 in 2025 (39,400 Marina Point, 77,750
 *   Palm Court); advance rent 31,600 on 31 Dec 2025 (18,100 and 13,500).
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8096';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3016';
const SUPERADMIN_EMAIL = process.env.WT_SUPERADMIN_EMAIL || 'admin@rentaxis.com';
const SUPERADMIN_PASSWORD = process.env.WT_SUPERADMIN_PASSWORD || '';
const INTERNAL_AUTH = process.env.WT_INTERNAL_AUTH;

const SLUG = 'revenue-recognition-rra';
const TAKES_DIR = path.join(__dirname, 'takes', SLUG);
const RAW_DIR = path.join(__dirname, 'raw', SLUG);
const SUFFIX = Math.random().toString(36).slice(2, 7);

const P1 = `TEST-Marina Point ${SUFFIX}`;
const P2 = `TEST-Palm Court ${SUFFIX}`;
const U = { faris: `MP-${SUFFIX}-101`, hala: `MP-${SUFFIX}-102`, ines: `PC-${SUFFIX}-201`, jad: `PC-${SUFFIX}-202` };
const CHQ_BASE = 400_000 + (parseInt(SUFFIX, 36) % 500_000);

const YEAR = 2025;
const FROM = '2025-01-01';
const TO = '2025-12-31';
const RRA = 'RRA (rent received in advance)';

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

type Fixtures = { accountant: Cred; p1: string; p2: string };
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

type Grid = { headers: string[]; rows: Record<string, string>[]; bands: string[]; subtotals: Record<string, string>[] };

async function readGrid(page: Page): Promise<Grid> {
    const total = page.getByTestId('grid-total');
    await expect(total).toHaveCount(1);
    const table = page.locator('table').filter({ has: total });
    const headers = (await table.locator('thead th').allTextContents()).map(s => s.trim());
    const items = await table.locator('tbody > tr').evaluateAll(trs =>
        trs.map(tr => ({
            kind: tr.getAttribute('data-testid') ?? '',
            cells: Array.from(tr.querySelectorAll(':scope > td')).map(td => ({
                text: (td.textContent ?? '').trim(), span: Number(td.getAttribute('colspan') ?? 1),
            })),
        })),
    );
    /** A row's cells by header, a spanning cell taking its columns. */
    const byHeader = (cells: { text: string; span: number }[]) => {
        const out: Record<string, string> = {};
        let col = 0;
        for (const c of cells) {
            out[headers[col]] = c.text;
            col += c.span;
        }
        return out;
    };
    return {
        headers,
        rows: items.filter(i => i.kind === 'grid-row').map(i => byHeader(i.cells)),
        bands: items.filter(i => i.kind.startsWith('grid-band-')).map(i => i.cells[0]?.text ?? ''),
        subtotals: items.filter(i => i.kind.startsWith('grid-subtotal-')).map(i => byHeader(i.cells)),
    };
}

const rowOf = (g: Grid, unit: string) => {
    const found = g.rows.filter(r => r['Unit'] === unit);
    expect(found, `exactly one row for ${unit}`).toHaveLength(1);
    return found[0];
};

async function expectTies(page: Page, income: number, rra: number) {
    await expect(page.getByTestId('rr-tie-income-status')).toHaveText('Ties to GL: yes', { timeout: 30_000 });
    await expect(page.getByTestId('rr-tie-deferred-status')).toHaveText('Ties to GL: yes');
    await expect(page.getByTestId('rr-tie-income-report')).toHaveText(money(income));
    await expect(page.getByTestId('rr-tie-income-gl')).toHaveText(money(income));
    await expect(page.getByTestId('rr-tie-deferred-report')).toHaveText(money(rra));
    await expect(page.getByTestId('rr-tie-deferred-gl')).toHaveText(money(rra));
    await expect(page.getByTestId('rr-flagged')).toHaveText('No contract differs from the per-day rule');
}

/** Opens the report through Accounting › General Ledger, as a user would. */
async function openReport(page: Page) {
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
    await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
    await hold(page);
}

/**
 * Scrolls the report table sideways so it starts at the contract rent: rent, total days, revenue days, revenue,
 * RRA days and RRA side by side (they sit past the fold). Column 9 is the rent in both directions.
 */
async function showRraColumns(page: Page) {
    const table = page.locator('table').filter({ has: page.getByTestId('grid-total') });
    await table.locator('thead th').nth(8).evaluate(th => th.scrollIntoView({ inline: 'start', block: 'nearest', behavior: 'smooth' }));
    await hold(page, 1500);
}

/** The year picker and its one-click "Calendar year": 1 Jan – 31 Dec of the year picked. */
async function pickCalendarYear(page: Page, label: string) {
    await page.getByTestId('summary-year').selectOption(String(YEAR));
    await hold(page, 600);
    const button = page.getByTestId('summary-calendar-year');
    await expect(button).toHaveText(label);
    await button.click();
    await expect(page).toHaveURL(new RegExp(`from=${FROM}.*to=${TO}`));
    await expect(page.locator('#sr-from')).toHaveValue(FROM);
    await expect(page.locator('#sr-to')).toHaveValue(TO);
    await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
}

/** Every entry of a .xlsx (a ZIP), inflated, by its name. */
function xlsxEntries(bytes: Buffer): Record<string, string> {
    let eocd = bytes.length - 22;
    while (eocd >= 0 && bytes.readUInt32LE(eocd) !== 0x06054b50) eocd--;
    expect(eocd, 'the workbook is a ZIP').toBeGreaterThanOrEqual(0);
    const count = bytes.readUInt16LE(eocd + 10);
    let at = bytes.readUInt32LE(eocd + 16);
    const parts: Record<string, string> = {};
    for (let i = 0; i < count; i++) {
        const method = bytes.readUInt16LE(at + 10);
        const size = bytes.readUInt32LE(at + 20);
        const nameLen = bytes.readUInt16LE(at + 28);
        const extraLen = bytes.readUInt16LE(at + 30);
        const commentLen = bytes.readUInt16LE(at + 32);
        const local = bytes.readUInt32LE(at + 42);
        const data = local + 30 + bytes.readUInt16LE(local + 26) + bytes.readUInt16LE(local + 28);
        const raw = bytes.subarray(data, data + size);
        const name = bytes.subarray(at + 46, at + 46 + nameLen).toString('utf8');
        parts[name] = (method === 8 ? zlib.inflateRawSync(raw) : raw).toString('utf8');
        at += 46 + nameLen + extraLen + commentLen;
    }
    return parts;
}

// ── 00 ──────────────────────────────────────────────────────────────────────

test.describe.configure({ mode: 'serial' });

test('00 provision a tenant, two buildings, four 2025 contracts, a termination and the year-end run', async () => {
    expect(SUPERADMIN_PASSWORD, 'WT_SUPERADMIN_PASSWORD must be set').not.toBe('');
    const su = await api<{ id: string; role: string; token?: string }>(null, 'POST', '/api/auth/login', {
        email: SUPERADMIN_EMAIL, password: SUPERADMIN_PASSWORD,
    });
    const superAdmin: Actor = { id: su.id, role: su.role, tenantId: null, token: su.token };
    const tenant = await api<{ id: string }>(superAdmin, 'POST', '/api/admin/tenants', { name: `WALKTHROUGH-RRA ${SUFFIX}` });
    const scoped: Actor = { ...superAdmin, tenantId: tenant.id };
    const password = `Walk!${SUFFIX}${Math.random().toString(36).slice(2, 8)}9`;
    const make = async (role: string, slug: string, name: string): Promise<Cred> => {
        const email = `wtrra-${slug}-${SUFFIX}@example.invalid`;
        const user = await api<{ id: string }>(scoped, 'POST', '/api/admin/users', { name, email, password, role, tenantId: tenant.id });
        return { id: user.id, email, password };
    };
    const admin = await make('TENANT_ADMIN', 'admin', `TEST Admin ${SUFFIX}`);
    const accountant = await make('ACCOUNTANT', 'accountant', `TEST Accountant ${SUFFIX}`);
    await api(scoped, 'POST', '/api/v1/finance/accounts/seed');

    const property = (nameEn: string) =>
        api<{ id: string }>(scoped, 'POST', '/api/v1/properties', {
            nameEn, nameAr: nameEn, address: '1 Sample Street, Dubai', emirate: 'DUBAI', type: 'RESIDENTIAL',
        }).then(p => p.id);
    const p1 = await property(P1);
    const p2 = await property(P2);

    const adminActor = await login(admin.email, admin.password, tenant.id);
    const adminApi = <T>(method: string, apiPath: string, body?: unknown) => api<T>(adminActor, method, apiPath, body);

    let chq = CHQ_BASE;
    /** A posted contract in four post-dated cheques; its id. */
    const contract = async (propertyId: string, unitNumber: string, unitType: string, name: string, slug: string,
        rent: number, contractDate: string, start: string, end: string) => {
        const unit = await adminApi<{ id: string }>('POST', '/api/v1/units', {
            property: { id: propertyId }, unitNumber, type: unitType, sizeSqft: 900, expectedRent: rent,
        });
        const renter = await adminApi<{ id: string }>('POST', '/api/v1/renters', {
            nameEn: name, nameAr: name, email: `wtrra-${slug}-${SUFFIX}@example.invalid`,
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
        return draft.id;
    };
    await contract(p1, U.faris, 'BHK1', `TEST-Faris ${SUFFIX}`, 'faris', 36_500, '2025-06-20', '2025-07-01', '2026-06-30');
    const hala = await contract(p1, U.hala, 'OFFICE', `TEST-Hala ${SUFFIX}`, 'hala', 73_000, '2024-12-20', '2025-01-01', '2025-12-31');
    await contract(p2, U.ines, 'BHK1', `TEST-Ines ${SUFFIX}`, 'ines', 36_500, '2024-12-20', '2025-01-01', '2025-12-31');
    await contract(p2, U.jad, 'BHK1', `TEST-Jad ${SUFFIX}`, 'jad', 54_750, '2025-03-20', '2025-04-01', '2026-03-31');

    // The month-end runs to 31 March, Hala's office terminated on 15 April, then the year-end run to 31 December.
    const toMarch = await adminApi<{ failed: number }>('POST', '/api/v1/finance/recognition/run?to=2025-03-31');
    expect(toMarch.failed).toBe(0);
    const ended = await adminApi<{ status: string }>('POST', `/api/v1/leases/${hala}/terminate`, { terminationDate: '2025-04-15' });
    expect(ended.status).toBe('TERMINATED');
    const toYearEnd = await adminApi<{ failed: number }>('POST', `/api/v1/finance/recognition/run?to=${TO}`);
    expect(toYearEnd.failed).toBe(0);

    fx = { accountant, p1, p2 };
});

// ── 01 ──────────────────────────────────────────────────────────────────────

test('01 the calendar year in one click: day columns, RRA, both totals tie to the GL', async ({ browser }) => {
    await flow(browser, '01-calendar-year-days-and-rra', async page => {
        await signIn(page, fx.accountant);
        await hold(page);
        await openReport(page);
        await pickCalendarYear(page, 'Calendar year');
        await expect(page.getByTestId('rr-tie-deferred')).toContainText(RRA);
        await expectTies(page, 117_150, 31_600);

        const g = await readGrid(page);
        expect(g.headers).toEqual(expect.arrayContaining(['Contract type', 'Unit type', 'Total days', 'Revenue days (in period)',
            'Recognised in period', 'Other income in period', 'RRA days (after period end)', RRA]));
        await expect(page.getByTestId('rr-info-note')).toContainText('Contract rent and total days are for information');
        expect(g.headers).not.toContain('Deferred at period end');
        expect(g.rows.map(r => r['Unit'])).toEqual([U.faris, U.hala, U.ines, U.jad]);

        const faris = rowOf(g, U.faris);   // straddles the year end
        expect([faris['Total days'], faris['Revenue days (in period)'], faris['RRA days (after period end)']]).toEqual(['365', '184', '181']);
        expect([amt(faris['Recognised in period']), amt(faris[RRA])]).toEqual([18_400, 18_100]);
        expect([faris['Contract type'], faris['Unit type']]).toEqual(['Residential', '1 BHK']);
        const hala = rowOf(g, U.hala);     // terminated
        expect([hala['Total days'], hala['Revenue days (in period)'], hala['RRA days (after period end)']]).toEqual(['365', '105', '0']);
        expect([amt(hala['Recognised in period']), amt(hala[RRA])]).toEqual([21_000, 0]);
        expect([hala['Contract type'], hala['Unit type'], hala['Status']]).toEqual(['Commercial', 'Office', 'Terminated 15/04/2025']);
        const jad = rowOf(g, U.jad);
        expect([jad['Revenue days (in period)'], jad['RRA days (after period end)']]).toEqual(['275', '90']);
        expect([amt(jad['Recognised in period']), amt(jad[RRA])]).toEqual([41_250, 13_500]);

        // The accountant's own formulas hold on every row: revenue = rent ÷ total days × revenue days, RRA = … × RRA days.
        for (const r of g.rows) {
            expect(amt(r['Other income in period']), `other income ${r['Unit']}`).toBe(0);
            const rate = amt(r['Contract rent']) / Number(r['Total days']);
            expect(amt(r['Recognised in period']), `revenue ${r['Unit']}`).toBeCloseTo(rate * Number(r['Revenue days (in period)']), 2);
            expect(amt(r[RRA]), `RRA ${r['Unit']}`).toBeCloseTo(rate * Number(r['RRA days (after period end)']), 2);
        }
        await page.getByTestId('grid-total').scrollIntoViewIfNeeded();
        await showRraColumns(page);
        await hold(page, 2000);
    });
});

// ── 02 ──────────────────────────────────────────────────────────────────────

test('02 grouped by building: a band, Sub Total and tie-outs per building, on screen and in Excel', async ({ browser }) => {
    await flow(browser, '02-group-by-building-xlsx', async page => {
        await signIn(page, fx.accountant);
        await page.goto(`/en/dashboard/finance/revenue-recognition?from=${FROM}&to=${TO}`);
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await hold(page);
        await page.getByLabel('Group by building').check();
        await hold(page, 500);
        await page.getByTestId('summary-apply').click();
        await expect(page).toHaveURL(/groupBy=building/);
        await expectTies(page, 117_150, 31_600);

        const ties = page.getByTestId('rr-building-ties');
        await expect(ties).toBeVisible();
        await expect(page.getByTestId(`rr-building-tie-${fx.p1}`)).toContainText(P1);
        await expect(page.getByTestId(`rr-building-tie-${fx.p1}`)).toContainText(money(39_400));
        await expect(page.getByTestId(`rr-building-tie-${fx.p1}`)).toContainText(money(18_100));
        await expect(page.getByTestId(`rr-building-tie-${fx.p2}`)).toContainText(money(77_750));
        await expect(page.getByTestId(`rr-building-tie-${fx.p2}`)).toContainText(money(13_500));
        await expect(ties.getByText('Ties to GL: yes')).toHaveCount(4);
        await hold(page, 1500);

        const g = await readGrid(page);
        expect(g.bands).toEqual([
            `${P1} — revenue: Ties to GL: yes (GL ${money(39_400)}); RRA: Ties to GL: yes (GL ${money(18_100)})`,
            `${P2} — revenue: Ties to GL: yes (GL ${money(77_750)}); RRA: Ties to GL: yes (GL ${money(13_500)})`,
        ]);
        expect(g.subtotals.map(s => [amt(s['Recognised in period']), amt(s[RRA])])).toEqual([[39_400, 18_100], [77_750, 13_500]]);
        await page.getByTestId('grid-total').scrollIntoViewIfNeeded();
        await showRraColumns(page);
        await hold(page, 1000);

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
        const parts = xlsxEntries(fs.readFileSync(target));
        // One sheet, the whole organisation (the company), named after the report.
        const sheets = [...parts['xl/workbook.xml'].matchAll(/<sheet [^>]*name="([^"]+)"/g)].map(m => m[1]);
        expect(sheets).toEqual(['Revenue recognition reconciliat']);
        const xml = parts['xl/worksheets/sheet1.xml'];
        expect(xml).toContain('Grouped by: Building');
        expect(xml).toContain(`Ties to GL: yes (GL ${money(117_150)})`);
        expect(xml).toContain(`Ties to GL: yes (GL ${money(31_600)})`);
        expect(xml).toContain(`${P1} — revenue: Ties to GL: yes (GL ${money(39_400)}); RRA: Ties to GL: yes (GL ${money(18_100)})`);
        expect(xml).toContain(`${P2} — revenue: Ties to GL: yes (GL ${money(77_750)}); RRA: Ties to GL: yes (GL ${money(13_500)})`);
        expect(xml.match(/>Sub Total</g) ?? []).toHaveLength(2);
        expect(xml).toContain(RRA);
        // The Sub Totals' revenue and RRA, as numbers in their cells.
        for (const n of [39_400, 18_100, 77_750, 13_500, 117_150, 31_600]) {
            expect(xml, `a cell holding ${n}`).toMatch(new RegExp(`<v>${n}(\\.0)?</v>`));
        }
        await hold(page, 1500);
    });
});

// ── 03 ──────────────────────────────────────────────────────────────────────

test('03 in Arabic: right to left, the RRA and day columns translated, grouped, the same figures', async ({ browser }) => {
    await flow(browser, '03-arabic', async page => {
        const ar = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'messages', 'ar.json'), 'utf8')) as Record<string, Record<string, string>>;
        const intlErrors: string[] = [];
        page.on('console', msg => {
            if (msg.type() === 'error' && /MISSING_MESSAGE|IntlError|next-intl/i.test(msg.text())) intlErrors.push(msg.text());
        });
        await signIn(page, fx.accountant);
        await page.goto('/ar/dashboard/finance/revenue-recognition');
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(page.getByRole('heading', { level: 1, name: ar.Reports.revenueRecognition })).toBeVisible();
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await hold(page);
        await page.getByLabel(ar.Reports.groupByBuilding).check();
        await hold(page, 500);
        await pickCalendarYear(page, ar.Reports.calendarYear);
        await expect(page).toHaveURL(/groupBy=building/);
        await expect(page.getByTestId('rr-tie-income-status')).toHaveText(ar.Reports.rrTiesYes, { timeout: 30_000 });
        await expect(page.getByTestId('rr-tie-deferred-status')).toHaveText(ar.Reports.rrTiesYes);
        await expect(page.getByTestId('rr-tie-income-gl')).toHaveText(money(117_150));
        await expect(page.getByTestId('rr-tie-deferred-gl')).toHaveText(money(31_600));
        await expect(page.getByTestId('rr-building-ties')).toContainText(ar.Reports.rrBuildingTies);
        const body = page.locator('body');
        for (const text of [ar.Reports.rrTieDeferred, ar.Reports.year, ar.Reports.calendarYear, ar.Reports.groupByBuilding,
            'الإيجار المقبوض مقدمًا (RRA)', 'إجمالي الأيام', 'أيام الإيراد (في الفترة)', 'أيام الإيجار المقبوض مقدمًا (بعد نهاية الفترة)',
            'نوع العقد', 'تجاري', 'سكني', 'مكتب', 'المجموع الفرعي']) {
            await expect(body, text).toContainText(text);
        }
        await expect(body).not.toContainText('المؤجل في نهاية الفترة');
        const RAW_KEY = /\b(Reports|Ledger|AccountingNav|Common|Navigation|revrec|col|leaseStatus|unitType)\.[a-zA-Z]/;
        expect((await body.innerText()).match(RAW_KEY)?.[0] ?? null, 'no raw translation key on the page').toBeNull();
        await page.getByTestId('grid-total').scrollIntoViewIfNeeded();
        await hold(page, 1200);
        await showRraColumns(page);
        await hold(page, 1500);
        expect(intlErrors).toEqual([]);
    });
});
