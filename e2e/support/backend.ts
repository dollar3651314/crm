// e2e 直接碰后端的几件事（只对本机 / CI 用 Docker Compose 起的整套；不是本机地址、没显式设项目名就拒绝，见 localStackRefusal）：
//   - 造员工：docker exec 进 mysql 容器写 staff（密码是下面固定的测试密码的 BCrypt；2FA 密钥用 CRM_TOTP_KEY 加密：起整套时随机生成、同一个值也给了 crm-app，仓库里没有）
//   - 服务器命令进容器的那一半：docker exec 进 crm-app 容器，用容器里的令牌调 /internal/ops/…（和 deploy/crm 的 ops_call 一样）
//   - 读假邮箱：mt5-sim 的 GET /sim/mails（compose.build.yml 把 8095 映射到本机）
//   - 算 2FA 6 位码（RFC 6238：HMAC-SHA1、30 秒、6 位）
// 数据库密码不经过这里：mysql 容器里本来就有运行账号 crm 的密码（环境变量 CRM_DB_PASSWORD，给初始化脚本建账号用）；用运行账号，只能增删改查。
import { createCipheriv, createHmac, randomBytes } from 'node:crypto';
import { execFileSync } from 'node:child_process';

const LOCAL_HOSTS = ['127.0.0.1', 'localhost', '[::1]'];
/**
 * 进容器改库、调 /internal/ops、清 Redis 之前的保护（D4-3 第 2 轮 🟢5）：只对本机起的整套做。
 * 默认项目名 crm 和测试服上的一样，有人把 CRM_E2E_BASE_URL 指到测试服、或者直接在测试服上跑，会改到真实库。所以：
 *   - 地址（CRM_E2E_BASE_URL，不设就是 playwright.config.ts 的默认 http://127.0.0.1:8081）不是 127.0.0.1 / localhost / [::1]，拒绝；
 *   - 没有显式设 CRM_E2E_COMPOSE_PROJECT（CI 设成 crm，本机设成自己起整套时的 -p 项目名），拒绝。
 * 返回拒绝原因（null = 可以）。每次调用时读环境变量，测试里可以换着设。
 */
export function localStackRefusal(env: NodeJS.ProcessEnv = process.env): string | null {
  const base = env.CRM_E2E_BASE_URL || 'http://127.0.0.1:8081';
  let host: string;
  try {
    host = new URL(base).hostname;
  } catch {
    return `不在本机整套上，拒绝进容器改库：CRM_E2E_BASE_URL 不是合法地址（${base}）`;
  }
  if (!LOCAL_HOSTS.includes(host)) return `不在本机整套上，拒绝进容器改库：CRM_E2E_BASE_URL 的主机是 ${host}，只允许 ${LOCAL_HOSTS.join(' / ')}`;
  if (!env.CRM_E2E_COMPOSE_PROJECT) return '拒绝进容器改库：没有显式设 CRM_E2E_COMPOSE_PROJECT（本机起整套时用的 compose 项目名；CI 设成 crm）';
  return null;
}
const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
/** 2FA 加密钥匙：和 crm-app 用的同一个 CRM_TOTP_KEY（CI 起整套时随机生成；本机跑先 export 同一个值再 docker compose up）。PR #8 运维安全 🟡3：不用仓库里的常量 */
function totpKey(): Buffer {
  const k = Buffer.from(process.env.CRM_TOTP_KEY ?? '', 'base64');
  if (k.length !== 32) throw new Error('没有 CRM_TOTP_KEY（32 字节 Base64，要和起整套时给 crm-app 的同一个值）');
  return k;
}
/** e2e 员工的固定测试密码和它的 BCrypt（cost 10）。只在测试数据里用 */
export const E2E_PASSWORD = 'e2e-only-Passw0rd!';
const E2E_PASSWORD_BCRYPT = '$2a$10$oe.h.Nzl9ThsdaW1DQTJpOculJloUYLinMj4wZ6PkERiXphqDVoce';

const container = (service: string) => {
  const refusal = localStackRefusal();
  if (refusal) throw new Error(refusal);
  const id = execFileSync('docker', ['ps', '-q', '-f', `label=com.docker.compose.project=${process.env.CRM_E2E_COMPOSE_PROJECT}`, '-f', `label=com.docker.compose.service=${service}`], { encoding: 'utf8' }).trim().split('\n')[0];
  if (!id) throw new Error(`${service} 容器没在跑`);
  return id;
};

/** 在 mysql 容器里执行 SQL，返回结果（制表符分隔、无表头） */
export function sql(statement: string): string {
  return execFileSync('docker', ['exec', '-i', container('mysql'), 'sh', '-c', 'MYSQL_PWD="$CRM_DB_PASSWORD" mysql --default-character-set=utf8mb4 -ucrm crm -N -B'], { input: statement, encoding: 'utf8' }).trim();
}
const q = (s: string) => `'${s.replace(/\\/g, '\\\\').replace(/'/g, "\\'")}'`;

export interface Staff {
  id: number;
  email: string;
  name: string;
  secret: Buffer;
}

/** 造一个在职员工（角色 code，默认财务 fn），带 2FA 密钥 */
export function seedStaff(name: string, role = 'fn'): Staff {
  const email = `e2e-${Date.now()}-${randomBytes(3).toString('hex')}@example.test`;
  sql(
    `INSERT INTO staff (email, email_lc, name, role_id, status, password_hash, created_at) SELECT ${q(email)}, ${q(email)}, ${q(name)}, id, 'ACTIVE', ${q(E2E_PASSWORD_BCRYPT)}, UTC_TIMESTAMP(3) FROM role WHERE code = ${q(role)};`,
  );
  const id = Number(sql(`SELECT id FROM staff WHERE email_lc = ${q(email)};`));
  const secret = randomBytes(20);
  const nonce = randomBytes(12);
  const c = createCipheriv('aes-256-gcm', totpKey(), nonce);
  c.setAAD(Buffer.from(`staff:${id}`, 'ascii'));
  const enc = Buffer.concat([nonce, c.update(secret), c.final(), c.getAuthTag()]);
  sql(`UPDATE staff SET totp_secret_enc = UNHEX('${enc.toString('hex')}') WHERE id = ${id};`);
  return { id, email, name, secret };
}

/** RFC 6238 的 6 位码；step 不给就用现在 */
export function totp(secret: Buffer, step = Math.floor(Date.now() / 30_000)): string {
  const msg = Buffer.alloc(8);
  msg.writeBigUInt64BE(BigInt(step));
  const h = createHmac('sha1', secret).update(msg).digest();
  const o = h[h.length - 1] & 0x0f;
  return String((h.readUInt32BE(o) & 0x7fffffff) % 1_000_000).padStart(6, '0');
}

/** Base32（RFC 4648，不带 =，可带空格）→ 字节 */
export function base32(s: string): Buffer {
  const A = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const ch of s.replace(/[\s=]/g, '').toUpperCase()) {
    const v = A.indexOf(ch);
    if (v < 0) throw new Error(`不是 Base32：${ch}`);
    bits += v.toString(2).padStart(5, '0');
  }
  const out = [];
  for (let i = 0; i + 8 <= bits.length; i += 8) out.push(parseInt(bits.slice(i, i + 8), 2));
  return Buffer.from(out);
}

/**
 * 清掉 Redis 里的登录类限次计数（`rl:*`，同一 IP 每分钟 20 次，接受邀请、登录共用）。e2e 都从同一个地址进来，
 * 前一个用例的登录、接受邀请会算到后一个用例头上（第 1 批 D1 加了 roles.spec 后 staff.spec 被限次）。只给需要真登录的用例在开头调；
 * 测限次本身的用例（login.spec 的连错锁定）不调。
 */
export function resetRateLimits(): void {
  // rl:* 是后台（员工）的限次；门户的是 vc:*（发码、验证码、防探测）、lg:*（客户登录）、promo:*（推广落地），第 2 批 PR-③ 起一起清
  for (const pattern of ['rl:*', 'vc:*', 'lg:*', 'promo:*']) {
    execFileSync('docker', ['exec', container('redis'), 'sh', '-c', `redis-cli --scan --pattern '${pattern}' | xargs -r redis-cli del >/dev/null`], { encoding: 'utf8' });
  }
}

/** 等到下一个 30 秒档（2FA 码用过一次同一档不能再用） */
export async function nextStep(): Promise<void> {
  const ms = 30_000 - (Date.now() % 30_000) + 500;
  await new Promise((r) => setTimeout(r, ms));
}

/** 服务器命令进 crm-app 容器的那一半（deploy/crm 的 ops_call 做的事）：返回 HTTP 状态码和正文 */
export function ops(path: string, body: unknown): { status: number; body: Record<string, unknown> } {
  const script = [
    'export LC_ALL=C; body=$(cat); t=$(cat /tmp/crm-ops-token) || exit 9',
    'exec 3<>/dev/tcp/127.0.0.1/8080 || exit 9',
    'printf "POST %s HTTP/1.0\\r\\nHost: localhost\\r\\nContent-Type: application/json\\r\\nX-Crm-Ops: %s\\r\\nContent-Length: %s\\r\\n\\r\\n%s" "$1" "$t" "${#body}" "$body" >&3',
    'cat <&3',
  ].join('\n');
  const raw = execFileSync('docker', ['exec', '-i', container('crm-app'), 'bash', '-c', script, '_', path], { input: JSON.stringify(body), encoding: 'utf8' });
  const [head, ...rest] = raw.split('\r\n\r\n');
  return { status: Number(head.split(' ')[1]), body: JSON.parse(rest.join('\r\n\r\n') || '{}') };
}

export interface Mail {
  id: number;
  to: string[];
  subject: string;
  text: string;
}
/** 假邮箱里发给这个地址的信 */
export async function mailsTo(to: string): Promise<Mail[]> {
  const res = await fetch(`${SIM}/sim/mails?to=${encodeURIComponent(to)}`);
  if (!res.ok) throw new Error(`读不到假邮箱：HTTP ${res.status}`);
  return (await res.json()).answer.mails as Mail[];
}
