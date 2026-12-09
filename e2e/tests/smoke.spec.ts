import { expect, test } from '@playwright/test';
import { readFileSync } from 'node:fs';

// 两个前端的名字只在 web/names.json 写一次
const names = JSON.parse(readFileSync(new URL('../../web/names.json', import.meta.url), 'utf8')) as { admin: string; portal: string };

// 冒烟：Nginx → 两个前端、Nginx → crm-app（→ 数据库迁移已跑完才会起来）都通。
test('外部门户和内部后台能打开', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading')).toHaveText(names.portal);
  await expect(page).toHaveTitle(names.portal);
  await page.goto('/admin/');
  await expect(page.getByRole('heading')).toHaveText(names.admin);
  await expect(page).toHaveTitle(names.admin);
});

test('接口经过 Nginx 到 crm-app，带追踪号', async ({ request }) => {
  const res = await request.get('/api/ping');
  expect(res.ok()).toBeTruthy();
  expect((await res.json()).status).toBe('ok');
  expect(res.headers()['x-trace-id']).toMatch(/^[0-9a-f]{32}$/);
});
