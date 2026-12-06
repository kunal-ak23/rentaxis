import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Walkthrough recordings for the leasing-to-accounts handover of the contract file
 * (client item B1). Drives the local recording stack (tutorials/recording-stack.sh)
 * on WT_BASE_URL / WT_BACKEND_URL, seeded with the demo organisation; the spec reads
 * the seed manifest named by WT_SEED_MANIFEST and adds the one user the seed lacks
 * (an accountant, @example.invalid).
 *
 * video: 'on' — the recording IS the proof run. A take only exists because the
 * assertions in the same run passed.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3009';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    // One worker, one ordered story: the list in flow 2 reads the file flow 1 filed.
    workers: 1,
    retries: 0,
    timeout: 240_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'handover'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /handover\.spec\.ts/ }],
});
