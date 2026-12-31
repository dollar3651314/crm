import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap#1 第 1 项主流程（真界面、经 Nginx + 真 MySQL）：门户 我的 › 安全 › 改登录密码。
// 两个浏览器都登录着 → 在其中一个：我的 → 安全"修改" → 发验证码（发到本人邮箱）→ 输验证码和新密码 → 回到登录页、提示"所有设备都已退出"
// → 另一个浏览器的会话也失效 → 旧密码登录不了、新密码能登录；审计有一条"改登录密码"，密码只写"已改"。
// crm-pwd-notify#1：邮箱收到"你的登录密码已修改"（中英一封，时间 + IP 大致范围，没有任何链接）→ 超管在后台模拟邮箱页看得到这封（测试经理验收的路径）。
test.setTimeout(120_000);
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
const NEW_PASSWORD = 'e2e-Changed-Pass9';

/** 第 n 封以后的那封验证码邮件（注册已经发过一封） */
async function codeAfter(email: string, seen: number): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text));
      code = m.length > seen ? (m[m.length - 1].text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

async function codeCount(email: string) {
  return (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text)).length;
}

async function portalLogin(page: Page, email: string, password: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(password);
  await page.getByRole('button', { name: '登录' }).click();
}

test.beforeEach(() => resetRateLimits());

test('AC-36-04 改登录密码主流程（真界面，经 Nginx）：我的 › 安全 → 验证码 + 新密码 → 本页回登录页、另一个浏览器也被退出 → 旧密码不行、新密码能登录；审计只写"已改"；390 宽弹窗不横滑', async ({ page, browser, playwright }) => {
  const email = `pwd-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeAfter(email, 0), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();

  // 另一台设备先登录着
  const otherCtx = await browser.newContext();
  const other = await otherCtx.newPage();
  await portalLogin(other, email, E2E_PASSWORD);
  await expect(other).toHaveURL(/\/$/);

  await page.setViewportSize({ width: 390, height: 844 });
  await portalLogin(page, email, E2E_PASSWORD);
  await expect(page).toHaveURL(/\/$/);
  await page.goto('/me');
  const sec = page.getByTestId('me-security');
  await expect(sec.getByRole('heading', { level: 2, name: '安全' })).toBeVisible();
  await sec.getByTestId('pwd-open').click();
  const dlg = await shownDialog(page);
  await expect(dlg.getByText('改登录密码', { exact: true }).first()).toBeVisible();
  await expect(dlg).toContainText(email);
  await expectNoLayoutProblems(page, '改登录密码弹窗 390');
  const seen = await codeCount(email);
  // 同一邮箱刚发过注册码：门户发码"同一邮箱 60 秒 1 次"（R-01-06），第二次发码前再清一次限次（项目索引问题索引 B7-7 #146 那行，第 2 次）
  resetRateLimits();
  await dlg.getByTestId('pwd-send').click();
  // crm-e2e-sendcode#2（#307 审查 🟡3）：断言提示的文字，只看见不算（scripts/check-e2e-sendcode.mjs）
  await expect(dlg.getByTestId('pwd-sent')).toContainText('验证码已发出');
  await dlg.getByLabel('验证码').fill(await codeAfter(email, seen));
  await dlg.getByLabel('新密码', { exact: true }).fill(NEW_PASSWORD);
  await dlg.getByLabel('再输一遍新密码').fill(NEW_PASSWORD);
  await dlg.getByTestId('pwd-submit').click();
  await expect(page).toHaveURL(/\/login\?changed=1$/);
  await expect(page.getByTestId('pwd-changed')).toContainText('所有设备都已退出');

  // 另一台设备：刷新后被带去登录页
  await other.goto('/me');
  await expect(other).toHaveURL(/\/login/);
  await otherCtx.close();

  // 旧密码不行，新密码能登录
  await portalLogin(page, email, E2E_PASSWORD);
  await expect(page).toHaveURL(/\/login/);
  await expect(page.getByRole('alert')).toBeVisible();
  await portalLogin(page, email, NEW_PASSWORD);
  await expect(page).toHaveURL(/\/$/);

  const cond = `actor_type = 'CUSTOMER' AND action = '改登录密码' AND actor_id = (SELECT id FROM customer WHERE email_lc = ${q(email)})`;
  expect(sql(`SELECT COUNT(*) FROM audit_log WHERE ${cond};`)).toBe('1');
  const after = sql(`SELECT CAST(after_json AS CHAR) FROM audit_log WHERE ${cond};`);
  expect(after).toContain('已改');
  expect(after).not.toContain(NEW_PASSWORD);

  // crm-pwd-notify#1：假邮箱收到"登录密码已修改"安全通知：时间（服务器时间）、IP 大致范围（/24 或 /48）、"不是本人操作请马上联系客服"；没有任何链接、验证码、密码
  let notice = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => x.subject.includes('登录密码已修改'));
      notice = m.length ? m[m.length - 1].text : '';
      return m.length;
    }, { timeout: 30_000 })
    .toBe(1);
  expect(notice).toContain('你的 crm 门户登录密码已修改');
  expect(notice).toContain('The password for your crm portal account was changed');
  expect(notice).toMatch(/\d{4}-\d{2}-\d{2} \d{2}:\d{2}（服务器时间）/);
  expect(notice).toMatch(/IP 大致范围）：(\d+\.\d+\.\d+\.0\/24|[0-9a-f:]+::\/48)/);
  expect(notice).toContain('这不是你本人的操作？请马上联系客服。');
  expect(notice).not.toMatch(/https?:|www\.|reset/i);
  expect(notice).not.toContain(NEW_PASSWORD);

  // 测试经理的路径：超管登录后台 → 模拟邮箱 → 输客户邮箱 → 看到这封通知，卡片上没有可点的链接、没有验证码
  const sa = seedStaff('E2E 改密码通知超管', 'sa');
  const adminCtx = await browser.newContext();
  const admin = await adminCtx.newPage();
  await admin.goto('/admin/login');
  await admin.getByLabel('邮箱').fill(sa.email);
  await admin.getByLabel('密码').fill(E2E_PASSWORD);
  await admin.getByRole('button', { name: '下一步' }).click();
  await admin.getByLabel('6 位码').fill(totp(sa.secret));
  await admin.getByRole('button', { name: '登录' }).click();
  await expect(admin).toHaveURL(/\/admin\/home$/);
  await admin.getByTestId('menu-sim-mailbox').click();
  await admin.getByTestId('sim-mail-to').fill(email);
  await admin.getByTestId('sim-mail-search').click();
  const card = admin.getByTestId('sim-mail').filter({ hasText: '登录密码已修改' });
  await expect(card).toHaveCount(1);
  await expect(card.getByTestId('sim-mail-text')).toContainText('（服务器时间）');
  await expect(card.getByTestId('sim-mail-links')).toHaveCount(0);
  await expect(card.getByTestId('sim-mail-codes')).toHaveCount(0);
  await admin.screenshot({ path: 'test-results/password-changed-mail.png', fullPage: true });
  await adminCtx.close();
});
