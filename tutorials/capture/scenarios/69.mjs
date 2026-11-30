// Demo 69 (silent) — General Ledger report (plan A8): search accounts and
// "Select all matches" (every Advance Rent account across buildings), several
// properties, a unit filter, the column picker and the Excel export. Read-only.
import fs from 'node:fs';
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const apply = (page) => page.getByRole('button', { name: 'Apply', exact: true }).click();

const scenes = [
  roleRouteScene('tenantAdmin', '/en/dashboard/finance/general-ledger', 'Several properties',
    'Tick the properties to report on. Ticking every one reads as All properties.', {
      weight: 8,
      afterNavigation: async (page) => {
        await page.getByTestId('ledger-account-search').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 600);
        await page.getByTestId('ledger-property-filter').click();
        await page.getByTestId('ledger-property-panel').waitFor({ state: 'visible', timeout: navTimeoutMs });
        const options = page.locator('[data-testid^="ledger-property-option-"]');
        await options.nth(0).click();
        await pace(page, 500);
        await options.nth(1).click();
        await pace(page, 600);
        await page.keyboard.press('Escape');
      },
    }),
  stepScene('Search accounts, select all matches',
    'Type "advance rent": one click picks the Advance Rent account of every building.',
    async (page) => {
      const search = page.getByTestId('ledger-account-search');
      await search.click();
      await search.pressSequentially('advance rent', { delay: 60 });
      await page.getByTestId('ledger-select-all-matches').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 900);
      await page.getByTestId('ledger-select-all-matches').click();
      await expectText(page.getByTestId('ledger-accounts-picked'), '2 of 100', 'Accounts picked');
      await pace(page, 500);
      await pointAt(page.getByTestId('ledger-accounts-picked'));
      await apply(page);
      await page.locator('[data-testid^="ledger-subtotal-"]').first().waitFor({ state: 'visible', timeout: navTimeoutMs });
      await expectText(page.locator('main'), 'Advance Rent - Oasis Crest Marina Heights', 'Second building\'s account');
      await page.mouse.wheel(0, 400);
      await pace(page, 700);
      await pointAt(page.locator('[data-testid^="ledger-bf-"]').first());
      await pace(page, 900);
      await pointAt(page.locator('[data-testid^="ledger-subtotal-"]').last());
    }, { weight: 14 }),
  stepScene('One unit', 'Tick one property and pick a unit: the report narrows to that unit.',
    async (page) => {
      await page.mouse.wheel(0, -2000);
      await page.getByTestId('ledger-property-filter').click();
      await page.getByTestId('ledger-property-panel').waitFor({ state: 'visible', timeout: navTimeoutMs });
      // Both ticked reads as "All properties"; tick the Residence Tower alone.
      const tower = page.getByTestId('ledger-property-panel').locator('label').filter({ hasText: 'Residence' })
        .locator('[data-testid^="ledger-property-option-"]');
      await tower.click();
      await expectText(page.getByTestId('ledger-property-filter'), 'Residence', 'Property filter');
      await page.keyboard.press('Escape');
      await pace(page, 500);
      await page.getByTestId('ledger-unit-filter').click();
      await page.getByRole('listbox').getByRole('option').filter({ hasText: 'A-201' }).first().click();
      await pace(page, 500);
      await apply(page);
      const table = page.locator('main table').first();
      await page.waitForFunction(() => {
        const body = document.querySelector('main table tbody');
        return body && body.innerText.includes('A-201') && !/\bA-10[123]\b/.test(body.innerText);
      }, null, { timeout: navTimeoutMs });
      await pace(page, 600);
      await pointAt(table.getByText('A-201').first());
    }, { weight: 10 }),
  stepScene('Columns and Excel', 'Hide the columns you do not need; Excel (PACT layout) exports what is shown.',
    async (page) => {
      await page.getByTestId('column-picker').click();
      await page.getByTestId('column-picker-panel').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await page.getByTestId('column-toggle-tower').click();
      await pace(page, 400);
      await page.getByTestId('column-toggle-narration').click();
      await pace(page, 500);
      await page.keyboard.press('Escape');
      await page.getByTestId('report-export').click();
      const item = page.getByRole('menuitem', { name: /Excel/ });
      await item.waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 600);
      const [download] = await Promise.all([page.waitForEvent('download', { timeout: navTimeoutMs }), item.click()]);
      const file = await download.path();
      const head = fs.readFileSync(file).subarray(0, 2).toString();
      if (head !== 'PK' || !/\.xlsx$/i.test(download.suggestedFilename())) throw new Error(`Export is not an xlsx: ${download.suggestedFilename()}`);
      console.log(`xlsx=${download.suggestedFilename()} bytes=${fs.statSync(file).size}`);
      await restPointer(page, 1100, 650);
      await pace(page, 1200);
    }, { weight: 9 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
