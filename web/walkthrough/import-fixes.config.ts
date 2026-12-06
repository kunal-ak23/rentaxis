import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Hand-check recordings for the two import fixes (B2: the cut-over template imports
 * unchanged; B3: a workbook on the Units-tab CSV upload says it is not a CSV). One
 * test, one take; a take counts only when that test's assertions passed.
 *
 * Drives the recording stack (`tutorials/recording-stack.sh`), by default on
 * 8091/3011, seeded with the fictional "Oasis Crest Properties"
 * (WT_SEED_MANIFEST, gitignored). Videos land under walkthrough/takes/import-fixes/
 * (gitignored).
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3011';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'takes', 'import-fixes', 'raw'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        locale: 'en-GB',
        timezoneId: 'Asia/Dubai',
        acceptDownloads: true,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 120) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
        actionTimeout: 30_000,
        navigationTimeout: 60_000,
    },
    projects: [{ name: 'record', testMatch: /import-fixes\.spec\.ts/ }],
});
