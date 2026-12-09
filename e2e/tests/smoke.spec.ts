import { expect, test } from '../support/fixtures';
import { readFileSync } from 'node:fs';

// 两个前端的名字只在 web/names.json 写一次
const names = JSON.parse(readFileSync(new URL('../../web/names.json', import.meta.url), 'utf8')) as { admin: string; portal: string };

// 冒烟：Nginx → 两个前端、Nginx → crm-app（→ 数据库迁移已跑完才会起来）都通。
test('外部门户和内部后台能打开', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading', { level: 1 })).toHaveText(names.portal);
  await expect(page).toHaveTitle(names.portal);
  await page.goto('/admin/');
  // 后台首页跳到首页待办；左侧菜单上方是后台名字
  await expect(page).toHaveURL(/\/admin\/home$/);
  await expect(page.getByRole('navigation', { name: '主菜单' })).toContainText(names.admin);
  await expect(page.getByRole('heading', { level: 1 })).toHaveText('首页待办');
  await expect(page).toHaveTitle(names.admin);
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
  expect((await res.json()).status).toBe('ok');
  expect(res.headers()['x-trace-id']).toMatch(/^[0-9a-f]{32}$/);
});
