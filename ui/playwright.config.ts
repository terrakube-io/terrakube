import { defineConfig, devices } from "@playwright/test";

// Real-browser checks for layout-dependent components that jsdom can't exercise. Each test loads a
// fixture page from browser-tests/fixtures/, served by the Vite dev server started below.
const port = 4178;

export default defineConfig({
  testDir: "./browser-tests",
  timeout: 60_000,
  retries: process.env.CI ? 1 : 0,
  reporter: [["list"]],
  use: {
    baseURL: `http://localhost:${port}`,
    trace: "retain-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
  webServer: {
    command: `vite --port ${port} --strictPort`,
    url: `http://localhost:${port}/browser-tests/fixtures/plan-rows/index.html`,
    reuseExistingServer: !process.env.CI,
  },
});
