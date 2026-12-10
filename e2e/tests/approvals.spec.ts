import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// 审批中心（第 1 批 D2）：真的经 Nginx → crm-app → MySQL。e2e 环境没有可拨的时钟，用 SQL 改截止时间、领取时刻来模拟"过了多久"。
// 用测试审批类型（只在非生产有）：客服 I 在页面上新建一张，客服 K 审。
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

/** 列表里这张单那一行的截止一栏 */
const dueOf = (page: Page, no: string) => page.getByRole('row').filter({ has: page.getByRole('link', { name: no, exact: true }) }).getByTestId('due');

test('AC-16-53 AC-16-54 AC-16-56 新建测试审批单 → 截止前 4 小时内标橙、过截止标红 → 领取后过了 30 分钟再点通过提示"已被释放，请重新领取" → 重新领取、驳回原因必填 → 已驳回', async ({ page, browser }) => {
  resetRateLimits();
  const i = seedStaff('E2E 发起人I', 'cs');
  const k = seedStaff('E2E 客服K', 'cs');

  // ① 发起人新建一张测试审批单（只在非生产有这个按钮）
  await login(page, i);
  await page.goto('/admin/approvals');
  await page.getByRole('button', { name: '新建测试审批单' }).click();
  const dialog = page.getByRole('dialog');
  const summary = `e2e 测试单 ${Date.now()}`;
  await dialog.getByLabel('审什么（必填，最多 200 个字）').fill(summary);
  await dialog.getByRole('button', { name: /新\s*建/ }).click();
  await expect(page).toHaveURL(/\/admin\/approvals\/\d+$/);
  const id = Number(new URL(page.url()).pathname.split('/').pop());
  const no = sql(`SELECT approval_no FROM approval WHERE id = ${id};`);
  // 自己发起的单不能审
  await expect(page.getByTestId('why')).toContainText('不能审自己发起的单');

  // ② 客服 K 登录：首页待办、菜单角标有数；列表里按截止标色（服务器时间）
  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await login(p2, k);
  await expect(p2.getByTestId('home-approvals')).toBeVisible();
  for (const [shift, state, text] of [
    ['INTERVAL 5 HOUR', 'NORMAL', /^剩 4 小时/],
    ['INTERVAL 3 HOUR', 'ORANGE', /^剩 2 小时/],
    ['INTERVAL -2 MINUTE', 'RED', /^已超时 (1|2) 分钟/],
  ] as const) {
    sql(`UPDATE approval SET deadline_at_utc = UTC_TIMESTAMP(3) + ${shift} WHERE id = ${id};`);
    await p2.goto('/admin/approvals?tab=all');
    const due = dueOf(p2, no);
    await expect(due).toHaveAttribute('data-state', state);
    await expect(due).toHaveText(text);
  }
  await expect(p2.getByTestId('kpi-overdue').locator('.v')).not.toHaveText('0');

  // ③ AC-16-54：领取 → 领取时刻往前拨 31 分钟 → 点通过 → 409"已被释放，请重新领取"，页面变回待领取，没有审批步骤
  await p2.getByRole('link', { name: no, exact: true }).click();
  await p2.getByRole('button', { name: '领取这张单' }).click();
  await expect(p2.getByTestId('claim-until')).toBeVisible();
  sql(`UPDATE approval SET claimed_at = claimed_at - INTERVAL 31 MINUTE WHERE id = ${id};`);
  await p2.getByRole('button', { name: /^通\s*过$/ }).click();
  await p2.getByRole('dialog').getByRole('button', { name: /^通\s*过$/ }).click();
  await expect(p2.getByTestId('error')).toHaveText('已被释放，请重新领取');
  await expect(p2.getByRole('button', { name: '领取这张单' })).toBeVisible();
  expect(sql(`SELECT status, IFNULL(claimed_by, 'null') FROM approval WHERE id = ${id};`)).toBe('PENDING\tnull');
  expect(sql(`SELECT COUNT(*) FROM approval_step WHERE approval_id = ${id};`)).toBe('0');
  expect(sql(`SELECT actor_type, JSON_UNQUOTE(JSON_EXTRACT(after_json, '$.why')) FROM audit_log WHERE object_type = 'approval' AND object_id = '${id}' AND action = '释放';`)).toBe(
    'SYSTEM\tTIMEOUT',
  );

  // ④ AC-16-56：重新领取，驳回不写原因 → 被拦、不调接口；只写空格 → 被拦；写了原因 → 已驳回，结果里有原因
  await p2.getByRole('button', { name: '领取这张单' }).click();
  await p2.getByRole('button', { name: /^驳\s*回$/ }).click();
  const rej = p2.getByRole('dialog');
  await rej.getByRole('button', { name: /^驳\s*回$/ }).click();
  await expect(rej.getByTestId('modal-error')).toHaveText('驳回原因必填');
  await rej.getByLabel('驳回原因（必填，会告诉提交人）').fill('   ');
  await rej.getByRole('button', { name: /^驳\s*回$/ }).click();
  await expect(rej.getByTestId('modal-error')).toHaveText('驳回原因必填');
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('CLAIMED');
  await rej.getByLabel('驳回原因（必填，会告诉提交人）').fill('资料不全\n请补交');
  await rej.getByRole('button', { name: /^驳\s*回$/ }).click();
  await expect(p2.getByTestId('result')).toContainText('已驳回');
  await expect(p2.getByTestId('result')).toContainText('资料不全');
  expect(sql(`SELECT status, REPLACE(result_reason, '\\n', '|') FROM approval WHERE id = ${id};`)).toBe('REJECTED\t资料不全|请补交');
  expect(sql(`SELECT COUNT(*) FROM approval_step WHERE approval_id = ${id};`)).toBe('1');
  await ctx.close();
});
