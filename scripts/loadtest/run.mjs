#!/usr/bin/env node
// 压测（第 8 批 B8-4，AC-35-08）：对 seed.mjs 造好数的本机整套，用 k6（grafana/k6 容器，开源、0 元）20 个并发打 23 个列表 + 主要详情页，出一页报告。
//   ① 和 seed.mjs 同一道保护（guard.mjs + 只认 compose.build.yml 本机构建的整套）
//   ② 压测管理员（seed 造的 lt-admin@loadtest.invalid，超管）设测试密码和 2FA 密钥（CRM_TOTP_KEY 加密，同 e2e/support/backend.ts），真走登录 + 2FA 拿会话 Cookie
//   ③ 接口清单 endpoints.json 填上造出来的客户、出金单、IB 编号 → k6（Cookie 经 docker run -e 名字 传，不进命令行）
//   ④ 报告（report.mjs）：机器、容器里看到的 CPU / 内存限制、数据量、总 P95、每个接口、慢的接口
// 用法：CRM_LOADTEST_PROJECT=crm CRM_TOTP_KEY=… node scripts/loadtest/run.mjs [--vus 20] [--duration 5m] [--out loadtest-report.md] [--smoke] [--formal] [--pre-launch]
//   --pre-launch：只在生产机上用，且只在"未上线"时放行（见 seed.mjs 的 target；已上线一律拒）
//   --smoke：报告标"小规模，不代表正式结果"，不达标也退出 0（只要求跑通：请求有、错误率 < 1%）
//   --formal：不达标退出 1
import { createCipheriv, createHmac, randomBytes } from 'node:crypto';
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { cpus, totalmem, tmpdir, type, release } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { render } from './report.mjs';
import { DISABLED_BCRYPT, MARK_DOMAIN, containerOf, docker, target } from './seed.mjs';
import { spawn } from 'node:child_process';
import { mergeSummaries } from './report.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
/** k6 镜像（钉 digest；check-images 管 compose 和 workflow，这里同样钉死） */
export const K6_IMAGE = 'grafana/k6:1.4.2@sha256:3656673de3f30424e8ebcfa46acd9558d83b6a43612d0f668ffeac953950c6c7';
/** 测试密码（和 e2e/support/backend.ts 的 E2E_PASSWORD 同一个，用例核对两边一致；只在本机构建的整套里用） */
export const PASSWORD = 'e2e-only-Passw0rd!';
export const PASSWORD_BCRYPT = '$2a$10$oe.h.Nzl9ThsdaW1DQTJpOculJloUYLinMj4wZ6PkERiXphqDVoce';
const MYSQL = ['sh', '-c', 'MYSQL_PWD="$CRM_DB_PASSWORD" exec mysql --default-character-set=utf8mb4 -ucrm crm -N -B'];
export const ROW_TABLES = ['customer', 'mt_account', 'deal_copy', 'commission_item', 'fund_tx', 'audit_log', 'staff_notice', 'ib_node'];

/**
 * 并发怎么分到几个 k6 容器（#B8-4 查"95% 不是 200"的结论）：web（web/nginx.conf）给后台接口按来源地址最多 16 个连接（crm_api_ip）、全站 32 个（crm_admin_all），
 * 超了 503 BUSY。正式环境 20 个并发是 20 个人、各自的地址；从一个地址压 20 个并发，压的是限流不是接口。所以每个 k6 容器最多 PER_SHARD 个并发，
 * 容器接在 web 所在的网络里直连 web（各自一个地址；走本机端口转发的话 web 看到的都是网关一个地址）
 */
export const PER_SHARD = 10;
/** web/nginx.conf 里 limit_conn crm_api_ip 的值（同一来源地址最多几个连接，超出 503 BUSY）；用例核对和 nginx.conf 一致，写进报告的已知限制 */
export const PER_IP_LIMIT = 16;
export const MAX_VUS = 32;
export function shardVus(vus) {
  const n = Math.ceil(vus / PER_SHARD);
  return Array.from({ length: n }, (_, i) => Math.floor(vus / n) + (i < vus % n ? 1 : 0));
}

export function parseArgs(argv) {
  const o = { vus: 20, duration: '5m', out: 'loadtest-report.md', smoke: false, formal: false, preLaunch: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    const v = () => {
      if (i + 1 >= argv.length) throw new Error(`${a} 后面要跟值`);
      return argv[++i];
    };
    if (a === '--vus') o.vus = Number(v());
    else if (a === '--duration') o.duration = v();
    else if (a === '--out') o.out = v();
    else if (a === '--smoke') o.smoke = true;
    else if (a === '--formal') o.formal = true;
    else if (a === '--pre-launch') o.preLaunch = true;
    else throw new Error(`不认识的参数：${a}`);
  }
  if (!Number.isInteger(o.vus) || o.vus < 1 || o.vus > MAX_VUS) throw new Error(`--vus 要是 1～${MAX_VUS} 的整数（实际 ${o.vus}；web 的后台接口全站最多 ${MAX_VUS} 个连接，再多压出来的是 503）`);
  if (!/^\d+[smh]$/.test(o.duration)) throw new Error(`--duration 要像 60s、5m（实际 ${o.duration}）`);
  if (o.smoke && o.formal) throw new Error('--smoke 和 --formal 只能选一个');
  return o;
}

/** 压测目标只许本机地址（和 e2e 的 localStackRefusal 同口径） */
export function baseRefusal(base) {
  let u;
  try {
    u = new URL(base);
  } catch {
    return `CRM_LOADTEST_BASE 不是网址：${base}`;
  }
  return ['127.0.0.1', 'localhost', '[::1]'].includes(u.hostname) ? null : `CRM_LOADTEST_BASE=${base} 不是本机地址：只压本机起的整套`;
}

/** 接口清单填上编号；编号缺了的接口去掉（报告里写明） */
export function fillEndpoints(eps, ids) {
  const out = [];
  const dropped = [];
  for (const e of eps) {
    const keys = [...e.path.matchAll(/\{(\w+)\}/g)].map((m) => m[1]);
    if (keys.some((k) => ids[k] === undefined || ids[k] === null || ids[k] === '')) {
      dropped.push(e.id);
      continue;
    }
    out.push({ id: e.id, path: e.path.replace(/\{(\w+)\}/g, (_, k) => encodeURIComponent(String(ids[k]))) });
  }
  return { endpoints: out, dropped };
}

/** 2FA 密钥按 crm-app 的 TotpCipher 加密（AES-256-GCM，AAD = staff:<id>；同 e2e/support/backend.ts seedStaff） */
export function encryptTotp(keyB64, staffId, secret) {
  const key = Buffer.from(keyB64, 'base64');
  if (key.length !== 32) throw new Error('CRM_TOTP_KEY 不是 32 字节的 Base64（不显示它的值）');
  const nonce = randomBytes(12);
  const c = createCipheriv('aes-256-gcm', key, nonce);
  c.setAAD(Buffer.from(`staff:${staffId}`, 'ascii'));
  return Buffer.concat([nonce, c.update(secret), c.final(), c.getAuthTag()]);
}
export function totp(secret, step = Math.floor(Date.now() / 30_000)) {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(step));
  const h = createHmac('sha1', secret).update(msg).digest();
  const o = h[h.length - 1] & 0x0f;
  return String((h.readUInt32BE(o) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}

const sql = (mysql, s) => docker(['exec', '-i', mysql, ...MYSQL], s).trim();

/**
 * 压测管理员只在压测这段时间在职（crm-prod-loadtest-flow#1）：造数时是停用的；这里启用、设假密码和 2FA 密钥，压完（成功、失败、出错都算）停用、
 * 密码换回对不上任何密码的哈希、清掉 2FA。生产机上压测排在建首位超管之前，在职的压测超管会挡住 crm admin-init。
 * 进程被杀没走到 finally 时：sudo crm loadtest finish 执行同一句 ADMIN_OFF_SQL（deploy/crm 里逐字相同，用例核对）。
 */
export function adminOnSql(adminId, encHex) {
  if (!Number.isInteger(adminId) || !/^[0-9a-f]+$/.test(encHex)) throw new Error('压测管理员编号或 2FA 密文不对');
  return `UPDATE staff SET status = 'ACTIVE', password_hash = '${PASSWORD_BCRYPT}', totp_secret_enc = UNHEX('${encHex}'), failed_count = 0, locked_until = NULL WHERE id = ${adminId};`;
}
export const ADMIN_OFF_SQL = `UPDATE staff SET status = 'DISABLED', password_hash = '${DISABLED_BCRYPT}', totp_secret_enc = NULL, failed_count = 0, locked_until = NULL WHERE email_lc = 'lt-admin@${MARK_DOMAIN}';`;

/** 逐接口先打一次（一个一个来，不并发）：状态码和错误码（回应体的 code，不打别的内容） */
export async function probe(base, cookie, endpoints, get = fetch) {
  const out = [];
  for (const e of endpoints) {
    const r = await get(`${base}${e.path}`, { headers: { Cookie: cookie } });
    let code = '';
    if (r.status !== 200) {
      try {
        code = String((await r.json()).code ?? '');
      } catch {
        code = '';
      }
    } else await r.arrayBuffer();
    out.push({ id: e.id, status: r.status, code });
  }
  return out;
}

export async function login(base, email, secret) {
  const post = (p, body) => fetch(`${base}${p}`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
  // 同一个 30 秒里第二次用同一个动态码会被拒（防重放）：第一次 2FA 不是 200 就等到下一个 30 秒、从头再登一次
  let b;
  for (let tries = 0; ; tries++) {
    const a = await post('/api/admin/auth/login', { email, password: PASSWORD });
    if (a.status !== 200) throw new Error(`压测管理员登录第一步 HTTP ${a.status}`);
    const { ticket } = await a.json();
    b = await post('/api/admin/auth/totp', { ticket, code: totp(secret) });
    if (b.status === 200) break;
    if (tries > 0) throw new Error(`压测管理员 2FA HTTP ${b.status}`);
    await new Promise((r) => setTimeout(r, 30_000 - (Date.now() % 30_000) + 1000));
  }
  const cookie = (b.headers.getSetCookie?.() ?? [b.headers.get('set-cookie')]).filter(Boolean).map((c) => c.split(';')[0]).join('; ');
  if (!cookie) throw new Error('2FA 通过了但没拿到会话 Cookie');
  return cookie;
}

/**
 * 生产机（未上线）上压测打哪里：直连 crm-app（它所在网络里的地址:8080），不经 web（crm-prod-loadtest-flow#1）。原因：
 *   ① 生产机清场前没有证书，web 除了证书验证一律 503（web/tls.sh）；有证书后 80 也只跳 https、443 只认正式域名；
 *   ② 经本机端口（127.0.0.1:8081）进来的，crm-app 看到的是网桥网关地址，生产一律 503（TrustedProxies#unreliable）。
 * 直连时 crm-app 看到的来源是这个网络里容器自己的地址（压测容器、k6 容器都在网络的动态地址段里，crm loadtest run 把这一段临时加进后台白名单）。
 * 报告的已知限制里写明"不含 web（Nginx）这一层"。
 */
function appOnNet(project) {
  const app = containerOf(project, 'crm-app');
  if (!app) return null;
  const nets = JSON.parse(docker(['inspect', app]))[0].NetworkSettings.Networks;
  const [net, x] = Object.entries(nets)[0] ?? [];
  return net && x?.IPAddress ? { net, url: `http://${x.IPAddress}:8080` } : null;
}

/** web 容器在它所在网络里的地址（k6 接进同一个网络直连它） */
function webOnNet(project) {
  const web = containerOf(project, 'web');
  if (!web) return null;
  const nets = JSON.parse(docker(['inspect', web]))[0].NetworkSettings.Networks;
  const [net, x] = Object.entries(nets)[0] ?? [];
  return net && x?.IPAddress ? { net, url: `http://${x.IPAddress}:80` } : null;
}

/** k6 容器的标签：crm loadtest 中断收尾时按它找出还在跑的 k6 容器停掉（deploy/crm 里同一个值，用例核对） */
export const K6_LABEL = 'app.crm.loadtest=k6';
function k6(dir, net, env) {
  return new Promise((resolve, reject) => {
    const p = spawn('docker', ['run', '--rm', '--label', K6_LABEL, '--network', net, '-v', `${dir}:/lt`, '-e', 'CRM_LT_BASE', '-e', 'CRM_LT_COOKIE', '-e', 'CRM_LT_VUS', '-e', 'CRM_LT_DURATION', '-e', 'CRM_LT_ENDPOINTS', '-e', 'CRM_LT_SHARD', K6_IMAGE, 'run', '--quiet', '/lt/lists.k6.js'], { env, stdio: ['ignore', 'inherit', 'inherit'] });
    p.on('error', reject);
    // 99 = 阈值没过（照样出报告）；别的退出码是 k6 自己出错
    p.on('exit', (c) => (c === 0 || c === 99 ? resolve(c) : reject(new Error(`k6 退出码 ${c}`))));
  });
}

/** 在容器里看限制：nproc、CPU 上限、内存上限（cgroup v2 读 cpu.max / memory.max；v1 读 cfs_quota_us 和 cfs_period_us / memory.limit_in_bytes；都读不到写 -） */
export const LIMITS_SH = [
  'nproc',
  'cat /sys/fs/cgroup/cpu.max 2>/dev/null || { q=$(cat /sys/fs/cgroup/cpu/cpu.cfs_quota_us 2>/dev/null) && p=$(cat /sys/fs/cgroup/cpu/cpu.cfs_period_us 2>/dev/null) && echo "$q $p (v1)"; } || echo -',
  'cat /sys/fs/cgroup/memory.max 2>/dev/null || { m=$(cat /sys/fs/cgroup/memory/memory.limit_in_bytes 2>/dev/null) && echo "$m (v1)"; } || echo -',
].join('; ');
function limits(container) {
  const out = docker(['exec', container, 'sh', '-c', LIMITS_SH]).trim().split('\n');
  return { nproc: out[0], cpuMax: out[1], memMax: out[2] };
}

async function main() {
  const o = parseArgs(process.argv.slice(2));
  const base = process.env.CRM_LOADTEST_BASE || 'http://127.0.0.1:8081';
  // 生产机（--pre-launch）不用 CRM_LOADTEST_BASE：直连 crm-app（见 appOnNet）
  const br = o.preLaunch ? null : baseRefusal(base);
  const tg = br ? { refusal: br } : target(process.env, docker, { preLaunch: o.preLaunch });
  if (tg.refusal) {
    console.error(`不压测：${tg.refusal}`);
    return 2;
  }
  const direct = tg.prod ? appOnNet(process.env.CRM_LOADTEST_PROJECT) : null;
  if (tg.prod && !direct) {
    console.error('不压测：找不到 crm-app 所在的网络地址');
    return 2;
  }
  const entry = direct ? direct.url : base;
  if (!process.env.CRM_TOTP_KEY) {
    console.error('不压测：没有 CRM_TOTP_KEY（和起整套时给 crm-app 的同一个；压测管理员的 2FA 密钥要用它加密）');
    return 2;
  }
  const email = `lt-admin@${MARK_DOMAIN}`;
  const adminId = Number(sql(tg.mysql, `SELECT id FROM staff WHERE email_lc = '${email}';`));
  if (!adminId) {
    console.error('不压测：库里没有压测管理员，先跑 scripts/loadtest/seed.mjs 造数');
    return 2;
  }
  const secret = randomBytes(20);
  const enc = encryptTotp(process.env.CRM_TOTP_KEY, adminId, secret);
  sql(tg.mysql, adminOnSql(adminId, enc.toString('hex')));
  // Ctrl-C、断线、被停（容器带 --init，信号能送到这里）：node 默认直接退出、不走 finally，所以收到信号先停用压测管理员再退（crm-prod-loadtest-flow#2）
  const off = (sig) => {
    try {
      sql(tg.mysql, ADMIN_OFF_SQL);
      console.error(`收到 ${sig}：压测管理员已停用`);
    } finally {
      process.exit(128 + (sig === 'SIGHUP' ? 1 : sig === 'SIGINT' ? 2 : 15));
    }
  };
  for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.once(sig, () => off(sig));
  try {
    return await loadtest(o, tg, entry, direct, email, secret);
  } finally {
    sql(tg.mysql, ADMIN_OFF_SQL);
    console.log('压测管理员已停用（压测以外的时间不在职，不挡首位超管）');
  }
}

async function loadtest(o, tg, entry, direct, email, secret) {
  const redis = containerOf(process.env.CRM_LOADTEST_PROJECT, 'redis');
  if (redis) docker(['exec', redis, 'sh', '-c', "redis-cli --scan --pattern 'rl:*' | xargs -r redis-cli del >/dev/null"]);
  const cookie = await login(entry, email, secret);

  const [customerId, withdrawId, ibNo] = sql(tg.mysql, `SELECT
    (SELECT MAX(id) FROM customer WHERE email_lc LIKE '%@${MARK_DOMAIN}'),
    (SELECT MAX(id) FROM fund_tx WHERE type = 'WITHDRAW' AND tx_no LIKE 'LT%'),
    (SELECT c.customer_no FROM ib_node n JOIN customer c ON c.id = n.customer_id WHERE c.email_lc LIKE '%@${MARK_DOMAIN}' ORDER BY n.id LIMIT 1);`).split('\t');
  const nul = (x) => (x === 'NULL' ? null : x);
  const catalog = JSON.parse(readFileSync(join(HERE, 'endpoints.json'), 'utf8'));
  const { endpoints, dropped } = fillEndpoints(catalog.endpoints, { customerId: nul(customerId), withdrawId: nul(withdrawId), ibNo: nul(ibNo) });

  // 先逐接口打一次：有不是 200 的就停（并发压之前先把"接口本身就不通"和"压出来的错"分开）
  const pre = await probe(entry, cookie, endpoints);
  const bad = pre.filter((x) => x.status !== 200);
  console.log(`逐接口预检：${pre.length - bad.length} / ${pre.length} 个 200${bad.length ? `；不是 200 的：${bad.map((x) => `${x.id} ${x.status}${x.code ? ` ${x.code}` : ''}`).join('、')}` : ''}`);
  if (bad.length) {
    console.error('压测没开始：上面的接口单打就不是 200，先查明（接口清单写错、参数不对、权限不够、数据不全）');
    return 1;
  }
  const dir = mkdtempSync(join(tmpdir(), 'crm-loadtest-'));
  try {
    mkdirSync(join(dir, 'out'));
    chmodSync(dir, 0o755);
    chmodSync(join(dir, 'out'), 0o777);
    copyFileSync(join(HERE, 'lists.k6.js'), join(dir, 'lists.k6.js'));
    writeFileSync(join(dir, 'endpoints.json'), JSON.stringify(endpoints));
    const web = direct ?? webOnNet(process.env.CRM_LOADTEST_PROJECT);
    if (!web) throw new Error('找不到 web 容器所在的网络');
    const split = shardVus(o.vus);
    console.log(`压测：${o.vus} 个并发（${split.length} 个 k6 容器：${split.join(' + ')}）、${o.duration}、${endpoints.length} 个接口${dropped.length ? `（没有编号、去掉了 ${dropped.join('、')}）` : ''}`);
    await Promise.all(split.map((n, i) => k6(dir, web.net, { ...process.env, CRM_LT_BASE: web.url, CRM_LT_COOKIE: cookie, CRM_LT_VUS: String(n), CRM_LT_DURATION: o.duration, CRM_LT_ENDPOINTS: 'endpoints.json', CRM_LT_SHARD: String(i) })));
    const summary = mergeSummaries(split.map((_, i) => JSON.parse(readFileSync(join(dir, 'out', `summary-${i}.json`), 'utf8'))));
    const rows = Object.fromEntries(ROW_TABLES.map((t) => [t, sql(tg.mysql, `SELECT COUNT(*) FROM ${t};`)]));
    const info = {
      when: new Date().toISOString(), smoke: o.smoke, scale: Number(process.env.CRM_LOADTEST_SCALE || (o.smoke ? 0 : 1)), params: process.env.CRM_LOADTEST_PARAMS || '（没给，见造数输出）',
      host: { cpus: cpus().length, memGb: (totalmem() / 2 ** 30).toFixed(1), os: `${type()} ${release()}` },
      limits: { 'crm-app': limits(tg.app), mysql: limits(tg.mysql) }, rows, vus: o.vus, duration: o.duration, base: direct ? `${web.url}（生产机未上线：直连 crm-app，不含 web（Nginx）这一层；${web.net} 网络）` : `${web.url}（web 容器，${web.net} 网络里直连）`, shards: split.length, split, perIp: PER_IP_LIMIT,
    };
    const { markdown, verdict, result } = render(summary, info);
    writeFileSync(o.out, markdown);
    console.log(markdown);
    if (!result.total.count || !(result.total.failRate < 0.01)) {
      console.error(`压测没跑通：请求 ${result.total.count ?? 0} 个、错误率 ${((result.total.failRate ?? 1) * 100).toFixed(2)}%（看报告里每个接口的错误率）`);
      return 1;
    }
    if (o.formal && !verdict.pass) return 1;
    return 0;
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  main().then((c) => process.exit(c), (e) => {
    console.error(e.message);
    process.exit(2);
  });
}
