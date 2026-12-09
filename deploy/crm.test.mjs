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
  const s = { mysql: svc(256), 'mt5-sim': svc(176, 'test'), 'mt-gateway': svc(192, 'staging'), 'crm-app': svc(300, 'staging'), web: svc(16) };
  for (const [k, v] of Object.entries(over)) s[k] = { ...s[k], ...v };
  return JSON.stringify({ name: 'crm', services: s });
}
/** 假的 docker：把参数记到 calls 文件（compose config 单独记，不算"碰容器"）；`docker ps` 输出 ps 文件的内容，`compose … config` 输出 config（null = 命令失败） */
function fakeDocker(psNames = '', config = resolved()) {
  const bin = tmp('crm-bin-');
  writeFileSync(join(bin, 'ps'), psNames);
  if (config !== null) writeFileSync(join(bin, 'config'), config);
  writeFileSync(
    join(bin, 'docker'),
    `#!/bin/sh\ncase "$*" in compose*' config '*) echo "$*" >> "${bin}/configcalls"; [ -f "${bin}/config" ] || exit 1; cat "${bin}/config"; exit 0 ;; esac\necho "$*" >> "${bin}/calls"\n[ "$1" = ps ] && cat "${bin}/ps"\nexit 0\n`,
  );
  chmodSync(join(bin, 'docker'), 0o755);
  const read = (f) => (existsSync(join(bin, f)) ? readFileSync(join(bin, f), 'utf8') : '');
  return { bin, calls: () => read('calls'), configCalls: () => read('configcalls') };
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

test('update：正常时数据库只"没起才启动、从不重建"，只拉应用镜像', () => {
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n');
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 0, r.stderr);
  const calls = d.calls().split('\n').filter((l) => l.startsWith('compose'));
  assert.equal(calls.length, 3);
  assert.match(calls[0], /up -d --no-recreate mysql$/);
  assert.match(calls[1], /pull mt5-sim mt-gateway crm-app web$/);
  assert.match(calls[2], /up -d --no-deps mt5-sim mt-gateway crm-app web$/);
  for (const c of calls) assert.match(c, /^compose -p crm -f .*\/compose\.yml --env-file .*\/\.env /);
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
    [{ web: { mem_limit: 26 * MB, memswap_limit: 26 * MB } }, /合计 950 MB/, true],
    [{ web: { mem_limit: 27 * MB, memswap_limit: 27 * MB } }, /内存上限合计 951 MB，超过 950 MB/, false],
    [{ mysql: { memswap_limit: 512 * MB } }, /mysql 的 memswap_limit 和 mem_limit 不一样/, false],
    [{ web: { mem_limit: null } }, /web 没有 mem_limit/, false],
    [{ web: { mem_limit: '16m', memswap_limit: '16m' } }, /合计 940 MB/, true],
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

test('真实 compose.yml 按默认值解析后能通过核对（profile staging/test，合计 940 MB）', (t) => {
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
