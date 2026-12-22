import { expect, test } from '../support/fixtures';
import { mailsTo, resetRateLimits, sql } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 第 7 批 B7-7（R-05-02、AC-05-53，AC 层级"两者"的门户这一半）：客户 2 小时前改了邮箱，在门户出金页真界面提交 → 页面提示
// "改邮箱后 24 小时内不能出金"，库里不建单、不冻结。改邮箱功能本身本批不做（第 7 批 Q6 A），直接写 customer.email_changed_at；
// 余额也直接写（只为过前端"超过可用"的检查，改邮箱这一条拦在余额之前）。请求都经 Nginx（本机 8081 → web 容器 → crm-app）。
test.use({ trace: 'off' });
test.setTimeout(120_000);

const PASSWORD = 'Portal-b77-pass-9';
const ADDRESS = 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv';
const CODE_SENT = '验证码已发出，请查收邮箱。';

async function codeFor(email: string, after: number): Promise<string> {
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text));
      code = m.length > after ? (m[m.length - 1].text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  return code;
}

test.beforeEach(() => resetRateLimits());

test('AC-05-53 改邮箱 2 小时后在门户出金页提交：提示"改邮箱后 24 小时内不能出金"，不建单、不冻结', async ({ page }) => {
  // ① 注册、登录（page.request 和页面共用会话 Cookie）
  const email = `e2e-b77-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const sent = await page.request.post('/api/portal/auth/code', { data: { email, purpose: 'register', country: 'TH' } });
  expect(sent.status(), await sent.text()).toBe(200);
  const reg = await page.request.post('/api/portal/auth/register', {
    data: { email, code: await codeFor(email, 0), password: PASSWORD, country: 'TH', name: '改邮箱', lang: 'zh' },
  });
  expect(reg.status(), await reg.text()).toBe(200);
  const login = await page.request.post('/api/portal/auth/login', { data: { email, password: PASSWORD } });
  expect(login.status(), await login.text()).toBe(200);
  const cust = sql(`SELECT id FROM customer WHERE email_lc = '${email.toLowerCase()}';`);
  expect(cust).toMatch(/^\d+$/);
  sql(`UPDATE wallet SET balance = 500.00 WHERE customer_id = ${cust} AND kind = 'MAIN';`);
  sql(`UPDATE customer SET email_changed_at = UTC_TIMESTAMP(3) - INTERVAL 2 HOUR WHERE id = ${cust};`);

  // ② 门户出金页：填地址、金额，发验证码、填上，提交
  await page.goto('/withdraw');
  await expect(page.getByTestId('wd-quote')).toContainText('500.00');
  await page.getByTestId('wd-address').fill(ADDRESS);
  await page.getByTestId('wd-amount').fill('100');
  const mailsBefore = (await mailsTo(email)).filter((x) => /\b\d{6}\b/.test(x.text)).length;
  resetRateLimits();   // 同一邮箱 60 秒只能发 1 次码（R-01-06），注册的码刚发过；清掉 vc:* 再发出金的码
  await page.getByTestId('wd-send-code').click();
  await expect(page.getByTestId('wd-notice')).toHaveText(CODE_SENT);
  await page.getByTestId('wd-code').fill(await codeFor(email, mailsBefore));
  await page.getByTestId('wd-submit').click();

  // ③ 页面提示、库里没动
  await expect(page.getByTestId('wd-notice')).toHaveText('改邮箱后 24 小时内不能出金');
  expect(sql(`SELECT COUNT(*) FROM fund_tx WHERE type = 'WITHDRAW' AND customer_id = ${cust};`)).toBe('0');
  expect(sql(`SELECT frozen FROM wallet WHERE customer_id = ${cust} AND kind = 'MAIN';`)).toBe('0.00');
});
