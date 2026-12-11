import { test, expect, type Browser, type Page } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { randomBytes } from 'node:crypto';

/**
 * Import reuse and dry run (ruling 10 Dec 2026): reuse, don't refuse; existing unit
 * details stay as they are, and every difference is listed; a dry run for all three
 * imports.
 *
 *   01 cut-over: workbook 1 previewed and approved; workbook 2 (same property and units,
 *      one new unit, one unit with a different rent) previews Reuse, Create and the
 *      difference; approved, nothing is duplicated and the rent is unchanged; the second
 *      batch is discarded and the units that existed before it remain
 *   02 Units CSV: two existing and two new units, previewed then approved
 *   03 portfolio workbook: previewed then approved; the same file again previews as
 *      Reuse / Skip, and is cancelled
 *   04 stale: a Units CSV preview, a unit added through the UI meanwhile, Approve refused
 *   05 the Units CSV preview in Arabic
 *
 * Runs against the local recording stack (tutorials/recording-stack.sh). The seed
 * manifest (WT_SEED_MANIFEST, gitignored) holds the tenant admin's local test login,
 * read here and never logged. Synthetic data only. A take exists only because its
 * assertions passed.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8089';
const MANIFEST_PATH = process.env.WT_SEED_MANIFEST || '';
const XLSX_TOOL = path.join(__dirname, 'import-reuse-xlsx.py');
const DB = process.env.WT_DB || 'rentaxis_wt_handover';
const TAKES_DIR = path.join(__dirname, 'takes', 'import-reuse-dry-run');
const FILES_DIR = path.join(__dirname, 'raw', 'import-reuse-dry-run', 'files');
const SUFFIX = randomBytes(3).toString('hex').toUpperCase();
const TOWER = `Reuse Tower ${SUFFIX}`;
const AR = JSON.parse(fs.readFileSync(path.join(__dirname, '..', 'messages', 'ar.json'), 'utf8'));

type Manifest = { adminLogin: { email: string; password: string }; tenant?: { id?: string } | string };
const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

/** One value from the recording database (synthetic, this run's rows only). */
function sql(query: string): string {
    return execFileSync('psql', ['-h', '127.0.0.1', '-U', 'postgres', '-d', DB, '-v', 'ON_ERROR_STOP=1', '-Atc', query])
        .toString().trim();
}

function towerId(): string {
    return sql(`select id from properties where name_en = '${TOWER}'`);
}

function unitsOfTower(): string[] {
    return sql(`select unit_number from units where property_id = '${towerId()}' order by unit_number`)
        .split('\n').filter(Boolean);
}

test.describe.configure({ mode: 'serial' });

test.beforeAll(() => {
    fs.mkdirSync(FILES_DIR, { recursive: true });
    expect(BACKEND).toBeTruthy();
});

// ── recording helpers ────────────────────────────────────────────────────────

type Take = { page: Page; close: () => Promise<void> };

async function recorded(browser: Browser, name: string): Promise<Take> {
    fs.mkdirSync(TAKES_DIR, { recursive: true });
    const context = await browser.newContext({
        baseURL: process.env.WT_BASE_URL || 'http://localhost:3009',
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

async function signIn(page: Page) {
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(manifest.adminLogin.email);
    await page.locator('#login-password').fill(manifest.adminLogin.password);
    await page.locator('#login-password').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await beat(page);
}

async function card(page: Page, kind: string) {
    const c = page.getByTestId(`preview-card-${kind}`);
    return {
        create: await c.getByTestId(`preview-${kind}-create`).innerText(),
        reuse: await c.getByTestId(`preview-${kind}-reuse`).innerText(),
        skip: await c.getByTestId(`preview-${kind}-skip`).innerText(),
        error: await c.getByTestId(`preview-${kind}-error`).innerText(),
    };
}

async function openUnitsUpload(page: Page, locale: 'en' | 'ar' = 'en') {
    await page.goto(`/${locale}/dashboard/properties/${towerId()}`);
    const units = locale === 'en' ? 'Units' : AR.MasterData.tabUnits;
    const bulk = locale === 'en' ? 'Bulk Upload CSV' : AR.MasterData.bulkUploadCsv;
    await page.getByRole('button', { name: units, exact: true }).click();
    await page.getByText(bulk, { exact: true }).click();
    await expect(page.getByTestId('units-csv-file')).toBeVisible();
    await beat(page);
}

function csvFile(name: string, body: string): string {
    const p = path.join(FILES_DIR, `${name}-${SUFFIX}.csv`);
    fs.writeFileSync(p, body);
    return p;
}

async function previewCsv(page: Page, file: string, locale: 'en' | 'ar' = 'en') {
    await page.getByTestId('units-csv-file').setInputFiles(file);
    await page.getByRole('button', { name: locale === 'en' ? 'Preview' : AR.MasterData.previewUpload, exact: true }).click();
    const panel = page.getByTestId('units-preview');
    await expect(panel).toBeVisible({ timeout: 60_000 });
    await panel.scrollIntoViewIfNeeded();
    return panel;
}

// ═════════════════════════════════════════════════════════════════════════════

test('01 cut-over: the second workbook reuses the first one\'s property and units', async ({ browser }) => {
    const { page, close } = await recorded(browser, '01-cutover-reuse');
    try {
        await signIn(page);
        await page.goto('/en/dashboard/finance/import-batches');
        await expect(page.getByTestId('cutover-help')).toContainText('reused, not created again');
        const [dl] = await Promise.all([page.waitForEvent('download'), page.getByTestId('download-template').click()]);
        const template = path.join(FILES_DIR, `contract-import-template-${SUFFIX}.xlsx`);
        await dl.saveAs(template);
        const wb1 = path.join(FILES_DIR, `workbook-1-${SUFFIX}.xlsx`);
        const wb2 = path.join(FILES_DIR, `workbook-2-${SUFFIX}.xlsx`);
        execFileSync('python3', ['-P', XLSX_TOOL, 'cutover', template, wb1, SUFFIX, 'wb1']);
        execFileSync('python3', ['-P', XLSX_TOOL, 'cutover', template, wb2, SUFFIX, 'wb2']);
        await page.getByTestId('cutover-help').scrollIntoViewIfNeeded();
        await beat(page, 2500);

        // Workbook 1: everything is new. The preview creates nothing, not even a batch.
        const batchesBefore = sql(`select count(*) from import_batches`);
        await page.getByTestId('upload-cutover').setInputFiles(wb1);
        const preview = page.getByTestId('cutover-preview');
        await expect(preview).toBeVisible({ timeout: 180_000 });
        expect(await card(page, 'PROPERTY')).toEqual({ create: '1', reuse: '0', skip: '0', error: '0' });
        expect(await card(page, 'UNIT')).toEqual({ create: '2', reuse: '0', skip: '0', error: '0' });
        expect(await card(page, 'CONTRACT')).toEqual({ create: '2', reuse: '0', skip: '0', error: '0' });
        expect(sql(`select count(*) from import_batches`)).toBe(batchesBefore);
        expect(sql(`select count(*) from properties where name_en = '${TOWER}'`)).toBe('0');
        await preview.scrollIntoViewIfNeeded();
        await beat(page, 3000);
        await page.getByTestId('import-preview-approve').click();
        await expect(page.getByTestId('import-success')).toBeVisible({ timeout: 180_000 });
        await page.getByTestId('import-success').scrollIntoViewIfNeeded();
        await beat(page, 2000);
        expect(unitsOfTower()).toEqual(['A-101', 'A-102']);
        const rentBefore = sql(`select expected_rent from units where property_id = '${towerId()}' and unit_number = 'A-102'`);

        // Workbook 2: the same property and units, A-102 at another rent, and A-103.
        await page.getByTestId('upload-cutover').setInputFiles(wb2);
        await expect(preview).toBeVisible({ timeout: 180_000 });
        expect(await card(page, 'PROPERTY')).toEqual({ create: '0', reuse: '1', skip: '0', error: '0' });
        expect(await card(page, 'UNIT')).toEqual({ create: '1', reuse: '2', skip: '0', error: '0' });
        expect(await card(page, 'RENTER')).toEqual({ create: '0', reuse: '2', skip: '0', error: '0' });
        expect(await card(page, 'CONTRACT')).toEqual({ create: '0', reuse: '0', skip: '2', error: '0' });
        // Review of #528 (I1): P-001 is kept as it is (the sheet's level is listed, not
        // written); P-002 was free and is only attached to A-102.
        expect(await card(page, 'PARKING')).toEqual({ create: '0', reuse: '1', skip: '1', error: '0' });
        await preview.scrollIntoViewIfNeeded();
        await beat(page, 2500);
        await page.getByTestId('preview-filter-REUSE').click();
        await expect(preview.getByTestId('import-preview-differences'))
            .toContainText('ExpectedRent: sheet says 25,000.00, unit has 21,000.00: not changed');
        await beat(page, 3500);
        await page.getByTestId('preview-filter-CREATE').click();
        await expect(preview.locator('[data-testid="import-preview-row"][data-kind="UNIT"]')).toContainText('A-103');
        await beat(page, 2500);
        await page.getByTestId('preview-filter-SKIP').click();
        await expect(preview.locator('[data-testid="import-preview-row"][data-kind="CONTRACT"]')).toHaveCount(2);
        await expect(preview.locator('[data-testid="import-preview-row"][data-kind="PARKING"]'))
            .toContainText('Level: sheet says B9, bay has B1: not changed');
        await preview.locator('[data-testid="import-preview-row"][data-kind="PARKING"]').scrollIntoViewIfNeeded();
        await beat(page, 3500);
        await page.getByTestId('import-preview-approve').click();
        await expect(page.getByTestId('import-success')).toBeVisible({ timeout: 180_000 });
        await page.getByTestId('import-success').scrollIntoViewIfNeeded();
        await beat(page, 2500);

        // Nothing duplicated, and A-102 keeps its own rent.
        expect(sql(`select count(*) from properties where name_en = '${TOWER}'`)).toBe('1');
        expect(unitsOfTower()).toEqual(['A-101', 'A-102', 'A-103']);
        expect(sql(`select count(*) from leases where unit_id in (select id from units where property_id = '${towerId()}')`)).toBe('2');
        expect(sql(`select expected_rent from units where property_id = '${towerId()}' and unit_number = 'A-102'`)).toBe(rentBefore);
        expect(sql(`select level from parking_spots where property_id = '${towerId()}' and spot_number = 'P-001'`)).toBe('B1');
        expect(sql(`select u.unit_number from parking_spots p join units u on u.id = p.attached_unit_id where p.property_id = '${towerId()}' and p.spot_number = 'P-002'`)).toBe('A-102');

        // Discard the second batch: only A-103 goes.
        const view = page.locator('[data-testid^="import-view-batch-"]');
        const batch2 = (await view.getAttribute('data-testid'))!.replace('import-view-batch-', '');
        await page.getByTestId(`discard-batch-${batch2}`).scrollIntoViewIfNeeded();
        await beat(page);
        await page.getByTestId(`discard-batch-${batch2}`).click();
        await beat(page, 1500);
        await page.getByTestId('confirm-discard-batch').click();
        await expect(page.getByTestId(`batch-status-${batch2}`)).toHaveAttribute('data-status', 'DISCARDED', { timeout: 60_000 });
        await beat(page, 3000);
        expect(unitsOfTower()).toEqual(['A-101', 'A-102']);
        expect(sql(`select count(*) from leases where unit_id in (select id from units where property_id = '${towerId()}')`)).toBe('2');
    } finally { await close(); }
});

test('02 Units CSV: two existing units reused, two created', async ({ browser }) => {
    const { page, close } = await recorded(browser, '02-units-csv');
    try {
        await signIn(page);
        await openUnitsUpload(page);
        const file = csvFile('units', [
            'unitNumber,type,sizeSqft,expectedRent,status',
            'A-101,BHK1,850,51000,',
            'A-102,OFFICE,1300,26000,',
            'A-201,STUDIO,500,40000,VACANT',
            'A-202,BHK2,1100,75000,VACANT',
        ].join('\n') + '\n');
        const before = unitsOfTower();
        const panel = await previewCsv(page, file);
        expect(await card(page, 'UNIT')).toEqual({ create: '2', reuse: '2', skip: '0', error: '0' });
        expect(unitsOfTower()).toEqual(before);
        await page.getByTestId('preview-filter-REUSE').click();
        await expect(panel.getByTestId('import-preview-differences')).toContainText('ExpectedRent: sheet says 26,000.00');
        await panel.scrollIntoViewIfNeeded();
        await beat(page, 3500);
        await page.getByTestId('preview-filter-ALL').click();
        await beat(page, 1500);
        await page.getByTestId('import-preview-approve').click();
        await expect(page.getByTestId('units-imported')).toContainText('2 created, 2 existing units reused unchanged', { timeout: 60_000 });
        await page.getByTestId('units-imported').scrollIntoViewIfNeeded();
        await beat(page, 3000);
        expect(unitsOfTower()).toEqual(['A-101', 'A-102', 'A-201', 'A-202']);
        expect(sql(`select expected_rent from units where property_id = '${towerId()}' and unit_number = 'A-102'`)).toBe('21000.00');
    } finally { await close(); }
});

test('03 portfolio workbook: preview, approve, and the same file again reuses', async ({ browser }) => {
    const { page, close } = await recorded(browser, '03-portfolio');
    try {
        await signIn(page);
        const file = path.join(FILES_DIR, `portfolio-${SUFFIX}.xlsx`);
        execFileSync('python3', ['-P', XLSX_TOOL, 'portfolio', file, SUFFIX]);
        const prop = `Preview Gardens ${SUFFIX}`;

        const upload = async () => {
            await page.goto('/en/dashboard/properties');
            await page.getByTestId('properties-more').click();
            await page.getByTestId('properties-import-portfolio').click();
            await page.locator('input[type="file"][accept=".xlsx"]').setInputFiles(file);
            await beat(page);
            await page.getByRole('button', { name: 'Upload & Preview' }).click();
            await expect(page.getByTestId('import-preview')).toBeVisible({ timeout: 180_000 });
            await beat(page, 1500);
        };

        await upload();
        expect(await card(page, 'PROPERTY')).toEqual({ create: '1', reuse: '0', skip: '0', error: '0' });
        expect(await card(page, 'UNIT')).toEqual({ create: '2', reuse: '0', skip: '0', error: '0' });
        expect(await card(page, 'CONTRACT')).toEqual({ create: '1', reuse: '0', skip: '0', error: '0' });
        expect(sql(`select count(*) from properties where name_en = '${prop}'`)).toBe('0');
        await beat(page, 3000);
        await page.getByTestId('import-preview-approve').click();
        await expect(page.getByText('Import Successful')).toBeVisible({ timeout: 180_000 });
        await beat(page, 3000);
        expect(sql(`select count(*) from properties where name_en = '${prop}'`)).toBe('1');

        // The same file again: everything is already there.
        await upload();
        expect(await card(page, 'PROPERTY')).toEqual({ create: '0', reuse: '1', skip: '0', error: '0' });
        expect(await card(page, 'UNIT')).toEqual({ create: '0', reuse: '2', skip: '0', error: '0' });
        expect(await card(page, 'CONTRACT')).toEqual({ create: '0', reuse: '0', skip: '1', error: '0' });
        await page.getByTestId('preview-filter-SKIP').click();
        await beat(page, 3000);
        await page.getByTestId('import-preview-cancel').click();
        await expect(page.getByTestId('import-preview')).toHaveCount(0);
        await beat(page, 1500);
        expect(sql(`select count(*) from units where property_id = (select id from properties where name_en = '${prop}')`)).toBe('2');
        expect(sql(`select count(*) from leases where unit_id in (select id from units where property_id = (select id from properties where name_en = '${prop}'))`)).toBe('1');
    } finally { await close(); }
});

test('04 stale: a unit added after the preview makes Approve refuse', async ({ browser }) => {
    const { page, close } = await recorded(browser, '04-stale');
    try {
        await signIn(page);
        await openUnitsUpload(page);
        const file = csvFile('stale', 'unitNumber,type,expectedRent\nA-301,BHK1,50000\n');
        await previewCsv(page, file);
        expect(await card(page, 'UNIT')).toEqual({ create: '1', reuse: '0', skip: '0', error: '0' });
        await beat(page, 2500);

        // Meanwhile, in another tab, somebody adds A-301 by hand.
        const other = await page.context().newPage();
        await other.goto(`/en/dashboard/properties/${towerId()}`);
        await other.getByRole('button', { name: 'Units', exact: true }).click();
        await other.getByRole('button', { name: 'Add Unit' }).click();
        await other.getByPlaceholder('e.g. 101').fill('A-301');
        await other.getByRole('button', { name: 'Save Unit' }).click();
        await expect.poll(() => unitsOfTower().includes('A-301'), { timeout: 30_000 }).toBe(true);
        await other.close();

        await page.bringToFront();
        await page.getByTestId('import-preview-approve').click();
        await expect(page.getByTestId('import-preview-error'))
            .toHaveText('The data changed since the preview; run the preview again.', { timeout: 30_000 });
        await page.getByTestId('import-preview-error').scrollIntoViewIfNeeded();
        await beat(page, 3500);
        expect(sql(`select count(*) from units where property_id = '${towerId()}' and unit_number = 'A-301'`)).toBe('1');
    } finally { await close(); }
});

test('05 the Units CSV preview in Arabic', async ({ browser }) => {
    const { page, close } = await recorded(browser, '05-preview-arabic');
    try {
        await signIn(page);
        await openUnitsUpload(page, 'ar');
        const file = csvFile('arabic', 'unitNumber,type,sizeSqft,expectedRent\nA-101,BHK1,850,55000\nA-401,STUDIO,450,38000\n');
        const panel = await previewCsv(page, file, 'ar');
        await expect(page.locator('html')).toHaveAttribute('dir', 'rtl');
        await expect(panel.getByTestId('preview-card-UNIT')).toContainText(AR.ImportPreview.kind.UNIT);
        await expect(page.getByTestId('import-preview-approve')).toContainText(AR.ImportPreview.approve);
        await page.getByTestId('preview-filter-REUSE').click();
        await expect(panel.getByTestId('import-preview-differences')).toContainText('لم يُغيَّر');
        await beat(page, 4000);
        await page.getByTestId('preview-filter-ALL').click();
        await beat(page, 2000);
        await page.getByTestId('import-preview-cancel').click();
        await expect(page.getByTestId('units-preview')).toHaveCount(0);
        await beat(page, 1500);
        expect(sql(`select count(*) from units where property_id = '${towerId()}' and unit_number = 'A-401'`)).toBe('0');
    } finally { await close(); }
});
