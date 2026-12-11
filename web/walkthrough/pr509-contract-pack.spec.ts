import { test, expect, type Page, type Download } from '@playwright/test';
import { execFileSync } from 'node:child_process';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

/**
 * PR #509 walkthrough: the contract pack.
 *
 *   01 A Company Admin downloads the pack for a NEW contract and for a RENEWAL
 *      (a six-month extension), and the forms carry the contract's own figures.
 *   02 A Property Manager is not offered the pack, and the API refuses it.
 *   03 A renter's contract from the portal states NEW and the unit type.
 *   04 A renewed renter's contract from the portal states RENEWAL and the unit type.
 *   05 The renewal of that renewal (a draft) prints the deposit actually held: the
 *      22,000 carried twice, though neither renewal has a deposit line of its own.
 *
 * Runs against the local recording stack seeded by tutorials/recording-stack.sh
 * (WT_SEED_MANIFEST). Logins come from that gitignored manifest; the one login
 * this spec creates gets a random password held in memory only.
 */

const BACKEND = process.env.WT_BACKEND_URL || 'http://localhost:8087';
const MANIFEST = process.env.WT_SEED_MANIFEST || '';
const TAKES = path.join(__dirname, 'takes', 'pr509-contract-pack');
const PAYEE = 'Oasis Crest Properties L.L.C.';
const SUFFIX = Date.now().toString(36);

type Session = { token: string; tenantId: string | null };
type Lease = {
    id: string; unitId: string; renterId: string; status: string;
    contractNumber: number | null; renewedFromLeaseId: string | null;
};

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

/** Grid, cheque numbers, post: the lease goes on the books with a contract number. */
async function gridAndPost(s: Session, id: string, installments: number, firstDue: string, firstNumber: string) {
    await api(s, 'POST', `/api/v1/leases/${id}/cheques/generate`,
        { installments, firstDueDate: firstDue, payeeBank: 'Emirates NBD', foldDepositsAndFeesIntoFirst: true });
    await api(s, 'POST', `/api/v1/leases/${id}/cheques/numbers`, { startingNumber: firstNumber });
    // Accounts approval (client answer #2): submit, then the post is the approval.
    await api(s, 'POST', `/api/v1/leases/${id}/accounts/submit`, {});
    await api(s, 'POST', `/api/v1/leases/${id}/post`);
}

type Fx = {
    admin: { email: string; password: string };
    manager: { email: string; password: string };
    ahmed: { email: string; password: string };
    newRenter: { email: string; password: string; name: string };
    newLease: Lease; renewal: Lease; chain: Lease;
};
let fx: Fx;

test.describe.configure({ mode: 'serial' });

test.beforeAll(async () => {
    expect(MANIFEST, 'WT_SEED_MANIFEST must point at the seed manifest').not.toBe('');
    const m = JSON.parse(fs.readFileSync(MANIFEST, 'utf8'));
    const admin = m.adminLogin as { email: string; password: string };
    const manager = (m.operatorLogins as { role: string; email: string; password: string }[])
        .find(o => o.role === 'PROPERTY_MANAGER')!;
    const ahmed = (m.renterLogins as { name: string; email: string; password: string }[])
        .find(r => r.name === 'Ahmed Hassan')!;
    const s = await login(admin.email, admin.password);

    // Settings › Organisation › payee names: the checklist's "Cheques payable to".
    await api(s, 'PUT', '/api/v1/settings/org/payee-check', { enabled: false, validNames: [PAYEE] });

    // An "Additional Parking" charge, so the parking split has both halves.
    const types = await api<{ code: string }[]>(s, 'GET', '/api/v1/finance/charge-types');
    if (!types.some(t => t.code === 'ADDITIONAL_PARKING')) {
        await api(s, 'POST', '/api/v1/finance/charge-types', {
            code: 'ADDITIONAL_PARKING', nameEn: 'Additional Parking Fee', nameAr: 'رسوم موقف إضافي',
            role: 'PARKING_INCOME', behaviour: 'FEE', vatApplicableDefault: false, active: true, displayOrder: 65,
        });
    }

    let leases = await api<Lease[]>(s, 'GET', '/api/v1/leases');

    // RENEWAL: Ahmed's 2026 contract (A-101, 2 Bedrooms + Hall, 85,000 for the year)
    // renewed as a six-month extension at 45,000 for the term.
    const ahmedLease = leases.find(l => l.id === m.leases.ahmed)!;
    let renewal = leases.find(l => l.renewedFromLeaseId === ahmedLease.id);
    if (!renewal) {
        renewal = await api<Lease>(s, 'POST', `/api/v1/leases/${ahmedLease.id}/renew`, {
            contractDate: '2026-12-06', startDate: '2027-01-01', endDate: '2027-06-30', carryDepositForward: true,
            rentChange: { mode: 'AMOUNT', newRentAmount: 45000 },
        });
        await gridAndPost(s, renewal.id, 2, '2027-01-01', '610001');
    }

    // NEW: a first letting of A-201 (also 2 Bedrooms + Hall) to a TEST renter with
    // a portal login, parking split into the base fee and an additional bay.
    const newName = `TEST-Layla Haddad ${SUFFIX}`;
    const newPassword = `Wt-${crypto.randomBytes(9).toString('base64url')}1!`;
    let newLease = leases.find(l => l.unitId === m.units.a201 && l.status === 'ACTIVE');
    let newRenter: Fx['newRenter'];
    if (!newLease) {
        const email = `test-layla-${SUFFIX}@example.invalid`;
        const phone = `+97155${String(Math.floor(Math.random() * 1e7)).padStart(7, '0')}`;
        const r = await api<{ id: string; userId: string }>(s, 'POST', '/api/v1/renters', {
            nameEn: newName, nameAr: newName, email, phone, primaryLanguage: 'EN', createPortalAccount: true,
        });
        await api(s, 'PUT', `/api/admin/users/${r.userId}`,
            { email, password: newPassword, name: newName, role: 'RENTER', tenantId: s.tenantId, phoneNumber: phone });
        const created = await api<Lease>(s, 'POST', '/api/v1/leases', {
            unitId: m.units.a201, renterId: r.id,
            startDate: '2027-01-01', endDate: '2027-12-31', agreementDate: '2026-12-06', contractDate: '2026-12-06',
            gracePeriodDays: 5, paymentTerms: 4, paymentMethod: 'CHEQUE', depositPaymentMethod: 'CHEQUE',
            rentVatApplicable: false,
            lines: [line('RENT', 90000), line('SECURITY_DEPOSIT', 9000), line('ADMIN_FEE', 1050, 'Contract administration'),
                line('PARKING_FEE', 2500, 'Parking bay'), line('ADDITIONAL_PARKING', 1500, 'Second bay')],
        });
        await gridAndPost(s, created.id, 4, '2027-01-01', '620001');
        newRenter = { email, password: newPassword, name: newName };
    } else {
        const renter = await api<{ nameEn: string; email: string; userId: string; phone: string }>(
            s, 'GET', `/api/v1/renters/${newLease.renterId}`);
        await api(s, 'PUT', `/api/admin/users/${renter.userId}`, {
            email: renter.email, password: newPassword, name: renter.nameEn, role: 'RENTER',
            tenantId: s.tenantId, phoneNumber: renter.phone,
        });
        newRenter = { email: renter.email, password: newPassword, name: renter.nameEn };
    }

    leases = await api<Lease[]>(s, 'GET', '/api/v1/leases');
    newLease = leases.find(l => l.unitId === m.units.a201 && l.status === 'ACTIVE')!;
    renewal = leases.find(l => l.renewedFromLeaseId === ahmedLease.id)!;
    expect(newLease.contractNumber).toBeTruthy();
    expect(renewal.status).toBe('ACTIVE');
    expect(renewal.contractNumber).toBeTruthy();

    // RENEWAL OF A RENEWAL: the extension renewed again for Jul–Dec 2027 at 46,000,
    // carrying the deposit forward a second time. Left a draft.
    let chain = leases.find(l => l.renewedFromLeaseId === renewal!.id);
    if (!chain) {
        // The extension was posted a moment ago; work after its post can still hold the row
        // (NOWAIT), which the API answers "Please try again". So it does, briefly.
        for (let attempt = 1; !chain; attempt++) {
            try {
                chain = await api<Lease>(s, 'POST', `/api/v1/leases/${renewal.id}/renew`, {
                    contractDate: '2026-12-06', startDate: '2027-07-01', endDate: '2027-12-31', carryDepositForward: true,
                    rentChange: { mode: 'AMOUNT', newRentAmount: 46000 },
                });
            } catch (e) {
                if (attempt >= 15 || !String(e).includes('Please try again')) throw e;
                await new Promise(r => setTimeout(r, 1000));
            }
        }
    }
    expect(chain.status).toBe('DRAFT');

    fs.mkdirSync(TAKES, { recursive: true });
    fx = { admin, manager, ahmed, newRenter, newLease, renewal, chain };
});

const pause = (page: Page, ms = 900) => page.waitForTimeout(ms);

async function uiLogin(page: Page, email: string, password: string) {
    await page.goto('/en/auth/login');
    await page.locator('input[type="email"]').pressSequentially(email, { delay: 25 });
    await page.locator('input[type="password"]').fill(password);
    await pause(page, 500);
    await page.locator('input[type="password"]').press('Enter');
    await page.waitForURL(/\/dashboard/, { timeout: 60_000 });
    await pause(page);
}

/** Leases list → search → open the contract's row → (General tab check) → Documents tab. */
async function openContract(page: Page, search: string, rowText: RegExp, onGeneral?: (page: Page) => Promise<void>) {
    await page.goto('/en/dashboard/leases');
    const box = page.getByTestId('lease-search');
    await expect(box).toBeVisible();
    await box.pressSequentially(search, { delay: 40 });
    await pause(page, 1200);
    const row = page.locator('tbody tr, [data-testid^="lease-card"]').filter({ hasText: rowText }).first();
    await expect(row).toBeVisible();
    await row.click();
    await expect(page.getByTestId('lease-tab-documents')).toBeVisible({ timeout: 60_000 });
    await pause(page);
    if (onGeneral) await onGeneral(page);
    await page.getByTestId('lease-tab-documents').click();
    await pause(page);
}

const collapse = (s: string) => s.replace(/ /g, ' ').replace(/[ \t]+/g, ' ');
const norm = (s: string) => s.replace(/ /g, ' ').replace(/\s+/g, ' ');

/** The PDF's text page by page, layout kept so a table row stays on one line. */
function pdfPages(file: string): string[] {
    return execFileSync('pdftotext', ['-layout', file, '-'], { encoding: 'utf8' }).split('\f').map(collapse);
}

function pageWith(pages: string[], marker: string): string {
    const p = pages.find(x => x.includes(marker));
    expect(p, `a page with "${marker}"`).toBeTruthy();
    return p!;
}

/**
 * The text line of a page that holds `label`, with the lines either side: a cell
 * that wraps onto two lines is centred on its row, so its value can sit a line
 * above or below the label.
 */
function rowOf(pageText: string, label: string): string {
    const lines = pageText.split('\n');
    const i = lines.findIndex(x => x.includes(label));
    expect(i, `a line with "${label}"`).toBeGreaterThanOrEqual(0);
    return lines.slice(Math.max(0, i - 1), i + 2).map(x => x.trim()).join(' | ');
}

/**
 * Show PDF pages in the browser so the take records them: an overview of every
 * page, then the named pages large enough to read, scrolled through slowly.
 */
async function showPdf(page: Page, file: string, title: string, focus: number[]) {
    const dir = fs.mkdtempSync(path.join(TAKES, 'render-'));
    execFileSync('pdftoppm', ['-r', '28', '-png', file, path.join(dir, 'thumb')]);
    for (const n of focus) execFileSync('pdftoppm', ['-r', '110', '-png', '-f', String(n), '-l', String(n), file, path.join(dir, `big-${n}`)]);
    const img = (f: string) => `data:image/png;base64,${fs.readFileSync(path.join(dir, f)).toString('base64')}`;
    const thumbs = fs.readdirSync(dir).filter(f => f.startsWith('thumb')).sort();
    const bigs = focus.map(n => fs.readdirSync(dir).find(f => f.startsWith(`big-${n}-`))!);
    await page.setContent(`<!doctype html><html><body style="margin:0;background:#2b2b2b;font-family:sans-serif;color:#fff">
        <div style="padding:16px 24px;font-size:20px"><b>${path.basename(file)}</b> &middot; ${title} &middot; ${thumbs.length} pages</div>
        <div id="thumbs" style="display:flex;flex-wrap:wrap;gap:10px;padding:0 24px 24px">${thumbs.map((t, i) =>
            `<figure style="margin:0;text-align:center"><img src="${img(t)}" style="height:300px;background:#fff"/><figcaption>p${i + 1}</figcaption></figure>`).join('')}</div>
        ${bigs.map((b, i) => `<div id="p${focus[i]}" style="padding:24px;text-align:center"><div style="margin-bottom:8px">page ${focus[i]}</div>
            <img src="${img(b)}" style="width:1000px;background:#fff"/></div>`).join('')}
        </body></html>`);
    await expect(page.locator('#thumbs img')).toHaveCount(thumbs.length);
    await pause(page, 2500);
    for (const n of focus) {
        await page.locator(`#p${n}`).scrollIntoViewIfNeeded();
        await page.evaluate(id => document.getElementById(id)!.scrollIntoView({ block: 'start' }), `p${n}`);
        await pause(page, 2500);
        for (let i = 0; i < 3; i++) { await page.mouse.wheel(0, 380); await pause(page, 1300); }
    }
}

async function downloadPack(page: Page): Promise<{ download: Download; disposition: string }> {
    const button = page.getByTestId('download-contract-pack');
    await expect(button).toBeVisible();
    await expect(button).toContainText('Download all (contract pack)');
    await button.hover();
    await pause(page);
    const [response, download] = await Promise.all([
        page.waitForResponse(r => r.url().includes('/contract-pack')),
        page.waitForEvent('download'),
        button.click(),
    ]);
    expect(response.status()).toBe(200);
    expect(response.headers()['content-type']).toContain('application/pdf');
    return { download, disposition: response.headers()['content-disposition'] ?? '' };
}

const money = (n: number) => n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 });

test('01 admin downloads the contract pack for a NEW and a RENEWAL contract', async ({ page }) => {
    await uiLogin(page, fx.admin.email, fx.admin.password);

    // ── NEW: A-201, first letting ──
    await openContract(page, 'TEST-Layla', /TEST-Layla/);
    // The Attachments tab's "Contract No." heading carries the number.
    await expect(page.getByTestId('lease-documents-contract-heading'))
        .toHaveText(new RegExp(`Contract No\\.\\s*${fx.newLease.contractNumber}$`, 'i'));
    const n = await downloadPack(page);
    const newName = `contract-pack-${fx.newLease.contractNumber}.pdf`;
    expect(n.disposition).toContain(`filename="${newName}"`);
    expect(n.download.suggestedFilename(), 'file name from Content-Disposition').toBe(newName);
    const newFile = path.join(TAKES, newName);
    await n.download.saveAs(newFile);
    await pause(page);

    const np = pdfPages(newFile);
    const all = np.join('\n');
    expect(all.indexOf('TENANCY CONTRACT')).toBeLessThan(all.indexOf('NEW LEASE RENT APPROVAL FORM'));
    expect(all.indexOf('NEW LEASE RENT APPROVAL FORM')).toBeLessThan(all.indexOf('LEASE CONTRACT PREPARATION CHECKLIST'));
    expect(all).not.toContain('TENANT LEASE RENEWAL APPROVAL FORM');
    const lease = pageWith(np, 'Contract Type :');
    expect(norm(lease)).toContain('Contract Type : NEW');
    expect(norm(lease)).toContain('Unit Type : 2 Bedrooms + Hall');
    const form = pageWith(np, 'NEW LEASE RENT APPROVAL FORM');
    expect(rowOf(form, 'Offered rent (this contract)')).toContain('90,000.00');
    // The only other live 2-bedroom contract in the building: A-101's renewal,
    // 45,000 for 181 days = 90,745.86 a year (the contract rent line, annualised).
    expect(rowOf(form, 'Average rent - same type flat')).toContain('90,745.86');
    expect(rowOf(form, 'Professional Fee Waiver')).toContain('1,050.00');
    expect(rowOf(form, 'Additional Parking Fee')).toContain('1,500.00');
    expect(rowOf(form, 'GYM')).toMatch(/GYM Yes/);
    expect(rowOf(form, 'Parking facility')).toMatch(/Parking facility Yes \(\d+ bays?\)/);
    const list = pageWith(np, 'LEASE CONTRACT PREPARATION CHECKLIST');
    expect(rowOf(list, 'Contract Type:')).toMatch(/X\s*New/);
    expect(rowOf(list, 'Annual Rent: AED')).toContain('90,000.00');
    const parking = rowOf(list, 'Additional Parking Fee: AED');
    expect(parking).toMatch(/(^| )Parking Fee: AED 2,500\.00/);
    expect(parking).toContain('Additional Parking Fee: AED 1,500.00');
    expect(norm(list)).toContain(`Cheques payable to ${PAYEE}`);
    const newIdx = (marker: string) => np.findIndex(p => p.includes(marker)) + 1;
    await showPdf(page, newFile, 'NEW contract pack',
        [newIdx('Contract Type :'), newIdx('NEW LEASE RENT APPROVAL FORM'), newIdx('LEASE CONTRACT PREPARATION CHECKLIST')]);

    // ── RENEWAL: A-101, six-month extension ──
    // The General tab states the extension's rent change between annual rents, never -47%.
    await openContract(page, 'Ahmed', /Ahmed Hassan[\s\S]*Active|Active[\s\S]*Ahmed Hassan/, async p => {
        const note = p.getByTestId('lease-renewal-revised');
        await note.scrollIntoViewIfNeeded();
        await expect(note).toHaveText('Annual rent revised from 85,000.00 to 90,745.86 (+6.76%)');
        await expect(note).not.toContainText('-');
        await note.hover();
        await pause(p, 2000);
    });
    await expect(page.getByTestId('lease-documents-contract-heading'))
        .toHaveText(new RegExp(`Contract No\\.\\s*${fx.renewal.contractNumber}$`, 'i'));
    const r = await downloadPack(page);
    const renName = `contract-pack-${fx.renewal.contractNumber}.pdf`;
    expect(r.disposition).toContain(`filename="${renName}"`);
    expect(r.download.suggestedFilename(), 'file name from Content-Disposition').toBe(renName);
    const renFile = path.join(TAKES, renName);
    await r.download.saveAs(renFile);
    await pause(page);

    const rp = pdfPages(renFile);
    const rall = rp.join('\n');
    expect(rall).toContain('TENANT LEASE RENEWAL APPROVAL FORM');
    expect(rall).not.toContain('NEW LEASE RENT APPROVAL FORM');
    expect(norm(pageWith(rp, 'Contract Type :'))).toContain('Contract Type : RENEWAL');
    expect(norm(rall)).toContain('Annual rent revised from AED 85,000.00 to AED 90,745.86 (+6.76%)');
    expect(rall, 'no negative rent change anywhere in the pack').not.toMatch(/\(-\d[\d.,]*%\)|-47/);
    const ren = pageWith(rp, 'TENANT LEASE RENEWAL APPROVAL FORM');
    const proposed = Math.round((45000 * 365 / 181) * 100) / 100;               // 90,745.86
    const increase = Math.round(((proposed - 85000) / 85000) * 10000) / 100;     // 6.76
    expect(rowOf(ren, 'Current Annual Rent (AED)')).toContain('85,000.00');
    expect(rowOf(ren, 'Proposed Annual Rent (AED)')).toContain(money(proposed));
    expect(rowOf(ren, 'Rent Increase')).toContain(`+${increase.toFixed(2)}%`);
    expect(rowOf(ren, 'Extension Period')).toMatch(/X\s*Yes/);
    // The period cell wraps, so its two halves sit on different layout lines.
    expect(norm(ren)).toMatch(/6 months \(01 Jan 2027 – 30 [\s\S]{0,80}Jun 2027\)/);
    expect(rowOf(ren, 'Extension Rent (AED)')).toContain('45,000.00');
    // Comparables: A-201's NEW contract, 90,000 for the year; A-101's own
    // predecessor is not one of them.
    expect(rowOf(ren, 'Average rent for same unit type')).toContain('90,000.00 (1)');
    expect(rowOf(ren, 'Maximum rent for same unit type')).toContain('90,000.00');
    expect(rowOf(ren, 'Minimum rent for same unit type')).toContain('90,000.00');
    const rlist = pageWith(rp, 'LEASE CONTRACT PREPARATION CHECKLIST');
    expect(rowOf(rlist, 'Contract Type:')).toMatch(/X\s*Renewal/);
    expect(rowOf(rlist, 'Previous Annual Rent: AED')).toContain('85,000.00');
    // Ahmed's 22,000 deposit was carried forward, not charged again.
    expect(rowOf(rlist, 'Security Deposit: AED')).toContain('22,000.00 (carried forward)');
    expect(norm(rlist)).toContain(`Cheques payable to ${PAYEE}`);
    const renIdx = (marker: string) => rp.findIndex(p => p.includes(marker)) + 1;
    await showPdf(page, renFile, 'RENEWAL (extension) contract pack',
        [renIdx('TENANT LEASE RENEWAL APPROVAL FORM'), renIdx('LEASE CONTRACT PREPARATION CHECKLIST')]);
});

test('02 a property manager is not offered the contract pack', async ({ page }) => {
    await uiLogin(page, fx.manager.email, fx.manager.password);
    await openContract(page, 'TEST-Layla', /TEST-Layla/);
    await expect(page.getByText('Contract Number').or(page.getByText(/contract/i)).first()).toBeVisible();
    await pause(page, 1500);
    await expect(page.getByTestId('download-contract-pack')).toHaveCount(0);
    await expect(page.getByText('Download all (contract pack)')).toHaveCount(0);
    const refused = await page.request.get(`/api/proxy/v1/leases/${fx.newLease.id}/contract-pack`);
    expect(refused.status()).toBe(403);
    // The refusal as the browser sees it, on screen for the take.
    await page.goto(`/api/proxy/v1/leases/${fx.newLease.id}/contract-pack`);
    await expect(page.locator('body')).toContainText(/403|Forbidden|denied|not allowed/i);
    await pause(page, 2500);
});

async function renterContract(page: Page, who: { email: string; password: string }, leaseId: string,
                              kind: 'NEW' | 'RENEWAL', label: string) {
    await uiLogin(page, who.email, who.password);
    await page.goto('/en/dashboard/renter-portal');
    const button = page.getByTestId(`download-contract-${leaseId}`);
    await expect(button).toBeVisible({ timeout: 60_000 });
    await button.scrollIntoViewIfNeeded();
    await button.hover();
    await pause(page);
    const [download] = await Promise.all([page.waitForEvent('download'), button.click()]);
    const file = path.join(TAKES, `renter-${kind.toLowerCase()}-${download.suggestedFilename()}`);
    await download.saveAs(file);
    const pages = pdfPages(file);
    const agreement = pageWith(pages, 'Contract Type :');
    expect(norm(agreement)).toContain(`Contract Type : ${kind}`);
    expect(norm(agreement)).toContain('Unit Type : 2 Bedrooms + Hall');
    if (kind === 'RENEWAL') {
        // The six-month extension's rent change, between annual rents (the approval form's figures).
        expect(norm(agreement)).toContain('Annual rent revised from AED 85,000.00 to AED 90,745.86 (+6.76%)');
        expect(pages.join('\n'), 'no negative rent change').not.toMatch(/\(-\d[\d.,]*%\)|-47/);
    }
    // The renter's copy is the contract only: none of the internal forms.
    expect(pages.join('\n')).not.toContain('APPROVAL FORM');
    expect(pages.join('\n')).not.toContain('PREPARATION CHECKLIST');
    await showPdf(page, file, label, [pages.findIndex(p => p.includes('Contract Type :')) + 1]);
}

test('03 renter portal: a first letting\'s contract states NEW and the unit type', async ({ page }) => {
    await renterContract(page, fx.newRenter, fx.newLease.id, 'NEW', 'renter portal contract (first letting)');
});

test('04 renter portal: a renewed contract states RENEWAL and the unit type', async ({ page }) => {
    await renterContract(page, fx.ahmed, fx.renewal.id, 'RENEWAL', 'renter portal contract (renewal)');
});

test('05 a renewal of a renewal prints the deposit actually held', async ({ page }) => {
    await uiLogin(page, fx.admin.email, fx.admin.password);
    await openContract(page, 'Ahmed', /Ahmed Hassan[\s\S]*Draft|Draft[\s\S]*Ahmed Hassan/i);
    // A draft has no contract number yet: the heading is the label alone.
    await expect(page.getByTestId('lease-documents-contract-heading')).toHaveText(/^\s*Contract No\.\s*$/i);
    const c = await downloadPack(page);
    expect(c.disposition).toContain('filename="contract-pack-DRAFT.pdf"');
    const file = path.join(TAKES, 'contract-pack-renewal-of-renewal-DRAFT.pdf');
    await c.download.saveAs(file);
    await pause(page);

    const pages = pdfPages(file);
    const all = pages.join('\n');
    expect(norm(pageWith(pages, 'Contract Type :'))).toContain('Contract Type : RENEWAL');
    // Six months after six months: both stated per year (46,000 for 184 days = 91,250.00).
    expect(norm(all)).toContain('Annual rent revised from AED 90,745.86 to AED 91,250.00 (+0.56%)');
    expect(all, 'no negative rent change anywhere in the pack').not.toMatch(/\(-\d[\d.,]*%\)/);
    const ren = pageWith(pages, 'TENANT LEASE RENEWAL APPROVAL FORM');
    expect(rowOf(ren, 'Current Annual Rent (AED)')).toContain('90,745.86');
    // The extension has no deposit line (it carried Ahmed's), so a line read gave 0.00; the ledger holds 22,000.
    expect(rowOf(ren, 'Security Deposit (AED)')).toContain('22,000.00');
    const list = pageWith(pages, 'LEASE CONTRACT PREPARATION CHECKLIST');
    expect(rowOf(list, 'Security Deposit: AED')).toContain('22,000.00 (carried forward)');
    expect(all).not.toMatch(/Security Deposit: AED 0\.00/);
    const idx = (marker: string) => pages.findIndex(p => p.includes(marker)) + 1;
    await showPdf(page, file, 'renewal of a renewal (draft) contract pack',
        [idx('TENANT LEASE RENEWAL APPROVAL FORM'), idx('LEASE CONTRACT PREPARATION CHECKLIST')]);
});
