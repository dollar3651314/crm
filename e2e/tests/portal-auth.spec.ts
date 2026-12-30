import { dropdownOption, expect, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { mailsTo, resetRateLimits, seedStaff, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 第 2 批 F1 主路径（Amos 2026-12-14"只做主流程"）：走真界面——打开推广链接 → 注册（收码、填码）→ 登录 → 首页 → "我的"。
// 请求都经 Nginx（本机 8081 → web 容器 → crm-app）。测试数据只用 example.invalid / example.test 的邮箱。
// 密码只在测试里用，不是任何真实账号的密码。
const PASSWORD = 'Portal-f1-pass-9';
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

/** 造一个 IB：经接口注册一个客户，设姓名和客户经理，再插 ib_node（推广码 IB + 8 位大写十六进制） */
async function seedIb(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], name: string, salesId: number): Promise<string> {
  const req = await playwright.request.newContext();
  const email = `f1-ib-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const code = await codeFor(email);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code, password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const promo = `IB${randomBytes(4).toString('hex').toUpperCase()}`;
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET name = ${q(name)}, sales_id = ${salesId} WHERE ${cond};`);
  sql(
    `INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) SELECT id, NULL, 1, ${q(promo)}, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`,
  );
  return promo;
}

/** 假邮箱里最新一封信里的 6 位验证码 */
async function codeFor(email: string, after = 0): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => x.id > after && /\b\d{6}\b/.test(x.text)).pop();
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

async function pickCountry(page: Page, name: string) {
  const sel = page.getByRole('combobox', { name: '居住国家' });
  await sel.click();
  await sel.fill(name);
  await dropdownOption(await shownSelectDropdown(page), name).first().click();
}

test.beforeEach(() => resetRateLimits());

test('AC-01-01 AC-01-51 主路径（真界面，经 Nginx）：推广链接 → 注册（收码、填码）→ 退出 → 登录 → 首页 → 我的（客户号分段、推荐人打码名、客户经理）', async ({ page, playwright }) => {
  const sales = seedStaff('林销售', 'sl');
  const promo = await seedIb(playwright, '张三', sales.id);
  const email = `demo-${randomBytes(3).toString('hex')}@example.invalid`;

  // ① 打开推广链接：落到注册页，推荐人条显示打码名，推广码预填
  await page.goto(`/r/${promo}`);
  await expect(page).toHaveURL(/\/register$/);
  await expect(page.getByTestId('referrer-bar')).toContainText('推荐人：张**');
  await expect(page.getByLabel('推广码（选填）')).toHaveValue(promo);

  // ② 选国家 → 填邮箱 → 发码 → 从假邮箱读码 → 填码、密码 → 注册
  await expect(page.getByLabel('邮箱')).toBeDisabled();
  await pickCountry(page, '泰国');
  await page.getByLabel('邮箱').fill(email);
  await page.getByRole('button', { name: '发送验证码' }).click();
  await expect(page.getByTestId('code-sent')).toContainText(`验证码正在发往 ${email}，5 分钟内有效；60 秒后可重发`);
  await expect(page.getByRole('button', { name: /秒后可重发/ })).toBeDisabled();
  await page.getByLabel('验证码').fill(await codeFor(email));
  await page.getByLabel('密码', { exact: true }).fill(PASSWORD);
  await page.getByRole('button', { name: /^注\s?册$/ }).click();
  await expect(page.getByTestId('register-done')).toContainText('注册成功');
  await expect(page).toHaveURL(/\/welcome$/);

  // 数据：客户挂在这个 IB 下，客户经理跟 IB 的销售，居住国家 TH
  const row = sql(
    `SELECT c.country_code, c.sales_id, n.promo_code FROM customer c JOIN ib_node n ON n.customer_id = c.parent_ib_id WHERE c.email_lc = ${q(email)};`,
  );
  expect(row).toBe(`TH\t${sales.id}\t${promo}`);

  // ③ 先退出（我的 → 退出），再用登录页登录
  await page.getByRole('link', { name: '我的' }).click();
  await page.getByTestId('logout').click();
  await expect(page).toHaveURL(/\/login$/);
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(PASSWORD);
  await page.getByRole('button', { name: /^登\s?录$/ }).click();

  // ④ 首页（未认证）："去认证" → 认证页第 1 步（F2 起是表单，原来是只读骨架页）
  await expect(page).toHaveURL(/\/$/);
  await expect(page.getByTestId('kyc-state')).toContainText('先完成身份认证');
  await expect(page.getByText('还没有 MT5 账号，认证通过后可以开户', { exact: true })).toBeVisible();
  await expect(page.getByTestId('manager').first()).toContainText(`林销售 · ${sales.email}`);
  await page.getByTestId('go-kyc').click();
  await expect(page.getByTestId('step-profile')).toBeVisible();

  // ⑤ 我的：客户号按 4-4-4 分段、复制的是原值；推荐人打码名；客户经理姓名 + 工作邮箱
  await page.getByRole('link', { name: '我的' }).click();
  const no = sql(`SELECT customer_no FROM customer WHERE email_lc = ${q(email)};`);
  await expect(page.getByTestId('customer-no')).toHaveText(`${no.slice(0, 4)} ${no.slice(4, 8)} ${no.slice(8)}`);
  await expect(page.getByText('推荐人', { exact: true }).locator('xpath=ancestor::tr')).toContainText('张**');
  await expect(page.getByTestId('manager')).toContainText(`林销售 · ${sales.email}`);
});

test('门户守卫：没登录打开 /me 去登录页，登录后回到 /me；next 指向外站时回首页', async ({ page, playwright }) => {
  const req = await playwright.request.newContext();
  const email = `demo-${randomBytes(3).toString('hex')}@example.invalid`;
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();

  await page.goto('/me');
  await expect(page).toHaveURL(/\/login\?next=%2Fme$/);
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(PASSWORD);
  await page.getByRole('button', { name: /^登\s?录$/ }).click();
  await expect(page).toHaveURL(/\/me$/);
  await page.getByTestId('logout').click();
  await expect(page).toHaveURL(/\/login$/);

  await page.goto('/login?next=%2F%2Fevil.example%2F');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(PASSWORD);
  await page.getByRole('button', { name: /^登\s?录$/ }).click();
  await expect(page).toHaveURL(/^http:\/\/127\.0\.0\.1:8081\/$|\/$/);
  expect(new URL(page.url()).host).toBe(new URL(test.info().project.use.baseURL ?? 'http://127.0.0.1:8081').host);
});

// crm-portal-logout-race#1：#242 CI（488fe6a）在上一条"点退出后到 /login"红过——到了 /login?expired=1&next=%2Fme。
// 退出前发出的请求（这里是未读数）在服务器删掉会话之后才处理、回 401，比退出的回应先到，前端就把"主动退出"当成了"会话过期"。
// 这里用 route 把这个顺序固定下来：未读数请求压住 → 点退出、退出请求真发到服务器（会话删掉）但回应压住 → 放未读数（真 401）→ 再放退出的回应。
test('门户退出竞态：退出前发出的请求在退出后回 401、比退出的回应先到，仍回 /login 并提示"已退出"，不提示"登录已过期"', async ({ page, playwright }) => {
  const req = await playwright.request.newContext();
  const email = `demo-${randomBytes(3).toString('hex')}@example.invalid`;
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();

  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(PASSWORD);
  await page.getByRole('button', { name: /^登\s?录$/ }).click();
  await expect(page).toHaveURL(/\/$/);

  const held: { unread?: import('@playwright/test').Route } = {};
  await page.route('**/api/portal/notices/unread', (route) => {
    held.unread = route; // 压住：退出前发出、等服务器删了会话再放
  });
  let serverLoggedOut = false;
  let releaseLogout!: () => void;
  const logoutHeld = new Promise<void>((r) => (releaseLogout = r));
  await page.route('**/api/portal/auth/logout', async (route) => {
    const res = await route.fetch(); // 真发到服务器：会话删掉
    serverLoggedOut = true;
    await logoutHeld; // 回应压住，等未读数的 401 先到页面
    await route.fulfill({ response: res });
  });

  await page.goto('/me');
  await expect(page.getByTestId('logout')).toBeVisible();
  await expect.poll(() => held.unread !== undefined).toBe(true);
  await page.getByTestId('logout').click();
  await expect.poll(() => serverLoggedOut).toBe(true);
  const r401 = page.waitForResponse((r) => r.url().includes('/api/portal/notices/unread'));
  await held.unread!.continue();
  expect((await r401).status(), '未读数请求是在服务器删会话之后处理的，必须是真 401').toBe(401);
  releaseLogout();

  await expect(page).toHaveURL(/\/login$/);
  await expect(page.getByTestId('logged-out')).toHaveText('已退出登录');
  await expect(page.getByTestId('expired')).toHaveCount(0);
});

test('门户排版：注册、登录、首页、我的在 390 和 1280 宽、亮和暗都不溢出、不横滑，主按钮对比度够', async ({ page, playwright }) => {
  const req = await playwright.request.newContext();
  const email = `demo-${randomBytes(3).toString('hex')}@example.invalid`;
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();

  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    for (const width of [390, 1280]) {
      await page.setViewportSize({ width, height: 844 });
      await page.context().clearCookies();
      for (const path of ['/register', '/login']) {
        await page.goto(path);
        await expect(page.locator('h1')).toBeVisible();
        await expectNoLayoutProblems(page, `${path} ${width} ${theme}`);
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `${path} ${width} 横滑`).toBe(true);
      }
      await page.getByLabel('邮箱').fill(email);
      await page.getByLabel('密码').fill(PASSWORD);
      await page.getByRole('button', { name: /^登\s?录$/ }).click();
      await expect(page.getByTestId('kyc-state')).toBeVisible();
      for (const path of ['/', '/me', '/kyc']) {
        await page.goto(path);
        await expect(page.locator('h1')).toBeVisible();
        await expectNoLayoutProblems(page, `${path} ${width} ${theme}`);
        expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `${path} ${width} 横滑`).toBe(true);
      }
    }
  }
});
