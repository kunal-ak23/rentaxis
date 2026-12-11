// Demo 60 (silent) — Sign a draft contract: the payment plan takes the deposit
// by bank transfer and the first rent in cash, the rest by post-dated cheque;
// Post writes the contract journal and registers every instrument.
// Oasis Crest, Company Admin, Sara Mansour's draft on M-1501.
// Posting cannot be undone: record-silent.sh restores snapshot pre60 first.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { saraLeaseId } from '../lib/fixtures.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const cell = (page, label, row) => page.getByLabel(`${label} ${row}`, { exact: true });

const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/leases/${saraLeaseId}?tab=payments`, 'A draft contract',
    'Sara Mansour, unit M-1501: deposit and four quarterly rent cheques, all still editable.', {
      weight: 8,
      afterNavigation: async (page) => {
        await expectText(page.getByTestId('lease-status'), 'Draft', 'Contract status');
        await page.getByTestId('cheque-grid').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await restPointer(page, 900, 500);
        await pace(page, 1200);
        await pointAt(page.getByTestId('cheque-row-0'));
        await pace(page, 1000);
        await pointAt(page.getByTestId('cheque-grid-total'));
      },
    }),
  stepScene('Mixed payment modes', 'The deposit comes by bank transfer and the first rent in cash. Cash and transfer rows carry no cheque number.',
    async (page) => {
      await cell(page, 'Mode', 1).selectOption('TRANSFER');
      await cell(page, 'Cheque No', 1).fill('');
      await cell(page, 'Payee Bank', 1).fill('');
      await pace(page, 600);
      await cell(page, 'Mode', 2).selectOption('CASH');
      await cell(page, 'Cheque No', 2).fill('');
      await cell(page, 'Payee Bank', 2).fill('');
      await pace(page, 600);
      await page.getByTestId('lease-save-cheques').click();
      await expectText(page.getByTestId('cheque-grid-match'), '140,000.00', 'Grid still matches the contract');
      await pace(page, 800);
      await pointAt(page.getByTestId('cheque-grid-match'));
    }, { weight: 12 }),
  stepScene('Review before posting', 'Post checks the plan against the contract value and shows what will be registered.',
    async (page) => {
      await page.getByTestId('lease-post').click();
      await page.getByTestId('post-dry-run-ok').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 800);
      await pointAt(page.getByTestId('post-cheque-total'));
      await pace(page, 1000);
      await pointAt(page.getByTestId('post-deposit-total'));
    }, { weight: 8 }),
  stepScene('Posted', 'The contract is active: its journal is written and each instrument is in the register.',
    async (page) => {
      await page.getByTestId('post-lease-confirm').click();
      await expectText(page.getByTestId('lease-banner'), 'Posted as', 'Posting banner');
      await expectText(page.getByTestId('lease-status'), 'Active', 'Contract status after posting');
      await pace(page, 800);
      await pointAt(page.getByTestId('lease-banner'));
      await pace(page, 1200);
      await pointAt(page.getByTestId('lease-status'));
    }, { weight: 8 }),
  stepScene('Registered instruments', 'Transfer and cash rows show their mode; the cheques wait for their dates.',
    async (page) => {
      await page.getByTestId('lease-tab-payments').click();
      const grid = page.getByTestId('cheque-grid');
      await grid.waitFor({ state: 'visible', timeout: navTimeoutMs });
      await expectText(grid, 'Bank Transfer', 'Transfer row');
      await expectText(grid, 'Cash', 'Cash row');
      await page.mouse.wheel(0, 250);
      await pace(page, 800);
      await pointAt(page.getByTestId('cheque-row-0'));
      await pace(page, 1000);
      await pointAt(page.getByTestId('cheque-row-1'));
      await pace(page, 1000);
      await pointAt(page.getByTestId('cheque-row-2'));
    }, { weight: 10 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
