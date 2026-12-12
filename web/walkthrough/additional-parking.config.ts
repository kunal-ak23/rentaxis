import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Walkthrough recordings for additional parking on a contract (client answers #4, #6,
 * #8 of 11 Dec 2026). Drives the local recording stack (tutorials/recording-stack.sh)
 * on WT_BASE_URL / WT_BACKEND_URL, seeded with the demo organisation; the spec reads
 * the seed manifest named by WT_SEED_MANIFEST.
 *
 * video: 'on' — the recording IS the proof run. A take only exists because the
 * assertions in the same run passed.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3009';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    // One worker, one ordered story: flow 2 prints the contract flow 1 saved, flow 3 posts it.
    workers: 1,
    retries: 0,
    timeout: 240_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'additional-parking'),
    use: {
        ...devices['Desktop Chrome'],
        channel: 'chrome',
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /additional-parking\.spec\.ts/ }],
});
