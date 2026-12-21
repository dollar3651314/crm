import { mkdirSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';

// e2e 收尾（playwright.config.ts 的 globalTeardown，#94 审查第 1 条）：把模拟器里"后台任务调到推断实现接口"的次数（按接口分）写进
// reports/job-inferred-hits-e2e.txt，一行"接口<TAB>次数"。这些是 crm-app 定时任务发起的（带 X-Crm-Origin: job），什么时候跑和正在跑哪个用例无关，
// 所以不算到任何用例头上（fixtures.ts 只按"请求触发"的计数记用例），但照样交给覆盖检查单列一栏显示（scripts/check-coverage.mjs）。
// 读不到时：CRM_E2E_INFERRED_REQUIRED=1（CI）报错，否则不写。
const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const REQUIRED = process.env.CRM_E2E_INFERRED_REQUIRED === '1';
export const JOB_HITS_FILE = process.env.CRM_E2E_JOB_INFERRED_FILE || 'reports/job-inferred-hits-e2e.txt';

export default async function globalTeardown(): Promise<void> {
  let job: Record<string, number>;
  try {
    const res = await fetch(`${SIM}/sim/inferred-hits`, { signal: AbortSignal.timeout(5000) });
    if (!res.ok) throw new Error(`HTTP ${res.status}`);
    const j = (await res.json()).answer?.job;
    if (!j || typeof j !== 'object') throw new Error('回应里没有 job');
    job = j as Record<string, number>;
  } catch (e) {
    if (REQUIRED) throw new Error(`读不到模拟器的后台任务推断计数（${SIM}/sim/inferred-hits）：${(e as Error).message}`);
    return;
  }
  mkdirSync(dirname(JOB_HITS_FILE), { recursive: true });
  writeFileSync(JOB_HITS_FILE, Object.entries(job).map(([k, v]) => `${k}\t${Number(v)}\n`).join(''));
}
