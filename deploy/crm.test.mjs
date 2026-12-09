// deploy/crm 最小版的测试（node --test deploy/crm.test.mjs）：在临时目录里演练和真装，用假的 docker 命令记录调用，不碰 /opt、不碰真的 Docker。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, statSync, existsSync, symlinkSync, chmodSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const CRM = join(dirname(fileURLToPath(import.meta.url)), 'crm');
const tmp = (p) => mkdtempSync(join(tmpdir(), p));

const MB = 1048576;
/** compose 解析后的配置（`docker compose config --format json` 的样子）；over 覆盖某个服务的字段 */
function resolved(over = {}) {
  const svc = (mem, profile) => ({ mem_limit: mem * MB, memswap_limit: mem * MB, ...(profile ? { environment: { SPRING_PROFILES_ACTIVE: profile } } : {}) });
  const s = { mysql: svc(256), redis: svc(10), 'mt5-sim': svc(176, 'test'), 'mt-gateway': svc(192, 'staging'), 'crm-app': svc(300, 'staging'), web: svc(16) };
  for (const [k, v] of Object.entries(over)) s[k] = { ...s[k], ...v };
  return JSON.stringify({ name: 'crm', services: s });
}
/**
 * 假的 docker：把参数记到 calls 文件（compose config 单独记，不算"碰容器"）；`docker ps` 输出 ps 文件的内容（`ps -q` 给一个假容器号），
 * `compose … config` 输出 config（null = 命令失败）；`docker exec` 把标准输入（发给容器里接口的 JSON）追加到 execin、输出 opts.exec（HTTP 响应原文）；
 * 参数里含 opts.fail 的命令返回 1。
 */
function fakeDocker(psNames = '', config = resolved(), opts = {}) {
  const bin = tmp('crm-bin-');
  writeFileSync(join(bin, 'ps'), psNames);
  if (config !== null) writeFileSync(join(bin, 'config'), config);
  writeFileSync(join(bin, 'exec'), opts.exec ?? 'HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n{"ok":true}');
  const fail = opts.fail ? `case "$*" in *'${opts.fail}'*) echo "$*" >> "${bin}/calls"; exit 1 ;; esac\n` : '';
  writeFileSync(
    join(bin, 'docker'),
    `#!/bin/sh\ncase "$*" in compose*' config '*) echo "$*" >> "${bin}/configcalls"; [ -f "${bin}/config" ] || exit 1; cat "${bin}/config"; exit 0 ;; esac\n${fail}` +
      `echo "$*" >> "${bin}/calls"\n` +
      `if [ "$1" = exec ]; then cat >> "${bin}/execin"; echo >> "${bin}/execin"; cat "${bin}/exec"; exit 0; fi\n` +
      `if [ "$1" = ps ]; then case "$*" in *' -q '*) echo cid123 ;; *) cat "${bin}/ps" ;; esac; fi\nexit 0\n`,
  );
  chmodSync(join(bin, 'docker'), 0o755);
  const read = (f) => (existsSync(join(bin, f)) ? readFileSync(join(bin, f), 'utf8') : '');
  return { bin, calls: () => read('calls'), configCalls: () => read('configcalls'), execIn: () => read('execin').split('\n').filter(Boolean).map((l) => JSON.parse(l)) };
}
/** PATH 里只有基本命令（没有 docker） */
function pathWithout() {
  const bin = tmp('crm-nodocker-');
  for (const c of ['bash', 'sh', 'realpath', 'dirname', 'printf', 'sed', 'grep', 'awk', 'id', 'mkdir', 'cp', 'chmod', 'cat', 'tr', 'tail']) {
    const p = execFileSync('sh', ['-c', `command -v ${c}`], { encoding: 'utf8' }).trim();
    if (p) symlinkSync(p, join(bin, c));
  }
  return bin;
}
const run = (args, env) => spawnSync(CRM, args, { env: { ...process.env, ...env }, encoding: 'utf8' });

test('演练·已有 Docker：明确走"不碰 Docker 配置"那条路，没有任何一步写 daemon.json 或重启 Docker', () => {
  const home = tmp('crm-home-');
  const d = fakeDocker();
  const r = run(['install', '--dry-run'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /^已经有 Docker：不写 daemon\.json、不重启 Docker$/m);
  const steps = r.stdout.split('\n').filter((l) => l.startsWith('[演练]'));
  assert.ok(steps.length > 0);
  for (const l of steps) assert.doesNotMatch(l, /daemon\.json|restart docker|apt-get/, l);
  assert.match(r.stdout, /crm-deploy\.timer/);
  assert.doesNotMatch(r.stdout, /\/opt\/trading|\/opt\/topup/);
  assert.equal(existsSync(join(home, '.env')), false, '演练不写文件');
});

test('演练·没有 Docker：用系统包装，同样不写 daemon.json', () => {
  const home = tmp('crm-home-');
  const r = run(['install', '--dry-run'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: pathWithout() });
  assert.equal(r.status, 0, r.stderr + r.stdout);
  assert.match(r.stdout, /没有 Docker/);
  assert.match(r.stdout, /\[演练\] apt-get install -y docker\.io/);
  assert.doesNotMatch(r.stdout, /\[演练\].*daemon\.json/);
});

test('真装到临时目录：.env 是 600、密钥留空，复制的只有 compose.yml 和工具本身，compose 不引用仓库目录', (t) => {
  if (process.getuid && process.getuid() !== 0) {
    const r = run(['install'], { CRM_HOME: tmp('crm-home-'), CRM_SYSTEMD_DIR: tmp('crm-sd-') });
    assert.equal(r.status, 2);
    assert.match(r.stdout, /root/);
    t.diagnostic('非 root：只测了拒绝');
    return;
  }
  const home = tmp('crm-home-');
  const d = fakeDocker();
  const r = run(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr);
  const env = readFileSync(join(home, '.env'), 'utf8');
  for (const k of ['CRM_DB_PASSWORD', 'CRM_APP_IMAGE', 'MT5_MANAGER_LOGIN', 'MT5_MANAGER_PASSWORD']) assert.match(env, new RegExp(`^${k}=$`, 'm'));
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
  assert.ok(existsSync(join(home, 'crm')) && existsSync(join(home, 'compose.yml')));
  const compose = readFileSync(join(home, 'compose.yml'), 'utf8');
  assert.doesNotMatch(compose, /^\s*build:/m, '服务器上的 compose 不能引用仓库目录');
  assert.doesNotMatch(compose, /\.\.\//);
  assert.match(readFileSync(join(home, 'crm-deploy.service'), 'utf8'), new RegExp(`ExecStart=${home}/crm update`));
  assert.equal(d.calls(), '', 'install 不启动容器（.env 没填）');
});

test('安装目录按真实路径判断：别的项目目录、它们的上级、../ 和软链接都拒绝', () => {
  const link = join(tmp('crm-link-'), 'crm');
  symlinkSync('/opt/trading', link);
  for (const home of ['/opt/trading', '/opt/topup/x', '/opt/crm/../trading', '/opt', '/', link]) {
    const r = run(['install', '--dry-run'], { CRM_HOME: home, CRM_SYSTEMD_DIR: tmp('crm-sd-') });
    assert.equal(r.status, 2, home);
    assert.match(r.stdout, /拒绝/, home);
  }
});

function homeWithEnv(values) {
  const home = tmp('crm-home-');
  const all = { CRM_DB_PASSWORD: 'x', CRM_MT5_SIM_IMAGE: 'i', CRM_GATEWAY_IMAGE: 'i', CRM_APP_IMAGE: 'i', CRM_WEB_IMAGE: 'i', ...values };
  writeFileSync(join(home, '.env'), Object.entries(all).map(([k, v]) => `${k}=${v}`).join('\n') + '\n');
  writeFileSync(join(home, 'meminfo'), 'MemTotal: 2000000 kB\nMemAvailable: 1100000 kB\n');
  return home;
}
const update = (home, d, extra = {}) => run(['update'], { CRM_HOME: home, CRM_MEMINFO: join(home, 'meminfo'), PATH: `${d.bin}:${process.env.PATH}`, ...extra });

test('update：.env 没填齐只记日志、不碰容器', () => {
  const d = fakeDocker();
  const r = update(homeWithEnv({ CRM_APP_IMAGE: '' }), d);
  assert.equal(r.status, 0);
  assert.match(r.stdout, /跳过：.env 还没填 CRM_APP_IMAGE/);
  assert.equal(d.calls(), '');
});

test('update：Trading 或 TopUP 的容器在跑 → 不启动、记告警（DP-2 第 ⑧ 条）', () => {
  for (const name of ['trading-trading-app-1', 'topup_web_1']) {
    const d = fakeDocker(`${name}\n`);
    const r = update(homeWithEnv({}), d);
    assert.equal(r.status, 0);
    assert.match(r.stdout, /告警：不启动：别的项目正在使用这台机器/);
    assert.doesNotMatch(d.calls(), /compose/);
  }
});

test('update：crm 没起、可用内存低于门槛 → 不启动；门槛可调', () => {
  const home = homeWithEnv({});
  writeFileSync(join(home, 'meminfo'), 'MemAvailable: 900000 kB\n');
  const d = fakeDocker();
  const r = update(home, d);
  assert.match(r.stdout, /可用内存 878 MB，低于门槛 1000 MB/);
  assert.doesNotMatch(d.calls(), /compose/);
  const d2 = fakeDocker();
  assert.equal(update(home, d2, { CRM_MIN_AVAILABLE_MB: '800' }).status, 0);
  assert.match(d2.calls(), /compose/);
});

test('update：正常时数据库、Redis 只"没起才启动、从不重建"，只拉应用镜像，换完等健康检查通过（PR #6 测试 🟡）', () => {
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n');
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 0, r.stderr);
  const calls = d.calls().split('\n').filter((l) => l.startsWith('compose'));
  assert.equal(calls.length, 3);
  assert.match(calls[0], /up -d --no-recreate mysql redis$/);
  assert.match(calls[1], /pull mt5-sim mt-gateway crm-app web$/);
  assert.match(calls[2], /up -d --no-deps --wait --wait-timeout 240 mt5-sim mt-gateway crm-app web$/);
  for (const c of calls) assert.match(c, /^compose -p crm -f .*\/compose\.yml --env-file .*\/\.env /);
  assert.match(r.stdout, /更新完成，健康检查通过/);
});

test('update：换镜像后健康检查没通过（compose up --wait 失败）→ 告警、退出码 3（反向）', () => {
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { fail: '--wait' });
  const r = update(homeWithEnv({}), d, { CRM_HEALTH_WAIT_S: '30' });
  assert.equal(r.status, 3, r.stdout);
  assert.match(r.stdout, /告警：换镜像后 30 秒内健康检查没通过/);
  assert.doesNotMatch(r.stdout, /健康检查通过/);
});

test('update：按 compose 解析后的配置核对 profile 白名单（这份编排里有模拟器）——不通过就不碰容器、退出码 2', () => {
  const bad = [
    [{ 'crm-app': { environment: { SPRING_PROFILES_ACTIVE: 'prod' } } }, /crm-app 的 profile 只能是 e2e、staging、test/],
    [{ 'mt-gateway': { environment: { SPRING_PROFILES_ACTIVE: 'staging,prod' } } }, /mt-gateway 的 profile/],
    [{ 'crm-app': { environment: {} } }, /crm-app 的 profile.*None/],
    [{ 'mt5-sim': { environment: { SPRING_PROFILES_ACTIVE: 'prod' } } }, /mt5-sim 的 profile 只能是 dev、test/],
  ];
  for (const [over, re] of bad) {
    const d = fakeDocker('', resolved(over));
    const r = update(homeWithEnv({}), d);
    assert.equal(r.status, 2, JSON.stringify(over));
    assert.match(r.stdout, re, JSON.stringify(over));
    assert.match(r.stdout, /告警：拒绝/);
    assert.equal(d.calls(), '', JSON.stringify(over));
  }
  for (const [app, sim] of [['staging', 'test'], ['e2e', 'dev'], ['test', 'test']]) {
    const d = fakeDocker('crm-crm-app-1\n', resolved({ 'crm-app': { environment: { SPRING_PROFILES_ACTIVE: app } }, 'mt-gateway': { environment: { SPRING_PROFILES_ACTIVE: app } }, 'mt5-sim': { environment: { SPRING_PROFILES_ACTIVE: sim } } }));
    assert.equal(update(homeWithEnv({}), d).status, 0, app);
    assert.match(d.calls(), /compose/, app);
    assert.match(d.configCalls(), /^compose -p crm -f .*\/compose\.yml --env-file .*\/\.env config --format json$/m);
  }
});

test('update：内存上限按解析后的值核对——每个服务 mem_limit = memswap_limit，合计 ≤ 950 MB', () => {
  const bad = [
    [{}, /合计 950 MB/, true],
    [{ web: { mem_limit: 17 * MB, memswap_limit: 17 * MB } }, /内存上限合计 951 MB，超过 950 MB/, false],
    [{ redis: { mem_limit: 11 * MB, memswap_limit: 11 * MB } }, /内存上限合计 951 MB，超过 950 MB/, false],
    [{ mysql: { memswap_limit: 512 * MB } }, /mysql 的 memswap_limit 和 mem_limit 不一样/, false],
    [{ web: { mem_limit: null } }, /web 没有 mem_limit/, false],
    [{ web: { mem_limit: '16m', memswap_limit: '16m' } }, /合计 950 MB/, true],
  ];
  for (const [over, re, ok] of bad) {
    const d = fakeDocker('crm-crm-app-1\n', resolved(over));
    const r = update(homeWithEnv({}), d);
    if (ok) {
      assert.equal(r.status, 0, JSON.stringify(over) + r.stdout);
      continue;
    }
    assert.equal(r.status, 2, JSON.stringify(over));
    assert.match(r.stdout, re, JSON.stringify(over));
    assert.equal(d.calls(), '');
  }
});

test('update：读不到解析后的配置（compose config 失败或输出不是 JSON）→ 拒绝，不当作通过', () => {
  for (const cfg of [null, '', 'not json', '{"services":']) {
    const d = fakeDocker('', cfg);
    const r = update(homeWithEnv({}), d);
    assert.equal(r.status, 2, String(cfg));
    assert.match(r.stdout, /拒绝：读不到 compose 解析后的配置/, String(cfg));
    assert.equal(d.calls(), '');
  }
});

test('真实 compose.yml 按默认值解析后能通过核对（profile staging/test，合计 950 MB），crm-app、mt-gateway 有健康检查、web 等 crm-app 健康', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    t.skip('这台机器没有 docker compose：由 CI 的 e2e job 跑');
    return;
  }
  const home = homeWithEnv({});
  const cfg = spawnSync('docker', ['compose', '-p', 'crm', '-f', join(dirname(CRM), 'compose.yml'), '--env-file', join(home, '.env'), 'config', '--format', 'json'], { encoding: 'utf8' });
  assert.equal(cfg.status, 0, cfg.stderr);
  const d = fakeDocker('crm-crm-app-1\n', cfg.stdout);
  const r = update(home, d);
  assert.equal(r.status, 0, r.stdout);
  const svcs = JSON.parse(cfg.stdout).services;
  for (const [name, port, path] of [['crm-app', 8080, '/api/ping'], ['mt-gateway', 8090, '/actuator/health']]) {
    const hc = svcs[name].healthcheck.test.join(' ');
    assert.match(hc, new RegExp(`^CMD bash -c exec 3<>/dev/tcp/127\\.0\\.0\\.1/${port} `), name);
    assert.ok(hc.includes(`GET ${path} HTTP/1.0`), name);
    assert.doesNotMatch(hc, /curl|wget|java/, name);
  }
  assert.equal(svcs.web.depends_on['crm-app'].condition, 'service_healthy');
  assert.equal(svcs['crm-app'].depends_on.redis.condition, 'service_healthy');
  assert.equal(svcs['crm-app'].environment.CRM_SMTP_HOST, 'mt5-sim');
  assert.equal(svcs['mt5-sim'].environment.MT5_SIM_SMTP_PORT, '2525');
});

test('update：.env 里自定义了 CRM_JVM_* 或 CRM_MEM_* → 照常启动，但打印警告"请重测"（PR #6 运维安全 🟡C）', () => {
  const d = fakeDocker('crm-crm-app-1\n');
  const r = update(homeWithEnv({ CRM_JVM_GATEWAY: '-Xmx64m -XX:NativeMemoryTracking=summary' }), d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /警告：.env 里自定义了 CRM_JVM_GATEWAY，.*请重测/);
  assert.match(d.calls(), /compose .* up -d --no-deps/);
  const d2 = fakeDocker('crm-crm-app-1\n');
  assert.doesNotMatch(update(homeWithEnv({}), d2).stdout, /请重测/);
});

// ---------- crm reset-2fa、crm operators、crm whoami：执行人核对（技术方案 8.1、13.4；AC-14-65） ----------
// 身份全用假的：CRM_TEST_UID（实际用户 ID）、CRM_TEST_TTY（有没有终端）、CRM_TEST_LOGNAME、CRM_PROC（假的 /proc，空目录 = 没有祖先进程信息）、
// CRM_OPERATORS（允许名单）、CRM_TEST_OWNER_UID（名单文件应属于谁，测试里是当前用户）、CRM_TEST_NOW（现在的秒数）
const NOW = 1_765_267_200;
function opsEnv(lines, extra = {}) {
  const dir = tmp('crm-ops-');
  const ops = join(dir, 'operators');
  if (lines !== null) {
    writeFileSync(ops, lines);
    chmodSync(ops, 0o644);
  }
  mkdirSync(join(dir, 'proc'));
  const env = {
    CRM_OPERATORS: ops, CRM_PROC: join(dir, 'proc'), CRM_TEST_PID: '100', CRM_TEST_UID: '0', CRM_TEST_TTY: '0', CRM_TEST_LOGNAME: '',
    CRM_TEST_OWNER_UID: String(process.getuid()), CRM_TEST_NOW: String(NOW), SUDO_USER: '', SSH_CONNECTION: '', SSH_CLIENT: '', SSH_USER_AUTH: '', INVOCATION_ID: '',
    ...extra,
  };
  return { dir, ops, env };
}
const crm = (args, d, env) => run(args, { ...env, PATH: `${d.bin}:${process.env.PATH}` });
const RESET = ['reset-2fa', 'sa1@example.test', '--operator', 'Amos', '--reason', '手机丢了', '--confirm'];
// docker exec 的参数里有多行脚本，最后一行是 "cat <&3 _ <接口路径>"
const resetCalls = (d) => [...d.calls().matchAll(/^cat <&3 _ (\S+)$/gm)].map((m) => m[1]);

test('AC-14-65 reset-2fa：sudo 执行、登录名在允许名单、--operator 和名单姓名一致 → 进容器重置；记下的是 SUDO_USER 不是 root', () => {
  const { env } = opsEnv('# 允许名单\namos = Amos\n', { SUDO_USER: 'amos' });
  const d = fakeDocker();
  const r = crm(RESET, d, env);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 已重置员工 sa1@example.test 的 2FA/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/reset-2fa']);
  assert.match(d.calls(), /^exec -i cid123 bash -c /m);
  const [body] = d.execIn();
  assert.equal(body.staff, 'sa1@example.test');
  assert.equal(body.operator, 'Amos');
  assert.equal(body.reason, '手机丢了');
  assert.deepEqual(body.identity, { path: 'login', loginUser: 'amos', sudoUser: 'amos', logname: '无', sshKeyFingerprint: '无' });
});

test('AC-14-65 reset-2fa 拒绝：不在名单、--operator 填别人的名字、没写 --operator / --reason、取不到登录身份、名单别人能写 → 退出码 1，记"拒绝·服务器命令"，不重置', () => {
  const cases = [
    [{ SUDO_USER: 'bob' }, RESET, /登录名 bob 不在允许名单里/],
    [{ SUDO_USER: 'amos' }, ['reset-2fa', 'x@example.test', '--operator', 'Bob', '--reason', 'r', '--confirm'], /--operator 和允许名单里 amos 的姓名不一致/],
    [{ SUDO_USER: 'amos' }, ['reset-2fa', 'x@example.test', '--reason', 'r', '--confirm'], /--operator 必填/],
    [{ SUDO_USER: 'amos' }, ['reset-2fa', 'x@example.test', '--operator', 'Amos', '--confirm'], /--reason 必填/],
    [{}, RESET, /取不到登录身份/],
  ];
  for (const [extra, args, re] of cases) {
    const { env } = opsEnv('amos = Amos\n', extra);
    const d = fakeDocker();
    const r = crm(args, d, env);
    assert.equal(r.status, 1, `${args.join(' ')} ${r.stdout}`);
    assert.match(r.stdout, re);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], r.stdout);
    assert.equal(d.execIn()[0].command, 'reset-2fa');
  }
  const { ops, env } = opsEnv('amos = Amos\n', { SUDO_USER: 'amos' });
  chmodSync(ops, 0o666);
  const d = fakeDocker();
  const r = crm(RESET, d, env);
  assert.equal(r.status, 1);
  assert.match(r.stdout, /别人能写/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  const { env: env2 } = opsEnv(null, { SUDO_USER: 'amos' });
  assert.match(crm(RESET, fakeDocker(), env2).stdout, /没有允许名单/);
});

test('reset-2fa：不是 root → 退出码 2；没加 --confirm → 只说明后果、不进容器；容器回错 → 显示原因、退出码 1', () => {
  const { env } = opsEnv('amos = Amos\n', { SUDO_USER: 'amos' });
  let d = fakeDocker();
  assert.equal(crm(RESET, d, { ...env, CRM_TEST_UID: '1000' }).status, 2);
  assert.equal(d.calls(), '');
  d = fakeDocker();
  const r = crm(RESET.slice(0, -1), d, env);
  assert.equal(r.status, 2);
  assert.match(r.stdout, /确认就加 --confirm/);
  assert.equal(d.calls(), '');
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 404 \r\nContent-Type: application/json\r\n\r\n{"code":"NOT_FOUND","message":"没有这个员工"}' });
  const r2 = crm(RESET, d, env);
  assert.equal(r2.status, 1);
  assert.match(r2.stdout, /✗ 没有重置（404）：没有这个员工/);
});

test('SSH 公钥指纹：sudo 清掉了 SSH_USER_AUTH 时从祖先进程（sshd 起的登录 shell）的环境里取，算出 SHA256 指纹记进审计', (t) => {
  if (spawnSync('sh', ['-c', 'command -v ssh-keygen'], { encoding: 'utf8' }).status !== 0) {
    t.skip('没有 ssh-keygen');
    return;
  }
  const { dir, env } = opsEnv('amos = Amos\n', { SUDO_USER: 'amos' });
  const key = join(dir, 'k');
  execFileSync('ssh-keygen', ['-q', '-t', 'ed25519', '-N', '', '-f', key]);
  const pub = readFileSync(`${key}.pub`, 'utf8').trim().split(' ');
  const fp = execFileSync('ssh-keygen', ['-lf', `${key}.pub`], { encoding: 'utf8' }).split(' ')[1];
  writeFileSync(join(dir, 'auth'), `publickey ${pub[0]} ${pub[1]}\n`);
  // 假的进程链：100（sudo 后的 crm）→ 50（登录 shell，带 SSH_USER_AUTH、SSH_CONNECTION）→ 1
  for (const [pid, ppid, environ] of [[100, 50, 'PATH=/usr/bin\0'], [50, 1, `SSH_CONNECTION=1.2.3.4 5 6.7.8.9 22\0SSH_USER_AUTH=${join(dir, 'auth')}\0`]]) {
    mkdirSync(join(env.CRM_PROC, String(pid)));
    writeFileSync(join(env.CRM_PROC, String(pid), 'stat'), `${pid} (x) S ${ppid} 0 0\n`);
    writeFileSync(join(env.CRM_PROC, String(pid), 'environ'), environ);
  }
  const d = fakeDocker();
  const r = crm(RESET, d, env);
  assert.equal(r.status, 0, r.stdout);
  assert.equal(d.execIn()[0].identity.sshKeyFingerprint, fp);
  assert.match(fp, /^SHA256:/);
});

test('应急入口 operators add-temp：只有控制台 root（实际用户 0、不经 sudo、不是 SSH、有终端）能加；临时行 1 小时内能用来 reset-2fa，过了就被拒；remove-temp 删掉', () => {
  const console = { CRM_TEST_TTY: '1' };
  for (const [extra, why] of [[{ SUDO_USER: 'amos', CRM_TEST_TTY: '1' }, 'sudo'], [{ SSH_CONNECTION: '1.2.3.4 5 6.7.8.9 22', CRM_TEST_TTY: '1' }, 'SSH'], [{}, '没终端']]) {
    const { ops, env } = opsEnv('amos = Amos\n', extra);
    const d = fakeDocker();
    const r = crm(['operators', 'add-temp', 'root', 'Amos'], d, env);
    assert.equal(r.status, 1, why);
    assert.match(r.stdout, /只能从云厂商控制台用 root 登录执行/, why);
    assert.equal(readFileSync(ops, 'utf8'), 'amos = Amos\n', why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
  }
  const { ops, env } = opsEnv('amos = Amos\n', console);
  let d = fakeDocker();
  let r = crm(['operators', 'add-temp', 'root', 'Amos'], d, env);
  assert.equal(r.status, 0, r.stdout);
  assert.match(readFileSync(ops, 'utf8'), new RegExp(`^root = Amos  # temp-until=${NOW + 3600}$`, 'm'));
  assert.deepEqual(d.execIn().map((b) => b.command), ['operators add-temp root']);
  d = fakeDocker();
  r = crm(RESET, d, env);
  assert.equal(r.status, 0, r.stdout);
  assert.equal(d.execIn()[0].identity.loginUser, 'root');
  assert.equal(d.execIn()[0].identity.path, 'console-root');
  d = fakeDocker();
  r = crm(RESET, d, { ...env, CRM_TEST_NOW: String(NOW + 3600) });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /登录名 root 不在允许名单里/);
  r = crm(['operators', 'remove-temp'], fakeDocker(), env);
  assert.equal(r.status, 0);
  assert.equal(readFileSync(ops, 'utf8'), 'amos = Amos\n');
});

test('whoami：定时器路径要 cgroup 是系统级 crm-nightly.service 且 INVOCATION_ID 和 systemd 记的一致；用户单元、对不上都不算', () => {
  const check = (cgroup, inv, want) => {
    const { env } = opsEnv('amos = Amos\n', { INVOCATION_ID: inv, CRM_TEST_NIGHTLY_INVOCATION: want });
    mkdirSync(join(env.CRM_PROC, 'self'));
    writeFileSync(join(env.CRM_PROC, 'self', 'cgroup'), cgroup);
    return crm(['whoami'], fakeDocker(), env).stdout;
  };
  assert.match(check('0::/system.slice/crm-nightly.service\n', 'abc', 'abc'), /路径：定时器/);
  assert.doesNotMatch(check('0::/user.slice/user-1000.slice/user@1000.service/app.slice/crm-nightly.service\n', 'abc', 'abc'), /路径：定时器/);
  assert.doesNotMatch(check('0::/system.slice/crm-nightly.service\n', 'abc', 'xyz'), /路径：定时器/);
  assert.doesNotMatch(check('0::/system.slice/crm-nightly.service\n', '', ''), /路径：定时器/);
  const { env } = opsEnv('amos = Amos\n', { SUDO_USER: 'amos' });
  const out = crm(['whoami'], fakeDocker(), env).stdout;
  assert.match(out, /登录身份：amos/);
  assert.match(out, /路径：登录账号/);
  assert.match(out, /允许名单：Amos/);
});
