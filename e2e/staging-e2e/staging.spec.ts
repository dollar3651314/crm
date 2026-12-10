import { expect, test } from '@playwright/test';

// staging-e2e（开发计划 07 第 2 节）：对已部署的测试环境做冒烟和门禁检查。只读，不造数据、不改任何东西。
// 令牌只从环境变量读，不打印；带令牌的请求不留 trace（playwright.staging.config.ts）。
// 测试环境开了后台 IP 白名单时，GitHub 的运行机不在白名单里，第一条就会报 IP_DENIED——这是白名单在起作用，不是用例坏了（工作流说明里写了）。
const URL_ = process.env.CRM_STAGING_URL;
const TOKEN = process.env.CRM_STAGING_TEST_ADMIN_TOKEN;
if (!URL_ || !TOKEN) throw new Error('没有 CRM_STAGING_URL 或 CRM_STAGING_TEST_ADMIN_TOKEN（GitHub staging 环境的变量和密钥）');
const H = 'X-Crm-Test-Admin';

test('测试管理员调"我是谁"：200，名字是测试管理员、没有任何权限点', async ({ request }) => {
  const r = await request.get('/api/admin/me', { headers: { [H]: TOKEN } });
  const body = await r.json();
  expect(r.status(), JSON.stringify(body)).toBe(200);
  expect(body.name).toBe('测试管理员');
  expect(body.testAdmin).toBe(true);
  expect(body.perms ?? []).toEqual([]);
});

test('不带令牌、令牌不对：401', async ({ request }) => {
  expect((await request.get('/api/admin/me')).status()).toBe(401);
  expect((await request.get('/api/admin/me', { headers: { [H]: 'not-the-token' } })).status()).toBe(401);
});

test('测试管理员调允许列表外的接口（员工列表、重置 2FA）：403', async ({ request }) => {
  const a = await request.get('/api/admin/staff', { headers: { [H]: TOKEN } });
  expect(a.status()).toBe(403);
  expect((await a.json()).code).toBe('TEST_ADMIN_FORBIDDEN');
  const b = await request.post('/api/admin/staff/1/reset-2fa', { headers: { [H]: TOKEN }, data: { reason: 'staging-e2e', confirm: true } });
  expect(b.status()).toBe(403);
});

test('伪造 X-Forwarded-For 改不了服务器认定的 IP：带伪造头和不带时结果一样；被白名单拒时回应里的 IP 不是伪造的那个', async ({ request }) => {
  const forged = '203.0.113.77';
  const plain = await request.get('/api/admin/me', { headers: { [H]: TOKEN } });
  const spoof = await request.get('/api/admin/me', { headers: { [H]: TOKEN, 'X-Forwarded-For': forged, 'X-Real-IP': forged } });
  expect(spoof.status()).toBe(plain.status());
  if (spoof.status() === 403) {
    const b = await spoof.json();
    expect(b.code).toBe('IP_DENIED');
    expect(JSON.stringify(b)).not.toContain(forged);
  }
});

test('页面截图：外部门户首页、后台登录页、后台首页（测试管理员）', async ({ page, browser }) => {
  await page.goto('/');
  await page.screenshot({ path: 'screenshots/portal-home.png', fullPage: true });
  await page.goto('/admin/login');
  await expect(page.getByLabel('邮箱')).toBeVisible();
  await page.screenshot({ path: 'screenshots/admin-login.png', fullPage: true });
  const ctx = await browser.newContext({ extraHTTPHeaders: { [H]: TOKEN } });
  const p = await ctx.newPage();
  await p.goto('/admin/home');
  await expect(p.getByTestId('me-name')).toHaveText('测试管理员');
  await p.screenshot({ path: 'screenshots/admin-home.png', fullPage: true });
  await ctx.close();
});
