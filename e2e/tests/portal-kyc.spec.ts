import { expect, test } from '../support/fixtures';
import { containerState, mailsTo, resetRateLimits, sql } from '../support/backend';
import net from 'node:net';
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

// web 被 OOM 杀的修复（PR #28 复审，CI run 49093327289）：/api/portal/kyc 不再由 Nginx 先缓冲请求体（proxy_request_buffering off），
// 边收边转会一直占着 crm-app 的 Tomcat 线程，所以同一个 IP 同时最多 2 个、两次收到数据之间超过 15 秒就断（web/nginx.conf）。
// 下面直接开 TCP 连接、只发一点请求体就停住，模拟慢上传；不登录（Nginx 这一层在登录检查之前）。
const BASE = new URL(process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081');
/** 发一个 POST /api/portal/kyc 的请求头 + 1 KB 请求体（声明 20 MB），然后停住；返回连接和"收到的全部字节 / 关连接"的 Promise */
function stalledUpload() {
  const sock = net.connect(Number(BASE.port || 80), BASE.hostname);
  const chunks: Buffer[] = [];
  const closed = new Promise<{ text: string; at: number }>((resolve) => {
    sock.on('data', (d) => chunks.push(d));
    sock.on('error', () => {});
    sock.on('close', () => resolve({ text: Buffer.concat(chunks).toString('utf8'), at: Date.now() }));
  });
  sock.write(
    `POST /api/portal/kyc HTTP/1.1\r\nHost: ${BASE.host}\r\nContent-Type: multipart/form-data; boundary=x\r\nContent-Length: ${20 * MB}\r\n\r\n` +
      `--x\r\nContent-Disposition: form-data; name="front"; filename="f.jpg"\r\nContent-Type: image/jpeg\r\n\r\n` +
      'a'.repeat(1024),
  );
  return { sock, closed };
}

test('经 Nginx：同一个 IP 已有 2 个证件上传在传时，第 3 个立即回 503 + JSON 的 BUSY（不排队、不占 crm-app 的线程）', async ({ request }) => {
  const held = [stalledUpload(), stalledUpload()];
  try {
    // 两个连接都进了 location（Nginx 已经开始往 crm-app 转）再发第 3 个
    await new Promise((r) => setTimeout(r, 1000));
    const t0 = Date.now();
    const res = await request.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 });
    expect(res.status(), await res.text()).toBe(503);
    expect(res.headers()['content-type']).toContain('application/json');
    expect((await res.json()).code).toBe('BUSY');
    expect(Date.now() - t0, '应立即回，不排队').toBeLessThan(5_000);
  } finally {
    for (const h of held) h.sock.destroy();
  }
  // 那两个断开以后名额放回：没登录的上传又能走到 crm-app（回的是它的 401，不是 Nginx 的 BUSY）
  await expect
    .poll(async () => (await request.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 })).status(), { timeout: 10_000 })
    .not.toBe(503);
});

test('经 Nginx：证件上传 15 秒没有新数据就被 Nginx 断开（client_body_timeout），慢上传不能一直占着连接', async () => {
  test.setTimeout(45_000);
  const t0 = Date.now();
  const h = stalledUpload();
  const timer = setTimeout(() => h.sock.destroy(), 30_000);
  const { at } = await h.closed;
  clearTimeout(timer);
  const s = (at - t0) / 1000;
  // 14 秒以上（是 15 秒的超时断的，不是立即被拒）、30 秒以内（不是我们自己 destroy 的）
  expect(s, `${s} 秒后断开`).toBeGreaterThan(14);
  expect(s, `${s} 秒后断开`).toBeLessThan(29);
});

// 放在本文件最后：上面几条（含 30 MB 连发、慢上传）跑完，web 没被 OOM 杀、也没重启过（restart: unless-stopped 会把被杀的拉起来，
// 后面的用例照样能过，所以要单独查）
test('经 Nginx：证件上传的用例跑完，web 容器没被 OOM 杀、没重启过', () => {
  const st = containerState('web');
  expect(st, JSON.stringify(st)).toEqual({ oomKilled: false, restarts: 0, running: true });
});
