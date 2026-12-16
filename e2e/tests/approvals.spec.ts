import { expect, shownDialog, test, type Page } from '../support/fixtures';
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
  // 自己发起的单不能审：顶部提示换一个有审批中心权限的账号来领（产品审查 PR #17 🟡4）
  await expect(page.getByTestId('self-hint')).toHaveText('你自己不能审自己建的单：请用另一个有审批中心权限的账号领取');

  // ② 客服 K 登录：首页待办、菜单角标有数；列表里按截止标色（服务器时间）
  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await login(p2, k);
  // 第 1 批 D4-b 起首页待办换成原型的"现在最该做的事 + 其余待办"：审批合成一条"待领取审批单 N 张"（在 hero 或其余待办里），按钮"去审批中心领取"；菜单"首页待办"带角标
  const approvalTodo = p2.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: /待领取审批单 \d+ 张/ });
  await expect(approvalTodo).toHaveCount(1);
  await expect(p2.getByRole('button', { name: '去审批中心领取' })).toBeVisible();
  await expect(p2.getByTestId('home-badge')).toBeVisible();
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
  await (await shownDialog(p2)).getByRole('button', { name: /^通\s*过$/ }).click();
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
  const rej = await shownDialog(p2);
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

test('测试单专用区（产品审查 PR #17 🔴1、🟡3、🟡5）：新建时选"3 小时后" → 详情标橙；模拟挂起两个原因 → 已挂起；逐个解除 → 回到待领取；撤回先确认 → 已撤回', async ({ page }) => {
  resetRateLimits();
  const i = seedStaff('E2E 发起人T', 'cs');
  await login(page, i);
  await page.goto('/admin/approvals');
  await page.getByRole('button', { name: '新建测试审批单' }).click();
  const dialog = await shownDialog(page);
  await expect(dialog.getByText('自动释放要等 30 分钟：领取后 30 分钟内不提交，单子自动回到待领取。', { exact: true })).toBeVisible();
  await dialog.getByLabel('审什么（必填，最多 200 个字）').fill(`e2e 挂起 ${Date.now()}`);
  await dialog.getByText('3 小时后（看橙色）', { exact: true }).click();
  await dialog.getByRole('button', { name: /新\s*建/ }).click();
  await expect(page).toHaveURL(/\/admin\/approvals\/\d+$/);
  const id = Number(new URL(page.url()).pathname.split('/').pop());
  expect(sql(`SELECT TIMESTAMPDIFF(MINUTE, created_at, deadline_at_utc) FROM approval WHERE id = ${id};`)).toBe('180');
  await expect(page.getByTestId('due')).toHaveAttribute('data-state', 'ORANGE');

  const box = page.getByTestId('test-box');
  await expect(box).toContainText('测试用');
  await expect(box).toContainText('只在测试环境有');
  // 等原因出现在列表里要整句精确匹配：测试用区的说明文字"（风控限制、入金冲正……）"里就有"入金冲正"，子串匹配会立刻通过，
  // 接口还没提交就去查库（2026-12-11 CI 偶发"期望 2 实际 1"的根因）。弹窗在接口返回后才关，列表在接口返回后重新读详情才有这一条。
  for (const reason of ['风控限制出金', '入金冲正']) {
    await box.getByRole('button', { name: '模拟挂起' }).click();
    const d = await shownDialog(page);
    await d.getByLabel('挂起原因（必填，最多 200 个字）').fill(reason);
    await d.getByRole('button', { name: /模拟挂起/ }).click();
    await expect(d).toBeHidden();
    await expect(box.getByText(reason, { exact: true })).toBeVisible();
  }
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('SUSPENDED');
  expect(sql(`SELECT COUNT(*) FROM approval_suspend WHERE approval_id = ${id} AND removed_at_utc IS NULL;`)).toBe('2');
  await expect(page.getByTestId('suspends')).toContainText('风控限制出金');

  await box.getByRole('listitem').filter({ hasText: '风控限制出金' }).getByRole('button', { name: '解除这个原因' }).click();
  // 否定断言用正则（子串语义）：精确匹配反而变弱，"风控限制出金（已解除）"这样的残留也能通过（PR #21 审查 🟢1）
  await expect(box.getByText(/风控限制出金/)).toHaveCount(0);
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('SUSPENDED');
  await box.getByRole('button', { name: '解除这个原因' }).click();
  await expect(box).toContainText('现在没有挂起原因');
  await expect(page.getByTestId('suspends')).toHaveCount(0);
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('PENDING');
  expect(sql(`SELECT GROUP_CONCAT(action ORDER BY id) FROM audit_log WHERE object_type = 'approval' AND object_id = '${id}';`)).toBe('新建,挂起,挂起,解除挂起,解除挂起');

  // 撤回：先弹确认；取消不撤
  await page.getByRole('button', { name: /^撤\s*回$/ }).click();
  const confirm = await shownDialog(page);
  await expect(confirm.getByTestId('withdraw-confirm')).toHaveText('撤回后这张单结束，审核人不能再领取或审批，撤回不能恢复');
  await confirm.getByRole('button', { name: /取\s*消/ }).click();
  await expect(confirm).toBeHidden();
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('PENDING');
  await page.locator('#main').getByRole('button', { name: /^撤\s*回$/ }).click();
  await (await shownDialog(page)).getByRole('button', { name: /^撤\s*回$/ }).click();
  await expect(page.getByTestId('result')).toContainText('已撤回');
  expect(sql(`SELECT status FROM approval WHERE id = ${id};`)).toBe('WITHDRAWN');
  await expect(page.getByTestId('test-box')).toHaveCount(0);
});
