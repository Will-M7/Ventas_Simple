import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "./tests",
  testMatch: "*.spec.ts",
  fullyParallel: false,
  workers: 1,
  use: { baseURL: "http://localhost:3000", headless: true },
  webServer: [
    {
      command: "node tests/mock-api.mjs",
      url: "http://127.0.0.1:3001/api/public/v1/stores",
      reuseExistingServer: false,
    },
    {
      command: "npm run start",
      url: "http://localhost:3000",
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
