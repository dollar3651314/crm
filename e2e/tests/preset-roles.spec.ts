import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, totp, type Staff } from '../support/backend';

// 第 6 批 B6-8 口径总核 AC-31-01 真登录那一半（AC 层级"两者"）：7 个预置角色各建一个员工，真的经 Nginx → crm-app 登录（邮箱 + 密码 + 2FA），
// 左侧菜单和说明书 31 第 2 节一致（清单 web/admin/src/config/presetRoles.json，前端 presetRoles.test.tsx、后端 PresetRolesTest 用同一份）；
// 菜单里没有"员工与角色"的角色，直接输 /admin/staff 显示"没有权限"。不带测试管理员请求头（测的就是真登录后的 /me）。
test.setTimeout(120_000);

type Role = { code: string; name: string; menu: string[] };
const list = JSON.parse(readFileSync(new URL('../../web/admin/src/config/presetRoles.json', import.meta.url), 'utf8')) as { roles: Role[] };

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test('AC-31-01 清单里正好 7 个预置角色', () => {
  expect(list.roles.map((r) => r.code)).toEqual(['sa', 'cs', 'op', 'fn', 'rk', 'sl', 'slm']);
});

for (const r of list.roles) {
  test(`AC-31-01 ${r.name}（${r.code}）真登录：菜单是 ${r.menu.join('、')}`, async ({ browser }) => {
    resetRateLimits(); // 每个角色登录一次，7 个连着跑会碰按 IP 的登录限次
    const s = seedStaff(`E2E 预置${r.name}`, r.code);
    const ctx = await browser.newContext();
    const page = await ctx.newPage();
    try {
      await login(page, s);
      const nav = page.getByRole('navigation', { name: '主菜单' });
      // crm-sim-mailbox#1（#219）：e2e 整套是测试环境（staging profile），超管在说明书 31 的菜单之后多一项"模拟邮箱（仅测试环境）"
      // （单独一组放在最后，生产没有）；别的角色一律没有。只加不减：超管必须正好多这一项、在最后
      // crm-sim-console#1（#260）：同一组再多一项"模拟入金 / 交易（仅测试环境）"，排在模拟邮箱后面
      const expected = r.code === 'sa' ? [...r.menu, 'sim-mailbox', 'sim-console'] : r.menu;
      await expect(nav.getByRole('link')).toHaveCount(expected.length);
      const hrefs = await nav.getByRole('link').evaluateAll((as) => as.map((a) => (a.getAttribute('href') ?? '').replace(/^.*\//, '')));
      expect(hrefs).toEqual(expected);
      if (!r.menu.includes('staff')) {
        await page.goto('/admin/staff');
        await expect(page.getByText('没有权限', { exact: true })).toBeVisible();
      }
    } finally {
      await ctx.close();
    }
  });
}
