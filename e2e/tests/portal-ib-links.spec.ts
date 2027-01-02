import { chooseOption, dropdownOption, expect, type Page, sendRegisterCode, shownSelectDropdown, test } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-funds-list#1（Amos 2026-12-29"IB 推广链接补做"）主流程（真界面、经 Nginx + 真 MySQL）：
// IB 登录门户 → 推广链接页（原型 iblinks）同时看到"客户注册链接"（/r/推广码，二维码、复制）和"邀请下级 IB"链接 →
// 新客户在另一个浏览器里打开客户注册链接注册 → 归到这个 IB 名下（库里上级 = IB）→ IB 的"名下客户"里有他（打码邮箱）。
// IB 用接口注册 + 插 ib_node（推广码留空，第一次打开推广链接页时生成——证明页面上的码就是归属用的那个）。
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

test('AC-01-01 IB 推广链接主流程（真界面，经 Nginx）：IB 的推广链接页有客户注册链接（二维码、推广码）和邀请下级 IB 链接 → 客户用客户注册链接注册 → 上级是这个 IB → IB 名下客户里有他；1280 / 390 宽不横滑', async ({ page, browser, playwright }) => {
  const ibEmail = `iblink-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email: ibEmail, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email: ibEmail, code: await codeFor(ibEmail), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const ibCond = `email_lc = ${q(ibEmail.toLowerCase())}`;
  sql(`UPDATE customer SET name = 'IB 推广测试', status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE ${ibCond};`);
  sql(`INSERT INTO ib_node (customer_id, parent_ib_id, level, promo_code, status, became_ib_at_utc, created_at) SELECT id, NULL, 1, NULL, 'ACTIVE', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${ibCond};`);
  const ibCustomerId = sql(`SELECT id FROM customer WHERE ${ibCond};`);

  // ① IB 登录 → 导航"推广链接" → 两张卡
  await page.setViewportSize({ width: 1280, height: 900 });
  await portalLogin(page, ibEmail);
  await page.getByRole('button', { name: '推广链接' }).click();
  await expect(page.getByRole('heading', { level: 1, name: '推广链接' })).toBeVisible();
  await expect(page.getByRole('heading', { level: 2, name: '客户注册链接' })).toBeVisible();
  await expect(page.getByRole('heading', { level: 2, name: '邀请下级 IB' })).toBeVisible();
  const promo = sql(`SELECT n.promo_code FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.${ibCond};`);
  expect(promo).toMatch(/^IB[0-9A-F]{8}$/);
  await expect(page.getByTestId('promo-code')).toHaveText(promo);
  const link = await page.getByTestId('promo-url').inputValue();
  expect(new URL(link).pathname).toBe(`/r/${promo}`);
  expect(new URL(await page.getByTestId('invite-url').inputValue()).pathname).toMatch(/^\/ri\/IV[0-9A-F]{12}$/);
  await expect(page.getByTestId('promo-qr').locator('svg')).toBeVisible();
  await expect(page.getByTestId('invite-qr').locator('svg')).toBeVisible();
  await expectNoLayoutProblems(page, '推广链接 1280');
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(page.getByTestId('promo-url')).toBeVisible();
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, `推广链接 390：整页宽 ${sw} 超过窗口 ${iw}`).toBeLessThanOrEqual(iw);
  await expectNoLayoutProblems(page, '推广链接 390');

  // ② 新客户在另一个浏览器里打开客户注册链接 → 注册页带出推广码 → 注册
  const ctx = await browser.newContext({ viewport: { width: 390, height: 844 } });
  const guest = await ctx.newPage();
  const email = `viaib-${randomBytes(4).toString('hex')}@example.test`;
  await guest.goto(new URL(link).pathname);
  await expect(guest).toHaveURL(/\/register$/);
  await expect(guest.getByLabel('推广码（选填）')).toHaveValue(promo);
  // crm-e2e-sendcode#1：推荐人条先稳定（打码名出来了）再填表，免得填的时候它在重新渲染
  await expect(guest.getByTestId('referrer-bar')).toContainText('推荐人：I**');
  const country = guest.getByRole('combobox', { name: '居住国家' });
  await country.click();
  await country.fill('泰国');
  await chooseOption(dropdownOption(await shownSelectDropdown(guest), '泰国').first());
  await sendRegisterCode(guest, email);
  await guest.getByLabel('验证码').fill(await codeFor(email));
  await guest.getByLabel('密码', { exact: true }).fill(E2E_PASSWORD);
  await guest.getByRole('button', { name: /^注\s?册$/ }).click();
  await expect(guest).toHaveURL(/\/welcome$/);
  await ctx.close();
  expect(sql(`SELECT parent_ib_id FROM customer WHERE email_lc = ${q(email)};`)).toBe(ibCustomerId);
  expect(sql(`SELECT ref_source FROM customer WHERE email_lc = ${q(email)};`)).toBe('PROMO_LINK');

  // ③ IB 的名下客户里有他（打码邮箱）
  await page.setViewportSize({ width: 1280, height: 900 });
  await page.goto('/ib/clients');
  await expect(page.getByText(`${email[0]}***${email.slice(email.indexOf("@"))}`, { exact: true })).toBeVisible();
});
