import { expect, test } from '../support/fixtures';
import { sql } from '../support/backend';
import { adminLogin, CREDS, crm, customer, portalLogin, q } from './demo-support';

// 演示数据（crm-demo-env#1，Amos 2026-12-25"没有 MT5 测试服，做一个模拟数据出来，让我将 crm 跑起来"）。
// 前面 CI 已经：带 TopUP 模拟器的 Key 重起整套 → scripts/demo-seed-ci.sh 真跑 `crm demo-seed`（账号密码只在那次输出里，另存成 CRM_DEMO_CREDS 指的 JSON）。
// 这里按 Amos 拿到输出后会做的走一遍：用打印出来的演示管理员登录后台（密码 + 2FA 密钥），看得到演示客户和待审批的单；
// 用演示客户登录门户，入金页拿到地址 → `sudo crm topup-sim deposit` 让 TopUP 模拟器发到账回调 → 门户里这笔入金到账。

test('演示数据：打印出来的演示管理员能登录后台（密码 + 2FA 密钥），看得到演示客户、待审的认证和出金', async ({ page }) => {
  expect(CREDS.customers).toHaveLength(24);
  await adminLogin(page);

  // 客户：按客户号查得到，状态对
  const anan = customer('anan');
  const list = await (await page.request.get(`/api/admin/customers?size=10&q=${anan.customerNo}`)).json();
  expect(list.items.map((x: { customerNo?: string; no?: string }) => x.customerNo ?? x.no)).toContain(anan.customerNo);
  // 待审批：3 个认证、1 笔出金（Jose）；已打款的 2 笔出金不在待审里
  const rows: { type: string; status: string; summary?: string }[] = (await (await page.request.get('/api/admin/approvals?tab=all')).json()).rows;
  const pending = rows.filter((r) => r.status === 'PENDING');
  expect(pending.filter((r) => r.type === 'KYC' && ['dara', 'hana', 'rizky'].some((k) => (r.summary ?? '').includes(customer(k).customerNo)))).toHaveLength(3);
  expect(pending.filter((r) => r.type === 'WITHDRAW' && (r.summary ?? '').includes('Jose Santos'))).toHaveLength(1);
  // 库里：两笔演示出金已完成（TopUP 模拟器打款、回调到账）
  const done = sql(
    `SELECT COUNT(*) FROM fund_tx f JOIN customer c ON c.id = f.customer_id WHERE f.type = 'WITHDRAW' AND f.status = 'DONE' AND c.email_lc IN (${q('anan@demo.example.test')}, ${q('wei@demo.example.test')});`,
  );
  expect(done).toBe('2');
});

test('演示数据：演示客户登录门户 → 入金页拿到地址 → crm topup-sim deposit → TopUP 模拟器发到账回调 → 门户里这笔入金到账', async ({ page }) => {
  const ploy = customer('ploy');
  await portalLogin(page, ploy.email);
  const before = Number((await (await page.request.get('/api/portal/auth/me')).json()).mainBalance);
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-address')).toBeVisible();

  const out = crm('topup-sim', 'deposit', ploy.customerNo, '123.45');
  expect(out).toContain('✓ 已发到账回调，crm-app 收下了');

  await expect
    .poll(async () => Number((await (await page.request.get('/api/portal/auth/me')).json()).mainBalance), { timeout: 20_000 })
    .toBeCloseTo(before + 123.45, 2);
  // 门户首页的钱包余额（入金页的"最近入金"卡片下一批才有列表，不在这里断言）
  await page.goto('/');
  await expect
    .poll(async () => Number((await page.getByTestId('wallet').textContent()) ?? 'NaN'), { timeout: 20_000 })
    .toBeCloseTo(before + 123.45, 2);

  // 拒绝：客户号不对 → 模拟器不发、余额不变
  let failed = '';
  try {
    crm('topup-sim', 'deposit', 'CNOSUCH0000', '10');
  } catch (e) {
    failed = String((e as { stdout?: string }).stdout ?? '');
  }
  expect(failed).toContain('还没在门户的入金页取过地址');
  expect(Number((await (await page.request.get('/api/portal/auth/me')).json()).mainBalance)).toBeCloseTo(before + 123.45, 2);
});
