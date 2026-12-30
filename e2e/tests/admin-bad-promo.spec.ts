import { dropdownOption, expect, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap-2 新 13（Amos 2026-12-30："不应该提示给客户，而是在后台标注出来就好"）：真后端、真浏览器。
// ① 客户在门户注册页手填一个格式不对的推广码（中间有空格）→ 照常"注册成功"，页面上不提推广码无效；
// ② 另一位经接口填一个没有的码、第三位不填 → 回应一样是 200；
// ③ 超管在客户列表筛"只看注册时带了无效推广码的"→ 只剩前两位，列表总数 = 行数；档案里看到填的原文和原因；不筛时三位都在。
// 测试数据只用 example.test 邮箱；名字带随机串（坏码<6 位>甲 / 乙 / 丙），按名字开头搜只搜到本用例的三位。截图 1440 / 390 放在测试输出目录。
test.setTimeout(150_000);

const PASSWORD = 'Portal-bp-pass-9';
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

async function registerByApi(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], email: string, promoCode?: string) {
  const portal = await playwright.request.newContext();
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const data: Record<string, unknown> = { email, code: await codeFor(email), password: PASSWORD, country: 'TH', lang: 'zh' };
  if (promoCode !== undefined) data.promoCode = promoCode;
  const reg = await portal.post('/api/portal/auth/register', { data });
  const text = await reg.text();
  expect(reg.status(), text).toBe(200);
  await portal.dispose();
  return text;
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

test('新 13 注册时填了无效推广码：客户照常注册、不提示；后台客户列表能筛出来（总数 = 行数），档案里看到原文和原因', async ({ page, browser, playwright }) => {
  const tag = randomBytes(3).toString('hex');
  // 名字短一点（真实客户名的长度）：长串挤在客户列里会被排版检查报"被挤成竖条"（#270 CI 第 1 次）
  const name = `坏码${tag}`;
  const eUi = `bp-ui-${tag}@example.test`;
  const eApi = `bp-api-${tag}@example.test`;
  const eNone = `bp-none-${tag}@example.test`;
  // 没有的码：格式对（IB + 8 位十六进制），库里确认没有
  let unknown = '';
  do unknown = `IB${randomBytes(4).toString('hex').toUpperCase()}`;
  while (sql(`SELECT COUNT(*) FROM ib_node WHERE promo_code = ${q(unknown)};`) !== '0');
  const spaced = `IB12 34ABCD`;

  // ① 门户真界面：手填中间带空格的码 → 注册成功，页面上没有"推广码无效"一类的字
  const portal = await browser.newPage();
  await portal.goto('/register');
  const sel = portal.getByRole('combobox', { name: '居住国家' });
  await sel.click();
  await sel.fill('泰国');
  await dropdownOption(await shownSelectDropdown(portal), '泰国').first().click();
  await portal.getByLabel('邮箱').fill(eUi);
  await portal.getByRole('button', { name: '发送验证码' }).click();
  await portal.getByLabel('验证码').fill(await codeFor(eUi));
  await portal.getByLabel('密码', { exact: true }).fill(PASSWORD);
  await portal.getByLabel('推广码（选填）').fill(spaced);
  await portal.getByRole('button', { name: /^注\s?册$/ }).click();
  await expect(portal.getByTestId('register-done')).toContainText('注册成功');
  await expect(portal).toHaveURL(/\/welcome$/);
  await expect(portal.locator('body')).not.toContainText('推广码无效');
  await expect(portal.locator('body')).not.toContainText(spaced);
  await portal.close();

  // ② 接口：没有的码、不填 → 都是 200，回应里不提推广码
  const rApi = await registerByApi(playwright, eApi, unknown.toLowerCase());
  const rNone = await registerByApi(playwright, eNone);
  for (const r of [rApi, rNone]) expect(r.toLowerCase()).not.toContain('promo');

  for (const [e, who] of [[eUi, '甲'], [eApi, '乙'], [eNone, '丙']] as const) sql(`UPDATE customer SET name = ${q(name + who)} WHERE email_lc = ${q(e)};`);
  expect(sql(`SELECT CONCAT(bad_promo_code, '|', bad_promo_reason, '|', ref_source) FROM customer WHERE email_lc = ${q(eUi)};`)).toBe(`${spaced}|BAD_FORMAT|NATURAL`);
  expect(sql(`SELECT CONCAT(bad_promo_code, '|', bad_promo_reason) FROM customer WHERE email_lc = ${q(eApi)};`)).toBe(`${unknown.toLowerCase()}|NOT_FOUND`);
  expect(sql(`SELECT COUNT(*) FROM customer WHERE email_lc = ${q(eNone)} AND bad_promo_code IS NULL AND bad_promo_reason IS NULL;`)).toBe('1');

  // ③ 后台
  const sa = seedStaff(`无效码超管${tag}`, 'sa');
  await page.setViewportSize({ width: 1440, height: 900 });
  await login(page, sa);
  await page.goto('/admin/customers');
  const search = page.getByRole('searchbox', { name: '搜客户号（完整）或姓名开头' });
  await search.fill(name);
  await search.press('Enter');
  const table = page.locator('.dl-table');
  const rows = table.locator('tbody tr.ant-table-row');
  await expect(rows).toHaveCount(3);
  await page.getByRole('combobox', { name: '无效推广码' }).click();
  await dropdownOption(await shownSelectDropdown(page), '只看注册时带了无效推广码的').click();
  await expect(rows).toHaveCount(2);
  await expect(table.getByRole('link', { name: `${name}丙`, exact: true })).toHaveCount(0);
  // 列表总数（接口回的 total）= 明细行数
  const api = await page.request.get(`/api/admin/customers?size=50&q=${encodeURIComponent(name)}&badPromo=true`);
  expect(api.status()).toBe(200);
  const body = await api.json();
  expect(body.total).toBe(body.items.length);
  expect(body.items.length).toBe(2);
  await page.screenshot({ path: test.info().outputPath('customers-bad-promo-1440.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/customers 无效推广码 1440');

  await table.getByRole('link', { name: `${name}甲`, exact: true }).click();
  await expect(page.getByTestId('cust-bad-promo')).toHaveText(`${spaced} · 格式不对（全角、中间有空格等）`);
  await page.screenshot({ path: test.info().outputPath('customer-bad-promo-1440.png'), fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(page.getByTestId('cust-bad-promo')).toBeVisible();
  await page.screenshot({ path: test.info().outputPath('customer-bad-promo-390.png'), fullPage: true });
  await expectNoLayoutProblems(page, '/customers/:id 无效推广码 390');
});
