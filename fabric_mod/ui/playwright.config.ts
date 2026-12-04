import {defineConfig} from '@playwright/test';

export default defineConfig({
  testDir: './e2e',
  fullyParallel: false,
  workers: 1,
  timeout: 30_000,
  expect: {timeout: 8_000},
  reporter: [['list']],
  use: {
    baseURL: 'http://127.0.0.1:4179',
    browserName: 'chromium',
    launchOptions: {executablePath: '/usr/bin/google-chrome-stable'},
    viewport: {width: 1280,height: 720},
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure'
  },
  webServer: {
    command: 'pnpm exec vite --host 127.0.0.1 --port 4179 --strictPort',
    port: 4179,
    reuseExistingServer: !process.env.CI,
    timeout: 30_000
  }
});
