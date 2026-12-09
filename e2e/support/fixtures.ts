import { test as base, expect } from '@playwright/test';
import { appendFileSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';

// 所有 e2e 用例都从这里引 test / expect（不要直接引 @playwright/test）。
// 自动做的事（第 1 批，测试审查 🟡1）：每个用例前后各读一次模拟器的推断标记计数（GET /sim/inferred-hits，只增不减），
// 差值 > 0 就把用例标题追加到 reports/inferred-hits-e2e.txt，CI 连同 JUnit 报告交给验收对照检查核对 dependsOnInferred。
// 模拟器地址默认本机 8095（compose.build.yml 只在本机和 CI 映射这个端口）；读不到（例如以后对着测试环境跑）就不记，不影响用例。
// playwright.config.ts 固定 1 个 worker，差值不会算到别的用例头上。
const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
export const INFERRED_HITS_FILE = process.env.CRM_E2E_INFERRED_FILE || 'reports/inferred-hits-e2e.txt';

async function hits(): Promise<number | null> {
  try {
    const res = await fetch(`${SIM}/sim/inferred-hits`, { signal: AbortSignal.timeout(2000) });
    if (!res.ok) return null;
    return Number((await res.json()).answer.count);
  } catch {
    return null;
  }
}

export const test = base.extend<{ inferredHits: void }>({
  inferredHits: [
    async ({}, use, testInfo) => {
      const before = await hits();
      await use();
      const after = await hits();
      if (before !== null && after !== null && after > before) {
        mkdirSync(dirname(INFERRED_HITS_FILE), { recursive: true });
        appendFileSync(INFERRED_HITS_FILE, `${testInfo.title}\n`);
      }
    },
    { auto: true },
  ],
});

export { expect };
