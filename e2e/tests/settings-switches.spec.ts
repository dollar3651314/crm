import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 设置 › 应急开关、设置 › 账户类型（第 2 批收尾，#46 偏离第 2、3 条改回原型）的主路径（真后端、真界面）：
// ① AC-01-06 超管关"注册"写原因 → 门户 /config 带原因、发验证码 403 REGISTER_PAUSED、注册页显示原因 → 超管再打开 → 能发码；开关两次高危审计；
// ② 两页在亮色 1440 / 390 宽下排版检查 + 截图（test-results）。
// 只关一会儿就打开；playwright 只有 1 个 worker，不影响别的用例。测试数据只用 example.test 邮箱；员工名字带随机串。
test.setTimeout(120_000);

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test.beforeEach(() => resetRateLimits());
test.afterEach(() => {
  // 用例中途失败也把注册打开，别连累后面的用例
  sql("UPDATE sys_param SET param_value = '' WHERE param_key = 'REGISTER_PAUSED';");
  sql("UPDATE sys_param SET param_value = '1' WHERE param_key = 'TRANSFER_ENABLED';");
});

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';

/** 直接问模拟器的 Web API（不经网关；同 commission.spec） */
async function simCall(path: string, init?: RequestInit) {
  const res = await fetch(`${SIM}${path}`, { ...init, signal: AbortSignal.timeout(5000) });
  expect(res.status, `${path} HTTP`).toBe(200);
  const j = (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
  expect(j.retcode, `${path} ${JSON.stringify(j)}`).toMatch(/^0 /);
  return j.answer ?? {};
}

async function codeFor(email: string): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text));
      code = m.length > 0 ? (m[m.length - 1].text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

test('AC-01-06 超管在 设置 › 应急开关 关注册（写原因、勾确认）→ 门户注册页显示原因、发不了验证码；再打开 → 能发码；开关两次都记高危审计', async ({ browser, playwright }) => {
  const tag = randomBytes(3).toString('hex');
  const sa = seedStaff(`超管SW${tag}`, 'sa');
  const why = `系统维护 ${tag}`;
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  await login(page, sa);
  await page.goto('/admin/settings/switches');
  const reg = page.getByTestId('sw-register');
  await expect(reg).toContainText('注册（含自然流量注册）');
  await page.getByTestId('sw-register-btn').click();
  let dlg = await shownDialog(page);
  await dlg.getByLabel('原因（必填，写进审计）').fill(why);
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '关掉…' }).click();
  await expect(dlg).toBeHidden();
  await expect(page.getByTestId('sw-register-reason')).toHaveText(`关闭原因（访客看到的）：${why}`);

  const portal = await playwright.request.newContext();
  const cfg = await (await portal.get('/api/portal/auth/config')).json();
  expect(cfg.registerPausedReason).toBe(why);
  const email = `sw-${tag}-${Date.now()}@example.test`;
  const refused = await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } });
  expect(refused.status()).toBe(403);
  expect((await refused.json()).code).toBe('REGISTER_PAUSED');
  expect(Number(sql(`SELECT COUNT(*) FROM customer_email_code WHERE email_lc = '${email}';`))).toBe(0);
  const visitor = await browser.newContext({ viewport: { width: 390, height: 844 } });
  const vp = await visitor.newPage();
  await vp.goto('/register');
  await expect(vp.getByTestId('register-paused')).toContainText(why);
  await visitor.close();

  await page.getByTestId('sw-register-btn').click();
  dlg = await shownDialog(page);
  await dlg.getByLabel('原因（必填，写进审计）').fill('维护完了');
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '打开', exact: true }).click();
  await expect(dlg).toBeHidden();
  await expect(page.getByTestId('sw-register-reason')).toHaveCount(0);
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  await portal.dispose();
  expect(sql(`SELECT GROUP_CONCAT(action ORDER BY id SEPARATOR '|') FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'REGISTER_PAUSED' AND actor_type = 'STAFF' AND actor_id = ${sa.id} AND high_risk = 1;`)).toBe('关闭注册|打开注册');
  await ctx.close();
});

test('第七批验收主线：恢复数据后划转开关是关的 → 客户划转 409 TRANSFER_DISABLED → 超管在 设置 › 应急开关 打开"划转 / 互转"（写原因、勾确认，高危审计）→ 客户钱包 → MT5 划转能提交', async ({ browser }) => {
  const tag = randomBytes(3).toString('hex');
  // 恢复确认后的样子：没有待确认（restore_state 没有 pending 行）、没有未了结的孤儿差异；划转开关按恢复 SQL 写成 0（deploy/crm 恢复步骤）
  expect(sql("SELECT COUNT(*) FROM restore_state WHERE pending = 1;")).toBe('0');
  expect(sql("SELECT COUNT(*) FROM recon_diff WHERE diff_type IN ('RESTORE_ORPHAN_PAYOUT', 'RESTORE_ORPHAN_DEPOSIT', 'RESTORE_ORPHAN_DEAL') AND status <> 'DONE';")).toBe('0');
  sql("UPDATE sys_param SET param_value = '0', updated_by = NULL WHERE param_key = 'TRANSFER_ENABLED';");

  // ① 客户：注册、登录，钱包 500；模拟器里开一个交易账号、登记到这个客户名下
  const email = `e2e-tsw-${Date.now()}-${tag}@example.test`;
  const cctx = await browser.newContext();
  const portal = cctx.request;
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await portal.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: 'Portal-tsw-pass-9', country: 'TH', name: '划转开关', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  const lg = await portal.post('/api/portal/auth/login', { data: { email, password: 'Portal-tsw-pass-9' } });
  expect(lg.status(), await lg.text()).toBe(200);
  const cust = sql(`SELECT id FROM customer WHERE email_lc = '${email}';`);
  expect(cust).toMatch(/^\d+$/);
  sql(`UPDATE wallet SET balance = 500.00 WHERE customer_id = ${cust} AND kind = 'MAIN';`);
  const group = `real\\\\e2etsw${tag}`;
  await simCall('/sim/groups', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ group: `real\\e2etsw${tag}` }) });
  const user = await simCall(`/api/user/add?${new URLSearchParams({ group: `real\\e2etsw${tag}`, leverage: '100', name: `tsw ${tag}`, pass_main: 'Tsw-e2e-pass-9', pass_investor: 'Tsw-e2e-view-9' })}`);
  const login0 = String(user.Login);
  expect(login0).toMatch(/^\d+$/);
  sql(`INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (${login0}, ${cust}, '${group}', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3));`);
  const transfer = () => portal.post('/api/portal/transfers/wallet-to-mt5', { data: { login: Number(login0), amount: '10.00', requestId: randomBytes(8).toString('hex') } });

  // ② 开关关着：客户划转被拒，不建单
  const refused = await transfer();
  expect(refused.status()).toBe(409);
  expect((await refused.json()).code).toBe('TRANSFER_DISABLED');
  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE customer_id = ${cust} AND type = 'WALLET_TO_MT5';`)).toBe('0');

  // ③ 超管打开"划转 / 互转"
  const sa = seedStaff(`超管TSW${tag}`, 'sa');
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  await login(page, sa);
  await page.goto('/admin/settings/switches');
  const row = page.getByTestId('sw-transfer');
  await expect(row).toContainText('划转 / 互转');
  await expect(page.getByTestId('sw-transfer-reason')).toHaveText('划转 / 互转已关闭');
  await page.getByTestId('sw-transfer-btn').click();
  const dlg = await shownDialog(page);
  await dlg.getByLabel('原因（必填，写进审计）').fill(`恢复已确认 ${tag}`);
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '打开', exact: true }).click();
  await expect(dlg).toBeHidden();
  await expect(page.getByTestId('sw-transfer-reason')).toHaveCount(0);
  await expect(page.getByTestId('done')).toHaveText('已打开"划转 / 互转"');
  expect(sql("SELECT param_value FROM sys_param WHERE param_key = 'TRANSFER_ENABLED';")).toBe('1');
  expect(sql(`SELECT CONCAT(action, '|', high_risk, '|', reason) FROM audit_log WHERE object_type = 'sys_param' AND object_id = 'TRANSFER_ENABLED' AND actor_type = 'STAFF' AND actor_id = ${sa.id} ORDER BY id DESC LIMIT 1;`))
    .toBe(`打开划转|1|恢复已确认 ${tag}`);
  await ctx.close();

  // ④ 客户再划转：能提交，建了一张钱包 → MT5 单
  const ok = await transfer();
  expect(ok.status(), await ok.text()).toBe(200);
  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE customer_id = ${cust} AND type = 'WALLET_TO_MT5';`)).toBe('1');
  await cctx.close();
});

test('设置 › 账户类型、设置 › 应急开关：亮色 1440 / 390 宽排版检查（没有折断的词、挤窄的格子、溢出），截图留在 test-results', async ({ browser }) => {
  const tag = randomBytes(3).toString('hex');
  const sa = seedStaff(`超管SWL${tag}`, 'sa');
  const ctx0 = await browser.newContext();
  const p0 = await ctx0.newPage();
  await login(p0, sa);
  const state = await ctx0.storageState();
  await ctx0.close();
  for (const vp of [{ width: 1440, height: 900 }, { width: 390, height: 844 }]) {
    const ctx = await browser.newContext({ viewport: vp, storageState: state });
    const p = await ctx.newPage();
    await p.addInitScript(() => localStorage.setItem('crm-admin-theme', 'light'));
    for (const [path, ready] of [['account-types', 'datalist'], ['switches', 'sw-card']] as const) {
      await p.goto(`/admin/settings/${path}`);
      await expect(p.locator('html')).toHaveAttribute('data-theme', 'light');
      await expect(p.getByTestId(ready)).toBeVisible();
      await expect(p.locator('.ant-skeleton, .ant-spin-spinning')).toHaveCount(0);
      await expectNoLayoutProblems(p, `light / ${vp.width} / settings ${path}`);
      await p.screenshot({ path: test.info().outputPath(`settings-${path}-light-${vp.width}.png`), fullPage: true });
    }
    await ctx.close();
  }
});
