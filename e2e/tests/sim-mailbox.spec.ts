import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 模拟邮箱（仅测试环境，crm-sim-mailbox#1）主流程：真的经 Nginx → crm-app → compose 内网 → mt5-sim 的假邮箱。
// 门户发一个注册验证码 → 超管登录后台 → 左侧菜单"模拟邮箱（仅测试环境）"→ 输邮箱查看 → 卡片上的验证码和假邮箱里的一样 →
// 用这个验证码在门户注册成功（测试经理要做的事）→ 审计里有这次查看。财务（非超管）没有这个菜单，直接输网址"没有这个页面"、接口 403。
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

test('crm-sim-mailbox#1 超管在后台模拟邮箱看到门户注册验证码 → 用它注册成功 → 记审计；财务没有菜单、直接进是"没有这个页面"、接口 403', async ({ page, browser, playwright }) => {
  resetRateLimits();
  const email = `simmail-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  // 等信进假邮箱（发件箱定时任务发出）
  await expect.poll(async () => (await mailsTo(email)).length, { timeout: 30_000 }).toBeGreaterThan(0);
  const real = ((await mailsTo(email)).pop()!.text.match(/(?<![A-Za-z0-9_-])\d{6}(?![A-Za-z0-9_-])/) ?? [''])[0];
  expect(real).toMatch(/^\d{6}$/);

  const sa = seedStaff('E2E 模拟邮箱超管', 'sa');
  await login(page, sa);
  // crm-simmail-click#1：进页面会自动查一次（?to= 空）。先等它回来再填邮箱、点"查看"，点完等带邮箱的那次回来再断言
  // （以前没等：自动查还没回来时按钮在 loading，antd 把点击吞掉，带邮箱的请求没发出去，审计只有 1 条——第 46 行偶发红）
  const isMailQuery = (to: string) => (r: { url(): string; request(): { method(): string } }) => {
    const u = new URL(r.url());
    return u.pathname === '/api/admin/sim-mailbox' && r.request().method() === 'GET' && u.searchParams.get('to') === to;
  };
  const first = page.waitForResponse(isMailQuery(''));
  await page.getByTestId('menu-sim-mailbox').click();
  await expect(page).toHaveURL(/\/admin\/sim-mailbox$/);
  expect((await first).status()).toBe(200);
  await expect(page.getByTestId('sim-mail-search')).toHaveAttribute('aria-busy', 'false');
  await page.getByTestId('sim-mail-to').fill(email);
  const byEmail = page.waitForResponse(isMailQuery(email));
  await page.getByTestId('sim-mail-search').click();
  expect((await byEmail).status()).toBe(200);
  const card = page.getByTestId('sim-mail').first();
  await expect(card.getByTestId('sim-mail-codes')).toContainText(real);
  await expect(card).toContainText(email);
  await page.screenshot({ path: 'test-results/sim-mailbox.png', fullPage: true });

  // 测试经理拿着页面上的验证码去门户注册
  const shown = (await card.getByTestId('sim-mail-codes').innerText()).match(/\d{6}/)![0];
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: shown, password: 'Sim-mail-pass-9', country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  expect(Number(sql(`SELECT COUNT(*) FROM audit_log WHERE action = '查看模拟邮箱' AND actor_type = 'STAFF' AND actor_id = ${sa.id};`))).toBeGreaterThanOrEqual(2);

  // 财务：菜单里没有，直接打开地址"没有这个页面"，接口 403
  const fn = seedStaff('E2E 模拟邮箱财务', 'fn');
  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await login(p2, fn);
  await expect(p2.getByTestId('menu-sim-mailbox')).toHaveCount(0);
  await p2.goto('/admin/sim-mailbox');
  await expect(p2.getByText('没有这个页面', { exact: true })).toBeVisible();
  expect((await p2.request.get(`/api/admin/sim-mailbox?to=${encodeURIComponent(email)}`)).status()).toBe(403);
  await ctx.close();
});
