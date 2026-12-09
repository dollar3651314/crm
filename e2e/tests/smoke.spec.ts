import { expect, test } from '@playwright/test';

// 冒烟：Nginx → 两个前端、Nginx → crm-app（→ 数据库迁移已跑完才会起来）都通。
test('门户和后台能打开', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByRole('heading')).toHaveText('客户门户');
  await page.goto('/admin/');
  await expect(page.getByRole('heading')).toHaveText('内部后台');
});

test('接口经过 Nginx 到 crm-app，带追踪号', async ({ request }) => {
  const res = await request.get('/api/ping');
  expect(res.ok()).toBeTruthy();
  expect((await res.json()).status).toBe('ok');
  expect(res.headers()['x-trace-id']).toMatch(/^[0-9a-f]{32}$/);
});
