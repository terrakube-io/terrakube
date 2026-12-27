import { defineConfig } from "@playwright/test";

// Keep this opt-in database fixture out of the standard devcontainer suite.
export default defineConfig({
  testDir: ".",
  testMatch: "project-4034.spec.ts",
  timeout: 600_000,
  expect: { timeout: 60_000 },
  retries: 0,
  reporter: "list",
  use: {
    browserName: "chromium",
    channel: process.env.CHROME_CHANNEL || "chrome",
    ignoreHTTPSErrors: true,
    viewport: { width: 1520, height: 980 },
    trace: "off",
    screenshot: "off",
    actionTimeout: 45_000,
  },
});
