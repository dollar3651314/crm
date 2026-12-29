import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap#1 第 1 项主流程（真界面、经 Nginx + 真 MySQL）：门户 我的 › 安全 › 改登录密码。
// 两个浏览器都登录着 → 在其中一个：我的 → 安全"修改" → 发验证码（发到本人邮箱）→ 输验证码和新密码 → 回到登录页、提示"所有设备都已退出"
// → 另一个浏览器的会话也失效 → 旧密码登录不了、新密码能登录；审计有一条"改登录密码"，密码只写"已改"。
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
  await expect(dlg.getByTestId('pwd-sent')).toBeVisible();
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
});
