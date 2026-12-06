import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * PR #511 walkthrough: tenant credit note (SCN), VAT return over a date range and
 * "Export all accounts" on the General Ledger. One test per flow, one take each.
 *
 * Drives the recording stack (tutorials/recording-stack.sh) on WT_BASE_URL /
 * WT_BACKEND_URL, seeded with "Oasis Crest Properties"; the spec reads the seed
 * manifest named by WT_SEED_MANIFEST (gitignored, never printed).
 *
 * video: 'on' — the recording IS the proof run: a take exists only because the
 * assertions in the same run passed.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3008';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    // One ordered story: flow 4 reverses the credit note flow 1 posts.
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'pr511'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        acceptDownloads: true,
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /pr511-credit-note-vat-gl\.spec\.ts/ }],
});
