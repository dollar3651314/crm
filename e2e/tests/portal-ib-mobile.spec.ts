import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap#1 第 5 项（Amos"手机端 IB 入口也补"）主流程（真界面、经 Nginx + 真 MySQL）：
// 手机宽度（390）IB 登录门户 → 底部第 4 格是"IB"（原型 tabbar；不是"消息"）→ IB 入口页 → 推广链接 → 复制客户注册链接，剪贴板里就是页面上的链接；
// 同一个人不是 IB 时底部第 4 格是"消息"、没有"IB"。1440 宽 IB 入口页也能用，两种宽度不横滑。
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

async function codeFor(email: string): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text)).pop();
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

async function portalLogin(page: Page, email: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/$/);
}

test.beforeEach(() => resetRateLimits());

test('手机宽度 IB 入口主流程（真界面，经 Nginx）：不是 IB 时底部是"消息" → 成为 IB 后底部第 4 格是"IB" → IB 入口页 → 推广链接 → 复制链接进剪贴板；390 / 1440 不横滑', async ({ page, playwright, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write']);
  const email = `ibmob-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET name = 'IB 手机测试', status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE ${cond};`);

  // ① 还不是 IB：底部第 4 格"消息"，没有"IB"
  await page.setViewportSize({ width: 390, height: 844 });
  await portalLogin(page, email);
  const tabbar = page.getByTestId('tabbar');
  await expect(tabbar.getByRole('link', { name: /^消息/ })).toBeVisible();
  await expect(tabbar.getByRole('link', { name: 'IB', exact: true })).toHaveCount(0);

  // ② 成为 IB（插 ib_node，推广码第一次打开推广链接页时生成）→ 重新进门户：底部第 4 格"IB"、没有"消息"，消息从顶栏铃铛进
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) SELECT id, NULL, 1, NULL, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`);
  await page.goto('/');
  await expect(tabbar.getByRole('link')).toHaveText(['首页', '资金', '交易账号', 'IB', '我的']);
  await expect(page.getByTestId('bell')).toBeVisible();

  // ③ IB → 入口页（佣金、推广链接、名下客户、我每手拿多少）→ 推广链接
  await tabbar.getByRole('link', { name: 'IB', exact: true }).click();
  await expect(page).toHaveURL(/\/ib$/);
  await expect(page.getByRole('heading', { level: 1, name: 'IB' })).toBeVisible();
  for (const id of ['commission', 'invite', 'ibClients', 'ibRates']) await expect(page.getByTestId(`ib-hub-${id}`)).toBeVisible();
  const [sw0, iw0] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw0, `IB 入口页 390：整页宽 ${sw0} 超过窗口 ${iw0}`).toBeLessThanOrEqual(iw0);
  await expectNoLayoutProblems(page, 'IB 入口页 390');
  await page.getByTestId('ib-hub-invite').click();
  await expect(page).toHaveURL(/\/invite$/);
  await expect(page.getByRole('heading', { level: 1, name: '推广链接' })).toBeVisible();
  await expect(tabbar.getByRole('link', { name: 'IB', exact: true })).toHaveClass(/active/);

  // ④ 复制客户注册链接：剪贴板里就是页面上的链接（/r/推广码，推广码就是库里这个 IB 的）
  const promo = sql(`SELECT n.promo_code FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.${cond};`);
  expect(promo).toMatch(/^IB[0-9A-F]{8}$/);
  const link = await page.getByTestId('promo-url').inputValue();
  expect(new URL(link).pathname).toBe(`/r/${promo}`);
  await page.getByTestId('promo-copy').click();
  await expect(page.getByText('已复制', { exact: true })).toBeVisible();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(link);

  // ⑤ 宽屏 1440：IB 入口页照样能用（顶栏本来就有这几项；底部栏不显示）
  await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto('/ib');
  await expect(page.getByTestId('ib-hub-invite')).toBeVisible();
  await expect(tabbar).toBeHidden();
  await expectNoLayoutProblems(page, 'IB 入口页 1440');
});
