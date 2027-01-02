import { chooseOption, expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, base32, mailsTo, nextStep, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// 员工页和接受邀请（第 1 批 C）：真的经 Nginx → crm-app → MySQL / Redis，邀请信真的发到 mt5-sim 的假邮箱，
// 从信里取出链接在浏览器里打开（链接带 /admin，这条用例也核对邮件里的地址能直接用）。不带测试管理员请求头。
test.setTimeout(150_000);

async function login(page: Page, s: { email: string; secret: Buffer }) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test('AC-14-02 AC-14-55 AC-14-63 超管在员工页新建员工 → 邀请信进假邮箱 → 打开链接设密码、绑 2FA → 新员工能登录 → 超管重置新员工的 2FA，对方会话失效；AC-14-64 超管看自己的详情没有"重置 2FA"', async ({ page, browser }) => {
  resetRateLimits(); // 前面的用例（roles.spec 等）的登录、接受邀请次数不算到这里
  const sa: Staff = seedStaff('E2E 超管', 'sa');
  await login(page, sa);

  // ① 菜单里有"员工与角色"，列表里能看到自己；自己的详情没有"重置 2FA"（AC-14-64）
  await expect(page.getByRole('navigation', { name: '主菜单' }).getByRole('link', { name: '员工与角色' })).toHaveCount(1);
  await page.goto('/admin/staff');
  await page.getByRole('link', { name: 'E2E 超管' }).first().click();
  await expect(page.getByText(sa.email, { exact: true })).toBeVisible();
  await expect(page.getByRole('button', { name: '重置 2FA' })).toHaveCount(0);

  // ② 新建员工：邮箱和自己的只差大小写 → 邮箱已存在（AC-14-02）；换一个邮箱 → 进新员工详情，状态"已邀请"
  await page.goto('/admin/staff');
  await page.getByRole('button', { name: '新建员工' }).click();
  const dialog = await shownDialog(page);
  await dialog.getByLabel('邮箱').fill(sa.email.toUpperCase());
  await dialog.getByLabel('姓名').fill('E2E 新财务');
  await dialog.getByRole('combobox', { name: '角色' }).click();
  await chooseOption(page.getByTitle('财务', { exact: true }));
  await dialog.getByLabel('原因（必填，写进审计）').fill('e2e 入职');
  await dialog.getByRole('checkbox').check();
  await dialog.getByRole('button', { name: /发\s*邀\s*请/ }).click();
  await expect(dialog.getByTestId('modal-error')).toHaveText(/邮箱已存在/);
  const email = `e2e-new-${Date.now()}@example.test`;
  await dialog.getByLabel('邮箱').fill(email);
  await dialog.getByRole('button', { name: /发\s*邀\s*请/ }).click();
  await expect(page).toHaveURL(/\/admin\/staff\/\d+$/);
  await expect(page.getByText('已邀请', { exact: true }).first()).toBeVisible();
  await expect(page.getByRole('button', { name: '重发邀请' })).toBeVisible();
  const id = Number(new URL(page.url()).pathname.split('/').pop());
  expect(sql(`SELECT actor_name, reason, high_risk FROM audit_log WHERE object_type = 'staff' AND object_id = '${id}' AND action = '新建员工';`)).toBe('E2E 超管\te2e 入职\t1');

  // ③ 邀请信进了假邮箱，里面的链接带 /admin
  let link = '';
  await expect
    .poll(
      async () => {
        const m = (await mailsTo(email)).find((x) => x.subject.includes('邀请'));
        link = m ? ((m.text.match(/https?:\/\/\S+\/invite#\S+/) ?? [''])[0] as string) : '';
        return link;
      },
      { timeout: 20_000 },
    )
    .toMatch(/^http:\/\/127\.0\.0\.1:8081\/admin\/invite#/);

  // ④ 新员工在另一个浏览器里打开链接：设密码 → 扫码 → 输 6 位码 → 已激活
  const ctx = await browser.newContext();
  const p2 = await ctx.newPage();
  await p2.goto(link);
  await expect(p2.getByTestId('invite-who')).toContainText('E2E 新财务');
  await p2.getByLabel('设置密码').fill(E2E_PASSWORD);
  await p2.getByLabel('再输一次').fill(E2E_PASSWORD);
  await p2.getByRole('button', { name: '下一步' }).click();
  const secret = base32(await p2.getByTestId('manual-key').innerText());
  expect(secret.length).toBe(20);
  await p2.getByLabel('Authenticator 上的 6 位码').fill(totp(secret));
  await p2.getByRole('button', { name: '绑定' }).click();
  await expect(p2.getByText('已激活，请登录', { exact: true })).toBeVisible();
  expect(sql(`SELECT status FROM staff WHERE id = ${id};`)).toBe('ACTIVE');

  // ⑤ 同一个链接再打开 → "已激活，请登录"（链接只能用一次）
  await p2.goto(link);
  await p2.reload();
  await expect(p2.getByText('已激活，请登录', { exact: true })).toBeVisible();

  // ⑥ 新员工用新密码 + 2FA 登录（同一档的码用过了，等下一档）；财务没有 XT-01，菜单里没有"员工与角色"
  await nextStep();
  await login(p2, { email, secret });
  await expect(p2.getByTestId('me-name')).toHaveText('E2E 新财务');
  await expect(p2.getByRole('navigation', { name: '主菜单' }).getByRole('link', { name: '员工与角色' })).toHaveCount(0);

  // ⑦ AC-14-63：超管在新员工的详情页点"重置 2FA"（真按钮、真后端），写原因、勾二次确认 →
  //    库里 totp_reset_at 有值、2FA 密钥清掉；审计"重置 2FA"是高危；新员工的会话全部失效，再点页面回登录页
  expect(sql(`SELECT COUNT(*) FROM admin_session WHERE staff_id = ${id} AND revoked_at IS NULL;`)).toBe('1');
  await page.goto(`/admin/staff/${id}`);
  await page.getByRole('button', { name: '重置 2FA' }).click();
  const rd = await shownDialog(page);
  await rd.getByLabel('原因（必填，写进审计）').fill('e2e 手机丢了');
  await rd.getByRole('checkbox', { name: '我已确认这是高危操作' }).check();
  await rd.getByRole('button', { name: /重置\s*2FA/ }).click();
  await expect(page.getByTestId('done')).toHaveText(/已重置/);
  await expect(page.getByText('2FA 已重置·待重新绑定', { exact: true }).first()).toBeVisible();
  expect(sql(`SELECT totp_reset_at IS NOT NULL, totp_secret_enc IS NULL FROM staff WHERE id = ${id};`)).toBe('1\t1');
  expect(sql(`SELECT actor_name, reason, high_risk FROM audit_log WHERE object_type = 'staff' AND object_id = '${id}' AND action = '重置 2FA';`)).toBe('E2E 超管\te2e 手机丢了\t1');
  expect(sql(`SELECT COUNT(*) FROM admin_session WHERE staff_id = ${id} AND revoked_at IS NULL;`)).toBe('0');
  await p2.goto('/admin/home');
  await expect(p2).toHaveURL(/\/admin\/login/);
  await ctx.close();
});
