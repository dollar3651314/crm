import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// 通知中心、审计日志页（第 1 批 D3a）：真的经 Nginx → crm-app → MySQL。
// 发起人 I 建一张测试审批单，客服 K 领取并通过 → I 的铃铛有 1 条未读 → 点铃铛进通知中心 → 点那条标已读并打开审批单 → 铃铛回到 0。
// 审计日志：超管搜得到这张单的审计；财务（不是超管，只看"资金"类）搜不到（AC-33-03 的页面一侧）。
test.setTimeout(150_000);

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test('TZ-8 TZ-9 E-39：审批通过 → 发起人铃铛 1 条未读 → 通知中心点一下标已读并打开审批单 → 铃铛 0；审计日志超管看得到、财务只看资金类看不到', async ({ page, browser }) => {
  resetRateLimits();
  const i = seedStaff('E2E 发起人N', 'cs');
  const k = seedStaff('E2E 客服KN', 'cs');
  const sa = seedStaff('E2E 审计超管N', 'sa');
  const fn = seedStaff('E2E 财务N', 'fn');

  await login(page, i);
  await page.goto('/admin/approvals');
  await page.getByRole('button', { name: '新建测试审批单' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByLabel('审什么（必填，最多 200 个字）').fill(`e2e 通知 ${Date.now()}`);
  await dialog.getByRole('button', { name: /新\s*建/ }).click();
  await expect(page).toHaveURL(/\/admin\/approvals\/\d+$/);
  const id = Number(new URL(page.url()).pathname.split('/').pop());
  const no = sql(`SELECT approval_no FROM approval WHERE id = ${id};`);
  await expect(page.getByTestId('bell')).toHaveAttribute('aria-label', '通知中心（0 条未读）');

  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await login(p2, k);
  await p2.goto(`/admin/approvals/${id}`);
  await p2.getByRole('button', { name: '领取这张单' }).click();
  await p2.getByRole('button', { name: /^通\s*过$/ }).click();
  await p2.getByRole('dialog').getByRole('button', { name: /^通\s*过$/ }).click();
  await expect(p2.getByTestId('result')).toContainText('已通过');
  expect(sql(`SELECT COUNT(*) FROM staff_notice WHERE recipient_staff_id = ${i.id} AND event_code = 'E-39';`)).toBe('1');
  await ctx.close();

  // 发起人：重新打开页面就取到未读数（平时每分钟重取一次）
  await page.goto('/admin/home');
  await expect(page.getByTestId('bell')).toHaveAttribute('aria-label', '通知中心（1 条未读）');
  await page.getByTestId('bell').click();
  await expect(page).toHaveURL(/\/admin\/notices$/);
  const text = `你发起的 测试审批 ${no} 已通过`;
  const row = page.getByRole('row').filter({ hasText: text });
  await expect(row).toHaveClass(/nt-unread/);
  await expect(page.getByTestId('kpi-unread').locator('.v')).toHaveText('1');
  await row.getByText(text).click();
  await expect(page).toHaveURL(new RegExp(`/admin/approvals/${id}$`));
  expect(sql(`SELECT COUNT(*) FROM notice_read WHERE staff_id = ${i.id};`)).toBe('1');
  await expect(page.getByTestId('bell')).toHaveAttribute('aria-label', '通知中心（0 条未读）');
  await page.goBack();
  await expect(page.getByRole('row').filter({ hasText: text })).not.toHaveClass(/nt-unread/);
  await expect(page.getByTestId('read-all')).toHaveCount(0);

  // 审计日志：超管搜"通过"看得到"通过"这条（类别"审批"）；财务只看资金类，同样的搜索没有
  const c3 = await browser.newContext();
  const p3 = await c3.newPage();
  await login(p3, sa);
  await p3.goto('/admin/audit');
  await p3.getByRole('searchbox').fill('通过');
  await p3.getByRole('searchbox').press('Enter');
  await expect(p3.locator('.au-table tbody tr.ant-table-row').filter({ hasText: `approval · ${id}` }).first()).toBeVisible();
  await c3.close();
  const c4 = await browser.newContext();
  const p4 = await c4.newPage();
  await login(p4, fn);
  await p4.goto('/admin/audit');
  await expect(p4.getByText('这段时间没有记录').or(p4.locator('.au-table tbody tr.ant-table-row').first())).toBeVisible();
  await p4.getByRole('searchbox').fill('通过');
  await p4.getByRole('searchbox').press('Enter');
  await expect(p4.getByText('这段时间没有记录')).toBeVisible();
  await c4.close();
});
