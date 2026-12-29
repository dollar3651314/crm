import { expect, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, mailsTo, resetRateLimits, sql } from '../support/backend';
import { expectNoLayoutProblems } from '../support/layout';
import { randomBytes } from 'node:crypto';

// crm-proto-gap#1 第 2 项主流程（真界面、经 Nginx + 真 MySQL）：客户有未读站内信 → 首页"你有 2 条未读消息 / 去看消息"、顶栏铃铛红点 →
// 消息页最新在前、未读带"新" → 打开即标已读，红点清掉；再进来没有"新"。390 宽底部第 4 项是"消息"、带红点，列表不横滑。
// 站内信直接插 customer_notice（入金回调写站内信 + 邮件由 crm-app 的 TopUpCallbackDbTest 管，e2e 栈里没有 TopUP 替身）
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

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

test('TZ-1 门户消息主流程（真界面，经 Nginx）：首页"去看消息"、铃铛红点 → 消息页最新在前、未读带"新" → 打开即标已读、红点清掉；390 宽底部"消息"带红点、不横滑', async ({ page, playwright }) => {
  const email = `msg-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', { data: { email, code: await codeFor(email), password: E2E_PASSWORD, country: 'TH', lang: 'zh' } });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  // 注册时可能已经有站内信：先标已读，只看这里插的两条
  sql(`UPDATE customer_notice SET read_at = UTC_TIMESTAMP(3) WHERE read_at IS NULL AND customer_id = (SELECT id FROM customer WHERE ${cond});`);
  const add = (title: string, body: string, ago: number) =>
    sql(
      `INSERT INTO customer_notice (customer_id, event, title_zh, title_en, body_zh, body_en, created_at)
       SELECT id, 'E-11', ${q(title)}, 'Deposit received', ${q(body)}, 'Your deposit has been credited.', UTC_TIMESTAMP(3) - INTERVAL ${ago} MINUTE FROM customer WHERE ${cond};`,
    );
  add('认证已通过', '你的身份认证已通过，可以开 MT5 账号了。', 5);
  add('入金到账', '你的入金 100.00 USDT 已到账。', 1);

  await page.setViewportSize({ width: 1280, height: 900 });
  await portalLogin(page, email);
  await expect(page.getByTestId('home-unread')).toContainText('你有 2 条未读消息');
  await expect(page.getByTestId('bell-unread')).toHaveText('2');
  await page.getByTestId('home-messages').click();
  await expect(page).toHaveURL(/\/messages$/);
  await expect(page.getByRole('heading', { level: 1, name: '消息' })).toBeVisible();
  const items = page.getByTestId('msg-item');
  await expect(items.nth(0)).toContainText('入金到账');
  await expect(items.nth(0)).toContainText('你的入金 100.00 USDT 已到账。');
  await expect(items.nth(1)).toContainText('认证已通过');
  await expect(items.nth(0).getByTestId('msg-new')).toHaveText('新');
  await expect(page.getByText('邮件发不出去时，站内信照常送达。', { exact: true })).toBeVisible();
  await expect(page.getByTestId('bell-unread')).toHaveCount(0);
  expect(sql(`SELECT COUNT(*) FROM customer_notice WHERE read_at IS NULL AND customer_id = (SELECT id FROM customer WHERE ${cond});`).trim()).toBe('0');
  await expectNoLayoutProblems(page, '消息页 1280');

  // 再进来：没有"新"，首页没有"去看消息"
  await page.goto('/');
  await expect(page.getByTestId('kyc-state')).toBeVisible();
  await expect(page.getByTestId('home-unread')).toHaveCount(0);

  // 390 宽：又来一条 → 底部"消息"带红点 1 → 点进去，列表不横滑
  add('出金完成', '你的出金已完成。', 0);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.reload();
  const tab = page.getByTestId('tabbar');
  await expect(tab.getByRole('link')).toHaveText(['首页', '资金', '交易账号', /^消息/, '我的']); // "消息"后面紧跟红点数字
  await expect(tab.getByTestId('tab-unread')).toHaveText('1');
  await tab.getByRole('link', { name: /消息/ }).click();
  await expect(page).toHaveURL(/\/messages$/);
  await expect(items.nth(0)).toContainText('出金完成');
  await expect(items.nth(0).getByTestId('msg-new')).toBeVisible();
  await expect(items.nth(1).getByTestId('msg-new')).toHaveCount(0);
  await expectNoLayoutProblems(page, '消息页 390');
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
});
