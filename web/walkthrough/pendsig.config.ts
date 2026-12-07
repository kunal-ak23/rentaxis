import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Walkthrough recordings for "a contract is posted only from Pending Signature" (owner,
 * 7 Dec 2026). Drives the local recording stack (tutorials/recording-stack.sh) on
 * WT_BASE_URL / WT_BACKEND_URL, seeded with the demo organisation; the spec reads the
 * seed manifest named by WT_SEED_MANIFEST.
 *
 * video: 'on' — the recording IS the proof run. Silent takes, one per flow.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3017';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 240_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'pendsig'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /pendsig\.spec\.ts/ }],
});
