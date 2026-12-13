// Demo 62 (silent) — Contract PDF in the DLD layout (plan A2): the payment
// schedule prints the mode on cash and transfer rows instead of blank cheque
// details. Sara Mansour's contract (posted in 60, paid at signing in 61). Read-only.
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { saraLeaseId } from '../lib/fixtures.mjs';
import { pdfFromAction, pdfPageContaining, pdfText, scrollPdf, showPdf } from '../lib/pdf.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

let pdf;
const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/leases/${saraLeaseId}`, 'Download the contract',
    'More actions, Download contract: the tenancy contract in the DLD layout, English and Arabic.', {
      weight: 8,
      afterNavigation: async (page) => {
        await expectText(page.getByTestId('lease-status'), 'Active', 'Contract status');
        await restPointer(page, 1200, 500);
        await pace(page, 1000);
        await page.getByTestId('lease-more-actions').click();
        await pace(page, 900);
        pdf = await pdfFromAction(page, () => page.getByTestId('lease-download-contract').click());
        const text = pdfText(pdf.bytes);
        for (const needle of ['TENANCY CONTRACT', 'Payment Details', 'Bank transfer', 'Cash', '500402', 'AED 140,000.00']) {
          if (!text.includes(needle)) throw new Error(`Contract PDF is missing "${needle}".`);
        }
      },
    }),
  stepScene('Contract information', 'Page 1: parties, property, rent, deposit and the mode of payment.',
    async (page) => {
      await showPdf(page, pdf.bytes, { title: 'Tenancy contract — page 1' });
      await restPointer(page, 1500, 520);
      await pace(page, 1500);
      await scrollPdf(page, 700, 2200);
      await pace(page, 2500);
    }, { weight: 12 }),
  stepScene('Payment schedule', 'Cash and bank-transfer rows show their mode; cheques show number, date and bank.',
    async (page) => {
      const n = pdfPageContaining(pdf.bytes, 'Payment Details');
      await showPdf(page, pdf.bytes, { first: n, last: n, title: `Tenancy contract — page ${n}` });
      await pace(page, 1500);
      await scrollPdf(page, 250, 1500);
      await pace(page, 4000);
    }, { weight: 12 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
