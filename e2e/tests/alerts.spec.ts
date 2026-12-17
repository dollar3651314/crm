import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';

// 设置 › 提醒邮箱 + 首页待办（第 1 批 D4-b、D4-c）：真的经 Nginx → crm-app → MySQL → 假邮箱。
// 超管登录 → 首页"提醒邮箱有 N 类没填"，按钮"去填提醒邮箱"跳到设置 › 提醒邮箱 → 格式不对就地提示（不发请求） →
// 给"TopUP 回调验签失败"加一个邮箱 → 假邮箱收到测试邮件"已加入 crm 提醒"，页面状态变"测试邮件已发" →
// 安全提醒邮箱收到"提醒收件人被改" → 删这一类唯一的邮箱被拦（每类至少留 1 个）→ 再加一个后删掉（二次确认） →
// 回首页，待办变成 N-1 类（或没有了），菜单角标跟着变。最后只删本次运行加的行（`${tag}-` 开头的测试邮箱，D4-3 第 2 轮 🟢5）。
// 财务（没有 XT-04）直接打开提醒邮箱地址是"没有权限"，首页没有这条待办。
test.setTimeout(150_000);

const ALERT_TO = 'security-alert@crm.example.test';
const CAT = 'SIG';

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

/** 没填的类数（和后端 AlertRecipientService.emptyCategories 一样数） */
const emptyCount = () => 6 - Number(sql('SELECT COUNT(DISTINCT category) FROM alert_recipient;'));
const todoText = (n: number) => `提醒邮箱有 ${n} 类没填，这类提醒发不出去`;

test('R-08-12 AC-08-56 E-32：首页"提醒邮箱有 N 类没填" → 去填 → 格式错就地提示 → 添加后收到测试邮件、状态"已发"、安全提醒 → 最后一个删不掉 → 二次确认删掉多的 → 首页待办跟着变；财务没有权限', async ({ page, browser }) => {
  resetRateLimits();
  const tag = `e2e-${Date.now() % 1_000_000}`;
  const first = `${tag}-a@example.test`;
  const second = `${tag}-b@example.test`;
  try {
    // 这一类要是空的（"没填的类"里有它）。不替别人清数据：以前的运行留下的、别人加的都不删，有就直接报错
    expect(Number(sql(`SELECT COUNT(*) FROM alert_recipient WHERE category = '${CAT}';`)), `测试库里 ${CAT} 已有提醒邮箱，这个用例要求它是空的`).toBe(0);
    const n0 = emptyCount();
    const sa = seedStaff('E2E 提醒邮箱超管', 'sa');
    const fn = seedStaff('E2E 提醒邮箱财务', 'fn');
    const alertsBefore = (await mailsTo(ALERT_TO)).length;

    // ① 首页：有"提醒邮箱有 N 类没填"，按钮"去填提醒邮箱"
    await login(page, sa);
    const todo = page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: todoText(n0) });
    await expect(todo).toHaveCount(1);
    // 角标数从 title 读（antd 的数字是滚动动画，文字里会叠着几位）；和首页待办是同一份数据
    const badge = page.getByTestId('home-badge').locator('[title]');
    const badge0 = Number(/(\d+)/.exec((await badge.getAttribute('title')) ?? '')?.[1]);
    expect(badge0).toBeGreaterThanOrEqual(1);
    await page.getByRole('button', { name: '去填提醒邮箱' }).click();
    await expect(page).toHaveURL(/\/admin\/settings\/alert-recipients$/);
    const row = page.getByTestId(`ar-${CAT}`);
    await expect(row.getByTestId('ar-empty')).toHaveText('还没填，这类提醒发不出去');
    await expect(page.getByTestId('alert-security')).toContainText(ALERT_TO);

    // ② 格式不对：就地提示，不发请求
    const input = row.getByRole('textbox', { name: '给"TopUP 回调验签失败"加邮箱' });
    let posted = 0;
    page.on('request', (r) => {
      if (r.method() === 'POST' && new URL(r.url()).pathname === '/api/admin/alert-recipients') posted++;
    });
    await input.fill('not-an-email');
    await row.getByRole('button', { name: '添加' }).click();
    await expect(row.getByTestId(`ar-err-${CAT}`)).toHaveText('邮箱格式不对，例：name@example.com');
    expect(posted).toBe(0);

    // ③ 添加（大写 + 首尾空格，存成小写）→ 测试邮件 → 状态"已发"
    await input.fill(`  ${first.toUpperCase()} `);
    await row.getByRole('button', { name: '添加' }).click();
    await expect(page.getByTestId('alert-done')).toHaveText(`已保存；${first} 会收到一封测试邮件`);
    expect(posted).toBe(1);
    await expect(row.getByTestId('ar-chip')).toHaveCount(1);
    await expect(row.getByTestId('ar-chip')).toContainText(first);
    await expect(row.getByTestId('ar-empty')).toHaveCount(0);
    await expect.poll(async () => (await mailsTo(first)).map((m) => m.subject), { timeout: 30_000 }).toEqual([expect.stringContaining('已加入 crm 提醒')]);
    // 页面每 5 秒重取，发件箱有结果后状态变"已发"
    await expect(row.getByTestId('test-status')).toHaveText('测试邮件已发', { timeout: 30_000 });
    // 安全提醒邮箱收到"提醒收件人被改"
    await expect.poll(async () => (await mailsTo(ALERT_TO)).slice(alertsBefore).filter((m) => m.subject.includes('提醒收件人被改') && m.text.includes(first)).length, { timeout: 30_000 }).toBe(1);

    // ④ 删这一类唯一的邮箱：不弹确认、不发请求，提示每类至少留 1 个
    let deleted = 0;
    page.on('request', (r) => {
      if (r.method() === 'DELETE') deleted++;
    });
    await row.getByRole('button', { name: `删掉 ${first}` }).click();
    await expect(row.getByTestId(`ar-err-${CAT}`)).toHaveText('每类至少留 1 个邮箱');
    await expect(page.getByRole('dialog')).toHaveCount(0);
    expect(deleted).toBe(0);

    // ⑤ 再加一个，二次确认后删掉它
    await input.fill(second);
    await row.getByRole('button', { name: '添加' }).click();
    await expect(row.getByTestId('ar-chip')).toHaveCount(2);
    await row.getByRole('button', { name: `删掉 ${second}` }).click();
    const dialog = await shownDialog(page);
    await expect(dialog).toContainText('删掉这个提醒邮箱？');
    await dialog.getByRole('button', { name: '删 掉' }).click();
    await expect(page.getByTestId('alert-done')).toHaveText(`已删掉 ${second}，已记审计日志`);
    await expect(row.getByTestId('ar-chip')).toHaveCount(1);
    expect(deleted).toBe(1);
    expect(sql(`SELECT email FROM alert_recipient WHERE category = '${CAT}' ORDER BY id;`)).toBe(first);

    // ⑥ 回首页：待办变成 N-1 类（N 是 1 时这条没了），角标少 1
    await page.getByRole('navigation', { name: '主菜单' }).getByRole('link', { name: /首页待办/ }).click();
    await expect(page).toHaveURL(/\/admin\/home$/);
    if (n0 > 1) await expect(page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: todoText(n0 - 1) })).toHaveCount(1);
    await expect(page.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: /^提醒邮箱有 \d+ 类没填/ })).toHaveCount(n0 > 1 ? 1 : 0);
    if (n0 > 1) await expect(badge).toHaveAttribute('title', `首页待办 ${badge0} 件`);
    else if (badge0 > 1) await expect(badge).toHaveAttribute('title', `首页待办 ${badge0 - 1} 件`);
    else await expect(page.getByTestId('home-badge')).toHaveCount(0);

    // ⑦ 财务（没有 XT-04）：首页没有这条，直接打开地址是"没有权限"
    const ctx = await browser.newContext();
    const p2 = await ctx.newPage();
    await login(p2, fn);
    await expect(p2.locator('[data-testid=hero-title], [data-testid=todo-row]').filter({ hasText: /提醒邮箱有/ })).toHaveCount(0);
    await p2.goto('/admin/settings/alert-recipients');
    await expect(p2.getByText('没有权限', { exact: true })).toBeVisible();
    await ctx.close();
  } finally {
    // 只删本次运行加的（tag 每次不同）
    sql(`DELETE FROM alert_recipient WHERE email LIKE '${tag}-%';`);
  }
});
