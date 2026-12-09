import { expect, test } from '../support/fixtures';
import { readFileSync } from 'node:fs';

// 两个前端的名字只在 web/names.json 写一次
const names = JSON.parse(readFileSync(new URL('../../web/names.json', import.meta.url), 'utf8')) as { admin: string; portal: string; portalBrand: string };

// 冒烟：Nginx → 两个前端、Nginx → crm-app（→ 数据库迁移已跑完才会起来）都通。
test('外部门户和内部后台能打开', async ({ page }) => {
  await page.goto('/');
  // 客户看到的是经纪商品牌，不是内部叫法"外部门户"
  await expect(page.getByRole('heading', { level: 1 })).toHaveText(names.portalBrand);
  await expect(page).toHaveTitle(names.portalBrand);
  // 顶栏右侧的服务器时区标记，偏移取自后端（Amos 2026-12-09 定）
  await expect(page.getByTestId('server-tz')).toHaveText(/^服务器时间 GMT\+[23]$/, { timeout: 15_000 });
  await expect(page.locator('body')).not.toContainText(names.portal);
  await page.goto('/admin/');
  // 后台首页跳到首页待办；左侧菜单上方是后台名字
  await expect(page).toHaveURL(/\/admin\/home$/);
  await expect(page.getByRole('navigation', { name: '主菜单' })).toContainText(names.admin);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('首页待办');
  await expect(page).toHaveTitle(names.admin);
  await expect(page.getByTestId('server-tz')).toHaveText(/^服务器时间 GMT\+[23]$/, { timeout: 15_000 });
});

test('后台深链接经 Nginx 回落到后台页面，点菜单能换页', async ({ page }) => {
  await page.goto('/admin/approvals');
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('审批中心');
  await page.getByRole('link', { name: '员工与角色' }).click();
  await expect(page).toHaveURL(/\/admin\/staff$/);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('员工与角色');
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
    await page.goto(path);
    const tag = page.getByTestId('server-tz');
    await expect(tag).toBeVisible({ timeout: 15_000 });
    await expect(tag.locator('.server-tz-word')).toBeHidden();
    expect((await tag.innerText()).trim()).toMatch(/^GMT\+[23]$/);
  }
});
