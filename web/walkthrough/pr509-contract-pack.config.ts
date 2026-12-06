import { defineConfig, devices } from '@playwright/test';
import path from 'node:path';

/**
 * PR #509 walkthrough: the contract pack (admin download, property manager refused,
 * renter portal contract states NEW/RENEWAL and the unit type). Local recording
 * stack only: WT_BASE_URL web, WT_BACKEND_URL backend, WT_SEED_MANIFEST the seed's
 * gitignored manifest (credentials are read from it, never written anywhere).
 */
export default defineConfig({
    testDir: __dirname,
    fullyParallel: false,
    workers: 1,
    retries: 0,
    timeout: 5 * 60_000,
    expect: { timeout: 30_000 },
    reporter: [['list']],
    outputDir: path.join(__dirname, 'raw', 'pr509-contract-pack'),
    use: {
        ...devices['Desktop Chrome'],
        baseURL: process.env.WT_BASE_URL || 'http://localhost:3007',
        viewport: { width: 1440, height: 900 },
        video: { mode: 'on', size: { width: 1440, height: 900 } },
        acceptDownloads: true,
        trace: 'retain-on-failure',
    },
    projects: [{ name: 'pr509-contract-pack', testMatch: /pr509-contract-pack\.spec\.ts/ }],
});
