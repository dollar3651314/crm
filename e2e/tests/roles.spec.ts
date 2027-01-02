import { chooseOption, expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, base32, mailsTo, nextStep, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// W⑭-1 / AC-14-01 主路径（第 1 批 D1，说明书 14）：真的经 Nginx → crm-app → MySQL / Redis，邀请信发到 mt5-sim 的假邮箱。不带测试管理员请求头。
// 超管复制"财务"为"财务助理"、只留 ZJ-01 → 新建员工 F9（财务助理）→ F9 用邀请链接设密码、绑 2FA、登录 → 只看到首页和资金管理 →
// 超管把 F9 改成"财务" → F9 下一次点击提示"权限已变更"、菜单多出审批中心 → 超管禁用 F9 → F9 的会话全部失效 → 审计有角色新建、员工新建、改角色、禁用 4 条。
test.setTimeout(180_000);

async function login(page: Page, s: { email: string; secret: Buffer }) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

/** ★ 操作的弹窗：写原因、勾二次确认、点确定 */
async function confirmIn(page: Page, reason: string, ok: RegExp) {
  const d = await shownDialog(page);
  await d.getByLabel('原因（必填，写进审计）').fill(reason);
  await d.getByRole('checkbox', { name: '我已确认这是高危操作' }).check();
  await d.getByRole('button', { name: ok }).click();
}

test('AC-14-01 W⑭-1 主路径：复制"财务"为"财务助理"只留 ZJ-01 → 新建 F9 → F9 激活登录只看到首页和资金管理 → 改成"财务"后下一次点击提示"权限已变更"、菜单多出审批 → 禁用后会话全部失效 → 审计 4 条', async ({ page, browser }) => {
  resetRateLimits(); // 前面用例的登录次数不算到这里
  const sa: Staff = seedStaff('D1 超管', 'sa');
  await login(page, sa);
  const fnId = Number(sql(`SELECT id FROM role WHERE code = 'fn';`));
  const roleName = `财务助理${Date.now() % 1_000_000}`;

  // ① 复制"财务"：去掉所有勾，只勾 ZJ-01；数据范围默认带出"全部"
  await page.goto(`/admin/staff/roles/${fnId}/copy`);
  const name = page.getByRole('textbox', { name: '角色' });
  await expect(name).toHaveValue('财务（复制）');
  const checked = page.locator('.pp input[type=checkbox]:checked');
  while ((await checked.count()) > 0) await checked.first().uncheck();
  await page.getByRole('checkbox', { name: /^ZJ-01 / }).check();
  await expect(page.getByTestId('perm-count')).toHaveText(/^已选 1 \//);
  await name.fill(roleName);
  await page.getByLabel('原因（必填，写进审计）').fill('e2e 新岗位');
  await page.getByRole('checkbox', { name: '我已确认这是高危操作' }).check();
  await page.getByRole('button', { name: /保\s*存/ }).click();
  await expect(page).toHaveURL(/\/admin\/staff\/roles$/);
  const roleId = Number(sql(`SELECT id FROM role WHERE name = '${roleName}';`));
  expect(sql(`SELECT data_scope, status FROM role WHERE id = ${roleId};`)).toBe('ALL\tACTIVE');
  expect(sql(`SELECT GROUP_CONCAT(perm_code) FROM role_permission WHERE role_id = ${roleId};`)).toBe('ZJ-01');
  await expect(page.locator('.role-table tr', { hasText: roleName })).toContainText('1 /');

  // ② 新建员工 F9（财务助理）
  await page.goto('/admin/staff');
  await page.getByRole('button', { name: '新建员工' }).click();
  const dialog = await shownDialog(page);
  const email = `e2e-f9-${Date.now()}@example.test`;
  await dialog.getByLabel('邮箱').fill(email);
  await dialog.getByLabel('姓名').fill('E2E F9');
  await dialog.getByRole('combobox', { name: '角色' }).click();
  await chooseOption(page.getByTitle(roleName, { exact: true }));
  await confirmIn(page, 'e2e 入职', /发\s*邀\s*请/);
  await expect(page).toHaveURL(/\/admin\/staff\/\d+$/);
  const id = Number(new URL(page.url()).pathname.split('/').pop());
  expect(sql(`SELECT status FROM staff WHERE id = ${id};`)).toBe('INVITED');

  // ③ F9 打开邀请链接：设密码、绑 2FA → 在职；登录后菜单只有首页待办和资金管理
  let link = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => x.subject.includes('邀请'));
      link = m ? ((m.text.match(/https?:\/\/\S+\/invite#\S+/) ?? [''])[0] as string) : '';
      return link;
    }, { timeout: 20_000 })
    .not.toBe('');
  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await p2.goto(link);
  await p2.getByLabel('设置密码').fill(E2E_PASSWORD);
  await p2.getByLabel('再输一次').fill(E2E_PASSWORD);
  await p2.getByRole('button', { name: '下一步' }).click();
  const secret = base32(await p2.getByTestId('manual-key').innerText());
  await p2.getByLabel('Authenticator 上的 6 位码').fill(totp(secret));
  await p2.getByRole('button', { name: '绑定' }).click();
  await expect(p2.getByText('已激活，请登录', { exact: true })).toBeVisible();
  expect(sql(`SELECT status FROM staff WHERE id = ${id};`)).toBe('ACTIVE');
  await nextStep();
  await login(p2, { email, secret });
  const nav2 = p2.getByRole('navigation', { name: '主菜单' });
  await expect(nav2.getByRole('link')).toHaveText(['首页待办', '资金管理']);
  // 直接输网址进员工页、审批中心：没有权限
  await p2.goto('/admin/staff');
  await expect(p2.getByText('没有权限', { exact: true })).toBeVisible();
  await p2.goto('/admin/approvals');
  await expect(p2.getByText('没有权限', { exact: true })).toBeVisible();
  await p2.goto('/admin/home');
  await expect(nav2.getByRole('link')).toHaveText(['首页待办', '资金管理']);

  // ④ 超管把 F9 改成"财务"（详情页的"改角色"）
  await page.goto(`/admin/staff/${id}`);
  await page.getByRole('button', { name: '改角色' }).click();
  await (await shownDialog(page)).getByRole('combobox', { name: '新角色' }).click();
  await chooseOption(page.getByTitle('财务', { exact: true }));
  await confirmIn(page, 'e2e 转正', /保\s*存/);
  await expect(page.getByTestId('done')).toHaveText(/已把 E2E F9 改成新角色/);
  expect(sql(`SELECT role_id FROM staff WHERE id = ${id};`)).toBe(String(fnId));

  // ⑤ F9 下一次点击：提示"权限已变更"，菜单多出审批中心；再下一次不再提示（只提示一次）
  await nav2.getByRole('link', { name: '资金管理' }).click();
  await expect(p2.getByTestId('perm-changed')).toContainText('你的权限已变更');
  await expect(nav2.getByRole('link', { name: '审批中心' })).toBeVisible();
  await p2.getByRole('button', { name: /知\s*道\s*了/ }).click();
  await nav2.getByRole('link', { name: '首页待办' }).click();
  await expect(p2).toHaveURL(/\/admin\/home$/);
  await expect(nav2.getByRole('link', { name: '审批中心' })).toBeVisible();
  await expect(p2.getByTestId('perm-changed')).toHaveCount(0);

  // ⑥ 超管禁用 F9：F9 的会话全部失效，再点页面回登录页
  expect(sql(`SELECT COUNT(*) FROM admin_session WHERE staff_id = ${id} AND revoked_at IS NULL;`)).toBe('1');
  await page.goto(`/admin/staff/${id}`);
  await page.getByRole('button', { name: '禁用' }).click();
  await confirmIn(page, 'e2e 离职', /禁\s*用/);
  await expect(page.getByTestId('done')).toHaveText(/已禁用 E2E F9/);
  expect(sql(`SELECT status FROM staff WHERE id = ${id};`)).toBe('DISABLED');
  expect(sql(`SELECT COUNT(*) FROM admin_session WHERE staff_id = ${id} AND revoked_at IS NULL;`)).toBe('0');
  await nav2.getByRole('link', { name: '资金管理' }).click();
  await expect(p2).toHaveURL(/\/admin\/login/);

  // ⑦ 审计：角色新建、员工新建、改角色、禁用 4 条，都是高危、带原因、操作人是超管
  expect(sql(`SELECT action, reason, high_risk, actor_name FROM audit_log WHERE object_type = 'role' AND object_id = '${roleId}' ORDER BY id;`)).toBe('新建角色\te2e 新岗位\t1\tD1 超管');
  expect(sql(`SELECT action, reason, high_risk, actor_name FROM audit_log WHERE object_type = 'staff' AND object_id = '${id}' AND action IN ('新建员工', '改角色', '禁用') ORDER BY id;`)).toBe(
    ['新建员工\te2e 入职\t1\tD1 超管', '改角色\te2e 转正\t1\tD1 超管', '禁用\te2e 离职\t1\tD1 超管'].join('\n'),
  );
  await ctx.close();
});
