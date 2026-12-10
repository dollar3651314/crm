import { expect, test } from '@playwright/test';

// staging-e2e（开发计划 07 第 2 节）：对已部署的测试环境做冒烟和门禁检查。只读，不造数据、不改任何东西。
// 令牌只从环境变量读，不打印；带令牌的请求不留 trace（playwright.staging.config.ts）。
const URL_ = process.env.CRM_STAGING_URL;
const TOKEN = process.env.CRM_STAGING_TEST_ADMIN_TOKEN;
if (!URL_ || !TOKEN) throw new Error('没有 CRM_STAGING_URL 或 CRM_STAGING_TEST_ADMIN_TOKEN（GitHub staging 环境的变量和密钥）');
// 测试环境后台 IP 白名单开没开（GitHub staging 环境的变量 CRM_STAGING_IP_ALLOWLIST，on / off，没填按 on）。
// 不把 GitHub 运行机的出口网段加进白名单（PR #10 运维安全审查 🟡②）：白名单开着时，后台接口一律该回 IP_DENIED，用例就核对这个。
const ALLOWLIST = (process.env.CRM_STAGING_IP_ALLOWLIST || 'on').toLowerCase();
if (ALLOWLIST !== 'on' && ALLOWLIST !== 'off') throw new Error(`CRM_STAGING_IP_ALLOWLIST 只能是 on 或 off（现在是 ${ALLOWLIST}）`);
const ON = ALLOWLIST === 'on';
const H = 'X-Crm-Test-Admin';
// 改数据的请求只发给不存在的对象、而且不确认（PR #10 运维安全审查 🔴2）：员工号取一个不可能存在的，confirm: false
const NO_SUCH_STAFF = 987654321;

/** 白名单开着时：403 IP_DENIED，回应里带服务器认定的 IP */
async function expectIpDenied(r: { status(): number; json(): Promise<{ code?: string; ip?: string }> }) {
  const b = await r.json();
  expect(r.status(), JSON.stringify(b)).toBe(403);
  expect(b.code).toBe('IP_DENIED');
  expect(typeof b.ip).toBe('string');
  return b;
}

test('测试管理员调"我是谁"：白名单开着 → IP_DENIED；关着 → 200，名字是测试管理员、权限点为空', async ({ request }) => {
  const r = await request.get('/api/admin/me', { headers: { [H]: TOKEN } });
  if (ON) {
    await expectIpDenied(r);
    return;
  }
  const body = await r.json();
  expect(r.status(), JSON.stringify(body)).toBe(200);
  expect(body.name).toBe('测试管理员');
  expect(body.testAdmin).toBe(true);
  // 必须有 perms 字段而且是空的（缺了也算错，PR #10 测试审查 🟢）
  expect(body.perms).toEqual([]);
});

test('不带令牌、令牌不对：白名单开着 → IP_DENIED（先查 IP）；关着 → 401', async ({ request }) => {
  for (const headers of [{}, { [H]: 'not-the-token' }]) {
    const r = await request.get('/api/admin/me', { headers });
    if (ON) await expectIpDenied(r);
    else expect(r.status()).toBe(401);
  }
});

test('测试管理员调允许列表外的接口（员工列表、重置 2FA）：白名单开着 → IP_DENIED；关着 → TEST_ADMIN_FORBIDDEN。重置 2FA 只对不存在的员工号、不确认', async ({ request }) => {
  const a = await request.get('/api/admin/staff', { headers: { [H]: TOKEN } });
  const b = await request.post(`/api/admin/staff/${NO_SUCH_STAFF}/reset-2fa`, { headers: { [H]: TOKEN }, data: { reason: 'staging-e2e 只读检查', confirm: false } });
  for (const r of [a, b]) {
    if (ON) await expectIpDenied(r);
    else {
      expect(r.status()).toBe(403);
      expect((await r.json()).code).toBe('TEST_ADMIN_FORBIDDEN');
    }
  }
});

test('伪造 X-Forwarded-For 改不了服务器认定的 IP：带伪造头和不带时结果一样；白名单开着时回应里的 IP 和不带时一样、不是伪造的那个', async ({ request }) => {
  const forged = '203.0.113.77';
  const plain = await request.get('/api/admin/me', { headers: { [H]: TOKEN } });
  const spoof = await request.get('/api/admin/me', { headers: { [H]: TOKEN, 'X-Forwarded-For': forged, 'X-Real-IP': forged } });
  expect(spoof.status()).toBe(plain.status());
  if (ON) {
    // 白名单开着时这条一定走到这里（不会因为状态码不是 403 就什么都没核对，PR #10 测试审查 🟢）
    const p = await expectIpDenied(plain);
    const f = await expectIpDenied(spoof);
    expect(f.ip).toBe(p.ip);
    expect(f.ip).not.toBe(forged);
    expect(JSON.stringify(f)).not.toContain(forged);
  } else {
    expect(spoof.status()).toBe(200);
  }
});

test('页面截图：外部门户首页、后台登录页、后台首页（测试管理员；白名单开着时是门禁页）', async ({ page, browser }) => {
  await page.goto('/');
  await page.screenshot({ path: 'screenshots/portal-home.png', fullPage: true });
  await page.goto('/admin/login');
  await expect(page.getByLabel('邮箱')).toBeVisible();
  await page.screenshot({ path: 'screenshots/admin-login.png', fullPage: true });
  const ctx = await browser.newContext({ extraHTTPHeaders: { [H]: TOKEN } });
  const p = await ctx.newPage();
  await p.goto('/admin/home');
  // 白名单开着：门禁写明 IP 不在白名单（AC-14-03），不是"连不上服务器"；关着：进得去，显示测试管理员
  if (ON) await expect(p.getByText(/不在白名单/)).toBeVisible();
  else await expect(p.getByTestId('me-name')).toHaveText('测试管理员');
  await p.screenshot({ path: 'screenshots/admin-home.png', fullPage: true });
  await ctx.close();
});
