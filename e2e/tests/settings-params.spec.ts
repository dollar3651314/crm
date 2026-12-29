import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// 设置 › 系统参数（crm-proto-gap#1 第 4 项）的主流程（真后端、真界面，经 Nginx）：
// ① 第一次迁移：栈启动时已把 .env 的值导入后台（sys_param 有行、审计有"导入系统参数"，经办人系统、高危），页面来源写"后台"；
// ② 超管把 TH 加进不接受的国家（写原因、勾确认）→ 立即生效：门户 /config 带 TH、用 TH 发注册验证码 400 COUNTRY_EXCLUDED；记一条高危审计"改系统参数"；
// ③ 认不出的代码（XX）被拒、弹窗里写出来，值和审计都不变；④ 1440 / 390 宽排版检查。
// 用例前后把国家清单还原成原来的值（playwright 只有 1 个 worker，不影响别的用例）。
test.setTimeout(120_000);

const KEY = 'registration.excluded-countries';
let original = '';

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test.beforeEach(() => {
  resetRateLimits();
  original = sql(`SELECT param_value FROM sys_param WHERE param_key = '${KEY}';`).trim();
});
test.afterEach(() => {
  if (original) sql(`UPDATE sys_param SET param_value = '${original}' WHERE param_key = '${KEY}';`);
});

test('系统参数主流程：已从 .env 导入（来源后台、导入审计）→ 超管把 TH 加进不接受国家 → 门户立即按新清单拒绝 TH、记高危审计；认不出的代码被拒、不改值；1440 / 390 排版', async ({ browser, playwright }) => {
  // ① 第一次迁移：栈启动时导入过
  expect(original, '启动时应已把 CRM_EXCLUDED_COUNTRIES 导入 sys_param').toContain('KP');
  expect(Number(sql("SELECT COUNT(*) FROM audit_log WHERE action = '导入系统参数' AND actor_type = 'SYSTEM' AND high_risk = 1;"))).toBeGreaterThanOrEqual(4);

  const tag = randomBytes(3).toString('hex');
  const sa = seedStaff(`超管PA${tag}`, 'sa');
  const ctx = await browser.newContext({ viewport: { width: 1440, height: 900 } });
  const page = await ctx.newPage();
  await login(page, sa);
  await page.goto('/admin/settings/params');
  const row = page.getByTestId('param-countries');
  await expect(row).toContainText('不接受的国家 / 地区');
  await expect(row.getByTestId('param-source')).toHaveText('后台');
  await expect(page.getByTestId('param-accounts')).toContainText('5 个');
  await expect(page.getByTestId('param-claim')).toContainText('分钟');
  await expectNoLayoutProblems(page, '系统参数 1440');

  const audits0 = Number(sql(`SELECT COUNT(*) FROM audit_log WHERE action = '改系统参数' AND object_id = '${KEY}';`));
  // ③ 认不出的代码：弹窗里写出来，值不变、审计不变
  await row.getByTestId('param-edit').click();
  let dlg = await shownDialog(page);
  await dlg.getByTestId('param-input').fill(`${original},XX`);
  await dlg.getByLabel('原因（必填，写进审计）').fill(`试试 ${tag}`);
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '保存' }).click();
  await expect(dlg).toContainText('认不出的国家 / 地区代码：XX');
  await dlg.getByRole('button', { name: /取\s*消/ }).click();
  await expect(dlg).toBeHidden();
  expect(sql(`SELECT param_value FROM sys_param WHERE param_key = '${KEY}';`).trim()).toBe(original);
  expect(Number(sql(`SELECT COUNT(*) FROM audit_log WHERE action = '改系统参数' AND object_id = '${KEY}';`))).toBe(audits0);

  // ② 加上 TH
  await row.getByTestId('param-edit').click();
  dlg = await shownDialog(page);
  await dlg.getByTestId('param-input').fill(`${original}, th`);
  await dlg.getByLabel('原因（必填，写进审计）').fill(`e2e 加 TH ${tag}`);
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '保存' }).click();
  await expect(dlg).toBeHidden();
  await expect(page.getByTestId('done')).toContainText('已保存：不接受的国家 / 地区');
  await expect(row.getByTestId('param-codes')).toContainText('TH');
  expect(sql(`SELECT param_value FROM sys_param WHERE param_key = '${KEY}';`).trim().split(',')).toContain('TH');
  expect(sql(`SELECT high_risk, reason FROM audit_log WHERE action = '改系统参数' AND object_id = '${KEY}' ORDER BY id DESC LIMIT 1;`)).toContain(`e2e 加 TH ${tag}`);

  const portal = await playwright.request.newContext();
  const cfg = await (await portal.get('/api/portal/auth/config')).json();
  expect(cfg.excludedCountries).toContain('TH');
  const email = `pa-${tag}-${Date.now()}@example.test`;
  const refused = await portal.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } });
  expect(refused.status()).toBe(400);
  expect((await refused.json()).code).toBe('COUNTRY_EXCLUDED');
  await portal.dispose();

  // ④ 390 宽（同一个会话，缩窗口重开）
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/admin/settings/params');
  await expect(page.getByTestId('param-card')).toBeVisible();
  const [sw, iw] = await page.evaluate(() => [document.documentElement.scrollWidth, window.innerWidth]);
  expect(sw, '390 宽不横滑').toBeLessThanOrEqual(iw);
  await expectNoLayoutProblems(page, '系统参数 390');
  await ctx.close();
});
