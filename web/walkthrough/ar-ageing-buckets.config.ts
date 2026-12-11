import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * AR Ageing by invoice date in 30-day buckets to a year, and the Tenant
 * Outstanding's total debit and credit (client, 10 Dec 2026). One test per flow,
 * one take each. Drives the recording stack (tutorials/recording-stack.sh) on
 * WT_BASE_URL / WT_BACKEND_URL; the spec reads the seed manifest named by
 * WT_SEED_MANIFEST (gitignored, never printed).
 *
 * video: 'on' — the recording IS the proof run: a take exists only because the
 * assertions in the same run passed. Takes land in walkthrough/takes/ar-ageing-buckets/
 * (gitignored), Playwright's own output in walkthrough/raw/ar-ageing-buckets/.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3018';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'ar-ageing-buckets'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        // No Playwright browser download on this machine: the installed Google Chrome.
        channel: process.env.WT_CHANNEL || 'chrome',
        video: 'on',
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        viewport: { width: 1440, height: 900 },
        acceptDownloads: true,
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /ar-ageing-buckets\.spec\.ts/ }],
});
