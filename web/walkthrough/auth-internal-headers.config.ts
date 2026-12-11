import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * Hand-check + recording for the header-trust P0 fix: the backend on
 * APP_AUTH_LEGACY_HEADERS=internal, where the legacy X-User-* headers are
 * accepted only from the web server (X-Internal-Auth) and every other caller
 * needs a bearer token.
 *
 * Drives the recording stack (`tutorials/recording-stack.sh`) started with
 * APP_AUTH_LEGACY_HEADERS=internal, APP_AUTH_TOKEN_SECRET and one shared
 * INTERNAL_PROXY_SECRET (random, never printed). Defaults match the stack this
 * PR was proven on: web 3012, backend 8092. Logins come from the seed manifest
 * (TUTORIAL_SEED_MANIFEST, gitignored).
 *
 * video: 'on' — the recording IS the proof run: a take only exists because the
 * assertions in the same run passed. One test = one browser context = one take.
 */
const baseURL = process.env.WT_BASE_URL || 'http://localhost:3012';

export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 300_000,
    expect: { timeout: 20_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'auth-internal'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL,
        launchOptions: { slowMo: Number(process.env.WT_SLOWMO ?? 120) },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        viewport: { width: 1440, height: 900 },
        locale: 'en-GB',
        timezoneId: 'Asia/Dubai',
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'record', testMatch: /auth-internal-headers\.spec\.ts/ }],
});
