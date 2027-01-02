import { chooseOption, dropdownOption, expect, shownDialog, shownSelectDropdown, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems, expectPinnedHeadShort } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 后台第 2 批客户页面的主路径（真后端、真界面）：门户接口注册一位新客户（自然流量）→ 运营登录 → 客户列表搜到他 → 点进档案 → 改销售给销售 S
// → 销售 S 登录 → 名下客户列表里有他（只看名下）→ 档案里写跟进 → "我的跟进"列表显示这条跟进；库里销售、跟进、审计都对上。
// 另：销售 S 的会话在亮、暗两种主题（page.goto 之前写进 localStorage）× 1366×768、390×844 下打开档案，首屏能看到主按钮"写跟进"，截图留在 test-results。
// 测试数据只用 example.test 邮箱；员工名字带随机串，不是别的用例名字的前缀。
test.setTimeout(150_000);

const PASSWORD = 'Portal-b2c-pass-9';
const q = (s: string) => `'${s.replace(/'/g, "\\'")}'`;

async function register(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], email: string) {
  const portal = await playwright.request.newContext();
  expect((await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await portal.post('/api/portal/auth/register', { data: { email, code, password: PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await portal.dispose();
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

test('AC-12-01 后台客户主路径（真后端）：运营在客户列表搜到新客户 → 档案 → 改销售给 S；S 登录只看到名下客户 → 档案写跟进 → 我的跟进列表显示；亮暗主题 × 1366×768 / 390×844 首屏看得到"写跟进"', async ({ browser, playwright }) => {
  const tag = randomBytes(3).toString('hex');
  const email = `b2c-${tag}-${Date.now()}@example.test`;
  await register(playwright, email);
  const id = sql(`SELECT id FROM customer WHERE email_lc = ${q(email)};`);
  const no = sql(`SELECT customer_no FROM customer WHERE id = ${id};`);
  sql(`UPDATE customer SET name = ${q(`客户B2C${tag}`)} WHERE id = ${id};`);
  const op = seedStaff(`运营B2C${tag}`, 'op');
  const s = seedStaff(`销售B2C${tag}`, 'sl');

  // ① 运营：客户列表按客户号搜 → 一行 → 点进档案
  const opCtx = await browser.newContext({ viewport: { width: 1366, height: 768 } });
  const page = await opCtx.newPage();
  await login(page, op);
  await page.goto('/admin/customers');
  await expect(page.getByRole('heading', { name: '客户', exact: true, level: 1 })).toBeVisible();
  const search = page.getByRole('searchbox', { name: '搜客户号、邮箱、推广码（都要完整）或姓名开头' });
  const table = page.locator('.dl-table');
  // crm-batch-b#1（验收 N2.6）：先按完整邮箱（大写也认）搜到这一位，列表里邮箱打码
  await search.fill(email.toUpperCase());
  await search.press('Enter');
  await expect(table.locator('tbody tr')).toHaveCount(1);
  await expect(table.locator('tbody tr').first()).toContainText(no);
  await expect(table.locator('tbody tr').first()).not.toContainText(email);
  await search.fill(no);
  await search.press('Enter');
  await expect(table.locator('tbody tr')).toHaveCount(1);
  await expect(table.locator('tbody tr').first()).toContainText(no);
  await table.getByRole('link', { name: `客户B2C${tag}`, exact: true }).click();
  await expect(page).toHaveURL(new RegExp(`/admin/customers/${id}$`));
  const ov = page.getByTestId('cust-overview');
  await expect(ov).toContainText(no);
  // 自然流量注册（TH 没配国家规则时）进待分配池；配了规则就是某位销售——两种都不是 S
  await expect(ov.getByTestId('cust-sales')).not.toHaveText(new RegExp(`销售B2C${tag}`));

  // ② 改销售给 S（原因 + 二次确认）
  await page.getByTestId('change-sales').click();
  const dlg = await shownDialog(page);
  await dlg.getByRole('combobox', { name: '分给' }).click();
  await chooseOption(dropdownOption(await shownSelectDropdown(page), new RegExp(`^销售B2C${tag}$`)));
  await dlg.getByLabel('原因（必填，写进审计）').fill('e2e 分配');
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '改销售' }).click();
  await expect(page.getByTestId('done')).toHaveText(`已改给 销售B2C${tag}`);
  await expect(ov.getByTestId('cust-sales')).toHaveText(`销售B2C${tag}`);
  expect(sql(`SELECT sales_id FROM customer WHERE id = ${id};`)).toBe(String(s.id));
  expect(Number(sql(`SELECT COUNT(*) FROM sales_assignment_log WHERE customer_id = ${id} AND sales_id = ${s.id} AND effective_to_mt5_utc IS NULL;`))).toBe(1);
  expect(Number(sql(`SELECT COUNT(*) FROM audit_log WHERE object_type = 'customer' AND object_id = '${id}' AND action = '改销售' AND actor_type = 'STAFF' AND actor_id = ${op.id};`))).toBe(1);
  await opCtx.close();

  // ③ 销售 S：客户列表只看名下（就这一位），点进档案写跟进
  const sCtx = await browser.newContext({ viewport: { width: 1366, height: 768 } });
  const sp = await sCtx.newPage();
  await login(sp, s);
  await sp.goto('/admin/customers');
  await expect(sp.getByRole('heading', { name: '名下客户', exact: true, level: 1 })).toBeVisible();
  await expect(sp.getByTestId('scope-hint')).toHaveText('数据范围：名下 · 列表和统计只算你能看的');
  await expect(sp.getByTestId('kpi-total')).toContainText('客户总数1');
  await sp.locator('.dl-table').getByRole('link', { name: `客户B2C${tag}`, exact: true }).click();
  await sp.getByTestId('fu-add').click();
  const fu = await shownDialog(sp);
  await fu.getByLabel('跟进内容').fill(`已电话 ${tag}，周五再联系`);
  await fu.getByRole('button', { name: '保存跟进' }).click();
  await expect(sp.getByTestId('done')).toHaveText('跟进已保存');
  await expect(sp.getByTestId('fu-item').first()).toContainText(`已电话 ${tag}，周五再联系`);
  expect(Number(sql(`SELECT COUNT(*) FROM customer_follow_up WHERE customer_id = ${id} AND staff_id = ${s.id};`))).toBe(1);

  // ④ 我的跟进：这位客户的最近一次跟进
  await sp.goto('/admin/follow');
  await expect(sp.getByRole('heading', { name: '我的跟进', exact: true, level: 1 })).toBeVisible();
  await expect(sp.getByTestId('fu-last')).toHaveText(`已电话 ${tag}，周五再联系`);
  const state = await sCtx.storageState();
  await sCtx.close();

  // ⑤ 主题 × 视口：主题在 goto 之前写好；首屏看得到"写跟进"；排版检查；截图
  for (const theme of ['light', 'dark'] as const) {
    for (const vp of [{ width: 1366, height: 768 }, { width: 390, height: 844 }]) {
      const ctx = await browser.newContext({ viewport: vp, storageState: state });
      const p = await ctx.newPage();
      await p.addInitScript((th) => localStorage.setItem('crm-admin-theme', th), theme);
      await p.goto(`/admin/customers/${id}`);
      await expect(p.locator('html')).toHaveAttribute('data-theme', theme);
      await expect(p.getByTestId('cust-overview')).toBeVisible();
      await expect(p.getByTestId('fu-add')).toBeInViewport();
      const label = `${theme} / ${vp.width}×${vp.height} / 客户档案`;
      await expectNoLayoutProblems(p, label);
      await p.screenshot({ path: test.info().outputPath(`customer-${theme}-${vp.width}.png`) });
      if (vp.width === 390) console.log(`页头高 ${label}：${await expectPinnedHeadShort(p, `${label} / 页头贴顶`)}`); // crm-sticky-tabs#2 🟡4
      await p.goto('/admin/customers');
      await expect(p.getByTestId('datalist')).toBeVisible();
      await expectNoLayoutProblems(p, `${theme} / ${vp.width}×${vp.height} / 客户列表`);
      await p.screenshot({ path: test.info().outputPath(`customers-${theme}-${vp.width}.png`) });
      await ctx.close();
    }
  }
});
