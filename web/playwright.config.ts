import { defineConfig, devices } from "@playwright/test";

const root = process.cwd().replace(/\/web$/, "");

export default defineConfig({
  testDir: "./e2e",
  fullyParallel: false,
  forbidOnly: Boolean(process.env.CI),
  retries: process.env.CI ? 1 : 0,
  workers: process.env.CI ? 2 : 1,
  reporter: "list",
  use: {
    baseURL: "http://127.0.0.1:5173",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
    ...devices["Desktop Chrome"],
  },
  webServer: [
    {
      command: "./gradlew :server:run --no-daemon",
      cwd: root,
      url: "http://127.0.0.1:8080/health/ready",
      reuseExistingServer: !process.env.CI,
      timeout: 180_000,
      env: {
        PORT: "8080",
        APP_ENV: "development",
        TFL_API_BASE: "http://127.0.0.1:9",
        SNAPSHOT_PATH: "/private/tmp/journeyplanner-e2e-snapshot.json",
      },
    },
    {
      command: "npm run dev -- --host 127.0.0.1",
      cwd: process.cwd(),
      url: "http://127.0.0.1:5173",
      reuseExistingServer: !process.env.CI,
      timeout: 60_000,
    },
  ],
});
