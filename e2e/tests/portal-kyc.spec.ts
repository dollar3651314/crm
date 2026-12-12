import { expect, test } from '../support/fixtures';
import { mailsTo, resetRateLimits, sql } from '../support/backend';
import { randomBytes } from 'node:crypto';

// 门户"注册 + KYC"经 Nginx 走一遍（第 2 批 PR-③ 第 2 轮 🟡3、🟡9）：只用接口（门户的认证页面还没交付），
// 请求从本机 8081 进 web 容器的 Nginx，再转给 crm-app——Nginx 的请求体上限、413 回什么，只有这样才测得到（MockMvc、直连 crm-app 都绕过了它）。
// 验证码从模拟器的假邮箱读。请求里没有令牌之类的东西，但证件文件很大，不留 trace。
test.use({ trace: 'off' });

const MB = 1024 * 1024;
const PASSWORD = 'Portal-e2e-pass-9';

/** 指定大小的"JPEG"：开头是 JPEG 的魔数（FF D8 FF E0），后面随机字节（crm-app 只按开头判类型） */
function jpeg(size: number): Buffer {
  const b = randomBytes(size);
  b[0] = 0xff;
  b[1] = 0xd8;
  b[2] = 0xff;
  b[3] = 0xe0;
  return b;
}

/** 注册一个新客户，返回邮箱；request 自己带着会话 Cookie */
async function register(request: import('@playwright/test').APIRequestContext, tag: string): Promise<string> {
  const email = `e2e-${tag}-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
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
  const reg = await request.post('/api/portal/auth/register', {
    data: { email, code, password: PASSWORD, country: 'TH', name: '端到端', terms: true, risk: true },
  });
  expect(reg.status(), await reg.text()).toBe(200);
  return email;
}

function kycForm(front: Buffer, back: Buffer) {
  return {
    docType: 'ID_CARD',
    docNo: `E2E${randomBytes(6).toString('hex').toUpperCase()}`,
    expiry: '2035-12-31',
    birthDate: '1990-01-01',
    country: 'TH',
    nationality: 'TH',
    front: { name: 'front.jpg', mimeType: 'image/jpeg', buffer: front },
    back: { name: 'back.jpg', mimeType: 'image/jpeg', buffer: back },
  };
}

test.beforeEach(() => resetRateLimits());

// 正面 8 MB 走"大于 1 MB"那条路（控制器边读边加密），反面约 500 KB 走"小于 1 MB"那条路（读进内存）：一次提交两条路都经 Nginx 走到（PR #23 联合审查 🟢）。
// 以前整站 12 MB 上限那个回退由下面"10 MB + 1 字节 + 10 MB + 10 MB"那条守着（30 MB 的请求要能到 crm-app、回它的 JSON 413）
const BACK_SMALL = 500 * 1024;
test('AC-02-01 AC-02-04 经 Nginx：注册后提交正面 8 MB、反面约 500 KB 的身份证照片能成功（大于、小于 1 MB 两条路都走到），存下来的大小一致', async ({ request }) => {
  const email = await register(request, 'kyc8m');
  const me = await request.get('/api/portal/auth/me');
  expect(me.status()).toBe(200);
  const res = await request.post('/api/portal/kyc', { multipart: kycForm(jpeg(8 * MB), jpeg(BACK_SMALL)), timeout: 60_000 });
  expect(res.status(), await res.text()).toBe(200);
  const body = await res.json();
  expect(body.status).toBe('SUBMITTED');
  const rows = sql(
    `SELECT d.kind, d.bytes FROM kyc_doc d JOIN kyc_application a ON a.id = d.application_id JOIN customer c ON c.id = a.customer_id WHERE c.email_lc = '${email.toLowerCase()}' ORDER BY d.kind;`,
  );
  expect(rows.split('\n')).toEqual([`ID_BACK\t${BACK_SMALL}`, `ID_FRONT\t${8 * MB}`]);
  const view = await request.get('/api/portal/kyc');
  expect(view.status()).toBe(200);
  expect((await view.json()).status).toBe('SUBMITTED');
});

// 每次 10 秒内必须回（第 3 轮收尾 CI 上抓到的卡死）：Nginx 到 crm-app 用 HTTP/1.0 时，crm-app 不等读完就回的 413 没有长度、
// 靠关连接表示结束，而它要先把剩下的请求体读掉才关；Nginx 收到回应就不再送——两边互相等，到 60 秒超时再 504。
// 修法是 web/nginx.conf 证件上传那段的 proxy_http_version 1.1。变异实测（去掉这一行）：后面只跟 1 MB 时约 1/12 卡住，
// 后面再跟 20 MB 时约 7/10 卡住，所以除了 1 次"10 MB + 1 字节 + 1 MB"，再发 3 次"10 MB + 1 字节 + 10 MB + 10 MB"，漏掉回退的概率约 3%
test('AC-02-04 经 Nginx：单张 10 MB + 1 字节被拒（crm-app 回 JSON 的 413 DOC_TOO_LARGE），连发 4 次都立即回，不留单', async ({ request }) => {
  test.setTimeout(90_000);
  const email = await register(request, 'kyc10m1');
  for (let i = 0; i < 4; i++) {
    const form = i === 0
      ? kycForm(jpeg(10 * MB + 1), jpeg(1 * MB))
      : { ...kycForm(jpeg(10 * MB + 1), jpeg(10 * MB)), passport: { name: 'p.jpg', mimeType: 'image/jpeg', buffer: jpeg(10 * MB) } };
    const res = await request.post('/api/portal/kyc', { multipart: form, timeout: 10_000 });
    expect(res.status(), `第 ${i + 1} 次`).toBe(413);
    expect(res.headers()['content-type']).toContain('application/json');
    expect((await res.json()).code).toBe('DOC_TOO_LARGE');
  }
  expect(sql(`SELECT COUNT(*) FROM kyc_application a JOIN customer c ON c.id = a.customer_id WHERE c.email_lc = '${email.toLowerCase()}';`)).toBe('0');
});

test('AC-02-04 经 Nginx：一次提交超过 45 MB 由 Nginx 挡下，回的也是 JSON（不是 Nginx 的 HTML 页面）；别的接口仍是 1 MB 上限', async ({ request }) => {
  await register(request, 'kyc46m');
  const big = await request.post('/api/portal/kyc', {
    multipart: { ...kycForm(jpeg(10 * MB), jpeg(10 * MB)), passport: { name: 'p.jpg', mimeType: 'image/jpeg', buffer: jpeg(10 * MB) }, addressProof: { name: 'a.jpg', mimeType: 'image/jpeg', buffer: jpeg(17 * MB) } },
    timeout: 60_000,
  });
  expect(big.status()).toBe(413);
  expect(big.headers()['content-type']).toContain('application/json');
  expect((await big.json()).code).toBe('DOC_TOO_LARGE');
  const login = await request.post('/api/portal/auth/login', { data: { email: 'x@example.test', password: 'p'.repeat(2 * MB) } });
  expect(login.status()).toBe(413);
  expect(login.headers()['content-type']).toContain('application/json');
  expect((await login.json()).code).toBe('REQUEST_TOO_LARGE');
});
