import { defineConfig } from '@playwright/test';

// 演示数据（crm-demo-env#1）：CI 的 e2e job 在主冒烟之后，带 TopUP 模拟器的 Key 重起 mt5-sim / mt-gateway / crm-app，
// 跑 scripts/demo-seed-ci.sh（真的 crm demo-seed），再跑这里：用打印出来的演示账号登录门户和后台、门户入金经 TopUP 模拟器到账。
// 单独一份配置、单独的目录：演示数据（24 个客户、两级 IB）灌在主冒烟用过的库里，不能反过来影响主冒烟的用例；
// 不挂 jobHits 收尾、推断标记写另一个文件（CI 设 CRM_E2E_INFERRED_FILE），不覆盖主冒烟交给覆盖检查的记录。
export default defineConfig({
  testDir: './demo',
  timeout: 60_000,
  retries: 0,
  workers: 1,
  // CI 分两步跑（灌数后的看数据、crm-demo-env#4 造成交核佣金），各写各的报告：CRM_DEMO_JUNIT 给文件名
  reporter: [['list'], ['junit', { outputFile: `reports/${process.env.CRM_DEMO_JUNIT || 'junit-demo.xml'}` }]],
  use: { baseURL: process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081', screenshot: 'only-on-failure', trace: 'retain-on-failure' },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
});
