import { test, expect, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { buildXlsx, type XlsxSheet } from './minimal-xlsx';

/**
 * The two import fixes, each exercised through the UI and recorded. The recording
 * and the proof are the same run: every step asserts what is on screen.
 *
 *   01 B2  ACCOUNTANT: Import batches → download the cut-over template → upload it
 *          unchanged → success with warnings, 2 contracts, "Parking bays: 2 created"
 *          → discard the draft batch.
 *   02 B3  TENANT_ADMIN: the Units tab's CSV upload refuses an .xlsx by name (web),
 *          and the server refuses a workbook sent under a .csv name (400, code
 *          import.notCsv) — through the screen and straight at the proxy; then the
 *          sample CSV imports.
 *
 * Credentials: the seed manifest (WT_SEED_MANIFEST, gitignored) for the tenant
 * admin. The accountant is created by that admin with a random password held in
 * memory for this run only; nothing is written to disk or printed. SUPER_ADMIN is
 * never used.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8091';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const TAKES = path.join(__dirname, 'takes', 'import-fixes');
const FILES = path.join(TAKES, 'files');
const SUFFIX = Math.random().toString(36).slice(2, 7);
const RUN_PASSWORD = `${randomBytes(12).toString('base64url')}Aa9!`;

const NOT_CSV = 'This file is not a CSV. Save the sheet as CSV (comma-separated), or use Properties → More → Import Portfolio for an Excel workbook.';
const ACCOUNT_COLUMNS = ['RentalIncomeAccount', 'RentalReceivableAccount', 'AdvanceRentAccount',
    'BankAccount', 'PdcReceivableAccount', 'SecurityDepositAccount'];

type Login = { email: string; password: string };
type Manifest = { tenant: { id: string; name: string }; adminLogin: Login };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

// ── API (setup only) ────────────────────────────────────────────────────────

type Session = { headers: Record<string, string> };

async function login(cred: Login): Promise<Session> {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(cred),
    });
    if (!res.ok) throw new Error(`login → ${res.status}`);
    const u = await res.json();
    const headers: Record<string, string> = u.token
        ? { Authorization: `Bearer ${u.token}` }
        : { 'X-User-Id': String(u.id), 'X-User-Role': u.role };
    if (u.tenantId) {
        headers['X-Tenant-Id'] = String(u.tenantId);
        if (!u.token) headers['X-User-Tenant-Id'] = String(u.tenantId);
    }
    return { headers };
}

async function api<T = any>(s: Session, method: string, p: string, body?: unknown): Promise<T> {
    const res = await fetch(`${BACKEND}${p}`, {
        method,
        headers: { ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), ...s.headers },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await res.text();
    if (res.status >= 400) throw new Error(`${method} ${p} → ${res.status}: ${text.slice(0, 300)}`);
    return (text ? JSON.parse(text) : {}) as T;
}

// ── workbook reader (python, stdlib only) ───────────────────────────────────

const XLSX_READER = `
import sys, zipfile, json, re, xml.etree.ElementTree as ET
M='{http://schemas.openxmlformats.org/spreadsheetml/2006/main}'
R='{http://schemas.openxmlformats.org/officeDocument/2006/relationships}'
z=zipfile.ZipFile(sys.argv[1])
wb=ET.fromstring(z.read('xl/workbook.xml'))
rels={r.get('Id'):r.get('Target') for r in ET.fromstring(z.read('xl/_rels/workbook.xml.rels'))}
ss=[]
if 'xl/sharedStrings.xml' in z.namelist():
    for si in ET.fromstring(z.read('xl/sharedStrings.xml')).findall(M+'si'):
        ss.append(''.join(t.text or '' for t in si.iter(M+'t')))
out=[]
for s in wb.find(M+'sheets'):
    t=rels[s.get(R+'id')].lstrip('/')
    p=t if t.startswith('xl/') else 'xl/'+t
    rows=[]
    for row in ET.fromstring(z.read(p)).iter(M+'row'):
        cells={}
        for c in row.findall(M+'c'):
            col=re.match('[A-Z]+',c.get('r')).group(0); i=0
            for ch in col: i=i*26+ord(ch)-64
            ty=c.get('t'); v=c.find(M+'v')
            if ty=='s': val=ss[int(v.text)]
            elif ty=='inlineStr': val=''.join(x.text or '' for x in c.iter(M+'t'))
            else: val=v.text if v is not None and v.text is not None else ''
            cells[i-1]=val
        rows.append([cells.get(i,'') for i in range(max(cells)+1)] if cells else [])
    out.append({'name':s.get('name'),'rows':rows})
print(json.dumps(out))
`;

function readXlsx(file: string): XlsxSheet[] {
    return JSON.parse(execFileSync('python3', ['-I', '-c', XLSX_READER, file], { encoding: 'utf8' }));
}

// ── screen helpers ──────────────────────────────────────────────────────────

const beat = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function signIn(page: Page, cred: Login) {
    await page.context().addInitScript(() => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(['admin-onboarding', 'company-user-onboarding',
                'finance-overview', 'lease-workflow', 'property-workflow', 'renter-portal', 'super-admin']));
        } catch { /* storage unavailable */ }
    });
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(cred.email);
    await page.locator('#login-password').fill(cred.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

/** Lays a result card over the page so the take shows what a check answered. */
async function showPanel(page: Page, title: string, lines: string[], ms = 3500) {
    await page.evaluate(({ title, lines }) => {
        document.getElementById('wt-panel')?.remove();
        const box = document.createElement('div');
        box.id = 'wt-panel';
        box.style.cssText = 'position:fixed;inset:90px 120px auto 120px;z-index:99999;background:#fffdf7;border:1px solid #d6cfbf;'
            + 'border-radius:12px;box-shadow:0 12px 40px rgba(0,0,0,.25);padding:20px;font:13px system-ui;max-height:720px;overflow:auto;direction:ltr;text-align:left';
        const h = document.createElement('h3');
        h.textContent = title;
        h.style.cssText = 'margin:0 0 10px;font-size:16px';
        box.appendChild(h);
        for (const l of lines) {
            const p = document.createElement('p');
            p.textContent = l;
            p.style.cssText = 'margin:4px 0;font-family:ui-monospace,monospace;font-size:12px;white-space:pre-wrap';
            box.appendChild(p);
        }
        document.body.appendChild(box);
    }, { title, lines });
    await page.waitForTimeout(ms);
    await page.evaluate(() => document.getElementById('wt-panel')?.remove());
}

let admin: Session;

test.beforeAll(async () => {
    fs.mkdirSync(FILES, { recursive: true });
    admin = await login(manifest.adminLogin);
});

// ═════════════════════════════════════════════════════════════════════════════
// 01 B2 — the cut-over template imports unchanged
// ═════════════════════════════════════════════════════════════════════════════

test('01 accountant: the cut-over template downloads and imports unchanged, with warnings and 2 parking bays', async ({ page }) => {
    const accountant: Login = { email: `importfix-accountant-${SUFFIX}@example.invalid`, password: RUN_PASSWORD };
    await api(admin, 'POST', '/api/admin/users', {
        name: `TEST Accountant ${SUFFIX}`, email: accountant.email, password: accountant.password,
        role: 'ACCOUNTANT', tenantId: manifest.tenant.id,
    });

    await signIn(page, accountant);
    await page.goto('/en/dashboard/finance/import-batches');

    // The notes say what the six account columns take, before anything is uploaded.
    const help = page.getByTestId('cutover-help');
    await expect(help).toBeVisible();
    await expect(help).toContainText('The six account columns on the Properties sheet');
    await expect(help).toContainText('Leave one blank and the property gets that account from the account template');
    await help.scrollIntoViewIfNeeded();
    await beat(page, 2500);

    const link = page.getByTestId('download-template');
    const [dl] = await Promise.all([page.waitForEvent('download'), link.click()]);
    expect(dl.suggestedFilename()).toBe('contract-import-template.xlsx');
    const file = path.join(FILES, `contract-import-template-${SUFFIX}.xlsx`);
    await dl.saveAs(file);
    expect(fs.readFileSync(file).subarray(0, 4).toString('latin1')).toBe('PK\u0003\u0004');
    const props = readXlsx(file).find(s => s.name === 'Properties')!;
    const from = props.rows[0].indexOf('RentalIncomeAccount');
    expect(props.rows[0].slice(from, from + 6)).toEqual(ACCOUNT_COLUMNS);
    const sampleCells = props.rows[1].slice(from, from + 6);
    expect(sampleCells.every(c => !c), `sample account cells: ${sampleCells.join('|')}`).toBe(true);
    await showPanel(page, 'Downloaded contract-import-template.xlsx: Properties sheet', [
        props.rows[0].join(' | '),
        props.rows[1].map(c => c || '(blank)').join(' | '),
    ], 4000);

    // Upload it unchanged.
    await page.getByTestId('upload-cutover').setInputFiles(file);
    await expect(page.getByTestId('import-success')).toBeVisible({ timeout: 180_000 });
    await expect(page.getByTestId('import-validation-failed')).toHaveCount(0);
    await expect(page.getByTestId('import-failed')).toHaveCount(0);
    await expect(page.getByTestId('import-errors-table')).toHaveCount(0);
    await expect(page.getByTestId('import-counts')).toContainText('Contracts 2');
    await expect(page.getByTestId('import-counts-parking')).toContainText('Parking bays: 2 created');
    // Success with warnings: the six blank roles, each a warning row.
    await expect(page.getByTestId('import-warnings-title')).toContainText('warnings: the import went through');
    const warnings = page.getByTestId('import-warnings-table');
    for (const col of ACCOUNT_COLUMNS) {
        await expect(warnings.locator('tr', { hasText: col })).toContainText("it will be taken from the account template");
    }
    await page.getByTestId('import-job-status').scrollIntoViewIfNeeded();
    await beat(page, 3500);

    // The draft batch it made: 2 contracts, DRAFT.
    const view = page.locator('[data-testid^="import-view-batch-"]');
    await expect(view).toBeVisible();
    const batchId = (await view.getAttribute('data-testid'))!.replace('import-view-batch-', '');
    const row = page.getByTestId(`batch-row-${batchId}`);
    await expect(row).toBeVisible();
    await expect(page.getByTestId(`batch-status-${batchId}`)).toHaveAttribute('data-status', 'DRAFT');
    await expect(row.locator('td').nth(3)).toHaveText('2');
    await row.scrollIntoViewIfNeeded();
    await beat(page, 2500);

    // Discard it, so the sample property is free for the next run.
    await page.getByTestId(`discard-batch-${batchId}`).click();
    await page.getByTestId('confirm-discard-batch').click();
    await expect(page.getByTestId('discard-panel')).toBeVisible({ timeout: 60_000 });
    await expect(page.getByTestId(`batch-status-${batchId}`)).toHaveAttribute('data-status', 'DISCARDED');
    await page.getByTestId('discard-panel').scrollIntoViewIfNeeded();
    await beat(page, 3000);
});

// ═════════════════════════════════════════════════════════════════════════════
// 02 B3 — a workbook on the Units tab's CSV upload
// ═════════════════════════════════════════════════════════════════════════════

test('02 tenant admin: an .xlsx on the units CSV upload is refused as not a CSV (web and server); the sample CSV imports', async ({ page }) => {
    // The sample carries DEWA premise 123456789, unique per organisation: free it.
    for (const s of await api<any[]>(admin, 'GET', '/api/v1/properties')) {
        const p = s.property ?? s;
        for (const u of await api<any[]>(admin, 'GET', `/api/v1/units/property/${p.id}`)) {
            if (u.dewaPremiseNumber === '123456789') {
                await api(admin, 'PUT', `/api/v1/units/${u.id}/dewa-premise-number`, { dewaPremiseNumber: null });
            }
        }
    }
    const name = `TEST Import Fix ${SUFFIX}`;
    const project = await api<{ id: string }>(admin, 'POST', '/api/v1/properties', {
        nameEn: name, nameAr: 'عينة', type: 'RESIDENTIAL', emirate: 'DUBAI', address: '3 Example Street, Dubai',
    });
    await api(admin, 'POST', `/api/v1/properties/${project.id}/accounts/generate`).catch(() => undefined);
    for (const [en, ar] of [['Tower A', 'البرج أ'], ['Tower B', 'البرج ب']]) {
        await api(admin, 'POST', '/api/v1/buildings', { property: { id: project.id }, nameEn: en, nameAr: ar, floors: 10 });
    }
    const unitsNow = async () => (await api<any[]>(admin, 'GET', `/api/v1/units/property/${project.id}`)).map(u => u.unitNumber);

    const bulkPosts: string[] = [];
    page.on('request', r => { if (r.method() === 'POST' && /\/v1\/units\/bulk$/.test(r.url())) bulkPosts.push(r.url()); });

    await signIn(page, manifest.adminLogin);
    await page.goto(`/en/dashboard/properties/${project.id}`);
    await expect(page.getByRole('heading', { name })).toBeVisible();
    await page.getByRole('button', { name: /^Units/ }).first().click();
    await beat(page);
    await page.getByRole('button', { name: /Bulk Upload CSV/i }).click();
    const [dl] = await Promise.all([page.waitForEvent('download'), page.getByTestId('units-download-sample').click()]);
    const csvPath = path.join(FILES, `units-import-sample-${SUFFIX}.csv`);
    await dl.saveAs(csvPath);
    const csv = fs.readFileSync(csvPath, 'utf8');
    const header = csv.split('\n')[0].split(',');
    const xlsxBytes = buildXlsx([{ name: 'Units', rows: [header, ['Tower A', '301', 'BHK1', '800', '50000', 'VACANT', '', '']] }]);
    const xlsxPath = path.join(FILES, `units-${SUFFIX}.xlsx`);
    fs.writeFileSync(xlsxPath, xlsxBytes);
    const input = page.getByTestId('units-csv-file');
    const error = page.getByTestId('units-bulk-error');

    // (a) Web: an .xlsx is refused by its name, before anything is sent.
    await input.setInputFiles(xlsxPath);
    await expect(error).toHaveText(NOT_CSV);
    await beat(page, 1500);
    await page.getByRole('button', { name: /^Upload$/ }).click();
    await expect(error).toHaveText(NOT_CSV);
    await beat(page, 1500);
    expect(bulkPosts, 'no upload was sent for the .xlsx').toHaveLength(0);
    await expect(page.getByText(/at most 50 characters/)).toHaveCount(0);

    // (b) Server, through the screen: the same workbook named units.csv passes the name
    // check, and the server refuses it by its content.
    const resp = page.waitForResponse(r => /\/v1\/units\/bulk$/.test(r.url()) && r.request().method() === 'POST');
    await input.setInputFiles({ name: 'units.csv', mimeType: 'text/csv', buffer: xlsxBytes });
    await expect(error).toHaveCount(0);
    await page.getByRole('button', { name: /^Upload$/ }).click();
    const served = await resp;
    expect(served.status()).toBe(400);
    const servedBody = await served.json();
    expect(servedBody.code).toBe('import.notCsv');
    expect(servedBody.message).toBe(NOT_CSV);
    expect(servedBody.errors, 'no per-row errors').toBeUndefined();
    await expect(error).toHaveText(NOT_CSV);
    await beat(page, 2000);

    // (c) Server, straight at the proxy: xlsx bytes under a .csv name → 400 and the message.
    const probe = await page.request.post('/api/proxy/v1/units/bulk', {
        multipart: {
            file: { name: 'units.csv', mimeType: 'text/csv', buffer: xlsxBytes },
            propertyId: project.id,
        },
    });
    const probeBody = await probe.json();
    expect(probe.status()).toBe(400);
    expect(probeBody.code).toBe('import.notCsv');
    expect(probeBody.message).toBe(NOT_CSV);
    expect(await unitsNow(), 'nothing was saved').toEqual([]);
    await showPanel(page, 'POST /api/proxy/v1/units/bulk with .xlsx bytes named units.csv', [
        `status: ${probe.status()}`,
        `code: ${probeBody.code}`,
        `message: ${probeBody.message}`,
        `units in ${name}: ${(await unitsNow()).length}`,
    ], 4500);

    // (d) The sample CSV still imports.
    await input.setInputFiles(csvPath);
    await expect(error).toHaveCount(0);
    await page.getByRole('button', { name: /^Upload$/ }).click();
    await expect(page.getByTestId('units-csv-help')).toHaveCount(0);
    const table = page.locator('table').first();
    for (const n of ['101', '102', '201', 'G01']) await expect(table.getByRole('cell', { name: n, exact: true })).toBeVisible();
    expect((await unitsNow()).sort()).toEqual(['101', '102', '201', 'G01']);
    await table.scrollIntoViewIfNeeded();
    await beat(page, 2500);
});
