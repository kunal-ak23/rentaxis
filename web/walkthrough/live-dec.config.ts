import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Hand-check + recording of the December contract and parking changes already
 * merged on main: #503 (contract numbered at posting), #504 (unit CSV sample with
 * parking, bay types, per-building parking counts, edit a bay's attached unit),
 * #505 (contract grace period, addendum grace clause, editable addendum) and #506
 * (contract term typed in months).
 *
 * Drives the local recording stack (`tutorials/recording-stack.sh`, web on 3004,
 * backend on 8084) seeded with the fictional "Oasis Crest Properties". The spec
 * reads the tenant admin's login from the seed manifest (TUTORIAL_SEED_MANIFEST,
 * gitignored) and never writes a credential anywhere.
 *
 * video: 'on' — the recording IS the proof run: a take only exists because the
 * assertions in the same run passed. One test = one browser context = one take.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3004';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    // One worker: later flows read state (the sample project, the grace contract)
    // that earlier flows created.
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'live-dec'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 120) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        // The office's locale and time zone (Asia/Dubai drives "today" in the date pickers).
        locale: 'en-GB',
        timezoneId: 'Asia/Dubai',
        acceptDownloads: true,
        trace: 'retain-on-failure',
    },
    projects: [
        {
            name: 'record',
            testMatch: /live-dec\.spec\.ts/,
        },
    ],
});
