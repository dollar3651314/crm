// e2e 直接碰后端的几件事（只对本机 / CI 用 Docker Compose 起的整套）：
//   - 造员工：docker exec 进 mysql 容器写 staff（密码是下面固定的测试密码的 BCrypt；2FA 密钥用仓库里的测试假密钥加密，和 crm-app 非生产 profile 的默认值一样）
//   - 服务器命令进容器的那一半：docker exec 进 crm-app 容器，用容器里的令牌调 /internal/ops/…（和 deploy/crm 的 ops_call 一样）
//   - 读假邮箱：mt5-sim 的 GET /sim/mails（compose.build.yml 把 8095 映射到本机）
//   - 算 2FA 6 位码（RFC 6238：HMAC-SHA1、30 秒、6 位）
// 数据库密码不经过这里：mysql 容器里本来就有 MYSQL_PASSWORD。
import { createCipheriv, createHmac, randomBytes } from 'node:crypto';
import { execFileSync } from 'node:child_process';

const PROJECT = process.env.CRM_E2E_COMPOSE_PROJECT || 'crm';
const SIM = process.env.CRM_E2E_SIM_URL || 'http://127.0.0.1:8095';
/** 仓库里的测试假密钥（crm-app application.yml 非生产 profile 的默认 CRM_TOTP_KEY；生产认出它就拒绝启动） */
const TEST_TOTP_KEY = Buffer.from('Y3JtLXRlc3Qtb25seS10b3RwLWtleS0zMmJ5dGVzISE=', 'base64');
/** e2e 员工的固定测试密码和它的 BCrypt（cost 10）。只在测试数据里用 */
export const E2E_PASSWORD = 'e2e-only-Passw0rd!';
const E2E_PASSWORD_BCRYPT = '$2a$10$oe.h.Nzl9ThsdaW1DQTJpOculJloUYLinMj4wZ6PkERiXphqDVoce';

const container = (service: string) => {
  const id = execFileSync('docker', ['ps', '-q', '-f', `label=com.docker.compose.project=${PROJECT}`, '-f', `label=com.docker.compose.service=${service}`], { encoding: 'utf8' }).trim().split('\n')[0];
  if (!id) throw new Error(`${service} 容器没在跑`);
  return id;
};

/** 在 mysql 容器里执行 SQL，返回结果（制表符分隔、无表头） */
export function sql(statement: string): string {
  return execFileSync('docker', ['exec', '-i', container('mysql'), 'sh', '-c', 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --default-character-set=utf8mb4 -ucrm crm -N -B'], { input: statement, encoding: 'utf8' }).trim();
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
  const c = createCipheriv('aes-256-gcm', TEST_TOTP_KEY, nonce);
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
