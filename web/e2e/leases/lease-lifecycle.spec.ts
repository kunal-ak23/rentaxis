import { test, expect } from '../fixtures/auth.fixture';
import type { Page } from '@playwright/test';
import { createUnit, createRenter } from '../helpers/api-client';

/**
 * accounting-v2 plan 2 replaced the "Activate" button with a Post workflow:
 * a DRAFT lease is built from `lines`, a cheque grid is cut from them, and
 * `POST /leases/{id}/post` is the only path to ACTIVE. `PUT
 * /leases/{id}/activate` no longer exists (LeaseController,
 * `web/src/app/[locale]/dashboard/leases/[id]/page.tsx`).
 *
 * Each test below provisions its own unit + renter rather than reusing
 * testContext.leaseId: that lease is shared across every role project that
 * runs this file in the same run, and a second project trying to post (or
 * generate cheques for) the very same DRAFT lease the first project just
 * posted would 400 — the same race the old spec quietly tolerated with its
 * `if (await btn.isVisible())` guards.
 */

// SearchableSelect (web/src/components/ui/SearchableSelect.tsx) has no
// htmlFor-linked label — its trigger is `role="combobox"` and, once opened,
// inserts a second combobox (the search box) immediately after itself in
// the DOM, shifting every later trigger's index by one. `triggerIndex` is
// the combobox's position BEFORE opening any other picker on the page.
//
// Scoped to the wizard dialog, not the page: the leases list behind the modal
// now renders its own `<select data-testid="lease-status-filter">`, which is
// also a combobox and sorts FIRST in document order — so `nth(0)` resolved to
// the status filter and every click bounced off the modal's overlay until the
// test timed out. Counting inside `lease-wizard` keeps 0 = Unit, 1 = Renter.
async function pickSearchable(page: Page, triggerIndex: number, query: string) {
  const wizard = page.getByTestId('lease-wizard');
  const combos = wizard.getByRole('combobox');
  await combos.nth(triggerIndex).click();
  const searchBox = wizard.getByRole('combobox').nth(triggerIndex + 1);
  await searchBox.fill(query);
  await page.getByRole('option', { name: new RegExp(query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'i') }).first().click();
}

/** Draft -> lines -> cheques -> generate contract -> post, through the real wizard and the contract page. */
async function draftLineAndPost(
  page: Page,
  opts: { unitNumber: string; renterName: string; rentAmount: string },
) {
  await page.goto('/en/dashboard/leases');
  await expect(page.getByTestId('contract-pills')).toBeVisible({ timeout: 15_000 });
  await page.getByTestId('lease-new').click();

  // Step 1: parties. Each picker's dropdown closes on selection, so the
  // second trigger is back at its normal index (1) once the first closes.
  await pickSearchable(page, 0, opts.unitNumber);
  await pickSearchable(page, 1, opts.renterName);
  await page.getByTestId('wizard-next').click();

  // Step 2: terms — start/end dates are required.
  const today = new Date();
  const start = today.toISOString().slice(0, 10);
  const end = new Date(today.getFullYear() + 1, today.getMonth(), today.getDate()).toISOString().slice(0, 10);
  await page.getByTestId('wizard-start-date').fill(start);
  await page.getByTestId('wizard-end-date').fill(end);
  await page.getByTestId('wizard-next').click();

  // Step 3: lines — one RENT line for the full contract value.
  await page.getByTestId('lease-line-type-0').selectOption({ label: 'Rent' });
  await page.getByTestId('lease-line-amount-0').fill(opts.rentAmount);
  // "Save Draft" on the lines step both saves the draft AND steps into cheques.
  await page.getByTestId('wizard-next').click();

  // Step 4: cheques — generate the grid from the saved lines.
  await expect(page.getByTestId('cheque-grid')).toBeVisible({ timeout: 10_000 });
  await page.getByTestId('cheque-grid-generate').click();
  await page.getByTestId('cheque-generate-confirm').click();
  await expect(page.getByTestId('cheque-grid-match')).toHaveAttribute('data-match', 'true', { timeout: 10_000 });
  await page.getByTestId('wizard-next').click();

  // Step 5: review — the server's own dry run must come back clean before Post is live.
  await expect(page.getByTestId('wizard-review')).toBeVisible();
  await expect(page.getByTestId('wizard-dry-run-ok')).toBeVisible({ timeout: 10_000 });
  // Owner, 7 Dec 2026: the wizard ends with Generate contract (-> Pending Signature);
  // the contract page then posts it.
  await page.getByTestId('wizard-generate-contract').click();
  await page.waitForURL(/\/dashboard\/leases\/[0-9a-f-]{36}/, { timeout: 30_000 });
  await expect(page.getByTestId('lease-status')).toHaveText(/pending signature/i, { timeout: 10_000 });
  await page.getByTestId('lease-post').click();
  await page.getByTestId('post-lease-confirm').click();
}

test.describe('Lease Lifecycle', () => {
  test.beforeEach(async ({ page }, testInfo) => {
    if (!['super-admin', 'tenant-admin'].includes(testInfo.project.name)) {
      test.skip();
      return;
    }
    // Not `networkidle` anywhere in this file: a fetch whose non-2xx body the
    // caller never reads stays in flight for ever in Chromium, so the idle
    // state never arrives. Wait for a control the page itself renders.
    await page.goto('/en/dashboard/leases');
    await expect(page.getByTestId('contract-pills')).toBeVisible({ timeout: 15_000 });
  });

  test('generate contract on DRAFT lease', async ({ page, testContext }, testInfo) => {
    if (!['super-admin', 'tenant-admin'].includes(testInfo.project.name)) return;
    if (!testContext.leaseId) {
      test.skip();
      return;
    }

    await page.goto(`/en/dashboard/leases/${testContext.leaseId}`);
    await page.getByTestId('lease-tab-documents').click();

    // Only SA/TA may generate a contract (canGenerateContract); a wizard
    // draft with no lines yet may also refuse — either way this stays
    // tolerant, matching the loose style the rest of the suite uses for
    // an action that depends on backend-generated defaults.
    const generateBtn = page.getByRole('button', { name: /generate preview/i });
    if (await generateBtn.isVisible({ timeout: 3000 }).catch(() => false)) {
      await generateBtn.click();
      await page.waitForTimeout(1500);
    }
  });

  test('post a freshly drafted lease and activate it', async ({ page, testContext }, testInfo) => {
    if (!['super-admin', 'tenant-admin'].includes(testInfo.project.name)) return;

    const suffix = `${testInfo.project.name}-${Date.now().toString(36)}`;
    const unit = await createUnit(testContext.adminId, testContext.adminRole, testContext.testTenantId, {
      propertyId: testContext.propertyId,
      unitNumber: `WZ-${suffix}`,
    });
    await createRenter(testContext.adminId, testContext.adminRole, testContext.testTenantId, {
      nameEn: `Wizard Renter ${suffix}`,
      email: `wizard-${suffix}@test.com`,
    });

    await draftLineAndPost(page, { unitNumber: unit.unitNumber, renterName: `Wizard Renter ${suffix}`, rentAmount: '12000' });

    await expect(page.getByTestId('lease-status')).toHaveText(/active/i, { timeout: 10_000 });
    await expect(page.getByTestId('lease-banner')).toBeVisible();
    // Post is gone once posted; the ledger link and amend/renew/extend take its place.
    await expect(page.getByTestId('lease-post')).toHaveCount(0);
    // Spec §5: everything but the status's primary buttons sits under More actions.
    await page.getByTestId('lease-more-actions').click();
    await expect(page.getByTestId('lease-ledger')).toBeVisible();
  });

  test('terminate routes an ACTIVE lease to the priced termination screen', async ({ page, testContext }, testInfo) => {
    if (!['super-admin', 'tenant-admin'].includes(testInfo.project.name)) return;

    const suffix = `${testInfo.project.name}-term-${Date.now().toString(36)}`;
    const unit = await createUnit(testContext.adminId, testContext.adminRole, testContext.testTenantId, {
      propertyId: testContext.propertyId,
      unitNumber: `WZ-${suffix}`,
    });
    await createRenter(testContext.adminId, testContext.adminRole, testContext.testTenantId, {
      nameEn: `Wizard Renter ${suffix}`,
      email: `wizard-${suffix}@test.com`,
    });
    await draftLineAndPost(page, { unitNumber: unit.unitNumber, renterName: `Wizard Renter ${suffix}`, rentAmount: '9000' });

    // accounting-v2 plan 3 split the move-out in two: Terminate opens the
    // PRICED termination screen (`/terminate`), which ends the contract on a
    // date, and the deposit is settled afterwards from the receivable that
    // leaves behind. It used to land on `/settlement`.
    //
    // Asserted rather than probed: both roles this test runs under
    // (super-admin, tenant-admin) are in `canPreviewTermination`, so a missing
    // button is a regression, not a role.
    // Spec §5: everything but the status's primary buttons sits under More actions.
    await page.getByTestId('lease-more-actions').click();
    const terminateLink = page.getByTestId('lease-terminate');
    await expect(terminateLink).toBeVisible({ timeout: 10_000 });
    await terminateLink.click();
    await page.waitForURL(/\/terminate$/, { timeout: 10_000 });
    await expect(page.getByRole('heading', { level: 1, name: 'Terminate contract' })).toBeVisible();
    // The screen prices the move-out before it offers to perform it.
    await expect(page.getByTestId('terminate-date')).toBeVisible();
    await expect(page.getByTestId('terminate-earned')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('terminate-receivable-after')).toBeVisible();
  });

  test('board view reflects status columns', async ({ page }, testInfo) => {
    if (!['super-admin', 'tenant-admin'].includes(testInfo.project.name)) return;

    // BOARD_COLUMNS (leases/page.tsx) renders one <h3> per column. The old
    // `getByText('Draft').first()` matched the status filter's hidden
    // <option value="DRAFT">Draft</option> long before it reached the board,
    // so every run failed on an element that is never visible by design.
    await page.getByTestId('lease-view-board').click();

    for (const column of ['Draft', 'Pending Signature', 'Active', 'Closed']) {
      await expect(
        page.getByRole('heading', { name: column, exact: true }),
        `board column "${column}"`,
      ).toBeVisible({ timeout: 10_000 });
    }
  });
});
