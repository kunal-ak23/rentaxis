// Demo 66 (silent) — Tenant ledger in the PACT layout (plan A3): one tenant
// across two units in two buildings; posted entries with a running balance, then
// the List of PDCs (cheques in hand, by maturity date) and the total; columns
// shown and hidden. TEST-Khalid Rahman (A-201 and M-1502). Read-only.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const rows = (page) => page.getByTestId('grid-row');
const section = (page, name) => page.locator('tr[data-testid="grid-band-2"]').filter({ hasText: name }).first();

const scenes = [
  roleRouteScene('tenantAdmin', '/en/dashboard/finance/tenant-ledger', 'One ledger per tenant',
    'Pick the tenant: every unit and building they rent, in one statement.', {
      weight: 9,
      afterNavigation: async (page) => {
        await page.getByTestId('tl-filters').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 700);
        await page.getByTestId('tl-renter-filter').click();
        await page.getByRole('listbox').getByRole('option').filter({ hasText: 'TEST-Khalid Rahman' }).first().click();
        await pace(page, 500);
        await page.getByRole('button', { name: 'Apply', exact: true }).click();
        await section(page, 'Posted').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await expectText(page.locator('main'), 'Tenant Name : TEST-Khalid Rahman', 'Tenant band');
      },
    }),
  stepScene('Posted entries, running balance', 'Contract, receipts and their cheque details, for A-201 and M-1502 together.',
    async (page) => {
      await expectText(page.locator('main table'), 'A-201', 'First unit');
      await expectText(page.locator('main table'), 'M-1502', 'Second unit');
      await page.mouse.wheel(0, 380);
      await pace(page, 700);
      await pointAt(rows(page).filter({ hasText: 'A-201' }).first());
      await pace(page, 900);
      await pointAt(rows(page).filter({ hasText: 'M-1502' }).first());
      await pace(page, 900);
      await pointAt(rows(page).filter({ hasText: 'CASH' }).first());
      await pace(page, 900);
      await pointAt(page.locator('main table').getByText('Sub Total', { exact: true }).first());
    }, { weight: 12 }),
  stepScene('List of PDCs', 'Cheques in hand, by maturity date, with their subtotal; then balance plus PDCs.',
    async (page) => {
      const pdcs = section(page, 'List of PDCs');
      await pdcs.scrollIntoViewIfNeeded();
      await page.mouse.wheel(0, 200);
      await expectText(page.locator('main table'), '620104', 'Last PDC in hand');
      await pace(page, 700);
      await pointAt(pdcs);
      await pace(page, 900);
      await pointAt(rows(page).filter({ hasText: '620104' }).first());
      await pace(page, 900);
      await pointAt(page.locator('main table').getByText('Total (balance + PDCs)').first());
    }, { weight: 10 }),
  stepScene('Show and hide columns', 'Columns: untick what you do not need; the choice is remembered.',
    async (page) => {
      await page.mouse.wheel(0, -2000);
      await pace(page, 500);
      await page.getByTestId('column-picker').click();
      await page.getByTestId('column-picker-panel').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 600);
      await page.getByTestId('column-toggle-payeeBank').click();
      await pace(page, 400);
      await page.getByTestId('column-toggle-clearedDate').click();
      await pace(page, 400);
      await page.getByTestId('column-toggle-postedBy').click();
      const head = page.locator('main table thead');
      for (const gone of ['Payee Bank', 'Cleared Date', 'Posted By']) {
        await head.getByText(gone, { exact: false }).waitFor({ state: 'detached', timeout: navTimeoutMs }).catch(async () => {
          if (await head.getByText(gone, { exact: false }).isVisible()) throw new Error(`Column ${gone} is still shown.`);
        });
      }
      await page.keyboard.press('Escape');
      await restPointer(page, 1100, 650);
      await pace(page, 1500);
    }, { weight: 9 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
