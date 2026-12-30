import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 第 5 批 B5-2 主流程（真 mt5-sim 端到端，#94 审查第 1 条）：mt5-sim 造一笔开仓（IN）和一笔平仓（OUT）→ crm-app 里**真的定时任务**跑一轮
// （compose.build.yml 把算佣间隔调到 15 秒；它经 mt-gateway 调 deal/get_batch，这是模拟器"推断实现"的接口，带 X-Crm-Origin: job，
// 推断标记记在"后台任务"一栏、不算到本用例头上；AC 本身标了 dependsOnInferred）→ 按成交时刻生效的方案、链路额度给链上 A / B / C 各一条
// → 财务登录后台"佣金明细"，按成交号查到 3 条：A 1.00 / B 3.00 / C 6.00、合计 10.00；开仓那笔查不到明细。
// 造数：IB 树、方案、链路额度、账号归属段直接写库（B5-1 的界面另有用例）；用户组、产品、账号在模拟器里新建，名字带本次随机串。
test.setTimeout(180_000);

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
const FROM = "'2026-01-01 00:00:00'";

async function simPost(path: string, body: unknown) {
  const res = await fetch(`${SIM}${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: AbortSignal.timeout(5000) });
  expect(res.status, `${path} HTTP`).toBe(200);
  const j = (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
  expect(j.retcode, `${path} ${JSON.stringify(j)}`).toMatch(/^0 /);
  return j.answer ?? {};
}

/** 直接问模拟器的 Web API（不经网关；user/add 不是推断接口） */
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

/** 一位客户（直接写库），返回 id 和客户号 */
function customer(tag: string, who: string): { id: string; no: string } {
  const no = `KH-E${tag}-${who}`;
  const email = `comm-${tag}-${who.toLowerCase()}@example.test`;
  sql(`INSERT INTO customer (customer_no, email, email_lc, name, password_hash, country_code, status, ref_source, created_at, updated_at)`
    + ` VALUES (${q(no)}, ${q(email)}, ${q(email)}, ${q(`算佣E2E ${who}`)}, 'x', 'TH', 'ACTIVE', '自然流量', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3));`);
  return { id: sql(`SELECT id FROM customer WHERE customer_no = ${q(no)};`), no };
}

/** IB 节点 + 上级段（从 2026-01-01 起，不分段） */
function ib(customerId: string, parent: string | null, level: number): string {
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) VALUES (${customerId}, ${parent ?? 'NULL'}, ${level}, NULL, 'ACTIVE', ${FROM}, ${FROM});`);
  const id = sql(`SELECT id FROM ib_node WHERE customer_id = ${customerId};`);
  sql(`INSERT INTO ib_parent_log (ib_id, parent_ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (${id}, ${parent ?? 'NULL'}, NULL, NULL, 'E2E', ${FROM});`);
  return id;
}

test('AC-38-01 B5-2 主流程（真 mt5-sim）：开仓、平仓各一笔 → 定时任务真跑一轮 → 平仓那笔链上 A / B / C 各一条 1.00 / 3.00 / 6.00，开仓那笔没有明细 → 后台佣金明细按成交号查到 3 条、合计 10.00', async ({ page }) => {
  resetRateLimits();
  const tag = randomBytes(4).toString('hex');
  const group = `real\\e2ec${tag}`;
  const folder = `Forex\\E2E${tag}`;
  const symbol = `EC${tag}`.toUpperCase();

  // 1. 模拟器：用户组、产品、交易账号
  await simPost('/sim/groups', { group });
  await simPost('/sim/symbols', { symbol, contractSize: 100000, path: `${folder}\\${symbol}` });
  const user = await simApi('user/add', { group, leverage: 100, name: `comm ${tag}`, pass_main: 'Comm-e2e-pass-9', pass_investor: 'Comm-e2e-view-9' });
  const login_ = String(user.Login);
  expect(login_).toMatch(/^\d+$/);

  // 2. crm 库：产品映射、IB 树 A ─ B ─ C、交易客户（上级 C）、方案和链路额度（2026-01-01 起生效）
  sql(`INSERT INTO mt_symbol (symbol, description, path, digits, synced_at) VALUES (${q(symbol)}, 'B5-2 e2e', ${q(`${folder}\\${symbol}`)}, 5, UTC_TIMESTAMP(3));`);
  const [ca, cb, cc, trader] = [customer(tag, 'A'), customer(tag, 'B'), customer(tag, 'C'), customer(tag, 'T')];
  const a = ib(ca.id, null, 1);
  const b = ib(cb.id, a, 2);
  const c = ib(cc.id, b, 3);
  const planName = `E2E-B52-${tag}`;
  sql(`INSERT INTO rebate_plan (name, status, created_by, created_at, updated_at) VALUES (${q(planName)}, 'ACTIVE', 1, ${FROM}, ${FROM});`);
  const plan = sql(`SELECT id FROM rebate_plan WHERE name = ${q(planName)};`);
  sql(`INSERT INTO plan_version (plan_id, version_no, status, content_json, effective_from_mt5_utc, effective_from_server, effective_from_offset, created_by, created_at, updated_at)`
    + ` VALUES (${plan}, 1, 'ACTIVE', JSON_OBJECT(), ${FROM}, '2026-01-01 02:00:00', 2, 1, ${FROM}, ${FROM});`);
  const pv = sql(`SELECT id FROM plan_version WHERE plan_id = ${plan};`);
  sql(`INSERT INTO plan_rule (plan_version_id, group_name, symbol_group, symbol, cap_per_lot) VALUES (${pv}, ${q(group)}, ${q(folder)}, '', 10.00);`);
  sql(`INSERT INTO chain_quota_version (bottom_ib_id, version_no, status, origin, plan_id, content_json, effective_from_mt5_utc, effective_from_server, effective_from_offset, created_by, created_at, updated_at)`
    + ` VALUES (${c}, 1, 'ACTIVE', 'QUOTA', ${plan}, JSON_OBJECT(), ${FROM}, '2026-01-01 02:00:00', 2, 1, ${FROM}, ${FROM});`);
  const chain = sql(`SELECT id FROM chain_quota_version WHERE bottom_ib_id = ${c} AND version_no = 1;`);
  for (const [layer, id, rate] of [[1, a, '1.00'], [2, b, '3.00'], [3, c, '6.00']] as const) {
    sql(`INSERT INTO chain_quota_member (chain_version_id, ib_id, layer) VALUES (${chain}, ${id}, ${layer});`);
    sql(`INSERT INTO chain_quota (chain_version_id, group_name, symbol_group, symbol, ib_id, rate_per_lot) VALUES (${chain}, ${q(group)}, ${q(folder)}, '', ${id}, ${rate});`);
    sql(`INSERT INTO ib_plan_binding (ib_id, plan_id, effective_from_mt5_utc, effective_from_server, effective_from_offset, source, created_at) VALUES (${id}, ${plan}, ${FROM}, '2026-01-01 02:00:00', 2, 'E2E', ${FROM});`);
  }
  sql(`INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (${login_}, ${trader.id}, ${q(group)}, 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3));`);
  sql(`INSERT INTO account_attr_log (login, ib_id, effective_from_mt5_utc, effective_to_mt5_utc, source, created_at) VALUES (${login_}, ${c}, NULL, NULL, 'E2E', UTC_TIMESTAMP(3));`);
  sql(`INSERT INTO account_group_log (login, old_group, new_group, effective_from_mt5_utc, effective_to_mt5_utc) VALUES (${login_}, NULL, ${q(group)}, NULL, NULL);`);

  // 3. 模拟器里两笔成交：成交时刻取模拟器"现在 − 5 分钟"（算佣只算 MT5 现在 − 2 分钟以前的，F16）
  const now = Number((await simPost('/sim/clock', {})).Time);
  const opened = Number((await simPost('/sim/deals', { login: Number(login_), action: 0, entry: 0, symbol, volume: 10000, price: 1.1, time: now - 301 })).Deal);
  const closed = Number((await simPost('/sim/deals', { login: Number(login_), action: 1, entry: 1, symbol, volume: 10000, price: 1.1, time: now - 300 })).Deal);

  // 4. 等定时任务真跑一轮（间隔 15 秒）：平仓那笔 3 条明细，开仓那笔入库了、不计佣
  await expect.poll(() => Number(sql(`SELECT COUNT(*) FROM commission_item WHERE deal = ${closed};`)), { timeout: 120_000, intervals: [2_000] }).toBe(3);
  expect(sql(`SELECT calc_status FROM deal_calc WHERE deal = ${opened};`)).toBe('NOT_COUNTED');
  expect(Number(sql(`SELECT COUNT(*) FROM commission_item WHERE deal = ${opened};`))).toBe(0);
  // 每条记了格子、方案版本、链路版本（AC-38-01）
  expect(sql(`SELECT COUNT(*) FROM commission_item WHERE deal = ${closed} AND plan_version_id = ${pv} AND chain_version_id = ${chain} AND symbol_group = ${q(folder)};`)).toBe('3');

  // 5. 后台：财务（有 FY-05）按成交号查
  const fn = seedStaff('E2E 算佣财务', 'fn');
  await login(page, fn);
  await page.goto('/admin/commission');
  await expect(page.getByRole('heading', { name: '佣金明细' })).toBeVisible();
  await page.getByLabel('MT5 成交号').fill(String(closed));
  await page.getByRole('button', { name: '查询' }).click();
  const rows = page.locator('.ant-table-tbody tr.ant-table-row');
  await expect(rows).toHaveCount(3);
  for (const [who, amount] of [[ca, '1.00'], [cb, '3.00'], [cc, '6.00']] as const) {
    const row = rows.filter({ hasText: who.no });
    await expect(row).toHaveCount(1);
    await expect(row).toContainText(amount);
    await expect(row).toContainText(login_);
    await expect(row).toContainText('待结算');
  }
  const stats = page.getByTestId('comm-stats');
  await expect(stats).toContainText('明细条数：3');
  await expect(stats).toContainText('成交笔数：1');
  await expect(stats).toContainText('佣金合计 USDT：10.00');

  // 开仓那笔查不到（B6-9c L5 起空状态按 LB 规范分两种：筛过没结果写"没有符合筛选条件的结果"+"清除筛选"，没筛过才写"没有佣金明细"；按成交号查属于筛过）
  await page.getByLabel('MT5 成交号').fill(String(opened));
  await page.getByRole('button', { name: '查询' }).click();
  await expect(page.getByTestId('empty-filtered')).toBeVisible();
  await expect(page.getByText('没有符合筛选条件的结果', { exact: true })).toBeVisible();
});
