import { expect, test } from '../support/fixtures';
import { containerEnv, mailsTo, resetRateLimits } from '../support/backend';
import net from 'node:net';
import { randomBytes } from 'node:crypto';

// 真跑的长上传（crm-tools#2；#348 审查 crm-review#77 🟡1，客户与门户第 4 条）：e2e 整套把上传时限缩成 20 秒、慢网用例按比例缩（e2e/tests/portal-kyc.spec.ts），
// "一次上传超过 60 秒也能传完"就没有真跑的用例了。这里在 e2e-demo 的最后单独跑（只在推到 staging、手动触发时），crm-app 用默认上传时限 300 秒（compose.yml），
// 不重建容器（#353 审查 crm-review#87 🔴1：重建会丢旧容器日志，下一步日志扫描扫不到灌数那段；scripts/check-log-scan.mjs 拦）：
// 慢网客户每秒 16 KB、约 75 秒传完正面、反面、自拍、地址证明，经 Nginx 到 crm-app，照样回 200 SUBMITTED。
// 防的是链路上任何一环出现"总时长上限"（比如有人把 crm-app 的时限调回 60 秒、或加了别的总时长限制）——
// 不是防 Nginx 的间隔时限：client_body_timeout / proxy_send_timeout / proxy_read_timeout 都是"两次收发之间"，
// 本机实测（crm-tools#2）改成 30 秒，每秒发一次、传 75 秒照样 200；proxy_send / proxy_read 的下限、client_body 的上下限由 scripts/check-nginx.mjs 把关。
// 证件文件很大，不留 trace。
test.use({ trace: 'off' });

const BASE = new URL(process.env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081');
/** 每秒发多少字节、一共大约传多少秒（派工：70～80 秒传完；最低速度 10 KB/s 以上） */
const RATE = 16 * 1024;
const SECONDS = 75;
const ADDR_BYTES = 30 * 1024;
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

/** 指定大小的"JPEG"：开头是 JPEG 的魔数，后面随机字节（crm-app 只按开头判类型） */
function jpeg(size: number): Buffer {
  const b = randomBytes(size);
  b[0] = 0xff;
  b[1] = 0xd8;
  b[2] = 0xff;
  b[3] = 0xe0;
  return b;
}

/** 注册一个新客户（验证码从模拟器的假邮箱读），返回门户会话 Cookie 的值 */
async function newCustomer(playwright: import('@playwright/test').PlaywrightWorkerArgs['playwright']) {
  const ctx = await playwright.request.newContext({ baseURL: BASE.origin });
  const email = `e2e-long-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  const sent = await ctx.post('/api/portal/auth/code', { data: { email, purpose: 'register' } });
  expect(sent.status(), await sent.text()).toBe(200);
  let code = '';
  await expect
    .poll(async () => {
      const m = (await mailsTo(email)).find((x) => /\b\d{6}\b/.test(x.text));
      code = m ? (m.text.match(/\b(\d{6})\b/) ?? ['', ''])[1] : '';
      return code;
    }, { timeout: 15_000 })
    .not.toBe('');
  const reg = await ctx.post('/api/portal/auth/register', { data: { email, code, password: 'Portal-e2e-pass-9', country: 'TH', name: '端到端' } });
  expect(reg.status(), await reg.text()).toBe(200);
  const cookie = (await ctx.storageState()).cookies.find((c) => c.name === 'crm_portal')?.value;
  expect(cookie, '注册后有门户会话').toBeTruthy();
  return { ctx, cookie: cookie! };
}

/** 整个 multipart 请求体（和门户 KYC 提交同样的字段） */
function kycBody(files: Record<string, Buffer>) {
  const B = 'crmlong';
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

test('经 Nginx 真跑长上传（#348 审查 crm-review#77 🟡1）：慢网一次传 3 张照片用时 70～80 秒（超过 60 秒），在上传时限以内照样传完、回 200 SUBMITTED', async ({ playwright }) => {
  const max = Number(containerEnv('crm-app', 'CRM_KYC_UPLOAD_MAX_SECONDS') ?? NaN);
  // 时限不卡具体值（默认 300 秒）：回退验证把它改成 60 秒时要红在"回 200"上、不是红在前提上
  expect(Number.isFinite(max), `读得到 crm-app 的上传时限（${max}）`).toBe(true);
  test.setTimeout((max + 60) * 1000);
  resetRateLimits();
  const me = await newCustomer(playwright);
  const photo = Math.floor((SECONDS * RATE - ADDR_BYTES) / 3);
  const { type, body } = kycBody({ front: jpeg(photo), back: jpeg(photo), selfie: jpeg(photo), addressProof: jpeg(ADDR_BYTES) });

  const sock = net.connect(Number(BASE.port || 80), BASE.hostname);
  const chunks: Buffer[] = [];
  const text = () => Buffer.concat(chunks).toString('utf8');
  const answered = new Promise<number>((resolve) => {
    sock.on('data', (d) => {
      chunks.push(d);
      resolve(Date.now());
    });
    sock.on('error', () => {});
    sock.on('close', () => resolve(Date.now()));
  });
  const t0 = Date.now();
  sock.write(`POST /api/portal/kyc HTTP/1.1\r\nHost: ${BASE.host}\r\nContent-Type: ${type}\r\nContent-Length: ${body.length}\r\nCookie: crm_portal=${me.cookie}\r\n\r\n`);
  let sent = 0;
  const pace = setInterval(() => {
    if (sock.destroyed || sent >= body.length) return clearInterval(pace);
    sock.write(body.subarray(sent, sent + RATE));
    sent += RATE;
  }, 1_000);
  const guard = setTimeout(() => sock.destroy(), (max + 30) * 1000);
  const at = await answered;
  // 状态行和 JSON 可能分两段到：最多再等 5 秒收齐
  for (let i = 0; i < 50 && !text().includes('SUBMITTED') && !sock.destroyed; i++) await sleep(100);
  clearTimeout(guard);
  clearInterval(pace);
  const full = text();
  sock.destroy();
  await me.ctx.dispose();
  const s = (at - t0) / 1000;
  expect(full, `${s} 秒收到：${full.slice(0, 300)}`).toMatch(/^HTTP\/1\.1 200/);
  expect(full).toContain('"status":"SUBMITTED"');
  expect(sent, '请求体全部发完才回的').toBeGreaterThanOrEqual(body.length);
  expect(s, `${s} 秒传完：要超过 Nginx、Tomcat 的 60 秒才算真跑长上传`).toBeGreaterThan(65);
  expect(s, `${s} 秒传完（上传时限 ${max} 秒）`).toBeLessThan(max);
});
