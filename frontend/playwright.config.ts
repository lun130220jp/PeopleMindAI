import { defineConfig, devices } from "@playwright/test";

/**
 * Browser end-to-end tests against the running Docker Compose stack: real Nginx, backend, agent
 * worker, local model and n8n. Run with scripts/frontend-e2e.sh (it exports the DB settings and demo passwords).
 * One worker: the cases share demo data and the local model; LLM steps need generous timeouts on CPU.
 */
export default defineConfig({
  testDir: "./e2e",
  workers: 1,
  fullyParallel: false,
  retries: 0,
  timeout: 420_000,
  // generous: on the 2-CPU / 8 GB sandbox the stack plus the local model leaves ~0.5 GB free, and while the model
  // writes a report the browser and the backend stall for tens of seconds (docs/known-limitations.md, M7)
  expect: { timeout: 60_000 },
  reporter: [
    ["list"],
    [
      "json",
      {
        outputFile:
          process.env.E2E_JSON_REPORT ?? "test-results/e2e-report.json",
      },
    ],
  ],
  use: {
    baseURL: process.env.E2E_BASE_URL ?? "http://127.0.0.1:3000",
    ...devices["Desktop Chrome"],
    viewport: { width: 1600, height: 1000 },
    // fail a stuck step before the whole test timeout; LLM waits use explicit timeouts
    actionTimeout: 90_000,
    navigationTimeout: 120_000,
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    // the sandbox has an older cached Chromium build than this Playwright release expects; scripts/frontend-e2e.sh
    // points at it explicitly (unset: Playwright's own browser)
    launchOptions: process.env.E2E_CHROMIUM_PATH
      ? { executablePath: process.env.E2E_CHROMIUM_PATH }
      : {},
  },
});
