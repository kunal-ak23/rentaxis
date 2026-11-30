// Demo 67 (silent) — Tenant portal (plan A5), signed in as the tenant
// TEST-Khalid Rahman: what is due now, Upcoming payments named by their
// narration, amounts in AED, across both of his contracts. Read-only.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const ROLE = 'renter:TEST-Khalid Rahman';
const scenes = [
  roleRouteScene(ROLE, '/en/dashboard/renter-portal/payments', 'My payments',
    'The tenant\'s own view: what is due now, in AED.', {
      weight: 9,
      verifyTenantContext: false,
      afterNavigation: async (page) => {
        await expectText(page.getByTestId('amount-due-total'), 'AED', 'Amount due currency');
        await restPointer(page, 1200, 600);
        await pace(page, 800);
        await pointAt(page.getByTestId('amount-due-total'));
        await pace(page, 1200);
        await pointAt(page.locator('[data-testid^="due-row-"]').first());
      },
    }),
  stepScene('Upcoming payments', 'Every payment still to come, named by its narration, with mode, cheque number and unit.',
    async (page) => {
      const upcoming = page.getByTestId('upcoming-payments');
      await upcoming.scrollIntoViewIfNeeded();
      await expectText(upcoming, 'Rent - 3rd Installment', 'Narration label');
      await expectText(upcoming, 'AED 24,000.00', 'AED amount');
      await expectText(upcoming, 'M-1502', 'Second contract');
      if (/\$/.test(await upcoming.innerText())) throw new Error('A dollar sign is shown on Upcoming payments.');
      await pace(page, 700);
      const first = page.locator('[data-testid^="upcoming-row-"]').first();
      await pointAt(first);
      await pace(page, 1000);
      await pointAt(page.locator('[data-testid^="upcoming-row-"]').nth(1));
      await pace(page, 1000);
      await pointAt(page.locator('[data-testid^="upcoming-row-"]').last());
    }, { weight: 11, verifyTenantContext: false }),
  stepScene('Payment history', 'Cleared payments with their receipts: the cash and transfer collected on M-1502 too.',
    async (page) => {
      const history = page.locator('[data-testid^="history-row-"]');
      await history.first().scrollIntoViewIfNeeded();
      await page.mouse.wheel(0, 250);
      await pace(page, 700);
      await pointAt(history.first());
      await pace(page, 900);
      await pointAt(history.last());
      await pace(page, 900);
    }, { weight: 8, verifyTenantContext: false }),
];

export default { role: ROLE, timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
