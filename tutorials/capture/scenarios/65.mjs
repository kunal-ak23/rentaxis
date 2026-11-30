// Demo 65 (silent) — Cheque register, part 3 (plan A4): replace a bounced cheque
// with two cheques, then cancel a cheque the tenant will pay another way.
// State after demo 64: Mariam's October cheque 630205 bounced. Snapshot pre65.
import { navTimeoutMs, seed } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const MARIAM_LEASE = seed.demo?.mariamLease;
const regRows = (page) => page.locator('[data-testid^="cheque-row-"]:not([data-testid*="-action-"]):not([data-testid*="-amount-"])');
const regRow = (page, no) => regRows(page).filter({ hasText: no }).first();
const status = (row) => row.locator('[data-testid^="cheque-status-"]');
const waitStatus = (row, text) => status(row).filter({ hasText: new RegExp(text, 'i') }).first()
  .waitFor({ state: 'visible', timeout: navTimeoutMs });
const dubai = (days = 0) => new Date(Date.now() + days * 864e5).toLocaleDateString('en-CA', { timeZone: 'Asia/Dubai' });

async function replaceRow(page, i, { number, date, amount, narration }) {
  await page.getByTestId(`replace-row-${i}-number`).fill(number);
  await page.getByTestId(`replace-row-${i}-date`).fill(date);
  await page.getByTestId(`replace-row-${i}-bank`).fill('Mashreq');
  await page.getByTestId(`replace-row-${i}-amount`).fill(String(amount));
  await page.getByTestId(`replace-row-${i}-narration`).fill(narration);
}

const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/collections?tab=all&contractId=${MARIAM_LEASE}&status=BOUNCED`, 'A bounced cheque',
    'October\'s cheque came back. The tenant brings two cheques for the 7,000.', {
      weight: 8,
      afterNavigation: async (page) => {
        const row = regRow(page, '630205');
        await row.waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 800);
        await pointAt(status(row));
        await pace(page, 800);
        await row.locator('[data-testid^="cheque-row-action-replace-"]').click();
        await page.getByTestId('replace-row-0').waitFor({ state: 'visible', timeout: navTimeoutMs });
      },
    }),
  stepScene('Replace with two cheques', 'Add a row per cheque; the running total must not exceed the bounced amount.',
    async (page) => {
      await replaceRow(page, 0, { number: '630405', date: dubai(0), amount: 4000, narration: 'Rent - month 5 (replacement 1 of 2)' });
      await pace(page, 500);
      await page.getByTestId('replace-add-row').click();
      await replaceRow(page, 1, { number: '630406', date: dubai(15), amount: 3000, narration: 'Rent - month 5 (replacement 2 of 2)' });
      await pace(page, 500);
      await pointAt(page.getByTestId('replace-residual'));
      await pace(page, 1200);
      await page.getByTestId('replace-confirm').click();
      await page.getByTestId('replace-confirm').waitFor({ state: 'detached', timeout: navTimeoutMs });
      // Straight to the contract's whole register: the Bounced filter is empty now,
      // and an empty table is not worth the seconds left in this scene.
      await page.goto(`/en/dashboard/collections?tab=all&contractId=${MARIAM_LEASE}`);
      await regRow(page, '630405').waitFor({ state: 'visible', timeout: navTimeoutMs });
    }, { weight: 16 }),
  stepScene('The replacements are registered',
    'The bounced cheque is marked Replaced; the two new cheques wait for their dates.',
      async (page) => {
        await waitStatus(regRow(page, '630205'), 'replaced');
        await waitStatus(regRow(page, '630405'), 'registered');
        await waitStatus(regRow(page, '630406'), 'registered');
        await page.mouse.wheel(0, 600);
        await restPointer(page, 1100, 600);
        await pace(page, 600);
        await pointAt(status(regRow(page, '630205')));
        await pace(page, 800);
        await pointAt(regRow(page, '630405'));
        await pace(page, 800);
        await pointAt(regRow(page, '630406'));
      }, { weight: 9 }),
  stepScene('Cancel a cheque', 'May\'s cheque will be paid by transfer instead: cancel it with a reason.',
    async (page) => {
      const row = regRow(page, '630212');
      await row.scrollIntoViewIfNeeded();
      await row.locator('[data-testid^="cheque-row-action-cancel-"]').click();
      await page.getByTestId('cheque-action-date').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await page.locator('#cheque-action-notes').pressSequentially('Tenant will pay May by bank transfer', { delay: 20 });
      await pace(page, 600);
      await page.getByTestId('cheque-cancel-confirm').click();
      await waitStatus(regRow(page, '630212'), 'cancelled');
      await pace(page, 500);
      await pointAt(status(regRow(page, '630212')));
    }, { weight: 10 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
