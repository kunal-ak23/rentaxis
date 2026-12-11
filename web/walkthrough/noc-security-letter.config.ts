import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * The NOC security letter hand-check recordings. One test, one browser context,
 * one take per flow; the take only exists because that test's assertions passed.
 *
 * Drives the recording stack (`tutorials/recording-stack.sh` on 8097/3017 by
 * default); the spec provisions its own disposable organisation through the API.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3017';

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
        channel: 'chrome',
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 150) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /noc-security-letter\.spec\.ts/ }],
});
