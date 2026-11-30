// Demo 68 (silent) — Termination and settlement (plan A7): terminate today,
// returning the cheques not yet due; run rent recognition now; deductions
// including a cheque pull-back charge; the deposit held separately; a printable
// statement at the draft stage; Finalise (charges only); then Record settlement
// payment by cheque. TEST-Omar Haddad on M-803. Snapshot pre68.
import { navTimeoutMs, seed } from '../lib/context.mjs';
import { pointAt, restPointer } from '../lib/cursor.mjs';
import { pdfFromAction, pdfText, scrollPdf, showPdf, closePdf } from '../lib/pdf.mjs';
import { expectText, pace } from '../lib/proof.mjs';
import { roleRouteScene, stepScene } from '../lib/scenes.mjs';

const LEASE = seed.demo?.omarLease;
const todayIso = () => new Date().toLocaleDateString('en-CA', { timeZone: 'Asia/Dubai' });

async function addDeduction(page, i, category, description, amount) {
  await page.getByTestId('settlement-add-deduction').click();
  // No additions in this settlement, so the deduction table's row ids are the only ones on the page.
  await page.getByTestId(`settlement-category-${i}`).first().selectOption(category);
  await page.getByTestId(`settlement-description-${i}`).first().pressSequentially(description, { delay: 15 });
  await page.getByTestId(`settlement-amount-${i}`).first().fill(String(amount));
}

const scenes = [
  roleRouteScene('tenantAdmin', `/en/dashboard/leases/${LEASE}`, 'Terminate a contract',
    'The tenant on M-803 leaves today. More actions, Terminate.', {
      weight: 6,
      afterNavigation: async (page) => {
        await expectText(page.getByTestId('lease-status'), 'Active', 'Contract status');
        await restPointer(page, 1200, 500);
        await pace(page, 600);
        await page.getByTestId('lease-more-actions').click();
        await pace(page, 600);
        await page.getByTestId('lease-terminate').click();
        await page.getByTestId('terminate-date').waitFor({ state: 'visible', timeout: navTimeoutMs });
      },
    }),
  stepScene('Date and the cheques not yet due', 'Unearned rent is reversed; the two cheques not yet due go back to the tenant (Return is the default).',
    async (page) => {
      await page.getByTestId('terminate-date').fill(todayIso());
      await page.locator('[data-testid^="terminate-row-"]').first().waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 1200);
      await page.mouse.wheel(0, 500);
      await pace(page, 600);
      await pointAt(page.locator('[data-testid^="terminate-row-"]').first());
      await pace(page, 700);
      await pointAt(page.locator('[data-testid^="terminate-return-"]').first());
      await page.getByTestId('terminate-notes').pressSequentially('Tenant relocating; early exit agreed', { delay: 15 });
      await pace(page, 500);
      await page.getByTestId('terminate-submit').click();
      await page.getByTestId('terminate-confirm').click();
      await page.waitForURL(/\/settlement/, { timeout: navTimeoutMs });
      await page.getByTestId('settlement-add-deduction').waitFor({ state: 'visible', timeout: navTimeoutMs });
    }, { weight: 14 }),
  stepScene('Run recognition now', 'No waiting for month end: rent is recognised up to the termination date straight away.',
    async (page) => {
      const run = page.getByTestId('settlement-run-recognition');
      await run.waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 700);
      await run.click();
      await page.getByTestId('settlement-recognition-note').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 600);
      await pointAt(page.getByTestId('settlement-recognition-note'));
    }, { weight: 8 }),
  stepScene('Deductions', 'An early termination fee and the bank\'s charge for pulling back the two cheques.',
    async (page) => {
      await page.getByTestId('settlement-add-deduction').scrollIntoViewIfNeeded();
      await addDeduction(page, 0, 'EARLY_TERMINATION_FEE', 'Early termination: two months rent', 10000);
      await pace(page, 400);
      await addDeduction(page, 1, 'CHEQUE_PULLBACK', 'Bank charge: two cheques pulled back', 500);
      await pace(page, 600);
    }, { weight: 12 }),
  stepScene('The deposit, shown separately', 'Not netted unless you tick Apply. Date the settlement and save the draft.',
    async (page) => {
      await page.getByTestId('settlement-deposit-separate').scrollIntoViewIfNeeded();
      await pointAt(page.getByTestId('settlement-deposit-separate'));
      await pace(page, 900);
      await pointAt(page.getByTestId('settlement-apply-deposit'));
      await pace(page, 900);
      await page.getByTestId('settlement-date').fill(todayIso());
      await page.getByTestId('settlement-save-draft').click();
      await page.getByTestId('settlement-print').waitFor({ state: 'visible', timeout: navTimeoutMs });
    }, { weight: 9 }),
  stepScene('Printable statement at draft', 'The statement to agree with the tenant before anything is posted.',
    async (page) => {
      await page.getByTestId('settlement-print').scrollIntoViewIfNeeded();
      await pointAt(page.getByTestId('settlement-print'));
      const pdf = await pdfFromAction(page, () => page.getByTestId('settlement-print').click());
      const text = pdfText(pdf.bytes);
      for (const needle of ['SETTLEMENT STATEMENT', 'DRAFT', 'Cheque pull-back charge', '500.00', '10,000.00', 'Security deposit held']) {
        if (!text.includes(needle)) throw new Error(`Settlement statement is missing "${needle}".`);
      }
      await showPdf(page, pdf.bytes, { title: 'Settlement statement (draft)' });
      await restPointer(page, 1500, 520);
      await pace(page, 2500);
      await scrollPdf(page, 300);
      await pace(page, 2500);
      await closePdf(page);
    }, { weight: 12 }),
  stepScene('Finalise', 'Finalise posts the charges only. The deposit stays refundable.',
    async (page) => {
      const ack = page.getByTestId('settlement-acknowledge');
      if (await ack.isVisible().catch(() => false)) await ack.check();
      await page.getByTestId('settlement-finalize').scrollIntoViewIfNeeded();
      await page.getByTestId('settlement-finalize').click();
      await page.getByTestId('settlement-finalize-confirm').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await pace(page, 600);
      await pointAt(page.getByTestId('settlement-finalize-net'));
      await pace(page, 900);
      await page.getByTestId('settlement-finalize-confirm').click();
      await page.getByTestId('settlement-record-payment').waitFor({ state: 'visible', timeout: navTimeoutMs });
      await expectText(page.getByTestId('settlement-status'), 'Finalized', 'Settlement status');
    }, { weight: 9 }),
  stepScene('Record settlement payment', 'The tenant pays the balance by cheque; it goes on the register to deposit and clear.',
    async (page) => {
      await page.getByTestId('settlement-record-payment').scrollIntoViewIfNeeded();
      await pointAt(page.getByTestId('settlement-receivable-outstanding'));
      await pace(page, 600);
      await page.getByTestId('settlement-record-payment').click();
      await page.getByTestId('settlement-payment-mode').selectOption('PDC');
      await page.getByTestId('settlement-payment-cheque-no').pressSequentially('640900', { delay: 40 });
      await page.getByTestId('settlement-payment-bank').fill('RAKBANK');
      await pace(page, 600);
      await page.getByTestId('settlement-payment-confirm').click();
      await expectText(page.getByTestId('settlement-payment-note'), 'recorded', 'Payment note');
      await pace(page, 500);
      await pointAt(page.getByTestId('settlement-payment-note'));
    }, { weight: 11 }),
];

export default { role: 'tenantAdmin', timezoneId: 'Asia/Dubai', uiLanguage: 'en-GB', scenes };
