import { test, expect, type Page, type Download } from '@playwright/test';
import * as fs from 'node:fs';
import * as path from 'node:path';
import { execFileSync } from 'node:child_process';

/**
 * December contract and parking changes, hand-checked and recorded (one take per
 * flow). Each flow clicks and types through the UI like a user and asserts the
 * visible result after each step; the take only counts because those assertions
 * passed in the run that produced it.
 *
 *   01 #504 Units tab: download the sample CSV, upload it as it stands.
 *   02 #504 Bay types: handicap / visitor / EV badges, per-building counts, a
 *      visitor bay cannot be attached, and a tenant cannot book it. Its staff
 *      booking check (the visitor bay is not offered) needs fix #512: on main
 *      without it the drawer offers the bay and the server answers "Parking spot
 *      not found".
 *   03 #504 Edit a bay's attached unit (P-101 from unit 101 to 102).
 *   04 #506 The contract term typed in months sets the end date.
 *   05 #505 Editable addendum per organisation (EN + AR) in Settings.
 *   06 #505 Grace period on a new contract: refused outside the term, printed on
 *      the contract PDF, and the grace clause added to the addendum.
 *   07 #505 Reset the addendum to default; the contract prints the built-in text.
 *   08 #503 A draft has no contract number; posting numbers it; the signed copy
 *      carries the number.
 *
 * Runs against the local recording stack (web 3004, backend 8084) seeded with the
 * fictional "Oasis Crest Properties". Logins come from the seed manifest
 * (TUTORIAL_SEED_MANIFEST, gitignored); nothing here writes a credential.
 * Scenario data the seed lacks (a project with buildings "Tower A"/"Tower B", a
 * TEST- renter) is created through the API in beforeAll.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8084';
const MANIFEST_PATH = process.env.TUTORIAL_SEED_MANIFEST
    || path.join(__dirname, '..', '..', 'tutorials', 'work', 'seed', 'live-dec.out.json');
const TAKES = path.join(__dirname, 'takes', 'live-dec');
const PDFS = path.join(TAKES, 'pdf');
const RUN = Date.now().toString(36).slice(-5);

type Login = { email: string; password: string };
type Manifest = {
    tenant: { id: string; name: string };
    adminLogin: Login;
    renterLogins: { name: string; email: string; password: string }[];
    properties: { tower: string; marina: string };
    units: Record<string, string>;
};

const manifest: Manifest = JSON.parse(fs.readFileSync(MANIFEST_PATH, 'utf8'));

// ── API client (scenario data only) ─────────────────────────────────────────

let auth: Record<string, string> = {};

async function apiLogin(login: Login) {
    const res = await fetch(`${BACKEND}/api/auth/login`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ email: login.email, password: login.password }),
    });
    if (!res.ok) throw new Error(`API login failed (${res.status})`);
    const u = await res.json();
    auth = {
        'X-User-Id': String(u.id),
        'X-User-Role': u.role,
        ...(u.tenantId ? { 'X-Tenant-Id': String(u.tenantId), 'X-User-Tenant-Id': String(u.tenantId) } : {}),
        ...(u.token ? { Authorization: `Bearer ${u.token}` } : {}),
    };
}

async function api<T = any>(method: string, apiPath: string, body?: unknown): Promise<T> {
    const res = await fetch(`${BACKEND}${apiPath}`, {
        method,
        headers: { 'Content-Type': 'application/json', ...auth },
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    if (!res.ok) throw new Error(`${method} ${apiPath} failed (${res.status}): ${(await res.text()).slice(0, 300)}`);
    const text = await res.text();
    return (text ? JSON.parse(text) : {}) as T;
}

// ── shared scenario state ───────────────────────────────────────────────────

const SAMPLE_PROJECT = `TEST Sample Towers ${RUN}`;
const RENTER = `TEST-Grace Renter ${RUN}`;
let sampleProjectId = '';
let graceLeaseId = '';

// ── UI helpers ──────────────────────────────────────────────────────────────

async function pause(page: Page, ms = 800) {
    await page.waitForTimeout(ms);
}

async function signIn(page: Page, login: Login) {
    await page.addInitScript(() => {
        try {
            window.localStorage.setItem('rentaxis_tours_completed', JSON.stringify(['admin-onboarding']));
        } catch {
            /* storage unavailable */
        }
    });
    await page.goto('/en/auth/login');
    await page.locator('#login-email').fill(login.email);
    await page.locator('#login-password').fill(login.password);
    await page.getByRole('button', { name: /sign in/i }).click();
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await pause(page);
}

async function signOut(page: Page) {
    await page.context().clearCookies();
}

async function savePdf(name: string, body: Buffer) {
    fs.mkdirSync(PDFS, { recursive: true });
    fs.writeFileSync(path.join(PDFS, name), body);
}

async function saveDownload(dl: Download, name: string) {
    fs.mkdirSync(PDFS, { recursive: true });
    const to = path.join(PDFS, name);
    await dl.saveAs(to);
    return to;
}

// ── setup ───────────────────────────────────────────────────────────────────

test.beforeAll(async () => {
    fs.mkdirSync(TAKES, { recursive: true });
    await apiLogin(manifest.adminLogin);
    // These takes record the Post button as it was; the accounts-approval flow (client answer #2) has its own walkthrough.
    await api('PUT', '/api/v1/settings/org/contract-approval', { enabled: false });

    // Re-runs: the sample CSV carries DEWA premise 123456789, unique per
    // organisation; free it from an earlier run's sample project.
    const summaries = await api<any[]>('GET', '/api/v1/properties');
    for (const s of summaries) {
        const p = s.property ?? s;
        if (!String(p.nameEn ?? '').startsWith('TEST Sample Towers')) continue;
        for (const u of await api<any[]>('GET', `/api/v1/units/property/${p.id}`)) {
            if (u.dewaPremiseNumber) await api('PUT', `/api/v1/units/${u.id}/dewa-premise-number`, { dewaPremiseNumber: null });
        }
    }

    // Re-runs: flow 05 expects the organisation on the built-in addendum.
    await api('DELETE', '/api/v1/settings/contract-addendum');

    const project = await api('POST', '/api/v1/properties', {
        nameEn: SAMPLE_PROJECT,
        nameAr: 'أبراج العينة',
        type: 'RESIDENTIAL',
        emirate: 'DUBAI',
        address: 'Plot 0, Example Street, Dubai',
    });
    sampleProjectId = project.id;
    await api('POST', `/api/v1/properties/${project.id}/accounts/generate`).catch(() => undefined);
    for (const [en, ar] of [['Tower A', 'البرج أ'], ['Tower B', 'البرج ب']]) {
        await api('POST', '/api/v1/buildings', { property: { id: project.id }, nameEn: en, nameAr: ar, floors: 10 });
    }

    await api('POST', '/api/v1/renters', {
        nameEn: RENTER,
        nameAr: 'مستأجر تجريبي',
        email: `test-grace-${RUN}@example.invalid`,
        phone: `+97155${String(Date.now()).slice(-7)}`,
        primaryLanguage: 'EN',
        createPortalAccount: false,
    });
});


/** The PDF's text (poppler's pdftotext), whitespace collapsed, for assertions on what is printed. */
function pdfText(file: string, pages?: { first: number; last: number }): string {
    const range = pages ? ['-f', String(pages.first), '-l', String(pages.last)] : [];
    return execFileSync('pdftotext', [...range, file, '-'], { encoding: 'utf8' }).replace(/\s+/g, ' ');
}

/** Capture the PDF the "Generate preview" button fetches (the same bytes the viewer shows). */
async function previewContractPdf(page: Page, name: string): Promise<string> {
    const [res] = await Promise.all([
        page.waitForResponse(r => /\/generate-contract\/preview$/.test(r.url()) && r.request().method() === 'POST'),
        page.getByRole('button', { name: /Preview Contract/i }).click(),
    ]);
    expect(res.status()).toBe(200);
    const body = await res.body();
    await savePdf(name, body);
    await pause(page, 1500);
    return path.join(PDFS, name);
}

async function openSampleProject(page: Page) {
    await page.goto(`/en/dashboard/properties/${sampleProjectId}`);
    await expect(page.getByRole('heading', { name: SAMPLE_PROJECT })).toBeVisible();
    await pause(page);
}

async function openTab(page: Page, name: RegExp) {
    await page.getByRole('button', { name }).first().click();
    await pause(page);
}

/** Pick in an AsyncSearchSelect (UnitPicker / RenterPicker): trigger, type, option. */
async function pickAsync(page: Page, testId: string, query: string, optionText?: RegExp | string) {
    await page.getByTestId(testId).click();
    const search = page.locator('input[role="combobox"]').last();
    await search.fill(query);
    await page.getByRole('option').filter({ hasText: optionText ?? query }).first().click();
    await pause(page, 600);
}

function spotRow(page: Page, spot: string) {
    return page.locator('tr').filter({ has: page.getByRole('cell', { name: new RegExp(`^${spot}\\b`) }) });
}

// ── 01 #504: sample CSV ─────────────────────────────────────────────────────

test('01 units sample csv', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    await openSampleProject(page);
    await openTab(page, /^Units/);
    await page.getByRole('button', { name: /Bulk Upload CSV/i }).click();
    await expect(page.getByTestId('units-csv-help')).toBeVisible();
    await pause(page);

    const [dl] = await Promise.all([page.waitForEvent('download'), page.getByTestId('units-download-sample').click()]);
    expect(dl.suggestedFilename()).toBe('units-import-sample.csv');
    const csvPath = await saveDownload(dl, 'units-import-sample.csv');
    const csv = fs.readFileSync(csvPath, 'utf8');
    expect(csv.split('\n')[0]).toBe('Building,UnitNumber,UnitType,SizeSqft,ExpectedRent,Status,ParkingSpots,DewaPremiseNo');
    expect(csv).toContain('Tower A,102,BHK2,1200,85000,VACANT,P-102;P-103,');
    await pause(page);

    // The sample as it stands, uploaded through the same form.
    await page.locator('input[type="file"][accept=".csv"]').setInputFiles(csvPath);
    await pause(page);
    await page.getByRole('button', { name: /^Upload$/ }).click();
    await expect(page.getByTestId('units-csv-help')).toHaveCount(0);
    const units = page.locator('table').first();
    for (const n of ['101', '102', '201', 'G01']) {
        await expect(units.getByRole('cell', { name: n, exact: true })).toBeVisible();
    }
    const unitRow = (n: string) => units.locator('tr').filter({ has: page.getByRole('cell', { name: n, exact: true }) });
    await expect(unitRow('101')).toContainText('Tower A');
    await expect(unitRow('201')).toContainText('Tower B');
    await pause(page, 1500);

    // The ParkingSpots column: bays created and attached to their units.
    await openTab(page, /^Parking/);
    await expect(spotRow(page, 'P-101')).toContainText('101');
    await expect(spotRow(page, 'P-102')).toContainText('102');
    await expect(spotRow(page, 'P-103')).toContainText('102');
    await pause(page, 1500);
});

// ── 02 #504: bay types, per-building counts, visitor bay refusals ───────────

type BuildingSummary = { buildingId: string | null; total: number; attached: number; available: number; handicap: number; visitor: number; evCharging: number };

async function buildingSummary(propertyId: string, buildingId: string): Promise<BuildingSummary> {
    const rows = await api<BuildingSummary[]>('GET', `/api/v1/parking-spots/summary/buildings?propertyId=${propertyId}`);
    return rows.find(r => r.buildingId === buildingId) ?? { buildingId, total: 0, attached: 0, available: 0, handicap: 0, visitor: 0, evCharging: 0 };
}

async function expectSummaryRow(page: Page, buildingId: string, s: Omit<BuildingSummary, 'buildingId'>) {
    const cells = page.getByTestId(`parking-summary-${buildingId}`).locator('td');
    await expect(cells.nth(1)).toHaveText(String(s.total));
    await expect(cells.nth(2)).toHaveText(String(s.attached));
    await expect(cells.nth(3)).toHaveText(String(s.available));
    await expect(cells.nth(4)).toHaveText(String(s.handicap));
    await expect(cells.nth(5)).toHaveText(String(s.visitor));
    await expect(cells.nth(6)).toHaveText(String(s.evCharging));
}

async function addBay(page: Page, spot: string, types: ('handicap' | 'visitor' | 'evCharging')[], tower: string) {
    await page.getByRole('button', { name: /^Add Spot$|^Add parking spot$|^Add bay$/i }).first().click();
    const dialog = page.locator('form').filter({ has: page.getByTestId('spot-type-visitor') });
    await dialog.locator('input[maxlength="32"]').first().fill(spot);
    for (const t of types) await dialog.getByTestId(`spot-type-${t}`).check();
    await dialog.getByRole('button', { name: tower }).click();
    await pause(page);
    await dialog.getByRole('button', { name: /^Save$/ }).click();
    await expect(dialog).toHaveCount(0);
    await pause(page);
}

test('02 parking bay types and visitor refusals', async ({ page }) => {
    const towerId = manifest.properties.tower;
    const buildings = await api<any[]>('GET', `/api/v1/buildings/property/${towerId}`);
    const block = buildings[0];
    const before = await buildingSummary(towerId, block.id);
    const visitorBay = `V-${RUN}`;
    const evBay = `E-${RUN}`;

    await signIn(page, manifest.adminLogin);
    await page.goto(`/en/dashboard/properties/${towerId}`);
    await pause(page);
    await openTab(page, /^Parking/);
    await expect(page.getByTestId('parking-building-summary')).toBeVisible();
    await expectSummaryRow(page, block.id, before);
    await pause(page);

    // A visitor bay, and a handicap + EV bay, in the block.
    await addBay(page, visitorBay, ['visitor'], block.nameEn);
    await addBay(page, evBay, ['handicap', 'evCharging'], block.nameEn);
    await expect(spotRow(page, visitorBay)).toContainText('Visitor');
    await expect(spotRow(page, visitorBay)).toContainText('Not bookable');
    await expect(spotRow(page, evBay)).toContainText('Handicap');
    await expect(spotRow(page, evBay)).toContainText('EV');
    await expect(spotRow(page, evBay)).toContainText('Available');
    await spotRow(page, evBay).scrollIntoViewIfNeeded();
    await pause(page, 1200);

    // Per-building counts: two more bays; only the EV bay is available.
    await page.getByTestId('parking-building-summary').scrollIntoViewIfNeeded();
    await expectSummaryRow(page, block.id, {
        total: before.total + 2, attached: before.attached, available: before.available + 1,
        handicap: before.handicap + 1, visitor: before.visitor + 1, evCharging: before.evCharging + 1,
    });
    await pause(page, 1500);

    // A visitor bay cannot be attached to a unit.
    await spotRow(page, visitorBay).getByRole('button', { name: /Edit/i }).click();
    const dialog = page.locator('form').filter({ has: page.getByTestId('spot-attached-unit') });
    await expect(dialog.getByTestId('spot-type-visitor')).toBeChecked();
    const unitSelect = dialog.getByTestId('spot-attached-unit');
    const a202 = await unitSelect.locator('option', { hasText: 'A-202' }).first().getAttribute('value');
    await unitSelect.selectOption(a202!);
    await pause(page);
    await dialog.getByRole('button', { name: /^Save$/ }).click();
    await expect(dialog.getByText('A visitor bay cannot be attached to a unit. Untick Visitor first.')).toBeVisible();
    await pause(page, 1500);
    await dialog.getByRole('button', { name: /^Cancel$/ }).click();
    await expect(spotRow(page, visitorBay)).not.toContainText('A-202');
    await pause(page);

    // Staff booking on a tenant's behalf: the visitor bay is not offered.
    await page.goto('/en/dashboard/bookings');
    await pause(page);
    await page.getByRole('button', { name: /on behalf|New booking/i }).first().click();
    const drawer = page.getByTestId('onbehalf-dialog');
    await drawer.getByTestId('onbehalf-property').selectOption(towerId);
    await drawer.getByTestId('onbehalf-unit').selectOption(manifest.units.a101);
    await drawer.getByTestId('onbehalf-type').selectOption('PARKING_SPOT');
    const resource = drawer.getByTestId('onbehalf-resource');
    await expect(resource.locator('option', { hasText: evBay })).toHaveCount(1);
    await resource.click();
    await pause(page, 1500);
    await expect(resource.locator('option', { hasText: visitorBay })).toHaveCount(0);
    await resource.selectOption({ label: evBay });
    await pause(page, 1500);
    await page.keyboard.press('Escape');
    await pause(page);

    // The tenant on A-101: the EV bay is bookable, the visitor bay is not listed.
    const ahmed = manifest.renterLogins.find(r => /Ahmed/.test(r.name))!;
    await signOut(page);
    await signIn(page, ahmed);
    await page.goto('/en/dashboard/renter-portal/facilities');
    await expect(page.getByText(evBay, { exact: true })).toBeVisible();
    await expect(page.getByText(visitorBay)).toHaveCount(0);
    await page.getByText(evBay, { exact: true }).scrollIntoViewIfNeeded();
    await pause(page, 2000);
});

// ── 03 #504: edit a bay's attached unit ─────────────────────────────────────

test('03 edit attached unit', async ({ page }) => {
    const buildings = await api<any[]>('GET', `/api/v1/buildings/property/${sampleProjectId}`);
    const towerA = buildings.find(b => b.nameEn === 'Tower A');
    await signIn(page, manifest.adminLogin);
    await openSampleProject(page);
    await openTab(page, /^Parking/);
    await expect(spotRow(page, 'P-101')).toContainText('101');
    await expectSummaryRow(page, towerA.id, { total: 3, attached: 3, available: 0, handicap: 0, visitor: 0, evCharging: 0 });
    await pause(page);

    await spotRow(page, 'P-101').getByRole('button', { name: /Edit/i }).click();
    const dialog = page.locator('form').filter({ has: page.getByTestId('spot-attached-unit') });
    await expect(dialog.getByTestId('spot-current-attachment')).toContainText('101');
    const unitSelect = dialog.getByTestId('spot-attached-unit');
    const u102 = await unitSelect.locator('option', { hasText: /^102\b/ }).first().getAttribute('value');
    await unitSelect.selectOption(u102!);
    await expect(dialog.getByTestId('spot-attachment-change-note')).toBeVisible();
    await pause(page, 1500);
    await dialog.getByRole('button', { name: /^Save$/ }).click();
    await expect(dialog).toHaveCount(0);

    await expect(spotRow(page, 'P-101')).toContainText('102');
    await expect(spotRow(page, 'P-101')).not.toContainText(/\b101 ·|to 101\b/);
    await expectSummaryRow(page, towerA.id, { total: 3, attached: 3, available: 0, handicap: 0, visitor: 0, evCharging: 0 });
    await spotRow(page, 'P-101').scrollIntoViewIfNeeded();
    await pause(page, 2000);
});

// ── contract helpers ────────────────────────────────────────────────────────

const START = '2027-01-01';
const CUSTOM_CLAUSE_EN = 'TEST custom clause one: the tenant keeps the balcony clear at all times.';
const CUSTOM_CLAUSE_AR = 'بند تجريبي أول: يحافظ المستأجر على الشرفة خالية في جميع الأوقات.';
const CUSTOM_GRACE_EN = 'TEST custom grace clause: the free period from {start} to {end} is for this contract only.';

async function openWizard(page: Page, unitNumber: string) {
    await page.goto('/en/dashboard/leases');
    await pause(page);
    await page.getByTestId('lease-new').click();
    const wizard = page.getByTestId('lease-wizard');
    await expect(wizard).toBeVisible();
    await wizard.getByTestId('wizard-filter-property').selectOption(sampleProjectId);
    await pause(page, 600);
    await pickAsync(page, 'wizard-unit', unitNumber, new RegExp(`^${unitNumber}(?!\\d)`));
    await pickAsync(page, 'wizard-renter', RENTER);
    await pause(page);
    await wizard.getByTestId('wizard-next').click();
    await expect(wizard.getByTestId('wizard-start-date')).toBeVisible();
    await pause(page);
    return wizard;
}

async function typeMonths(page: Page, months: string) {
    const box = page.getByTestId('wizard-term-months');
    await box.click();
    await box.fill('');
    await box.pressSequentially(months, { delay: 150 });
    await box.press('Enter');
    await pause(page, 900);
}

// ── 04 #506: contract term typed in months ──────────────────────────────────

test('04 contract term in months', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    const wizard = await openWizard(page, '102');
    await wizard.getByTestId('wizard-start-date').fill(START);
    await pause(page);
    // 12 months by default: the day before the anniversary.
    await expect(wizard.getByTestId('wizard-end-date')).toHaveValue('2027-12-31');
    await expect(wizard.getByTestId('wizard-term-months')).toHaveValue('12');
    await expect(wizard.getByTestId('wizard-term-total-days')).toHaveValue('365');
    await pause(page, 1200);

    await typeMonths(page, '13');
    await expect(wizard.getByTestId('wizard-end-date')).toHaveValue('2028-01-31');
    await expect(wizard.getByTestId('wizard-term-total-days')).toHaveValue('396');
    await pause(page, 1200);

    await typeMonths(page, '14');
    await expect(wizard.getByTestId('wizard-end-date')).toHaveValue('2028-02-29');
    await expect(wizard.getByTestId('wizard-term-total-days')).toHaveValue('425');
    await pause(page, 1200);

    // A hand-typed end date (a 45-day term): Months goes blank, Total days 45.
    await wizard.getByTestId('wizard-end-date').fill('2027-02-14');
    await expect(wizard.getByTestId('wizard-term-months')).toHaveValue('');
    await expect(wizard.getByTestId('wizard-term-total-days')).toHaveValue('45');
    await pause(page, 1500);

    await page.getByRole('button', { name: 'Close' }).first().click();
    await pause(page);
});

// ── 05 #505: editable addendum per organisation ─────────────────────────────

test('05 contract addendum settings', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    await page.goto('/en/dashboard/settings?section=organisation');
    const box = page.getByTestId('contract-addendum-settings');
    await box.scrollIntoViewIfNeeded();
    await expect(box.getByTestId('addendum-state')).toHaveText('Built-in text');
    await expect(box.getByTestId('addendum-clause-53')).toBeVisible();
    await pause(page, 1200);

    await box.getByTestId('addendum-en-1').fill(CUSTOM_CLAUSE_EN);
    await pause(page, 600);
    await box.getByTestId('addendum-ar-1').fill(CUSTOM_CLAUSE_AR);
    await pause(page, 600);
    await box.getByTestId('addendum-grace-en').scrollIntoViewIfNeeded();
    await box.getByTestId('addendum-grace-en').fill(CUSTOM_GRACE_EN);
    await pause(page, 800);
    await box.getByTestId('addendum-save').click();
    await expect(box.getByRole('status')).toHaveText('Saved');
    await expect(box.getByTestId('addendum-state')).toHaveText('Edited for this organisation');
    await pause(page, 1200);

    // Saved for the organisation: a reload shows the edited text.
    await page.reload();
    await box.getByTestId('addendum-en-1').scrollIntoViewIfNeeded();
    await expect(box.getByTestId('addendum-en-1')).toHaveValue(CUSTOM_CLAUSE_EN);
    await expect(box.getByTestId('addendum-ar-1')).toHaveValue(CUSTOM_CLAUSE_AR);
    await expect(box.getByTestId('addendum-ar-1')).toHaveAttribute('dir', 'rtl');
    await expect(box.getByTestId('addendum-grace-en')).toHaveValue(CUSTOM_GRACE_EN);
    await pause(page, 1500);
});

// ── 06 #505: grace period on a new contract ─────────────────────────────────

test('06 contract grace period', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    const wizard = await openWizard(page, '101');
    await wizard.getByTestId('wizard-start-date').fill(START);
    await pause(page);
    await typeMonths(page, '13');
    await expect(wizard.getByTestId('wizard-end-date')).toHaveValue('2028-01-31');

    // Outside the term: refused, and the step does not move on.
    await wizard.getByTestId('wizard-grace-start').fill('2026-12-15');
    await wizard.getByTestId('wizard-grace-end').fill('2027-01-10');
    await expect(wizard.getByTestId('wizard-grace-error')).toHaveText("The grace period must lie inside the contract's start and end dates.");
    await expect(wizard.getByTestId('wizard-grace-clause')).toBeEnabled();
    await pause(page, 1200);
    await wizard.getByTestId('wizard-rent').fill('65000');
    await wizard.getByTestId('wizard-next').click();
    await expect(wizard.getByTestId('wizard-error')).toContainText("The grace period must lie inside the contract's start and end dates.");
    await expect(wizard.getByTestId('wizard-start-date')).toBeVisible();
    await pause(page, 1500);

    // The last month free, with the clause in the addendum.
    await wizard.getByTestId('wizard-grace-start').fill('2028-01-01');
    await wizard.getByTestId('wizard-grace-end').fill('2028-01-31');
    await expect(wizard.getByTestId('wizard-grace-error')).toHaveCount(0);
    await wizard.getByTestId('wizard-grace-clause').check();
    await pause(page, 1200);
    await wizard.getByTestId('wizard-next').click();

    // Lines, then Save draft.
    const [created] = await Promise.all([
        page.waitForResponse(r => /\/api\/proxy\/v1\/leases$/.test(r.url()) && r.request().method() === 'POST'),
        (async () => {
            await expect(wizard.getByText(/Save draft/i).first()).toBeVisible();
            await pause(page);
            await wizard.getByTestId('wizard-next').click();
        })(),
    ]);
    expect(created.status()).toBeLessThan(300);
    const draft = await created.json();
    graceLeaseId = draft.id;
    expect(draft.graceStartDate).toBe('2028-01-01');
    expect(draft.graceEndDate).toBe('2028-01-31');
    expect(draft.graceClauseInAddendum).toBe(true);

    // Cheques: generate the grid and number it, so the contract can be posted later.
    await expect(wizard.getByTestId('cheque-grid')).toBeVisible();
    if (await wizard.locator('[data-testid^="cheque-row-"]').count() === 0) {
        await wizard.getByTestId('cheque-grid-generate').click();
        await wizard.getByTestId('cheque-generate-confirm').click();
        await expect(wizard.getByTestId('cheque-row-0')).toBeVisible();
    }
    await pause(page);
    await wizard.getByTestId('cheque-grid-numbers').click();
    await wizard.getByRole('textbox', { name: 'Starting cheque number' }).fill('700001');
    await wizard.getByTestId('cheque-numbers-confirm').click();
    await pause(page);
    await wizard.getByTestId('wizard-next').click();
    await expect(wizard.getByTestId('wizard-review')).toBeVisible();
    await expect(wizard.getByTestId('wizard-dry-run-ok')).toBeVisible();
    await pause(page, 1200);
    await page.getByRole('button', { name: 'Close' }).first().click();

    // The draft: grace dates shown, and no contract number yet.
    await page.goto(`/en/dashboard/leases/${graceLeaseId}`);
    await expect(page.getByTestId('lease-status')).toHaveText(/Draft/i);
    await page.getByRole('tab', { name: 'General' }).click();
    await expect(page.getByText('01/01/2028 to 31/01/2028 · clause in addendum')).toBeVisible();
    await expect(page.getByTestId('lease-contract-number')).toHaveCount(0);
    await page.getByText('01/01/2028 to 31/01/2028 · clause in addendum').scrollIntoViewIfNeeded();
    await pause(page, 2500);

    // The contract PDF: grace row, schedule line, and the grace clause after the
    // organisation's (edited) clauses.
    await page.getByRole('tab', { name: 'Attachments' }).click();
    await pause(page);
    const pdf = await previewContractPdf(page, '06-grace-contract-custom-addendum.pdf');
    // Page 1, under Contract Period: the grace row.
    expect(pdfText(pdf, { first: 1, last: 1 })).toMatch(/Grace Period: From 01 Jan 2028 .{0,60}To 31 Jan 2028/);
    const text = pdfText(pdf);
    // #503: a draft carries no contract number yet.
    expect(text).toContain('No. DRAFT');
    // The Lease Agreement schedule, section 2.
    expect(text).toContain('Grace period from 01 Jan 2028 to 31 Jan 2028');
    // The organisation's edited clause 1, and the edited grace clause as clause 54.
    expect(text).toContain(`1. ${CUSTOM_CLAUSE_EN}`);
    expect(text).toContain('54. TEST custom grace clause: the free period from 01 Jan 2028 to 31 Jan 2028 is for this contract only.');
    await pause(page, 1500);
});

// ── 07 #505: reset the addendum to default ──────────────────────────────────

test('07 contract addendum reset', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    await page.goto('/en/dashboard/settings?section=organisation');
    const box = page.getByTestId('contract-addendum-settings');
    await box.scrollIntoViewIfNeeded();
    await expect(box.getByTestId('addendum-state')).toHaveText('Edited for this organisation');
    await expect(box.getByTestId('addendum-en-1')).toHaveValue(CUSTOM_CLAUSE_EN);
    await pause(page, 1200);
    page.once('dialog', d => d.accept());
    await box.getByTestId('addendum-reset').scrollIntoViewIfNeeded();
    await box.getByTestId('addendum-reset').click();
    await expect(box.getByTestId('addendum-state')).toHaveText('Built-in text');
    await expect(box.getByTestId('addendum-en-1')).not.toHaveValue(CUSTOM_CLAUSE_EN);
    await box.getByTestId('addendum-en-1').scrollIntoViewIfNeeded();
    await pause(page, 1500);

    // The same contract re-printed: built-in clauses and the default grace clause.
    await page.goto(`/en/dashboard/leases/${graceLeaseId}`);
    await page.getByRole('tab', { name: 'Attachments' }).click();
    await pause(page);
    const pdf = await previewContractPdf(page, '07-grace-contract-default-addendum.pdf');
    const text = pdfText(pdf);
    expect(text).not.toContain('TEST custom clause one');
    expect(text).not.toContain('TEST custom grace clause');
    expect(text).toContain('54. The grace period from 01 Jan 2028 to 31 Jan 2028 applies to this contract only. Any renewal will be for a term of twelve (12) months without a grace period, unless agreed otherwise in writing.');
    await pause(page, 1500);
});

// ── 08 #503: numbered at posting; the signed copy carries the number ────────

test('08 contract number at posting', async ({ page }) => {
    await signIn(page, manifest.adminLogin);
    await page.goto(`/en/dashboard/leases/${graceLeaseId}`);
    await expect(page.getByTestId('lease-status')).toHaveText(/Draft/i);
    await expect(page.getByTestId('lease-contract-number')).toHaveCount(0);
    await pause(page, 1500);

    await page.getByTestId('lease-post').click();
    await expect(page.getByTestId('post-dry-run-ok')).toBeVisible();
    await pause(page, 1200);
    await page.getByTestId('post-lease-confirm').click();

    const badge = page.getByTestId('lease-contract-number');
    await expect(badge).toBeVisible({ timeout: 60_000 });
    await expect(page.getByTestId('lease-status')).not.toHaveText(/Draft/i);
    const label = (await badge.textContent()) ?? '';
    const number = label.match(/(\d+)\s*$/)?.[1];
    expect(number, `contract number in "${label}"`).toBeTruthy();
    await pause(page, 1500);

    // The signed copy saved at posting prints the number, not "—".
    await page.getByRole('tab', { name: 'Attachments' }).click();
    const signed = page.getByTestId('contract-doc-CONTRACT');
    await expect(signed).toBeVisible({ timeout: 60_000 });
    await pause(page, 1000);
    const [dl] = await Promise.all([
        page.waitForEvent('download'),
        signed.getByRole('button', { name: /Download/ }).click(),
    ]);
    const file = await saveDownload(dl, '08-signed-contract.pdf');
    const text = pdfText(file);
    expect(text).toMatch(new RegExp(`Contract No\\.\\s*:\\s*${number}\\b`));
    expect(text).not.toMatch(/Contract No\.\s*:\s*—/);
    await pause(page, 1500);
});
