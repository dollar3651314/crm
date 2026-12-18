import { defineConfig } from '@playwright/test';

// staging-e2e：对着已部署的测试环境跑（.github/workflows/staging-e2e.yml 手动触发）。
// 地址 CRM_STAGING_URL（GitHub staging 环境的变量），测试管理员令牌 CRM_STAGING_TEST_ADMIN_TOKEN（staging 环境的密钥，Amos 填）。
// 不读模拟器、不进容器（测试服上没有本机端口可连），所以不用 support/fixtures.ts。
export default defineConfig({
  testDir: './staging-e2e',
  timeout: 30_000,
  retries: 0,
  workers: 1,
  reporter: [['list'], ['junit', { outputFile: 'reports/junit-staging-e2e.xml' }]],
  // 带测试管理员令牌的请求会进 trace，所以不留 trace；截图由用例自己存到 screenshots/（上传）
  use: { baseURL: process.env.CRM_STAGING_URL, trace: 'off', screenshot: 'off' },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
});
