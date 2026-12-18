import { expect, test, type Page, type Request } from '../support/fixtures';
import { readFileSync } from 'node:fs';

// 后台页面从第 1 批 B 起要登录：冒烟用测试管理员（开发计划 07；请求头 X-Crm-Test-Admin，只在测试环境认，服务器只存令牌的 SHA-256）。
// 令牌由 CI 每次随机生成（CRM_E2E_TEST_ADMIN_TOKEN），不进仓库；登录本身在 login.spec.ts 里真的走一遍。
const TEST_ADMIN_TOKEN = process.env.CRM_E2E_TEST_ADMIN_TOKEN;
if (!TEST_ADMIN_TOKEN) throw new Error('没有 CRM_E2E_TEST_ADMIN_TOKEN：后台页面冒烟要测试管理员（CI 的 e2e job 会随机生成并配好哈希）');
// trace 会记下请求头（含令牌），这个文件的用例不留 trace（PR #8 运维安全 🟡1）；CI 上传前还会按令牌原文再扫一遍（scripts/scrub-traces.sh）
test.use({ extraHTTPHeaders: { 'X-Crm-Test-Admin': TEST_ADMIN_TOKEN }, trace: 'off' });

// 两个前端的名字只在 web/names.json 写一次
const names = JSON.parse(readFileSync(new URL('../../web/names.json', import.meta.url), 'utf8')) as { admin: string; portal: string; portalBrand: string };

/**
 * 打开页面，并盯住页面自己发的 /api/ping（顶栏时区标记取偏移用）：返回请求次数的读取函数和第一次的回应。
 * 冒烟前 CI 已经等到 /api/ping 回 200，所以页面第一次请求就必须成功、整页只请求一次（PR #6 测试复审 🔴1：不靠重试和放宽等待变绿）。
 */
async function gotoWatchingPing(page: Page, path: string) {
  const isPing = (url: string) => new URL(url).pathname === '/api/ping';
  let count = 0;
  const onRequest = (r: Request) => {
    if (isPing(r.url())) count++;
  };
  page.on('request', onRequest);
  const first = page.waitForResponse((r) => isPing(r.url()));
  await page.goto(path);
  const res = await first;
  expect(res.status(), '页面第一次请求 /api/ping 就要成功').toBe(200);
  return {
    count: () => count,
    stop: () => page.off('request', onRequest),
  };
}

// 冒烟：Nginx → 两个前端、Nginx → crm-app（→ 数据库迁移已跑完才会起来）都通。
test('外部门户和内部后台能打开', async ({ page }) => {
  let ping = await gotoWatchingPing(page, '/');
  // 客户看到的是经纪商品牌，不是内部叫法"外部门户"（第 2 批 F1 起门户首页要登录，没登录落到登录页；品牌在顶栏）
  await expect(page).toHaveURL(/\/login\?next=%2F$/);
  await expect(page.getByRole('banner')).toContainText(names.portalBrand);
  await expect(page).toHaveTitle(names.portalBrand);
  // 顶栏右侧的服务器时区标记，偏移取自后端（Amos 2026-12-09 定）
  await expect(page.getByTestId('server-tz')).toHaveText(/^服务器时间 GMT\+[23]$/);
  expect(ping.count()).toBe(1);
  ping.stop();
  await expect(page.locator('body')).not.toContainText(names.portal);
  ping = await gotoWatchingPing(page, '/admin/');
  // 后台首页跳到首页待办；左侧菜单上方是后台名字
  await expect(page).toHaveURL(/\/admin\/home$/);
  await expect(page.getByRole('navigation', { name: '主菜单' })).toContainText(names.admin);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('首页待办');
  await expect(page).toHaveTitle(names.admin);
  await expect(page.getByTestId('server-tz')).toHaveText(/^服务器时间 GMT\+[23]$/);
  // 登录门禁认出了测试管理员（顶栏名字 + 标记）
  await expect(page.getByTestId('me-name')).toHaveText('测试管理员');
  expect(ping.count()).toBe(1);
  ping.stop();
});

test('后台深链接经 Nginx 回落到后台页面，点菜单能换页', async ({ page }) => {
  // 测试管理员没有任何权限点（第 1 批 D1 起每一页都按权限点显示，AC-14-01）：深链接回落到后台页面后显示"没有权限"，菜单只剩首页待办
  await page.goto('/admin/approvals');
  await expect(page.locator('header.topbar .crumb')).toHaveText('审批中心');
  await expect(page.getByText('没有权限', { exact: true })).toBeVisible();
  const nav = page.getByRole('navigation', { name: '主菜单' });
  await expect(nav.getByRole('link')).toHaveText(['首页待办']);
  await nav.getByRole('link', { name: '首页待办' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('首页待办');
});

test('接口经过 Nginx 到 crm-app，带追踪号', async ({ request }) => {
  const res = await request.get('/api/ping');
  expect(res.ok()).toBeTruthy();
  const body = await res.json();
  expect(body.status).toBe('ok');
  // 服务器时间相对 GMT 的小时数：冬令 2、夏令 3（后端按规则算，顶栏标记用它）
  expect([2, 3]).toContain(body.serverOffsetHours);
  expect(res.headers()['x-trace-id']).toMatch(/^[0-9a-f]{32}$/);
});

test('手机宽度：顶栏的服务器时区标记只显示 GMT+2（Amos 2026-12-09 定）', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 800 });
  for (const path of ['/', '/admin/home']) {
    const ping = await gotoWatchingPing(page, path);
    const tag = page.getByTestId('server-tz');
    await expect(tag).toBeVisible();
    await expect(tag.locator('.server-tz-word')).toBeHidden();
    expect((await tag.innerText()).trim()).toMatch(/^GMT\+[23]$/);
    expect(ping.count()).toBe(1);
    ping.stop();
  }
});

test('手机宽度 390：后台顶栏的页名完整显示（"MT5 基础信息"不被挤掉），语言和主题在侧栏底部（PR #6 产品复审）', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 800 });
  await page.goto('/admin/mt5');
  const crumb = page.locator('header.topbar .crumb');
  await expect(crumb).toHaveText('MT5 基础信息');
  await expect(crumb).toBeVisible();
  // 没被截断：内容宽度不超过可见宽度
  expect(await crumb.evaluate((el) => el.scrollWidth <= el.clientWidth)).toBe(true);
  await expect(page.getByRole('banner').getByRole('combobox')).toHaveCount(0);
  await page.getByRole('button', { name: '打开菜单' }).click();
  const nav = page.getByRole('navigation', { name: '主菜单' });
  await expect(nav.getByRole('combobox', { name: '语言' })).toBeVisible();
  await expect(nav.getByRole('combobox', { name: '主题' })).toBeVisible();
});
