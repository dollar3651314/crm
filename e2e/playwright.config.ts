import { defineConfig } from '@playwright/test';

// 端到端（第 0 批骨架）：对 Docker Compose 起的整套（deploy/compose.yml）跑冒烟。地址默认本机 8081，测试环境的 staging-e2e 在第 1 批加。
export default defineConfig({
  testDir: './tests',
  timeout: 30_000,
  retries: 0,
  reporter: [['list']],
  use: { baseURL: process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081', screenshot: 'only-on-failure' },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
});
