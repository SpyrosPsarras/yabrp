const { defineConfig, devices } = require('@playwright/test')
const { PORTS } = require('./server')

module.exports = defineConfig({
  testDir: '.',
  globalSetup: './server.js',
  // One server for each project, and each test makes its own plans.
  workers: 2,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  forbidOnly: !!process.env.CI,
  reporter: process.env.CI ? [['list'], ['github']] : 'list',
  outputDir: 'results',
  use: { locale: 'en-GB', timezoneId: 'Europe/Oslo', screenshot: 'only-on-failure', trace: 'retain-on-failure' },
  projects: [
    { name: 'computer', use: { ...devices['Desktop Chrome'], viewport: { width: 1280, height: 800 }, baseURL: `http://127.0.0.1:${PORTS.computer}` } },
    { name: 'phone', use: { ...devices['Pixel 7'], baseURL: `http://127.0.0.1:${PORTS.phone}` } },
  ],
})
