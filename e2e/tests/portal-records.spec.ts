import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-funds-list#1 主流程（真界面、经 Nginx + 真 MySQL）：认证客户入金到账后，门户入金页"最近入金"有这笔、资金记录页（L16）看得到入金 / 出金 / 人工调整；
// 手机宽度（390）底部"资金"标签 → 资金页 → 资金记录，每行一张卡片、不横滑；首页钱包卡有入金 / 出金按钮。
// 入金不经 TopUP 回调（e2e 栈里没有 TopUP 替身）：直接插一行和回调入账同样形状的 fund_tx（DEPOSIT / RECEIVED、to_chain），回调本身由 crm-app 的 TopUpCallback* 用例管。
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
const ADDRESS = 'T' + randomBytes(16).toString('hex').toUpperCase();

async function codeFor(email: string): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text)).pop();
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

async function portalLogin(page: Page, email: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/$/);
}

test.beforeEach(() => resetRateLimits());

test('AC-35-09 资金记录主流程（真界面，经 Nginx）：入金到账后入金页最近入金和资金记录都有；出金、人工调整也在资金记录；390 宽底部"资金" → 资金记录每行一张卡片、不横滑', async ({ page, playwright }) => {
  const email = `rec-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE ${cond};`);
  sql(
    `INSERT INTO kyc_application (customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, submitted_at, decided_at)
     SELECT id, 1, 'APPROVED', 'ID_CARD', UNHEX('00'), REPEAT('a', 64), '0000', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`,
  );
  sql(`INSERT INTO deposit_address (customer_id, chain, address, provider, created_at) SELECT id, 'TRC20', ${q(ADDRESS)}, 'TOPUP', UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`);
  const tag = randomBytes(4).toString('hex').toUpperCase();
  const ins = (no: string, type: string, status: string, amount: string, cols: string, vals: string, ago: number) =>
    sql(
      `INSERT INTO fund_tx (tx_no, type, status, customer_id, amount${cols}, created_at, updated_at)
       SELECT ${q(no)}, ${q(type)}, ${q(status)}, id, ${amount}${vals}, UTC_TIMESTAMP(3) - INTERVAL ${ago} MINUTE, UTC_TIMESTAMP(3) - INTERVAL ${ago} MINUTE FROM customer WHERE ${cond};`,
    );
  ins(`E2D${tag}`, 'DEPOSIT', 'RECEIVED', '100.00', ', provider, provider_event_id, to_chain, to_address', `, 'TOPUP', ${q(`e2e-rec-${tag}`)}, 'TRC20', ${q(ADDRESS)}`, 1);
  ins(`E2W${tag}`, 'WITHDRAW', 'DONE', '30.00', ', to_chain', ", 'TRC20'", 2);
  ins(`E2A${tag}`, 'ADJUSTMENT', 'DONE', '3.00', ', wallet_kind, adj_direction, actual_amount, reason', ", 'MAIN', 'SUBTRACT', 3.00, '扣回多加的余额'", 3);

  // ① 宽屏：入金页最近入金有这笔 → 查看全部 → 资金记录
  await page.setViewportSize({ width: 1280, height: 900 });
  await portalLogin(page, email);
  await page.getByRole('link', { name: '入金' }).first().click();
  await expect(page.getByTestId('dep-address')).toContainText(ADDRESS);
  const recent = page.getByTestId('dep-recent-row');
  await expect(recent).toHaveCount(1);
  await expect(recent.first()).toContainText('+100.00 USDT');
  await expect(recent.first()).toContainText('TRC20');
  await expect(page.getByTestId('dep-recent')).not.toContainText('下一批');
  await page.getByTestId('dep-recent-all').click();
  await expect(page).toHaveURL(/\/records$/);
  await expect(page.getByRole('heading', { level: 1, name: '资金记录' })).toBeVisible();
  const rows = page.getByTestId('rec-table').locator('tbody tr.ant-table-row');
  await expect(rows).toHaveCount(3);
  await expect(rows.nth(0)).toContainText('+100.00');
  await expect(rows.nth(1)).toContainText('-30.00');
  await expect(rows.nth(2)).toContainText('人工调整');
  // crm-batch-b#1（遗留 资金 B11，Amos 01-01 定）：员工写的调整原因不给客户看
  await expect(rows.nth(2)).not.toContainText('扣回多加的余额');
  await expect(page.getByTestId('rec-table')).not.toContainText('扣回多加的余额');
  await expect(page.getByTestId('rec-dep-sum')).toHaveText('+100.00');
  await expect(page.getByTestId('rec-wd-sum')).toHaveText('-30.00');
  await expect(page.getByTestId('rec-net')).toHaveText('+70.00');
  await expect(page.getByTestId('rec-table')).not.toContainText(`E2D${tag}`);
  await expectNoLayoutProblems(page, '/records 1280');

  // ② 手机宽度 390：首页钱包卡有入金 / 出金；底部"资金" → 资金页 → 资金记录，每行一张卡片、不横滑
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto('/');
  await expect(page.getByTestId('home-deposit')).toBeVisible();
  await expect(page.getByTestId('home-withdraw')).toBeVisible();
  const bar = page.getByTestId('tabbar');
  await bar.getByRole('link', { name: '资金' }).click();
  await expect(page).toHaveURL(/\/money$/);
  for (const k of ['deposit', 'transfer', 'withdraw', 'records']) await expect(page.getByTestId(`money-${k}`)).toBeVisible();
  await expectNoLayoutProblems(page, '/money 390');
  await page.getByTestId('money-records').click();
  await expect(page).toHaveURL(/\/records$/);
  const cards = page.getByTestId('rec-card');
  await expect(cards).toHaveCount(3);
  await expect(page.getByTestId('rec-table')).toHaveCount(0);
  await expect(bar.getByRole('link', { name: '资金' })).toHaveClass(/active/);
  await expectNoLayoutProblems(page, '/records 390');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), '/records 390 横滑').toBe(true);
  // 每行一张卡片：卡片一张一行、宽度占满内容区
  const boxes = await cards.evaluateAll((els) => els.map((el) => el.getBoundingClientRect()).map((r) => ({ l: r.left, t: r.top, w: r.width })));
  expect(boxes.every((b, i) => i === 0 || b.t > boxes[i - 1].t), '一张一行').toBe(true);
  expect(boxes.every((b) => b.w >= 390 - 2 * 16 - 1), '卡片占满宽度').toBe(true);
});
