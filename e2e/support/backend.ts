// e2e 直接碰后端的几件事（只对本机 / CI 用 Docker Compose 起的整套；不是本机地址、没显式设项目名、docker 连的不是本机、
// 项目名是 crm 而容器不是用 compose.build.yml 起的，都拒绝，见 localStackRefusal、endpointRefusal、labelRefusal）：
//   - 造员工：docker exec 进 mysql 容器写 staff（密码是下面固定的测试密码的 BCrypt；2FA 密钥用 CRM_TOTP_KEY 加密：起整套时随机生成、同一个值也给了 crm-app，仓库里没有）
//   - 服务器命令进容器的那一半：docker exec 进 crm-app 容器，用容器里的令牌调 /internal/ops/…（和 deploy/crm 的 ops_call 一样）
//   - 读假邮箱：mt5-sim 的 GET /sim/mails（compose.build.yml 把 8095 映射到本机）
//   - 算 2FA 6 位码（RFC 6238：HMAC-SHA1、30 秒、6 位）
// 数据库密码不经过这里：mysql 容器里本来就有运行账号 crm 的密码（环境变量 CRM_DB_PASSWORD，给初始化脚本建账号用）；用运行账号，只能增删改查。
import { createCipheriv, createHmac, randomBytes } from 'node:crypto';
import { execFileSync, spawnSync } from 'node:child_process';

const LOCAL_HOSTS = ['127.0.0.1', 'localhost', '[::1]'];
/** 服务器上的 compose 项目名（项目地图第 4 节第 10 条：固定 crm，不能改）；本机、CI 用它时要多一道核对，见 serverProjectRefusal */
const SERVER_PROJECT = 'crm';
/**
 * 进容器改库、调 /internal/ops、清 Redis 之前的保护，只看环境变量的那一半（D4-3 第 2 轮 🟢5；PR #28 复审加 DOCKER_HOST）：只对本机起的整套做。
 *   - 地址（CRM_E2E_BASE_URL，不设就是 playwright.config.ts 的默认 http://127.0.0.1:8081）不是 127.0.0.1 / localhost / [::1]，拒绝；
 *   - 没有显式设 CRM_E2E_COMPOSE_PROJECT（自己起整套时 docker compose -p 的项目名），拒绝；
 *   - DOCKER_HOST 设了、又不是本机的 unix 套接字（tcp://、ssh:// 等，哪怕写的是 127.0.0.1：可能是到服务器的隧道），拒绝。
 * docker context 指向远程、项目名是 crm 时的容器标签，要调 docker 才知道，见 endpointRefusal、labelRefusal（container() 里按这个顺序查）。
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
  if (!env.CRM_E2E_COMPOSE_PROJECT) return '拒绝进容器改库：没有显式设 CRM_E2E_COMPOSE_PROJECT（本机起整套时 docker compose -p 用的项目名）';
  if (env.DOCKER_HOST) {
    const r = dockerEndpointRefusal(env.DOCKER_HOST);
    if (r) return `${r}（来自环境变量 DOCKER_HOST）`;
  }
  return null;
}

/** docker 连的是不是本机：只认 unix:// 套接字（Windows 本机是 npipe://）。tcp://、ssh:// 一律拒绝——指向 127.0.0.1 的 tcp 也可能是到服务器的隧道 */
export function dockerEndpointRefusal(endpoint: string): string | null {
  if (/^unix:\/\/\/./.test(endpoint) || /^npipe:\/\/\/\/\.\/pipe\/./.test(endpoint)) return null;
  return `不在本机整套上，拒绝进容器改库：docker 连的是 ${endpoint || '（空）'}，只允许本机的 unix:// 套接字`;
}

/**
 * 项目名是 crm（和服务器上的一样）时多一道：容器必须是用 compose.build.yml 从源码构建起来的（本机、CI 都是这样起；服务器上从来不用这份，
 * 只用 compose.yml，见项目地图第 4 节第 10 条）。看的是 compose 自己写在容器上的标签 com.docker.compose.project.config_files（逗号分隔的完整路径）。
 * 其他项目名不查这一条（服务器上只有 crm）。labels 是 docker inspect 出来的容器标签。
 */
export function serverProjectRefusal(project: string, labels: Record<string, string> | null | undefined): string | null {
  if (project !== SERVER_PROJECT) return null;
  const files = (labels?.['com.docker.compose.project.config_files'] ?? '').split(',').map((f) => f.trim().split(/[\\/]/).pop());
  if (files.includes('compose.build.yml')) return null;
  return `拒绝进容器改库：项目名 ${project} 和服务器上的一样，而这个容器不是用 deploy/compose.build.yml 起的（容器标签 com.docker.compose.project.config_files 里没有它）。本机自己起整套请换一个项目名，并用同一个名字设 CRM_E2E_COMPOSE_PROJECT`;
}

/** 当前 docker 连的地址：DOCKER_HOST 设了就是它；没设时是 docker context 里选中的那个（DOCKER_CONTEXT 或 docker context use 选的） */
function currentDockerEndpoint(): string {
  return execFileSync('docker', ['context', 'inspect', '--format', '{{.Endpoints.docker.Host}}'], { encoding: 'utf8' }).trim();
}
// 同一组环境变量只查一次（每条 sql 都调 docker 太慢）；换了 DOCKER_HOST / DOCKER_CONTEXT / DOCKER_CONFIG 就重查
const checkedEndpoints = new Map<string, string | null>();
const checkedContainers = new Map<string, string | null>();
/** docker 连的地址（含 docker context）是不是本机：在调任何 docker ps / exec 之前查。返回拒绝原因（null = 可以） */
function endpointRefusal(): string | null {
  const key = [process.env.DOCKER_HOST, process.env.DOCKER_CONTEXT, process.env.DOCKER_CONFIG].join('\n');
  if (!checkedEndpoints.has(key)) {
    const r = dockerEndpointRefusal(currentDockerEndpoint());
    checkedEndpoints.set(key, r && `${r}（docker context：${process.env.DOCKER_CONTEXT || '当前选中的'}）`);
  }
  return checkedEndpoints.get(key)!;
}
/**
 * 用例自己要直接调 docker（不经 sql / redisCli 这些封装）之前先调它：和 {@link container} 一样，地址不是本机、没显式设项目名、
 * DOCKER_HOST / docker context 指向远程时抛拒绝的原因，一条 docker 命令都不发（crm-e2e-redis137#4，#244 审查 🟡2）
 */
export function assertLocalDocker(): void {
  const refusal = localStackRefusal() ?? endpointRefusal();
  if (refusal) throw new Error(refusal);
}
/** 项目名是 crm 时核对容器标签（见 serverProjectRefusal）；每个容器只查一次 */
function labelRefusal(id: string): string | null {
  if (!checkedContainers.has(id)) {
    const labels = JSON.parse(execFileSync('docker', ['inspect', '--format', '{{json .Config.Labels}}', id], { encoding: 'utf8' }));
    checkedContainers.set(id, serverProjectRefusal(process.env.CRM_E2E_COMPOSE_PROJECT!, labels));
  }
  return checkedContainers.get(id)!;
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

const container = (service: string, all = false) => {
  const refusal = localStackRefusal() ?? endpointRefusal();
  if (refusal) throw new Error(refusal);
  const id = execFileSync('docker', ['ps', ...(all ? ['-a'] : []), '-q', '-f', `label=com.docker.compose.project=${process.env.CRM_E2E_COMPOSE_PROJECT}`, '-f', `label=com.docker.compose.service=${service}`], { encoding: 'utf8' }).trim().split('\n')[0];
  if (!id) throw new Error(`${service} 容器没在跑`);
  const r = labelRefusal(id);
  if (r) throw new Error(r);
  return id;
};

/** 容器有没有被 OOM 杀过、重启过几次、现在在不在跑（只读 docker inspect；被杀后停着的也找得到） */
export function containerState(service: string): { oomKilled: boolean; restarts: number; running: boolean } {
  const raw = execFileSync('docker', ['inspect', '--format', '{{json .State.OOMKilled}} {{.RestartCount}} {{json .State.Running}}', container(service, true)], { encoding: 'utf8' }).trim();
  const [oom, restarts, running] = raw.split(' ');
  return { oomKilled: oom === 'true', restarts: Number(restarts), running: running === 'true' };
}

/** 容器启动时的一个环境变量（只读 docker inspect；没有返回 null） */
export function containerEnv(service: string, name: string): string | null {
  const raw = execFileSync('docker', ['inspect', '--format', '{{json .Config.Env}}', container(service, true)], { encoding: 'utf8' }).trim();
  const hit = (JSON.parse(raw) as string[]).find((e) => e.startsWith(`${name}=`));
  return hit === undefined ? null : hit.slice(name.length + 1);
}

/** 重启整套里的一个容器（crm-demo-env#5：测试服换版本时 mt5-sim 会重启，验证它的状态落盘）；同一个容器，日志接着记 */
export function restartService(service: string): void {
  execFileSync('docker', ['restart', container(service, true)], { encoding: 'utf8', timeout: 120_000 });
}

/**
 * 模拟 mt5-sim 的数据卷丢了（crm-demo-env-review#4 🔴1：测试服 2026-12-29 08:46 就是这样）：停容器（关机时它会写最后一次）→
 * 用同一个镜像、同一个卷起一个一次性容器删掉状态文件 → 再起来，模拟器从空的开始（成交号从 1 数）。只删 /data 下的 state.json（和半截的 .tmp）
 */
export function wipeSimState(): void {
  const id = container('mt5-sim', true);
  const image = execFileSync('docker', ['inspect', '--format', '{{.Image}}', id], { encoding: 'utf8' }).trim();
  execFileSync('docker', ['stop', id], { encoding: 'utf8' });
  execFileSync('docker', ['run', '--rm', '--volumes-from', id, '--entrypoint', 'rm', image, '-f', '/data/state.json', '/data/state.json.tmp'], { encoding: 'utf8' });
  execFileSync('docker', ['start', id], { encoding: 'utf8' });
}

/**
 * web 的 Nginx 有没有把请求体写进临时文件（PR #29 第 2 轮 🟡1）：Nginx 建完临时文件马上删掉文件名、只留打开的句柄，
 * 所以看各进程打开的文件里有没有指向 /var/cache/nginx/client_temp 的（再加上目录里现有的文件）。返回找到的，空 = 没有。
 * 以 nginx 用户进容器读工作进程的 /proc/<pid>/fd：用 root 进去反而读不到（没有 CAP_SYS_PTRACE，readlink 静默失败、永远"没有"，
 * 第一版就是这样，变异时去掉不缓冲也是绿的）。所以还要求每个工作进程至少读出 1 个句柄，读不出就报错，不当成"没有"。
 */
export function webBodyTempFiles(): string[] {
  const out = execFileSync('docker', ['exec', '-u', 'nginx', container('web'), 'sh', '-c',
    'find /var/cache/nginx/client_temp -type f 2>/dev/null; ' +
    'for p in /proc/[0-9]*; do grep -q "^nginx: worker" "$p/cmdline" 2>/dev/null || continue; n=0; ' +
    'for f in "$p"/fd/*; do l=$(readlink "$f" 2>/dev/null) || continue; n=$((n+1)); case "$l" in */client_temp/*) echo "$f -> $l";; esac; done; ' +
    'echo "#worker ${p#/proc/} $n"; done; true'],
  { encoding: 'utf8' }).trim();
  const lines = out ? out.split('\n') : [];
  const workers = lines.filter((l) => l.startsWith('#worker '));
  if (workers.length === 0 || workers.some((w) => w.endsWith(' 0'))) {
    throw new Error(`读不到 web 工作进程打开的文件，没法判断有没有临时文件：${workers.join('；') || '没找到工作进程'}`);
  }
  return lines.filter((l) => !l.startsWith('#worker '));
}

/**
 * 从整套里别的容器（每个容器一个地址）往 web 的 Nginx 开挂住的请求（PR #29 第 3 轮 🟡1：多个地址一起占 Nginx 的名额）。
 * 每个容器后台开 conns 个连接，各发 POST path 的请求头（声明 declared 字节）+ first 字节请求体，之后每 5 秒补 1 个字节（Nginx 的读超时是两次收到数据之间），
 * 补 rounds 次后自己断开。容器里只用 bash 的 /dev/tcp 和 coreutils（crm-app、mt-gateway、mt5-sim、mysql 镜像都有），不往容器里装东西、不留文件。
 * 返回各容器的地址（给断言写说明用）。
 */
export function holdFromContainers(services: string[], o: { path: string; conns: number; declared: number; first: number; rounds: number }): string[] {
  const one = `exec 3<>/dev/tcp/web/80 || exit 0; printf 'POST ${o.path} HTTP/1.1\\r\\nHost: web\\r\\nContent-Type: application/json\\r\\nContent-Length: ${o.declared}\\r\\n\\r\\n' >&3; ` +
    `head -c ${o.first} /dev/zero | tr '\\0' a >&3; for k in $(seq ${o.rounds}); do sleep 5; printf a >&3 || exit 0; done`;
  const script = `for i in $(seq ${o.conns}); do ( ${one} ) & done; wait`;
  return services.map((svc) => {
    const id = container(svc);
    execFileSync('docker', ['exec', '-d', id, 'bash', '-c', script]);
    return execFileSync('docker', ['inspect', '-f', '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}', id], { encoding: 'utf8' }).trim();
  });
}

/** 在 mysql 容器里执行 SQL，返回结果（制表符分隔、无表头） */
export function sql(statement: string): string {
  return execFileSync('docker', ['exec', '-i', container('mysql'), 'sh', '-c', 'MYSQL_PWD="$CRM_DB_PASSWORD" mysql --default-character-set=utf8mb4 -ucrm crm -N -B'], { input: statement, encoding: 'utf8', timeout: 120_000 }).trim(); // 同步调用设上限（crm-a-batch#1#3）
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
  // rl:* 是后台（员工）的限次；门户的是 vc:*（发码、验证码、防探测）、lg:*（客户登录）、promo:*（推广落地），第 2 批 PR-③ 起一起清。
  // 一次 EVAL 清完四个前缀（Lua 里 SCAN + DEL，不用 KEYS）
  const r = redisCli(['EVAL', CLEAR_PREFIXES_LUA, '0', ...RATE_LIMIT_PATTERNS]);
  // 诊断（#193）：失败时原样打出退出码、信号、stdout、stderr，加上 redis 容器有没有被 OOM 杀过、重启几次。不重试、不吞错误。
  // crm-e2e-redis137#3（#241 审查 🟡1）：redis 回错误（ERR …、READONLY …、NOSCRIPT …）时 redis-cli 照样退出码 0、错误写在 stdout，
  // 所以还要核对回的是脚本返回的整数（删了几个键）；不是整数就算失败
  if (r.error || r.status !== 0 || !/^\d+$/.test(r.stdout.trim())) {
    let state: string;
    try {
      const s = containerState('redis');
      state = `OOMKilled=${s.oomKilled} 重启=${s.restarts} 在跑=${s.running}`;
    } catch (e) {
      state = `读不到（${(e as Error).message}）`;
    }
    throw new Error(`resetRateLimits 清 ${RATE_LIMIT_PATTERNS.join(' ')} 失败（redis 要回删了几个键的整数）：退出码 ${r.status}，信号 ${r.signal}${r.error ? `，启动错误 ${r.error.message}` : ''}；`
      + `redis 容器 ${state}\n--- stdout ---\n${r.stdout}\n--- stderr ---\n${r.stderr}`);
  }
}

/** resetRateLimits 清的前缀 */
export const RATE_LIMIT_PATTERNS = ['rl:*', 'vc:*', 'lg:*', 'promo:*'];
/** 对每个模式（ARGV）SCAN 一遍、逐个 DEL，返回删了几个 */
const CLEAR_PREFIXES_LUA = "local n = 0 for _, p in ipairs(ARGV) do local c = '0' repeat local r = redis.call('SCAN', c, 'MATCH', p, 'COUNT', 1000) c = r[1] "
  + "for _, k in ipairs(r[2]) do redis.call('DEL', k) n = n + 1 end until c == '0' end return n";

/**
 * 对整套里的 redis 跑一次 redis-cli（crm-e2e-redis137#2）：**不 exec 进 redis 容器**，在它所在的 compose 网络上起一个一次性容器跑。
 * 原因：redis 容器有 10 MB 内存上限（CRM_MEM_REDIS，和生产一样），exec 进去的 sh、redis-cli、xargs 算在这 10 MB 里，
 * redis-server 自己用掉大半后，被内核 OOM 杀（退出码 137、输出全空、容器 OOMKilled=true 但 redis-server 没重启；#231 run 52587330306 等 5 次）。
 * 一次性容器用的就是 redis 容器自己的镜像，按镜像 ID（`.Image`，sha256:…）引用、不拉取：#241 审查 🟡2——按 compose 里写的"名字@digest"引用时，
 * 本地镜像缺 digest 记录的开发机（例如 docker load、本地构建打的标签）`--pull never` 会失败；镜像 ID 只要容器在跑就一定在本机。连 redis 容器在这个网络上的地址。
 * 注意：redis-cli 遇到错误回复退出码也是 0（错误在 stdout），调用方要自己看回复（见 {@link resetRateLimits}）。
 * 先过 {@link container} 的改库保护（远程 docker、服务器上的项目名都拒绝）。
 */
export function redisCli(args: string[]): ReturnType<typeof spawnSync> & { stdout: string; stderr: string } {
  const id = container('redis');
  const [image, ...nets] = execFileSync('docker', ['inspect', '--format', '{{.Image}}{{range $k, $v := .NetworkSettings.Networks}}\n{{$k}} {{$v.IPAddress}}{{end}}', id],
    { encoding: 'utf8' }).trim().split('\n');
  const net = nets.map((l) => l.split(' ')).find(([, ip]) => ip);
  if (!net) throw new Error(`redis 容器不在任何有地址的网络上：${nets.join('；')}`);
  return spawnSync('docker', ['run', '--rm', '--pull', 'never', '--network', net[0], image, 'redis-cli', '-h', net[1], ...args], { encoding: 'utf8' }) as
    ReturnType<typeof spawnSync> & { stdout: string; stderr: string };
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
