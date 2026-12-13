// Demo 64 (silent) — Cheque register, part 2 (plan A4): Withdraw a deposited
// cheque (bank pull-out), Replace it from the contract's Cheques tab before it is
// banked again, bank the replacement, and Withdraw a batch.
// State after demo 63: Mariam's November and December cheques and Khalid's
// December cheque are at the bank. Snapshot pre64.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';
import { seed } from '../lib/context.mjs';

const MARIAM_LEASE = seed.demo?.mariamLease;
const regRows = (page) => page.locator('[data-testid^="cheque-row-"]:not([data-testid*="-action-"]):not([data-testid*="-amount-"])');
const regRow = (page, no) => regRows(page).filter({ hasText: no }).first();
const status = (row) => row.locator('[data-testid^="cheque-status-"]');
const waitStatus = (row, text) => status(row).filter({ hasText: new RegExp(text, 'i') }).first()
  .waitFor({ state: 'visible', timeout: navTimeoutMs });
const todayIso = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Dubai' });

const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/collections?tab=all&contractId=${MARIAM_LEASE}&status=DEPOSITED`, 'Withdraw from the bank',
    'The tenant asks to pull November\'s cheque back before it is presented. Withdraw returns it to the safe; no journal.', {
      weight: 12,
      afterNavigation: async (page) => {
        const row = regRow(page, '630206');
        await row.waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 700);
        await row.locator('[data-testid^="cheque-row-action-withdraw-"]').click();
        await page.getByTestId('cheque-action-date').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await page.locator('#cheque-action-notes').pressSequentially('Tenant will give a new cheque', { delay: 25 });
        await pace(page, 600);
        await page.getByTestId('cheque-withdraw-confirm').click();
        await row.waitFor({ state: 'detached', timeout: navTimeoutMs });
        await page.getByTestId('cheque-status-filter').selectOption('');
        await page.getByTestId('cheque-filter-apply').click();
        await waitStatus(regRow(page, '630206'), 'registered');
        await page.mouse.wheel(0, 450);
        await pace(page, 600);
        await pointAt(status(regRow(page, '630206')));
      },
    }),
  roleRouteScene('tenantAdmin', `/en/dashboard/leases/${MARIAM_LEASE}?tab=payments`, 'Replace before it is banked',
    'From the contract\'s Cheques tab: the new cheque must be for the same amount.', {
      weight: 14,
      afterNavigation: async (page) => {
        const row = page.getByTestId('cheque-row-6');
        await expectText(row, '630206', 'November row');
        await row.scrollIntoViewIfNeeded();
        await pace(page, 600);
        await page.getByTestId('cheque-action-replace-6').click();
        const number = page.getByTestId('cheque-detail-number');
        await number.waitFor({ state: 'visible', timeout: navTimeoutMs });
        await number.fill('');
        await number.pressSequentially('630306', { delay: 40 });
        await page.locator('#cheque-detail-date').fill(todayIso());
        await page.locator('#cheque-detail-bank').fill('Mashreq');
        await page.locator('#cheque-action-notes').pressSequentially('Rent - month 6 (replacement)', { delay: 20 });
        await pace(page, 500);
        await pointAt(page.locator('#cheque-detail-amount'));
        await pace(page, 600);
        await page.getByTestId('cheque-replace-confirm').click();
        await page.getByTestId('cheque-replace-confirm').waitFor({ state: 'detached', timeout: navTimeoutMs });
        const grid = page.getByTestId('cheque-grid');
        await grid.getByText('630306').first().waitFor({ state: 'visible', timeout: navTimeoutMs });
        await expectText(page.getByTestId('cheque-row-6'), 'Replaced', 'November after replacing');
        await pace(page, 600);
        await pointAt(page.getByTestId('cheque-row-6'));
        await pace(page, 900);
        await pointAt(grid.getByText('630306').first());
      },
    }),
  roleRouteScene('tenantAdmin', '/en/dashboard/collections?tab=deposit', 'Bank the replacement',
    'The replacement is dated today, so it is ready to deposit.', {
      weight: 9,
      afterNavigation: async (page) => {
        const row = page.getByRole('row').filter({ hasText: '630306' });
        await row.waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 500);
        await row.locator('[data-testid^="collection-select-"]').check();
        await page.getByTestId('collection-deposit-selected').click();
        await page.getByTestId('deposit-batch-total').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await pace(page, 700);
        await page.getByTestId('deposit-batch-confirm').click();
        await row.waitFor({ state: 'detached', timeout: navTimeoutMs });
      },
    }),
  roleRouteScene('tenantAdmin', '/en/dashboard/collections?tab=all&status=DEPOSITED', 'Withdraw a batch',
    'With the Deposited filter, tick several cheques and withdraw them together.', {
      weight: 13,
      afterNavigation: async (page) => {
        for (const no of ['630207', '610102']) {
          const row = regRow(page, no);
          await row.waitFor({ state: 'visible', timeout: navTimeoutMs });
          await row.locator('[data-testid^="clear-batch-select-"]').check();
          await pace(page, 300);
        }
        await expectText(page.getByTestId('clear-batch-selected-total'), '27,000.00', 'Selected total');
        await restPointer(page, 1100, 600);
        await pace(page, 500);
        await page.getByTestId('withdraw-batch-open').click();
        await page.getByTestId('withdraw-batch-date').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await page.getByTestId('withdraw-batch-reason').pressSequentially('Recalled from the bank', { delay: 25 });
        await pace(page, 600);
        await page.getByTestId('withdraw-batch-confirm').click();
        await regRow(page, '630207').waitFor({ state: 'detached', timeout: navTimeoutMs });
        await regRow(page, '630306').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await pace(page, 500);
        await pointAt(regRow(page, '630306'));
      },
    }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
