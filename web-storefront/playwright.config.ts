import { defineConfig } from "@playwright/test";
const apiPort = process.env.E2E_API_PORT || "3001";
const webPort = process.env.E2E_WEB_PORT || "3000";
export default defineConfig({
  testDir: "./tests",
  testMatch: "*.spec.ts",
  fullyParallel: false,
  workers: 1,
  use: {
    baseURL: `http://localhost:${webPort}`,
    headless: true,
    channel: process.env.PLAYWRIGHT_CHANNEL || undefined,
  },
  webServer: [
    {
      command: "node tests/mock-api.mjs",
      env: { E2E_API_PORT: apiPort, E2E_WEB_PORT: webPort },
      url: `http://127.0.0.1:${apiPort}/api/public/v1/stores`,
      reuseExistingServer: false,
    },
    {
      command: `node node_modules/next/dist/bin/next start --hostname 127.0.0.1 --port ${webPort}`,
      url: `http://localhost:${webPort}`,
      reuseExistingServer: false,
    },
  ],
  projects: [
    { name: "desktop", use: { viewport: { width: 1440, height: 1000 } } },
    {
      name: "mobile",
      use: { viewport: { width: 390, height: 844 }, isMobile: true },
    },
  ],
});
