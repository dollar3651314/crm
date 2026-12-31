import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp, type Staff } from '../support/backend';
import { randomBytes } from 'node:crypto';

// crm-a-batch#3（遗留 后台登录与权限 第 1 条 ①）："确认账号变少、以本轮为新基线"的真环境主流程（真后端、真界面、mt5-sim 模拟器；不连真实 MT5）：
// 模拟器里先开 5 个账号（2 个记成 crm 的账号）、超管点"立即同步"成功 → 模拟器后台删得只留 1 个 → 再同步：整轮作废（少了一半以上）
// → 超管在 MT5 › 同步记录发起（写原因、勾确认），提示新基线账号太少 → 财务在审批中心领取、通过 → 同步记录显示"已确认"和"立即同步"提示
// → 超管点提示里的"立即同步" → 这一轮按新基线通过、基线"已用"、缺的账号保留"取不到"。收尾把删掉的账号放回模拟器、再同步一轮恢复原样（不影响别的用例）。
// 测试数据只用 example.test 邮箱；员工名字带随机串。
test.setTimeout(240_000);

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';

async function simPost(path: string, body: Record<string, unknown>): Promise<Record<string, unknown>> {
  const res = await fetch(`${SIM}${path}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal: AbortSignal.timeout(5000) });
  const text = await res.text();
  expect(res.status, `${path} ${text}`).toBe(200);
  return JSON.parse(text) as Record<string, unknown>;
}

async function login(page: Page, s: Staff) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(s.email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await page.getByLabel('6 位码').fill(totp(s.secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

const lastRun = () => sql('SELECT CONCAT(id, \' \', result) FROM mt_sync_run WHERE result <> \'RUNNING\' ORDER BY id DESC LIMIT 1;');

/** 点一个"立即同步"按钮，等这一轮结束，回结果（OK / FAILED） */
async function syncBy(page: Page, button: string): Promise<string> {
  const before = Number(sql('SELECT COALESCE(MAX(id), 0) FROM mt_sync_run;'));
  await page.getByTestId(button).click();
  let r = '';
  await expect
    .poll(() => {
      r = sql(`SELECT result FROM mt_sync_run WHERE id > ${before} AND result <> 'RUNNING' ORDER BY id DESC LIMIT 1;`);
      return r;
    }, { timeout: 60_000 })
    .not.toBe('');
  return r;
}

test.beforeEach(() => resetRateLimits());

test('同步基线确认流程（真 mt5-sim）：删一大半账号 → 同步作废 → 超管发起 → 财务在审批中心确认 → 点"立即同步"按新基线通过、缺的保留取不到；收尾放回账号恢复', async ({ browser }) => {
  const tag = randomBytes(3).toString('hex');
  // 模拟器里多开 5 个 crm 管的组（real\\standard，标准账户）的账号：保证上一次成功同步的受管账号数 ≥ 4（"少了一半"只在这时判）
  const added: number[] = [];
  for (let i = 0; i < 5; i++) {
    const r = await fetch(`${SIM}/api/user/add?group=${encodeURIComponent('real\\standard')}&leverage=100&pass_main=Main1234&pass_investor=Inv12345&name=baseline-${tag}-${i}`,
      { signal: AbortSignal.timeout(5000) });
    expect(r.status).toBe(200);
    added.push(Number(((await r.json()) as { answer: { Login: number | string } }).answer.Login));
  }
  // 其中 2 个记成 crm 的账号（后台代客开户那种，没有归属客户）：删掉后算"crm 有、MT5 没有"（"少了一半"还要求至少缺 1 个）
  const ours = added.slice(0, 2);
  for (const l of ours) {
    sql(`INSERT INTO mt_account (login, customer_id, group_name, leverage, balance, credit, status, synced_at) VALUES (${l}, NULL, 'real\\\\standard', 100, 0, 0, 'ACTIVE', UTC_TIMESTAMP(3));`);
  }
  const sa = seedStaff(`超管基线${tag}`, 'sa');
  const fn = seedStaff(`财务基线${tag}`, 'fn');
  const ctx = await browser.newContext({ viewport: { width: 1366, height: 768 } });
  const page = await ctx.newPage();
  await login(page, sa);
  await page.goto('/admin/mt5');
  expect(await syncBy(page, 'mt-sync'), lastRun()).toBe('OK');
  expect(Number(sql('SELECT accounts FROM mt_sync_run WHERE result = \'OK\' ORDER BY id DESC LIMIT 1;'))).toBeGreaterThanOrEqual(5);
  // 别的用例留下的"取不到"不动
  const missing0 = sql('SELECT COUNT(*) FROM mt_account WHERE missing_since IS NOT NULL;');

  // MT5 后台把账号删得只剩 1 个（留一个新开的、不是 crm 账号的）：受管账号 1 个，比上次少了一半以上
  const keep = added[added.length - 1];
  const all = ((await (await fetch(`${SIM}/api/user/logins?group=*`, { signal: AbortSignal.timeout(5000) })).json()) as { answer: (number | string)[] }).answer.map(Number);
  const gone = all.filter((x) => x !== keep);
  expect(gone).toEqual(expect.arrayContaining(ours));
  const del = await simPost('/sim/admin/users/delete', { logins: gone });
  expect(((del.answer as { deleted: number[] }).deleted ?? []).length).toBe(gone.length);
  try {
    expect(await syncBy(page, 'mt-sync'), lastRun()).toBe('FAILED');
    expect(sql('SELECT error FROM mt_sync_run ORDER BY id DESC LIMIT 1;')).toContain('少了一半以上');

    // ① 超管发起
    await page.goto('/admin/mt5/sync');
    const card = page.getByTestId('mt-baseline');
    await expect(card).toContainText('最近一轮同步因为"账号比上次少了一半以上"作废了');
    await card.getByTestId('mt-baseline-start').click();
    const dialog = await shownDialog(page);
    await expect(dialog).toContainText('审批中心那张单由系统撤回');
    await dialog.getByLabel('原因（必填，写进审计）').fill(`e2e：MT5 运维确认清理了账号 ${tag}`);
    await dialog.getByRole('checkbox').check();
    await dialog.getByRole('button', { name: '发起确认' }).click();
    await expect(page.getByTestId('mt-baseline-done')).toContainText('已发起，审批单');
    const no = sql('SELECT approval_no FROM mt_sync_baseline ORDER BY id DESC LIMIT 1;');
    await expect(page.getByTestId('mt-baseline-latest')).toContainText('等确认');
    // 新基线只有 1 个账号：提示以后再少一半不报
    await expect(page.getByTestId('mt-baseline-lowbase')).toContainText('这条新基线只有 1 个账号');

    // ② 财务在审批中心领取、通过；摘要里写明账号太少
    const ctx2 = await browser.newContext({ viewport: { width: 1366, height: 768 } });
    const p2 = await ctx2.newPage();
    await login(p2, fn);
    await p2.goto('/admin/approvals?tab=all');
    await p2.getByRole('link', { name: no, exact: true }).click();
    await expect(p2.locator('body')).toContainText('少于 4 个：确认后以后再少一半也不报');
    await p2.getByRole('button', { name: '领取这张单' }).click();
    await p2.getByRole('button', { name: /^通\s*过$/ }).click();
    await (await shownDialog(p2)).getByRole('button', { name: /^通\s*过$/ }).click();
    await expect.poll(() => sql(`SELECT status FROM mt_sync_baseline WHERE approval_no = '${no}';`), { timeout: 15_000 }).toBe('CONFIRMED');
    await ctx2.close();

    // ③ 超管回到同步记录：已确认、要等下一轮同步；点提示里的"立即同步" → 按新基线通过
    await page.reload();
    await expect(page.getByTestId('mt-baseline-latest')).toContainText('已确认');
    await expect(page.getByTestId('mt-baseline-confirmed-hint')).toContainText('要等下一轮同步才生效');
    expect(await syncBy(page, 'mt-baseline-sync'), lastRun()).toBe('OK');
    expect(sql(`SELECT status FROM mt_sync_baseline WHERE approval_no = '${no}';`)).toBe('USED');
    const missing = sql('SELECT login FROM mt_account WHERE missing_since IS NOT NULL ORDER BY login;').split('\n').map(Number).filter((x) => x > 0);
    expect(missing).toEqual(expect.arrayContaining(ours));
    await page.reload();
    await expect(page.getByTestId('mt-baseline-latest')).toContainText('已用');
  } finally {
    // 收尾：账号放回模拟器，再同步一轮（账号变多不算异常），镜像恢复，不影响别的用例
    await simPost('/sim/admin/users/undelete', { logins: gone });
  }
  await page.goto('/admin/mt5');
  expect(await syncBy(page, 'mt-sync'), lastRun()).toBe('OK');
  expect(sql('SELECT COUNT(*) FROM mt_account WHERE missing_since IS NOT NULL;'), '删掉的都放回来了').toBe(missing0);
  await ctx.close();
});
