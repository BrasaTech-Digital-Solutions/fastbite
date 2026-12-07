import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { defineConfig } from '@playwright/test';
import { loadDotEnv } from './src/config.js';

loadDotEnv();

const __dirname = path.dirname(fileURLToPath(import.meta.url));

function makeStamp(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, '0');
  return (
    `${d.getFullYear()}${pad(d.getMonth() + 1)}${pad(d.getDate())}-` +
    `${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}`
  );
}

// Ensure every Playwright test run has a consistent runId & outDir shared across all workers,
// while consecutive `npx playwright test --project local` runs get fresh IDs for idempotency.
if (!process.env.FASTBITE_RUN_ID) {
  process.env.FASTBITE_RUN_ID = Math.random().toString(36).slice(2, 6);
}
const targetName = (process.env.FASTBITE_TARGET || 'local').toLowerCase();
if (!process.env.FASTBITE_RUN_STAMP) {
  process.env.FASTBITE_RUN_STAMP = `${targetName}-${makeStamp()}`;
}
if (!process.env.FASTBITE_OUT_DIR) {
  process.env.FASTBITE_OUT_DIR = path.join(__dirname, 'out', process.env.FASTBITE_RUN_STAMP);
}

const isTeach = ['1', 'true', 'yes'].includes((process.env.FASTBITE_TEACH || '').toLowerCase());
const isRecord = ['1', 'true', 'yes'].includes((process.env.FASTBITE_RECORD || '').toLowerCase());
const slowMo = Number(process.env.FASTBITE_SLOW_MO || (isTeach ? '450' : '0')) || 0;

export default defineConfig({
  testDir: './tests',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: isTeach ? 600_000 : 180_000,
  expect: {
    timeout: 15_000,
  },
  reporter: [['list'], ['html', { open: 'never', outputFolder: 'playwright-report' }]],
  globalTeardown: './src/global-teardown.ts',
  use: {
    viewport: { width: 1366, height: 860 },
    locale: 'es-ES',
    timezoneId: 'Europe/Madrid',
    actionTimeout: 20_000,
    navigationTimeout: 30_000,
    screenshot: 'only-on-failure',
    trace: isRecord ? 'on' : 'retain-on-failure',
    video: isRecord ? { mode: 'on', size: { width: 1280, height: 720 } } : 'off',
    launchOptions: {
      slowMo,
    },
  },
  projects: [
    {
      name: 'unit',
      testMatch: /.*\.unit\.spec\.ts/,
      use: {
        headless: true,
        video: 'off',
        trace: 'off',
      },
    },
    {
      name: 'local',
      testIgnore: /.*\.unit\.spec\.ts/,
      use: {
        headless: !isTeach,
        baseURL:
          process.env.FASTBITE_PROD_URL ||
          `http://fastbite.localhost:${process.env.FASTBITE_PROXY_PORT || '8088'}`,
      },
    },
    {
      name: 'rehearsal',
      testIgnore: /.*\.unit\.spec\.ts/,
      use: {
        // Rehearsal ALWAYS runs headed so Ricardo can perform human steps (email, Digital Sign).
        headless: false,
        baseURL: process.env.FASTBITE_PROD_URL || 'https://fastbite.brasatech.es',
      },
    },
  ],
});
