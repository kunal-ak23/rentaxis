// Demo 61 (silent) — Contract receipt (plan A6): at signing the tenant hands over
// the deposit by bank transfer, the first rent in cash and the post-dated cheques;
// one receipt lists every instrument in a table. Sara Mansour's contract, posted
// in demo 60. Receiving cannot be undone: snapshot pre61.
import { navTimeoutMs } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { saraLeaseId } from '../lib/fixtures.mjs';
import { pdfFromAction, pdfText, scrollPdf, showPdf } from '../lib/pdf.mjs';
import { pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

async function receive(page, row) {
  await page.getByTestId(`cheque-action-receive-${row}`).click();
  await page.getByTestId('cheque-action-date').waitFor({ state: 'visible', timeout: navTimeoutMs });
  await pace(page, 700);
  await page.getByTestId('cheque-receive-confirm').click();
  await page.getByTestId('cheque-receive-confirm').waitFor({ state: 'detached', timeout: navTimeoutMs });
  await page.getByTestId(`cheque-row-${row}`).filter({ hasText: 'Cleared' }).waitFor({ state: 'visible', timeout: navTimeoutMs });
}

const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/leases/${saraLeaseId}?tab=payments`, 'Money taken at signing',
    'The deposit arrives by bank transfer and the first rent in cash, on the day the contract is signed.', {
      weight: 14,
      afterNavigation: async (page) => {
        await page.getByTestId('cheque-grid').waitFor({ state: 'visible', timeout: navTimeoutMs });
        await page.mouse.wheel(0, 250);
        await restPointer(page, 1000, 600);
        await pace(page, 800);
        await receive(page, 0);
        await pace(page, 600);
        await receive(page, 1);
        await pace(page, 600);
        await pointAt(page.getByTestId('cheque-row-1'));
      },
    }),
  stepScene('One receipt for the whole set', 'Contract receipt: every instrument handed over at signing, in one table.',
    async (page) => {
      await pointAt(page.getByTestId('contract-receipt-download'));
      await pace(page, 700);
      const pdf = await pdfFromAction(page, () => page.getByTestId('contract-receipt-download').click());
      const text = pdfText(pdf.bytes);
      for (const needle of ['Transfer', 'Cash', '500402', '500403', '500404', '140,000.00']) {
        if (!text.includes(needle)) throw new Error(`Contract receipt is missing "${needle}".`);
      }
      await showPdf(page, pdf.bytes, { title: 'Contract receipt' });
      await restPointer(page, 1500, 520);
      await pace(page, 2500);
      await scrollPdf(page, 380);
      await pace(page, 3500);
    }, { weight: 16 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
