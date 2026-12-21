import { defineConfig } from '@playwright/test';

// 端到端：对 Docker Compose 起的整套（deploy/compose.yml）跑。地址默认本机 8081。用例从 support/fixtures.ts 引 test。
export default defineConfig({
  testDir: './tests',
  timeout: 30_000,
  retries: 0,
  // 1 个 worker：推断标记计数按用例前后的差值算（support/fixtures.ts），并行会串到别的用例
  workers: 1,
  // 收尾把"后台任务调到推断接口"的次数写进报告（单列，不算到用例头上；#94 审查第 1 条）
  globalTeardown: './support/jobHits.ts',
  // JUnit 报告：CI 的 coverage-run 按它核对"AC 用例真的跑过并通过"
  reporter: [['list'], ['junit', { outputFile: process.env.CRM_E2E_JUNIT_FILE || 'reports/junit-e2e.xml' }]],
  // 失败时留 trace（test-results/ 里，CI 失败时上传）：查偶发失败的根因，不靠放宽等待（PR #6 测试复审 🔴1）
  use: { baseURL: process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081', screenshot: 'only-on-failure', trace: 'retain-on-failure' },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
});
