import { expect, test } from '../support/fixtures';
import { containerEnv, containerState, holdFromContainers, mailsTo, resetRateLimits, sql, webBodyTempFiles } from '../support/backend';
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
    data: { email, code, password: PASSWORD, country: 'TH', name: '端到端' },
  });
  expect(reg.status(), await reg.text()).toBe(200);
  return email;
}

const SELFIE_BYTES = 20 * 1024;
const ADDR_BYTES = 30 * 1024;

function kycForm(front: Buffer, back: Buffer) {
  return {
    docType: 'ID_CARD',
    docNo: `E2E${randomBytes(6).toString('hex').toUpperCase()}`,
    expiry: '2035-12-31',
    birthDate: '1990-01-01',
    country: 'TH',
    nationality: 'TH',
    // B2：姓名、地址、手机必填；协议在 KYC 提交时签（D1，版本 v1）；自拍、地址证明必传（各一张小图，SELFIE_BYTES / ADDR_BYTES）
    fullName: '端到端',
    address: '1 Test Road, Bangkok',
    phone: '+66812345678',
    terms: 'v1',
    risk: 'v1',
    front: { name: 'front.jpg', mimeType: 'image/jpeg', buffer: front },
    back: { name: 'back.jpg', mimeType: 'image/jpeg', buffer: back },
    selfie: { name: 'selfie.jpg', mimeType: 'image/jpeg', buffer: jpeg(SELFIE_BYTES) },
    addressProof: { name: 'addr.jpg', mimeType: 'image/jpeg', buffer: jpeg(ADDR_BYTES) },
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
  expect(rows.split('\n')).toEqual([`ADDRESS_PROOF\t${ADDR_BYTES}`, `ID_BACK\t${BACK_SMALL}`, `ID_FRONT\t${8 * MB}`, `SELFIE\t${SELFIE_BYTES}`]);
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

test('AC-02-04 经 Nginx：一次提交超过 45 MB 由 Nginx 挡下，回的也是 JSON（不是 Nginx 的 HTML 页面）；免登录的接口上限 4 KB、要登录的 64 KB（PR #29 第 2 轮 🔴1、第 3 轮 🟡1）', async ({ request }) => {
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
  // 免登录的（登录）：正好 4 KB 能过 Nginx（到了 crm-app，回它的 401），多 1 个字节就是 413（第 3 轮 🟡1，依据见 web/nginx.conf）
  const body = (n: number) => { const head = '{"email":"x@example.test","password":"'; return head + 'p'.repeat(n - head.length - 2) + '"}'; };
  const at = await request.post('/api/portal/auth/login', { data: body(4 * 1024), headers: { 'content-type': 'application/json' } });
  expect(at.status(), await at.text()).toBe(401);
  const over = await request.post('/api/portal/auth/login', { data: body(4 * 1024 + 1), headers: { 'content-type': 'application/json' } });
  expect(over.status()).toBe(413);
  expect((await over.json()).code).toBe('REQUEST_TOO_LARGE');
  // 要登录的（门户，带着上面注册来的会话）：正好 64 KB 过 Nginx（crm-app 回的不是 413：这个地址没有接口），多 1 个字节 413。
  // 最大的正常请求（通知模板，最坏约 53 KB）在这以内
  const at64 = await request.post('/api/portal/e2e-no-such-api', { data: body(64 * 1024), headers: { 'content-type': 'application/json' } });
  expect(at64.status(), await at64.text()).not.toBe(413);
  expect([401, 403, 503], '会话查询放行了，Nginx 没拦').not.toContain(at64.status());
  const over64 = await request.post('/api/portal/e2e-no-such-api', { data: body(64 * 1024 + 1), headers: { 'content-type': 'application/json' } });
  expect(over64.status()).toBe(413);
  expect((await over64.json()).code).toBe('REQUEST_TOO_LARGE');
});

// web 被 OOM 杀的修复（PR #28 复审，CI run 49093327289）：/api/portal/kyc 不再由 Nginx 先缓冲请求体（proxy_request_buffering off），
// 边收边转会一直占着 crm-app 的 Tomcat 线程，所以同一个 IP 同时最多 2 个、两次收到数据之间超过 15 秒就断（web/nginx.conf）。
// PR #29 第 2 轮 🟡2：Nginx 读请求体之前先问 crm-app 登录了没有（auth_request），没登录的立刻 401、不占名额；
// crm-app 再按客户限同时 1 个、限上传总时长 120 秒和"过了 10 秒平均不低于 10 KB/s"（KycUploadGuard、SlowUploadValve）。
// 下面直接开 TCP 连接、只发一点请求体就停住（或慢慢发），模拟慢上传。
const BASE = new URL(process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081');
interface Held {
  sock: net.Socket;
  /** 收到第一段回应（状态行）时：回应文字和时刻 */
  answered: Promise<{ text: string; at: number }>;
  /** 连接关掉时：收到的全部回应和时刻 */
  closed: Promise<{ text: string; at: number }>;
  /** 收到的回应（到目前为止） */
  text: () => string;
}
/** 开一个 TCP 连接发 POST 请求头（声明 declared 字节）+ 开头 first 字节的请求体，然后停住 */
function rawPost(path: string, opts: { cookie?: string; declared: number; first: number; type?: string; raw?: boolean }): Held {
  const sock = net.connect(Number(BASE.port || 80), BASE.hostname);
  const chunks: Buffer[] = [];
  const text = () => Buffer.concat(chunks).toString('utf8');
  let answer: (v: { text: string; at: number }) => void = () => {};
  const answered = new Promise<{ text: string; at: number }>((r) => (answer = r));
  const closed = new Promise<{ text: string; at: number }>((resolve) => {
    sock.on('data', (d) => {
      chunks.push(d);
      answer({ text: text(), at: Date.now() });
    });
    sock.on('error', () => {});
    sock.on('close', () => {
      answer({ text: text(), at: Date.now() });
      resolve({ text: text(), at: Date.now() });
    });
  });
  const kyc = path === '/api/portal/kyc';
  const lead = opts.raw ? '' : kyc ? `--x\r\nContent-Disposition: form-data; name="front"; filename="f.jpg"\r\nContent-Type: image/jpeg\r\n\r\n` : '{"email":"x@example.test","password":"';
  sock.write(
    `POST ${path} HTTP/1.1\r\nHost: ${BASE.host}\r\nContent-Type: ${opts.type ?? (kyc ? 'multipart/form-data; boundary=x' : 'application/json')}\r\n` +
      `Content-Length: ${opts.declared}\r\n${opts.cookie ? `Cookie: crm_portal=${opts.cookie}\r\n` : ''}\r\n` + lead + 'a'.repeat(Math.max(0, opts.first - lead.length)),
  );
  return { sock, answered, closed, text };
}
/** 登录了的证件上传：声明 20 MB，先发 first 字节后停住 */
const stalledUpload = (cookie: string, first = 1024) => rawPost('/api/portal/kyc', { cookie, declared: 20 * MB, first });
/** 每 everyMs 毫秒再发 bytes 个字节，直到连接关掉 */
function drip(h: Held, bytes: number, everyMs: number) {
  const t = setInterval(() => { if (!h.sock.destroyed) h.sock.write('a'.repeat(bytes)); }, everyMs);
  void h.closed.then(() => clearInterval(t));
  return t;
}
/** 新开一个请求上下文、注册一个客户，返回它的门户会话（Cookie 的值） */
async function newCustomer(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright'], tag: string) {
  const ctx = await playwright.request.newContext({ baseURL: BASE.origin });
  await register(ctx, tag);
  const cookie = (await ctx.storageState()).cookies.find((c) => c.name === 'crm_portal')?.value;
  expect(cookie, '注册后有门户会话').toBeTruthy();
  return { ctx, cookie: cookie! };
}
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

test('经 Nginx：同一个 IP 已有 2 个证件上传在传时，第 3 个立即回 503 + JSON 的 BUSY（带 traceId），不排队、不占 crm-app 的线程', async ({ playwright }) => {
  // crm-app 每个客户同时只收 1 个上传，所以占住 Nginx 的 2 个名额要 2 个客户；第 3 个人来传
  const a = await newCustomer(playwright, 'busya');
  const b = await newCustomer(playwright, 'busyb');
  const c = await newCustomer(playwright, 'busyc');
  const held = [stalledUpload(a.cookie), stalledUpload(b.cookie)];
  try {
    // 两个连接都进了 location（Nginx 已经开始往 crm-app 转）再发第 3 个
    await sleep(1000);
    const t0 = Date.now();
    const res = await c.ctx.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 });
    expect(res.status(), await res.text()).toBe(503);
    expect(res.headers()['content-type']).toContain('application/json');
    const body = await res.json();
    expect(body.code).toBe('BUSY');
    // 🟢3：带追踪号，是 Nginx 的 $request_id（32 位十六进制；转给 crm-app 的 X-Trace-Id 也是它，scripts/check-nginx.mjs 查配置）
    expect(body.traceId).toMatch(/^[0-9a-f]{32}$/);
    expect(Date.now() - t0, '应立即回，不排队').toBeLessThan(5_000);
    // PR #29 第 3 轮 🟢6：名额满了，同一个地址 GET 看审核状态照常（不带请求体的不占上传名额）
    const st = await c.ctx.get('/api/portal/kyc', { timeout: 10_000 });
    expect(st.status(), await st.text()).toBe(200);
  } finally {
    for (const h of held) h.sock.destroy();
  }
  // 那两个断开以后名额放回：第 3 个人能传了
  await expect
    .poll(async () => (await c.ctx.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 })).status(), { timeout: 10_000 })
    .toBe(200);
  for (const x of [a, b, c]) await x.ctx.dispose();
});

test('经 Nginx（PR #29 第 2 轮 🟡2）：没登录的证件上传立刻 401 + JSON，不等请求体、不占上传名额——3 个没登录的挂着时登录了的照样能传', async ({ playwright }) => {
  const held = [0, 1, 2].map(() => rawPost('/api/portal/kyc', { declared: 20 * MB, first: 1024 }));
  const me = await newCustomer(playwright, 'unauth');
  try {
    for (const h of held) {
      const t0 = Date.now();
      const { text, at } = await h.answered;
      expect(text, text).toMatch(/^HTTP\/1\.1 401/);
      expect(text).toContain('"code":"NOT_SIGNED_IN"');
      expect(text).toMatch(/"traceId":"[0-9a-f]{32}"/);
      expect(at - t0, '立刻回，不等剩下的 20 MB').toBeLessThan(3_000);
    }
    const res = await me.ctx.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 });
    expect(res.status(), await res.text()).toBe(200);
  } finally {
    for (const h of held) h.sock.destroy();
    await me.ctx.dispose();
  }
});

test('经 Nginx（PR #29 第 2 轮 🟡2）：同一个客户第 2 个上传立刻回 409 UPLOAD_IN_PROGRESS', async ({ playwright }) => {
  const me = await newCustomer(playwright, 'twice');
  const first = stalledUpload(me.cookie);
  try {
    await sleep(1000);
    const res = await me.ctx.post('/api/portal/kyc', { multipart: kycForm(jpeg(1024), jpeg(1024)), timeout: 10_000 });
    expect(res.status(), await res.text()).toBe(409);
    expect((await res.json()).code).toBe('UPLOAD_IN_PROGRESS');
  } finally {
    first.sock.destroy();
    await me.ctx.dispose();
  }
});

test('经 Nginx：证件上传 15 秒没有新数据就被 Nginx 断开（client_body_timeout），慢上传不能一直占着连接', async ({ playwright }) => {
  test.setTimeout(60_000);
  const me = await newCustomer(playwright, 'idle');
  const t0 = Date.now();
  const h = stalledUpload(me.cookie);
  const timer = setTimeout(() => h.sock.destroy(), 30_000);
  const { at } = await h.closed;
  clearTimeout(timer);
  await me.ctx.dispose();
  const s = (at - t0) / 1000;
  // 14 秒以上（是 15 秒的超时断的，不是立即被拒）、30 秒以内（不是我们自己 destroy 的）
  expect(s, `${s} 秒后断开`).toBeGreaterThan(14);
  expect(s, `${s} 秒后断开`).toBeLessThan(29);
});

test('经 Nginx（PR #29 第 2 轮 🟡2）：每 2 秒只来 100 字节的上传（每次都在 Nginx 的 15 秒以内），过了 10 秒平均低于 10 KB/s 被 crm-app 断开、回 408', async ({ playwright }) => {
  test.setTimeout(60_000);
  const me = await newCustomer(playwright, 'slow');
  const t0 = Date.now();
  const h = stalledUpload(me.cookie);
  drip(h, 100, 2_000);
  const timer = setTimeout(() => h.sock.destroy(), 30_000);
  const { text, at } = await h.answered;
  clearTimeout(timer);
  h.sock.destroy();
  await me.ctx.dispose();
  const s = (at - t0) / 1000;
  expect(text, text).toMatch(/^HTTP\/1\.1 408/);
  // 10 秒宽限期后第一次收到数据时断（≤ 12 秒），早于 Nginx 的 15 秒
  expect(s, `${s} 秒后回 408`).toBeGreaterThan(9.5);
  expect(s, `${s} 秒后回 408`).toBeLessThan(14);
});

/** 整个 multipart 请求体（和 kycForm 同样的字段），给下面按固定速度慢慢发 */
function kycBody(files: Record<string, Buffer>) {
  const B = 'crmslow';
  const text = { docType: 'ID_CARD', docNo: `E2E${randomBytes(6).toString('hex').toUpperCase()}`, expiry: '2035-12-31', birthDate: '1990-01-01', country: 'TH', nationality: 'TH',
    fullName: '端到端', address: '1 Test Road, Bangkok', phone: '+66812345678', terms: 'v1', risk: 'v1' };
  const parts: Buffer[] = [];
  for (const [k, v] of Object.entries(text)) parts.push(Buffer.from(`--${B}\r\nContent-Disposition: form-data; name="${k}"\r\n\r\n${v}\r\n`));
  for (const [k, v] of Object.entries(files)) {
    parts.push(Buffer.from(`--${B}\r\nContent-Disposition: form-data; name="${k}"; filename="${k}.jpg"\r\nContent-Type: image/jpeg\r\n\r\n`), v, Buffer.from('\r\n'));
  }
  parts.push(Buffer.from(`--${B}--\r\n`));
  return { type: `multipart/form-data; boundary=${B}`, body: Buffer.concat(parts) };
}

// 客户与门户第 4 条（Amos 01-01 定：照片照旧不压缩，上传总时限 120 秒放宽到 300 秒；默认值由 deploy/crm.test.mjs、limits.test.ts 核）。
// 时限可配（CRM_KYC_UPLOAD_MAX_SECONDS）：CI 的 e2e 整套配成 20 秒（.github/workflows/ci.yml），慢网按比例缩，测的是同一件事——
// ① 主流程：慢网客户一次传正面、反面、自拍 3 张照片，要传的时间在时限的一半以上、没超时限，能传上去；② 一直没传完的到时限被 crm-app 断开、回 408（Nginx 的超时都是"两次之间"，不会先断）。
// 两件同时跑（workers 1，串着跑要多等一轮）。速度都在最低速度（10 KB/s）以上。
test('经 Nginx（客户与门户第 4 条，Amos 01-01 定）：慢网一次传 3 张照片、用掉时限一大半也能传上去；一直没传完的到时限才被断开、回 408', async ({ playwright }) => {
  const max = Number(containerEnv('crm-app', 'CRM_KYC_UPLOAD_MAX_SECONDS') ?? 300);
  expect(max, 'e2e 整套的上传时限（CI 配 20 秒；配多大用例就等多久）').toBeGreaterThanOrEqual(12);
  test.setTimeout((max + 60) * 1000);
  const slow = await newCustomer(playwright, 'slow3');
  const long = await newCustomer(playwright, 'long');
  const t0 = Date.now();
  // ②：声明 20 MB、每秒 16 KB 一直发
  const h = stalledUpload(long.cookie, 16 * 1024);
  drip(h, 16 * 1024, 1_000);
  const timer = setTimeout(() => h.sock.destroy(), (max + 40) * 1000);
  // ①：真的 multipart，每秒 16 KB；3 张照片一共约 0.65 × 时限 秒的量
  const photo = Math.floor((max * 0.65 * 16 * 1024) / 3);
  const { type, body } = kycBody({ front: jpeg(photo), back: jpeg(photo), selfie: jpeg(photo), addressProof: jpeg(ADDR_BYTES) });
  const up = rawPost('/api/portal/kyc', { cookie: slow.cookie, declared: body.length, first: 0, type, raw: true });
  let sent = 0;
  const pace = setInterval(() => {
    if (up.sock.destroyed || sent >= body.length) return clearInterval(pace);
    up.sock.write(body.subarray(sent, sent + 16 * 1024));
    sent += 16 * 1024;
  }, 1_000);
  const upTimer = setTimeout(() => up.sock.destroy(), (max + 30) * 1000);
  const done = await up.answered;
  // 状态行和 JSON 可能分两段到：最多再等 5 秒收齐
  for (let i = 0; i < 50 && !up.text().includes('SUBMITTED') && !up.sock.destroyed; i++) await sleep(100);
  clearTimeout(upTimer);
  clearInterval(pace);
  const full = up.text();
  up.sock.destroy();
  const s1 = (done.at - t0) / 1000;
  expect(full, full).toMatch(/^HTTP\/1\.1 200/);
  expect(full).toContain('"status":"SUBMITTED"');
  expect(s1, `${s1} 秒传完（时限 ${max} 秒：要用掉一半以上才算"慢网"）`).toBeGreaterThan(max * 0.5);
  const { text, at } = await h.answered;
  clearTimeout(timer);
  h.sock.destroy();
  await slow.ctx.dispose();
  await long.ctx.dispose();
  const s = (at - t0) / 1000;
  expect(text, text).toMatch(/^HTTP\/1\.1 408/);
  expect(s, `${s} 秒后回 408（时限 ${max} 秒）`).toBeGreaterThan(max - 1);
  expect(s, `${s} 秒后回 408（时限 ${max} 秒）`).toBeLessThan(max + 6);
});

// 只覆盖 HTTP/1.1（这里的连接都是明文 HTTP/1.1，带 Content-Length）。HTTP/2 下不带长度、超过上限的请求，Nginx 回 413 之前会写一次临时文件
// （最多一个缓冲，内存上没有影响；PR #29 第 5 轮复审 🟢，记录，不另测）。
test('经 Nginx（PR #29 第 2 轮 🟡1）：请求体超过 16 KB 后停住，Nginx 不写临时文件——证件上传边收边转，别的接口 64 KB 以内放内存', async ({ playwright }) => {
  const me = await newCustomer(playwright, 'temp');
  const me2 = await newCustomer(playwright, 'temp2');
  expect(webBodyTempFiles(), '开始前没有').toEqual([]);
  // 证件上传：送 64 KB 后停住（缓冲开着时 Nginx 会先把它写进 client_temp）
  const up = stalledUpload(me.cookie, 64 * 1024);
  // 要登录的别的接口（第 3 轮起免登录的只收 4 KB）：登录了的客户送 60 KB（大于默认缓冲 16 KB、小于 64 KB）后停住
  const api = rawPost('/api/portal/e2e-no-such-api', { cookie: me2.cookie, declared: 63 * 1024, first: 60 * 1024 });
  try {
    await sleep(2000);
    expect(up.text(), '证件上传还在传（没被拒）').toBe('');
    expect(api.text(), '登录请求还在等请求体（没被拒）').toBe('');
    expect(webBodyTempFiles(), 'web 没打开请求体临时文件').toEqual([]);
  } finally {
    up.sock.destroy();
    api.sock.destroy();
    await me.ctx.dispose();
    await me2.ctx.dispose();
  }
});

test('经 Nginx（PR #29 第 3 轮 🟡1）：没登录的人往要登录的接口发带请求体的请求，Nginx 不等请求体、立刻 401（后台照抄 crm-app 的码），不占名额', async () => {
  for (const [path, code] of [['/api/admin/notices/read-all', 'UNAUTHORIZED'], ['/api/portal/e2e-no-such-api', 'NOT_SIGNED_IN']] as const) {
    const t0 = Date.now();
    const h = rawPost(path, { declared: 60 * 1024, first: 100 });
    try {
      const a = await h.answered;
      expect(a.at - t0, `${path} 立刻回`).toBeLessThan(3000);
      expect(a.text, path).toMatch(/^HTTP\/1\.1 401/);
      const json = JSON.parse(a.text.slice(a.text.indexOf('\r\n\r\n') + 4).replace(/^[0-9a-f]+\r\n/, '').split('\r\n')[0]);
      expect(json.code, path).toBe(code);
      expect(json.traceId, path).toMatch(/^[0-9a-f]{32}$/);
    } finally {
      h.sock.destroy();
    }
  }
});

// PR #29 第 3 轮 🟡1（复审实测证实）：第 2 轮的 /api/ 有一个全站 64 个的上限，4 个地址 × 16 个没登录的连接往门户登录送请求体、每隔几秒补 1 个字节，
// 整个 /api/（含后台 /me、后台登录）一直 503。现在免登录的接口只按 IP 限、没有全站上限，要登录的名额只给登录了的人。
// 本机的请求经端口映射进来都是同一个地址，所以从整套里别的 4 个容器（各一个地址）发挂住的请求，再从本机看后台和门户还能不能用。
test('经 Nginx（PR #29 第 3 轮 🟡1）：4 个地址各挂满 16 个没登录的请求后，后台 GET /me、门户已登录的查询、后台登录照常，没登录的写请求立刻 401（不是 BUSY）', async ({ playwright }) => {
  const token = process.env.CRM_E2E_TEST_ADMIN_TOKEN;
  expect(token, '要测试管理员令牌（CRM_E2E_TEST_ADMIN_TOKEN，CI 每次随机生成）').toBeTruthy();
  const me = await newCustomer(playwright, 'flood');
  const ips = holdFromContainers(['crm-app', 'mt-gateway', 'mt5-sim', 'mysql'], { path: '/api/portal/auth/login', conns: 16, declared: 4000, first: 3000, rounds: 5 });
  expect(new Set(ips).size, `4 个不同的地址：${ips.join(', ')}`).toBe(4);
  const admin = await playwright.request.newContext({ baseURL: BASE.origin, extraHTTPHeaders: { 'X-Crm-Test-Admin': token! } });
  try {
    await sleep(4000); // 等 64 个连接都连上、请求头和 3000 字节都送到
    const adminMe = await admin.get('/api/admin/me', { timeout: 10_000 });
    expect(adminMe.status(), await adminMe.text()).toBe(200);
    const portalMe = await me.ctx.get('/api/portal/auth/me', { timeout: 10_000 });
    expect(portalMe.status(), await portalMe.text()).toBe(200);
    const kycStatus = await me.ctx.get('/api/portal/kyc', { timeout: 10_000 });
    expect(kycStatus.status(), await kycStatus.text()).toBe(200);
    const login = await admin.post('/api/admin/auth/login', { data: { email: 'nobody@example.test', password: 'x' }, timeout: 10_000 });
    expect(login.status(), await login.text()).toBe(401);
    const write = await playwright.request.newContext({ baseURL: BASE.origin });
    const w = await write.post('/api/admin/notices/read-all', { data: {}, timeout: 10_000 });
    expect(w.status(), await w.text()).toBe(401);
    await write.dispose();
  } finally {
    await admin.dispose();
    await me.ctx.dispose();
  }
});

test('经 Nginx（PR #29 第 2 轮 🔴1、🟢3）：同一个 IP 已有 16 个接口请求在收请求体时，第 17 个立即回 503 BUSY（带 traceId）；断开后恢复', async ({ request }) => {
  const held = Array.from({ length: 16 }, () => rawPost('/api/portal/auth/login', { declared: 1000, first: 100 }));
  try {
    await sleep(1000);
    const res = await request.post('/api/portal/auth/login', { data: { email: 'x@example.test', password: 'x' }, timeout: 10_000 });
    expect(res.status(), await res.text()).toBe(503);
    const body = await res.json();
    expect(body.code).toBe('BUSY');
    expect(body.traceId).toMatch(/^[0-9a-f]{32}$/);
  } finally {
    for (const h of held) h.sock.destroy();
  }
  await expect
    .poll(async () => (await request.post('/api/portal/auth/login', { data: { email: 'x@example.test', password: 'x' }, timeout: 10_000 })).status(), { timeout: 10_000 })
    .toBe(401);
  // 转给 crm-app 的追踪号是 Nginx 的 $request_id：客户自己带的 X-Trace-Id 被换掉（crm-app 回的是 32 位十六进制，不是客户带的）
  const own = await request.post('/api/portal/auth/login', { data: { email: 'x@example.test', password: 'x' }, headers: { 'x-trace-id': 'e2eclienttrace0001' } });
  expect(own.headers()['x-trace-id']).toMatch(/^[0-9a-f]{32}$/);
});

// 放在本文件最后：上面几条（含 30 MB 连发、慢上传）跑完，web 没被 OOM 杀、也没重启过（restart: unless-stopped 会把被杀的拉起来，
// 后面的用例照样能过，所以要单独查）
test('经 Nginx：证件上传的用例跑完，web 容器没被 OOM 杀、没重启过', () => {
  const st = containerState('web');
  expect(st, JSON.stringify(st)).toEqual({ oomKilled: false, restarts: 0, running: true });
});
