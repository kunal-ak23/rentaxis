import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Bank reconciliation with the drawee account (changeset 208): bulk deposit, the
 * next day's statement, drawee-aware matching, posting the clearings, and the
 * "Bank GL balance vs statement balance" card. One test per flow, one take each.
 *
 * Drives the recording stack (tutorials/recording-stack.sh) on WT_BASE_URL /
 * WT_BACKEND_URL, seeded with "Oasis Crest Properties"; the spec reads the seed
 * manifest named by WT_SEED_MANIFEST (gitignored, never printed).
 *
 * video: 'on' — the recording IS the proof run: a take exists only because the
 * assertions in the same run passed.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3014';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    // One ordered story: each flow starts from the books the one before left.
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'bank-rec-drawee'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /bank-rec-drawee\.spec\.ts/ }],
});
