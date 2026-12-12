import { test, expect, type Browser, type Page } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';

/**
 * PR #508: the Accounting menu in the accountant's order, the Debit note page and
 * the AR summary reports (Tenant Outstanding, Ageing Report - AR, Unit-wise
 * Receivables, Cheque Bounce Report, Advance Paid Report). One take per flow; the
 * recording and the proof are the same run, so a take only exists because the
 * assertions in it passed.
 *
 * Runs against the LOCAL recording stack (WT_BASE_URL / WT_BACKEND_URL) and
 * provisions one disposable tenant of its own through the API, with synthetic
 * data only (renters "TEST-…", e-mails "@example.invalid"). The super admin's
 * password comes from WT_SUPERADMIN_PASSWORD (the local DataInitializer default),
 * the internal proxy secret, when the stack sets one, from WT_INTERNAL_AUTH;
 * neither is written anywhere. User passwords are random per run.
 *
 * The story (rent 12,000 a year in four instalments of 3,000, term 1 Jul 2026 to
 * 30 Jun 2027, no grace days):
 *   Harbour View (the manager's building)
 *     TEST-Amal   101: 1 Jul cleared; 1 Oct PDC never deposited; a CASH instalment
 *                 ten days ago never received; 1 Apr PDC still ahead.
 *     TEST-Badr   102: 1 Jul bounced on 3 Jul, unpaid; 1 Oct cleared; two ahead. A
 *                 manual charge of 500 posted 16 days ago and reversed 5 days ago
 *                 (the straddling reversal).
 *   Garden Court (not the manager's)
 *     TEST-Chen   201: 1 Jul bounced on 3 Jul, unpaid; 1 Oct cleared; terminated
 *                 15 Nov, the two later cheques handed back. Nothing of it may read
 *                 Current: the hand-backs are credited by the termination.
 *   A supplier advance of 2,000 (bank transfer) with nothing allocated.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8086';
const BASE_URL = process.env.WT_BASE_URL || 'http://localhost:3006';
const SUPERADMIN_EMAIL = process.env.WT_SUPERADMIN_EMAIL || 'admin@rentaxis.com';
const SUPERADMIN_PASSWORD = process.env.WT_SUPERADMIN_PASSWORD || '';
const INTERNAL_AUTH = process.env.WT_INTERNAL_AUTH;

const SLUG = 'pr508-ar-reports';
const TAKES_DIR = path.join(__dirname, 'takes', SLUG);
const RAW_DIR = path.join(__dirname, 'raw', SLUG);
const STATE_ADMIN = path.join(RAW_DIR, 'admin.json');
const STATE_ACCOUNTANT = path.join(RAW_DIR, 'accountant.json');
const STATE_MANAGER = path.join(RAW_DIR, 'manager.json');
const SUFFIX = Math.random().toString(36).slice(2, 7);

const P1 = `TEST-Harbour View ${SUFFIX}`;
const P2 = `TEST-Garden Court ${SUFFIX}`;
const AMAL = `TEST-Amal ${SUFFIX}`;
const BADR = `TEST-Badr ${SUFFIX}`;
const CHEN = `TEST-Chen ${SUFFIX}`;
const VENDOR = `TEST-Supplier ${SUFFIX}`;
const U_AMAL = `HV-${SUFFIX}-101`;
const U_BADR = `HV-${SUFFIX}-102`;
const U_CHEN = `GC-${SUFFIX}-201`;
const CHQ_BASE = 200_000 + (parseInt(SUFFIX, 36) % 700_000);

// ── dates ───────────────────────────────────────────────────────────────────

const TODAY = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Dubai', year: 'numeric', month: '2-digit', day: '2-digit' })
    .format(new Date());
const addDays = (iso: string, days: number) => {
    const [y, m, d] = iso.split('-').map(Number);
    return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
};
const daysBetween = (from: string, to: string) => Math.round((Date.parse(to) - Date.parse(from)) / 86_400_000);
const screenDate = (iso: string) => `${iso.slice(8, 10)}/${iso.slice(5, 7)}/${iso.slice(0, 4)}`;

const CONTRACT = '2026-06-20';
const START = '2026-07-01';
const END = '2027-06-30';
const Q2 = '2026-10-01';
const Q3 = '2027-01-01';
const Q4 = '2027-04-01';
const BOUNCED_ON = '2026-07-03';
const TERMINATED_ON = '2026-11-15';
const CASH_DUE = addDays(TODAY, -10);
const JV_ON = addDays(TODAY, -16);
const JV_REVERSED_ON = addDays(TODAY, -5);
const PAST_AS_OF = addDays(TODAY, -11);

/** The ageing bucket a debt `days` late falls in (ReceivableAgeing.bucket). */
const bucket = (days: number) =>
    days <= 0 ? 'Current' : days <= 30 ? '1-30 days' : days <= 60 ? '31-60 days' : days <= 90 ? '61-90 days' : 'Over 90 days';
const BUCKETS = ['Current', '1-30 days', '31-60 days', '61-90 days', 'Over 90 days'];

/**
 * TEST-Chen's net due after the termination: the rent earned to the termination
 * day (day rate × days, month by month, each month rounded) less the 3,000 the
 * October cheque paid. The bounced July cheque's 3,000 is not all of it.
 */
const CHEN_NET_DUE = (() => {
    const rate = 12_000 / 365;
    const months: [number, number][] = [[7, 31], [8, 31], [9, 30], [10, 31], [11, 15]];
    const earned = months.reduce((s, [, days]) => s + Math.round(rate * days * 100) / 100, 0);
    return Math.round((earned - 3000) * 100) / 100;
})();

// ── amounts as the screen prints them ───────────────────────────────────────

const nf = new Intl.NumberFormat('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const money = (n: number) => nf.format(n);
/** A money cell as a number; a blank cell is nil. */
const amt = (s: string | undefined) => (s && s.trim() ? Number(s.replace(/,/g, '')) : 0);

// ── provisioning client ─────────────────────────────────────────────────────

type Actor = { id: string; role: string; tenantId: string | null };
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
    const who = await api<{ id: string; role: string }>(null, 'POST', '/api/auth/login', { email, password });
    return { id: who.id, role: who.role, tenantId };
}

type Cheque = {
    id: string;
    seqNo: number;
    postingDate: string | null;
    chequeNumber: string | null;
    chequeDate: string | null;
    debitAccountId: string | null;
    payerName: string | null;
    amount: number;
    narration: string | null;
    mode: string;
    status: string;
    rowKind: string | null;
    vatAmount: number | null;
};

type Account = { id: string; name: string; code: string; accountType: string; accountSubType: string | null; group: boolean; propertyId: string | null; active: boolean };

type Fixtures = {
    admin: Cred;
    accountant: Cred;
    manager: Cred;
    p1: string;
    p2: string;
    leaseAmal: string;
    incomeAccount: Account;
};

let fx: Fixtures;

// ── recording ───────────────────────────────────────────────────────────────

const TOURS_DONE = ['admin-onboarding', 'company-user-onboarding', 'finance-overview', 'lease-workflow', 'property-workflow',
    'renter-portal', 'super-admin'];

type Take = { page: Page; close: () => Promise<void> };

async function recorded(browser: Browser, takeName: string, state: string | null): Promise<Take> {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const viewport = { width: 1440, height: 900 };
    const context = await browser.newContext({
        baseURL: BASE_URL,
        viewport,
        acceptDownloads: true,
        recordVideo: { dir: TAKES_DIR, size: viewport },
        ...(state ? { storageState: state } : {}),
    });
    await context.addInitScript((done: string[]) => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(done));
        } catch {
            /* storage unavailable */
        }
    }, TOURS_DONE);
    const page = await context.newPage();
    return {
        page,
        close: async () => {
            const video = page.video();
            await context.close();
            if (!video) return;
            fs.renameSync(await video.path(), path.join(TAKES_DIR, `${takeName}.webm`));
            console.log(`  take saved: ${takeName}.webm`);
        },
    };
}

/** Runs one flow in its own recorded context; a failed flow leaves no take behind. */
async function flow(browser: Browser, takeName: string, state: string | null, body: (page: Page) => Promise<void>) {
    const take = await recorded(browser, takeName, state);
    let ok = false;
    try {
        await body(take.page);
        ok = true;
    } finally {
        const video = take.page.video();
        if (ok) await take.close();
        else {
            await take.page.context().close();
            if (video) fs.rmSync(await video.path(), { force: true });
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

async function bankSession(browser: Browser, cred: Cred, statePath: string) {
    const context = await browser.newContext({ baseURL: BASE_URL });
    const page = await context.newPage();
    await signIn(page, cred);
    await expect
        .poll(async () => (await context.cookies()).some(c => c.name.endsWith('next-auth.session-token')), { timeout: 20_000 })
        .toBe(true);
    fs.mkdirSync(RAW_DIR, { recursive: true });
    await context.storageState({ path: statePath });
    await context.close();
}

// ── reading the report grid off the screen ──────────────────────────────────

type GridRow = { band: string; cells: Record<string, string> };
type Grid = { headers: string[]; rows: GridRow[]; total: string[] };

/** The table in order: each data row with the party / building band it sits under, keyed by header. */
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
    const rows: GridRow[] = [];
    let band = '';
    let totalCells: string[] = [];
    for (const it of items) {
        if (it.kind.startsWith('grid-band')) band = it.cells[0] ?? '';
        else if (it.kind === 'grid-row') rows.push({ band, cells: Object.fromEntries(headers.map((h, i) => [h, it.cells[i] ?? ''])) });
        else if (it.kind === 'grid-total') totalCells = it.cells;
    }
    return { headers, rows, total: totalCells };
}

const rowWhere = (g: Grid, pred: (r: GridRow) => boolean, what: string) => {
    const found = g.rows.filter(pred);
    expect(found, `exactly one row for ${what}`).toHaveLength(1);
    return found[0].cells;
};

/** Clicks one Accounting menu item, opening its group first if it is folded. */
async function menuItem(page: Page, group: string, testId: string) {
    const toggle = page.getByTestId(`panel-group-toggle-${group}`);
    await expect(toggle).toBeVisible();
    if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
    await expect(toggle).toHaveAttribute('aria-expanded', 'true');
    const link = page.getByTestId(testId);
    await expect(link).toBeVisible();
    await hold(page, 600);
    await link.click();
}

/** Opens one report through the Accounting menu, as a user would; `empty` when it opens on nothing to show. */
async function openReport(page: Page, testId: string, title: string, opts: { empty?: boolean } = {}) {
    await page.goto('/en/dashboard/finance/journals');
    await menuItem(page, 'receivable', testId);
    await expect(page.getByRole('heading', { name: title })).toBeVisible();
    await expect(page.getByTestId(opts.empty ? 'report-empty' : 'grid-total')).toBeVisible({ timeout: 30_000 });
    await hold(page);
}

async function applyAsOf(page: Page, iso: string, opts: { empty?: boolean } = {}) {
    await page.locator('#sr-as-of').fill(iso);
    await hold(page, 500);
    await page.getByTestId('summary-apply').click();
    await expect(page).toHaveURL(new RegExp(`asOf=${iso}`));
    await expect(page.getByText(`As of ${screenDate(iso)}`).first()).toBeVisible();
    await expect(page.getByTestId(opts.empty ? 'report-empty' : 'grid-total')).toBeVisible({ timeout: 30_000 });
    await hold(page);
}

async function pickProperty(page: Page, propertyId: string) {
    await page.locator('#sr-property').selectOption(propertyId);
    await hold(page, 500);
    await page.getByTestId('summary-apply').click();
    await expect(page).toHaveURL(new RegExp(`propertyId=${propertyId}`));
    await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
    await hold(page);
}

// ── 00 ──────────────────────────────────────────────────────────────────────

test.describe.configure({ mode: 'serial' });

test('00 provision a tenant, three roles, two buildings, three contracts and a supplier advance', async ({ browser }) => {
    expect(SUPERADMIN_PASSWORD, 'WT_SUPERADMIN_PASSWORD must be set').not.toBe('');
    const su = await api<{ id: string; role: string }>(null, 'POST', '/api/auth/login', {
        email: SUPERADMIN_EMAIL,
        password: SUPERADMIN_PASSWORD,
    });
    const superAdmin: Actor = { id: su.id, role: su.role, tenantId: null };
    const tenant = await api<{ id: string }>(superAdmin, 'POST', '/api/admin/tenants', { name: `WALKTHROUGH-PR508 ${TODAY} ${SUFFIX}` });
    const scoped: Actor = { ...superAdmin, tenantId: tenant.id };
    const password = `Walk!${SUFFIX}${Math.random().toString(36).slice(2, 8)}9`;
    const make = async (role: string, slug: string, name: string): Promise<Cred> => {
        const email = `wt508-${slug}-${SUFFIX}@example.invalid`;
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
    const chequesOf = (leaseId: string) =>
        adminApi<Cheque[]>('GET', `/api/v1/leases/${leaseId}/cheques`).then(cs => [...cs].sort((a, b) => a.seqNo - b.seqNo));

    let chq = CHQ_BASE;
    /** A posted contract of 12,000 in four rows; `shape` edits the generated grid before it posts. */
    const contract = async (propertyId: string, unitNumber: string, name: string, slug: string,
        shape: (rows: Cheque[]) => Partial<Cheque>[]) => {
        const unit = await adminApi<{ id: string }>('POST', '/api/v1/units', {
            property: { id: propertyId }, unitNumber, type: 'BHK1', sizeSqft: 900, expectedRent: 12_000,
        });
        const renter = await adminApi<{ id: string }>('POST', '/api/v1/renters', {
            nameEn: name, nameAr: name, email: `wt508-${slug}-${SUFFIX}@example.invalid`,
            phone: `+97150${String(1_000_000 + Math.floor(Math.random() * 8_999_999))}`,
            primaryLanguage: 'EN', createPortalAccount: false,
        });
        const draft = await adminApi<{ id: string }>('POST', '/api/v1/leases', {
            unitId: unit.id, renterId: renter.id, startDate: START, endDate: END, contractDate: CONTRACT, firstDueDate: START,
            paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE', gracePeriodDays: 0,
            lines: [{ chargeTypeCode: 'RENT', grossAmount: 12_000 }],
        });
        await adminApi('POST', `/api/v1/leases/${draft.id}/cheques/generate`, { installments: 4, firstDueDate: START, payeeBank: 'Sample Bank' });
        const generated = await chequesOf(draft.id);
        expect(generated.map(c => c.amount)).toEqual([3000, 3000, 3000, 3000]);
        const edits = shape(generated);
        await adminApi('PUT', `/api/v1/leases/${draft.id}/cheques`, generated.map((c, i) => {
            const e = edits[i] ?? {};
            const mode = e.mode ?? 'PDC';
            return {
                id: c.id, seqNo: c.seqNo, postingDate: c.postingDate, amount: c.amount, narration: c.narration,
                debitAccountId: c.debitAccountId, payerName: c.payerName, rowKind: c.rowKind, vatAmount: c.vatAmount,
                mode, chequeNumber: mode === 'PDC' ? String(chq++) : null, chequeDate: e.chequeDate ?? c.chequeDate,
                payeeBank: mode === 'PDC' ? 'Sample Bank' : null,
                ...(mode === 'PDC' ? { routingNumber: '302620122', draweeAccountNo: '1012345678901' } : {}), // MICR line, required to post
            };
        }));
        // Accounts approval (client answer #2): submit, then the post is the approval.
        await adminApi('POST', `/api/v1/leases/${draft.id}/accounts/submit`, {});
        const posted = await adminApi<{ lease: { status: string } }>('POST', `/api/v1/leases/${draft.id}/post`);
        expect(posted.lease.status).toBe('ACTIVE');
        return { leaseId: draft.id, renterId: renter.id, unitId: unit.id, rows: await chequesOf(draft.id) };
    };
    const clear = async (id: string, on: string) => {
        await adminApi('POST', '/api/v1/cheques/deposit-batch', { chequeIds: [id], date: on });
        await adminApi('PUT', `/api/v1/cheques/${id}/clear`, { date: on });
    };
    const bounce = async (id: string) => {
        await adminApi('POST', '/api/v1/cheques/deposit-batch', { chequeIds: [id], date: START });
        await adminApi('PUT', `/api/v1/cheques/${id}/bounce`, { date: BOUNCED_ON, failureReason: 'BOUNCE', notes: 'TEST insufficient funds' });
    };
    const quarterly = [{ chequeDate: START }, { chequeDate: Q2 }, { chequeDate: Q3 }, { chequeDate: Q4 }];

    // TEST-Amal: an unpaid cash instalment ten days ago and a past-dated PDC never deposited.
    const amal = await contract(p1, U_AMAL, AMAL, 'amal', () =>
        [{ chequeDate: START }, { chequeDate: Q2 }, { chequeDate: CASH_DUE, mode: 'CASH' }, { chequeDate: Q4 }]);
    await clear(amal.rows[0].id, START);

    // TEST-Badr: a bounce, unpaid; and a charge posted and reversed either side of the past report day.
    const badr = await contract(p1, U_BADR, BADR, 'badr', () => quarterly);
    await bounce(badr.rows[0].id);
    await clear(badr.rows[1].id, Q2);
    const accounts = await adminApi<Account[]>('GET', '/api/v1/finance/accounts');
    const receivable = accounts.find(a => !a.group && a.accountSubType === 'RECEIVABLE' && a.propertyId === p1);
    expect(receivable, 'Harbour View has its own rent receivable').toBeTruthy();
    const incomes = accounts.filter(a => !a.group && a.active && a.accountType === 'INCOME' && (a.propertyId === null || a.propertyId === p1));
    const income = incomes.find(a => /other|misc/i.test(a.name)) ?? incomes[0];
    expect(income, 'an income account to credit').toBeTruthy();
    const jv = await adminApi<{ id: string }>('POST', '/api/v1/finance/journals', {
        entryDate: JV_ON, narration: `TEST key replacement ${SUFFIX}`, propertyId: p1,
        lines: [
            { accountId: receivable!.id, debit: 500, credit: null, narration: 'Key replacement', unitId: badr.unitId, leaseId: badr.leaseId, renterId: badr.renterId },
            { accountId: income!.id, debit: null, credit: 500, narration: 'Key replacement', unitId: badr.unitId, leaseId: null, renterId: null },
        ],
    });
    await adminApi('POST', `/api/v1/finance/journals/${jv.id}/reverse`, { date: JV_REVERSED_ON, reason: 'TEST charged in error' });

    // TEST-Chen: a bounce, unpaid, then the contract terminated and the later cheques handed back.
    const chen = await contract(p2, U_CHEN, CHEN, 'chen', () => quarterly);
    await bounce(chen.rows[0].id);
    await clear(chen.rows[1].id, Q2);
    await adminApi('POST', `/api/v1/leases/${chen.leaseId}/terminate`, {
        terminationDate: TERMINATED_ON, returnChequeIds: null, keepChequeIds: null, notes: 'TEST relocating',
    });
    const chenRows = await chequesOf(chen.leaseId);
    expect(chenRows.map(c => c.status)).toEqual(['BOUNCED', 'CLEARED', 'RETURNED', 'RETURNED']);

    // A supplier paid 2,000 ahead of any invoice.
    const vendor = await adminApi<{ id: string; payableAccount?: { id: string }; payableAccountId?: string }>('POST', '/api/v1/vendors', {
        nameEn: VENDOR, paymentTermsDays: 30,
    });
    const payable = vendor.payableAccountId ?? vendor.payableAccount?.id;
    expect(payable, 'the supplier has a payable account').toBeTruthy();
    const bank = accounts.find(a => !a.group && a.active && a.accountSubType === 'BANK');
    expect(bank, 'a bank account to pay from').toBeTruthy();
    const bpv = await adminApi<{ id: string }>('POST', '/api/v1/finance/vouchers', {
        docType: 'BPV', docDate: addDays(TODAY, -20), vendorId: vendor.id, narration: `TEST advance ${SUFFIX}`,
        paymentAccountId: bank!.id, lines: [{ accountId: payable, description: 'Advance', amount: 2000 }],
        paymentMethod: 'TRANSFER', paymentReference: `TRF-${SUFFIX}`,
    });
    await adminApi('POST', `/api/v1/finance/vouchers/${bpv.id}/post`, { allocations: [] });

    fx = { admin, accountant, manager, p1, p2, leaseAmal: amal.leaseId, incomeAccount: income! };
    await bankSession(browser, admin, STATE_ADMIN);
    await bankSession(browser, accountant, STATE_ACCOUNTANT);
    await bankSession(browser, manager, STATE_MANAGER);
});

// ── 01 the menu ─────────────────────────────────────────────────────────────

test('01 the Accounting menu in the accountant’s order, each group walked', async ({ browser }) => {
    await flow(browser, '01-accounting-menu', null, async page => {
        await signIn(page, fx.admin);
        await hold(page);
        const rail = page.getByRole('navigation').first();
        await rail.getByRole('link', { name: 'Accounting' }).click();
        await expect(page).toHaveURL(/\/dashboard\/finance\//);
        const panel = page.getByTestId('nav-panel');
        await expect(panel).toBeVisible();
        const order = ['receivable', 'payable', 'masters', 'generalLedger', 'reports', 'yearEnd', 'setup'];
        const titles = ['Accounts Receivable', 'Accounts Payable', 'Masters', 'General Ledger', 'Reports', 'Year End Closing', 'One-time setup'];
        const toggles = panel.locator('[data-testid^="panel-group-toggle-"]');
        expect(await toggles.evaluateAll(els => els.map(e => e.getAttribute('data-testid')!.replace('panel-group-toggle-', ''))))
            .toEqual(order);
        expect((await toggles.allTextContents()).map(s => s.trim())).toEqual(titles);

        const expected: Record<string, string[]> = {
            receivable: ['Cash receipt', 'PDC receipts (cheque register)', 'Debit note', 'Penalties', 'Tenant Outstanding',
                'Ageing Report - AR', 'Unit-wise Receivables', 'Cheque Bounce Report', 'Upcoming PDCs'],
            payable: ['Invoice booking', 'Bank / cash payment voucher', 'Supplier credit note', 'AP ageing (vendor outstanding)', 'Advance Paid Report'],
            masters: ['Supplier master', 'Customer (tenant) master'],
            generalLedger: ['Chart of Accounts', 'Journal Voucher'],
            reports: ['All reports'],
            yearEnd: ['Year End Closing'],
            setup: ['Cut-over reconciliation'],
        };
        for (const g of order) {
            const toggle = panel.getByTestId(`panel-group-toggle-${g}`);
            const items = panel.getByTestId(`panel-group-items-${g}`);
            if ((await toggle.getAttribute('aria-expanded')) !== 'true') await toggle.click();
            await expect(toggle).toHaveAttribute('aria-expanded', 'true');
            await expect(items).toBeVisible();
            await items.scrollIntoViewIfNeeded();
            const labels = (await items.locator('a').allTextContents()).map(s => s.trim());
            for (const want of expected[g]) expect(labels, `${g} lists "${want}"`).toContain(want);
            await hold(page, 1100);
        }
        // The AR group keeps the accountant's order: vouchers first, then the reports.
        const ar = (await panel.getByTestId('panel-group-items-receivable').locator('a').allTextContents()).map(s => s.trim());
        const at = (s: string) => ar.indexOf(s);
        expect(at('Cash receipt')).toBeLessThan(at('Debit note'));
        expect(at('Debit note')).toBeLessThan(at('Tenant Outstanding'));
        expect(at('Tenant Outstanding')).toBeLessThan(at('Ageing Report - AR'));
        expect(at('Ageing Report - AR')).toBeLessThan(at('Unit-wise Receivables'));
        expect(at('Unit-wise Receivables')).toBeLessThan(at('Cheque Bounce Report'));

        // A group folds away and opens again.
        const setup = panel.getByTestId('panel-group-toggle-setup');
        await setup.click();
        await expect(panel.getByTestId('panel-group-items-setup')).toBeHidden();
        await hold(page);
        await setup.click();
        await expect(panel.getByTestId('panel-group-items-setup')).toBeVisible();
        await hold(page);

        // Each new page opens from its item.
        for (const [testId, heading] of [
            ['sidebar-debit-note', 'Debit note'],
            ['sidebar-tenant-outstanding', 'Tenant Outstanding'],
            ['sidebar-ar-ageing', 'Ageing Report - AR'],
            ['sidebar-unit-receivables', 'Unit-wise Receivables'],
            ['sidebar-cheque-bounces', 'Cheque Bounce Report'],
            ['sidebar-advances-paid', 'Advance Paid Report'],
        ] as const) {
            const link = panel.getByTestId(testId);
            await link.scrollIntoViewIfNeeded();
            await link.click();
            await expect(page.getByRole('heading', { name: heading })).toBeVisible();
            await expect(link).toHaveAttribute('aria-current', 'page');
            await hold(page, 1100);
        }
    });
});

// ── 02 Tenant Outstanding ───────────────────────────────────────────────────

test('02 Tenant Outstanding: each tenant’s ledger, PDCs, net due, instalments past due and oldest overdue', async ({ browser }) => {
    await flow(browser, '02-tenant-outstanding', STATE_ACCOUNTANT, async page => {
        await openReport(page, 'sidebar-tenant-outstanding', 'Tenant Outstanding');
        await expect(page.getByText(`As of ${screenDate(TODAY)}`).first()).toBeVisible();
        const g = await readGrid(page);
        expect(g.headers).toEqual(['Tenant', 'Contracts', 'Units', 'Ledger balance', 'Uncleared PDCs', 'Net due',
            'Instalments past due (not received)', 'Overdue', 'Oldest overdue']);
        const amal = rowWhere(g, r => r.cells['Tenant'] === AMAL, AMAL);
        // Nothing is owed on the ledger yet (every row is still registered or cleared), but two instalments are past due.
        expect(amal['Ledger balance']).toBe(money(9000));
        expect(amal['Uncleared PDCs']).toBe(money(9000));
        expect(amt(amal['Net due'])).toBe(0);
        expect(amal['Instalments past due (not received)']).toBe(money(6000));
        expect(amal['Overdue']).toBe(money(6000));
        expect(amal['Oldest overdue']).toBe(screenDate(Q2));
        const badr = rowWhere(g, r => r.cells['Tenant'] === BADR, BADR);
        // The bounce is owed; the charge posted and reversed is gone.
        expect(badr['Ledger balance']).toBe(money(9000));
        expect(badr['Uncleared PDCs']).toBe(money(6000));
        expect(badr['Net due']).toBe(money(3000));
        expect(amt(badr['Instalments past due (not received)'])).toBe(0);
        expect(badr['Overdue']).toBe(money(3000));
        expect(badr['Oldest overdue']).toBe(screenDate(START));
        const chen = rowWhere(g, r => r.cells['Tenant'] === CHEN, CHEN);
        // Terminated: the rent earned to 15 Nov less the October cheque, all of it overdue since the July bounce.
        expect(chen['Net due']).toBe(money(CHEN_NET_DUE));
        expect(amt(chen['Uncleared PDCs'])).toBe(0);
        expect(chen['Overdue']).toBe(money(CHEN_NET_DUE));
        expect(chen['Oldest overdue']).toBe(screenDate(START));
        await hold(page, 1500);

        // One building: Garden Court alone.
        await pickProperty(page, fx.p2);
        const one = await readGrid(page);
        expect(one.rows.map(r => r.cells['Tenant'])).toEqual([CHEN]);
        await hold(page, 1500);
    });
});

// ── 03 AR Ageing ────────────────────────────────────────────────────────────

test('03 Ageing Report - AR: buckets by days late; the termination’s hand-backs open nothing', async ({ browser }) => {
    await flow(browser, '03-ar-ageing', STATE_ACCOUNTANT, async page => {
        await openReport(page, 'sidebar-ar-ageing', 'Ageing Report - AR');
        const g = await readGrid(page);
        expect(g.headers).toEqual(['Contract', 'Unit', ...BUCKETS, 'Net due', 'Instalments past due (not received)', 'Total']);
        const bands = [...new Set(g.rows.map(r => r.band))];
        expect(bands).toEqual(expect.arrayContaining([AMAL, BADR, CHEN].map(n => `Tenant Name : ${n}`)));

        const amal = rowWhere(g, r => r.cells['Unit'] === U_AMAL, U_AMAL);
        const q2 = bucket(daysBetween(Q2, TODAY));
        const cash = bucket(daysBetween(CASH_DUE, TODAY));
        expect(cash).toBe('1-30 days');
        for (const b of BUCKETS) {
            const want = (b === q2 ? 3000 : 0) + (b === cash ? 3000 : 0);
            expect(amt(amal[b]), `${AMAL} ${b}`).toBe(want);
        }
        expect(amal['Instalments past due (not received)']).toBe(money(6000));
        expect(amal['Total']).toBe(money(6000));

        const badr = rowWhere(g, r => r.cells['Unit'] === U_BADR, U_BADR);
        expect(badr['Over 90 days']).toBe(money(3000));
        for (const b of BUCKETS.slice(0, 4)) expect(amt(badr[b]), `${BADR} ${b}`).toBe(0);
        expect(badr['Total']).toBe(money(3000));

        // The termination: the bounce keeps its age, nothing reads Current.
        const chen = rowWhere(g, r => r.cells['Unit'] === U_CHEN, U_CHEN);
        expect(amt(chen['Current']), 'no phantom Current item from the handed-back cheques').toBe(0);
        expect(chen['Over 90 days']).toBe(money(CHEN_NET_DUE));
        expect(chen['Total']).toBe(money(CHEN_NET_DUE));
        await page.getByText(U_CHEN).first().scrollIntoViewIfNeeded();
        await hold(page, 2000);
    });
});

// ── 04 Unit-wise Receivables ────────────────────────────────────────────────

test('04 Unit-wise Receivables: a row per unit under its building', async ({ browser }) => {
    await flow(browser, '04-unit-receivables', STATE_ACCOUNTANT, async page => {
        await openReport(page, 'sidebar-unit-receivables', 'Unit-wise Receivables');
        const g = await readGrid(page);
        expect(g.headers).toEqual(['Unit', 'Tenant', 'Contract', 'Net due', 'Instalments past due (not received)', 'Overdue', 'Pending PDCs']);
        const amal = rowWhere(g, r => r.cells['Unit'] === U_AMAL, U_AMAL);
        expect(amal['Tenant']).toBe(AMAL);
        expect(amt(amal['Net due'])).toBe(0);
        expect(amal['Instalments past due (not received)']).toBe(money(6000));
        expect(amal['Overdue']).toBe(money(6000));
        expect(amal['Pending PDCs']).toBe(money(9000));
        const badr = rowWhere(g, r => r.cells['Unit'] === U_BADR, U_BADR);
        expect(badr['Net due']).toBe(money(3000));
        expect(badr['Pending PDCs']).toBe(money(6000));
        const chen = rowWhere(g, r => r.cells['Unit'] === U_CHEN, U_CHEN);
        expect(chen['Net due']).toBe(money(CHEN_NET_DUE));
        expect(amt(chen['Pending PDCs'])).toBe(0);
        // Each unit sits under its own building's band.
        expect(g.rows.find(r => r.cells['Unit'] === U_AMAL)!.band).toContain(P1);
        expect(g.rows.find(r => r.cells['Unit'] === U_CHEN)!.band).toContain(P2);
        await hold(page, 1500);
        await pickProperty(page, fx.p1);
        const one = await readGrid(page);
        expect(one.rows.map(r => r.cells['Unit']).sort()).toEqual([U_AMAL, U_BADR].sort());
        await hold(page, 1500);
    });
});

// ── 05 Cheque Bounce Report ─────────────────────────────────────────────────

test('05 Cheque Bounce Report: the cheques returned in a period', async ({ browser }) => {
    await flow(browser, '05-cheque-bounces', STATE_ACCOUNTANT, async page => {
        // The default period is this month: neither July bounce is in it, so it opens on nothing.
        await openReport(page, 'sidebar-cheque-bounces', 'Cheque Bounce Report', { empty: true });
        await expect(page.getByTestId('report-period')).toContainText(screenDate(`${TODAY.slice(0, 8)}01`));
        await page.locator('#sr-from').fill(START);
        await page.locator('#sr-to').fill(TODAY);
        await hold(page, 500);
        await page.getByTestId('summary-apply').click();
        await expect(page).toHaveURL(new RegExp(`from=${START}`));
        await expect(page.getByTestId('grid-total')).toBeVisible();
        await hold(page);
        const g = await readGrid(page);
        for (const [who, unit] of [[BADR, U_BADR], [CHEN, U_CHEN]]) {
            const r = rowWhere(g, x => x.cells['Tenant'] === who, who);
            expect(r['Unit']).toBe(unit);
            expect(r['Amount']).toBe(money(3000));
            expect(r['Cheque Date']).toBe(screenDate(START));
            expect(r['Returned on']).toBe(screenDate(BOUNCED_ON));
        }
        expect(g.rows.filter(r => r.cells['Tenant'] === AMAL)).toHaveLength(0);
        await hold(page, 2000);
    });
});

// ── 06 Advance Paid Report ──────────────────────────────────────────────────

test('06 Advance Paid Report: a supplier paid ahead of any invoice', async ({ browser }) => {
    await flow(browser, '06-advances-paid', STATE_ACCOUNTANT, async page => {
        await page.goto('/en/dashboard/finance/journals');
        await menuItem(page, 'payable', 'sidebar-advances-paid');
        await expect(page.getByRole('heading', { name: 'Advance Paid Report' })).toBeVisible();
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        await hold(page);
        const g = await readGrid(page);
        const r = rowWhere(g, x => x.band.includes(VENDOR), VENDOR);
        expect(r['Type']).toBe('Payment');
        expect(r['Method']).toMatch(/transfer/i);
        expect(r['Reference']).toBe(`TRF-${SUFFIX}`);
        expect(r['Paid']).toBe(money(2000));
        expect(r['Open advance']).toBe(money(2000));
        await hold(page, 1200);
        // Before the payment it was not an advance yet: the report has nothing to show.
        await applyAsOf(page, addDays(TODAY, -21), { empty: true });
        await expect(page.getByText(VENDOR)).toHaveCount(0);
        await hold(page, 1500);
    });
});

// ── 07 a day in the past ────────────────────────────────────────────────────

test('07 As of a past day: the reversed charge is open then, the cash instalment not yet due', async ({ browser }) => {
    await flow(browser, '07-as-of-past-day', STATE_ACCOUNTANT, async page => {
        await openReport(page, 'sidebar-ar-ageing', 'Ageing Report - AR');
        let g = await readGrid(page);
        expect(rowWhere(g, r => r.cells['Unit'] === U_BADR, U_BADR)['Total']).toBe(money(3000));
        await applyAsOf(page, PAST_AS_OF);
        g = await readGrid(page);
        // Posted on JV_ON, reversed on JV_REVERSED_ON: on PAST_AS_OF the 500 is owed and five days late.
        const badr = rowWhere(g, r => r.cells['Unit'] === U_BADR, U_BADR);
        expect(badr[bucket(daysBetween(JV_ON, PAST_AS_OF))]).toBe(money(500));
        expect(badr['Over 90 days']).toBe(money(3000));
        expect(badr['Net due']).toBe(money(3500));
        // TEST-Amal's cash instalment falls due after PAST_AS_OF: only the October cheque is past due then.
        const amal = rowWhere(g, r => r.cells['Unit'] === U_AMAL, U_AMAL);
        expect(amal['Instalments past due (not received)']).toBe(money(3000));
        expect(amal[bucket(daysBetween(Q2, PAST_AS_OF))]).toBe(money(3000));
        await hold(page, 2000);

        // Tenant Outstanding on the same day says the same.
        await page.goto(`/en/dashboard/finance/receivables/tenant-outstanding?asOf=${PAST_AS_OF}`);
        await expect(page.getByText(`As of ${screenDate(PAST_AS_OF)}`).first()).toBeVisible();
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        const to = await readGrid(page);
        expect(rowWhere(to, r => r.cells['Tenant'] === BADR, BADR)['Net due']).toBe(money(3500));
        expect(rowWhere(to, r => r.cells['Tenant'] === AMAL, AMAL)['Instalments past due (not received)']).toBe(money(3000));
        await hold(page, 2000);
    });
});

// ── 08 export ───────────────────────────────────────────────────────────────

test('08 Export: the ageing as CSV and Excel, the same figures as the screen', async ({ browser }) => {
    await flow(browser, '08-export', STATE_ACCOUNTANT, async page => {
        await openReport(page, 'sidebar-ar-ageing', 'Ageing Report - AR');
        const trigger = page.getByTestId('report-export');
        await expect(trigger).toBeEnabled();
        const save = async (item: RegExp) => {
            await trigger.click();
            await hold(page, 700);
            const [download] = await Promise.all([
                page.waitForEvent('download', { timeout: 90_000 }),
                page.getByRole('menuitem', { name: item }).click(),
            ]);
            expect(await download.failure()).toBeNull();
            fs.mkdirSync(RAW_DIR, { recursive: true });
            const target = path.join(RAW_DIR, download.suggestedFilename());
            await download.saveAs(target);
            await hold(page, 900);
            return { name: download.suggestedFilename(), bytes: fs.readFileSync(target) };
        };
        const csv = await save(/csv/i);
        expect(csv.name).toMatch(/\.csv$/);
        const text = csv.bytes.toString('utf8');
        const chenLine = text.split(/\r?\n/).find(l => l.includes(U_CHEN));
        expect(chenLine, 'the CSV has the terminated contract').toBeTruthy();
        expect(chenLine!).toContain(CHEN_NET_DUE.toFixed(2));
        const amalLine = text.split(/\r?\n/).find(l => l.includes(U_AMAL))!;
        expect(amalLine).toContain('6000.00');
        const xlsx = await save(/excel/i);
        expect(xlsx.name).toMatch(/\.xlsx$/);
        expect(xlsx.bytes.subarray(0, 2).toString('latin1'), 'an .xlsx is a ZIP').toBe('PK');
        const pdf = await save(/pdf.*english|english.*pdf|^pdf$/i);
        expect(pdf.bytes.subarray(0, 4).toString('latin1')).toBe('%PDF');
        await hold(page, 1200);
    });
});

// ── 09 Debit note ───────────────────────────────────────────────────────────

test('09 Debit note: find the contract, charge it, see it on the tenant’s outstanding', async ({ browser }) => {
    await flow(browser, '09-debit-note', STATE_ACCOUNTANT, async page => {
        await page.goto('/en/dashboard/finance/journals');
        await menuItem(page, 'receivable', 'sidebar-debit-note');
        await expect(page.getByRole('heading', { name: 'Debit note' })).toBeVisible();
        await expect(page.getByTestId('debit-note-hint')).toBeVisible();
        await hold(page);
        await page.getByTestId('debit-note-search').pressSequentially(AMAL, { delay: 40 });
        const results = page.getByTestId('debit-note-results');
        await expect(results).toBeVisible();
        await expect(results.getByText(AMAL)).toBeVisible();
        // The terminated contract does not take charges: it is not offered.
        await hold(page);
        await page.getByTestId(`debit-note-pick-${fx.leaseAmal}`).click();
        const confirm = page.getByTestId('journal-voucher-confirm');
        await expect(confirm).toBeVisible();
        // Refused until it says what it is for and how much.
        await expect(confirm).toBeDisabled();
        await hold(page);
        const picker = page.getByTestId('journal-voucher-account').locator('input');
        await picker.click();
        await picker.pressSequentially(fx.incomeAccount.name.slice(0, 8), { delay: 40 });
        await page.getByTestId('journal-voucher-account').getByRole('button', { name: new RegExp(fx.incomeAccount.name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')) }).first().click();
        await page.locator('#journal-voucher-amount').fill('250');
        await hold(page, 500);
        await expect(confirm, 'still refused without a narration').toBeDisabled();
        await page.locator('#journal-voucher-narration').pressSequentially('Replacement access card', { delay: 30 });
        await expect(confirm).toBeEnabled();
        await hold(page);
        await confirm.click();
        await expect(page.getByTestId('debit-note-posted')).toContainText('Debit note posted on');
        await hold(page, 1500);

        // The charge is on the ledger: 250 more, waiting as a cash instalment due today (not yet overdue).
        await menuItem(page, 'receivable', 'sidebar-tenant-outstanding');
        await expect(page.getByTestId('grid-total')).toBeVisible({ timeout: 30_000 });
        const g = await readGrid(page);
        const amal = rowWhere(g, r => r.cells['Tenant'] === AMAL, AMAL);
        expect(amal['Ledger balance']).toBe(money(9250));
        expect(amal['Uncleared PDCs']).toBe(money(9250));
        expect(amal['Overdue']).toBe(money(6000));
        await hold(page, 2000);
    });
});

// ── 10 property manager ─────────────────────────────────────────────────────

test('10 A property manager: no AR reports or debit note, refused by URL and by the server, only their building', async ({ browser }) => {
    await flow(browser, '10-property-manager', null, async page => {
        await signIn(page, fx.manager);
        await hold(page);
        // The Accounting menu holds what the role may open; none of this PR's AR reports or the debit note.
        await page.getByRole('navigation').first().getByRole('link', { name: 'Accounting' }).click();
        const panel = page.getByTestId('nav-panel');
        await expect(panel).toBeVisible();
        for (const g of await panel.locator('[data-testid^="panel-group-toggle-"]').all()) {
            if ((await g.getAttribute('aria-expanded')) !== 'true') await g.click();
        }
        await hold(page, 1200);
        for (const id of ['sidebar-debit-note', 'sidebar-tenant-outstanding', 'sidebar-ar-ageing', 'sidebar-unit-receivables',
            'sidebar-cheque-bounces', 'sidebar-advances-paid']) {
            await expect(panel.getByTestId(id), `${id} is not offered to a property manager`).toHaveCount(0);
        }
        await expect(panel.getByTestId('sidebar-property-pl')).toBeVisible();

        // Typed into the address bar, the pages refuse.
        // (the dashboard's route guard answers before the page itself: its access-denied card).
        for (const url of ['/en/dashboard/finance/receivables/ageing', '/en/dashboard/finance/receivables/tenant-outstanding',
            '/en/dashboard/finance/vouchers/debit-note']) {
            await page.goto(url);
            await expect(page.getByTestId('page-access-denied')).toBeVisible();
            await expect(page.getByTestId('grid-total')).toHaveCount(0);
            await expect(page.getByTestId('debit-note-search')).toHaveCount(0);
            await hold(page, 1300);
        }
        // And the server refuses the report to the role.
        const res = await page.request.get('/api/proxy/v1/finance/reports/ar-ageing');
        expect(res.status()).toBe(403);

        // What the manager does see is their own building only.
        await page.goto('/en/dashboard/finance/reports/property-pl');
        const single = page.locator('#pnl-property');
        await expect(single.or(page.getByTestId('property-multiselect'))).toBeVisible({ timeout: 30_000 });
        let offered: string[];
        if (await single.count()) {
            offered = (await single.locator('option').allTextContents()).map(x => x.trim()).filter(x => x.startsWith('TEST-'));
        } else {
            await page.getByTestId('property-multiselect').locator('summary').click();
            offered = (await page.getByTestId('property-multiselect').locator('label').allTextContents()).map(x => x.trim());
        }
        expect(offered, 'only the manager\'s building is offered').toEqual([P1]);
        await hold(page, 1500);
        // The returned cheques of the manager's building: Harbour View's bounce, not Garden Court's.
        await page.goto('/en/dashboard/collections?tab=returned');
        await expect(page.getByText(BADR).first()).toBeVisible({ timeout: 30_000 });
        await expect(page.getByText(CHEN)).toHaveCount(0);
        await hold(page, 2000);
    });
});
