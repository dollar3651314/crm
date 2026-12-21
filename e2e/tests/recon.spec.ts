import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 第 6 批 B6-2 主流程（真 mt5-sim 端到端，任务书 -2"AC 证明用例模拟器真接口至少一条"）：
// 模拟器建组、账号，造一笔余额类成交（备注 CRM#单号、金额 90.00，成交时间落在过去的某一天 D）→ crm 库里两张"已完成"的划转单（100.00 那张对得上单号、
// 50.00 那张 MT5 没有）→ 给 D 开一个日闸 → crm-app 里**真的夜间任务链**（每分钟一轮）推进 D：①整天补拉（经网关调模拟器 deal/get_batch）→ ②日结 → ③对账
// → 对账批次"一致 0、差异 2"，差异"金额不一致 100.00 / 90.00"（AC-13-54）、"crm 完成但 MT5 没有 50.00"（AC-13-53），钱包不变 → 财务首页有"对账差异待处理"待办。
// D 取 2025 年 1～2 月里随机一天（不碰夏令时；本机库复用时错开），只动本次随机出来的账号和单号。
test.setTimeout(240_000);

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

async function simPost(path: string, body: unknown) {
  const res = await fetch(`${SIM}${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: AbortSignal.timeout(5000) });
  expect(res.status, `${path} HTTP`).toBe(200);
  const j = (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
  expect(j.retcode, `${path} ${JSON.stringify(j)}`).toMatch(/^0 /);
  return j.answer ?? {};
}

async function simApi(command: string, params: Record<string, string | number>) {
  const qs = new URLSearchParams(Object.entries(params).map(([k, v]) => [k, String(v)]));
  const res = await fetch(`${SIM}/api/${command}?${qs}`, { signal: AbortSignal.timeout(5000) });
  expect(res.status, `${command} HTTP`).toBe(200);
  const j = (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
  expect(j.retcode, `${command} ${JSON.stringify(j)}`).toMatch(/^0 /);
  return j.answer ?? {};
}

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test('AC-13-53 AC-13-54 B6-2 主流程（真 mt5-sim）：夜间任务链真跑 D 日 → 第 ③ 步对账出"金额不一致 100.00 / 90.00"和"crm 完成但 MT5 没有"，钱包不变 → 财务首页有对账差异待办', async ({ page }) => {
  resetRateLimits();
  const tag = randomBytes(4).toString('hex');
  const group = `real\\e2er${tag}`;
  const offset = parseInt(tag, 16) % 50;
  const day = new Date(Date.UTC(2025, 0, 5 + offset));
  const ymd = day.toISOString().slice(0, 10);
  const yymmdd = ymd.slice(2).replace(/-/g, '');
  // 冬令时服务器时间 = UTC + 2：D 日服务器 12:00 = UTC 10:00；deal 的 time 是服务器时间秒数（墙上时间当 UTC 数）
  const noonServer = Date.UTC(day.getUTCFullYear(), day.getUTCMonth(), day.getUTCDate(), 12, 0, 0) / 1000;
  const utc10 = `'${ymd} 10:00:00'`;

  // 1. 模拟器：用户组、交易账号；crm 库：客户、账号
  await simPost('/sim/groups', { group });
  const user = await simApi('user/add', { group, leverage: 100, name: `recon ${tag}`, pass_main: 'Recon-e2e-pass-9', pass_investor: 'Recon-e2e-view-9' });
  const login_ = String(user.Login);
  expect(login_).toMatch(/^\d+$/);
  const no = `KH-R${tag}`;
  const email = `recon-${tag}@example.test`;
  sql(`INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)`
    + ` VALUES (${q(no)}, ${q(email)}, ${q(email)}, ${q(`对账E2E ${tag}`)}, 'x', 'TH', 'ACTIVE', '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  const cust = sql(`SELECT id FROM customer WHERE customer_no = ${q(no)};`);
  sql(`INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (${login_}, ${cust}, ${q(group)}, 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3));`);

  // 2. crm 两张已完成的划转单（D 日 UTC 10:00 完成）：钱包→MT5 100.00、MT5→钱包 50.00
  const seq = 1_000_000 + (parseInt(tag, 16) % 8_000_000);
  const w2m = `W2M-${yymmdd}-${seq}`;
  const m2w = `M2W-${yymmdd}-${seq}`;
  for (const [txNo, type, amount] of [[w2m, 'WALLET_TO_MT5', '100.00'], [m2w, 'MT5_TO_WALLET', '50.00']] as const) {
    sql(`INSERT INTO fund_tx (tx_no, type, status, customer_id, login, amount, created_at, updated_at) VALUES (${q(txNo)}, ${q(type)}, 'DONE', ${cust}, ${login_}, ${amount}, ${utc10}, ${utc10});`);
  }
  const walletBefore = sql(`SELECT COALESCE(SUM(balance), 0) FROM wallet WHERE customer_id = ${cust};`);

  // 3. 模拟器：钱包→MT5 那张在 MT5 只入了 90.00（余额类成交，备注 CRM#单号，D 日服务器 12:00）
  await simPost('/sim/deals', { login: Number(login_), action: 2, entry: 0, symbol: '', volume: 0, profit: 90, comment: `CRM#${w2m}`, time: noonServer });

  // 4. 给 D 开日闸：夜间任务链每分钟一轮，把"更早、日闸还没关的天"也推进（B6-1 dueDays）
  sql(`INSERT INTO day_gate (server_day, status) VALUES (${q(ymd)}, 'OPEN') ON DUPLICATE KEY UPDATE status = status;`);
  await expect.poll(() => sql(`SELECT IFNULL(MAX(CONCAT_WS(' ', status, match_count, diff_count)), '-') FROM recon_batch WHERE server_day = ${q(ymd)} AND party = 'MT5';`),
    { timeout: 200_000, intervals: [3_000] }).toBe('DONE 0 2');
  expect(sql(`SELECT status FROM nightly_run WHERE server_day = ${q(ymd)} AND step = 3;`)).toBe('DONE');
  // B6-4 起第 ③ 步也跑 TopUP 入金对账；e2e 没配 TopUP 地址，每个客户都查失败、不判（覆盖 0 / M）
  expect(sql(`SELECT detail FROM nightly_run WHERE server_day = ${q(ymd)} AND step = 3;`)).toMatch(/^MT5：一致 0、差异 2；TopUP 入金：覆盖 0 \/ \d+ 个客户、一致 0、差异 0；TopUP 出金：覆盖 \d+ \/ \d+ 张、一致 \d+、差异 \d+$/);

  // 5. 差异：两边金额写清；钱包不自动变
  expect(sql(`SELECT CONCAT_WS(' ', diff_type, crm_amount, IFNULL(party_amount, '-'), customer_id, login, status) FROM recon_diff WHERE server_day = ${q(ymd)} AND party = 'MT5' AND ref_no = ${q(w2m)};`))
    .toBe(`AMOUNT_MISMATCH 100.00 90.00 ${cust} ${login_} OPEN`);
  expect(sql(`SELECT CONCAT_WS(' ', diff_type, crm_amount, IFNULL(party_amount, '-'), customer_id, login, status) FROM recon_diff WHERE server_day = ${q(ymd)} AND party = 'MT5' AND ref_no = ${q(m2w)};`))
    .toBe(`MT5_MISSING 50.00 - ${cust} ${login_} OPEN`);
  expect(sql(`SELECT COALESCE(SUM(balance), 0) FROM wallet WHERE customer_id = ${cust};`)).toBe(walletBefore);

  // 6. 财务（有 ZJ-06）首页：对账差异待处理
  const fn = seedStaff('E2E 对账财务', 'fn');
  await login(page, fn);
  await expect(page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: /\d+ 条对账差异待处理/ })).toHaveCount(1);
});
