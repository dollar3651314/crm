import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 后台 MT5 页面（第 2 批 B2-7）的主路径（真后端、真界面、mt5-sim 模拟器；不连真实 MT5）：
// ① 门户开户（真开到模拟器）→ 模拟器后台直接改这个账号的杠杆 → 运营点"立即同步"：按钮置灰、跑完恢复；变更记录有"手动同步 · 运营 · 成功"和这次杠杆变化；
//    提醒标签里有这条提醒，点"标已处理"；
// ② 开户时模拟器回不认识的码 → 单子"状态不明"；转"待人工核对"后客服首页待办 +1 → 点进 /mt5/open?status=MANUAL → 写原因、勾确认"标已开户"
//    → 单子已完成、账号快照、号池已用、客户站内信、审计带原因；首页待办这一条消失；
// ③ 超管在亮、暗主题 × 1440 / 1366 / 768 / 390 宽下打开每个标签：排版检查 + 截图（test-results）。
// 请求里有 MT5 密码（开户回应），不留 trace。测试数据只用 example.test 邮箱；员工名字带随机串。
test.use({ trace: 'off' });
test.setTimeout(300_000);

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const PASSWORD = 'Portal-mt5adm-pass-9';
const q = (s: string) => `'${s.replace(/'/g, "\\'")}'`;

async function simPost(path: string, body: Record<string, unknown>) {
  const res = await fetch(`${SIM}${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: AbortSignal.timeout(5000) });
  expect(res.status, `${path} ${await res.clone().text()}`).toBe(200);
}

/** 注册一个已认证客户；返回带会话的门户请求上下文和客户编号 */
async function customer(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], tag: string) {
  const portal = await playwright.request.newContext();
  const email = `mt5adm-${tag}-${Date.now()}@example.test`;
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await portal.post('/api/portal/auth/register', { data: { email, code, password: PASSWORD, country: 'TH', name: '后台MT5端到端', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  const id = Number(sql(`SELECT id FROM customer WHERE email_lc = ${q(email)};`));
  expect(id).toBeGreaterThan(0);
  // 跳过 KYC（另有 portal-kyc 用例）：开户只认已认证
  sql(`UPDATE customer SET status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE id = ${id};`);
  return { portal, id };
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

test.beforeEach(() => resetRateLimits());

test('AC-08-02 运营点"立即同步"：跑的时候按钮置灰，跑完变更记录有"手动同步 · 谁 · 成功"；模拟器后台改了杠杆，同步后变更记录、提醒都有，提醒能标已处理', async ({ browser, playwright }) => {
  const tag = randomBytes(3).toString('hex');
  const { portal, id } = await customer(playwright, tag);
  const opened = await portal.post('/api/portal/accounts', { data: { type: 'STANDARD', leverage: 100 }, timeout: 60_000 });
  const openedText = await opened.text();
  expect(opened.status(), openedText).toBe(200);
  const login0 = Number(JSON.parse(openedText).login);
  expect(JSON.parse(openedText).status, openedText).toBe('DONE');
  await portal.dispose();
  // MT5 后台（模拟器）直接把杠杆改成 200：crm 不知道，下一次同步才发现
  await simPost('/sim/admin/user', { login: login0, leverage: 200 });

  const op = seedStaff(`运营MT${tag}`, 'op');
  const ctx = await browser.newContext({ viewport: { width: 1366, height: 768 } });
  const page = await ctx.newPage();
  await login(page, op);
  await page.goto('/admin/mt5');
  await expect(page.getByRole('heading', { name: 'MT5 基础信息', exact: true, level: 1 })).toBeVisible();
  await expect(page.getByTestId('mt-overview')).toBeVisible();
  const runsBefore = Number(sql('SELECT COUNT(*) FROM mt_sync_run;'));
  const btn = page.getByTestId('mt-sync');
  await expect(btn).toBeEnabled();
  await btn.click();
  // 跑的时候置灰（"同步中…"）；跑完恢复
  await expect(btn).toBeDisabled();
  await expect(btn).toHaveText(/同步中/);
  await expect(btn).toBeEnabled({ timeout: 60_000 });
  const runId = Number(sql(`SELECT MAX(id) FROM mt_sync_run WHERE trigger_kind = 'MANUAL';`));
  expect(Number(sql('SELECT COUNT(*) FROM mt_sync_run;'))).toBeGreaterThan(runsBefore);
  expect(sql(`SELECT result FROM mt_sync_run WHERE id = ${runId};`)).toBe('OK');
  await expect(page.getByTestId('mt-sync-bar')).toContainText('成功 · 手动同步');

  // 变更记录：手动同步那一行（谁、结果），按登录号筛出这次杠杆变化
  const syncChange = sql(`SELECT id FROM mt_change WHERE kind = 'SYNC' AND order_ref = 'RUN#${runId}' AND handled_by = ${op.id};`);
  expect(Number(syncChange)).toBeGreaterThan(0);
  await page.getByRole('tab', { name: '变更记录' }).click();
  await expect(page).toHaveURL(/\/admin\/mt5\/changes$/);
  await expect(page.getByTestId(`chg-${syncChange}`)).toHaveText(`手动同步 · 运营MT${tag} · 成功`);
  await page.getByTestId('chg-login').fill(String(login0));
  await page.getByTestId('chg-login').press('Enter');
  const levChange = sql(`SELECT id FROM mt_change WHERE login = ${login0} AND kind = 'LEVERAGE' AND source = 'MT5' ORDER BY id DESC LIMIT 1;`);
  await expect(page.getByTestId(`chg-${levChange}`)).toHaveText('杠杆：100 → 200');
  await expect(page.getByTestId(`chg-${syncChange}`)).toHaveCount(0);

  // 提醒：这次变化挂在一条提醒上（同类 1 小时内会合并到同一条），点"标已处理"
  const alertId = sql(`SELECT alert_id FROM mt_change WHERE id = ${levChange};`);
  expect(sql(`SELECT status FROM mt_alert WHERE id = ${alertId};`)).toBe('OPEN');
  await page.getByRole('tab', { name: /^提醒/ }).click();
  await expect(page).toHaveURL(/\/admin\/mt5\/alerts$/);
  await page.getByTestId(`ack-${alertId}`).click();
  await expect(page.getByTestId('done')).toContainText('已标已处理');
  await expect(page.getByTestId(`ack-${alertId}`)).toHaveCount(0);
  expect(sql(`SELECT CONCAT(status, '|', ack_by) FROM mt_alert WHERE id = ${alertId};`)).toBe(`ACK|${op.id}`);
  expect(Number(sql(`SELECT COUNT(*) FROM audit_log WHERE object_type = 'mt_alert' AND object_id = '${alertId}' AND action = '处理 MT5 提醒' AND actor_type = 'STAFF' AND actor_id = ${op.id};`))).toBe(1);
  expect(id).toBeGreaterThan(0);
  await ctx.close();
});

test('AC-03-01 开户状态不明转待人工核对：客服首页待办 +1 → 点进开户单 → 写原因标已开户；单子完成、账号快照、号池已用、客户站内信、审计带原因，待办消失', async ({ browser, playwright }) => {
  const tag = randomBytes(3).toString('hex');
  const { portal, id } = await customer(playwright, tag);
  // 模拟器真开了号，但回一个不认识的码：crm 判"状态不明"，号不重发
  await simPost('/sim/faults', { path: '/api/user/add', mode: 'retcode_after', retcode: '99999 Unknown', times: 1 });
  const res = await portal.post('/api/portal/accounts', { data: { type: 'STANDARD', leverage: 100 }, timeout: 60_000 });
  const text = await res.text();
  expect(res.status(), text).toBe(200);
  expect(JSON.parse(text).status, text).toBe('UNKNOWN');
  await portal.dispose();
  const oid = sql(`SELECT id FROM mt_open_order WHERE customer_id = ${id} AND status = 'UNKNOWN';`);
  const no = sql(`SELECT order_no FROM mt_open_order WHERE id = ${oid};`);
  const login0 = sql(`SELECT login FROM mt_open_order WHERE id = ${oid};`);
  // 30 分钟还查不到才转待人工：这里直接转（定时任务另有后端测试 MtOpenDbTest）
  sql(`UPDATE mt_open_order SET status = 'MANUAL', checked_at = UTC_TIMESTAMP(3) WHERE id = ${oid};`);
  const manualN = Number(sql(`SELECT COUNT(*) FROM mt_open_order WHERE status = 'MANUAL';`));

  const cs = seedStaff(`客服MT${tag}`, 'cs');
  const ctx = await browser.newContext({ viewport: { width: 1366, height: 768 } });
  const page = await ctx.newPage();
  await login(page, cs);
  const todo = page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: `开户单 ${manualN} 张待人工核对（MT5 里查不到结果）` });
  await expect(todo).toHaveCount(1);
  await page.locator('[data-testid=home-hero], [data-testid=todo-row]').filter({ hasText: '开户单' }).getByRole('button', { name: '去核对开户单' }).click();
  await expect(page).toHaveURL(/\/admin\/mt5\/open\?status=MANUAL$/);
  await expect(page.getByRole('tab', { name: '开户单' })).toHaveAttribute('aria-selected', 'true');
  // 客服没有 MT-01：没有概览、账号这些标签
  await expect(page.getByRole('tab')).toHaveText(['开户单', '改杠杆单']);
  const row = page.locator('.dl-table tbody tr').filter({ hasText: no });
  await expect(row).toHaveCount(1);
  await row.getByTestId(`done-${oid}`).click();
  const dlg = await shownDialog(page);
  await expect(dlg).toContainText(`确认 MT5 后台查得到登录号 ${login0}？`);
  await dlg.getByLabel('原因（必填，写进审计）').fill(`MT5 后台查到 ${login0}`);
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '标已开户' }).click();
  await expect(dlg).toBeHidden();
  await expect(page.getByTestId('done')).toHaveText(`${no}：已标已开户`);
  await expect(row).toHaveCount(0);

  expect(sql(`SELECT status FROM mt_open_order WHERE id = ${oid};`)).toBe('DONE');
  expect(sql(`SELECT CONCAT(account_type_code, '|', customer_id) FROM mt_account WHERE login = ${login0};`)).toBe(`STANDARD|${id}`);
  expect(sql(`SELECT status FROM mt_login_pool WHERE login = ${login0};`)).toBe('USED');
  expect(Number(sql(`SELECT COUNT(*) FROM customer_notice WHERE customer_id = ${id} AND event = 'E-08';`))).toBe(1);
  expect(sql(`SELECT reason FROM audit_log WHERE object_type = 'mt_open_order' AND object_id = '${oid}' AND action = '人工标开户结果' AND actor_type = 'STAFF' AND actor_id = ${cs.id};`)).toBe(`MT5 后台查到 ${login0}`);

  // 回首页：这一条待办跟着少了一张（别的用例没留下待人工的单时就整条消失）
  await page.goto('/admin/home');
  await expect(page.getByTestId('home-hero').or(page.getByTestId('home-empty')).first()).toBeVisible();
  await expect(page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: `开户单 ${manualN} 张待人工核对` })).toHaveCount(0);
  await ctx.close();
});

test('后台 MT5 每个标签：亮、暗主题 × 1440 / 1366 / 768 / 390 宽排版检查（没有折断的词、挤窄的格子、溢出），截图留在 test-results', async ({ browser }) => {
  const tag = randomBytes(3).toString('hex');
  const sa = seedStaff(`超管MT${tag}`, 'sa');
  const ctx0 = await browser.newContext();
  const p0 = await ctx0.newPage();
  await login(p0, sa);
  const state = await ctx0.storageState();
  await ctx0.close();
  const tabs = ['', 'accounts', 'sync', 'alerts', 'changes', 'groups', 'pgroups', 'symbols', 'open', 'leverage'];
  for (const theme of ['light', 'dark'] as const) {
    for (const vp of [{ width: 1440, height: 900 }, { width: 1366, height: 768 }, { width: 768, height: 1024 }, { width: 390, height: 844 }]) {
      const ctx = await browser.newContext({ viewport: vp, storageState: state });
      const p = await ctx.newPage();
      await p.addInitScript((th) => localStorage.setItem('crm-admin-theme', th), theme);
      for (const tab of tabs) {
        await p.goto(tab ? `/admin/mt5/${tab}` : '/admin/mt5');
        await expect(p.locator('html')).toHaveAttribute('data-theme', theme);
        await expect(p.getByRole('heading', { name: 'MT5 基础信息', exact: true, level: 1 })).toBeVisible();
        if (tab) await expect(p.getByTestId('datalist')).toBeVisible();
        else await expect(p.getByTestId('mt-overview')).toBeVisible();
        // 同步失败的红条在整个后台顶部（MtSyncBanner），MT5 页自己的状态条一直在
        await expect(p.getByTestId('mt-sync-bar')).toBeVisible();
        await expect(p.locator('.ant-skeleton, .ant-spin-spinning')).toHaveCount(0);
        await expectNoLayoutProblems(p, `${theme} / ${vp.width} / mt5 ${tab || 'overview'}`);
        await p.screenshot({ path: test.info().outputPath(`mt5-${tab || 'overview'}-${theme}-${vp.width}.png`), fullPage: true });
      }
      await ctx.close();
    }
  }
});
