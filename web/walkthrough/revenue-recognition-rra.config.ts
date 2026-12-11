import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Revenue recognition reconciliation, round 2 (the accountant's "Revenue vs advance
 * rent reconciliation" sheet): the calendar-year preset, the day columns and the RRA,
 * the grouping by building with its per-building tie-outs, in English and Arabic.
 * The hand-check and its recording are the same run, on the local recording stack
 * (Next on WT_BASE_URL, the backend on WT_BACKEND_URL); the spec provisions its own
 * disposable tenant through the API.
 *
 * Uses the installed Google Chrome (`channel: 'chrome'`): this VM has no Playwright
 * browser download. Takes land in walkthrough/takes/revenue-recognition-rra/
 * (gitignored), Playwright's own output in walkthrough/raw/ (gitignored).
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3016';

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
        channel: 'chrome',
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 120) },
        viewport: { width: 1440, height: 900 },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        acceptDownloads: true,
        trace: 'retain-on-failure',
        actionTimeout: 30_000,
        navigationTimeout: 60_000,
    },
    projects: [{ name: 'record', testMatch: /revenue-recognition-rra\.spec\.ts/ }],
});
