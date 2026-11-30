// Demo 63 (silent) — Cheque register, part 1 (plan A4): contract filter, bank a
// batch, filter by deposited date, then Clear one and Bounce one.
// Oasis Crest, Company Admin. TEST-Mariam Saeed (A-202) has monthly cheques from
// June; September to December are matured and still in the safe; TEST-Khalid
// Rahman's December cheque on A-201 is due today. Banking cannot be undone:
// snapshot pre63.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
const todayIso = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Dubai' });
import { expectCount, expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const BANK = ['630204', '630205', '630206', '630207', '610102'];
const regRows = (page) => page.locator('[data-testid^="cheque-row-"]:not([data-testid*="-action-"]):not([data-testid*="-amount-"])');
const regRow = (page, no) => regRows(page).filter({ hasText: no }).first();
const status = (row) => row.locator('[data-testid^="cheque-status-"]');

async function pickContract(page, tenant) {
  await page.getByTestId('cheque-contract-filter').click();
  await page.getByRole('listbox').getByRole('option').filter({ hasText: tenant }).first().click();
}

async function waitStatus(row, text) {
  await status(row).filter({ hasText: new RegExp(text, 'i') }).first().waitFor({ state: 'visible', timeout: navTimeoutMs });
}

const scenes = [
  roleRouteScene('tenantAdmin', '/en/dashboard/collections?tab=all', 'The cheque register, one contract',
    'Filter by contract: every instrument of TEST-Mariam Saeed\'s contract on A-202.', {
      weight: 10,
      afterNavigation: async (page) => {
        await page.getByTestId('cheque-summary-tiles').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 1100, 600);
        await pace(page, 800);
        await pickContract(page, 'TEST-Mariam Saeed');
        await page.getByTestId('cheque-filter-apply').click();
        await regRow(page, '630212').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await expectCount(regRows(page), 13, 'rows on Mariam\'s contract');
        await pace(page, 600);
        await pointAt(regRow(page, '630204'));
        await pace(page, 900);
        await pointAt(status(regRow(page, '630204')));
      },
    }),
  stepScene('Bank a batch', 'To deposit lists matured cheques. Tick them, choose the deposit date, confirm.',
    async (page) => {
      await page.getByTestId('collections-pill-deposit').click();
      for (const no of BANK) {
        const row = page.getByRole('row').filter({ hasText: no });
        await row.waitFor({ state: 'visible', timeout: navTimeoutMs });
        await row.locator('[data-testid^="collection-select-"]').check();
        await pace(page, 250);
      }
      await expectText(page.getByTestId('collection-selected-total'), '48,000.00', 'Selected total');
      await pointAt(page.getByTestId('collection-selected-total'));
      await pace(page, 700);
      await page.getByTestId('collection-deposit-selected').click();
      await page.getByTestId('deposit-batch-total').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 900);
      await page.getByTestId('deposit-batch-confirm').click();
      await page.getByRole('row').filter({ hasText: '630204' }).waitFor({ state: 'detached', timeout: navTimeoutMs });
    }, { weight: 14 }),
  stepScene('Filter by deposited date', 'Status Deposited and deposited today: the batch just banked.',
    async (page) => {
      await page.getByTestId('collections-pill-all').click();
      await page.getByTestId('cheque-status-filter').selectOption('DEPOSITED');
      await page.getByTestId('cheque-deposited-from').fill(todayIso());
      await page.getByTestId('cheque-deposited-to').fill(todayIso());
      await pace(page, 500);
      await page.getByTestId('cheque-filter-apply').click();
      await regRow(page, '610102').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await expectCount(regRows(page), 5, 'cheques deposited today');
      await pace(page, 700);
      await pointAt(page.getByTestId('cheque-deposited-from'));
      await pace(page, 800);
      await pointAt(regRow(page, '610102'));
    }, { weight: 10 }),
  stepScene('Clear', 'A deposited cheque has three actions: Withdraw, Clear, Bounce. The bank confirmed September.',
    async (page) => {
      const row = regRow(page, '630204');
      await pointAt(row.locator('[data-testid^="cheque-row-action-withdraw-"]'));
      await pace(page, 500);
      await pointAt(row.locator('[data-testid^="cheque-row-action-bounce-"]'));
      await pace(page, 500);
      await row.locator('[data-testid^="cheque-row-action-clear-"]').click();
      await page.getByTestId('cheque-cleared-into').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 900);
      await page.getByTestId('cheque-clear-confirm').click();
      // Cleared, it leaves the Deposited filter.
      await row.waitFor({ state: 'detached', timeout: navTimeoutMs });
      await regRow(page, '630205').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await expectCount(regRows(page), 4, 'cheques still deposited today');
    }, { weight: 10 }),
  stepScene('Bounce', 'October came back unpaid: record the bank\'s reason. The cheque moves to Returned / replace.',
    async (page) => {
      const row = regRow(page, '630205');
      await row.locator('[data-testid^="cheque-row-action-bounce-"]').click();
      await page.getByTestId('bounce-failure-reason').selectOption('BOUNCE');
      await page.getByTestId('bounce-notes').fill('Returned by the bank: insufficient funds');
      await pace(page, 700);
      await page.getByTestId('cheque-bounce-confirm').click();
      await page.getByTestId('bounce-flow').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 1200);
      await pointAt(page.getByTestId('bounce-flow-replace'));
      await pace(page, 800);
      await page.getByTestId('bounce-flow-done').click();
      await row.waitFor({ state: 'detached', timeout: navTimeoutMs });
      await regRow(page, '630206').waitFor({ state: 'visible', timeout: navTimeoutMs });
    }, { weight: 12 }),
  stepScene('Where they stand', 'Back to the contract, all statuses: September cleared, October bounced, November and December at the bank.',
    async (page) => {
      await page.getByTestId('cheque-status-filter').selectOption('');
      await page.getByTestId('cheque-deposited-from').fill('');
      await page.getByTestId('cheque-deposited-to').fill('');
      await pickContract(page, 'TEST-Mariam Saeed');
      await page.getByTestId('cheque-filter-apply').click();
      await waitStatus(regRow(page, '630204'), 'cleared');
      await waitStatus(regRow(page, '630205'), 'bounced|returned');
      await waitStatus(regRow(page, '630206'), 'deposited');
      await page.mouse.wheel(0, 500);
      await pace(page, 700);
      await pointAt(status(regRow(page, '630204')));
      await pace(page, 900);
      await pointAt(status(regRow(page, '630205')));
      await pace(page, 900);
      await pointAt(status(regRow(page, '630206')));
    }, { weight: 10 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
