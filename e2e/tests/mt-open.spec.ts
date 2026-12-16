import { expect, test } from '../support/fixtures';
import { mailsTo, resetRateLimits, sql } from '../support/backend';
import { randomBytes } from 'node:crypto';

// B2-2～B2-8 第 3 轮（第 14 项）：门户开户真的经 crm-app → mt-gateway → mt5-sim 走一遍。
// 以前 compose 没给两边传 GATEWAY_SERVICE_TOKEN，网关对 crm-app 一律 503，单元测试全用假网关，真链路没开过一次户。
// 只用接口（门户的开户页面还没交付）；请求从本机 8081 经 web 的 Nginx 进 crm-app。开户后到模拟器（compose.build.yml 把 8095 映射到本机）按登录号查。
// 请求里有 MT5 新密码，不留 trace。
test.use({ trace: 'off' });

const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
const PASSWORD = 'Portal-e2e-pass-9';

/** 注册一个新客户，返回 { email, id }；request 自己带着会话 Cookie */
async function register(request: import('@playwright/test').APIRequestContext): Promise<{ email: string; id: number }> {
  const email = `e2e-mtopen-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const sent = await request.post('/api/portal/auth/code', { data: { email, purpose: 'register' } });
  expect(sent.status(), await sent.text()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await request.post('/api/portal/auth/register', { data: { email, code, password: PASSWORD, country: 'TH', name: '端到端开户' } });
  expect(reg.status(), await reg.text()).toBe(200);
  const id = Number(sql(`SELECT id FROM customer WHERE email_lc = '${email.toLowerCase()}'`));
  expect(id).toBeGreaterThan(0);
  return { email, id };
}

/** 直接问模拟器（不经网关）：同一个 Web API，回 { retcode, answer } */
async function simCall(command: string, params: Record<string, string | number>) {
  const qs = new URLSearchParams(Object.entries(params).map(([k, v]) => [k, String(v)]));
  const res = await fetch(`${SIM}/api/${command}?${qs}`, { signal: AbortSignal.timeout(5000) });
  expect(res.status, `${command} HTTP`).toBe(200);
  return (await res.json()) as { retcode: string; answer?: Record<string, unknown> };
}

test.beforeEach(() => resetRateLimits());

test('门户开户经网关真开到模拟器：STANDARD、杠杆 100 → DONE 拿到登录号，模拟器里查得到（组、杠杆对得上），账号快照写了类型代码；改只读密码后模拟器认新密码', async ({ request }) => {
  const { id } = await register(request);
  // 跳过 KYC（另有 portal-kyc 用例）：直接把客户置为已认证，开户只认这个状态
  sql(`UPDATE customer SET status = 'ACTIVE', kyc_verified_at = UTC_TIMESTAMP(3) WHERE id = ${id}`);

  const types = await request.get('/api/portal/accounts/types');
  expect(types.status()).toBe(200);
  const typesText = await types.text();
  expect(typesText).toContain('"STANDARD"');
  expect(typesText, '门户不给 MT5 组名').not.toContain('real\\\\');

  const res = await request.post('/api/portal/accounts', { data: { type: 'STANDARD', leverage: 100 }, timeout: 60_000 });
  const text = await res.text();
  expect(res.status(), text).toBe(200);
  const body = JSON.parse(text);
  expect(body.status, text).toBe('DONE');
  const login = Number(body.login);
  expect(login).toBeGreaterThan(0);

  // 模拟器里真有这个账号：组是 STANDARD 对应的 real\standard、杠杆 100
  const got = await simCall('user/get', { login });
  expect(got.retcode).toBe('0 Done');
  expect(got.answer?.Login).toBe(login);
  expect(got.answer?.Group).toBe('real\\standard');
  expect(got.answer?.Leverage).toBe(100);

  // crm 这边：开户单 DONE、账号快照带类型代码、号池记为已用
  expect(sql(`SELECT status FROM mt_open_order WHERE customer_id = ${id} AND login = ${login}`)).toBe('DONE');
  expect(sql(`SELECT CONCAT(account_type_code, '|', leverage) FROM mt_account WHERE login = ${login} AND customer_id = ${id}`)).toBe('STANDARD|100');
  expect(sql(`SELECT status FROM mt_login_pool WHERE login = ${login}`)).toBe('USED');

  // 账号列表：有这个账号、类型是我方代码，没有 MT5 组名
  const list = await request.get('/api/portal/accounts');
  const listText = await list.text();
  expect(list.status(), listText).toBe(200);
  const acc = (JSON.parse(listText).accounts as Array<Record<string, unknown>>).find((a) => Number(a.login) === login);
  expect(acc, listText).toBeTruthy();
  expect(acc!.type).toBe('STANDARD');
  expect(listText, '门户不给 MT5 组名').not.toContain('real\\\\');

  // CU-08：改只读密码，经网关的 user/change_password 到模拟器；模拟器认新密码
  const newPass = `Inv${randomBytes(4).toString('hex')}9`;
  const pw = await request.post(`/api/portal/accounts/${login}/password`, { data: { type: 'investor', password: newPass } });
  expect(pw.status(), await pw.text()).toBe(200);
  expect(await pw.text(), '回应里没有密码').not.toContain(newPass);
  expect((await simCall('user/check_password', { login, type: 'investor', password: newPass })).retcode).toBe('0 Done');
  // 别人的 / 不存在的登录号：404，不调 MT5
  const other = await request.post(`/api/portal/accounts/${login + 999_999}/password`, { data: { type: 'main', password: newPass } });
  expect(other.status()).toBe(404);
});
