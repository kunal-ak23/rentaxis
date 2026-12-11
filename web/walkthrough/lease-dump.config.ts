import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Lease Dump report. One test per flow,
 * one take each. Drives the recording stack (tutorials/recording-stack.sh) on
 * WT_BASE_URL / WT_BACKEND_URL; the spec reads the seed manifest named by
 * WT_SEED_MANIFEST (gitignored, never printed).
 *
 * video: 'on' — the recording IS the proof run: a take exists only because the
 * assertions in the same run passed.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3015';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'lease-dump'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        // No Playwright browser download on this machine: the installed Google Chrome.
        channel: process.env.WT_CHANNEL || 'chrome',
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /lease-dump\.spec\.ts/ }],
});
