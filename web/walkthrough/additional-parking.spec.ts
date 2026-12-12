import { test, expect, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

/**
 * Additional parking on a contract (client answers #4, #6, #8 of 11 Dec 2026).
 *
 *   01 A Company Admin opens a draft contract on A-202 — whose bay F-01 is attached to
 *      the unit (free) — ticks "Additional parking", picks bay B-07 (F-01 is not
 *      offered), keeps the contract's dates, enters the fee and saves.
 *   02 The contract is generated: the documents list the DLD contract and the parking
 *      contract <no>-P1 · B-07. The DLD contract prints the free bay F-01 only; the
 *      parking contract prints B-07, its dates, the fee and the VAT.
 *   03 The contract is posted and November's recognition is run: the General Ledger of
 *      "Additional Parking Fee - <building>" shows the bay's November income.
 *   04 PR #533 review I1: the tenant moves to A-201 (Transfer, no lines sent). The new
 *      draft contract carries the rent but not the bay or its fee: the move ends the
 *      old contract's reservation, so nothing is billed for a freed bay.
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh
 * (WT_SEED_MANIFEST). Logins come from that gitignored manifest; all data is invented.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8087';
const MANIFEST = process.env.WT_SEED_MANIFEST || '';
const TAKES = path.join(__dirname, 'takes', 'additional-parking');
const SUFFIX = Date.now().toString(36);
const START = '2026-11-01';
const END = '2027-10-31';
const FEE = 3650; // 365 days: 10.00 a day, 300.00 for November

type Session = { token: string; tenantId: string | null };
type LeaseLine = { chargeTypeCode: string; creditAccountId: string | null; creditAccountName: string | null; parkingSpotNumber?: string | null; grossAmount: number };
type Lease = { id: string; status: string; contractNumber: number | null; lines: LeaseLine[] };

async function login(email: string, password: string): Promise<Session> {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ email, password }),
    });
    if (!res.ok) throw new Error(`login → ${res.status}`);
    const body = await res.json();
    return { token: body.token, tenantId: body.tenantId };
}

async function api<T>(s: Session, method: string, p: string, body?: unknown): Promise<T> {
    const headers: Record<string, string> = { Authorization: `Bearer ${s.token}` };
    if (s.tenantId) headers['X-Tenant-Id'] = s.tenantId;
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const res = await fetch(`${BACKEND}${p}`, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    const text = await res.text();
    if (res.status >= 400) throw new Error(`${method} ${p} → ${res.status}: ${text.slice(0, 400)}`);
    return (text ? JSON.parse(text) : {}) as T;
}

const line = (chargeTypeCode: string, grossAmount: number, narration = '') =>
    ({ chargeTypeCode, grossAmount, discountAmount: 0, narration, vatApplicable: false });

type Fx = { admin: { email: string; password: string }; s: Session; leaseId: string; renterName: string };
let fx: Fx;

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    expect(MANIFEST, 'WT_SEED_MANIFEST must point at the seed manifest').not.toBe('');
    const m = JSON.parse(fs.readFileSync(MANIFEST, 'utf8'));
    const admin = m.adminLogin as { email: string; password: string };
    const s = await login(admin.email, admin.password);
    const tower = m.properties.tower as string;
    const a202 = m.units.a202 as string;

    // The bays: F-01 attached to A-202 (free with the flat), B-07 rentable.
    const spots = await api<{ content: { id: string; spotNumber: string }[] }>(s, 'GET',
        `/api/v1/parking-spots?propertyId=${tower}&size=200`);
    if (!spots.content.some(x => x.spotNumber === 'F-01')) {
        const f = await api<{ id: string }>(s, 'POST', '/api/v1/parking-spots',
            { propertyId: tower, spotNumber: 'F-01', level: 'P1', attachedUnitId: a202 });
        await api(s, 'PUT', `/api/v1/parking-spots/${f.id}`, { vehiclePlate: 'Dubai A 12345' });
    }
    if (!spots.content.some(x => x.spotNumber === 'B-07')) {
        await api(s, 'POST', '/api/v1/parking-spots', { propertyId: tower, spotNumber: 'B-07', level: 'P2' });
    }

    // A rerun starts clean: an earlier take's draft on A-202 is deleted, freeing its bay.
    const earlier = await api<{ id: string; unitId: string; status: string }[]>(s, 'GET', '/api/v1/leases');
    for (const l of earlier.filter(x => x.unitId === a202 && x.status === 'DRAFT')) {
        await api(s, 'DELETE', `/api/v1/leases/${l.id}`);
    }

    // A draft contract on A-202 for an invented tenant.
    const renterName = `TEST-Omar Khalil ${SUFFIX}`;
    const r = await api<{ id: string }>(s, 'POST', '/api/v1/renters', {
        nameEn: renterName, nameAr: renterName, email: `test-omar-${SUFFIX}@example.invalid`,
        phone: `+97155${String(Math.floor(Math.random() * 1e7)).padStart(7, '0')}`, primaryLanguage: 'EN',
        createPortalAccount: false,
    });
    const lease = await api<Lease>(s, 'POST', '/api/v1/leases', {
        unitId: a202, renterId: r.id, startDate: START, endDate: END, agreementDate: START, contractDate: START,
        gracePeriodDays: 0, paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE',
        rentVatApplicable: false, lines: [line('RENT', 60000), line('SECURITY_DEPOSIT', 6000)],
    });
    fs.mkdirSync(TAKES, { recursive: true });
    fx = { admin, s, leaseId: lease.id, renterName };
});

const pause = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function uiLogin(page: Page) {
    await page.goto('/en/auth/login');
    await page.locator('input[type="email"]').pressSequentially(fx.admin.email, { delay: 25 });
    await page.locator('input[type="password"]').fill(fx.admin.password);
    await pause(page, 500);
    await page.locator('input[type="password"]').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await pause(page);
}

const collapse = (s: string) => s.replace(/ /g, ' ').replace(/[ \t]+/g, ' ');

function pdfText(file: string): string {
    return collapse(execFileSync('pdftotext', ['-layout', file, '-'], { encoding: 'utf8' }));
}

/** Show a PDF's pages in the browser so the take records them, large enough to read. */
async function showPdf(page: Page, file: string, title: string) {
    const dir = fs.mkdtempSync(path.join(TAKES, 'render-'));
    execFileSync('pdftoppm', ['-r', '100', '-png', file, path.join(dir, 'p')]);
    const pages = fs.readdirSync(dir).filter(f => f.startsWith('p')).sort();
    const img = (f: string) => `data:image/png;base64,${fs.readFileSync(path.join(dir, f)).toString('base64')}`;
    await page.setContent(`<!doctype html><html><body style="margin:0;background:#2b2b2b;font-family:sans-serif;color:#fff">
        <div style="padding:16px 24px;font-size:20px"><b>${path.basename(file)}</b> &middot; ${title} &middot; ${pages.length} page(s)</div>
        ${pages.map((p, i) => `<div id="pg${i + 1}" style="padding:12px 24px;text-align:center"><div style="margin-bottom:6px">page ${i + 1}</div>
            <img src="${img(p)}" style="width:1000px;background:#fff"/></div>`).join('')}
        </body></html>`);
    await expect(page.locator('img')).toHaveCount(pages.length);
    await pause(page, 2000);
    for (let i = 0; i < pages.length * 4; i++) { await page.mouse.wheel(0, 420); await pause(page, 1100); }
}

async function openDraft(page: Page) {
    await page.goto(`/en/dashboard/leases/${fx.leaseId}`);
    await expect(page.getByTestId('lease-tab-documents')).toBeVisible({ timeout: 60_000 });
    await pause(page);
}

test('01 a contract with a free bay and an additional bay', async ({ page }) => {
    await uiLogin(page);
    await openDraft(page);

    // The draft editor opens collapsed.
    await page.getByTestId('lease-draft-editor').getByRole('button', { name: 'Edit draft' }).click();
    const section = page.getByTestId('additional-parking');
    await section.scrollIntoViewIfNeeded();
    await pause(page);
    await page.getByTestId('additional-parking-toggle').check();
    const bay = page.getByTestId('additional-parking-bay-0');
    await expect(bay.locator('option', { hasText: 'B-07' })).toHaveCount(1);
    // The bay attached to A-202 is free with the flat: it is not offered for rent.
    await expect(bay.locator('option', { hasText: 'F-01' })).toHaveCount(0);
    await bay.selectOption({ label: 'B-07 · P2' });
    await expect(page.getByTestId('additional-parking-from-0')).toHaveValue(START);
    await expect(page.getByTestId('additional-parking-to-0')).toHaveValue(END);
    const fee = page.getByTestId('additional-parking-fee-0');
    await fee.fill('');
    await fee.pressSequentially(String(FEE), { delay: 60 });
    await fee.press('Tab');
    await pause(page);
    await page.getByTestId('lease-draft-save').click();
    await expect(page.getByText(/saved/i).first()).toBeVisible({ timeout: 30_000 });
    await pause(page, 1500);

    // The saved contract carries the additional parking line on bay B-07 and its own account.
    const lease = await api<Lease>(fx.s, 'GET', `/api/v1/leases/${fx.leaseId}`);
    const bayLine = lease.lines.find(l => l.chargeTypeCode === 'ADDITIONAL_PARKING_FEE')!;
    expect(bayLine.parkingSpotNumber).toBe('B-07');
    expect(bayLine.grossAmount).toBe(FEE);
    await openDraft(page);
    const row = page.locator('[data-testid^="lease-line-bay-"]').first();
    await row.scrollIntoViewIfNeeded();
    await expect(row).toContainText('Bay B-07');
    await pause(page, 2500);
});

test('02 the DLD contract prints the free bay; the parking contract prints the additional bay', async ({ page }) => {
    await api(fx.s, 'POST', `/api/v1/leases/${fx.leaseId}/generate-contract`);
    const lease = await api<Lease>(fx.s, 'GET', `/api/v1/leases/${fx.leaseId}`);
    const number = String(lease.contractNumber ?? '');

    await uiLogin(page);
    await openDraft(page);
    await page.getByTestId('lease-tab-documents').click();
    const docs = page.getByTestId('contract-documents');
    await expect(docs).toBeVisible();
    const parkingRow = page.getByTestId('contract-doc-PARKING_CONTRACT');
    await expect(parkingRow).toContainText(/Parking contract .*-P1 · B-07/);
    await parkingRow.scrollIntoViewIfNeeded();
    await pause(page, 1500);

    const save = async (testId: string, name: string) => {
        const [download] = await Promise.all([
            page.waitForEvent('download'),
            page.getByTestId(testId).getByRole('button').click(),
        ]);
        const file = path.join(TAKES, name);
        await download.saveAs(file);
        return file;
    };
    const dld = await save('contract-doc-CONTRACT', 'dld-contract.pdf');
    const parking = await save('contract-doc-PARKING_CONTRACT', 'parking-contract.pdf');

    const d = pdfText(dld);
    expect(d).toContain('F-01');
    expect(d).not.toContain('B-07');
    const p = pdfText(parking);
    expect(p).toMatch(/Parking Contract No\. : \S*-P1/);
    if (number) expect(p).toContain(`${number}-P1`);
    expect(p).toContain('B-07');
    expect(p).toContain('01 Nov 2026');
    expect(p).toContain('31 Oct 2027');
    expect(p).toContain('3,650.00');
    expect(p).toContain('182.50');
    expect(p).toContain('3,832.50');
    expect(p).toContain(fx.renterName);

    await showPdf(page, dld, 'DLD contract: the free bay F-01 only');
    await showPdf(page, parking, 'Parking contract: bay B-07');
});

test('03 the fee lands on the Additional Parking Fee ledger', async ({ page }) => {
    const id = fx.leaseId;
    await api(fx.s, 'POST', `/api/v1/leases/${id}/cheques/generate`,
        { installments: 4, firstDueDate: START, payeeBank: 'Emirates NBD', foldDepositsAndFeesIntoFirst: true });
    // Cheque numbers with the cheque book's MICR pair (routing and account numbers), as posting requires.
    await api(fx.s, 'POST', `/api/v1/leases/${id}/cheques/numbers`,
        { startingNumber: '730001', routingNumber: '033020515', accountNo: '0011223344556' });
    await api(fx.s, 'POST', `/api/v1/leases/${id}/post`);
    await api(fx.s, 'POST', `/api/v1/finance/recognition/run?to=2026-11-30`);

    await uiLogin(page);
    await openDraft(page);
    const link = page.locator('[data-testid^="lease-line-ledger-"]', { hasText: 'Additional Parking Fee' }).first();
    await link.scrollIntoViewIfNeeded();
    await expect(link).toBeVisible();
    await link.hover();
    await pause(page, 1500);
    await link.click();
    await page.waitForURL(/general-ledger/, { timeout: 60_000 });
    await expect(page.getByText(/Additional Parking Fee/).first()).toBeVisible({ timeout: 60_000 });
    await expect(page.getByText('300.00').first()).toBeVisible({ timeout: 60_000 });
    await pause(page, 3500);
});

/** Pick in an AsyncSearchSelect (UnitPicker): trigger, type, option. */
async function pickAsync(page: Page, testId: string, query: string) {
    await page.getByTestId(testId).click();
    const search = page.locator('input[role="combobox"]').last();
    await search.fill(query);
    await page.getByRole('option').filter({ hasText: query }).first().click();
    await pause(page, 600);
}

test('04 a transfer carries the rent but not the additional bay or its fee', async ({ page }) => {
    await uiLogin(page);
    await openDraft(page);
    await page.getByTestId('lease-more-actions').click();
    await pause(page, 600);
    await page.getByTestId('lease-transfer').click();
    await expect(page.getByTestId('transfer-dialog')).toBeVisible();
    await page.getByTestId('transfer-move-date').fill('2027-01-31');
    await pickAsync(page, 'transfer-unit', 'A-201');
    await expect(page.getByTestId('transfer-summary')).toBeVisible({ timeout: 60_000 });
    await pause(page, 2500);
    await page.getByTestId('transfer-confirm').click();
    await page.waitForURL(url => /\/dashboard\/leases\/[0-9a-f-]{36}$/.test(url.pathname)
        && !url.pathname.endsWith(fx.leaseId), { timeout: 60_000 });
    const newId = page.url().split('/').pop()!;

    const b = await api<Lease>(fx.s, 'GET', `/api/v1/leases/${newId}`);
    const codes = b.lines.map(l => l.chargeTypeCode);
    expect(codes).toContain('RENT');
    expect(codes).not.toContain('ADDITIONAL_PARKING_FEE');
    expect(b.lines.every(l => !l.parkingSpotNumber)).toBe(true);

    await expect(page.getByTestId('lease-tab-documents')).toBeVisible({ timeout: 60_000 });
    const rent = page.getByText(/^Rent$/).first();
    await rent.scrollIntoViewIfNeeded();
    await expect(rent).toBeVisible();
    await expect(page.getByText('Additional Parking Fee')).toHaveCount(0);
    await pause(page, 3500);
});
