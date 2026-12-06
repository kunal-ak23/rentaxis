import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * PR #508 (Accounting menu regrouped, Debit note, the AR summary reports):
 * the hand-check and its recording are the same run. Drives the local
 * recording stack (Next on WT_BASE_URL, the backend on WT_BACKEND_URL); the
 * spec provisions its own disposable tenant through the API.
 *
 * Takes land in walkthrough/takes/pr508-ar-reports/ (gitignored), Playwright's
 * own output in walkthrough/raw/ (gitignored).
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3006';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 120) },
        viewport: { width: 1440, height: 900 },
        acceptDownloads: true,
        trace: 'retain-on-failure',
        actionTimeout: 30_000,
        navigationTimeout: 60_000,
    },
    projects: [{ name: 'record', testMatch: /pr508-ar-reports\.spec\.ts/ }],
});
