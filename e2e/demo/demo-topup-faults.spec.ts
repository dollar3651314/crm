import { expect, test, type Page } from '../support/fixtures';
import { sql } from '../support/backend';
import { adminLogin, CREDS, crm, crmStatus, portalLogin, q } from './demo-support';

// TopUP 模拟器造意外情况（crm-topup-sim-faults#1）：测试经理全面回归时验收清单 X32 有三项测不了——
// 入金回调重放、实付金额和入账金额不一致（含同一事件号不同金额）、TopUP 暂停服务——模拟器以前只会"入金"和"查状态"。
// 这里按测试服上会做的执行 `crm topup-sim deposit / replay / pause`，核对 crm 的处理：
// ① 重放只入账一次（钱包、入金单、站内信都只有一份，回调记录多一条"重复"）；
// ② 实付 10.123456 → 入账 10.12，站内信写"实付 10.123456 USDT，入账 10.12 USDT"；同一事件号换金额再发 → 不入账，进后台"入金回调待财务"；
// ③ 暂停时门户入金页马上提示"入金地址暂时取不到"（不卡住），重试也不建地址；恢复后点重新获取拿到地址，只建一条（不重复下单）。

/**
 * 每条用例固定用自己那一格的演示客户（crm-topup-sim-faults-review#1 🟡3：不靠模块级变量在用例之间传人，单条重试、并行也互不干扰）：
 * 已认证的演示客户（状态说明是"已认证、有 MT5 账号和入金…"，灌数时都在 TRC20 入过金）按 CREDS 顺序排，第 slot 个起找第一个合适的；
 * 重放用第 0 格起、金额不一致用第 1 格起、暂停用第 2 格起。noErc20 = 还没取过 ERC20 的入金地址（暂停那条用 ERC20：TRC20 的地址早存在 crm 库里，
 * 暂停了也照常显示）；前两条只用第 slot 个本身，不往后找（重试时还是同一个人）
 */
function pick(slot: number, noErc20 = false) {
  const verified = CREDS.customers.filter((c) => c.state.startsWith('已认证'));
  for (let i = slot; i < verified.length && (noErc20 || i === slot); i++) {
    const c = verified[i];
    const ok = sql(
      `SELECT COUNT(*) FROM customer c WHERE c.email_lc = ${q(c.email.toLowerCase())} AND c.status = 'ACTIVE'` +
        (noErc20 ? " AND NOT EXISTS (SELECT 1 FROM deposit_address d WHERE d.customer_id = c.id AND d.chain = 'ERC20')" : ''),
    );
    if (ok === '1') return c;
  }
  throw new Error(`演示客户第 ${slot} 格起没有合适的（已认证${noErc20 ? '、没取过 ERC20 入金地址' : ''}）：` + CREDS.customers.map((c) => c.state).join(' / '));
}

const balance = async (page: Page) => Number((await (await page.request.get('/api/portal/auth/me')).json()).mainBalance);
const notices = async (page: Page): Promise<string[]> =>
  ((await (await page.request.get('/api/portal/notices')).json()).items as { bodyZh: string }[]).map((n) => n.bodyZh);
const eventOf = (out: string) => {
  const m = out.match(/事件号 (evt_[A-Za-z0-9]+)/);
  expect(m, out).toBeTruthy();
  return m![1];
};

test('回调重放：同一笔到账回调再发一次 → crm 只入账一次（钱包、入金单、站内信各一份），回调记录多一条"重复"', async ({ page }) => {
  test.setTimeout(180_000);
  const c = pick(0);
  await portalLogin(page, c.email);
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-address')).toBeVisible();
  const before = await balance(page);
  const noticesBefore = (await notices(page)).length;
  const mails = () => Number(sql(`SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ${q(c.email)};`));
  const mailsBefore = mails();

  const out = crm('topup-sim', 'deposit', c.customerNo, '31.5');
  expect(out).toContain('✓ 已发到账回调，crm-app 收下了');
  const evt = eventOf(out);
  await expect.poll(() => balance(page), { timeout: 20_000 }).toBeCloseTo(before + 31.5, 2);
  await expect.poll(async () => (await notices(page)).length, { timeout: 20_000 }).toBe(noticesBefore + 1);

  const again = crm('topup-sim', 'replay', evt);
  expect(again).toContain(`已把到账回调 ${evt} 原样再发一次`);
  expect(again).toMatch(/✓ crm-app 收下了（HTTP 200）：.*"duplicate":true/);
  expect(again).toContain('DUPLICATE_SAME');
  // 再发一次也一样（重放多少次都只入一次）
  expect(crm('topup-sim', 'replay', evt)).toContain('DUPLICATE_SAME');

  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE provider = 'TOPUP' AND provider_event_id = ${q(evt)};`), '入金单只有一张').toBe('1');
  expect(sql(`SELECT GROUP_CONCAT(handle_result ORDER BY id) FROM provider_callback WHERE event_id = ${q(evt)};`)).toBe('ACCEPTED,DUPLICATE_SAME,DUPLICATE_SAME');
  // 给 crm 时间（通知、钱包都在回调同一事务里，这里再读一次确认没有迟到的第二份）
  await page.waitForTimeout(2_000);
  expect(await balance(page), '钱包只加了一次').toBeCloseTo(before + 31.5, 2);
  expect((await notices(page)).length, '站内信只有一条').toBe(noticesBefore + 1);
  expect(mails() - mailsBefore, '入金邮件只有一封').toBe(1);

  // 拒绝：没有这个事件号 → 模拟器不发，退出 1，余额不变
  const bad = crmStatus('topup-sim', 'replay', 'evt_nosuch0000000000');
  expect(bad.status, bad.stdout).toBe(1);
  expect(bad.stdout).toContain('没有这个到账回调');
  expect(await balance(page)).toBeCloseTo(before + 31.5, 2);
});

test('金额不一致：实付 10.123456 → 入账 10.12、站内信写"实付 10.123456 USDT，入账 10.12 USDT"；同一事件号换金额再发 → 不入账、进"入金回调待财务"', async ({ page, browser }) => {
  test.setTimeout(180_000);
  const c = pick(1);
  await portalLogin(page, c.email);
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-address')).toBeVisible();
  const before = await balance(page);
  const mails = () => Number(sql(`SELECT COUNT(*) FROM mail_outbox WHERE to_addr = ${q(c.email)};`));

  const out = crm('topup-sim', 'deposit', c.customerNo, '10.123456');
  expect(out).toContain('✓ 已发到账回调，crm-app 收下了（10.123456 USDT，TRC20）');
  const evt = eventOf(out);
  await expect.poll(() => balance(page), { timeout: 20_000 }).toBeCloseTo(before + 10.12, 2);
  expect(sql(`SELECT CONCAT(paid_raw, ' ', amount) FROM fund_tx WHERE provider_event_id = ${q(evt)};`), '实付原样、入账到分').toBe('10.123456 10.12');
  await expect.poll(async () => (await notices(page))[0], { timeout: 20_000 }).toBe('你的入金 实付 10.123456 USDT，入账 10.12 USDT 已到账。');
  const noticesAfterDeposit = (await notices(page)).length;
  const mailsAfterDeposit = mails();

  // 同一事件号、金额换成 20：不再入账，记"金额不一致"待财务
  const diff = crm('topup-sim', 'replay', evt, '--amount', '20');
  expect(diff).toContain('换成金额 20 USDT 再发一次');
  expect(diff).toContain('DIFFERENT_AMOUNT');
  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE provider = 'TOPUP' AND provider_event_id = ${q(evt)};`)).toBe('1');
  expect(sql(`SELECT CONCAT(handle_result, ' ', finance_status, ' ', paid_amount) FROM provider_callback WHERE event_id = ${q(evt)} ORDER BY id DESC LIMIT 1;`)).toBe('DIFFERENT_AMOUNT PENDING 20.00');
  await page.waitForTimeout(2_000);
  expect(await balance(page), '钱包没按 20 再加').toBeCloseTo(before + 10.12, 2);
  // crm-topup-sim-faults-review#1 🟡1：换金额重放不再给客户发站内信和邮件
  expect((await notices(page)).length, '没有新的站内信').toBe(noticesAfterDeposit);
  expect(mails(), '没有新的邮件').toBe(mailsAfterDeposit);

  // 后台"资金管理 › 入金回调待财务"看得到这条：实付 20、入账 10.12、差 9.88
  const admin = await browser.newPage();
  await adminLogin(admin);
  const page1 = await (await admin.request.get('/api/admin/funds/deposit-exceptions?status=PENDING&size=50')).json();
  const row = (page1.items as { eventId: string; paidAmount: number; creditedAmount: number; diffAmount: number }[]).find((r) => r.eventId === evt);
  expect(row, JSON.stringify(page1.items)).toBeTruthy();
  expect(Number(row!.paidAmount)).toBeCloseTo(20, 2);
  expect(Number(row!.creditedAmount)).toBeCloseTo(10.12, 2);
  expect(Number(row!.diffAmount)).toBeCloseTo(9.88, 2);
  await admin.close();
});

test('TopUP 暂停服务：门户入金页马上提示取不到地址（不卡住）、重试也不建地址；恢复后重新获取拿到地址，只建一条', async ({ page }) => {
  test.setTimeout(180_000);
  const c = pick(2, true);
  const rows = () =>
    sql(`SELECT COUNT(*) FROM deposit_address d JOIN customer c ON c.id = d.customer_id WHERE c.email_lc = ${q(c.email.toLowerCase())} AND d.chain = 'ERC20';`);
  expect(rows()).toBe('0');
  try {
    expect(crm('topup-sim', 'pause', 'on')).toContain('✓ TopUP 模拟器已暂停服务');
    expect(crm('topup-sim', 'status')).toContain('⚠ 暂停服务中');
    await portalLogin(page, c.email);
    await page.goto('/deposit');
    // 已经存在 crm 库里的 TRC20 地址照常显示；换 ERC20（还没取过，要问 TopUP）
    await expect(page.getByTestId('dep-address')).toBeVisible();
    await page.getByTestId('dep-address-card').getByText('ERC20（以太坊）', { exact: true }).click();
    // 不卡住：TopUP 回 503 马上给提示（不是一直转圈）
    await expect(page.getByTestId('dep-error')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByTestId('dep-error')).toContainText('暂时取不到入金地址');
    await expect(page.getByTestId('dep-error')).toContainText('入金地址暂时取不到，请稍后重试');
    await expect(page.getByTestId('dep-address')).toHaveCount(0);
    // 暂停中点"重新获取"：还是提示，不建地址
    await page.getByTestId('dep-retry').click();
    await expect(page.getByTestId('dep-error')).toBeVisible({ timeout: 15_000 });
    expect(rows(), '暂停时一条地址都没建').toBe('0');

    expect(crm('topup-sim', 'pause', 'off')).toContain('✓ TopUP 模拟器已恢复服务');
    expect(crm('topup-sim', 'status')).not.toContain('暂停服务中');
    await page.getByTestId('dep-retry').click();
    await expect(page.getByTestId('dep-address')).toBeVisible({ timeout: 15_000 });
    const addr = ((await page.getByTestId('dep-address').textContent()) ?? '').trim();
    expect(addr).toMatch(/^0x[0-9a-f]{40}$/);
    // 再进一次、再选 ERC20：同一个地址，不重复下单
    await page.goto('/');
    await page.goto('/deposit');
    await expect(page.getByTestId('dep-address')).toBeVisible();
    await page.getByTestId('dep-address-card').getByText('ERC20（以太坊）', { exact: true }).click();
    await expect(page.getByTestId('dep-address')).toHaveText(addr);
    expect(rows(), '恢复后只建了一条').toBe('1');
  } finally {
    // 不管成没成，都恢复：后面几步还要用 TopUP 模拟器
    crmStatus('topup-sim', 'pause', 'off');
  }
});
