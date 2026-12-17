import { expect, shownDialog, test, type Page } from '../support/fixtures';
import { E2E_PASSWORD, resetRateLimits, seedStaff, sql, totp } from '../support/backend';
import { randomBytes } from 'node:crypto';

// B3-1 主路径（真界面、经 Nginx + 真 MySQL）：认证客户在门户 /deposit 看到专属地址 → 运营在后台
// 设置 › 应急开关 关掉"入金"（写原因）→ 门户变成"入金暂时暂停"并显示原因 → 再打开，地址回来且不变。
// 地址不向 TopUP 取：直接给这个客户插一行 deposit_address（DepositAddressService 先读库，有就不调 TopUP），
// 这样这条用例不依赖支付通道，只验 B3-1 自己的接口、页面和开关。
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;
// 每次跑一个不同的地址：deposit_address 上有 (chain, address) 唯一键，固定地址第二次跑就撞
const ADDRESS = 'T' + randomBytes(16).toString('hex').toUpperCase();

/** 假邮箱里最新一封信的 6 位验证码（和 portal-auth.spec 一样从 mt5-sim 的假邮箱取） */
async function codeFor(email: string): Promise<string> {
  const { mailsTo } = await import('../support/backend');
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

/** 门户登录 */
async function portalLogin(page: Page, email: string) {
  await page.goto('/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/$/);
}

/** 后台登录（邮箱 + 密码 + 2FA） */
async function adminLogin(page: Page, email: string, secret: Buffer) {
  await page.goto('/admin/login');
  await page.getByLabel('邮箱').fill(email);
  await page.getByLabel('密码').fill(E2E_PASSWORD);
  await page.getByRole('button', { name: '下一步' }).click();
  await expect(page.getByLabel('6 位码')).toBeVisible();
  await page.getByLabel('6 位码').fill(totp(secret));
  await page.getByRole('button', { name: '登录' }).click();
  await expect(page).toHaveURL(/\/admin\/home$/);
}

test.beforeEach(() => resetRateLimits());

test('AC-04-02 AC-04-03 AC-04-04 主路径（真界面，经 Nginx）：认证客户门户 /deposit 拿到 TRC20 地址 → 后台应急开关关掉入金（写原因）→ 门户显示暂停和原因 → 打开后地址不变', async ({ page, playwright }) => {
  const staff = seedStaff('E2E 运营', 'sa');
  const email = `b31-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;

  // ① 注册客户（走接口，收码从假邮箱取），再把认证和地址写进库
  const req = await playwright.request.newContext();
  expect((await req.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } })).status()).toBe(200);
  const reg = await req.post('/api/portal/auth/register', {
    data: { email, code: await codeFor(email), password: E2E_PASSWORD, country: 'TH', lang: 'zh' },
  });
  expect(reg.status(), await reg.text()).toBe(200);
  await req.dispose();
  const cond = `email_lc = ${q(email.toLowerCase())}`;
  sql(`UPDATE customer SET status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE ${cond};`);
  sql(
    `INSERT INTO kyc_application (customer_id, version_no, status, doc_type, doc_no_enc, doc_no_hmac, doc_no_last4, submitted_at, decided_at)
     SELECT id, 1, 'APPROVED', 'ID_CARD', UNHEX('00'), REPEAT('a', 64), '0000', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`,
  );
  sql(
    `INSERT INTO deposit_address (customer_id, chain, address, provider, created_at)
     SELECT id, 'TRC20', ${q(ADDRESS)}, 'TOPUP', UTC_TIMESTAMP(3) FROM customer WHERE ${cond};`,
  );

  // ② 门户登录 → 入金页：显示专属地址、支持网络、最近入金空态
  await portalLogin(page, email);
  await page.getByRole('link', { name: '入金' }).first().click();
  await expect(page).toHaveURL(/\/deposit$/);
  await expect(page.getByTestId('dep-address')).toContainText(ADDRESS);
  await expect(page.getByTestId('dep-recent-empty')).toBeVisible();

  // ③ 后台：设置 › 应急开关，入金是第三行；关掉时必须写原因
  await adminLogin(page, staff.email, staff.secret);
  await page.goto('/admin/settings/switches');
  const row = page.getByTestId('sw-deposit');
  await expect(row).toContainText('入金');
  await expect(row).toContainText('开');
  await page.getByTestId('sw-deposit-btn').click();
  const dlg = await shownDialog(page);
  await expect(dlg).toContainText('这里写的原因会原样显示在门户入金页上');
  await dlg.getByLabel('原因（必填，写进审计）').fill('TopUP 维护中，预计明天恢复');
  await dlg.getByRole('checkbox').check();
  await dlg.getByRole('button', { name: '关掉…' }).click();
  await expect(page.getByTestId('sw-deposit-reason')).toContainText('TopUP 维护中，预计明天恢复');
  expect(sql(`SELECT param_value FROM sys_param WHERE param_key = 'DEPOSIT_ENABLED';`)).toBe('0');

  // ④ 回到门户：地址隐藏，显示暂停与原因；库里不再给地址
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-paused')).toContainText('入金暂时暂停');
  await expect(page.getByTestId('dep-paused')).toContainText('TopUP 维护中，预计明天恢复');
  await expect(page.getByTestId('dep-address')).toHaveCount(0);

  // ⑤ 后台再打开：门户地址回来，且还是同一个
  await page.goto('/admin/settings/switches');
  await page.getByTestId('sw-deposit-btn').click();
  const dlg2 = await shownDialog(page);
  await dlg2.getByLabel('原因（必填，写进审计）').fill('维护完了');
  await dlg2.getByRole('checkbox').check();
  await dlg2.getByRole('button', { name: '打开' }).click();
  await expect(page.getByTestId('sw-deposit')).toContainText('开');
  await page.goto('/deposit');
  await expect(page.getByTestId('dep-address')).toContainText(ADDRESS);
});
