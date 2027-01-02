// deploy/crm 最小版的测试（node --test deploy/crm.test.mjs）：在临时目录里演练和真装，用假的 docker 命令记录调用，不碰 /opt、不碰真的 Docker。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, statSync, existsSync, symlinkSync, chmodSync, mkdirSync, readdirSync, rmSync, realpathSync, lstatSync, utimesSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { randomBytes, createHash } from 'node:crypto';
import { gzipSync } from 'node:zlib';

const CRM = join(dirname(fileURLToPath(import.meta.url)), 'crm');
const tmp = (p) => mkdtempSync(join(tmpdir(), p));

const MB = 1048576;
/**
 * compose 解析后的配置（`docker compose config --format json` 的样子）；over 覆盖某个服务的字段。
 * crm-app 的 CRM_COOKIE_SECURE 写成占位符 COOKIE_SECURE_FROM_ENV，假 docker 按调用时环境里的值替换（同 compose.yml 的 ${CRM_COOKIE_SECURE:-false}）
 */
const COOKIE_PLACEHOLDER = 'COOKIE_SECURE_FROM_ENV';
function resolved(over = {}) {
  const svc = (mem, profile) => ({ mem_limit: mem * MB, memswap_limit: mem * MB, ...(profile ? { environment: { SPRING_PROFILES_ACTIVE: profile } } : {}) });
  const s = { mysql: svc(256), redis: svc(10), 'mt5-sim': svc(176, 'test'), 'mt-gateway': svc(192, 'staging'), 'crm-app': svc(316, 'staging'), web: svc(16) };
  s['crm-app'].environment.CRM_COOKIE_SECURE = COOKIE_PLACEHOLDER;
  for (const [k, v] of Object.entries(over)) s[k] = { ...s[k], ...v };
  return JSON.stringify({ name: 'crm', services: s });
}
/**
 * 假的 docker：把参数记到 calls 文件（compose config 单独记，不算"碰容器"）；`docker ps` 输出 ps 文件的内容（`ps -q` 给一个假容器号），
 * `compose … config` 输出 config（null = 命令失败）；`docker exec` 把标准输入（发给容器里接口的 JSON）追加到 execin、输出 opts.exec（HTTP 响应原文）；
 * 参数里含 opts.fail 的命令返回 1；`docker inspect` 输出 opts.inspect（没给 = 命令失败），之后可用 setInspect 换。
 */
function fakeDocker(psNames = '', config = resolved(), opts = {}) {
  const bin = tmp('crm-bin-');
  // 假的 ss：opts.ss = { 80: '…', 443: '…' }（监听表的行）；默认谁都没在听。不用真的 ss，免得开发机上自己的 80 端口影响结果
  for (const p of ['80', '443']) writeFileSync(join(bin, `ss${p}`), opts.ss?.[p] ?? '');
  writeFileSync(join(bin, 'ss'), `#!/bin/sh\ncase "$*" in *':80 '*) cat "${bin}/ss80" ;; *':443 '*) cat "${bin}/ss443" ;; esac\n`);
  chmodSync(join(bin, 'ss'), 0o755);
  writeFileSync(join(bin, 'ps'), psNames);
  // 假的 df（B6-7 磁盘检查）：opts.df 是用量百分比，默认 10%（不报、不调 crm-app，原有用例的调用记录不变）；之后可用 setDf 换
  writeFileSync(join(bin, 'dfpct'), String(opts.df ?? 10));
  writeFileSync(join(bin, 'df'), `#!/bin/sh\necho 'Filesystem 1024-blocks Used Available Capacity Mounted on'\necho "/dev/vda1 1000 100 900 $(cat '${bin}/dfpct')% /"\n`);
  chmodSync(join(bin, 'df'), 0o755);
  if (config !== null) writeFileSync(join(bin, 'config'), config);
  if (opts.volumes) writeFileSync(join(bin, 'volumes'), opts.volumes);
  writeFileSync(join(bin, 'exec'), opts.exec ?? 'HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n{"ok":true}');
  const fail = opts.fail ? `case "$*" in *'${opts.fail}'*) echo "$*" >> "${bin}/calls"; exit 1 ;; esac\n` : '';
  writeFileSync(
    join(bin, 'docker'),
    // 第 7 批 B7-1（#143 🟡1）：compose 调用时环境里还剩的插值变量记到 composeenv（应当是空的）
    `#!/bin/sh\ncase "$1" in compose) env | grep -E '^(CRM_PROFILE|CRM_SIM_PROFILE|COMPOSE_PROFILES|COMPOSE_FILE)=' >> "${bin}/composeenv" ;; esac\n` +
      // crm-compose-gate#5：解析失败时报错带上 compose 版本（只读，不算"碰容器"，记到 versioncalls）
      `case "$*" in 'compose version'*) echo "$*" >> "${bin}/versioncalls"; echo 2.40.3; exit 0 ;; esac\n` +
      `case "$*" in compose*' config '*) echo "$*" >> "${bin}/configcalls"; [ -f "${bin}/config" ] || exit 1; sed "s/${COOKIE_PLACEHOLDER}/\${CRM_COOKIE_SECURE:-false}/" "${bin}/config"; exit 0 ;; esac\n${fail}` +
      `echo "$*" >> "${bin}/calls"\n` +
      // #195：`docker volume ls -q` 回 opts.volumes（数据卷名，一行一个；没给 = 没有数据卷）
      `case "$*" in 'volume ls'*) [ -f "${bin}/volumes" ] && cat "${bin}/volumes"; exit 0 ;; esac\n` +
      // B8-2 追加：正在跑的 crm-app 镜像上的工具校验值标签（opts.toolLabel = "<sha256> <提交号>"；没有 = 镜像不带这个标签）
      `case "$*" in 'container inspect'*deploy-tool.sha256*) [ -f "${bin}/toollabel" ] && cat "${bin}/toollabel"; exit 0 ;; esac\n` +
      // crm-a-batch#3#7：编排文件标签（opts.compose = { test | prod: { label: "<sha256> <提交号>", body: gzip+base64 全文 } }；没有 = 镜像不带）
      `f=; case "$*" in 'container inspect'*deploy-compose-prod.gzb64*) f=cbody-prod ;; 'container inspect'*deploy-compose.gzb64*) f=cbody-test ;; ` +
      `'container inspect'*deploy-compose-prod.sha256*) f=clabel-prod ;; 'container inspect'*deploy-compose.sha256*) f=clabel-test ;; esac\n` +
      `if [ -n "$f" ]; then [ -f "${bin}/$f" ] && cat "${bin}/$f"; exit 0; fi\n` +
      // 第 7 批 B7-6：`compose … logs … crm-app` 回 opts.logs（crm-app 启动日志里的证件密钥自检）
      `case "$*" in compose*' logs '*) [ -f "${bin}/logs" ] && cat "${bin}/logs"; exit 0 ;; esac\n` +
      // 第 7 批 B7-1：`compose … exec -T mysql …`（备份、恢复进 crm-mysql）把标准输入（SQL）记到 mysqlin；按 SQL 内容回假的结果；opts.mysqlFail 让导入那次失败
      // 第 8 批 B8-2：进 mysql 容器 cat binlog 回 binlogdata；SHOW BINARY LOGS 回 binlogs、@@server_uuid 回 uuid；opts.binlogFail 让回放 binlog 那次失败
      `case "$*" in compose*' exec -T mysql '*) in=$(cat); printf '%s\\n----\\n' "$in" >> "${bin}/mysqlin"; case "$*" in *mysqldump*) umask >> "${bin}/dumpumask"; cat "${bin}/dump" ;; *'cat /var/lib/mysql/binlog.'*) cat "${bin}/binlogdata" ;; esac; ` +
      `case "$in" in *'拒绝·服务器命令'*) cat "${bin}/refused" ;; *'FROM mt_account a LEFT JOIN customer c'* | *'FROM customer c LEFT JOIN mt_account a'*) cat "${bin}/demoaccounts" ;; *'FROM deposit_address d JOIN customer c'*) cat "${bin}/topupaddrs" ;; *'FROM mt_account ORDER BY login'*) case " $* " in *' -r '*) cat "${bin}/simaccounts" ;; *) "${bin}/mysqlesc" "${bin}/simaccounts" ;; esac ;; *'FROM deal_copy'*) cat "${bin}/dealfloor" ;; *"CONCAT('SELECT"*) cat "${bin}/countq" ;; *'table_name, table_type'*) cat "${bin}/tables" ;; *'COUNT(*) FROM'*) cat "${bin}/counts" ;; *'SHOW BINARY LOGS'*) cat "${bin}/binlogs" ;; *'@@server_uuid'*) cat "${bin}/uuid" ;; *'-- 假的 binlog 回放'*) [ -f "${bin}/binlogfail" ] && exit 1 ;; esac; ` +
      `case "$in" in *'restore.sql'*) [ -f "${bin}/mysqlfail" ] && exit 1 ;; esac; exit 0 ;; esac\n` +
      // 第 8 批 B8-2：证件卷（compose run crm-app）：打包回 kyc，解包把标准输入记到 kycin
      `case "$*" in compose*' run '*'-cf - .'*) cat "${bin}/kyc"; exit 0 ;; compose*' run '*'tar -xf'*) cat > "${bin}/kycin"; exit 0 ;; esac\n` +
      `case "$1" in compose) echo "\${CRM_ADMIN_URL:-}" >> "${bin}/adminurl"; echo "\${CRM_COOKIE_SECURE:-}" >> "${bin}/cookiesecure" ;; esac\n` +
      `if [ "$1" = exec ]; then cat >> "${bin}/execin"; echo >> "${bin}/execin"; cat "${bin}/exec"; exit 0; fi\n` +
      // 正在跑的 crm-app 容器的环境变量（B7-1 生产判断）：appenv 没有 = inspect 失败；noapp = 没在跑
      // opts.apps（#143 复审 ①）：多个 crm-app 容器，ps 列出 app1、app2…，各自的环境变量在 appenv-<id>（null = 这个读不到）
      `case "$*" in inspect*Config.Env*) eval "last=\\\${$#}"; if [ -f "${bin}/appids" ]; then [ -f "${bin}/appenv-$last" ] || exit 1; cat "${bin}/appenv-$last"; exit 0; fi; [ -f "${bin}/appenv" ] || exit 1; cat "${bin}/appenv"; exit 0 ;; ` +
      `ps*service=crm-app*) [ -f "${bin}/noapp" ] && exit 0; [ -f "${bin}/appids" ] && { cat "${bin}/appids"; exit 0; } ;; esac\n` +
      `if [ "$1" = inspect ]; then [ -f "${bin}/inspect" ] || exit 1; cat "${bin}/inspect"; exit 0; fi\n` +
      `if [ "$1" = ps ]; then case "$*" in *' -q '*) echo cid123 ;; *) cat "${bin}/ps" ;; esac; fi\nexit 0\n`,
  );
  chmodSync(join(bin, 'docker'), 0o755);
  const read = (f) => (existsSync(join(bin, f)) ? readFileSync(join(bin, f), 'utf8') : '');
  if (opts.inspect !== undefined) writeFileSync(join(bin, 'inspect'), opts.inspect);
  writeFileSync(join(bin, 'tables'), opts.tables ?? 'sys_param\tBASE TABLE\nrestore_state\tBASE TABLE\nv_x\tVIEW\n');
  writeFileSync(join(bin, 'dump'), opts.dump ?? '-- 假的 mysqldump\nCREATE TABLE sys_param (k INT);\n');
  writeFileSync(join(bin, 'countq'), "SELECT 'audit_log', COUNT(*) FROM `audit_log`\nSELECT 'restore_state', COUNT(*) FROM `restore_state`\n");
  writeFileSync(join(bin, 'counts'), opts.counts ?? 'audit_log\t12\nflyway_schema_history\t55\nrestore_state\t0\nsys_param\t9\n');
  if (opts.mysqlFail) writeFileSync(join(bin, 'mysqlfail'), '');
  if (opts.binlogFail) writeFileSync(join(bin, 'binlogfail'), '');
  if (opts.toolLabel !== undefined) writeFileSync(join(bin, 'toollabel'), `${opts.toolLabel}\n`);
  for (const [k, v] of Object.entries(opts.compose ?? {})) {
    if (v.label !== undefined) writeFileSync(join(bin, `clabel-${k}`), `${v.label}\n`);
    if (v.body !== undefined) writeFileSync(join(bin, `cbody-${k}`), `${v.body}\n`);
  }
  writeFileSync(join(bin, 'binlogs'), opts.binlogs ?? 'binlog.000002\t2665\tNo\nbinlog.000003\t900\tNo\nbinlog.000004\t158\tNo\n');
  writeFileSync(join(bin, 'uuid'), `${opts.uuid ?? 'uuid-aaaa'}\n`);
  writeFileSync(join(bin, 'binlogdata'), opts.binlogData ?? 'FAKE-BINLOG-BYTES sys_param audit_log\n');
  writeFileSync(join(bin, 'kyc'), opts.kyc ?? '');
  writeFileSync(join(bin, 'refused'), opts.refused ?? '2\n');
  // crm-demo-env#4：crm demo-trade 查客户的 MT5 账号（登录号 \t 客户号 \t 有没有上级 IB）
  writeFileSync(join(bin, 'demoaccounts'), opts.demoAccounts ?? '');
  // crm-demo-env#5：crm sim-restore / demo-seed 前置检查读的 crm 账号镜像（登录号 \t 组 \t 杠杆 \t 余额 \t 信用）；默认没有账号
  writeFileSync(join(bin, 'simaccounts'), opts.simAccounts ?? '');
  // crm-sim-restore-escape#1：simaccounts 里写的是库里原样的值；mysql 批处理模式（-B）不带 -r 时把值里的反斜杠写成两个（真 mysql 的行为），
  // 带 -r 才原样给。值里的制表符、换行这里不模拟（fixture 本身用制表符、换行分列分行）
  writeFileSync(join(bin, 'mysqlesc'), "#!/bin/sh\nsed 's/\\\\/\\\\\\\\/g' \"$1\"\n");
  chmodSync(join(bin, 'mysqlesc'), 0o755);
  // crm-demo-env-review#4 🔴1：crm 见过的最大成交号 / 持仓号（sim-restore、demo-seed 前置检查只读查）；默认 0
  writeFileSync(join(bin, 'dealfloor'), opts.dealFloor ?? '0\n');
  // crm-sim-restore-topup#1：crm sim-restore 读的 crm 入金地址（客户号 \t 链 \t 地址）；默认没有
  writeFileSync(join(bin, 'topupaddrs'), opts.topupAddrs ?? '');
  if (opts.appProfiles !== null) writeFileSync(join(bin, 'appenv'), `PATH=/usr/bin\nSPRING_PROFILES_ACTIVE=${opts.appProfiles ?? 'staging,test'}\nTZ=UTC\n`);
  if (opts.noApp) writeFileSync(join(bin, 'noapp'), '');
  if (opts.logs !== undefined) writeFileSync(join(bin, 'logs'), opts.logs);
  if (opts.apps) {
    writeFileSync(join(bin, 'appids'), opts.apps.map((_, i) => `app${i + 1}\n`).join(''));
    opts.apps.forEach((p, i) => p !== null && writeFileSync(join(bin, `appenv-app${i + 1}`), `PATH=/usr/bin\nSPRING_PROFILES_ACTIVE=${p}\nTZ=UTC\n`));
  }
  return { bin, setInspect: (t) => writeFileSync(join(bin, 'inspect'), t), setDf: (p) => writeFileSync(join(bin, 'dfpct'), String(p)), calls: () => read('calls'), kycIn: () => (existsSync(join(bin, 'kycin')) ? readFileSync(join(bin, 'kycin')) : null), setOpt: (f, v) => writeFileSync(join(bin, f), v), mysqlIn: () => read('mysqlin').split('\n----\n').filter(Boolean), adminUrl: () => read('adminurl'), cookieSecure: () => [...new Set(read('cookiesecure').split('\n').filter(Boolean))], configCalls: () => read('configcalls'), composeEnv: () => read('composeenv'), execIn: () => read('execin').split('\n').filter(Boolean).map((l) => JSON.parse(l)) };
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
/**
 * source 本文件、把 is_root 换成 rootFn（"return 0" / "return 1"）再调 main：CI 是普通用户，install、reload-web 的主流程也要在 CI 里跑完，
 * 不能因为"不是 root"提前返回就算通过（PR #10 测试审查 🟡6）
 */
const asRoot = (args, env, rootFn = 'return 0') =>
  spawnSync('bash', ['-c', `source "$1"; is_root() { ${rootFn}; }; shift; main "$@"`, '_', CRM, ...args], { env: { ...process.env, ...env }, encoding: 'utf8' });
/** "没启动、没碰容器"按白名单核对（PR #10 测试审查 🟡4）：docker 的每一次调用都只能是 `docker ps …`（只读），别的一律算碰了 */
function onlyPs(d, msg = '') {
  const lines = d.calls().split('\n').filter(Boolean);
  for (const l of lines) assert.ok(l.startsWith('ps '), `${msg} 除了 docker ps 不该有别的调用：${l}`);
}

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

test('真装到临时目录：.env 是 600、密钥留空，复制的只有 compose.yml 和工具本身，compose 不引用仓库目录；不是 root → 退出码 2', () => {
  // 不是 root：被拒，而且真的什么都没做（PR #10 测试复审 🟡3）——安装目录里没有 .env、compose.yml、crm，也没写 systemd 单元，没调 docker
  const noHome = tmp('crm-home-');
  const noSd = tmp('crm-sd-');
  const d0 = fakeDocker();
  const no = asRoot(['install'], { CRM_HOME: noHome, CRM_SYSTEMD_DIR: noSd, PATH: `${d0.bin}:${process.env.PATH}` }, 'return 1');
  assert.equal(no.status, 2);
  assert.match(no.stdout, /root/);
  assert.deepEqual(readdirSync(noHome), [], `不是 root 却在安装目录里留下了：${readdirSync(noHome)}`);
  assert.deepEqual(readdirSync(noSd), [], `不是 root 却写了 systemd 单元：${readdirSync(noSd)}`);
  assert.equal(d0.calls(), '');
  assert.equal(d0.configCalls(), '');
  const home = tmp('crm-home-');
  const d = fakeDocker();
  const r = asRoot(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr);
  const env = readFileSync(join(home, '.env'), 'utf8');
  for (const k of ['CRM_DB_PASSWORD', 'CRM_DB_MIGRATE_PASSWORD', 'CRM_TOTP_KEY', 'CRM_APP_IMAGE', 'MT5_MANAGER_LOGIN', 'MT5_MANAGER_PASSWORD']) assert.match(env, new RegExp(`^${k}=$`, 'm'));
  // 证件密钥由 install 在服务器本机生成（第 2 轮审查 🔴B）：v1:<32 字节 Base64>、HMAC 32 字节 Base64；值不打印
  const keys = env.match(/^CRM_DOC_KEYS=(.*)$/m)[1];
  const hmac = env.match(/^CRM_DOC_HMAC_KEY=(.*)$/m)[1];
  assert.match(keys, /^v1:[A-Za-z0-9+/]{43}=$/);
  assert.match(hmac, /^[A-Za-z0-9+/]{43}=$/);
  assert.match(env, /^CRM_DOC_CURRENT_KEY=1$/m);
  // 网关服务令牌（B2-2～B2-8 第 3 轮）：同样在服务器本机生成，64 位十六进制，只有一行、不打印
  const gw = env.match(/^GATEWAY_SERVICE_TOKEN=(.*)$/m)[1];
  assert.match(gw, /^[0-9a-f]{64}$/);
  assert.equal(env.split('\n').filter((l) => l.startsWith('GATEWAY_SERVICE_TOKEN=')).length, 1);
  assert.ok(!r.stdout.includes(gw), '网关服务令牌不能出现在安装输出里');
  assert.ok(!r.stdout.includes(keys.slice(3)) && !r.stdout.includes(hmac), '密钥不能出现在安装输出里');
  assert.equal(Buffer.from(keys.slice(3), 'base64').length, 32);
  assert.equal(Buffer.from(hmac, 'base64').length, 32);
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
  assert.ok(existsSync(join(home, 'crm')) && existsSync(join(home, 'compose.yml')));
  const compose = readFileSync(join(home, 'compose.yml'), 'utf8');
  assert.doesNotMatch(compose, /^\s*build:/m, '服务器上的 compose 不能引用仓库目录');
  assert.doesNotMatch(compose, /\.\.\//);
  assert.match(readFileSync(join(home, 'crm-deploy.service'), 'utf8'), new RegExp(`ExecStart=${home}/crm update`));
  // 夜间任务链的定时器：服务器 00:20 = 纽约 17:20（技术方案 7.2"1（00:20 启动）"、10.1、13.4）
  assert.match(readFileSync(join(home, 'crm-nightly.service'), 'utf8'), new RegExp(`ExecStart=${home}/crm nightly --from-timer`));
  assert.match(readFileSync(join(home, 'crm-nightly.timer'), 'utf8'), /^OnCalendar=\*-\*-\* 17:20:00 America\/New_York$/m);
  assert.match(env, /^CRM_ADMIN_URL=$/m);
  // 第 2a 步：对公网开 80 / 443 的叠加文件、证书验证目录、证书副本目录（700）；三个变量留空
  assert.ok(existsSync(join(home, 'compose.public.yml')));
  assert.ok(existsSync(join(home, 'certbot')));
  assert.equal(statSync(join(home, 'tls')).mode & 0o777, 0o700);
  for (const k of ['CRM_WEB_PUBLIC', 'CRM_DOMAIN', 'CRM_COOKIE_SECURE']) assert.match(env, new RegExp(`^${k}=$`, 'm'));
  assert.match(r.stdout, /没动内核审计设置/);
  assert.match(r.stdout, /PermitRootLogin|sshd/);
  assert.equal(d.calls(), '', 'install 不启动容器（.env 没填）');
});

test('安装目录按真实路径判断：别的项目目录、它们的上级、../ 和软链接都拒绝', () => {
  const link = join(tmp('crm-link-'), 'crm');
  symlinkSync('/opt/trading', link);
  for (const home of ['/opt/trading', '/opt/topup/x', '/opt/crm/../trading', '/opt', '/', link]) {
    const sd = tmp('crm-sd-');
    const d = fakeDocker();
    const r = run(['install', '--dry-run'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r.status, 2, home);
    assert.match(r.stdout, /拒绝/, home);
    // 被拒后什么都没做：没有演练步骤、没写 systemd 单元、没调 docker
    assert.doesNotMatch(r.stdout, /^\[演练\]/m, home);
    assert.deepEqual(readdirSync(sd), [], home);
    assert.equal(d.calls(), '', home);
  }
});

function homeWithEnv(values) {
  const home = tmp('crm-home-');
  const all = { CRM_DB_PASSWORD: 'x', CRM_DB_MIGRATE_PASSWORD: 'y', CRM_TOTP_KEY: 'k', CRM_DOC_KEYS: 'v1:a2V5', CRM_DOC_HMAC_KEY: 'aG1hYw==', GATEWAY_SERVICE_TOKEN: 'g', CRM_MT5_SIM_IMAGE: 'i', CRM_GATEWAY_IMAGE: 'i', CRM_APP_IMAGE: 'i', CRM_WEB_IMAGE: 'i', ...values };
  writeFileSync(join(home, '.env'), Object.entries(all).map(([k, v]) => `${k}=${v}`).join('\n') + '\n');
  writeFileSync(join(home, 'meminfo'), 'MemTotal: 2000000 kB\nMemAvailable: 1100000 kB\n');
  return home;
}
// crm-a-batch#3#10：update 解析前先扫编排原文件顶层（读不到就拒），假 docker 的用例家目录里要有一份 compose.yml（内容由假 docker 的解析结果代替）
const ensureCompose = (home) => { if (!existsSync(join(home, 'compose.yml'))) writeFileSync(join(home, 'compose.yml'), 'services: {}\n'); };
const update = (home, d, extra = {}) => { ensureCompose(home); return run(['update'], { CRM_HOME: home, CRM_MEMINFO: join(home, 'meminfo'), PATH: `${d.bin}:${process.env.PATH}`, ...extra }); };

test('update：.env 的 CRM_HEARTBEAT_URL 没填 → 提醒（B6-7 外部心跳）；填了不提醒', () => {
  assert.match(update(homeWithEnv({}), fakeDocker('crm-crm-app-1\n')).stdout, /提醒：.env 的 CRM_HEARTBEAT_URL 没填/);
  assert.doesNotMatch(update(homeWithEnv({ CRM_HEARTBEAT_URL: 'http://mt5-sim:8095/sim/heartbeat/staging' }), fakeDocker('crm-crm-app-1\n')).stdout, /CRM_HEARTBEAT_URL/);
});

test('update：磁盘 69% 不报；70% 告警并报给 crm-app（/internal/ops/disk）、记下；降回 69% 再报一次让提醒自动关、删记号，之后不再调（B6-7）', () => {
  const home = homeWithEnv({});
  const marker = join(home, '.disk-alert');
  const d = fakeDocker('crm-crm-app-1 crm\n', resolved(), { df: 69 });
  let r = update(home, d);
  assert.equal(r.status, 0, r.stdout);
  assert.deepEqual(resetCalls(d), [], '69% 没超、没记号：不调');
  assert.ok(!existsSync(marker));
  assert.doesNotMatch(r.stdout, /磁盘/);
  d.setDf(70);
  r = update(home, d);
  assert.match(r.stdout, /告警：.* 所在磁盘已用 70%（阈值 70%）/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/disk']);
  assert.deepEqual(d.execIn().at(-1), { path: home, usedPercent: 70 });
  assert.ok(existsSync(marker));
  d.setDf(69);
  r = update(home, d);
  assert.deepEqual(resetCalls(d), ['/internal/ops/disk', '/internal/ops/disk'], '降回来报一次');
  assert.deepEqual(d.execIn().at(-1), { path: home, usedPercent: 69 });
  assert.ok(!existsSync(marker));
  update(home, d);
  assert.equal(resetCalls(d).length, 2, '恢复报过之后不再调');
});

test('update：磁盘超了但 crm-app 没接住（回 500）→ 告警"没报给 crm-app"，不记号，下一轮再报（B6-7）', () => {
  const home = homeWithEnv({});
  const d = fakeDocker('crm-crm-app-1 crm\n', resolved(), { df: 85, exec: 'HTTP/1.1 500 \r\nContent-Type: application/json\r\n\r\n{"message":"x"}' });
  const r = update(home, d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /告警：磁盘用量没报给 crm-app（回 500）/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/disk']);
  assert.ok(!existsSync(join(home, '.disk-alert')));
});

test('update：已装好的 .env 没有网关服务令牌（B2-2～B2-8 第 3 轮新加）→ update 在本机补上（原行、64 位十六进制、不打印），再跑不改', () => {
  for (const line of ['', '=']) {
    const home = homeWithEnv({ CRM_APP_IMAGE: '' });
    const path = join(home, '.env');
    const base = readFileSync(path, 'utf8').replace(/^GATEWAY_SERVICE_TOKEN=.*\n/m, line ? 'GATEWAY_SERVICE_TOKEN=\n' : '');
    writeFileSync(path, base);
    const d = fakeDocker();
    const r = update(home, d);
    assert.equal(r.status, 0, r.stderr + r.stdout);
    const env = readFileSync(path, 'utf8');
    const tok = env.match(/^GATEWAY_SERVICE_TOKEN=(.*)$/m)[1];
    assert.match(tok, /^[0-9a-f]{64}$/, line ? '空值原行补上' : '没有这一行时补一行');
    assert.equal(env.split('\n').filter((l) => l.startsWith('GATEWAY_SERVICE_TOKEN=')).length, 1);
    assert.ok(!(r.stdout + r.stderr).includes(tok), '不打印值');
    assert.match(r.stdout, /网关服务令牌已在服务器上生成/);
    assert.equal(statSync(path).mode & 0o777, 0o600);
    const r2 = update(home, d);
    assert.equal(readFileSync(path, 'utf8'), env, '再跑不改');
    assert.doesNotMatch(r2.stdout, /网关服务令牌已在服务器上生成/);
  }
});

test('update：.env 没填齐只记日志、不碰容器', () => {
  const d = fakeDocker();
  const r = update(homeWithEnv({ CRM_APP_IMAGE: '' }), d);
  assert.equal(r.status, 0);
  assert.match(r.stdout, /跳过：.env 还没填 CRM_APP_IMAGE/);
  assert.equal(d.calls(), '');
});

test('update：.env 的 SECURITY_ALERT_EMAILS 没填或是假地址 → 提醒一次（PR #8 运维安全 🟡4），填了真地址不提醒', () => {
  for (const v of ['', 'sec@example.test']) assert.match(update(homeWithEnv({ SECURITY_ALERT_EMAILS: v }), fakeDocker('crm-crm-app-1\n')).stdout, /提醒：.env 的 SECURITY_ALERT_EMAILS 没填或是假地址/, v);
  assert.doesNotMatch(update(homeWithEnv({ SECURITY_ALERT_EMAILS: 'ops@company.example' }), fakeDocker('crm-crm-app-1\n')).stdout, /SECURITY_ALERT_EMAILS/);
});

test('update：Trading 或 TopUP 的容器在跑 → 不启动、记告警（DP-2 第 ⑧ 条）；按 compose 项目名认（两边已核实是 trading、topup），容器名前缀兜底', () => {
  for (const name of ['trading-app-1 trading', 'topup-nginx-1 topup', 'renamed-web-1 topup', 'topup_web_1 ', 'trading-x ']) {
    const d = fakeDocker(`${name}\n`);
    const r = update(homeWithEnv({}), d);
    assert.equal(r.status, 0);
    assert.match(r.stdout, /告警：不启动：别的项目正在使用这台机器/);
    onlyPs(d);
  }
  // crm 自己的容器、名字里带 topup 但不是前缀的，不算
  for (const name of ['crm-crm-app-1 crm', 'mytopup-1 other']) {
    const d = fakeDocker(`${name}\n`);
    assert.doesNotMatch(update(homeWithEnv({}), d).stdout, /别的项目正在使用/, name);
  }
});

test('update：crm 没起、可用内存低于门槛 → 不启动；门槛可调', () => {
  const home = homeWithEnv({});
  writeFileSync(join(home, 'meminfo'), 'MemAvailable: 900000 kB\n');
  const d = fakeDocker();
  const r = update(home, d);
  assert.match(r.stdout, /可用内存 878 MB，低于门槛 1000 MB/);
  onlyPs(d);
  const d2 = fakeDocker();
  assert.equal(update(home, d2, { CRM_MIN_AVAILABLE_MB: '800' }).status, 0);
  assert.match(d2.calls(), /^compose/m);
});

test('update：正常时数据库、Redis 只"没起才启动、从不重建"，只拉应用镜像，换完等健康检查通过（PR #6 测试 🟡）', () => {
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n');
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 0, r.stderr);
  const calls = d.calls().split('\n').filter((l) => l.startsWith('compose'));
  assert.equal(calls.length, 3);
  // crm-prod-first-start#1：起库带 --wait 等健康（仍是"没起才启动、从不重建"）
  assert.match(calls[0], /up -d --no-recreate --wait --wait-timeout 300 mysql redis$/);
  assert.match(calls[1], /pull mt5-sim mt-gateway crm-app web$/);
  assert.match(calls[2], /up -d --no-deps --wait --wait-timeout 240 mt5-sim mt-gateway crm-app web$/);
  for (const c of calls) assert.match(c, /^compose -p crm -f .*\/compose\.yml --env-file .*\/\.env /);
  assert.match(r.stdout, /更新完成，健康检查通过/);
});

test('update（PR #29 第 2 轮 🟢1、第 3 轮 🟢3）：web 重启次数变多、被 OOM 杀过、清零后又重启 → 告警；第一次看到、没变化、换了新容器（重启 0 次）、只是清零、读不到 → 不告警', () => {
  const home = homeWithEnv({});
  const d = fakeDocker('crm-crm-app-1\n', resolved(), { inspect: 'aaa111 0 false\n' });
  const alerts = () => update(home, d).stdout.split('\n').filter((l) => l.includes('告警：web'));
  assert.deepEqual(alerts(), [], '第一次看到、重启 0 次');
  assert.equal(readFileSync(join(home, '.web-watch'), 'utf8'), 'aaa111 0 false\n');
  assert.match(d.calls(), /^ps -a -q --filter label=com\.docker\.compose\.project=crm --filter label=com\.docker\.compose\.service=web$/m);
  assert.match(d.calls(), /^inspect -f \{\{\.Id\}\} \{\{\.RestartCount\}\} \{\{\.State\.OOMKilled\}\} cid123$/m);
  // 换镜像前查一次（上次以来有没有被杀），等健康通过后再查一次（换镜像、等健康那段时间里有没有被杀）
  const order = d.calls().split('\n').filter((l) => /^inspect |up -d --no-recreate --wait --wait-timeout \d+ mysql redis|--no-deps --wait /.test(l)).map((l) => (l.startsWith('inspect') ? 'inspect' : l.includes('--no-deps') ? 'wait' : 'db'));
  assert.deepEqual(order, ['inspect', 'db', 'wait', 'inspect']);
  assert.deepEqual(alerts(), [], '没变化');
  d.setInspect('aaa111 2 false\n');
  const r = alerts();
  assert.equal(r.length, 1, r.join('\n'));
  assert.match(r[0], /^告警：web 上次检查以来重启了 2 次（容器 aaa111，共 2 次）/);
  assert.deepEqual(alerts(), [], '告过一次、没再变就不再告');
  d.setInspect('aaa111 2 true\n');
  assert.match(alerts().join(), /告警：web 被 OOM 杀过（容器 aaa111，共重启 2 次）/);
  assert.deepEqual(alerts(), [], 'OOMKilled 一直是 true 不重复告');
  d.setInspect('bbb222 0 false\n');
  assert.deepEqual(alerts(), [], '换了新容器、重启 0 次');
  d.setInspect('ccc333 1 false\n');
  assert.match(alerts().join(), /告警：web 重启过 1 次（容器 ccc333，第一次看到这个容器）/);
  // 🟢3：重启次数变小（被清零过）之后又重启了 → 告警；只是变小、还是 0 → 不告警，基线改成 0
  d.setInspect('ccc333 0 false\n');
  assert.deepEqual(alerts(), [], '清零、没再重启');
  assert.equal(readFileSync(join(home, '.web-watch'), 'utf8'), 'ccc333 0 false\n');
  d.setInspect('ccc333 3 false\n');
  assert.match(alerts().join(), /告警：web 上次检查以来重启了 3 次/);
  d.setInspect('ccc333 1 false\n');
  assert.match(alerts().join(), /告警：web 的重启次数从 3 变成 1（中间被清零过/);
  assert.deepEqual(alerts(), [], '基线已改成 1，不重复告');
  d.setInspect('ccc333 x false\n');
  assert.deepEqual(alerts(), [], '读出来的不对就不管');
  rmSync(join(d.bin, 'inspect'));
  const last = update(home, d);
  assert.equal(last.status, 0, last.stdout);
  assert.doesNotMatch(last.stdout, /告警：web/);
  assert.match(last.stdout, /更新完成，健康检查通过/, 'docker inspect 失败不影响更新');
});

test('update：换镜像后健康检查没通过（compose up --wait 失败）→ 告警、退出码 3（反向）', () => {
  // crm-prod-first-start#1：起 mysql、redis 那次也带 --wait 了，这里只让换 crm-app 那次（--no-deps --wait）失败
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { fail: '--no-deps --wait' });
  const r = update(homeWithEnv({}), d, { CRM_HEALTH_WAIT_S: '30' });
  assert.equal(r.status, 3, r.stdout);
  // ②：写实际秒数；假 docker 当场失败 → "没等满、中途变 unhealthy 或退出"，不能写成"30 秒内"
  assert.match(r.stdout, /告警：换镜像后（[^）]*crm-app[^）]*）健康检查没通过：等到第 [01] 秒就失败了（上限 30 秒，没等满），有容器中途变 unhealthy 或退出/);
  assert.doesNotMatch(r.stdout, /等满上限/);
  assert.doesNotMatch(r.stdout, /健康检查通过/);
  // 副作用：只到 up --wait 为止，没有回滚、停容器、删容器（只告警，人来处理）
  const calls = d.calls().split('\n').filter((l) => l.startsWith('compose'));
  assert.equal(calls.length, 3, calls.join('\n'));
  assert.match(calls[2], /up -d --no-deps --wait /);
  assert.doesNotMatch(d.calls(), /\b(down|stop|rm|kill)\b/);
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
    assert.match(d.calls(), /^compose/m, app);
    // crm-compose-gate#5（#305 方案第 4 轮 B 第 5 节）：只解析一次，加 --profile "*"（藏起来的服务也核）；--no-interpolate 那一份已删（2.24.6 不认）
    assert.equal(d.configCalls().trim().split('\n').length, 1, `${app}：只解析一次`);
    assert.match(d.configCalls().trim(), /^compose -p crm -f .*\/compose\.yml --env-file .*\/\.env --profile \* config --format json$/, app);
    assert.doesNotMatch(d.configCalls(), /--no-interpolate/, app);
  }
});

test('update：内存上限按解析后的值核对——每个服务 mem_limit = memswap_limit，合计 ≤ 966 MB', () => {
  const bad = [
    [{}, /合计 966 MB/, true],
    [{ web: { mem_limit: 17 * MB, memswap_limit: 17 * MB } }, /内存上限合计 967 MB，超过 966 MB/, false],
    [{ redis: { mem_limit: 11 * MB, memswap_limit: 11 * MB } }, /内存上限合计 967 MB，超过 966 MB/, false],
    [{ mysql: { memswap_limit: 512 * MB } }, /mysql 的 memswap_limit 和 mem_limit 不一样/, false],
    [{ web: { mem_limit: null } }, /web 没有 mem_limit/, false],
    [{ web: { mem_limit: '16m', memswap_limit: '16m' } }, /合计 966 MB/, true],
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

/** crm-ops#1：每个服务都有容器日志上限（json-file，每份 20 MB、最多 5 份），不会把磁盘撑满 */
function assertLogLimits(svcs, where) {
  for (const [name, svc] of Object.entries(svcs)) {
    assert.equal(svc.logging?.driver, 'json-file', `${where} ${name} 要有 logging.driver: json-file`);
    assert.equal(String(svc.logging?.options?.['max-size']), '20m', `${where} ${name} 的日志每份上限 max-size 要是 20m`);
    assert.equal(String(svc.logging?.options?.['max-file']), '5', `${where} ${name} 的日志最多份数 max-file 要是 5`);
  }
}
test('真实 compose.yml 按默认值解析后能通过核对（profile staging/test，合计 966 MB），crm-app、mt-gateway、web 有健康检查、web 等 crm-app 健康、web 被杀后自己起来', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    // CI 上必须有 docker compose：没有就失败，不跳过（PR #10 测试审查 🟡6）
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const home = homeWithEnv({});
  const cfg = spawnSync('docker', ['compose', '-p', 'crm', '-f', join(dirname(CRM), 'compose.yml'), '--env-file', join(home, '.env'), 'config', '--format', 'json'], { encoding: 'utf8' });
  assert.equal(cfg.status, 0, cfg.stderr);
  const d = fakeDocker('crm-crm-app-1\n', cfg.stdout);
  const r = update(home, d);
  assert.equal(r.status, 0, r.stdout);
  const svcs = JSON.parse(cfg.stdout).services;
  assertLogLimits(svcs, 'compose.yml');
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
  // web 的固定地址不在动态分配的范围里（PR #8 运维安全复审 🟡2）
  const ipam = JSON.parse(cfg.stdout).networks['crm-net'].ipam.config[0];
  assert.equal(ipam.ip_range, '172.31.250.128/25');
  const webIp = svcs.web.networks['crm-net'].ipv4_address;
  assert.equal(webIp, '172.31.250.10');
  assert.ok(Number(webIp.split('.')[3]) < 128, 'web 的地址要在 ip_range 之外');
  assert.equal(svcs['crm-app'].environment.CRM_TRUSTED_PROXIES, webIp);
  // Redis 的回归核对（PR #10 测试审查 🟢）：数据上限 3 MB、写满不清键、容器上限 10 MB、被杀后自己重启
  const rc = svcs.redis.command.join(' ');
  assert.match(rc, /--maxmemory 3mb/);
  assert.match(rc, /--maxmemory-policy noeviction/);
  assert.equal(svcs.redis.mem_limit, String(10 * MB));
  assert.equal(svcs.redis.memswap_limit, String(10 * MB));
  assert.equal(svcs.redis.restart, 'on-failure');
  // web（PR #28 复审：CI 上被 OOM 杀后一直没起来）：被杀后自己起来、有健康检查（只访问容器里 127.0.0.1:8079 的 /healthz），上限仍是 16 MB、不用交换
  assert.equal(svcs.web.restart, 'unless-stopped');
  assert.deepEqual(svcs.web.healthcheck.test, ['CMD', 'wget', '-q', '-O', '/dev/null', '-T', '3', 'http://127.0.0.1:8079/healthz']);
  assert.equal(svcs.web.mem_limit, String(16 * MB));
  assert.equal(svcs.web.memswap_limit, String(16 * MB));
  // 整套合计 966 MB（Amos 2026-12-16 定，PR #38）（不靠 update 的输出：通过时它不打印合计）
  assert.equal(Object.values(svcs).reduce((n, v) => n + Number(v.mem_limit), 0), 966 * MB);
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

// ---------- crm reset-2fa、crm whoami：执行人核对（技术方案 8.1、13.4；AC-14-65；PR #8 运维安全 🔴2） ----------
// 脚本里没有任何测试用的环境变量开关。测试 source deploy/crm 之后重定义它"读系统"的几个小函数（proc_dir、self_pid、operators_path、real_uid、
// uid_name、ssh_auth_log、nightly_invocation、file_owner_ok），再调 main：/proc 用临时目录里的假进程表（stat、comm、loginuid、cgroup），
// 解析 loginuid、控制终端设备号、祖先 sshd、sshd 日志、允许名单的都是脚本里的真代码。
const FP = (s) => `SHA256:${s.padEnd(43, '0')}`;
const FP_AMOS = FP('amosLaptop');
const FP_AMOS2 = FP('amosPhone');
const FP_BOB = FP('bobLaptop');
const UNSET = '4294967295';
const PTS0 = 136 << 8;
const TTY1 = (4 << 8) | 1;
const TTYS0 = (4 << 8) | 64;
const HVC0 = 229 << 8;
// 进程链（自己在最前）：SSH 登录 → sudo → crm；控制台 login → bash → crm
const SSH_CHAIN = [[100, 90, 'crm'], [90, 80, 'sudo'], [80, 70, 'bash'], [70, 60, 'sshd-session'], [60, 1, 'sshd']];
const CONSOLE_CHAIN = [[100, 80, 'crm'], [80, 50, 'bash'], [50, 1, 'login']];
const accepted = (user, fp) => `Accepted publickey for ${user} from 203.0.113.5 port 50000 ssh2: ED25519 ${fp}`;
const OPERATORS = `# 允许名单：登录名 姓名 公钥指纹\namos Amos ${FP_AMOS}\namos Amos ${FP_AMOS2}\n`;

/** 假的系统。默认：amos（uid 1000）用登记过的钥匙 SSH 登录、sudo 执行 */
function sys(o = {}) {
  const s = { ruid: 0, luid: '1000', tty: PTS0, procs: SSH_CHAIN, logs: { 70: accepted('amos', FP_AMOS) }, operators: OPERATORS, ownerOk: true, locked: true, cgroup: '0::/user.slice/user-1000.slice/session-3.scope\n', nightly: '', ...o };
  const dir = tmp('crm-sys-');
  for (const [pid, ppid, comm] of s.procs) {
    const p = join(dir, 'proc', String(pid));
    mkdirSync(p, { recursive: true });
    writeFileSync(join(p, 'stat'), `${pid} (${comm}) S ${ppid} ${pid} ${pid} ${s.tty} -1 4194560\n`);
    writeFileSync(join(p, 'comm'), `${comm}\n`);
  }
  const self = join(dir, 'proc', String(s.procs[0][0]));
  if (s.luid !== null) writeFileSync(join(self, 'loginuid'), s.luid);
  writeFileSync(join(self, 'cgroup'), s.cgroup);
  for (const [pid, text] of Object.entries(s.logs)) writeFileSync(join(dir, `log-${pid}`), `${text}\n`);
  if (s.operators !== null) writeFileSync(join(dir, 'operators'), s.operators);
  const fake = join(dir, 'fake.sh');
  writeFileSync(
    fake,
    [
      `proc_dir() { printf '%s' '${dir}/proc'; }`,
      `self_pid() { printf '%s' '${s.procs[0][0]}'; }`,
      `operators_path() { printf '%s' '${dir}/operators'; }`,
      `real_uid() { printf '%s' '${s.ruid}'; }`,
      `uid_name() { case "$1" in 0) echo root ;; 1000) echo amos ;; 1001) echo bob ;; esac; }`,
      `ssh_auth_log() { cat '${dir}'/log-"$1" 2>/dev/null || true; }`,
      `nightly_invocation() { printf '%s' '${s.nightly}'; }`,
      `file_owner_ok() { ${s.ownerOk ? 'return 0' : 'return 1'}; }`,
      `loginuid_locked() { ${s.locked ? 'return 0' : 'return 1'}; }`,
      '',
    ].join('\n'),
  );
  return fake;
}
const CLEAN_ENV = { SUDO_USER: '', SSH_CONNECTION: '', SSH_CLIENT: '', SSH_USER_AUTH: '', INVOCATION_ID: '' };
const crm = (args, fake, d, env = {}) =>
  spawnSync('bash', ['-c', 'source "$1"; source "$2"; shift 2; main "$@"', '_', CRM, fake, ...args], {
    env: { ...process.env, ...CLEAN_ENV, ...env, PATH: `${d.bin}:${process.env.PATH}` },
    encoding: 'utf8',
  });
const RESET = ['reset-2fa', 'sa1@example.test', '--operator', 'Amos', '--reason', '手机丢了', '--confirm'];
// docker exec 的参数里有多行脚本，最后一行是 "cat <&3 _ <接口路径>"
const resetCalls = (d) => [...d.calls().matchAll(/^cat <&3 _ (\S+)$/gm)].map((m) => m[1]);

test('AC-14-65 reset-2fa：SSH 公钥登录、登录名 + 公钥指纹都在允许名单、--operator 和登记的姓名一致 → 进容器重置；审计记 loginuid 认出的人和 sshd 记的指纹', () => {
  for (const fp of [FP_AMOS, FP_AMOS2]) {
    const d = fakeDocker();
    const r = crm(RESET, sys({ logs: { 70: `Connection from 203.0.113.5\n${accepted('amos', fp)}` } }), d, { SUDO_USER: 'amos' });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    assert.match(r.stdout, /✓ 已重置员工 sa1@example.test 的 2FA/);
    assert.deepEqual(resetCalls(d), ['/internal/ops/reset-2fa']);
    assert.match(d.calls(), /^exec -i cid123 bash -c /m);
    const [body] = d.execIn();
    assert.deepEqual([body.staff, body.operator, body.reason], ['sa1@example.test', 'Amos', '手机丢了']);
    assert.deepEqual(body.identity, { path: 'ssh-key', loginUser: 'amos', loginUid: '1000', sudoUser: 'amos', tty: 'pts/0', sshKeyFingerprint: fp, loginuidLocked: 'yes' });
  }
  // 不经 sudo（root 直接 SSH 登录的情况不在这里：root 不在名单）、OpenSSH 老版本只有 sshd 进程名也认
  const d = fakeDocker();
  const chain = [[100, 80, 'crm'], [80, 70, 'bash'], [70, 1, 'sshd']];
  const r = crm(RESET, sys({ procs: chain, ruid: 0 }), d);
  assert.equal(r.status, 0, r.stdout);
  assert.equal(d.execIn()[0].identity.sudoUser, '无');
});

test('AC-14-65 reset-2fa 拒绝：伪造 SUDO_USER / SSH_USER_AUTH、指纹不对、没有公钥登录记录、不在名单、--operator 不对、缺参数 → 退出码 1，记"拒绝·服务器命令"，不重置', () => {
  const cases = [
    ['伪造 SUDO_USER', {}, { SUDO_USER: 'bob' }, RESET, /SUDO_USER=bob 和登录身份 amos 不一致/],
    ['bob 登录冒充 amos', { luid: '1001', logs: { 70: accepted('bob', FP_BOB) } }, { SUDO_USER: 'amos' }, RESET, /SUDO_USER=amos 和登录身份 bob 不一致/],
    ['bob 不在名单', { luid: '1001', logs: { 70: accepted('bob', FP_BOB) } }, {}, RESET, /登录名 bob 不在允许名单里/],
    ['amos 用了没登记的钥匙', { logs: { 70: accepted('amos', FP_BOB) } }, {}, RESET, new RegExp(`公钥指纹 ${FP_BOB} 不是允许名单里给 amos 登记的`)],
    ['密码登录', { logs: { 70: 'Accepted password for amos from 203.0.113.5 port 50000 ssh2' } }, {}, RESET, /取不到这次 SSH 登录的公钥指纹/],
    ['日志是别人的', { logs: { 70: accepted('bob', FP_AMOS) } }, {}, RESET, /取不到这次 SSH 登录的公钥指纹/],
    ['伪造 SSH_USER_AUTH、SSH_CONNECTION，其实不是 SSH', { procs: CONSOLE_CHAIN }, { SSH_USER_AUTH: '/tmp/x', SSH_CONNECTION: '1.2.3.4 5 6.7.8.9 22' }, RESET, /不是 SSH 登录、也不是控制台 root（登录身份 amos，终端 pts\/0）/],
    ['--operator 填别人', {}, {}, ['reset-2fa', 'x@example.test', '--operator', 'Bob', '--reason', 'r', '--confirm'], /--operator 和允许名单里 amos 的姓名不一致/],
    ['没 --operator', {}, {}, ['reset-2fa', 'x@example.test', '--reason', 'r', '--confirm'], /--operator 必填/],
    ['没 --reason', {}, {}, ['reset-2fa', 'x@example.test', '--operator', 'Amos', '--confirm'], /--reason 必填/],
    ['名单别人能写', { ownerOk: false }, {}, RESET, /允许名单 .* 要属于 root、别人不能写/],
    ['没有名单', { operators: null }, {}, RESET, /没有允许名单/],
    ['名单有坏行', { operators: `amos Amos ${FP_AMOS}\nbob Bob\n` }, {}, RESET, /第 2 行格式不对/],
    ['旧格式名单', { operators: 'amos = Amos\n' }, {}, RESET, /第 1 行格式不对/],
  ];
  for (const [why, o, env, args, re] of cases) {
    const d = fakeDocker();
    const r = crm(args, sys(o), d, env);
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, re, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    assert.equal(d.execIn()[0].command, 'reset-2fa', why);
  }
});

test('AC-14-65 控制台 root：loginuid 0 + 真控制台终端（tty1 / 串口 / hvc）+ 祖先没有 sshd → 不过名单，path=console-root；systemd-run --pty、setsid、SSH 进来的 root、伪造 SUDO_USER 都不算', () => {
  for (const [tty, name] of [[TTY1, 'tty1'], [TTYS0, 'ttyS0'], [HVC0, 'hvc0']]) {
    const d = fakeDocker();
    const r = crm(RESET, sys({ luid: '0', tty, procs: CONSOLE_CHAIN, logs: {}, operators: null }), d);
    assert.equal(r.status, 0, `${name}：${r.stdout}`);
    assert.match(r.stdout, /控制台 root/);
    assert.deepEqual(d.execIn()[0].identity, { path: 'console-root', loginUser: 'root', loginUid: '0', sudoUser: '无', tty: name, sshKeyFingerprint: '无', loginuidLocked: 'yes' });
  }
  const refused = [
    // systemd-run --pty：PID 1 起的进程没有 loginuid，终端是 pts
    ['systemd-run --pty', { luid: UNSET, tty: PTS0 + 1, procs: [[100, 1, 'crm']], logs: {} }, {}, /取不到登录身份（loginuid 没设/],
    ['setsid（没有控制终端）', { luid: '0', tty: 0, procs: CONSOLE_CHAIN, logs: {} }, {}, /不是 SSH 登录、也不是控制台 root（登录身份 root，终端 无）/],
    ['root 在控制台但是 pts（tmux）', { luid: '0', tty: PTS0, procs: CONSOLE_CHAIN, logs: {} }, {}, /终端 pts\/0/],
    ['root 从 SSH 进来（控制终端被换成 tty1 也不算）', { luid: '0', tty: TTY1, logs: { 70: accepted('root', FP_BOB) } }, {}, /登录名 root 不在允许名单里/],
    ['控制台 root 但伪造 SUDO_USER', { luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {} }, { SUDO_USER: 'amos' }, /SUDO_USER=amos 和登录身份 root 不一致/],
    // PR #8 运维安全复审 🟡1：systemd-run 拉起、自己写 loginuid=0、openvt 开真虚拟终端——祖先里没有 login，不算控制台
    ['systemd-run + 自己写 loginuid + openvt', { luid: '0', tty: TTY1, procs: [[100, 90, 'crm'], [90, 1, 'openvt']], logs: {} }, {}, /不是 SSH 登录、也不是控制台 root（登录身份 root，终端 tty1）/],
  ];
  for (const [why, o, env, re] of refused) {
    const d = fakeDocker();
    const r = crm(RESET, sys(o), d, env);
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.match(r.stdout, re, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
  }
});

test('AC-14-65 控制台 root、loginuid 没锁定（默认不开 --harden-loginuid）：照 PR #8 放行，屏幕和传进容器的身份都写明"未锁定，仅记录"（PR #10 运维安全审查 🔴1）', () => {
  const d = fakeDocker();
  const r = crm(RESET, sys({ luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {}, operators: null, locked: false }), d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /loginuid 未锁定，仅记录/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/reset-2fa']);
  assert.deepEqual(d.execIn()[0].identity, { path: 'console-root', loginUser: 'root', loginUid: '0', sudoUser: '无', tty: 'tty1', sshKeyFingerprint: '无', loginuidLocked: 'no' });
  const w = crm(['whoami'], sys({ luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {}, operators: null, locked: false }), fakeDocker());
  assert.match(w.stdout, /路径：控制台 root，loginuid 未锁定，仅记录/);
});

test('install 默认不动整台机器的内核审计设置；--harden-loginuid 才装 auditd（先 apt-get update）、写规则；不认识的选项拒绝（PR #10 运维安全审查 🔴1）', () => {
  const home = tmp('crm-home-');
  const d = fakeDocker();
  let r = run(['install', '--dry-run'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /没动内核审计设置（loginuid 加固默认不开/);
  for (const l of r.stdout.split('\n').filter((x) => x.startsWith('[演练]'))) assert.doesNotMatch(l, /auditd|augenrules|audit\/rules|apt-get/, l);
  r = run(['install', '--dry-run', '--harden-loginuid'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /测试安装：不改内核审计设置/);
  const bogusHome = tmp('crm-home-');
  r = run(['install', '--dry-run', '--bogus'], { CRM_HOME: bogusHome, CRM_SYSTEMD_DIR: bogusHome, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 2);
  assert.match(r.stdout, /不认识的选项 --bogus/);
  assert.doesNotMatch(r.stdout, /^\[演练\]/m, '不认识的选项：一步都不演练');
  assert.deepEqual(readdirSync(bogusHome), []);
  // 加固函数本身（演练）：没有 auditctl 时先 apt-get update 再装 auditd，再写规则
  const h = spawnSync('bash', ['-c', 'source "$1"; DRY=1; harden_loginuid', '_', CRM], { env: { ...process.env, PATH: pathWithout() }, encoding: 'utf8' });
  const steps = h.stdout.split('\n').filter((l) => l.startsWith('[演练]'));
  assert.deepEqual(steps.slice(0, 2), ['[演练] apt-get update', '[演练] apt-get install -y auditd'], h.stdout + h.stderr);
  assert.match(h.stdout, /10-crm-loginuid\.rules/);
});

test('reset-2fa：不是 root → 退出码 2；没加 --confirm → 只说明后果、不进容器；容器回错 → 显示原因、退出码 1；定时器不能执行', () => {
  let d = fakeDocker();
  assert.equal(crm(RESET, sys({ ruid: 1000 }), d).status, 2);
  assert.equal(d.calls(), '');
  d = fakeDocker();
  const r = crm(RESET.slice(0, -1), sys(), d);
  assert.equal(r.status, 2);
  assert.match(r.stdout, /确认就加 --confirm/);
  assert.equal(d.calls(), '');
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 404 \r\nContent-Type: application/json\r\n\r\n{"code":"NOT_FOUND","message":"没有这个员工"}' });
  const r2 = crm(RESET, sys(), d);
  assert.equal(r2.status, 1);
  assert.match(r2.stdout, /✗ 没有重置（404）：没有这个员工/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/reset-2fa'], '只发了这一次，没有重试、没有别的调用');
  d = fakeDocker();
  const timer = sys({ luid: UNSET, tty: 0, procs: [[100, 1, 'crm']], logs: {}, cgroup: '0::/system.slice/crm-nightly.service\n', nightly: 'abc' });
  const r3 = crm(RESET, timer, d, { INVOCATION_ID: 'abc' });
  assert.equal(r3.status, 1);
  assert.match(r3.stdout, /定时器不能执行 reset-2fa/);
  // 被拒只记一条"拒绝·服务器命令"审计，不发重置请求（PR #11 测试审查 🟡A）
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
});

test('真脚本不认任何测试用环境变量：CRM_TEST_*、CRM_PROC、CRM_OPERATORS、SUDO_USER、SSH_USER_AUTH 都伪造好也不会被放行（PR #8 运维安全 🔴2）', () => {
  const text = readFileSync(CRM, 'utf8');
  assert.doesNotMatch(text.replaceAll('CRM_TEST_ADMIN_TOKEN_SHA256', ''), /CRM_TEST_/);
  assert.doesNotMatch(text, /CRM_PROC|CRM_OPERATORS/);
  const code = text.split('\n').filter((l) => !/^\s*#/.test(l)).join('\n');
  assert.doesNotMatch(code, /SSH_USER_AUTH|SSH_CONNECTION|SSH_CLIENT|logname/, '这些都能伪造，代码里不能读');
  // 按旧脚本的开关摆好一套"控制台 root + 名单里有人"的假身份，直接执行真脚本
  const dir = tmp('crm-spoof-');
  for (const [pid, environ] of [['100', `SSH_USER_AUTH=${dir}/auth\0`], ['self', '']]) {
    mkdirSync(join(dir, 'proc', pid), { recursive: true });
    writeFileSync(join(dir, 'proc', pid, 'loginuid'), '0');
    writeFileSync(join(dir, 'proc', pid, 'stat'), `${pid} (bash) S 1 1 1 ${TTY1} -1 0\n`);
    writeFileSync(join(dir, 'proc', pid, 'environ'), environ);
    writeFileSync(join(dir, 'proc', pid, 'cgroup'), '0::/system.slice/crm-nightly.service\n');
  }
  writeFileSync(join(dir, 'operators'), `root Amos ${FP_AMOS}\namos = Amos\nroot = Amos\n`);
  writeFileSync(join(dir, 'auth'), 'publickey ssh-ed25519 AAAA\n');
  const spoof = {
    CRM_TEST_UID: '0', CRM_TEST_TTY: '1', CRM_TEST_PID: '100', CRM_TEST_LOGNAME: 'amos', CRM_TEST_OWNER_UID: String(process.getuid()), CRM_TEST_NOW: '0',
    CRM_TEST_NIGHTLY_INVOCATION: 'abc', INVOCATION_ID: 'abc', CRM_PROC: join(dir, 'proc'), CRM_OPERATORS: join(dir, 'operators'),
    SUDO_USER: 'amos', SSH_USER_AUTH: join(dir, 'auth'), SSH_CONNECTION: '',
  };
  const d = fakeDocker();
  const r = spawnSync(CRM, RESET, { env: { ...process.env, ...spoof, PATH: `${d.bin}:${process.env.PATH}` }, encoding: 'utf8' });
  assert.notEqual(r.status, 0, r.stdout);
  assert.ok(!resetCalls(d).includes('/internal/ops/reset-2fa'), r.stdout);
  if (process.getuid() !== 0) assert.match(r.stdout, /要用 root 运行/);
  else assert.doesNotMatch(r.stdout, /控制台 root|允许名单 .*crm-spoof/, '不能读假的 /proc、假的名单');
  // whoami 显示的是这个进程真正的 loginuid 和终端，不是假 /proc 里的 0 和 tty1；SUDO_USER 只记录
  const w = spawnSync(CRM, ['whoami'], { env: { ...process.env, ...spoof, PATH: `${d.bin}:${process.env.PATH}` }, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  assert.equal(w.status, 0, w.stderr);
  let real = UNSET;
  try {
    real = readFileSync('/proc/self/loginuid', 'utf8').trim();
  } catch {}
  assert.match(w.stdout, new RegExp(`loginuid=${real}；SUDO_USER=amos，只记录、不采信`));
  assert.match(w.stdout, /^终端：无$/m);
  assert.doesNotMatch(w.stdout, /路径：(定时器|控制台 root)/);
});

test('允许名单里的指纹格式和真 ssh-keygen 算出来的一致（CI 上必须有 ssh-keygen，没有就失败，不跳过）', (t) => {
  if (spawnSync('sh', ['-c', 'command -v ssh-keygen'], { encoding: 'utf8' }).status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 ssh-keygen：这条测试不能跳过');
    t.skip('本机没有 ssh-keygen（CI 上会跑）');
    return;
  }
  const key = join(tmp('crm-key-'), 'k');
  execFileSync('ssh-keygen', ['-q', '-t', 'ed25519', '-N', '', '-f', key]);
  const fp = execFileSync('ssh-keygen', ['-lf', `${key}.pub`], { encoding: 'utf8' }).split(' ')[1];
  assert.match(fp, /^SHA256:[A-Za-z0-9+/]{43}$/);
  const d = fakeDocker();
  const r = crm(RESET, sys({ operators: `amos Amos ${fp}\n`, logs: { 70: accepted('amos', fp) } }), d);
  assert.equal(r.status, 0, r.stdout);
  assert.equal(d.execIn()[0].identity.sshKeyFingerprint, fp);
});

test('whoami：定时器路径要 loginuid 没设、cgroup 是系统级 crm-nightly.service、INVOCATION_ID 和 systemd 记的一致；SSH 登录显示名单核对结果', () => {
  const check = (o, inv) => crm(['whoami'], sys({ luid: UNSET, tty: 0, procs: [[100, 1, 'crm']], logs: {}, nightly: 'abc', ...o }), fakeDocker(), { INVOCATION_ID: inv }).stdout;
  assert.match(check({ cgroup: '0::/system.slice/crm-nightly.service\n' }, 'abc'), /路径：定时器/);
  assert.doesNotMatch(check({ cgroup: '0::/user.slice/user-1000.slice/user@1000.service/app.slice/crm-nightly.service\n' }, 'abc'), /路径：定时器/);
  assert.doesNotMatch(check({ cgroup: '0::/system.slice/crm-nightly.service\n' }, 'xyz'), /路径：定时器/);
  assert.doesNotMatch(check({ cgroup: '0::/system.slice/crm-nightly.service\n' }, ''), /路径：定时器/);
  assert.doesNotMatch(check({ cgroup: '0::/system.slice/crm-nightly.service\n', luid: '1000' }, 'abc'), /路径：定时器/, '有 loginuid 的是人');
  const out = crm(['whoami'], sys(), fakeDocker(), { SUDO_USER: 'amos' }).stdout;
  assert.match(out, /登录身份：amos（loginuid=1000；SUDO_USER=amos/);
  assert.match(out, /终端：pts\/0/);
  assert.match(out, new RegExp(`SSH 公钥指纹：${FP_AMOS}`));
  assert.match(out, /路径：SSH 公钥登录/);
  assert.match(out, /允许名单：Amos/);
  assert.match(crm(['whoami'], sys({ logs: { 70: accepted('amos', FP_BOB) } }), fakeDocker()).stdout, /允许名单：没对上/);
  assert.match(crm(['whoami'], sys({ luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {} }), fakeDocker()).stdout, /路径：控制台 root/);
});

test('终端设备号 → 名字：虚拟终端、串口、hvc、/dev/console 算控制台，pts 和没有终端不算', () => {
  const out = spawnSync('bash', ['-c', 'source "$1"; for n in 1025 1088 58624 1281 34816 34817 35072 0 ""; do t=$(tty_name "$n"); if is_console_tty "$t"; then c=Y; else c=N; fi; echo "$t $c"; done', '_', CRM], { encoding: 'utf8' });
  assert.equal(out.status, 0, out.stderr);
  assert.deepEqual(out.stdout.trim().split('\n'), ['tty1 Y', 'ttyS0 Y', 'hvc0 Y', 'console Y', 'pts/0 N', 'pts/1 N', 'pts/256 N', '无 N', '无 N']);
});

// ---------- crm admin-ip（prod-blockers#1：生产后台 IP 白名单的第一行从服务器上写）----------
const IP_ROWS = (rows) => httpJson(200, { rows });
test('admin-ip：add 执行人核对后进容器写一行、打印现在的白名单；list 只读；remove 最后一行没 --allow-empty 时照 crm-app 的 409 提示、带了才传 allowEmpty', () => {
  let d = fakeDocker('', resolved(), { exec: IP_ROWS([{ cidr: '203.0.113.7', note: 'Amos 办公室', createdAt: '2026-12-23T10:00' }]) });
  const r = crm(['admin-ip', 'add', '203.0.113.7', '--note', 'Amos 办公室', '--operator', 'Amos'], sys(), d, { SUDO_USER: 'amos' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(resetCalls(d), ['/internal/ops/admin-ip']);
  const body = d.execIn()[0];
  assert.deepEqual([body.action, body.cidr, body.note, body.allowEmpty, body.operator, body.identity.loginUser], ['add', '203.0.113.7', 'Amos 办公室', false, 'Amos', 'amos']);
  assert.match(r.stdout, /✓ 已加 203\.0\.113\.7（审计「后台 IP 白名单·添加」）/);
  assert.match(r.stdout, /203\.0\.113\.7  Amos 办公室（2026-12-23T10:00 加）/);
  assert.match(r.stdout, /合计 1 行/);
  d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const l = crm(['admin-ip', 'list'], sys(), d);
  assert.equal(l.status, 0, l.stdout + l.stderr);
  assert.equal(d.execIn()[0].action, 'list');
  assert.match(l.stdout, /白名单是空的：生产后台一律拒绝登录/);
  d = fakeDocker('', resolved(), { exec: httpJson(409, { code: 'LAST_ROW', message: '这是白名单的最后一行：删完生产后台谁都登不进（测试环境空表不限制）。确实要删就加 --allow-empty 再执行一次' }) });
  const last = crm(['admin-ip', 'remove', '203.0.113.7', '--operator', 'Amos'], sys(), d);
  assert.equal(last.status, 1);
  assert.match(last.stdout, /✗ 没有改（409）：这是白名单的最后一行.*--allow-empty/);
  assert.equal(d.execIn()[0].allowEmpty, false);
  d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const gone = crm(['admin-ip', 'remove', '203.0.113.7', '--operator', 'Amos', '--allow-empty'], sys(), d);
  assert.equal(gone.status, 0, gone.stdout);
  assert.equal(d.execIn()[0].allowEmpty, true);
  assert.match(gone.stdout, /✓ 已删 203\.0\.113\.7/);
});

test('admin-ip 拒绝：用法错（缺子命令、缺地址、多参数、--note 用在 remove 上、--allow-empty 用在 add 上）退出 2 不进容器；不是 root 退出 2；不在允许名单 → 只记"拒绝"、不写；crm-app 拒掉全放开 → 退出 1、照它的原因说', () => {
  for (const args of [['admin-ip'], ['admin-ip', 'add'], ['admin-ip', 'add', '--operator', 'Amos'], ['admin-ip', 'list', 'x'], ['admin-ip', 'remove', '1.2.3.4', '--note', 'x', '--operator', 'Amos'],
    ['admin-ip', 'add', '1.2.3.4', '--allow-empty', '--operator', 'Amos'], ['admin-ip', 'add', '1.2.3.4', '--operator', 'Amos', '--confirm'], ['admin-ip', 'flush']]) {
    const d = fakeDocker();
    const r = crm(args, sys(), d);
    assert.equal(r.status, 2, args.join(' ') + r.stdout);
    assert.equal(d.calls(), '', `${args.join(' ')}：不进容器`);
  }
  let d = fakeDocker();
  const nr = crm(['admin-ip', 'list'], sys({ ruid: 1000 }), d);
  assert.equal(nr.status, 2);
  assert.equal(d.calls(), '', '不是 root：不进容器');
  d = fakeDocker();
  const bad = crm(['admin-ip', 'add', '203.0.113.7', '--operator', 'Amos'], sys({ logs: { 70: accepted('amos', FP_BOB) } }), d);
  assert.equal(bad.status, 1);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], '不在允许名单：只记拒绝，不调 admin-ip');
  d = fakeDocker('', resolved(), { exec: httpJson(400, { code: 'TOO_BROAD', message: '0.0.0.0/0 太宽：等于不设白名单' }) });
  const wide = crm(['admin-ip', 'add', '0.0.0.0/0', '--operator', 'Amos'], sys(), d);
  assert.equal(wide.status, 1);
  assert.match(wide.stdout, /✗ 没有改（400）：0\.0\.0\.0\/0 太宽/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/admin-ip'], '只调了这一次（拒绝审计由 crm-app 记）');
});

// ---------- crm admin-init（首位超管）、crm nightly --from-timer ----------
const ADMIN_INIT = ['admin-init', '--email', 'amos@company.example', '--name', 'Amos', '--operator', 'Amos', '--confirm'];
const BOOT_OK = 'HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n{"staffId":1,"link":"http://127.0.0.1:8081/admin/invite#abc","expiresAt":"2026-12-13 10:00"}';

test('admin-init：执行人核对同 reset-2fa；通过后进容器建首位超管、打印一次性链接；缺参数、没 --confirm、不在名单都不进容器', () => {
  let d = fakeDocker('', resolved(), { exec: BOOT_OK });
  const r = crm(ADMIN_INIT, sys(), d, { SUDO_USER: 'amos' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(resetCalls(d), ['/internal/ops/bootstrap-admin']);
  const body = d.execIn()[0];
  assert.equal(body.email, 'amos@company.example');
  assert.equal(body.operator, 'Amos');
  assert.equal(body.identity.loginUser, 'amos');
  assert.match(r.stdout, /http:\/\/127\.0\.0\.1:8081\/admin\/invite#abc/);
  assert.match(r.stdout, /2026-12-13 10:00（服务器时间）前有效、只能用一次，谁先用它设密码、绑 2FA，谁就成为超管/);
  assert.match(r.stdout, /别复制给任何人或 AI；要截图先遮住整条链接/);
  assert.match(r.stdout, /sudo systemctl disable --now crm-deploy\.timer && sudo systemctl stop crm-deploy\.service && sudo bash -c 'cd \/opt\/crm && docker compose -p crm stop crm-app web'/);
  d = fakeDocker();
  assert.equal(crm(['admin-init', '--email', 'a@b.c'], sys(), d).status, 2);
  assert.equal(d.calls(), '', '缺参数：不进容器');
  d = fakeDocker();
  assert.equal(crm(ADMIN_INIT.slice(0, -1), sys(), d).status, 2);
  assert.equal(d.calls(), '', '没 --confirm：不进容器');
  d = fakeDocker();
  const bad = crm(ADMIN_INIT, sys({ logs: { 70: accepted('amos', FP_BOB) } }), d);
  assert.equal(bad.status, 1);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 409 \r\nContent-Type: application/json\r\n\r\n{"code":"SUPER_ADMIN_EXISTS","message":"已经有在职超管"}' });
  const exists = crm(ADMIN_INIT, sys(), d);
  assert.equal(exists.status, 1);
  assert.match(exists.stdout, /✗ 没有建（409）：已经有在职超管/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/bootstrap-admin'], '只调了这一次');
  // 你还没激活过却看到"已有在职超管"：说明链接被别人用掉了，告诉 Amos 怎么停 crm（先停 crm-deploy.timer，PR #11 运维安全复审 🟡B）
  assert.match(exists.stdout, /你还没激活过却看到这条，说明链接已被别人用掉：按下面的办法停 crm，再找研发/);
  assert.match(exists.stdout, /sudo systemctl disable --now crm-deploy\.timer && sudo systemctl stop crm-deploy\.service && sudo bash -c 'cd \/opt\/crm && docker compose -p crm stop crm-app web'/);
  assert.match(exists.stdout, /撤销：sudo systemctl enable --now crm-deploy\.timer/);
  // 别的错误不说这句
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 409 \r\nContent-Type: application/json\r\n\r\n{"code":"EMAIL_EXISTS","message":"这个邮箱已经有员工"}' });
  const taken = crm(ADMIN_INIT, sys(), d);
  assert.equal(taken.status, 1);
  assert.deepEqual(resetCalls(d), ['/internal/ops/bootstrap-admin']);
  assert.doesNotMatch(taken.stdout, /链接已被别人用掉/);
});

test('nightly --from-timer：只认系统级 crm-nightly.service 拉起的（loginuid 没设、cgroup、INVOCATION_ID 对得上），进容器拉起任务链；人手动执行、带别的参数一律拒绝', () => {
  const timer = (o = {}) => sys({ luid: UNSET, tty: 0, procs: [[100, 1, 'crm']], logs: {}, cgroup: '0::/system.slice/crm-nightly.service\n', nightly: 'abc', ...o });
  let d = fakeDocker();
  const r = crm(['nightly', '--from-timer'], timer(), d, { INVOCATION_ID: 'abc' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(resetCalls(d), ['/internal/ops/nightly']);
  assert.deepEqual(d.execIn()[0].identity, { path: 'timer', invocationId: 'abc' });
  // 人在 SSH 里执行（哪怕是名单里的人）、INVOCATION_ID 对不上：拒绝并记审计
  for (const [why, fake, env] of [['SSH 登录的人', sys(), { SUDO_USER: 'amos' }], ['INVOCATION_ID 对不上', timer(), { INVOCATION_ID: 'xyz' }]]) {
    d = fakeDocker();
    const x = crm(['nightly', '--from-timer'], fake, d, env);
    assert.equal(x.status, 1, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
  }
  for (const args of [['nightly'], ['nightly', '--from-timer', '--from', '2026-12-01'], ['nightly', 'rerun']]) {
    d = fakeDocker();
    assert.equal(crm(args, timer(), d, { INVOCATION_ID: 'abc' }).status, 2, args.join(' '));
    assert.equal(d.calls(), '');
  }
});

const STATUS_BODY = {
  serverDay: '2026-12-20', running: false,
  steps: [
    { step: 1, name: '整天补拉、算完', status: 'DONE', attempt: 1, startedUtc: '2026-12-20T22:20:00', endedUtc: '2026-12-20T22:21:00', detail: '整天补拉完成、D 日没有待算' },
    { step: 2, name: '日结', status: 'DONE', attempt: 1, detail: '新出日结单 3 张，迟到成交 0 笔' },
    { step: 3, name: '对账', status: 'FAILED', attempt: 1, error: 'java.lang.IllegalStateException: 对账方连不上' },
    { step: 4, name: '业绩日快照', status: null, attempt: 0 },
    { step: 5, name: '核对', status: null, attempt: 0 },
  ],
};
const okJson = (o) => `HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n${JSON.stringify(o)}`;

test('nightly status（13.9）：root 进容器查那一天每一步的状态，按步打一行（失败原因、次数）；不是 root、日期不对、缺日期 → 退出码 2、不进容器', () => {
  let d = fakeDocker('', resolved(), { exec: okJson(STATUS_BODY) });
  const r = crm(['nightly', 'status', '2026-12-20'], sys(), d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(resetCalls(d), ['/internal/ops/nightly/status']);
  assert.deepEqual(d.execIn()[0], { day: '2026-12-20' });
  assert.match(r.stdout, /服务器日 2026-12-20：这会儿没有在跑/);
  assert.match(r.stdout, /^ {2}2\. 日结：完成，做过 1 次｜新出日结单 3 张，迟到成交 0 笔$/m);
  assert.match(r.stdout, /^ {2}3\. 对账：失败，做过 1 次｜失败原因：java\.lang\.IllegalStateException: 对账方连不上$/m);
  assert.match(r.stdout, /^ {2}4\. 业绩日快照：未开始$/m);
  for (const [why, args, o] of [['不是 root', ['nightly', 'status', '2026-12-20'], { ruid: 1000 }], ['日期不对', ['nightly', 'status', '20261220'], {}], ['缺日期', ['nightly', 'status'], {}]]) {
    d = fakeDocker();
    const x = crm(args, sys(o), d);
    assert.equal(x.status, 2, why);
    assert.equal(d.calls(), '', why);
  }
});

const RERUN = ['nightly', 'rerun', '2026-12-20', '--from', '3', '--operator', 'Amos'];
test('nightly rerun（13.9）：执行人核对同 reset-2fa，通过后进容器从第 N 步重跑，带登录身份，打出重跑后的状态；容器回 409 → 显示原因、退出码 1', () => {
  const after = { ...STATUS_BODY, steps: STATUS_BODY.steps.map((s) => (s.step === 3 ? { ...s, status: 'PENDING', error: null, operator: '服务器命令·Amos' } : s)) };
  let d = fakeDocker('', resolved(), { exec: okJson(after) });
  const r = crm(RERUN, sys(), d, { SUDO_USER: 'amos' });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(resetCalls(d), ['/internal/ops/nightly/rerun']);
  const [body] = d.execIn();
  assert.deepEqual([body.day, body.from, body.operator], ['2026-12-20', 3, 'Amos']);
  assert.deepEqual(body.identity, { path: 'ssh-key', loginUser: 'amos', loginUid: '1000', sudoUser: 'amos', tty: 'pts/0', sshKeyFingerprint: FP_AMOS, loginuidLocked: 'yes' });
  assert.match(r.stdout, /✓ 已从第 3 步重跑 2026-12-20/);
  assert.match(r.stdout, /3\. 对账：等着跑（重跑）.*｜重跑人：服务器命令·Amos/);
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 409 \r\nContent-Type: application/json\r\n\r\n{"code":"NIGHTLY_RUNNING","message":"2026-12-20 的链正在跑"}' });
  const busy = crm(RERUN, sys(), d);
  assert.equal(busy.status, 1);
  assert.match(busy.stdout, /✗ 没有重跑（409）：2026-12-20 的链正在跑/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/nightly/rerun'], '只发了这一次');
});

test('nightly rerun 拒绝：没 --operator、--operator 不对、不在名单、定时器、--from 0 / 6 / 没填、日期不对 → 退出码 1，记"拒绝·服务器命令"，不重跑；不是 root、缺日期 → 退出码 2、不进容器', () => {
  const timer = sys({ luid: UNSET, tty: 0, procs: [[100, 1, 'crm']], logs: {}, cgroup: '0::/system.slice/crm-nightly.service\n', nightly: 'abc' });
  const cases = [
    ['没 --operator', sys(), {}, ['nightly', 'rerun', '2026-12-20', '--from', '3'], /--operator 必填/],
    ['--operator 填别人', sys(), {}, ['nightly', 'rerun', '2026-12-20', '--from', '3', '--operator', 'Bob'], /--operator 和允许名单里 amos 的姓名不一致/],
    ['bob 不在名单', sys({ luid: '1001', logs: { 70: accepted('bob', FP_BOB) } }), {}, RERUN, /登录名 bob 不在允许名单里/],
    ['定时器', timer, { INVOCATION_ID: 'abc' }, RERUN, /定时器不能执行 nightly rerun/],
    ['--from 0', sys(), {}, ['nightly', 'rerun', '2026-12-20', '--from', '0', '--operator', 'Amos'], /--from 只能是 1～5/],
    ['--from 6', sys(), {}, ['nightly', 'rerun', '2026-12-20', '--from', '6', '--operator', 'Amos'], /--from 只能是 1～5/],
    ['没 --from', sys(), {}, ['nightly', 'rerun', '2026-12-20', '--operator', 'Amos'], /--from 只能是 1～5/],
    ['日期不对', sys(), {}, ['nightly', 'rerun', '2026/12/20', '--from', '3', '--operator', 'Amos'], /日期要写成 2026-12-21 这样/],
  ];
  for (const [why, fake, env, args, re] of cases) {
    const d = fakeDocker();
    const r = crm(args, fake, d, env);
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, re, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    assert.equal(d.execIn()[0].command, 'nightly rerun', why);
  }
  for (const [why, args, o] of [['不是 root', RERUN, { ruid: 1000 }], ['缺日期', ['nightly', 'rerun', '--from', '3', '--operator', 'Amos'], {}]]) {
    const d = fakeDocker();
    const r = crm(args, sys(o), d);
    assert.equal(r.status, 2, why);
    assert.equal(d.calls(), '', why);
  }
});

// ---------- 第 2a 步：测试服域名、对公网开 80 / 443 ----------
const PUB = { CRM_WEB_PUBLIC: '1', CRM_DOMAIN: 'crm.quickcome.online' };
function publicHome(values = {}) {
  const home = homeWithEnv({ ...PUB, ...values });
  writeFileSync(join(home, 'compose.public.yml'), 'services: {}\n');
  return home;
}

test('update·CRM_WEB_PUBLIC=1：叠上 compose.public.yml；CRM_ADMIN_URL 没填时用 https://<域名>/admin，填了就不动；没开时照旧只用 compose.yml', () => {
  const d = fakeDocker('crm-crm-app-1 crm\n');
  const r = update(publicHome(), d);
  assert.equal(r.status, 0, r.stdout);
  const calls = d.calls().split('\n').filter((l) => l.startsWith('compose'));
  assert.equal(calls.length, 3);
  for (const c of calls) assert.match(c, /^compose -p crm -f .*\/compose\.yml -f .*\/compose\.public\.yml --env-file .*\/\.env /);
  assert.match(d.configCalls(), /-f .*\/compose\.public\.yml/, '核对 profile 和内存也要按叠加后的配置');
  assert.deepEqual([...new Set(d.adminUrl().split('\n').filter(Boolean))], ['https://crm.quickcome.online/admin']);
  assert.match(r.stdout, /还没有 crm\.quickcome\.online 的证书/);
  // 对公网开时会话 Cookie 一律带 Secure，.env 里写 false 也不采用（PR #10 运维安全审查 🟡⑥）
  assert.deepEqual(d.cookieSecure(), ['true']);
  const d2 = fakeDocker('crm-crm-app-1 crm\n');
  const r2 = update(publicHome({ CRM_ADMIN_URL: 'https://other.example/admin', CRM_COOKIE_SECURE: 'false' }), d2);
  assert.equal(d2.adminUrl().trim().split('\n').filter(Boolean).length, 0, '.env 里填了就不由脚本另设');
  assert.deepEqual(d2.cookieSecure(), ['true']);
  assert.match(r2.stdout, /CRM_COOKIE_SECURE=false，对公网开时不采用/);
  const d3 = fakeDocker('crm-crm-app-1 crm\n');
  update(homeWithEnv({}), d3);
  assert.doesNotMatch(d3.calls(), /compose\.public\.yml/);
  assert.deepEqual(d3.cookieSecure(), [], '没对公网开时不由脚本设');
});

test('update·CRM_WEB_PUBLIC=1：解析后 crm-app 的 CRM_COOKIE_SECURE 不是 true（例如别的 compose 文件写死了 false）→ 拒绝（退出码 2），不碰容器（PR #10 运维安全复审 🟢）', () => {
  for (const v of ['false', '', null]) {
    const cfg = JSON.parse(resolved());
    if (v === null) delete cfg.services['crm-app'].environment.CRM_COOKIE_SECURE;
    else cfg.services['crm-app'].environment.CRM_COOKIE_SECURE = v;
    const d = fakeDocker('crm-crm-app-1 crm\n', JSON.stringify(cfg));
    const r = update(publicHome(), d);
    assert.equal(r.status, 2, `${v}: ${r.stdout}`);
    assert.match(r.stdout, /对公网开时 crm-app 的 CRM_COOKIE_SECURE 必须是 true/);
    onlyPs(d, String(v));
  }
  // 没对公网开时不要求（测试服经 SSH 隧道走 http）
  const d = fakeDocker('crm-crm-app-1 crm\n', JSON.stringify({ ...JSON.parse(resolved()) }));
  assert.equal(update(homeWithEnv({}), d).status, 0);
});

test('update·CRM_WEB_PUBLIC=1：域名不合法、没有 compose.public.yml → 拒绝（退出码 2），不碰容器', () => {
  for (const dom of ['', 'crm', 'CRM.quickcome.online', 'crm..quickcome.online', '-crm.quickcome.online', 'crm.quickcome.online;id']) {
    const d = fakeDocker('crm-crm-app-1 crm\n');
    const r = update(publicHome({ CRM_DOMAIN: dom }), d);
    assert.equal(r.status, 2, dom);
    assert.match(r.stdout, /CRM_DOMAIN.*不是合法的域名/, dom);
    assert.equal(d.calls(), '', dom);
  }
  const d = fakeDocker('crm-crm-app-1 crm\n');
  const r = update(homeWithEnv(PUB), d);
  assert.equal(r.status, 2);
  assert.match(r.stdout, /没有 .*compose\.public\.yml，先重跑 crm install/);
  assert.equal(d.calls(), '');
});

test('update·CRM_WEB_PUBLIC=1：宿主机 80 / 443 被别的容器或进程占着 → 拒绝并说是谁，不替别人停（Amos 2026-12-10）；crm 自己的 web、docker-proxy 不算', () => {
  const cases = [
    ['别的项目的容器发布了 443', 'old-proxy|other|0.0.0.0:443->443/tcp, [::]:443->443/tcp\n', {}, /容器 old-proxy/],
    ['没有 compose 标签的容器发布了 80', 'caddy||0.0.0.0:80->80/tcp\n', {}, /容器 caddy/],
    ['宿主机 Nginx 在听 80', '', { 80: 'LISTEN 0 511 0.0.0.0:80 0.0.0.0:* users:(("nginx",pid=812,fd=6))\n' }, /端口 80 进程 users:\(\("nginx",pid=812/],
    ['宿主机 Caddy 在听 443', '', { 443: 'LISTEN 0 4096 *:443 *:* users:(("caddy",pid=90,fd=7))\n' }, /端口 443 进程 users:\(\("caddy"/],
  ];
  for (const [name, ps, ss, want] of cases) {
    const d = fakeDocker(ps, resolved(), { ss });
    const r = update(publicHome(), d);
    assert.equal(r.status, 2, name + r.stdout);
    assert.match(r.stdout, /告警：不启动：宿主机的 80 \/ 443 被别的程序占着/, name);
    assert.match(r.stdout, want, name);
    onlyPs(d, name);
    assert.doesNotMatch(d.calls(), /\b(stop|kill|rm)\b/, `${name}：不替别人停`);
  }
  // crm 自己的 web 已经发布了 80 / 443，Docker 替它开的 docker-proxy 在听：照常更新
  const d = fakeDocker('crm-web-1|crm|0.0.0.0:80->80/tcp, 0.0.0.0:443->443/tcp\n', resolved(), { ss: { 80: 'LISTEN 0 4096 0.0.0.0:80 0.0.0.0:* users:(("docker-proxy",pid=5,fd=4))\n' } });
  const r = update(publicHome(), d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(d.calls(), /^compose/m);
  // 没开公网时不查 80 / 443（本机、CI 的 Nginx 不影响）
  const d2 = fakeDocker('crm-crm-app-1 crm\n', resolved(), { ss: { 80: 'LISTEN 0 511 0.0.0.0:80 0.0.0.0:* users:(("nginx",pid=812,fd=6))\n' } });
  assert.equal(update(homeWithEnv({}), d2).status, 0);
});

test('update·CRM_WEB_PUBLIC=1：证书 14 天内到期 → 告警，换完镜像后让 crm-app 发安全类提醒邮件（PR #10 运维安全审查 🟡④）；还早 → 不告警、不发', () => {
  const ok = spawnSync('openssl', ['version'], { encoding: 'utf8' });
  assert.equal(ok.status, 0, 'CI 和开发机上要有 openssl');
  for (const [days, alerts] of [[3, true], [60, false]]) {
    const home = publicHome();
    mkdirSync(join(home, 'tls'));
    const g = spawnSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:P-256', '-nodes', '-days', String(days), '-subj', '/CN=crm.quickcome.online',
      '-keyout', join(home, 'tls', 'privkey.pem'), '-out', join(home, 'tls', 'fullchain.pem')], { encoding: 'utf8' });
    assert.equal(g.status, 0, g.stderr);
    const d = fakeDocker('crm-crm-app-1 crm\n');
    const r = update(home, d);
    assert.equal(r.status, 0, r.stdout);
    if (alerts) {
      assert.match(r.stdout, /告警：crm\.quickcome\.online 的证书 14 天内到期/);
      assert.deepEqual(resetCalls(d), ['/internal/ops/cert-expiry']);
      const [body] = d.execIn();
      assert.equal(body.domain, 'crm.quickcome.online');
      assert.match(body.notAfter, /^notAfter=/);
      assert.doesNotMatch(r.stdout, /提醒邮件没发出去/);
    } else {
      assert.doesNotMatch(r.stdout, /证书 14 天内到期|还没有.*证书/);
      assert.deepEqual(resetCalls(d), []);
    }
  }
});

test('reload-web：把 crm 这一张证书拷到 /opt/crm/tls（私钥 600），再让 web 重新生成配置、重读；没有证书 → 退出码 1；不是 root → 退出码 2', () => {
  const home = tmp('crm-home-');
  const le = tmp('crm-le-');
  // 不是 root：被拒，而且真的什么都没做（PR #10 测试复审 🟡3）——证书在也不拷、tls 目录没建出来、对 docker 没有任何调用
  writeFileSync(join(le, 'fullchain.pem'), 'CERT0\n');
  writeFileSync(join(le, 'privkey.pem'), 'KEY0\n');
  const d0 = fakeDocker();
  const no = asRoot(['reload-web'], { CRM_HOME: home, CRM_LE_LIVE: le, PATH: `${d0.bin}:${process.env.PATH}` }, 'return 1');
  assert.equal(no.status, 2);
  assert.match(no.stdout, /root/);
  assert.ok(!existsSync(join(home, 'tls')), '不是 root 却建了 tls 目录');
  assert.deepEqual(readdirSync(home), []);
  assert.equal(d0.calls(), '');
  rmSync(join(le, 'fullchain.pem'));
  rmSync(join(le, 'privkey.pem'));
  const d = fakeDocker();
  let r = asRoot(['reload-web'], { CRM_HOME: home, CRM_LE_LIVE: le, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /没有 .*fullchain\.pem（certbot 要用 --cert-name crm 申请）/);
  writeFileSync(join(le, 'fullchain.pem'), 'CERT\n');
  writeFileSync(join(le, 'privkey.pem'), 'KEY\n');
  r = asRoot(['reload-web'], { CRM_HOME: home, CRM_LE_LIVE: le, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(readFileSync(join(home, 'tls', 'privkey.pem'), 'utf8'), 'KEY\n');
  assert.equal(statSync(join(home, 'tls', 'privkey.pem')).mode & 0o777, 0o600);
  assert.equal(statSync(join(home, 'tls')).mode & 0o777, 0o700);
  assert.match(d.calls(), /^ps -q -f label=com\.docker\.compose\.project=crm -f label=com\.docker\.compose\.service=web$/m);
  assert.match(d.calls(), /^exec cid123 sh -c \/docker-entrypoint\.d\/50-crm-tls\.sh && nginx -t -q && nginx -s reload$/m);
});

test('真实 compose.yml + compose.public.yml 解析后：web 另听 0.0.0.0 的 80 / 443、原来的 127.0.0.1:8081 还在；只挂 ./tls 和 ./certbot，不挂 /etc/letsencrypt；内存核对照样通过', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    // CI 上必须有 docker compose：没有就失败，不跳过（PR #10 测试审查 🟡6）
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  // 照服务器上的样子：两份编排都在家目录里（compose.public.yml 的 ./certbot、./tls 解析到家目录下；crm-a-batch#3#8 起 check_resolved 只许挂家目录下的宿主机路径）
  const home = publicHome();
  for (const f of ['compose.yml', 'compose.public.yml']) writeFileSync(join(home, f), readFileSync(join(dirname(CRM), f)));
  // CRM_COOKIE_SECURE 解析成占位符，假 docker 再按 crm update 实际导出的值替换（核对"对公网开时必须是 true"走的是脚本自己导出的值）
  const cfg = spawnSync('docker', ['compose', '-p', 'crm', '-f', join(home, 'compose.yml'), '-f', join(home, 'compose.public.yml'), '--env-file', join(home, '.env'), 'config', '--format', 'json'], { encoding: 'utf8', env: { ...process.env, CRM_COOKIE_SECURE: COOKIE_PLACEHOLDER } });
  assert.equal(cfg.status, 0, cfg.stderr);
  const web = JSON.parse(cfg.stdout).services.web;
  const ports = web.ports.map((p) => `${p.host_ip}:${p.published}->${p.target}`).sort();
  assert.deepEqual(ports, ['0.0.0.0:443->443', '0.0.0.0:80->80', '127.0.0.1:8081->80']);
  assert.deepEqual(web.volumes.map((v) => [v.target, v.read_only]).sort(), [['/etc/nginx/crm-tls', true], ['/var/www/certbot', true]]);
  for (const v of web.volumes) assert.doesNotMatch(v.source, /letsencrypt/);
  assert.deepEqual(web.volumes.map((v) => v.source).sort(), [join(home, 'certbot'), join(home, 'tls')]);
  assert.equal(web.environment.CRM_DOMAIN, 'crm.quickcome.online');
  assert.equal(JSON.parse(cfg.stdout).services['crm-app'].environment.CRM_COOKIE_SECURE, COOKIE_PLACEHOLDER);
  const r = update(home, fakeDocker('crm-crm-app-1 crm\n', cfg.stdout));
  assert.equal(r.status, 0, r.stdout);
});

// 机器检查（PR #10 测试复审 🟡3：拒绝类用例没断言副作用，PR #10 审查后已写进做法，复审又出现 → C165 ③ 改成机器检查）：
// 本文件里每一处断言"被拒"（退出码不为 0：1、2、3、4…，或 notEqual 0、ok(status !== 0)），在它之后、下一处"被拒"之前，必须核对副作用（docker 调用记录、目录内容、文件在不在、
// 进容器的请求）。按每个被拒结果判断，不按整条用例：同一条用例里多处拒绝只核了一处也报（PR #11 测试审查 🟡A）。
// 断言可以跨行写（assert.equal( 换行 r.status, 2)），逗号后可以没空格；先去掉注释再找，注释里写了副作用关键词不算核对过（PR #11 测试复审 🟢1）。
const SIDE_EFFECT_CHECK = /onlyPs\(|\.calls\(\)|\.configCalls\(\)|\.execIn\(\)|resetCalls\(|readdirSync\(|existsSync\(/;
const REJECT = /assert\.(?:equal|strictEqual)\(\s*[^;]*?\.status\s*,\s*[1-9]|assert\.notEqual\(\s*[^;]*?\.status\s*,\s*0\b|assert\.ok\(\s*[^;]*?\.status\s*(?:!==?|>)\s*0\b/g;
/** 去掉 // 行注释和 /* *\/ 块注释（// 前面要是行首或空白，http:// 这类不算） */
export function stripComments(src) {
  return src.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|\s)\/\/.*$/gm, '$1');
}
export function rejectionsWithoutSideEffectCheck(src) {
  const out = [];
  const blocks = src
    .split(/\n(?=test\()/)
    .filter((b) => b.startsWith('test(') && !b.startsWith("test('机器检查") && !b.startsWith("test('反例：机器检查"))
    .map((b) => (b.includes('\n});') ? b.slice(0, b.indexOf('\n});') + 4) : b)) // 只取到这条用例的结尾，后面的函数、注释不算
    .map(stripComments);
  for (const b of blocks) {
    const hits = [...b.matchAll(REJECT)];
    hits.forEach((m, k) => {
      const seg = b.slice(m.index, k + 1 < hits.length ? hits[k + 1].index : b.length);
      if (!SIDE_EFFECT_CHECK.test(seg)) out.push(`${b.slice(6, 50)} … ${m[0].slice(0, 60)}`);
    });
  }
  return out;
}

test('机器检查：每一处断言"被拒"之后都核对了副作用', () => {
  assert.deepEqual(rejectionsWithoutSideEffectCheck(readFileSync(fileURLToPath(import.meta.url), 'utf8')), []);
});

test('反例：机器检查能认出只断言退出码的拒绝、退出码 1 的拒绝、多处拒绝只核了一处', () => {
  const src = [
    "test('a', () => {\n  const r = run(['x']);\n  assert.equal(r.status, 2);\n});",
    "test('b', () => {\n  const r = run(['x']);\n  assert.equal(r.status, 2);\n  onlyPs(d);\n});",
    "test('c', () => {\n  assert.notEqual(r.status, 0, r.stdout);\n});",
    "test('d', () => {\n  assert.equal(r.status, 0);\n});",
    "test('e', () => {\n  assert.equal(r.status, 1);\n});",
    "test('f', () => {\n  assert.equal(r1.status, 2);\n  assert.equal(r2.status, 2);\n  assert.equal(d.calls(), '');\n});",
    "test('g', () => {\n  assert.equal(r1.status, 2);\n  onlyPs(d1);\n  assert.equal(crm(['y']).status, 1);\n  assert.equal(d2.calls(), '');\n});",
  ].join('\n');
  const p = rejectionsWithoutSideEffectCheck(src);
  assert.deepEqual(p.map((x) => x[0]), ['a', 'c', 'e', 'f'], p.join('\n'));
  assert.match(p[3], /r1\.status/, 'f 里是第一处（r1）没核');
});

test('反例：机器检查认得出跨行、没空格、退出码 ≥ 3、ok(status !== 0) 的拒绝；副作用只写在注释里不算（PR #11 测试复审 🟢1）', () => {
  const src = [
    "test('h', () => {\n  assert.equal(\n    r.status, 2);\n});",
    "test('i', () => {\n  assert.equal(r.status,2);\n});",
    "test('j', () => {\n  assert.equal(r.status, 4, r.stdout);\n});",
    "test('k', () => {\n  assert.ok(r.status !== 0);\n});",
    "test('l', () => {\n  assert.equal(r.status, 2); // onlyPs(d) 以后再补\n});",
    "test('m', () => {\n  assert.equal(r.status, 3);\n  /* d.calls() */\n});",
    "test('n', () => {\n  assert.equal(\n    r.status, 2);\n  onlyPs(d); // 核了\n});",
    "test('o', () => {\n  assert.ok(r.status != 0);\n  assert.equal(d.calls(), '');\n});",
    "test('p', () => {\n  assert.equal(r.status, 0, 'http://x'); // 成功不算拒绝\n});",
  ].join('\n');
  const p = rejectionsWithoutSideEffectCheck(src);
  assert.deepEqual(p.map((x) => x[0]), ['h', 'i', 'j', 'k', 'l', 'm'], p.join('\n'));
  assert.equal(stripComments("a('http://x'); // b\n/* c */d"), "a('http://x'); \nd");
});

// 机器检查（crm-sim-restore-topup-review#1 🟡3，和 #251 审查 🟡2 同类第 2 次 → C165 ③ 改成机器检查）：从库里读出来的整段数据不许当命令行参数传给 python3 -c。
// Linux 单个参数最长 128KB（MAX_ARG_STRLEN），账号、入金地址多了就"Argument list too long"、整条命令失败。要走标准输入（<<< "$rows"、管道）或临时文件。
// 判定（按函数）：调用了 crm_mysql 的函数、以及（递归）调用了这些函数的函数，算"读库的"；函数里 x="$(…)" 的命令替换里直接调了 crm_mysql、读库的函数
// 或是 $(cat)（整段标准输入），x 就算"整段"。同一函数里用 [[ "$x" =~ ^…$ ]] 锚定正则核过的（例如一个数）不算。python3 -c '…' 后面的参数里出现整段变量就报。
// 认不出的（要靠审查）：经别的变量转一手（x="$(f <<< "$rows")"）、经函数的位置参数（f "$rows" 里 f 再把 "$1" 交给 python）、
// python3 -c "…"（双引号写的脚本）、python3 某个脚本文件 "$rows"、x=`…`（反引号）、read 读进来的变量（crm-sim-restore-topup-review#2 🟡2）。
export function bulkPythonArgs(src) {
  const funcs = [];
  const starts = [...src.matchAll(/^([A-Za-z_][A-Za-z0-9_]*)\(\) \{/gm)];
  starts.forEach((m, i) => funcs.push({ name: m[1], body: src.slice(m.index, i + 1 < starts.length ? starts[i + 1].index : src.length) }));
  const word = (n) => new RegExp(`(^|[^A-Za-z0-9_$])${n}([^A-Za-z0-9_]|$)`);
  const readsDb = new Set(funcs.filter((f) => f.name !== 'crm_mysql' && /\bcrm_mysql\b/.test(f.body)).map((f) => f.name));
  for (let grew = true; grew; ) {
    grew = false;
    for (const f of funcs) {
      if (readsDb.has(f.name)) continue;
      if ([...readsDb].some((n) => word(n).test(f.body.slice(f.body.indexOf('{') + 1)))) {
        readsDb.add(f.name);
        grew = true;
      }
    }
  }
  const out = [];
  for (const f of funcs) {
    const bulk = new Set();
    for (let grew = true; grew; ) {
      grew = false;
      // 带引号 x="$(…)" 和不带引号 x=$(…) 都认（crm-sim-restore-topup-review#2 🟡2）
      for (const m of f.body.matchAll(/(?:^|[\s;(])([A-Za-z_][A-Za-z0-9_]*)="?\$\(((?:[^"\\()]|\\.|"(?:[^"\\]|\\.)*"|\((?:[^()"]|"(?:[^"\\]|\\.)*")*\))*?)\)/gm)) {
        const [, v, sub] = m;
        if (bulk.has(v)) continue;
        const fromDb = /\bcrm_mysql\b/.test(sub) || /^\s*cat\s*$/.test(sub) || [...readsDb].some((n) => word(n).test(sub));
        if (fromDb) {
          bulk.add(v);
          grew = true;
        }
      }
    }
    // 只放过"有上限"的锚定正则：里面没有 * + . 这类不限长的写法（^.*$ 之类宽松的不算核过，crm-sim-restore-topup-review#2 🟡2）
    for (const v of [...bulk]) if (new RegExp(`\\[\\[ "\\$${v}" =~ \\^[^\\n*+.]*?\\$ \\]\\]`).test(f.body)) bulk.delete(v);
    if (!bulk.size) continue;
    // 找 python3 -c '…' 和它后面的参数（到这条命令结束：没在引号里的 ; | & < > 换行，或命令替换的右括号）
    const open = "python3 -c '";
    for (let i = f.body.indexOf(open); i >= 0; i = f.body.indexOf(open, i + 1)) {
      let j = i + open.length;
      for (;;) {
        const k = f.body.indexOf("'", j);
        if (k < 0) {
          j = f.body.length;
          break;
        }
        if (f.body.startsWith("'\\''", k)) {
          j = k + 4;
          continue;
        }
        j = k + 1;
        break;
      }
      let args = '';
      let dq = false;
      let depth = 0;
      for (; j < f.body.length; j++) {
        const c = f.body[j];
        if (c === '\\' && dq) {
          args += c + f.body[j + 1];
          j++;
          continue;
        }
        if (c === '"') dq = !dq;
        else if (!dq && c === '(') depth++;
        else if (!dq && c === ')') {
          if (depth === 0) break;
          depth--;
        } else if (!dq && depth === 0 && /[;|&<>\n]/.test(c)) break;
        args += c;
      }
      for (const v of bulk) if (new RegExp(`\\$\\{?${v}\\b`).test(args)) out.push(`${f.name}：把 $${v} 当参数传给 python3 -c`);
    }
  }
  return out;
}

test('机器检查：deploy/crm 不把从库里读出来的整段数据当命令行参数传给 python3 -c（超过 128KB 就 Argument list too long）', () => {
  assert.deepEqual(bulkPythonArgs(readFileSync(CRM, 'utf8')), []);
});

test('反例：机器检查认得出直接读库、经函数读库（递归）、整段标准输入的参数；走标准输入、锚定正则核过的一个数不算', () => {
  const src = readFileSync(join(dirname(fileURLToPath(import.meta.url)), 'testdata', 'bulk-python-args.sh'), 'utf8');
  assert.deepEqual(bulkPythonArgs(src), [
    'a：把 $rows 当参数传给 python3 -c',
    'b：把 $r 当参数传给 python3 -c',
    'f：把 $rows 当参数传给 python3 -c',
    'g：把 $rows 当参数传给 python3 -c',
    'h：把 $n 当参数传给 python3 -c',
  ]);
});

test('install 重跑：.env 已存在时证件密钥一个字节都不动，缺的才补（第 2 轮审查 🔴B）', () => {
  // 已有值：重装不覆盖
  const home = tmp('crm-home-');
  const keepKeys = `v1:${Buffer.alloc(32, 7).toString('base64')},v2:${Buffer.alloc(32, 8).toString('base64')}`;
  const keepHmac = Buffer.alloc(32, 9).toString('base64');
  writeFileSync(join(home, '.env'), `CRM_DOC_KEYS=${keepKeys}\nCRM_DOC_CURRENT_KEY=2\nCRM_DOC_HMAC_KEY=${keepHmac}\n`);
  const d = fakeDocker();
  const r = asRoot(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr + r.stdout);
  const env = readFileSync(join(home, '.env'), 'utf8');
  assert.match(env, new RegExp(`^CRM_DOC_KEYS=${keepKeys.replace(/[+/=]/g, '\\$&')}$`, 'm'));
  assert.match(env, new RegExp(`^CRM_DOC_HMAC_KEY=${keepHmac.replace(/[+/=]/g, '\\$&')}$`, 'm'));
  assert.match(env, /^CRM_DOC_CURRENT_KEY=2$/m, '已有版本号不能被改回 1');

  // 只有 HMAC、缺 KEYS：补 KEYS，HMAC 原样
  const home2 = tmp('crm-home-');
  writeFileSync(join(home2, '.env'), `CRM_DOC_HMAC_KEY=${keepHmac}\n`);
  const r2 = asRoot(['install'], { CRM_HOME: home2, CRM_SYSTEMD_DIR: home2, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 0, r2.stderr + r2.stdout);
  const env2 = readFileSync(join(home2, '.env'), 'utf8');
  assert.match(env2, /^CRM_DOC_KEYS=v1:[A-Za-z0-9+/]{43}=$/m);
  assert.match(env2, new RegExp(`^CRM_DOC_HMAC_KEY=${keepHmac.replace(/[+/=]/g, '\\$&')}$`, 'm'));
  assert.equal(statSync(join(home2, '.env')).mode & 0o777, 0o600);
});

test('install 重跑：.env 里有 CRM_DOC_KEYS= / CRM_DOC_HMAC_KEY= 但值为空 → 原地补上（同一行、只一行、别的行不动）；再跑一次不改、两次都不打印值（第 3 轮 🔴B）', () => {
  const home = tmp('crm-home-');
  const before = ['# 说明', 'CRM_DB_PASSWORD=keep-db', 'CRM_DOC_KEYS=', 'CRM_DOC_CURRENT_KEY=', 'CRM_DOC_HMAC_KEY=', 'CRM_TOTP_KEY=keep-totp', 'GATEWAY_SERVICE_TOKEN=', ''].join('\n');
  writeFileSync(join(home, '.env'), before);
  const d = fakeDocker();
  const r = asRoot(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr + r.stdout);
  const lines = readFileSync(join(home, '.env'), 'utf8').split('\n');
  assert.equal(lines.length, before.split('\n').length, '没有在末尾另加一行');
  assert.equal(lines[0], '# 说明');
  assert.equal(lines[1], 'CRM_DB_PASSWORD=keep-db');
  assert.match(lines[2], /^CRM_DOC_KEYS=v1:[A-Za-z0-9+/]{43}=$/, '在原来那一行补上');
  assert.equal(lines[3], 'CRM_DOC_CURRENT_KEY=1');
  assert.match(lines[4], /^CRM_DOC_HMAC_KEY=[A-Za-z0-9+/]{43}=$/);
  assert.equal(lines[5], 'CRM_TOTP_KEY=keep-totp');
  assert.match(lines[6], /^GATEWAY_SERVICE_TOKEN=[0-9a-f]{64}$/, '网关服务令牌也在原行补上');
  for (const k of ['CRM_DOC_KEYS', 'CRM_DOC_HMAC_KEY', 'CRM_DOC_CURRENT_KEY', 'GATEWAY_SERVICE_TOKEN']) assert.equal(lines.filter((l) => l.startsWith(`${k}=`)).length, 1, `${k} 只能有一行`);
  const keys = lines[2].slice('CRM_DOC_KEYS=v1:'.length);
  const hmac = lines[4].slice('CRM_DOC_HMAC_KEY='.length);
  const gw = lines[6].slice('GATEWAY_SERVICE_TOKEN='.length);
  assert.ok(!(r.stdout + r.stderr).includes(keys) && !(r.stdout + r.stderr).includes(hmac) && !(r.stdout + r.stderr).includes(gw), '第一次不打印值');
  assert.match(r.stdout, /证件密钥已在服务器上生成/);
  const after1 = readFileSync(join(home, '.env'), 'utf8');
  const r2 = asRoot(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 0, r2.stderr + r2.stdout);
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), after1, '重跑一个字节都不动');
  assert.ok(!(r2.stdout + r2.stderr).includes(keys) && !(r2.stdout + r2.stderr).includes(hmac) && !(r2.stdout + r2.stderr).includes(gw), '重跑也不打印值');
  assert.match(r2.stdout, /证件密钥已存在，没动/);
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
});

test('env_set 中途失败（mv、awk 出错）：不在 CRM_HOME 留下 .env.<随机后缀> 临时文件，.env 原样；成功时也不留（PR #23 联合审查 🟢）', () => {
  const envSet = (home, bin, name, value) =>
    spawnSync('bash', ['-c', 'source "$1"; env_set "$2" "$3"', '_', CRM, name, value], {
      env: { ...process.env, CRM_HOME: home, PATH: bin ? `${bin}:${process.env.PATH}` : process.env.PATH },
      encoding: 'utf8',
    });
  const before = 'CRM_DB_PASSWORD=keep-db\nCRM_DOC_KEYS=\n';
  for (const [broken, name] of [['mv', 'CRM_DOC_HMAC_KEY'], ['awk', 'CRM_DOC_KEYS']]) {
    // awk 只在"已有这一行、原地替换"时用到，mv 两条路都用到
    const home = tmp('crm-home-');
    writeFileSync(join(home, '.env'), before);
    const bin = tmp('crm-broken-');
    writeFileSync(join(bin, broken), '#!/bin/sh\nexit 1\n');
    chmodSync(join(bin, broken), 0o755);
    const r = envSet(home, bin, name, 'v1:secret-value');
    assert.notEqual(r.status, 0, `${broken} 坏了应该失败：${r.stdout}${r.stderr}`);
    assert.deepEqual(readdirSync(home), ['.env'], `${broken} 失败后不留临时文件`);
    assert.equal(readFileSync(join(home, '.env'), 'utf8'), before, '.env 一个字节都不动');
  }
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), before);
  const ok = envSet(home, null, 'CRM_DOC_KEYS', 'v1:abc');
  assert.equal(ok.status, 0, ok.stderr);
  assert.deepEqual(readdirSync(home), ['.env']);
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), 'CRM_DB_PASSWORD=keep-db\nCRM_DOC_KEYS=v1:abc\n');
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
});

test('update：证件密钥没填就跳过，不去起容器（第 2 轮审查 🔴B）', () => {
  for (const k of ['CRM_DOC_KEYS', 'CRM_DOC_HMAC_KEY']) {
    const d = fakeDocker();
    const r = update(homeWithEnv({ [k]: '' }), d);
    assert.equal(r.status, 0);
    assert.match(r.stdout, new RegExp(`跳过：.env 还没填[^\\n]*${k}`));
    assert.equal(d.calls(), '');
    assert.equal(d.configCalls(), '');
  }
});

test('kyc-orphans（第 2 轮 🟡10）：只调 /internal/ops/kyc-orphans 一次、只列出不删除；不是 root → 退出码 2、不进容器；容器回错 → 退出码 1', () => {
  const report = { dir: '/var/lib/crm/kyc', filesOnDisk: 4, rowsInDb: 2, noRow: ['aa.enc'], temp: ['bb.enc.tmp'], recent: [], missing: ['cc.enc'] };
  let d = fakeDocker('', resolved(), { exec: `HTTP/1.1 200 \r\nContent-Type: application/json\r\n\r\n${JSON.stringify(report)}` });
  const r = crm(['kyc-orphans'], sys(), d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /磁盘上 4 个文件，库里 2 条记录（只列出，不删除）/);
  assert.match(r.stdout, /没有库记录的文件（进程在落盘和提交之间被杀）：1 个\n {2}aa\.enc/);
  assert.match(r.stdout, /写到一半的临时文件：1 个\n {2}bb\.enc\.tmp/);
  assert.match(r.stdout, /库里有、磁盘上没有：1 个\n {2}cc\.enc/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/kyc-orphans'], '只发这一个请求');
  for (const l of d.calls().split('\n').filter(Boolean)) assert.doesNotMatch(l, /\brm\b|delete|unlink/i, `不该有删除：${l}`);
  d = fakeDocker();
  assert.equal(crm(['kyc-orphans'], sys({ ruid: 1000 }), d).status, 2);
  assert.equal(d.calls(), '');
  d = fakeDocker('', resolved(), { exec: 'HTTP/1.1 404 \r\nContent-Type: application/json\r\n\r\n{"code":"HTTP_404","message":"没有这个接口"}' });
  const r2 = crm(['kyc-orphans'], sys(), d);
  assert.equal(r2.status, 1);
  assert.match(r2.stdout, /✗ 核对失败（404）：没有这个接口/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/kyc-orphans'], '失败也不重试、不调别的');
  const text = readFileSync(CRM, 'utf8');
  const fn = text.slice(text.indexOf('cmd_kyc_orphans() {'), text.indexOf('cmd_whoami() {'));
  assert.doesNotMatch(fn, /\brm\b|find .*-delete|unlink/, 'kyc-orphans 的代码里不该有删除');
});

// ---- 第 7 批 B7-1：crm backup --test-only、crm restore（AC-43-14；安全验收 ①②；只动 crm）----
const PROD = resolved({ 'crm-app': { mem_limit: 316 * MB, memswap_limit: 316 * MB, environment: { SPRING_PROFILES_ACTIVE: 'prod', CRM_COOKIE_SECURE: COOKIE_PLACEHOLDER } } });
const REQUIRED_TABLES = { audit_log: 3, flyway_schema_history: 55, restore_state: 0, sys_param: 9 };
/** 一份 crm backup 写的那种备份（.sql.gz + 同名 .meta.json）；over 改元数据 */
function backupFile(over = {}, sql = '-- 备份里的 SQL\nCREATE TABLE sys_param (k INT);\n') {
  const dir = tmp('crm-bak-');
  const f = join(dir, 'crm-test-20261222T030000Z.sql.gz');
  writeFileSync(f, execFileSync('gzip', ['-c'], { input: sql }));
  const sha = execFileSync('sha256sum', [f], { encoding: 'utf8' }).split(' ')[0];
  const meta = { format: 1, kind: 'test-only', database: 'crm', backupAtUtc: '2026-12-22 03:00:00', file: 'crm-test-20261222T030000Z.sql.gz', sha256: sha, tables: REQUIRED_TABLES, ...over };
  writeFileSync(join(dir, 'crm-test-20261222T030000Z.meta.json'), JSON.stringify(meta));
  return f;
}
/** 带终端（have_tty 换成真）、输入 input 执行；crm update 没在跑 */
const restoreRun = (args, fake, d, input = '', { tty = true, env = {}, busy = 'return 1' } = {}) =>
  spawnSync('bash', ['-c', `source "$1"; source "$2"; have_tty() { ${tty ? 'return 0' : 'return 1'}; }; deploy_service_busy() { ${busy}; }; sleep() { :; }; shift 2; main "$@"`, '_', CRM, fake, ...args], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: tmp('crm-home-'), ...env, PATH: `${d.bin}:${process.env.PATH}` },
    input,
    encoding: 'utf8',
  });
// 写死的目标（只动 crm）：compose 项目 crm、mysql 服务、迁移账号连 crm 库；只停 crm-app、mt-gateway
const MYSQL_EXEC = 'exec -T mysql sh -c MYSQL_PWD="$CRM_DB_MIGRATE_PASSWORD" exec mysql --default-character-set=utf8mb4 -ucrm_migrate "$@" crm _';
const composeCalls = (d) => d.calls().split('\n').filter((l) => l.startsWith('compose '));
/** 库没动：没有任何 compose 调用（停容器、进 mysql、起容器都没有），也没进 mysql */
function dbUntouched(d, why) {
  assert.deepEqual(composeCalls(d), [], `${why}：不该停容器或进 mysql`);
  assert.deepEqual(d.mysqlIn(), [], `${why}：不该进 mysql`);
}

test('B7-1 AC-43-14 a crm restore：先不输入、再输"旧实例停了" → 不执行、库不动、记"拒绝·服务器命令"（含输入内容）；再输"旧实例已停止" → 只停 crm 两个容器、只导 crm 库、写暂停状态、再起应用', () => {
  const f = backupFile();
  for (const [input, why] of [['\n', /旧实例确认不对（没有输入；/], ['旧实例停了\n', /旧实例确认不对（输入了 5 个字、开头"旧实"；/]]) {
    const d = fakeDocker();
    const home = tmp('crm-home-');
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, input, { env: { CRM_HOME: home } });
    assert.equal(r.status, 1, r.stdout + r.stderr);
    assert.match(r.stdout, why);
    assert.match(r.stdout, /库没动/);
    dbUntouched(d, input);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
    const [body] = d.execIn();
    assert.equal(body.command, 'restore');
    assert.equal(body.operator, 'Amos');
    assert.match(body.why, why);
    assert.equal(body.identity.loginUser, 'amos');
    // 🟡5：审计和屏幕都不留原始输入（只留几个字、开头 2 个字）
    assert.doesNotMatch(JSON.stringify(body) + r.stdout, /旧实例停了/);
    assert.deepEqual(readdirSync(home), [], '没留下恢复记号');
  }
  const d = fakeDocker();
  const home = tmp('crm-home-');
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /恢复点 2026-12-22 03:00:00 UTC/);
  assert.match(r.stdout, /✓ 已恢复到 2026-12-22 03:00:00 UTC 的备份/);
  assert.deepEqual(resetCalls(d), [], '成功不记"被拒"');
  const pre = `compose -p crm -f ${home}/compose.yml --env-file ${home}/.env`;
  assert.deepEqual(composeCalls(d), [
    `${pre} stop crm-app mt-gateway`,
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${pre} ${MYSQL_EXEC}`,
    `${pre} ${MYSQL_EXEC} -N -B`, // crm-batch-b#1：导入后数表行数（拼语句、数），和备份元数据比
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${pre} up -d --no-deps --wait --wait-timeout 240 crm-app mt-gateway`,
  ]);
  const [rq, q, imp] = d.mysqlIn();
  assert.match(rq, /action = '拒绝·服务器命令' AND .*'restore' AND at_utc >= UTC_TIMESTAMP\(\) - INTERVAL 24 HOUR/);
  assert.match(q, /table_schema = DATABASE\(\)/);
  // 一个会话：先删 crm 库现有的表 → 导入备份 → 参数 → 写暂停状态（顺序不能反）
  const at = (s) => imp.indexOf(s);
  for (const s of ['DROP TABLE `sys_param`;', 'DROP TABLE `restore_state`;', 'DROP VIEW `v_x`;', '-- 备份里的 SQL', "@ack = '旧实例已停止'", "@actor = '服务器命令·Amos'", '-- restore.sql 开始']) {
    assert.ok(at(s) >= 0, `导入里没有 ${s}`);
  }
  assert.ok(at('DROP VIEW `v_x`;') < at('-- 备份里的 SQL') && at('-- 备份里的 SQL') < at('SET @operator') && at('SET @operator') < at('-- restore.sql 开始'));
  assert.match(imp, /@restore_point = '2026-12-22 03:00:00'/);
  assert.match(imp, /@backup = 'crm-test-20261222T030000Z\.sql\.gz'/);
  assert.match(imp, /"loginUser": "amos"/);
  assert.match(imp, /@refused = 2;/, '🟡4：导入前数的被拒次数带进恢复审计');
  assert.match(imp, /'refusedBefore24h', @refused/);
  // B7-2 已合：提示改成闸门已在（启动转换 + 确认前动钱的都停着），不再说"还不会自动停"
  assert.match(r.stdout, /由 crm-app 启动时自动转换（B7-2 闸门）/);
  assert.match(r.stdout, /确认前出金付款、调账执行、划转发送、开户、夜间链都停着/);
  assert.doesNotMatch(r.stdout, /还不会自动停|合入后才有闸门/);
  assert.doesNotMatch(r.stdout, /出金不发/);
  assert.match(imp, /'withdraw\.enabled', '0'.*'DEPOSIT_ENABLED', '0'.*'MT_OPEN_PAUSED', '1'.*'REGISTER_PAUSED'.*'TRANSFER_ENABLED', '0'/);
  assert.match(imp, /INSERT INTO restore_state .* VALUES \(1, 1, /);
  assert.deepEqual(readdirSync(home), ['backups'], '恢复记号删了；只剩备份锁建的 backups 目录（#166 复审 🟡3：restore 也 backup_lock create）');
  assert.deepEqual(readdirSync(join(home, 'backups')), [], 'backups 目录是空的');
});

test('B7-1 AC-43-14 b crm restore：直接输"已轮换密钥"也能继续，参数里记的是"已轮换密钥"；控制台 root 的经办人照 crm-app 的写法', () => {
  const d = fakeDocker();
  const r = restoreRun(['restore', backupFile(), '--operator', 'Amos'], sys(), d, '已轮换密钥\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(d.mysqlIn()[2], /@ack = '已轮换密钥'/);
  const d2 = fakeDocker();
  const r2 = restoreRun(['restore', backupFile(), '--operator', 'Amos'], sys({ luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {}, operators: null, locked: false }), d2, '旧实例已停止\n');
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.match(d2.mysqlIn()[2], /@actor = '服务器命令·控制台 root（未锁定，仅记录）·Amos'/);
});

test('B7-1 crm restore 拒绝：没有终端、不在名单、没 --operator、备份不对（没元数据 / sha256 对不上 / 太老没有 restore_state / 不是 .sql.gz / 不存在）→ 退出码 1、库不动；不是 root、缺参数 → 退出码 2、什么都不调', () => {
  const ok = backupFile();
  const cases = [
    ['没有终端', sys(), ['restore', ok, '--operator', 'Amos'], { tty: false }, /没有终端，不能确认旧实例已停止/],
    ['不在名单', sys({ luid: '1001', logs: { 70: accepted('bob', FP_BOB) } }), ['restore', ok, '--operator', 'Bob'], {}, /登录名 bob 不在允许名单里/],
    ['没 --operator', sys(), ['restore', ok], {}, /--operator 必填/],
    ['没元数据', sys(), ['restore', (() => { const f = backupFile(); rmSync(f.replace('.sql.gz', '.meta.json')); return f; })(), '--operator', 'Amos'], {}, /没有同名的元数据文件/],
    ['sha256 对不上', sys(), ['restore', backupFile({ sha256: 'ab'.repeat(32) }), '--operator', 'Amos'], {}, /sha256 对不上/],
    ['太老的备份', sys(), ['restore', backupFile({ tables: { sys_param: 1, audit_log: 1, flyway_schema_history: 50 } }), '--operator', 'Amos'], {}, /没有 restore_state 表/],
    ['不是 .sql.gz', sys(), ['restore', '/tmp/x.sql', '--operator', 'Amos'], {}, /要是 crm backup 写的 \.sql\.gz/],
    ['不存在', sys(), ['restore', '/nonexistent/crm-x.sql.gz', '--operator', 'Amos'], {}, /没有这个备份文件/],
  ];
  for (const [why, fake, args, o, re] of cases) {
    const d = fakeDocker();
    const r = restoreRun(args, fake, d, '旧实例已停止\n', o);
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, re, why);
    dbUntouched(d, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    assert.equal(d.execIn()[0].command, 'restore', why);
  }
  let d = fakeDocker();
  assert.equal(restoreRun(['restore', ok, '--operator', 'Amos'], sys({ ruid: 1000 }), d, '旧实例已停止\n').status, 2);
  assert.equal(d.calls(), '');
  d = fakeDocker();
  const r = restoreRun(['restore', '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 2);
  assert.match(r.stdout, /用法：crm restore/);
  assert.equal(d.calls(), '');
});

test('B7-1 安全验收 ① 生产配置：不带 --production → 拒绝、不问、库不动；带了但"确认恢复生产"输错 → 拒绝、库不动；都输对才恢复。读不到 compose 配置按生产', () => {
  const f = backupFile();
  let d = fakeDocker('', PROD);
  let r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /这是生产配置：恢复生产要加 --production/);
  assert.doesNotMatch(r.stdout, /确认后输入/);
  dbUntouched(d, '生产没带 --production');
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  // 非生产 profile 和 prod 一起带、没设 profile：都按生产（同 ProductionGuard）
  for (const p of ['staging,prod', '']) {
    d = fakeDocker('', resolved({ 'crm-app': { mem_limit: 316 * MB, memswap_limit: 316 * MB, environment: { SPRING_PROFILES_ACTIVE: p, CRM_COOKIE_SECURE: COOKIE_PLACEHOLDER } } }));
    r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
    assert.equal(r.status, 1, `${p}：${r.stdout}`);
    assert.match(r.stdout, /这是生产配置/, p);
    dbUntouched(d, p);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], p);
  }
  d = fakeDocker('', null);
  r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /这是生产配置/);
  dbUntouched(d, '读不到配置');
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  d = fakeDocker('', PROD);
  r = restoreRun(['restore', f, '--operator', 'Amos', '--production'], sys(), d, '确认\n旧实例已停止\n');
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /恢复生产的确认没输对（输入了 2 个字、开头"确认"）/);
  dbUntouched(d, '二次确认输错');
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  d = fakeDocker('', PROD);
  r = restoreRun(['restore', f, '--operator', 'Amos', '--production'], sys(), d, '确认恢复生产\n旧实例已停止\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(composeCalls(d).length, 7, '停容器、被拒次数、表清单、导入、数表行数两次（crm-batch-b#1）、起应用');
});

test('B7-1 #143 🟡1 生产判断两处都看：compose 是测试 profile、正在跑的 crm-app 是 prod / 读不到 → 按生产；"Staging"（大小写不对）按生产；crm-app 没在跑只看 compose', () => {
  const f = backupFile();
  const staging = (p) => resolved({ 'crm-app': { mem_limit: 316 * MB, memswap_limit: 316 * MB, environment: { SPRING_PROFILES_ACTIVE: p, CRM_COOKIE_SECURE: COOKIE_PLACEHOLDER } } });
  for (const [why, config, opts] of [
    ['在跑的容器是 prod', resolved(), { appProfiles: 'prod' }],
    ['在跑的容器 staging,prod', resolved(), { appProfiles: 'staging,prod' }],
    ['在跑的容器读不到', resolved(), { appProfiles: null }],
    ['compose 写 Staging', staging('Staging'), {}],
    ['在跑的容器 Staging', resolved(), { appProfiles: 'Staging' }],
  ]) {
    const d = fakeDocker('', config, opts);
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.match(r.stdout, /这是生产配置/, why);
    dbUntouched(d, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
  }
  // 没在跑：只看 compose（测试 profile → 照常恢复）
  const d = fakeDocker('', resolved(), { appProfiles: null, noApp: true });
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(composeCalls(d).length, 7, '停容器、被拒次数、表清单、导入、数表行数两次（crm-batch-b#1）、起应用');
});

test('B7-1 #143 复审 ① 生产判断每个在跑的 crm-app 容器都查：第二个是 prod / 读不到 → 按生产（restore 和 backup --test-only 都拒绝）；都是测试 profile → 照常', () => {
  const f = backupFile();
  for (const [why, apps] of [
    ['第二个容器是 prod', ['staging,test', 'prod']],
    ['第三个容器 staging,prod', ['staging', 'test', 'staging,prod']],
    ['第二个容器读不到', ['staging,test', null]],
  ]) {
    let d = fakeDocker('', resolved(), { apps });
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.match(r.stdout, /这是生产配置/, why);
    dbUntouched(d, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    assert.equal((d.calls().match(/^inspect -f \{\{range \.Config\.Env\}\}/gm) || []).length >= 2, true, `${why}：每个容器都要 inspect`);
    const ph = tmp('crm-home-');
    d = fakeDocker('', resolved(), { apps });
    const b = restoreRun(['backup', '--test-only'], sys(), d, '', { env: { CRM_HOME: ph } });
    assert.equal(b.status, 1, `${why}（backup --test-only）：${b.stdout}`);
    assert.match(b.stdout, /生产配置下不能用 crm backup --test-only/, why);
    dbUntouched(d, `${why}（备份）`);
    assert.deepEqual(readdirSync(ph), [], why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
  }
  const d = fakeDocker('', resolved(), { apps: ['staging,test', 'test'] });
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(composeCalls(d).length, 7, '停容器、被拒次数、表清单、导入、数表行数两次（crm-batch-b#1）、起应用');
});

test('B7-1 #143 🟡1 调 compose 前清掉插值变量（CRM_PROFILE、COMPOSE_PROFILES 等）；直接执行时环境变量 CRM_HOME 不认（只给 source 本文件的测试用）', () => {
  const d = fakeDocker();
  const r = restoreRun(['restore', backupFile(), '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_PROFILE: 'staging', CRM_SIM_PROFILE: 'sim', COMPOSE_PROFILES: 'sim', COMPOSE_FILE: '/tmp/x.yml' } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.ok(composeCalls(d).length > 0 && d.configCalls() !== '');
  assert.equal(d.composeEnv(), '', 'compose 调用时环境里不该还有这些变量');
  for (const cmd of [['restore', backupFile(), '--operator', 'Amos'], ['backup', '--test-only']]) {
    const home = tmp('crm-home-');
    const d2 = fakeDocker();
    const r2 = run(cmd, { CRM_HOME: home, PATH: `${d2.bin}:${process.env.PATH}` });
    assert.equal(r2.status, 2, r2.stdout + r2.stderr);
    assert.match(r2.stdout, /环境变量 CRM_HOME 只给测试用/);
    assert.equal(d2.calls(), '');
    assert.deepEqual(readdirSync(home), []);
  }
});

test('B7-1 #143 🟡2 旧实例确认要一字不差：多一个字、前后多空格、两句连写 → 拒绝、库不动', () => {
  const f = backupFile();
  for (const input of ['旧实例已停止了\n', ' 旧实例已停止\n', '旧实例已停止 \n', '旧实例已停止，已轮换密钥\n', '已轮换\n']) {
    const d = fakeDocker();
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, input);
    assert.equal(r.status, 1, `${JSON.stringify(input)}：${r.stdout}`);
    assert.match(r.stdout, /旧实例确认不对（输入了 \d+ 个字/);
    dbUntouched(d, input);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], input);
  }
});

test('B7-1 #143 🟡2 正在跑的 crm update（crm-deploy.service）：等它跑完再停容器；5 分钟还没完 → 不恢复、库不动、删记号', () => {
  const f = backupFile();
  const home = tmp('crm-home-');
  const cnt = join(tmp('crm-busy-'), 'n');
  writeFileSync(cnt, '0');
  const d = fakeDocker();
  // 前两次问还在跑，第三次跑完；每问一次在 docker 调用记录里留一行，核对"停容器"在跑完之后
  const busy = `n=$(cat '${cnt}'); n=$((n + 1)); echo $n > '${cnt}'; echo "busy-check $n" >> '${d.bin}/calls'; [ $n -lt 3 ]`;
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_HOME: home }, busy });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const lines = d.calls().split('\n').filter(Boolean);
  assert.deepEqual(lines.filter((l) => l.startsWith('busy-check')), ['busy-check 1', 'busy-check 2', 'busy-check 3']);
  assert.ok(lines.indexOf('busy-check 3') < lines.findIndex((l) => / stop crm-app mt-gateway$/.test(l)), '跑完才停容器');
  // 一直在跑：不恢复
  const d2 = fakeDocker();
  const h2 = tmp('crm-home-');
  const r2 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d2, '旧实例已停止\n', { env: { CRM_HOME: h2 }, busy: 'return 0' });
  assert.equal(r2.status, 1, r2.stdout);
  assert.match(r2.stdout, /crm-deploy\.service（crm update）5 分钟还没跑完，库没动/);
  dbUntouched(d2, '一直在跑');
  assert.deepEqual(readdirSync(h2), ['backups'], '记号删了；只剩备份锁建的空 backups 目录（#166 复审 🟡3）');
  assert.deepEqual(readdirSync(join(h2, 'backups')), []);
});

test('B7-1 #143 🟡2 crm 库里有认不出的表名（反引号、横杠、空格）→ 一张都不删、不导入、不启动，记号留着', () => {
  for (const bad of ['a`b', 'a-b', 'a b']) {
    const d = fakeDocker('', resolved(), { tables: `sys_param\tBASE TABLE\n${bad}\tBASE TABLE\n` });
    const home = tmp('crm-home-');
    const r = restoreRun(['restore', backupFile(), '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_HOME: home } });
    assert.equal(r.status, 1, `${bad}：${r.stdout}`);
    assert.match(r.stdout, /crm 库里有认不出的表名/);
    assert.equal(d.mysqlIn().length, 2, `${bad}：只数了被拒次数、查了表，没导入`);
    assert.ok(!d.mysqlIn().some((x) => /DROP|restore\.sql/.test(x)), bad);
    assert.ok(!composeCalls(d).some((l) => / up /.test(l)), bad);
    assert.ok(existsSync(join(home, '.restoring')), bad);
  }
});

test('B7-1 crm restore 导入失败（mysql 报错）→ 退出码 1、不启动应用、恢复记号留着（crm update 跳过、不把 crm-app 拉起来）', () => {
  const d = fakeDocker('', resolved(), { mysqlFail: true });
  const home = tmp('crm-home-');
  const r = restoreRun(['restore', backupFile(), '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_HOME: home } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /恢复失败：导入或写暂停状态没成功/);
  assert.ok(!composeCalls(d).some((l) => / up /.test(l)), '不该启动应用');
  assert.ok(existsSync(join(home, '.restoring')));
  // 记号在：crm update 什么都不做
  const u = homeWithEnv({});
  writeFileSync(join(u, '.restoring'), '');
  const d2 = fakeDocker();
  const r2 = update(u, d2);
  assert.equal(r2.status, 0, r2.stdout);
  assert.match(r2.stdout, /跳过：正在恢复数据/);
  assert.equal(d2.calls(), '');
  assert.equal(d2.configCalls(), '');
});

test('B7-1 机器检查：恢复只动 crm——停的容器、进的服务、库名、账号写死在脚本里（变异成通配 / 别的库 → 上面的用例红）', () => {
  const text = readFileSync(CRM, 'utf8');
  assert.match(text, /^RESTORE_STOP=\(crm-app mt-gateway\)$/m);
  // 第 8 批 B8-1：crm_dc 按 update 的叠法加 compose.public.yml、compose.rollback.yml，第一个文件和项目名、.env 仍写死
  assert.match(text, /^crm_dc\(\) \{\n  \(\n[^]*?\n    local files=\(-f "\$CRM_HOME\/compose\.yml"\)\n[^]*?\n    exec docker compose -p crm "\$\{files\[@\]\}" --env-file "\$CRM_HOME\/\.env" "\$@"\n  \)\n\}$/m);
  const fn = text.slice(text.indexOf('cmd_restore() {'), text.indexOf('\nmain() {'));
  assert.doesNotMatch(fn, /docker (exec|stop|rm|kill)|\/opt\/(trading|topup)|DROP DATABASE|rm -rf/, '恢复里不能直接调 docker、碰别的项目、删库');
});

test('B7-1 crm backup --test-only（Q2）：mysqldump crm 库 → .sql.gz + 同名 .meta.json（备份时刻、表行数、sha256，600）；生产配置 → 拒绝、不导出、不写文件；没带 --test-only → 退出码 2', () => {
  const home = tmp('crm-home-');
  const d = fakeDocker();
  const r = restoreRun(['backup', '--test-only'], sys(), d, '', { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const pre = `compose -p crm -f ${home}/compose.yml --env-file ${home}/.env`;
  const calls = composeCalls(d);
  assert.equal(calls[0], `${pre} exec -T mysql sh -c MYSQL_PWD="$CRM_DB_MIGRATE_PASSWORD" exec mysqldump --default-character-set=utf8mb4 --single-transaction --no-tablespaces --set-gtid-purged=OFF --triggers -ucrm_migrate crm`);
  assert.deepEqual(calls.slice(1), [`${pre} ${MYSQL_EXEC} -N -B`, `${pre} ${MYSQL_EXEC} -N -B`]);
  assert.equal(d.mysqlIn().length, 2, '导出不往 mysql 送东西，数行数两次');
  assert.match(d.mysqlIn()[1], /SELECT 'audit_log', COUNT\(\*\) FROM `audit_log` UNION ALL SELECT 'restore_state'/);
  const files = readdirSync(join(home, 'backups')).sort();
  assert.equal(files.length, 2, files.join());
  const [gz, meta] = [files.find((x) => x.endsWith('.sql.gz')), files.find((x) => x.endsWith('.meta.json'))];
  assert.match(gz, /^crm-test-\d{8}T\d{6}Z\.sql\.gz$/);
  assert.equal(meta, gz.replace('.sql.gz', '.meta.json'));
  assert.equal(execFileSync('gzip', ['-dc', join(home, 'backups', gz)], { encoding: 'utf8' }), '-- 假的 mysqldump\nCREATE TABLE sys_param (k INT);\n');
  const m = JSON.parse(readFileSync(join(home, 'backups', meta), 'utf8'));
  assert.deepEqual(m.tables, { audit_log: 12, flyway_schema_history: 55, restore_state: 0, sys_param: 9 });
  assert.match(m.backupAtUtc, /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
  assert.equal(m.sha256, execFileSync('sha256sum', [join(home, 'backups', gz)], { encoding: 'utf8' }).split(' ')[0]);
  for (const x of files) assert.equal(statSync(join(home, 'backups', x)).mode & 0o777, 0o600, x);
  assert.equal(statSync(join(home, 'backups')).mode & 0o777, 0o700);
  // 这份备份能直接给 crm restore 用
  const d2 = fakeDocker();
  const r2 = restoreRun(['restore', join(home, 'backups', gz), '--operator', 'Amos'], sys(), d2, '旧实例已停止\n', { env: { CRM_HOME: home } });
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.match(d2.mysqlIn()[2], /-- 假的 mysqldump/);
  // 生产配置：拒绝，不导出、不写文件，记"拒绝·服务器命令"
  const ph = tmp('crm-home-');
  const d3 = fakeDocker('', PROD);
  const r3 = restoreRun(['backup', '--test-only'], sys(), d3, '', { env: { CRM_HOME: ph } });
  assert.equal(r3.status, 1, r3.stdout);
  assert.match(r3.stdout, /生产配置下不能用 crm backup --test-only/);
  dbUntouched(d3, '生产备份');
  assert.deepEqual(readdirSync(ph), []);
  assert.deepEqual(resetCalls(d3), ['/internal/ops/refused']);
  assert.equal(d3.execIn()[0].command, 'backup --test-only');
  // 没带 --test-only、不是 root：退出码 2，什么都不调
  for (const [args, o] of [[['backup'], {}], [['backup', '--full'], {}], [['backup', '--test-only'], { ruid: 1000 }]]) {
    const d4 = fakeDocker();
    const h4 = tmp('crm-home-');
    const r4 = restoreRun(args, sys(o), d4, '', { env: { CRM_HOME: h4 } });
    assert.equal(r4.status, 2, r4.stdout);
    assert.equal(d4.calls(), '');
    assert.deepEqual(readdirSync(h4), []);
  }
});

test('机器检查：set -o pipefail 下管道里不许用读到一半就退出的命令（head、grep -q / -m），否则前面的命令偶发 SIGPIPE 让整条管道失败（#143 复审：磁盘、证书提醒偶发误判"没报给 crm-app"）', () => {
  const lines = readFileSync(CRM, 'utf8').split('\n');
  const bad = [];
  lines.forEach((l, i) => {
    const code = l.replace(/^\s*#.*$/, '');
    // 只看管道后面接的命令（"| head"、"| grep -q…"、"| grep -m…"）；从文件、here-string 读的 grep -q 不走管道，不算
    if (/\|\s*head\b/.test(code) || /\|\s*grep\s+(?:-\w*[qm]|--quiet|--max-count)/.test(code)) bad.push(`${i + 1}: ${l.trim()}`);
  });
  assert.deepEqual(bad, [], '改成 sed -n 1p（读完全部输入）或 grep … >/dev/null');
});

// ---- 第 7 批 B7-6：crm restore --verify-only（演练模式：只校验、不外发；技术方案 13.6）----
const KEY_LOGS =
  '2026-12-22T03:00:01Z  INFO 1 --- [main] app.crm.common.crypto.DocKeyCheck : 证件密钥自检 v1：通过\n' +
  '2026-12-22T03:00:01Z ERROR 1 --- [main] app.crm.common.crypto.DocKeyCheck : 证件密钥自检 v2：失败（解不开校验样本：这个版本的密钥不对）\n' +
  '2026-12-22T03:00:01Z ERROR 1 --- [main] app.crm.common.crypto.DocKeyCheck : 证件密钥自检：共 2 个版本，通过 1、失败 1\n' +
  '2026-12-22T03:00:02Z  WARN 1 --- [main] app.crm.common.outbound.RecordOnlyOutbound : VERIFY-ONLY 未发出：TOPUP POST /api/v1/withdrawals\n';
/** crm-app 回的实际生效 profile（/internal/ops/profiles 的 HTTP 原文） */
const profilesResp = (list, code = 200) => `HTTP/1.1 ${code} \r\nContent-Type: application/json\r\n\r\n${JSON.stringify({ profiles: list })}`;

test('B7-6 crm restore --verify-only：不问旧实例、只起 crm-app（叠 compose.verify.yml、profile 加 verify）、mt-gateway 不起、留记号；打出每个证件密钥版本通过 / 失败；之后 crm update 跳过', () => {
  const f = backupFile();
  const d = fakeDocker('', resolved(), { appProfiles: 'staging,verify', logs: KEY_LOGS, exec: profilesResp(['staging', 'verify']) });
  const home = tmp('crm-home-');
  const r = restoreRun(['restore', f, '--operator', 'Amos', '--verify-only'], sys(), d, '', { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.doesNotMatch(r.stdout, /确认后输入/, '演练模式不问旧实例');
  const pre = `compose -p crm -f ${home}/compose.yml --env-file ${home}/.env`;
  const ver = `compose -p crm -f ${home}/compose.yml -f ${home}/compose.verify.yml --env-file ${home}/.env`;
  assert.deepEqual(composeCalls(d), [
    `${pre} stop crm-app mt-gateway`,
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${pre} ${MYSQL_EXEC}`,
    `${pre} ${MYSQL_EXEC} -N -B`, // crm-batch-b#1：导入后数表行数
    `${pre} ${MYSQL_EXEC} -N -B`,
    `${ver} up -d --no-deps --wait --wait-timeout 240 crm-app`,
    `${ver} logs --no-log-prefix crm-app`,
  ]);
  const imp = d.mysqlIn()[2];
  assert.match(imp, /@ack = '只校验（--verify-only）'/);
  assert.match(imp, /INSERT INTO restore_state .* VALUES \(1, 1, /, 'pending 照样为真');
  assert.deepEqual(readdirSync(home).sort(), ['.verify-only', 'backups', 'compose.verify.yml'], '多一个备份锁建的空 backups 目录（#166 复审 🟡3）');
  assert.deepEqual(readdirSync(join(home, 'backups')), []);
  assert.match(readFileSync(join(home, 'compose.verify.yml'), 'utf8'), /^ {6}SPRING_PROFILES_ACTIVE: \$\{CRM_PROFILE:-staging\},verify$/m);
  assert.match(r.stdout, /✓ 演练模式已起：crm-app（profile staging,verify）/);
  assert.match(r.stdout, /^ {2}证件密钥自检 v1：通过$/m);
  assert.match(r.stdout, /^ {2}证件密钥自检 v2：失败（解不开校验样本：这个版本的密钥不对）$/m);
  assert.match(r.stdout, /^ {2}证件密钥自检：共 2 个版本，通过 1、失败 1$/m);
  assert.doesNotMatch(r.stdout, /VERIFY-ONLY 未发出：TOPUP/, '只打密钥自检那几行');
  assert.deepEqual(resetCalls(d), ['/internal/ops/profiles'], '成功不记"被拒"，只问了一次实际生效的 profile');
  // 之后定时器的 crm update：看到记号就跳过，不把 crm-app 换回普通模式、不起 mt-gateway
  const envHome = homeWithEnv({});
  writeFileSync(join(envHome, '.verify-only'), '');
  const d2 = fakeDocker();
  const u = update(envHome, d2);
  assert.equal(u.status, 0, u.stdout);
  assert.match(u.stdout, /跳过：演练模式/);
  assert.equal(d2.calls(), '', '不碰任何容器');
  // 再做一次普通恢复：演练记号和叠加文件一起删掉
  const d3 = fakeDocker();
  const r3 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d3, '旧实例已停止\n', { env: { CRM_HOME: home } });
  assert.equal(r3.status, 0, r3.stdout + r3.stderr);
  assert.deepEqual(readdirSync(home), ['backups'], '只剩备份锁建的空 backups 目录（#166 复审 🟡3）');
  assert.deepEqual(readdirSync(join(home, 'backups')), []);
  assert.ok(composeCalls(d3).every((c) => !c.includes('compose.verify.yml')));
});

test('B7-6 crm restore --verify-only 拒绝：生产配置（prod / 没设 profile / 读不到）→ 拒绝、库不动、记"拒绝·服务器命令"；和 --production 一起 → 退出码 2；起来的 crm-app 没带 verify → 停掉它、退出码 3', () => {
  const f = backupFile();
  for (const cfg of [PROD, resolved({ 'crm-app': { mem_limit: 316 * MB, memswap_limit: 316 * MB, environment: { SPRING_PROFILES_ACTIVE: '', CRM_COOKIE_SECURE: COOKIE_PLACEHOLDER } } }), null]) {
    const d = fakeDocker('', cfg);
    const home = tmp('crm-home-');
    const r = restoreRun(['restore', f, '--operator', 'Amos', '--verify-only'], sys(), d, '', { env: { CRM_HOME: home } });
    assert.equal(r.status, 1, r.stdout);
    assert.match(r.stdout, /这是生产配置：--verify-only 只在演练机 \/ 测试机上用/);
    dbUntouched(d, '生产 + verify');
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
    assert.deepEqual(readdirSync(home), []);
  }
  const d = fakeDocker();
  const r = restoreRun(['restore', f, '--operator', 'Amos', '--verify-only', '--production'], sys(), d, '');
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /--production 和 --verify-only 不能一起用/);
  assert.equal(d.calls(), '', '什么都不调');
  // 没生效（#158 🟡3：问 crm-app 实际生效的 profile，不看容器环境变量——环境变量写着 verify、JAVA_TOOL_OPTIONS 压成 staging 也算没生效）：
  // 回的没有 verify / 是 verifyx / 不是 200 / 不是 JSON / 问不到 → 停掉 crm-app，不打"已起"
  for (const resp of [profilesResp(['staging']), profilesResp(['staging', 'verifyx']), profilesResp(['staging', 'verify'], 404), 'HTTP/1.1 200 \r\n\r\nverify', '']) {
    const d4 = fakeDocker('', resolved(), { appProfiles: 'staging,verify', logs: KEY_LOGS, exec: resp });
    const home = tmp('crm-home-');
    const r4 = restoreRun(['restore', f, '--operator', 'Amos', '--verify-only'], sys(), d4, '', { env: { CRM_HOME: home } });
    assert.equal(r4.status, 3, r4.stdout);
    assert.match(r4.stdout, /演练模式没生效/);
    assert.doesNotMatch(r4.stdout, /✓ 演练模式已起/);
    assert.equal(composeCalls(d4).at(-1), `compose -p crm -f ${home}/compose.yml -f ${home}/compose.verify.yml --env-file ${home}/.env stop crm-app`);
    assert.ok(readdirSync(home).includes('.verify-only'), '记号留着：crm update 不会把它换回普通模式');
    assert.deepEqual(resetCalls(d4), ['/internal/ops/profiles']);
  }
});

test('B7-6 真实 compose.yml + 演练模式叠加文件解析后：crm-app 的 profile = .env 里的 CRM_PROFILE（默认 staging）后面加 verify；prod 的也只是加上 verify（crm-app 那边照样拒绝启动）', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const overlay = join(tmp('crm-ov-'), 'compose.verify.yml');
  writeFileSync(overlay, execFileSync('bash', ['-c', 'source "$1"; restore_verify_overlay', '_', CRM], { encoding: 'utf8' }));
  for (const [envs, want] of [[{}, 'staging,verify'], [{ CRM_PROFILE: 'test' }, 'test,verify'], [{ CRM_PROFILE: 'prod' }, 'prod,verify']]) {
    const home = homeWithEnv(envs);
    const cfg = spawnSync('docker', ['compose', '-p', 'crm', '-f', join(dirname(CRM), 'compose.yml'), '-f', overlay, '--env-file', join(home, '.env'), 'config', '--format', 'json'], { encoding: 'utf8', env: Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CRM_|COMPOSE_)/.test(k))) });
    assert.equal(cfg.status, 0, cfg.stderr);
    assert.equal(JSON.parse(cfg.stdout).services['crm-app'].environment.SPRING_PROFILES_ACTIVE, want);
  }
});

// ======================= 第 8 批 B8-1：install --production、setup、生产配置的 update、operators、rollback、加固检查 =======================
// 测试里所有"外部密钥"都是假值（仅测试），不连任何外部服务
const FAKE_SETUP = {
  MT5_URL: 'https://mt5-test.example.invalid:443',
  MT5_MANAGER_LOGIN: '1001',
  MT5_MANAGER_PASSWORD: 'FakeMgrPass-only-test-7',
  CRM_TOPUP_URL: 'https://topup-test.example.invalid/api',
  CRM_TOPUP_KEY: 'FAKEtopupKEYonlytest1234',
  CRM_TOPUP_SECRET: 'FAKEtopupSECRETonlytest5678',
  CRM_SMTP_PASSWORD: 're_FAKEresendKEYonlytest90',
  CRM_MAIL_FROM: 'noreply@brand.example.com',
  CRM_HEARTBEAT_URL: 'https://hc-ping.example.invalid/fake-uuid-only-test',
  SECURITY_ALERT_EMAILS: 'amos@brand.example.com',
  CRM_EXCLUDED_COUNTRIES: 'US,KP,IR',
  CRM_DOMAIN: 'crm.brand.example.com',
};
const SETUP_ORDER = Object.keys(FAKE_SETUP);
/** 生产机的 .env（install --production 之后、setup 之前或之后） */
function prodHome(values = {}, { setup = true } = {}) {
  const home = tmp('crm-home-');
  const base = { CRM_DEPLOY: 'production', CRM_DB_PASSWORD: 'a1', CRM_DB_MIGRATE_PASSWORD: 'b2', CRM_DB_BACKUP_PASSWORD: 'c3', CRM_DB_RESTORE_PASSWORD: 'd4', CRM_TOTP_KEY: Buffer.alloc(32, 1).toString('base64'), CRM_DOC_KEYS: 'v1:a2V5', CRM_DOC_CURRENT_KEY: '1', CRM_DOC_HMAC_KEY: 'aG1hYw==', GATEWAY_SERVICE_TOKEN: 'g', CRM_GATEWAY_IMAGE: 'ghcr.io/dollar3651314/crm-mt-gateway:production', CRM_APP_IMAGE: 'ghcr.io/dollar3651314/crm-app:production', CRM_WEB_IMAGE: 'ghcr.io/dollar3651314/crm-web:production', CRM_WEB_PUBLIC: '1', ...(setup ? { ...FAKE_SETUP, CRM_ADMIN_URL: 'https://crm.brand.example.com/admin' } : {}), ...values };
  writeFileSync(join(home, '.env'), Object.entries(base).map(([k, v]) => `${k}=${v}`).join('\n') + '\n', { mode: 0o600 });
  writeFileSync(join(home, 'meminfo'), 'MemTotal: 2000000 kB\nMemAvailable: 1100000 kB\n');
  writeFileSync(join(home, 'compose.public.yml'), 'services: {}\n');
  return home;
}
/** 生产编排解析后的样子：没有 mt5-sim，profile 都是 prod */
function resolvedProd(over = {}) {
  const svc = (mem, profile) => ({ mem_limit: mem * MB, memswap_limit: mem * MB, ...(profile ? { environment: { SPRING_PROFILES_ACTIVE: profile } } : {}) });
  const s = { mysql: svc(384), redis: svc(10), 'mt-gateway': svc(192, 'prod'), 'crm-app': svc(316, 'prod'), web: svc(16) };
  s['crm-app'].environment.CRM_COOKIE_SECURE = COOKIE_PLACEHOLDER;
  for (const n of ['mt-gateway', 'crm-app', 'web']) s[n].image = `ghcr.io/dollar3651314/crm-${n === 'mt-gateway' ? 'mt-gateway' : n === 'web' ? 'web' : 'app'}:production`;
  for (const [k, v] of Object.entries(over)) {
    if (v === null) delete s[k];
    else s[k] = { ...s[k], ...v };
  }
  return JSON.stringify({ name: 'crm', services: s });
}
/** source 本文件 + 假系统，再换掉若干读系统的函数（extra 是 bash 代码），带终端、输入 input */
const b8 = (args, { fake = sys(), d, home, input = '', tty = true, extra = '', env = {} }) =>
  spawnSync('bash', ['-c', `source "$1"; source "$2"; have_tty() { ${tty ? 'return 0' : 'return 1'}; }; deploy_service_busy() { return 1; }; sleep() { :; }; ${extra}\nshift 2; main "$@"`, '_', CRM, fake, ...args], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, CRM_MEMINFO: join(home, 'meminfo'), ...env, PATH: `${d.bin}:${process.env.PATH}` },
    input,
    encoding: 'utf8',
  });
const envOf = (home) => Object.fromEntries(readFileSync(join(home, '.env'), 'utf8').split('\n').filter((l) => /^[A-Z_0-9]+=/.test(l)).map((l) => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]));

test('B8-1 install --production：复制生产编排（没有 mt5-sim）、写生产 .env（CRM_DEPLOY=production）、在本机生成内部密码（不打印），外部密钥全空；重跑一个字节都不动', () => {
  const home = tmp('crm-home-');
  const sd = tmp('crm-sd-');
  const d = fakeDocker();
  const r = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const compose = readFileSync(join(home, 'compose.yml'), 'utf8');
  assert.equal(compose, readFileSync(join(dirname(CRM), 'compose.prod.yml'), 'utf8'), '服务器上的 compose.yml 就是生产编排');
  assert.doesNotMatch(compose, /^ {2}mt5-sim:/m);
  const env = envOf(home);
  assert.equal(env.CRM_DEPLOY, 'production');
  assert.match(env.CRM_DB_PASSWORD, /^[0-9a-f]{48}$/);
  assert.match(env.CRM_DB_MIGRATE_PASSWORD, /^[0-9a-f]{48}$/);
  assert.notEqual(env.CRM_DB_PASSWORD, env.CRM_DB_MIGRATE_PASSWORD);
  assert.equal(Buffer.from(env.CRM_TOTP_KEY, 'base64').length, 32);
  assert.match(env.CRM_DOC_KEYS, /^v1:/);
  assert.match(env.GATEWAY_SERVICE_TOKEN, /^[0-9a-f]{64}$/);
  for (const k of SETUP_ORDER) assert.equal(env[k], k === 'CRM_DOMAIN' ? '' : '', `${k} 由 Amos 用 setup 填，install 不碰`);
  assert.equal(env.CRM_HEARTBEAT_URL, '', 'R8：生产模板的心跳网址没有默认值（不指向 mt5-sim）');
  assert.doesNotMatch(readFileSync(join(home, '.env'), 'utf8'), /mt5-sim|CRM_PROFILE=/);
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
  for (const v of [env.CRM_DB_PASSWORD, env.CRM_DB_MIGRATE_PASSWORD, env.CRM_TOTP_KEY, env.GATEWAY_SERVICE_TOKEN]) assert.ok(!(r.stdout + r.stderr).includes(v), '内部密码不打印');
  assert.match(r.stdout, /加固检查/);
  assert.match(r.stdout, /下一步：sudo .*crm setup/);
  assert.equal(d.calls(), '', 'install 不起容器');
  // 重跑：一个字节都不动
  const before = readFileSync(join(home, '.env'), 'utf8');
  const r2 = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 0, r2.stdout);
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), before);
});

test('crm-a-batch#1#12 安装目录 700：install（测试 / 生产、新建 / 重装）都把 $CRM_HOME 改成 700；harden-check 发现不是 700 → 1 条提醒写出改法、不替人改；没装过 → 不查', () => {
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { :; };`;
  const mode = (p) => statSync(p).mode & 0o777;
  for (const prod of [false, true]) {
    // 新建：目录原来不存在（mkdir -p 按 umask 建成 755），装完是 700
    const home = join(tmp('crm-opt-'), 'crm');
    const sd = tmp('crm-sd-');
    const d = fakeDocker();
    const args = prod ? ['install', '--production'] : ['install'];
    const r = asRoot(args, { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    assert.equal(mode(home), 0o700, `${args.join(' ')} 新建`);
    if (prod) assert.ok(r.stdout.includes(`✓ 安装目录 ${home} 权限 700`), r.stdout); // 生产机装完打加固检查
    // 重装：别人放宽成 755 的目录也改回 700
    chmodSync(home, 0o755);
    const r2 = asRoot(args, { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r2.status, 0, r2.stdout + r2.stderr);
    assert.equal(mode(home), 0o700, `${args.join(' ')} 重装`);
  }
  // 演练只打印、不改
  const dh = tmp('crm-home-');
  chmodSync(dh, 0o755);
  const dd = fakeDocker();
  const dr = run(['install', '--dry-run'], { CRM_HOME: dh, CRM_SYSTEMD_DIR: dh, PATH: `${dd.bin}:${process.env.PATH}` });
  assert.equal(dr.status, 0, dr.stderr);
  assert.ok(dr.stdout.includes(`[演练] chmod 700 ${dh}`), dr.stdout);
  assert.equal(mode(dh), 0o755, '演练不改权限');
  // harden-check：只读
  const home = tmp('crm-home-');
  writeFileSync(join(home, 'meminfo'), 'MemTotal: 2000000 kB\nMemAvailable: 1100000 kB\n');
  assert.match(b8(['harden-check'], { d: fakeDocker(), home, extra: good }).stdout, /加固检查：全部通过/);
  for (const m of [0o755, 0o750, 0o711, 0o701, 0o777]) {
    chmodSync(home, m);
    const hc = b8(['harden-check'], { d: fakeDocker(), home, extra: good });
    assert.equal(hc.status, 0, hc.stdout);
    assert.ok(hc.stdout.includes(`提醒：安装目录 ${home} 权限是 ${m.toString(8)}，要是 700（里面有 .env 内部密码）：sudo chmod 700 ${home}`), hc.stdout);
    assert.match(hc.stdout, /加固检查：1 条提醒/);
    assert.equal(mode(home), m, 'harden-check 不替人改权限');
  }
  chmodSync(home, 0o700);
  const missing = join(tmp('crm-opt-'), 'crm');
  const hm = b8(['harden-check'], { d: fakeDocker(), home: missing, extra: good });
  assert.ok(hm.stdout.includes(`（没有 ${missing}：不查安装目录权限）`), hm.stdout);
  assert.ok(!existsSync(missing), 'harden-check 不建目录');
});
test('#195 install --production --after-clear：数据卷、测试备份都清干净了 → 照常装完，最后写上线标记 LAUNCHED（UTC 时刻）；只问过 docker 数据卷在不在', () => {
  const home = tmp('crm-home-');
  const sd = tmp('crm-sd-');
  const d = fakeDocker('', resolved()); // 数据卷都不在（docker volume ls 里没有）
  const r = asRoot(['install', '--production', '--after-clear'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(readFileSync(join(home, 'LAUNCHED'), 'utf8'), /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z\n$/);
  assert.equal(statSync(join(home, 'LAUNCHED')).mode & 0o777, 0o644);
  assert.ok(!existsSync(join(home, 'LAUNCHED.tmp')));
  assert.match(r.stdout, /已写上线标记/);
  assert.equal(envOf(home).CRM_DEPLOY, 'production', '照常装完');
  // crm-mysql、crm-kyc、（#220）测试编排的模拟器状态卷 crm-mt5-sim 各问一次
  assert.deepEqual(d.calls().split('\n').filter(Boolean), ['volume ls -q', 'volume ls -q', 'volume ls -q']);
  // 不带 --after-clear 的普通重装不写、不删标记
  const r2 = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 0, r2.stdout);
  assert.ok(existsSync(join(home, 'LAUNCHED')));
});

test('#195 --after-clear 的异地核对：配了、读得到、是空的 → ✓；没配 / 读不到 → 明确写"异地需人工核对"、照常装完写标记', () => {
  for (const [name, dest, want] of [['空的异地', 'mk', /✓ 异地 .* 里没有测试阶段的备份/], ['没配', '', /没配异地目的地.*异地需人工核对/], ['读不到', '/nonexistent/crm-offsite', /读不到.*异地需人工核对/]]) {
    const home = tmp('crm-home-');
    let d2 = dest;
    if (dest === 'mk') { d2 = join(home, 'offsite'); mkdirSync(d2); writeFileSync(join(d2, 'other-file'), 'x'); }
    writeFileSync(join(home, '.env'), `CRM_DEPLOY=production\nCRM_BACKUP_DEST=${d2}\n`, { mode: 0o600 });
    const d = fakeDocker('', resolved());
    const r = asRoot(['install', '--production', '--after-clear'], { CRM_HOME: home, CRM_SYSTEMD_DIR: tmp('crm-sd-'), PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r.status, 0, name + r.stdout);
    assert.match(r.stdout, want, name);
    assert.ok(existsSync(join(home, 'LAUNCHED')), name);
  }
});

test('#195 普通 install --production 重装时数据卷都不在、没有上线标记 → 提示改用 --after-clear（只提示，不写标记）；数据卷在、或已有标记、或 docker 出错 → 不提示', () => {
  const cases = [['像刚清场', {}, null, true], ['数据卷在', { volumes: 'crm-mysql\ncrm-kyc\n' }, null, false], ['只剩证件卷', { volumes: 'crm-kyc\n' }, null, false], ['只剩数据库卷', { volumes: 'crm-mysql\n' }, null, false], ['已有标记', {}, 'marker', false], ['docker 出错', { fail: 'volume ls' }, null, false]];
  for (const [name, opts, marker, hint] of cases) {
    const home = tmp('crm-home-');
    writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n', { mode: 0o600 });
    if (marker) writeFileSync(join(home, 'LAUNCHED'), '2026-12-01T00:00:00Z\n');
    const d = fakeDocker('', resolved(), opts);
    const r = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: tmp('crm-sd-'), PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r.status, 0, name + r.stdout);
    assert.equal(/请改用 .*install --production --after-clear/.test(r.stdout), hint, name);
    assert.equal(existsSync(join(home, 'LAUNCHED')), !!marker, `${name}：普通重装不写标记`);
  }
});

const AFTER_CLEAR_REFUSED = [
  ['数据卷还在', { volumes: 'other-vol\ncrm-mysql\n' }, () => {}, /数据卷 crm-mysql 还在/],
  ['证件卷还在', { volumes: 'crm-kyc\n' }, () => {}, /数据卷 crm-kyc 还在/],
  ['模拟器状态卷还在（#220：测试服上的 mt5-sim 数据）', { volumes: 'crm-mt5-sim\n' }, () => {}, /数据卷 crm-mt5-sim 还在/],
  ['docker 出错（核不了数据卷，不当成"不在"）', { fail: 'volume ls' }, () => {}, /docker volume ls 出错.*没写上线标记/],
  ['异地还有测试备份', {}, (home) => { const dest = join(home, 'offsite'); mkdirSync(dest); writeFileSync(join(dest, 'crm-binlog-20261201T000000Z.tar.age'), 'x'); writeFileSync(join(home, '.env'), `CRM_DEPLOY=production\nCRM_BACKUP_DEST=${dest}\n`, { mode: 0o600 }); }, /异地 .* 里测试阶段的备份还在/],
  ['测试阶段备份还在', {}, (home) => { mkdirSync(join(home, 'backups')); writeFileSync(join(home, 'backups', 'crm-full-20261201T000000Z.tar.age'), 'x'); }, /测试阶段的备份还在/],
  ['已经有上线标记', {}, (home) => writeFileSync(join(home, 'LAUNCHED'), '2026-12-01T00:00:00Z\n'), /已经有上线标记/],
];
for (const [name, opts, prep, why] of AFTER_CLEAR_REFUSED) {
  test(`#195 install --production --after-clear 拒绝：${name} → 退出码 2、什么都没装、没写（或没改）上线标记、没开定时器`, () => {
    const home = tmp('crm-home-');
    const sd = tmp('crm-sd-');
    prep(home);
    const before = readdirSync(home).sort();
    const marker = existsSync(join(home, 'LAUNCHED')) ? readFileSync(join(home, 'LAUNCHED'), 'utf8') : null;
    const d = fakeDocker('', resolved(), opts);
    const r = asRoot(['install', '--production', '--after-clear'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r.status, 2, r.stdout + r.stderr);
    assert.deepEqual(readdirSync(home).sort(), before, '安装目录一个文件都没多');
    assert.deepEqual(readdirSync(sd), [], '没写定时器');
    assert.match(r.stdout, why);
    assert.equal(existsSync(join(home, 'LAUNCHED')) ? readFileSync(join(home, 'LAUNCHED'), 'utf8') : null, marker);
    for (const l of d.calls().split('\n').filter(Boolean)) assert.match(l, /^volume ls -q$/, '只问过数据卷');
  });
}

test('#195 install --after-clear 不带 --production → 退出码 2、什么都不动；上线标记写不上 → 清场算失败（退出码 1）、不留半截标记；演练不写', () => {
  const home = tmp('crm-home-');
  const d = fakeDocker('', resolved());
  const r = asRoot(['install', '--after-clear'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 2, r.stdout);
  assert.deepEqual(readdirSync(home), []);
  assert.match(r.stdout, /只和 --production 一起用/);
  // 写不上：LAUNCHED.tmp 是个目录，date > 它会失败
  const h2 = tmp('crm-home-');
  mkdirSync(join(h2, 'LAUNCHED.tmp'));
  const r2 = asRoot(['install', '--production', '--after-clear'], { CRM_HOME: h2, CRM_SYSTEMD_DIR: tmp('crm-sd-'), PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 1, r2.stdout);
  assert.ok(!existsSync(join(h2, 'LAUNCHED')), '没有标记');
  assert.match(r2.stdout, /清场没完成：上线标记 .* 写不上/);
  assert.doesNotMatch(r2.stdout, /完成（生产机）/);
  // 演练
  const h3 = tmp('crm-home-');
  const r3 = asRoot(['install', '--production', '--after-clear', '--dry-run'], { CRM_HOME: h3, CRM_SYSTEMD_DIR: tmp('crm-sd-'), PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r3.status, 0, r3.stdout);
  assert.ok(!existsSync(join(h3, 'LAUNCHED')));
  assert.match(r3.stdout, /\[演练\] 写上线标记/);
});

test('B8-1 install 装反了 → 拒绝、什么都不动：测试环境上装 --production、生产机上不带 --production 重装；--no-harden-loginuid 不带 --production、和 --harden-loginuid 一起 → 退出码 2', () => {
  const stg = homeWithEnv({});
  const before = readFileSync(join(stg, '.env'), 'utf8');
  const d = fakeDocker();
  const r = asRoot(['install', '--production'], { CRM_HOME: stg, CRM_SYSTEMD_DIR: stg, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /已经按测试环境装过/);
  assert.deepEqual(readdirSync(stg).sort(), ['.env', 'meminfo'], '没复制任何文件');
  assert.equal(readFileSync(join(stg, '.env'), 'utf8'), before);
  const prod = prodHome();
  const pbefore = readFileSync(join(prod, '.env'), 'utf8');
  const r2 = asRoot(['install'], { CRM_HOME: prod, CRM_SYSTEMD_DIR: prod, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 2, r2.stdout);
  assert.match(r2.stdout, /是生产机/);
  assert.ok(!existsSync(join(prod, 'compose.yml')), '没换成带模拟器的编排');
  assert.equal(readFileSync(join(prod, '.env'), 'utf8'), pbefore);
  for (const args of [['install', '--no-harden-loginuid'], ['install', '--production', '--harden-loginuid', '--no-harden-loginuid']]) {
    const h = tmp('crm-home-');
    const r3 = asRoot(args, { CRM_HOME: h, CRM_SYSTEMD_DIR: h, PATH: `${d.bin}:${process.env.PATH}` });
    assert.equal(r3.status, 2, args.join(' '));
    assert.deepEqual(readdirSync(h), []);
  }
  assert.equal(d.calls(), '');
});

test('B8-1 真实 compose.prod.yml 按生产 .env 解析后能通过生产核对：没有 mt5-sim、profile 都是 prod、任何地方没有 mt5-sim 和 /sim/、没有 build、合计 918 MB；缺外部密钥时 compose 直接报错（不起来）', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const clean = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CRM_|COMPOSE_|MT5_|SECURITY_)/.test(k)));
  const home = prodHome();
  const cfgOf = (h, files = ['compose.prod.yml']) => spawnSync('docker', ['compose', '-p', 'crm', ...files.flatMap((f) => ['-f', f.startsWith('/') ? f : join(dirname(CRM), f)]), '--env-file', join(h, '.env'), 'config', '--format', 'json'], { encoding: 'utf8', env: clean });
  const cfg = cfgOf(home);
  assert.equal(cfg.status, 0, cfg.stderr);
  const v = spawnSync('bash', ['-c', 'source "$1"; check_resolved 0 production', '_', CRM], { input: cfg.stdout, encoding: 'utf8' });
  assert.equal(v.stdout.trim(), 'OK 合计 918 MB');
  const svcs = JSON.parse(cfg.stdout).services;
  assertLogLimits(svcs, 'compose.prod.yml');
  assert.deepEqual(Object.keys(svcs).sort(), ['crm-app', 'mt-gateway', 'mysql', 'redis', 'web']);
  assert.equal(svcs['crm-app'].environment.SPRING_PROFILES_ACTIVE, 'prod');
  assert.equal(svcs['mt-gateway'].environment.SPRING_PROFILES_ACTIVE, 'prod');
  assert.equal(svcs['crm-app'].environment.CRM_SMTP_HOST, 'smtp.resend.com');
  assert.ok(!('CRM_TEST_ADMIN_TOKEN_SHA256' in svcs['crm-app'].environment), '生产没有测试管理员令牌');
  assert.equal(svcs['crm-app'].environment.CRM_HEARTBEAT_URL, FAKE_SETUP.CRM_HEARTBEAT_URL);
  assert.match(svcs.mysql.command.join(' '), /--innodb-buffer-pool-size=128M/, 'R7：缓冲池 128M');
  assert.equal(svcs['crm-app'].healthcheck.start_period, '10m0s', 'R7：首次迁移');
  // CRM_PROFILE 写成 staging 也变不成测试配置（profile 写死）
  const h2 = prodHome({ CRM_PROFILE: 'staging' });
  assert.equal(JSON.parse(cfgOf(h2).stdout).services['crm-app'].environment.SPRING_PROFILES_ACTIVE, 'prod');
  // 和测试编排共同的部分一样（改一处要两份一起改）
  const base = JSON.parse(cfgOf(homeWithEnv({}), ['compose.yml']).stdout);
  // crm-demo-env#5：模拟器状态卷 crm-mt5-sim 只在测试编排、只挂给 mt5-sim；生产编排里没有
  assert.ok(!Object.keys(JSON.parse(cfg.stdout).volumes ?? {}).some((k) => /mt5-sim/.test(k)), '生产编排没有模拟器的卷');
  assert.ok(!/crm-mt5-sim|MT5_SIM_STATE_DIR/.test(cfg.stdout), '生产编排任何地方没有模拟器的卷和落盘目录');
  assert.deepEqual(base.services['mt5-sim'].volumes.map((v) => [v.source, v.target]), [['crm-mt5-sim', '/data']]);
  assert.equal(base.services['mt5-sim'].environment.MT5_SIM_STATE_DIR, '/data');
  assert.equal(base.volumes['crm-mt5-sim'].name, 'crm-mt5-sim');
  for (const s of ['redis', 'web']) assert.deepEqual({ ...svcs[s], mem_limit: 0, memswap_limit: 0, image: 0 }, { ...base.services[s], mem_limit: 0, memswap_limit: 0, image: 0 }, s);
  assert.equal(svcs.mysql.image, base.services.mysql.image);
  // 数据库账号：生产多两个账号，别的一字不差——只读的备份账号 crm_backup（第 8 批 B8-2：带 binlog 位置的全量、切 binlog；#166 复审 🔴1 收窄，写不了库）、
  // 只在恢复时回放 binlog 的恢复账号 crm_restore（#166 复审 🟡A：能关 binlog 写库的全局权限只给它，不给 crm-app 手里的迁移账号）
  const acct = base.configs['crm-mysql-accounts'].content
    .replace('for v in CRM_DB_PASSWORD CRM_DB_MIGRATE_PASSWORD; do', 'for v in CRM_DB_PASSWORD CRM_DB_MIGRATE_PASSWORD CRM_DB_BACKUP_PASSWORD CRM_DB_RESTORE_PASSWORD; do')
    .replace("CREATE USER 'crm'@'%' IDENTIFIED BY '$${CRM_DB_PASSWORD}';\n", () => "CREATE USER 'crm'@'%' IDENTIFIED BY '$${CRM_DB_PASSWORD}';\nCREATE USER 'crm_backup'@'%' IDENTIFIED BY '$${CRM_DB_BACKUP_PASSWORD}';\nGRANT SELECT, LOCK TABLES, SHOW VIEW, TRIGGER ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_backup'@'%';\nGRANT RELOAD, REPLICATION CLIENT ON *.* TO 'crm_backup'@'%';\nCREATE USER 'crm_restore'@'%' IDENTIFIED BY '$${CRM_DB_RESTORE_PASSWORD}';\nGRANT ALL PRIVILEGES ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_restore'@'%';\nGRANT REPLICATION_APPLIER, SESSION_VARIABLES_ADMIN, SET_ANY_DEFINER ON *.* TO 'crm_restore'@'%';\n"); // 函数形式：替换串里的 $$ 原样保留
  // 迁移账号的授权逐字回到原样（#166 复审 🟡A）：只有 crm 库全部权限 + GRANT OPTION，没有任何 *.* 全局权限
  const grantsOf = (u) => JSON.parse(cfg.stdout).configs['crm-mysql-accounts'].content.split('\n').filter((l) => l.includes(`TO '${u}'@'%'`));
  assert.deepEqual(grantsOf('crm_migrate'), ["GRANT ALL PRIVILEGES ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_migrate'@'%' WITH GRANT OPTION;"]);
  assert.deepEqual(grantsOf('crm_migrate'), base.configs['crm-mysql-accounts'].content.split('\n').filter((l) => l.includes("TO 'crm_migrate'@'%'")), '和测试编排的迁移账号一样');
  assert.deepEqual(grantsOf('crm_restore'), ["GRANT ALL PRIVILEGES ON \\`$${MYSQL_DATABASE}\\`.* TO 'crm_restore'@'%';", "GRANT REPLICATION_APPLIER, SESSION_VARIABLES_ADMIN, SET_ANY_DEFINER ON *.* TO 'crm_restore'@'%';"]);
  // 备份账号只读：库级只许这四项，不许 ALL / INSERT / UPDATE / DELETE / DROP 等写权限（实跑 DELETE 被拒在 scripts/backup-mainflow.sh）
  const bkGrants = acct.split('\n').filter((l) => /^GRANT .* TO 'crm_backup'/.test(l));
  assert.deepEqual(bkGrants.map((l) => l.replace(/ ON .*/, '')), ['GRANT SELECT, LOCK TABLES, SHOW VIEW, TRIGGER', 'GRANT RELOAD, REPLICATION CLIENT']);
  for (const l of bkGrants) assert.doesNotMatch(l, /ALL|INSERT|UPDATE|DELETE|DROP|ALTER|CREATE|SUPER|SET_ANY_DEFINER|REPLICATION_APPLIER/, l);
  assert.notEqual(acct, base.configs['crm-mysql-accounts'].content, '上面的替换要真的换上了');
  assert.deepEqual(JSON.parse(cfg.stdout).configs, { ...base.configs, 'crm-mysql-accounts': { ...base.configs['crm-mysql-accounts'], content: acct } });
  assert.equal(svcs.mysql.environment.CRM_DB_BACKUP_PASSWORD, 'c3');
  assert.equal(svcs.mysql.environment.CRM_DB_RESTORE_PASSWORD, 'd4');
  assert.ok(!('CRM_DB_BACKUP_PASSWORD' in base.services.mysql.environment), '测试编排没有备份账号');
  assert.ok(!('CRM_DB_RESTORE_PASSWORD' in base.services.mysql.environment), '测试编排没有恢复账号');
  // 备份、恢复两个账号的密码只在 mysql 容器里：别的容器（crm-app 等）的环境变量里没有这两个变量，值也不出现（#166 复审 🟡A）
  for (const [name, svc] of Object.entries(svcs)) {
    if (name === 'mysql') continue;
    const e = JSON.stringify(svc.environment ?? {});
    for (const k of ['CRM_DB_BACKUP_PASSWORD', 'CRM_DB_RESTORE_PASSWORD']) assert.ok(!e.includes(k), `${name} 的环境变量里有 ${k}`);
    assert.ok(!Object.values(svc.environment ?? {}).includes('c3') && !Object.values(svc.environment ?? {}).includes('d4'), `${name} 拿到了备份 / 恢复账号的密码`);
  }
  for (const a of ['--log-bin=binlog', '--binlog-expire-logs-seconds=691200']) assert.ok(svcs.mysql.command.includes(a), a);
  assert.deepEqual(JSON.parse(cfg.stdout).networks, base.networks);
  // 叠公网层：照样通过（web 另听 80 / 443）
  const pub = cfgOf(home, ['compose.prod.yml', 'compose.public.yml']);
  assert.equal(pub.status, 0, pub.stderr);
  // 缺一个外部密钥：compose 报错、说变量名（crm update 在这之前就会说"用 crm setup 填"）
  const h3 = prodHome({ CRM_TOPUP_SECRET: '' });
  const bad = cfgOf(h3);
  assert.notEqual(bad.status, 0);
  assert.deepEqual(readdirSync(h3).sort(), ['.env', 'compose.public.yml', 'meminfo'], 'compose config 只读');
  assert.match(bad.stderr, /CRM_TOPUP_SECRET/);
  assert.doesNotMatch(bad.stderr, /FAKE/, '报错里没有别的值');
});

test('crm-a-batch#3#10 门禁按真实 docker compose 解析：被 profile 藏起来的服务、build、网络 name、extends、x- 锚点、secrets、configs file 都挡住；crm-compose-gate#5 起只解析一次（不再用 --no-interpolate，compose 不认它也照常通过），解析失败时报错带 compose 版本', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const clean = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CRM_|COMPOSE_|MT5_|SECURITY_)/.test(k)));
  const verdict = (home, mode, pub, env = clean) =>
    spawnSync('bash', ['-c', `source "$1"; CRM_HOME="$2"; resolved_verdict "$3" "$4"`, '_', CRM, home, String(pub), mode], { encoding: 'utf8', env }).stdout.trim();
  const outside = tmp('crm-other-');
  writeFileSync(join(outside, 'ext.yml'), 'services:\n  e:\n    privileged: true\n');
  for (const [mode, file, mk] of [['production', 'compose.prod.yml', () => prodHome({ ...PUB, CRM_COOKIE_SECURE: 'true' })], ['staging', 'compose.yml', () => homeWithEnv({ ...PUB, CRM_COOKIE_SECURE: 'true' })]]) {
    const home = mk();
    writeFileSync(join(home, 'compose.yml'), readFileSync(join(dirname(CRM), file)));
    writeFileSync(join(home, 'compose.public.yml'), readFileSync(join(dirname(CRM), 'compose.public.yml')));
    assert.match(verdict(home, mode, 1), /^OK 合计 \d+ MB$/, `${mode} 真实编排 + compose.public.yml 通过`);
    // 本机叠加文件（放在 compose.rollback.yml 的位置，crm_dc 会叠它）照旧由 check_resolved 逐层核（纵深：防本机手误）
    const evil = [
      ['services:\n  evil:\n    image: busybox\n    privileged: true\n    mem_limit: 8m\n    memswap_limit: 8m\n    profiles: [hidden]\n', /^evil /, '被 profile 藏起来的服务也解析出来核'],
      ['services:\n  crm-app:\n    build:\n      context: /\n', /crm-app 带了 build/, '🟡1 build'],
      ['services:\n  crm-app:\n    pull_policy: build\n', /pull_policy 是 build/],
      ['networks:\n  crm-net:\n    name: other_project_net\n', /^网络 crm-net 的 name 是 other_project_net/, '🟡2 网络 name'],
      [`services:\n  crm-app:\n    extends:\n      file: ${join(outside, 'ext.yml')}\n      service: e\n`, /^crm-app 是特权容器/, 'extends 合并进来的内容照样核'],
      ['x-m: &m\n  - ./crm:/hostcrm\nservices:\n  crm-app:\n    volumes: *m\n', /^crm-app 挂了宿主机路径 \S+\/crm（只许 /, '#305 审查的 x- 锚点实测'],
      // 没被服务引用的 secrets / configs，compose 解析时会丢掉（实测 5.7.1），所以让 crm-app 引用
      ['services:\n  crm-app:\n    secrets: [s]\nsecrets:\n  s:\n    file: /etc/shadow\n', /编排里有 secrets/],
      ['services:\n  crm-app:\n    configs: [c]\nconfigs:\n  c:\n    file: /etc/shadow\n', /^configs 的 c 只许写 content/, 'configs 只许 content'],
    ];
    for (const [yml, want, why] of evil) {
      writeFileSync(join(home, 'compose.rollback.yml'), yml);
      assert.match(verdict(home, mode, 1), want, `${mode}：${why ?? want}`);
    }
    rmSync(join(home, 'compose.rollback.yml'));
    // 只解析一次、不带 --no-interpolate：服务器上的 compose 不认 --no-interpolate（Ubuntu noble 的 2.24.6）也照常通过
    const fb = tmp('crm-fakebin-');
    const realDocker = spawnSync('sh', ['-c', 'command -v docker'], { encoding: 'utf8' }).stdout.trim();
    writeFileSync(join(fb, 'docker'), `#!/bin/bash\necho "$*" >> "${fb}/calls"\ncase "$*" in *--no-interpolate*) echo "unknown flag: --no-interpolate" >&2; exit 1 ;; esac\nexec "${realDocker}" "$@"\n`, { mode: 0o755 });
    assert.match(verdict(home, mode, 1, { ...clean, PATH: `${fb}:${clean.PATH}` }), /^OK 合计 \d+ MB$/, `${mode}：compose 不认 --no-interpolate 也通过`);
    const calls = readFileSync(join(fb, 'calls'), 'utf8').trim().split('\n');
    assert.deepEqual(calls.map((c) => c.replace(/ -f \S+/g, ' -f F').replace(/ --env-file \S+/, ' --env-file E')), ['compose -p crm -f F -f F --env-file E --profile * config --format json'], '只解析一次（两个 -f：编排 + compose.public.yml）');
    // 解析失败：照"读不到"拒，报错带本机 compose 版本（不换参数重试）
    writeFileSync(join(fb, 'docker'), `#!/bin/bash\necho "$*" >> "${fb}/calls2"\ncase "$*" in *' config '*) echo "unknown flag: --profile" >&2; exit 1 ;; 'compose version --short') echo '2.24.6' ;; esac\n`, { mode: 0o755 });
    assert.equal(verdict(home, mode, 1, { ...clean, PATH: `${fb}:${clean.PATH}` }), '读不到 compose 解析后的配置（docker compose config 失败；本机 compose 版本 2.24.6，最低 2.24.6）');
    assert.equal(readFileSync(join(fb, 'calls2'), 'utf8').trim().split('\n').filter((c) => c.includes(' config ')).length, 1, '没有换参数重试');
  }
});

test('crm-a-batch#3#8 check_resolved 拒绝能从容器拿到宿主机的配置：真实的两份编排（带不带 compose.public.yml）都通过；特权、cap_add、devices、pid / ipc / uts / userns / cgroup 共用宿主机、关安全配置、volumes_from、挂 docker.sock、挂 $CRM_HOME 以外的宿主机路径、不认识的卷、伪装成命名卷的宿主机目录 → 不通过', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const clean = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CRM_|COMPOSE_|MT5_|SECURITY_)/.test(k)));
  const chk = (cfg, mode, home, pub = 0) =>
    spawnSync('bash', ['-c', `source "$1"; CRM_HOME="$2"; check_resolved ${pub} ${mode}`, '_', CRM, home], { input: cfg, encoding: 'utf8' }).stdout.trim();
  // 真实编排：照服务器上的样子放进家目录（compose.public.yml 的 ./certbot、./tls 解析到家目录下）
  for (const [mode, file, mk] of [['production', 'compose.prod.yml', () => prodHome({ ...PUB, CRM_COOKIE_SECURE: 'true' })], ['staging', 'compose.yml', () => homeWithEnv({ ...PUB, CRM_COOKIE_SECURE: 'true' })]]) {
    const home = mk();
    writeFileSync(join(home, 'compose.yml'), readFileSync(join(dirname(CRM), file)));
    writeFileSync(join(home, 'compose.public.yml'), readFileSync(join(dirname(CRM), 'compose.public.yml')));
    for (const pub of [0, 1]) {
      const files = ['compose.yml', ...(pub ? ['compose.public.yml'] : [])].flatMap((f) => ['-f', join(home, f)]);
      const cfg = spawnSync('docker', ['compose', '-p', 'crm', ...files, '--env-file', join(home, '.env'), 'config', '--format', 'json'], { encoding: 'utf8', env: clean });
      assert.equal(cfg.status, 0, `${file} ${pub}：${cfg.stderr}`);
      assert.match(chk(cfg.stdout, mode, home, pub), /^OK 合计 \d+ MB$/, `${file}${pub ? ' + compose.public.yml' : ''}`);
      if (pub) {
        const binds = JSON.parse(cfg.stdout).services.web.volumes.map((v) => v.source);
        assert.deepEqual(binds, [join(home, 'certbot'), join(home, 'tls')], '证书目录挂的是家目录下的');
        // 同一份配置换个家目录：证书目录就在家目录以外了 → 拒
        assert.match(chk(cfg.stdout, mode, tmp('crm-other-'), pub), /^web 挂了宿主机路径 \S+\/certbot（只许 /);
      }
    }
  }
  // 反例：在一份能通过的配置上逐项加危险配置
  const home = tmp('crm-home-');
  const mkBase = (mode) => {
  const base = JSON.parse(mode === 'production' ? resolvedProd() : resolved());
  base.services.mysql.volumes = [{ type: 'volume', source: 'crm-mysql', target: '/var/lib/mysql' }];
  base.services.web.volumes = [{ type: 'bind', source: join(home, 'tls'), target: '/etc/nginx/crm-tls', read_only: true }, { type: 'tmpfs', target: '/tmp' }];
  base.volumes = { 'crm-mysql': { name: 'crm-mysql' }, 'crm-kyc': { name: 'crm-kyc' } };
  return base;
  };
  for (const mode of ['production', 'staging']) assert.match(chk(JSON.stringify(mkBase(mode)), mode, home), /^OK /, `${mode} 基准配置通过`);
  // 每个反例是 (基准配置) => 配置；生产、测试两种模式各在自己的基准上加
  const svc = (patch, name = 'crm-app') => (base) => { const c = structuredClone(base); Object.assign(c.services[name], patch); return JSON.stringify(c); };
  const mount = (m, name = 'crm-app') => (base) => { const c = structuredClone(base); c.services[name].volumes = [...(c.services[name].volumes ?? []), m]; return JSON.stringify(c); };
  const topVol = (name, v) => (base) => JSON.stringify({ ...base, volumes: { ...base.volumes, [name]: v } });
  const bad = [
    [svc({ privileged: true }), /^crm-app 是特权容器/],
    [svc({ cap_add: ['SYS_ADMIN'] }), /^crm-app 加了能力 cap_add/],
    [svc({ devices: [{ source: '/dev/sda', target: '/dev/sda', permissions: 'rwm' }] }), /^crm-app 挂了宿主机设备/],
    [svc({ device_cgroup_rules: ['c 1:3 mr'] }), /^crm-app 挂了宿主机设备/],
    [svc({ pid: 'host' }), /^crm-app 的 pid 是 host/],
    [svc({ ipc: 'host' }, 'mysql'), /^mysql 的 ipc 是 host/],
    [svc({ uts: 'host' }), /的 uts 是 host/],
    [svc({ userns_mode: 'host' }), /的 userns_mode 是 host/],
    [svc({ cgroup: 'host' }), /的 cgroup 是 host/],
    [svc({ security_opt: ['apparmor=unconfined'] }), /^crm-app 关掉了安全配置/],
    [svc({ security_opt: ['label=disable'] }), /关掉了安全配置/],
    [svc({ volumes_from: ['mysql'] }), /^crm-app 用了 volumes_from/],
    [mount({ type: 'bind', source: '/var/run/docker.sock', target: '/var/run/docker.sock' }), /^crm-app 挂了 Docker 的控制口/],
    [mount({ type: 'bind', source: join(home, 'docker.sock'), target: '/x' }), /Docker 的控制口/],
    [mount({ type: 'bind', source: '/', target: '/host' }), /^crm-app 挂了宿主机路径 \/（只许 /],
    [mount({ type: 'bind', source: '/etc', target: '/host-etc', read_only: true }), /挂了宿主机路径 \/etc/],
    [mount({ type: 'bind', source: home, target: '/home' }), /挂了宿主机路径/, '家目录本身也不许（里面有 .env）'],
    [mount({ type: 'bind', source: join(home, '..', 'x'), target: '/x' }), /挂了宿主机路径/, '../ 绕出家目录'],
    [mount({ type: 'bind', source: home + '-evil/x', target: '/x' }), /挂了宿主机路径/, '前缀相同的别的目录'],
    [mount({ type: 'volume', source: 'evil', target: '/x' }), /^crm-app 挂了不认识的数据卷 evil/],
    [mount({ type: 'npipe', source: 'x', target: '/x' }), /挂载类型 'npipe' 不许/],
    [mount('/:/host'), /挂载写法读不懂/],
    [topVol('crm-mysql', { name: 'crm-mysql', driver_opts: { type: 'none', o: 'bind', device: '/' } }), /^数据卷 crm-mysql 带了 driver/],
    [topVol('crm-kyc', { driver: 'evil-plugin' }), /^数据卷 crm-kyc 带了 driver/],
    // crm-a-batch#3#9（#305 审查 🔴1）：家目录下也只许证书目录、只读；secrets / configs 的 file:；同类入口逐个列
    [mount({ type: 'bind', source: join(home, 'crm'), target: '/hostcrm' }), /^crm-app 挂了宿主机路径 \S+\/crm（只许 \S+ 下的 certbot、tls）/, '工具本身（systemd 以 root 每分钟执行）'],
    [mount({ type: 'bind', source: join(home, '.env'), target: '/env', read_only: true }), /^crm-app 挂了宿主机路径 \S+\/\.env/, '.env（全部密钥），只读也不行'],
    [mount({ type: 'bind', source: join(home, 'backups'), target: '/b', read_only: true }), /挂了宿主机路径/, '家目录下别的目录'],
    [mount({ type: 'bind', source: join(home, 'tls'), target: '/t' }), /^crm-app 可写挂载了宿主机路径 \S+\/tls/, '证书目录可写也不行'],
    [mount({ type: 'bind', source: join(home, 'tls'), target: '/t', read_only: false }), /可写挂载/],
    [(b) => JSON.stringify({ ...b, secrets: { s: { file: '/etc/shadow' } } }), /^编排里有 secrets/],
    [svc({ secrets: [{ source: 's', target: 'x' }] }), /^crm-app 用了 secrets/],
    [(b) => JSON.stringify({ ...b, configs: { c: { file: '/etc/shadow' } } }), /^configs 的 c 只许写 content.*不许 file/],
    [(b) => JSON.stringify({ ...b, configs: { c: { environment: 'X' } } }), /^configs 的 c 只许写 content/],
    [(b) => JSON.stringify({ ...b, configs: { c: { content: 'x', external: true } } }), /^configs 的 c 只许写 content.*external/],
    [svc({ configs: [{ source: 'nope', target: '/x' }] }), /^crm-app 引用的 configs nope 不是写在编排里的内容/],
    [(b) => JSON.stringify({ ...b, include: ['x'] }), /^编排顶层有不认识的项 include/],
    [(b) => JSON.stringify({ ...b, models: { m: {} } }), /^编排顶层有不认识的项 models/],
    [topVol('crm-kyc', { name: 'crm-kyc', external: true }), /^数据卷 crm-kyc 是 external/],
    [topVol('crm-kyc', { name: 'someone-else' }), /^数据卷 crm-kyc 的 name 是 someone-else/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { driver: 'host' } } }), /^网络 crm-net 的 driver 是 host/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { external: true } } }), /^网络 crm-net 是 external/],
    [svc({ network_mode: 'container:abc' }), /^crm-app 用了 network_mode: container:abc/],
    [svc({ network_mode: 'service:evil' }), /network_mode: service:evil/],
    [svc({ pid: 'service:mysql' }), /^crm-app 的 pid 是 service:mysql，只许不写/],
    [svc({ ipc: 'container:x' }), /^crm-app 的 ipc 是 container:x/],
    [svc({ security_opt: ['seccomp=/tmp/x.json'] }), /^crm-app 的 security_opt seccomp=\/tmp\/x\.json 不许/],
    [svc({ use_api_socket: true }), /^crm-app 开了 use_api_socket/],
    [svc({ gpus: 'all' }), /挂了宿主机设备/],
    [svc({ post_start: [{ command: 'id', privileged: true }] }), /^crm-app 有不认识的配置项 post_start/],
    [svc({ provider: { type: 'x' } }), /不认识的配置项 provider/],
    [svc({ runtime: 'x' }), /不认识的配置项 runtime/],
    [svc({ cgroup_parent: '/' }), /不认识的配置项 cgroup_parent/],
    [svc({ deploy: { resources: { reservations: { devices: [{ capabilities: ['gpu'] }] } } } }), /不认识的配置项 deploy/],
    // crm-a-batch#3#10（#305 复审第 2 轮）：整份配置逐层按白名单核，同类入口一次过完
    [svc({ env_file: [{ path: '/etc/other/.env' }] }), /^crm-app 用了 env_file/, '🔴1 env_file（老版本 compose 解析后还留着的样子）'],
    [svc({ label_file: ['/etc/x'] }), /^crm-app 用了 label_file/],
    [svc({ build: { context: '/' } }), /crm-app 带了 build/, '🟡1 build（两种模式都拒）'],
    [svc({ build: { context: '.', dockerfile_inline: 'FROM x' } }), /带了 build/],
    [svc({ pull_policy: 'build' }), /^crm-app 的 pull_policy 是 build/],
    [svc({ profiles: ['hidden'] }), /^crm-app 带了 profiles/],
    [svc({ develop: { watch: [{ path: '/etc', action: 'sync', target: '/x' }] } }), /不认识的配置项 develop/],
    [svc({ extends: { service: 'x' } }), /不认识的配置项 extends/],
    [svc({ container_name: 'other-project-db' }), /不认识的配置项 container_name/],
    [svc({ external_links: ['other_db'] }), /不认识的配置项 external_links/],
    [svc({ links: ['x'] }), /不认识的配置项 links/],
    [svc({ sysctls: { 'net.ipv4.ip_forward': 1 } }), /不认识的配置项 sysctls/],
    [svc({ oom_kill_disable: true }), /不认识的配置项 oom_kill_disable/],
    [svc({ group_add: ['docker'] }), /不认识的配置项 group_add/],
    [svc({ storage_opt: { size: '1G' } }), /不认识的配置项 storage_opt/],
    [svc({ security_opt: ['no-new-privileges:false'] }), /security_opt no-new-privileges:false 不许/, '🟢1 只许两种精确写法'],
    [svc({ security_opt: ['no-new-privileges-x'] }), /security_opt no-new-privileges-x 不许/],
    [svc({ logging: { driver: 'syslog', options: { 'syslog-address': 'tcp://1.2.3.4:514' } } }), /^crm-app 的 logging.driver 是 syslog/, '🟢2'],
    [svc({ logging: { driver: 'json-file', options: { 'max-size': { x: 1 } } } }), /logging.options.max-size 写法读不懂/],
    [svc({ logging: { driver: 'json-file', fluentd: 1 } }), /logging 有不认识的配置项 fluentd/],
    [svc({ healthcheck: { test: ['CMD', 'true'], evil: 1 } }), /healthcheck 有不认识的配置项 evil/],
    [svc({ depends_on: { 'other-db': { condition: 'service_started' } } }), /依赖的 other-db 不是 crm 的服务/],
    [svc({ depends_on: { mysql: { condition: 'service_started', x: 1 } } }), /depends_on.mysql 有不认识的配置项 x/],
    [svc({ environment: { A: { nested: 1 } } }, 'mysql'), /^mysql 的 environment 写法读不懂/],
    [svc({ ulimits: { nofile: { soft: 1, hard: 2, x: 3 } } }), /ulimits.nofile 写法读不懂/],
    [svc({ networks: { 'other-net': null } }), /接的网络 other-net 不是编排里自己的网络/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': {} }, services: { ...b.services, 'crm-app': { ...b.services['crm-app'], networks: { 'crm-net': { driver_opts: { x: 1 } } } } } }), /networks.crm-net 有不认识的配置项 driver_opts/],
    [svc({ ports: [{ target: 8080, published: '8080', host_ip: '127.0.0.1', x: 1 }] }), /ports 有不认识的配置项 x/],
    [svc({ configs: [{ source: 'nope', target: '/x', file: '/etc/shadow' }] }), /configs 有不认识的配置项 file/],
    [mount({ type: 'bind', source: join(home, 'tls'), target: '/t', read_only: true, bind: { propagation: 'rshared' } }), /目录挂载 \S+ 有不认识的配置项 propagation/],
    [mount({ type: 'bind', source: join(home, 'tls'), target: '/t', read_only: true, bind: { selinux: 'z' } }), /有不认识的配置项 selinux/],
    [mount({ type: 'volume', source: 'crm-kyc', target: '/k', volume: { subpath: '../../' } }), /数据卷挂载 crm-kyc 有不认识的配置项 subpath/],
    [mount({ type: 'volume', source: 'crm-kyc', target: '/k', bind: { create_host_path: true } }), /数据卷挂载 crm-kyc 带了 bind/],
    [mount({ type: 'tmpfs', source: '/etc', target: '/k' }), /tmpfs 挂载带了 source/],
    [mount({ type: 'volume', source: 'crm-kyc', target: '/k', consistency: 'x' }), /挂载 \/k 有不认识的配置项 consistency/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { name: 'other_project_net' } } }), /^网络 crm-net 的 name 是 other_project_net/, '🟡2 网络 name'],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { ipam: { driver: 'evil' } } } }), /ipam.driver 只许默认/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { ipam: { options: { x: 1 } } } } }), /ipam 有不认识的配置项 options/],
    [(b) => JSON.stringify({ ...b, networks: { 'crm-net': { evil: 1 } } }), /网络 crm-net 有不认识的配置项 evil/],
    [topVol('crm-kyc', { name: 'crm-kyc', evil: 1 }), /数据卷 crm-kyc 有不认识的配置项 evil/],
    [(b) => JSON.stringify({ ...b, configs: { c: { content: 'x', template_driver: 'golang' } } }), /configs 的 c 只许写 content/],
    [(b) => JSON.stringify({ ...b, name: 'other' }), /项目名是 'other'/],
  ];
  for (const mode of ['production', 'staging']) {
    for (const [cfg, want, why] of bad) assert.match(chk(cfg(mkBase(mode)), mode, home), want, `${mode}：${why ?? want}`);
    // 正例：指向 crm 自己的服务、只读证书目录、只写 content 的 configs、no-new-privileges
    for (const ok of [svc({ ipc: 'service:mysql' }), svc({ security_opt: ['no-new-privileges:true'] }), svc({ security_opt: ['no-new-privileges'] }), svc({ cgroup: 'private' }),
      svc({ pull_policy: 'always' }), svc({ logging: { driver: 'local', options: { 'max-size': '10m' } } }), svc({ healthcheck: { test: ['CMD', 'true'], interval: '5s' } }),
      svc({ depends_on: { mysql: { condition: 'service_healthy', required: true } } }), svc({ 'x-note': { anything: 1 } }),
      // 老版本 compose（2.24）解析后 environment 是列表写法：统一成字典再核
      (b) => { const c = structuredClone(b); const e = c.services['crm-app'].environment; c.services['crm-app'].environment = Object.entries(e).map(([k, v]) => `${k}=${v}`); return JSON.stringify(c); },
      (b) => JSON.stringify({ ...b, configs: { c: { name: 'crm_c', content: 'x' } }, services: { ...b.services, mysql: { ...b.services.mysql, configs: [{ source: 'c', target: '/x' }] } } })]) {
      assert.match(chk(ok(mkBase(mode)), mode, home), /^OK /, `${mode} 正例`);
    }
  }
  // 审查员的实测：叠一个文件用 x- 锚点把 ./crm 挂进容器 → 真 docker compose 解析后拒
  const evilHome = prodHome({ ...PUB, CRM_COOKIE_SECURE: 'true' });
  writeFileSync(join(evilHome, 'compose.yml'), readFileSync(join(dirname(CRM), 'compose.prod.yml')));
  writeFileSync(join(evilHome, 'evil.yml'), 'x-m: &m\n  - ./crm:/hostcrm\nservices:\n  crm-app:\n    volumes: *m\n');
  const evil = spawnSync('docker', ['compose', '-p', 'crm', '-f', join(evilHome, 'compose.yml'), '-f', join(evilHome, 'evil.yml'), '--env-file', join(evilHome, '.env'), 'config', '--format', 'json'], { encoding: 'utf8', env: clean });
  assert.equal(evil.status, 0, evil.stderr);
  assert.match(chk(evil.stdout, 'production', evilHome), /^crm-app 挂了宿主机路径 \S+\/crm（只许 /);
  // 软链：家目录里的软链指到家目录以外 → 按真实路径算，拒
  symlinkSync('/etc', join(home, 'link'));
  assert.match(chk(mount({ type: 'bind', source: join(home, 'link'), target: '/x' })(mkBase('production')), 'production', home), /挂了宿主机路径/);
});

test('B8-1 check_resolved 生产核对的拒绝路径：带 mt5-sim、profile 不是 prod、哪里写了 /sim/ 或 mt5-sim、带 build、缺服务 → 不通过；测试编排装在生产机上 → 不通过', () => {
  const chk = (cfg) => spawnSync('bash', ['-c', 'source "$1"; check_resolved 0 production', '_', CRM], { input: cfg, encoding: 'utf8' }).stdout.trim();
  assert.equal(chk(resolvedProd()), 'OK 合计 918 MB');
  assert.match(chk(resolved()), /mt5-sim/);
  assert.match(chk(resolvedProd({ 'crm-app': { environment: { SPRING_PROFILES_ACTIVE: 'staging' } } })), /crm-app 的 profile 只能是 prod/);
  assert.match(chk(resolvedProd({ 'mt-gateway': { environment: { SPRING_PROFILES_ACTIVE: 'prod', MT5_URL: 'http://mt5-sim:8095' } } })), /指向模拟器/);
  assert.match(chk(resolvedProd({ 'crm-app': { environment: { SPRING_PROFILES_ACTIVE: 'prod', CRM_HEARTBEAT_URL: 'http://x:8095/sim/heartbeat/staging' } } })), /指向模拟器/);
  assert.match(chk(resolvedProd({ web: { build: { context: '../web' }, mem_limit: 16 * MB, memswap_limit: 16 * MB } })), /带了 build/);
  assert.match(chk(resolvedProd({ redis: null })), /缺服务：redis/);
  // 生产不用本机构建的镜像（compose.prod.yml 的镜像变量按 check-images 的规矩带 crm-…:local 默认值，.env 没填时解析出来就是它）
  assert.match(chk(resolvedProd({ 'crm-app': { image: 'crm-app:local' } })), /crm-app 的镜像是 crm-app:local：生产不用本机构建的镜像/);
  assert.match(chk(resolvedProd({ web: { image: '' } })), /web 的镜像是 空/);
  // #163 审查 🟡8：只认 :production 或钉死的 digest；staging、latest、不写标签、别的镜像名都拒绝（合 staging 后实现换成 B8-3 的，
  // 提示文字跟着改；仓库前缀只认 PROD_IMAGE_REGISTRY 是 #170 复审 🟡4 的规定，原来这里放行的 127.0.0.1:5000/crm-app:production 现在按设计拒绝，下面 B8-3 的用例核）
  for (const bad of ['ghcr.io/dollar3651314/crm-app:staging', 'ghcr.io/dollar3651314/crm-app:latest', 'ghcr.io/dollar3651314/crm-app', 'ghcr.io/dollar3651314/crm-app:production-old', 'ghcr.io/dollar3651314/crm-web:production', 'ghcr.io/x/crm-app@sha256:abc', '127.0.0.1:5000/crm-app:production'])
    assert.match(chk(resolvedProd({ 'crm-app': { image: bad } })), /crm-app 的镜像是 .*生产机只认 ghcr\.io\/dollar3651314\/crm-app:production 标签/, bad);
  for (const ok of ['ghcr.io/dollar3651314/crm-app:production', `ghcr.io/dollar3651314/crm-app@sha256:${'a'.repeat(64)}`, `sha256:${'b'.repeat(64)}`])
    assert.match(chk(resolvedProd({ 'crm-app': { image: ok } })), /^OK /, ok);
  // 测试环境的核对不认 prod（原来的白名单不变）
  const stg = spawnSync('bash', ['-c', 'source "$1"; check_resolved 0', '_', CRM], { input: resolvedProd(), encoding: 'utf8' }).stdout;
  assert.match(stg, /profile 只能是/);
});

test('B8-5（07 页第 4 节第 2 条）check_resolved 对外端口：只有 web 的 80、443 能对外；mt-gateway、MySQL、Redis、crm-app 映射到公网 / 所有地址、web 开别的端口、network_mode: host → 不通过；映射到 127.0.0.1 / ::1 的照常通过（测试、生产两种都查）', () => {
  const chk = (cfg, mode = 'production') => spawnSync('bash', ['-c', `source "$1"; check_resolved 0 ${mode}`, '_', CRM], { input: cfg, encoding: 'utf8' }).stdout.trim();
  const port = (host_ip, published, target = published) => ({ mode: 'ingress', host_ip, target: Number(target), published: String(published), protocol: 'tcp' });
  const web = (ports) => ({ web: { image: 'ghcr.io/dollar3651314/crm-web:production', mem_limit: 16 * MB, memswap_limit: 16 * MB, ports } });
  // 生产：本机 8081 + 公网 80、443（compose.prod.yml + compose.public.yml 叠起来的样子）
  assert.equal(chk(resolvedProd(web([port('127.0.0.1', 8081, 80), port('0.0.0.0', 80), port('0.0.0.0', 443)]))), 'OK 合计 918 MB');
  assert.equal(chk(resolvedProd(web([port('::1', 8081, 80), port('', 80), port('[::]', 443)]))), 'OK 合计 918 MB');
  // CI 主流程 80 / 443 被占时（scripts/ci-web-ports.sh）改成本机高端口：照常通过
  assert.equal(chk(resolvedProd(web([port('127.0.0.1', 8081, 80), port('127.0.0.1', 28080, 80), port('127.0.0.1', 28443, 443)]))), 'OK 合计 918 MB');
  // 绕过：数据库、Redis、网关、crm-app 上公网（写 0.0.0.0、不写 host_ip、写公网 IP 都算）
  for (const [svc, tgt] of [['mysql', 3306], ['redis', 6379], ['mt-gateway', 8090], ['crm-app', 8080]]) {
    for (const hip of ['0.0.0.0', '', '203.0.113.7', '::']) {
      const cfg = JSON.parse(resolvedProd());
      cfg.services[svc].ports = [port(hip, tgt)];
      assert.match(chk(JSON.stringify(cfg)), new RegExp(`${svc} 把端口 ${tgt} 映射到了 .*对外只许 web 的 80、443`), `${svc} ${hip}`);
    }
    // 反例（#175 审查：变异 MJ2"只看端口号、不看是不是 web"必须被抓）：别的服务把 80、443 原样映射到公网
    for (const p of [80, 443]) {
      const pub80 = JSON.parse(resolvedProd());
      pub80.services[svc].ports = [port('0.0.0.0', p)];
      assert.match(chk(JSON.stringify(pub80)), new RegExp(`${svc} 把端口 ${p} 映射到了 0\\.0\\.0\\.0:${p}`), `${svc} 公网 ${p}:${p}`);
    }
    const loop = JSON.parse(resolvedProd());
    loop.services[svc].ports = [port('127.0.0.1', tgt)];
    assert.equal(chk(JSON.stringify(loop)), 'OK 合计 918 MB', `${svc} 只映射到本机`);
  }
  // 绕过：web 开 80、443 以外的口，或把 80 接到容器的别的端口，或随机端口；CRM_WEB_PORT 写成 0.0.0.0:8081
  assert.match(chk(resolvedProd(web([port('0.0.0.0', 8081, 80)]))), /web 把端口 80 映射到了 0\.0\.0\.0:8081/);
  assert.match(chk(resolvedProd(web([port('0.0.0.0', 443, 80)]))), /web 把端口 80 映射到了 0\.0\.0\.0:443/);
  assert.match(chk(resolvedProd(web([port('0.0.0.0', '', 80)]))), /随机端口/);
  // 反例（#175 复审 🟡1：变异"放宽成 80/443/8443"或"放宽成 80/443/8080"必须被抓）：web 原样开 8443、8080 到公网也拒
  assert.match(chk(resolvedProd(web([port('0.0.0.0', 8443)]))), /web 把端口 8443 映射到了 0\.0\.0\.0:8443/);
  assert.match(chk(resolvedProd(web([port('0.0.0.0', 8080)]))), /web 把端口 8080 映射到了 0\.0\.0\.0:8080/);
  // 绕过：network_mode: host；端口写成读不懂的样子
  assert.match(chk(resolvedProd({ redis: { mem_limit: 10 * MB, memswap_limit: 10 * MB, network_mode: 'host' } })), /redis 用了 network_mode: host/);
  assert.match(chk(resolvedProd(web(['0.0.0.0:80:80']))), /端口写法读不懂/);
  // 测试环境同一条规矩（compose.yml 的 web 默认 127.0.0.1:8081）
  assert.match(chk(resolved({ mysql: { mem_limit: 256 * MB, memswap_limit: 256 * MB, ports: [port('0.0.0.0', 3306)] } }), ''), /mysql 把端口 3306/);
  assert.match(chk(resolved({ web: { mem_limit: 16 * MB, memswap_limit: 16 * MB, ports: [port('127.0.0.1', 8081, 80)] } }), ''), /^OK/);
});

test('B8-3（B8-1 复审 🟡8、#170 复审 🟡4）生产配置的 crm update 只认 ghcr.io/dollar3651314 的 :production 标签或回滚钉住的 digest：:staging、提交号、prod-<提交号>、别的仓库名、别的仓库前缀、没有仓库名、换了服务的镜像 → 拒绝', () => {
  const chk = (cfg) => spawnSync('bash', ['-c', 'source "$1"; check_resolved 0 production', '_', CRM], { input: cfg, encoding: 'utf8' }).stdout.trim();
  const sha = 'a'.repeat(40);
  const dig = 'b'.repeat(64);
  for (const img of ['ghcr.io/dollar3651314/crm-app:staging', `ghcr.io/dollar3651314/crm-app:${sha}`, `ghcr.io/dollar3651314/crm-app:prod-${sha}`, 'ghcr.io/dollar3651314/crm-app',
    'ghcr.io/dollar3651314/crm-app:latest', 'ghcr.io/dollar3651314/crm-web:production', 'ghcr.io/dollar3651314/crm-app:production-old', `ghcr.io/dollar3651314/crm-app@sha256:${dig.slice(1)}`,
    // #170 复审 🟡4：仓库前缀不对、没有仓库名；digest 是别的仓库或别的服务
    'docker.io/x/crm-app:production', 'crm-app:production', 'ghcr.io/someone/crm-app:production', 'ghcr.io/dollar3651314/x/crm-app:production',
    'evil.example/ghcr.io/dollar3651314/crm-app:production', `docker.io/x/crm-app@sha256:${dig}`, `ghcr.io/dollar3651314/crm-web@sha256:${dig}`]) {
    assert.match(chk(resolvedProd({ 'crm-app': { image: img } })), /crm-app 的镜像是 .*生产机只认 ghcr\.io\/dollar3651314\/crm-app:production 标签/, img);
  }
  assert.match(chk(resolvedProd({ 'mt-gateway': { image: 'ghcr.io/dollar3651314/crm-mt-gateway:staging' } })), /mt-gateway 的镜像是 .*crm-mt-gateway:production/);
  assert.match(chk(resolvedProd({ web: { image: 'ghcr.io/dollar3651314/crm-web:staging' } })), /web 的镜像是 .*crm-web:production/);
  // 通过：:production 标签；回滚钉的仓库 digest、本机镜像号（crm rollback 写进 compose.rollback.yml 的两种）
  for (const img of ['ghcr.io/dollar3651314/crm-app:production', `ghcr.io/dollar3651314/crm-app@sha256:${dig}`, `sha256:${dig}`]) {
    assert.equal(chk(resolvedProd({ 'crm-app': { image: img } })), 'OK 合计 918 MB', img);
  }
});

test('B8-1 crm setup（生产机）：逐项隐藏输入，值只写进 .env、屏幕上一个都不出现；后台地址按域名写；启动检查只说"通过"', () => {
  const home = prodHome({}, { setup: false });
  const d = fakeDocker();
  const input = SETUP_ORDER.map((k) => FAKE_SETUP[k]).join('\n') + '\n';
  const r = b8(['setup'], { d, home, input });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const env = envOf(home);
  for (const k of SETUP_ORDER) assert.equal(env[k], FAKE_SETUP[k], k);
  assert.equal(env.CRM_ADMIN_URL, 'https://crm.brand.example.com/admin');
  for (const v of Object.values(FAKE_SETUP)) assert.ok(!(r.stdout + r.stderr).includes(v), `屏幕上出现了填进去的值：${v}`);
  assert.match(r.stdout, /启动检查：通过/);
  assert.equal(statSync(join(home, '.env')).mode & 0o777, 0o600);
  assert.equal(d.calls(), '', 'setup 不碰容器');
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.env')), ['.env'], '不留临时文件');
  // 再跑一次：全部回车 = 全部保留，只显示"已填"
  const r2 = b8(['setup'], { d, home, input: '\n'.repeat(SETUP_ORDER.length) });
  assert.equal(r2.status, 0);
  assert.equal((r2.stdout.match(/已填。回车保留/g) || []).length, SETUP_ORDER.length);
  assert.deepEqual(envOf(home), env);
  for (const v of Object.values(FAKE_SETUP)) assert.ok(!r2.stdout.includes(v));
});

test('B8-1 crm setup 拒绝和格式核对：没有终端 / 不是 root / 带参数 → 退出码 2、.env 不动；格式不对的不写（3 次都错就跳过）、不打印输入；缺的只列变量名', () => {
  const home = prodHome({}, { setup: false });
  const before = readFileSync(join(home, '.env'), 'utf8');
  const d = fakeDocker();
  const no = b8(['setup'], { d, home, input: 'x\n', tty: false });
  assert.equal(no.status, 2, no.stdout);
  assert.equal(d.calls(), '');
  assert.match(no.stdout, /没有终端/);
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), before);
  const nr = b8(['setup'], { fake: sys({ ruid: 1000 }), d, home, input: 'x\n' });
  assert.equal(nr.status, 2);
  assert.equal(d.calls(), '');
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), before);
  const arg = b8(['setup', 'MT5_MANAGER_PASSWORD=x'], { d, home });
  assert.equal(arg.status, 2);
  assert.equal(readFileSync(join(home, '.env'), 'utf8'), before, '值不许从命令行参数进来');
  // MT5_URL 指向模拟器、三次都错 → 跳过；Manager 账号先错（字母）后对；其余回车跳过
  const wrong = ['http://mt5-sim:8095', 'ftp://x', 'https://127.0.0.1:8095/x', 'abc', '2002'];
  const r = b8(['setup'], { d, home, input: wrong.join('\n') + '\n' + '\n'.repeat(SETUP_ORDER.length) });
  assert.equal(r.status, 0, r.stdout);
  const env = envOf(home);
  assert.ok(!env.MT5_URL, '三次都错：没写');
  assert.equal(env.MT5_MANAGER_LOGIN, '2002');
  assert.match(r.stdout, /MT5_URL：3 次都不对，跳过/);
  for (const w of wrong) assert.ok(!r.stdout.includes(w), `打印了输入：${w}`);
  assert.match(r.stdout, /启动检查：不通过；缺 MT5_URL MT5_MANAGER_PASSWORD CRM_TOPUP_URL .* CRM_DOMAIN/);
  assert.equal(d.calls(), '');
});

test('B8-1 crm setup（测试环境）：只问 SECURITY_ALERT_EMAILS（外部都是替身），假地址 example.test 不收', () => {
  const home = homeWithEnv({});
  const d = fakeDocker();
  const r = b8(['setup'], { d, home, input: 'x@crm.example.test\nops@company.example.com\n' });
  assert.equal(r.status, 0, r.stdout);
  assert.equal(envOf(home).SECURITY_ALERT_EMAILS, 'ops@company.example.com');
  assert.doesNotMatch(r.stdout, /MT5_|TOPUP/);
  assert.equal(d.calls(), '');
});

test('B8-1 生产配置的 update：外部密钥没填 → 跳过并说"用 crm setup 填"、不碰容器；填齐后只拉、只换三个应用容器（没有 mt5-sim），按生产规则核对', () => {
  const d0 = fakeDocker('', resolvedProd());
  const r0 = update(prodHome({}, { setup: false }), d0);
  assert.equal(r0.status, 0);
  assert.match(r0.stdout, /跳过：.env 还没填 MT5_URL .*CRM_DOMAIN（外部的用 sudo crm setup 填）/);
  assert.equal(d0.calls(), '');
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const r = update(prodHome(), d);
  assert.equal(r.status, 0, r.stdout);
  const calls = composeCalls(d);
  assert.match(calls[1], /pull mt-gateway crm-app web$/);
  assert.match(calls[2], /up -d --no-deps --wait --wait-timeout 240 mt-gateway crm-app web$/);
  for (const c of calls) assert.doesNotMatch(c, /mt5-sim/);
  // 测试编排（带 mt5-sim）装到了生产机上 → 拒绝，不碰容器
  const d2 = fakeDocker('crm-crm-app-1 crm\n', resolved());
  const r2 = update(prodHome(), d2);
  assert.equal(r2.status, 2, r2.stdout);
  assert.match(r2.stdout, /生产编排里不能有 mt5-sim/);
  onlyPs(d2);
});

test('crm-prod-first-start#1 ①：update 先 --wait 等 mysql、redis 健康（默认上限 300 秒，CRM_DB_WAIT_S 可改），再起 crm-app', () => {
  const d = fakeDocker('crm-crm-app-1\n');
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 0, r.stdout);
  const calls = composeCalls(d);
  assert.match(calls[0], /up -d --no-recreate --wait --wait-timeout 300 mysql redis$/);
  assert.ok(calls.findIndex((c) => / --no-deps --wait /.test(c)) > 0, '换 crm-app 在等库之后');
  const d2 = fakeDocker('crm-crm-app-1\n');
  assert.equal(update(homeWithEnv({}), d2, { CRM_DB_WAIT_S: '45' }).status, 0);
  assert.match(composeCalls(d2)[0], /--wait-timeout 45 mysql redis$/);
});

test('crm-prod-first-start#1 ①：mysql / redis 等不到健康 → 写实话的告警（数据库，不是 crm-app）、退出码 3、不往下换 crm-app（反向）', () => {
  const d = fakeDocker('crm-crm-app-1\n', resolved(), { fail: '--no-recreate --wait' });
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 3, r.stdout);
  assert.match(r.stdout, /告警：数据库 \/ Redis（mysql、redis）的健康检查没通过：等到第 [01] 秒就失败了（上限 300 秒，没等满），有容器中途变 unhealthy 或退出；没往下换 crm-app/);
  assert.doesNotMatch(d.calls(), / pull |--no-deps/, '没拉镜像、没换 crm-app');
  assert.doesNotMatch(r.stdout, /更新完成/);
  // 生产配置下也进告警队列（会发邮件，不静默）
  const home = prodHome();
  const dp = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { fail: '--no-recreate --wait' });
  assert.equal(update(home, dp).status, 3);
  assert.doesNotMatch(dp.calls(), / pull |--no-deps/, '生产配置下同样没往下换');
  const q = readFileSync(join(home, '.ops-queue'), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  assert.equal(q[0].body.alerts[0].kind, 'health');
  assert.match(q[0].body.alerts[0].detail, /数据库 \/ Redis/);
  // crm-prod-first-start#2（#246 审查 🟡2）：带 cause，后台按它写标题（不再写成"换镜像后健康检查没通过"）
  assert.equal(q[0].body.alerts[0].cause, 'db-exited');
});

test('crm-prod-first-start#1 ②：等满上限才失败 → 告警写"等满上限 N 秒"（和"中途失败"分开）', () => {
  const d = fakeDocker('crm-crm-app-1\n', resolved(), { fail: '--no-deps --wait' });
  const r = update(homeWithEnv({}), d, { CRM_HEALTH_WAIT_S: '0' });
  assert.equal(r.status, 3, r.stdout);
  assert.match(d.calls(), /--no-deps --wait --wait-timeout 0 /, '失败的是换 crm-app 那次');
  assert.doesNotMatch(d.calls(), /\b(down|stop|rm|kill)\b/);
  assert.match(r.stdout, /健康检查没通过：等满上限 0 秒（实际等了 \d+ 秒）/);
  assert.doesNotMatch(r.stdout, /没等满/);
});

test('B8-1 R7 第一次启动（一个 crm-app 容器都没有过）：等 CRM_FIRST_WAIT_S（默认 900 秒）；之后照旧 240', () => {
  const d = fakeDocker('', resolvedProd(), { noApp: true });
  const r = update(prodHome(), d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /第一次启动/);
  assert.match(composeCalls(d)[2], /--wait-timeout 900 /);
});

test('B8-1 R9 生产配置下 update 的告警记进 .ops-queue（同一类同一小时一条），下一次成功更新后报给 crm-app 发邮件、清掉；报不进去（回 404：旧版本没有这个接口）就留着；测试环境不记', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  // 换镜像后健康检查没过 → 告警进队列，退出码 3
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { fail: '--no-deps --wait' });
  assert.equal(update(home, d).status, 3);
  assert.match(d.calls(), /--wait/, '真的换过镜像、等过健康');
  assert.equal(update(home, d).status, 3);
  assert.ok(existsSync(q));
  const lines = readFileSync(q, 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  assert.equal(lines.length, 1, '同一类同一小时只留一条');
  assert.equal(lines[0].path, '/internal/ops/deploy-alerts');
  assert.equal(lines[0].body.alerts[0].kind, 'health');
  assert.match(lines[0].body.alerts[0].detail, /健康检查没通过/);
  assert.equal(lines[0].body.alerts[0].cause, 'app-exited', 'crm-prod-first-start#2：换应用那次中途失败');
  assert.equal(statSync(q).mode & 0o777, 0o600);
  assert.deepEqual(resetCalls(d), [], 'crm-app 不健康时不报');
  // crm-app 回 404（回滚到了旧版本）→ 留着
  const d404 = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { exec: 'HTTP/1.1 404 \r\n\r\n{}' });
  assert.equal(update(home, d404).status, 0);
  assert.deepEqual(resetCalls(d404), ['/internal/ops/deploy-alerts']);
  assert.ok(existsSync(q), '没报进去就留着');
  // 成功一次 → 报进去、清掉
  const ok = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const r = update(home, ok);
  assert.equal(r.status, 0, r.stdout);
  assert.deepEqual(resetCalls(ok), ['/internal/ops/deploy-alerts']);
  assert.equal(ok.execIn().at(-1).alerts[0].kind, 'health');
  assert.ok(!existsSync(q));
  // 测试环境：只打印和写系统日志，不记队列（别的项目轮流用机器是常态）
  const sh = homeWithEnv({});
  const ds = fakeDocker('crm-crm-app-1\n', resolved(), { fail: '--no-deps --wait' });
  assert.equal(update(sh, ds).status, 3);
  assert.ok(!existsSync(join(sh, '.ops-queue')));
});

test('B8-1 R4 update 换完读 crm-app 的 /actuator/health：恢复数据待确认（RESTORE_PENDING）→ 提醒 restore-confirm；正常不提醒', () => {
  const d = fakeDocker('crm-crm-app-1 crm\n', resolved(), { exec: 'HTTP/1.1 200 \r\n\r\n{"status":"RESTORE_PENDING","components":{"restore":{"status":"RESTORE_PENDING"}}}' });
  const r = update(homeWithEnv({}), d);
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /提醒：恢复数据待确认/);
  assert.match(d.calls(), /GET \/actuator\/health/);
  assert.doesNotMatch(update(homeWithEnv({}), fakeDocker('crm-crm-app-1 crm\n')).stdout, /恢复数据待确认/);
});

// ---- crm operators ----
const consoleRoot = (o = {}) => sys({ luid: '0', tty: TTY1, procs: CONSOLE_CHAIN, logs: {}, ...o });
const FP_NEW = FP('amosNewKey');

test('B8-1 crm operators add-temp / remove-temp（13.4 应急入口）：控制台 root 才能加删；临时行 1 小时内能过名单（reset-2fa 用新钥匙）、到期自动失效；加删都报高危审计；没删 → update 提醒', () => {
  const fake = consoleRoot();
  const home = tmp('crm-home-');
  const d = fakeDocker('crm-crm-app-1 crm\n');
  const add = b8(['operators', 'add-temp', 'amos', 'Amos', FP_NEW], { fake, d, home, extra: 'now_epoch() { echo 1000; };' });
  assert.equal(add.status, 0, add.stdout + add.stderr);
  const tmpFile = readFileSync(fake.replace('fake.sh', 'operators.temp'), 'utf8');
  assert.equal(tmpFile, `amos Amos ${FP_NEW} 4600\n`);
  assert.deepEqual(resetCalls(d), ['/internal/ops/server-audit']);
  const a = d.execIn().at(-1);
  assert.equal(a.command, 'operators add-temp');
  assert.equal(a.operator, 'Amos');
  assert.equal(a.identity.path, 'console-root');
  // SSH 用新钥匙登录：名单里没有，临时行有 → 放行（时刻 1000 < 4600）；到期后（5000）→ 拒绝
  const sshNew = sys({ logs: { 70: accepted('amos', FP_NEW) } }).replace(/$/, '');
  writeFileSync(sshNew.replace('fake.sh', 'operators.temp'), tmpFile);
  const d2 = fakeDocker('crm-crm-app-1 crm\n');
  const ok = b8(RESET, { fake: sshNew, d: d2, home, extra: 'now_epoch() { echo 1000; };' });
  assert.equal(ok.status, 0, ok.stdout);
  assert.deepEqual(resetCalls(d2), ['/internal/ops/reset-2fa']);
  const d3 = fakeDocker('crm-crm-app-1 crm\n');
  const late = b8(RESET, { fake: sshNew, d: d3, home, extra: 'now_epoch() { echo 5000; };' });
  assert.equal(late.status, 1, late.stdout);
  assert.match(late.stdout, /不是允许名单里给 amos 登记的/);
  assert.deepEqual(resetCalls(d3), ['/internal/ops/refused'], '到期后不重置');
  // list：显示名单和临时行（剩几分钟）
  const l = b8(['operators', 'list'], { fake, d, home, extra: 'now_epoch() { echo 1000; };' });
  assert.equal(l.status, 0);
  assert.match(l.stdout, new RegExp(`amos Amos ${FP_AMOS.replace(/[+/]/g, '\\$&')}`));
  assert.match(l.stdout, /临时允许名单 .*\n {2}amos Amos SHA256:\S+（还有 60 分钟）/);
  // 没删：update 每次提醒（测试环境只打印；生产另报邮件，见上一条）
  const hu = homeWithEnv({});
  ensureCompose(hu);
  const du = fakeDocker('crm-crm-app-1\n');
  const ur = spawnSync('bash', ['-c', `source "$1"; source "$2"; shift 2; main "$@"`, '_', CRM, fake, 'update'], { env: { ...process.env, ...CLEAN_ENV, CRM_HOME: hu, CRM_MEMINFO: join(hu, 'meminfo'), PATH: `${du.bin}:${process.env.PATH}` }, encoding: 'utf8' });
  assert.match(ur.stdout, /临时允许名单还有 1 行没删/);
  // remove-temp
  const d4 = fakeDocker('crm-crm-app-1 crm\n');
  const rm = b8(['operators', 'remove-temp'], { fake, d: d4, home });
  assert.equal(rm.status, 0, rm.stdout);
  assert.ok(!existsSync(fake.replace('fake.sh', 'operators.temp')));
  assert.deepEqual(resetCalls(d4), ['/internal/ops/server-audit']);
  assert.equal(d4.execIn().at(-1).command, 'operators remove-temp');
});

test('B8-1 crm operators 拒绝：SSH 登录的（哪怕在名单里、sudo）不能 add-temp / remove-temp；格式不对的登录名、姓名、指纹；没有终端 → 退出码 1、不写临时名单；不是 root → 2', () => {
  const home = tmp('crm-home-');
  for (const [fake, args, why] of [
    [sys(), ['operators', 'add-temp', 'amos', 'Amos', FP_NEW], /只许从云厂商控制台用 root 登录后执行/],
    [sys({ luid: '0', logs: {} }), ['operators', 'add-temp', 'root', 'Amos', FP_NEW], /只许从云厂商控制台/],
    [sys(), ['operators', 'remove-temp'], /只许从云厂商控制台/],
    [consoleRoot(), ['operators', 'add-temp', 'Amos!', 'Amos', FP_NEW], /登录名格式不对/],
    [consoleRoot(), ['operators', 'add-temp', 'amos', 'A m', FP_NEW], /姓名不能有空格/],
    [consoleRoot(), ['operators', 'add-temp', 'amos', 'Amos', 'SHA256:short'], /公钥指纹要是/],
  ]) {
    const d = fakeDocker('crm-crm-app-1 crm\n');
    const r = b8(args, { fake, d, home });
    assert.equal(r.status, 1, `${args.join(' ')}：${r.stdout}`);
    assert.match(r.stdout, why);
    assert.ok(!existsSync(fake.replace('fake.sh', 'operators.temp')), '没写临时名单');
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  }
  const fake = consoleRoot();
  const d = fakeDocker('crm-crm-app-1 crm\n');
  const nt = b8(['operators', 'add-temp', 'amos', 'Amos', FP_NEW], { fake, d, home, tty: false });
  assert.equal(nt.status, 1);
  assert.ok(!existsSync(fake.replace('fake.sh', 'operators.temp')));
  const d2 = fakeDocker();
  const nr = b8(['operators', 'list'], { fake: sys({ ruid: 1000 }), d: d2, home });
  assert.equal(nr.status, 2);
  assert.equal(d2.calls(), '');
  const bad = b8(['operators', 'grant', 'x'], { fake, d: d2, home });
  assert.equal(bad.status, 2);
  assert.equal(d2.calls(), '');
});

// ---- crm rollback ----
const REF = (c) => `ghcr.io/dollar3651314/crm-app@sha256:${c.repeat(64)}`;
function rollbackHome() {
  const home = prodHome();
  const line = (at, rev, v, c) => `${at}\t${rev}\tV${v}\tmt-gateway=${REF(c).replace('crm-app', 'crm-mt-gateway')} crm-app=${REF(c)} web=${REF(c).replace('crm-app', 'crm-web')}\n`;
  writeFileSync(join(home, '.releases'), line('2026-12-20T10:00:00', 'aaaaaaa1111', 58, 'a') + line('2026-12-21T10:00:00', 'bbbbbbb2222', 60, 'b') + line('2026-12-22T10:00:00', 'ccccccc3333', 62, 'c'));
  return home;
}
// 假 docker 认不出正在跑的镜像（container inspect 没输出）：现在跑的 = "无"，回滚目标 = 最新一条
test('B8-1 crm rollback：不带 --confirm 只打印计划（新旧版本、迁移只进不退 V61～V62）、不碰容器；带 --confirm 钉到旧版本 digest、暂停自动更新、起三个应用容器、报审计；之后 update 跳过；update --resume 恢复', () => {
  const home = rollbackHome();
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const plan = b8(['rollback', 'bbbbbbb', '--operator', 'Amos'], { d, home });
  assert.equal(plan.status, 2, plan.stdout);
  assert.match(plan.stdout, /回到 bbbbbbb2222（当时库迁移到 V60/);
  assert.match(plan.stdout, /确认就加 --confirm/);
  assert.equal(composeCalls(d).length, 0, '只打印计划');
  assert.ok(!existsSync(join(home, '.paused')));
  // 把"现在"定成 ccc（最新一条），没指定提交号 → 回到 bbb；迁移 V61～V62 不撤
  const cur = `service_image_ref() { case "$1" in mt-gateway) echo ${REF('c').replace('crm-app', 'crm-mt-gateway')} ;; crm-app) echo ${REF('c')} ;; web) echo ${REF('c').replace('crm-app', 'crm-web')} ;; esac; };`;
  const r = b8(['rollback', '--operator', 'Amos', '--confirm'], { d, home, extra: cur });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /现在的版本 ccccccc3333（库迁移到 V62）→ 回到 bbbbbbb2222/);
  assert.match(r.stdout, /迁移只进不退：V61～V62 留在库里/);
  const ov = readFileSync(join(home, 'compose.rollback.yml'), 'utf8');
  assert.match(ov, new RegExp(`crm-app:\\n {4}image: ${REF('b').replace(/[.]/g, '\\.')}`));
  assert.match(readFileSync(join(home, '.paused'), 'utf8'), /由 Amos 回滚到 bbbbbbb2222/);
  const up = composeCalls(d).at(-1);
  assert.match(up, /-f \S+\/compose\.public\.yml -f \S+\/compose\.rollback\.yml --env-file .* up -d --no-deps --wait --wait-timeout 240 mt-gateway crm-app web$/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/server-audit']);
  assert.equal(d.execIn().at(-1).command, 'rollback');
  // 暂停时 update 跳过、不碰容器
  const du = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const u = update(home, du);
  assert.match(u.stdout, /跳过：自动更新已暂停/);
  assert.equal(du.calls(), '');
  // restore 也叠回滚层（crm_dc），不会被换回 production 标签
  assert.match(spawnSync('bash', ['-c', 'source "$1"; crm_dc ps', '_', CRM], { env: { ...process.env, CRM_HOME: home, PATH: `${du.bin}:${process.env.PATH}` }, encoding: 'utf8' }).status === 0 ? du.calls() : '', /compose\.rollback\.yml/);
  // 恢复
  const dr = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const res = b8(['update', '--resume', '--operator', 'Amos'], { d: dr, home });
  assert.equal(res.status, 0, res.stdout + res.stderr);
  assert.ok(!existsSync(join(home, '.paused')));
  assert.ok(!existsSync(join(home, 'compose.rollback.yml')));
  assert.match(res.stdout, /更新完成，健康检查通过/);
  for (const c of composeCalls(dr)) assert.doesNotMatch(c, /compose\.rollback\.yml/);
  assert.equal(dr.execIn().find((b) => b.command)?.command, 'update --resume');
});

test('B8-1 crm rollback 拒绝：没 --operator / 不在名单 / 没有发布记录 / 提交号找不到或格式不对 / 正在恢复数据 / 部署锁被占 → 退出码 1、不写叠加文件、不暂停、不碰容器；没暂停时 update --resume 也拒绝', () => {
  for (const [args, why, prep, fake] of [
    [['rollback', '--confirm'], /--operator 必填/],
    [['rollback', '--operator', 'Bob', '--confirm'], /--operator 和允许名单/],
    [['rollback', '--operator', 'Amos', '--confirm'], /没有发布记录/, (h) => rmSync(join(h, '.releases'))],
    [['rollback', 'deadbee', '--operator', 'Amos', '--confirm'], /提交号 deadbee 没找到/],
    [['rollback', 'XYZ', '--operator', 'Amos', '--confirm'], /提交号要是/],
    [['rollback', '--operator', 'Amos', '--confirm'], /正在恢复数据/, (h) => writeFileSync(join(h, '.restoring'), '')],
    [['rollback', '--operator', 'Amos', '--confirm'], /登录名 bob 不在允许名单里/, null, sys({ luid: '1001', logs: { 70: accepted('bob', FP_BOB) } })],
  ]) {
    const home = rollbackHome();
    if (prep) prep(home);
    const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
    const r = b8(args, { fake: fake || sys(), d, home });
    assert.equal(r.status, 1, `${args.join(' ')}：${r.stdout}`);
    assert.match(r.stdout, why);
    assert.ok(!existsSync(join(home, 'compose.rollback.yml')) && !existsSync(join(home, '.paused')), '没写叠加文件、没暂停');
    assert.equal(composeCalls(d).length, 0);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  }
  // 部署锁被占（另一个进程拿着）
  const home = rollbackHome();
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const holder = spawnSync('bash', ['-c', `exec 9<"$1"; flock -n 9 || exit 9; source "$2"; source "$3"; have_tty() { return 0; }; shift 3; ( exec 9<&-; main "$@" )`, '_', home, CRM, sys(), 'rollback', '--operator', 'Amos', '--confirm'], { env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, PATH: `${d.bin}:${process.env.PATH}` }, encoding: 'utf8' });
  assert.equal(holder.status, 1, holder.stdout);
  assert.match(holder.stdout, /部署锁被占（crm update \/ restore 正在执行；可能是每分钟的自动更新正在执行，等 1 分钟再试）/);
  assert.ok(!existsSync(join(home, '.paused')));
  assert.equal(composeCalls(d).length, 0);
  const d2 = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const nr = b8(['update', '--resume', '--operator', 'Amos'], { d: d2, home: rollbackHome() });
  assert.equal(nr.status, 1);
  assert.equal(d2.calls().split('\n').filter((l) => l.startsWith('compose ')).length, 0);
  assert.match(nr.stdout, /自动更新没有暂停/);
  assert.equal(composeCalls(d2).length, 0);
  const d3 = fakeDocker();
  const bad = update(prodHome(), d3, {});
  assert.equal(spawnSync(CRM, ['update', '--now'], { env: { ...process.env, PATH: `${d3.bin}:${process.env.PATH}` }, encoding: 'utf8' }).status, 2, '不认识的参数');
  assert.equal(d3.calls().includes('--now'), false);
  assert.ok(bad.status !== undefined);
});

test('B8-1 update 拿不到部署锁（rollback / restore 正在执行）→ 跳过这一分钟、不碰容器', () => {
  const home = prodHome();
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const r = spawnSync('bash', ['-c', `exec 9<"$1"; flock -n 9 || exit 9; shift; ( exec 9<&-; "$@" )`, '_', home, CRM, 'update'], { env: { ...process.env, CRM_HOME: home, CRM_MEMINFO: join(home, 'meminfo'), PATH: `${d.bin}:${process.env.PATH}` }, encoding: 'utf8' });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /跳过：部署锁被占/);
  assert.equal(d.calls(), '');
});

test('B8-1 update 成功后记下这一版（回滚用）：镜像 digest、版本号、库迁移号；和上一行一样不再记', () => {
  const home = prodHome();
  ensureCompose(home);
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { counts: '62\n' });
  const extra = `service_image_ref() { echo "ghcr.io/dollar3651314/$1@sha256:${'d'.repeat(64)}"; }; docker() { case "$*" in *'image.revision'*) echo 0123456789abcdef ;; *) command docker "$@" ;; esac; };`;
  const run1 = () => b8(['update'], { d, home, extra: extra + ` crm_mysql() { cat >/dev/null; echo 62; };` });
  const r = run1();
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const rel = readFileSync(join(home, '.releases'), 'utf8').trim().split('\n');
  assert.equal(rel.length, 1);
  const [at, rev, v, refs] = rel[0].split('\t');
  assert.match(at, /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$/);
  assert.equal(rev, '0123456789abcdef');
  assert.equal(v, 'V62');
  assert.equal(refs.split(' ').length, 3);
  run1();
  assert.equal(readFileSync(join(home, '.releases'), 'utf8').trim().split('\n').length, 1, '没换版本不再记');
});

test('B8-1 crm harden-check（只读）：sshd、防火墙、自动安全更新、loginuid 逐条"✓ / 提醒"，不改任何东西；不是 root → 2', () => {
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; };`;
  // 系统用户表换成空的（不读跑测试这台机器的真用户和公钥；公钥那段见 B8-5 的用例）
  const NOUSERS = 'passwd_entries() { :; };';
  const d = fakeDocker();
  const home = tmp('crm-home-');
  const r = b8(['harden-check'], { d, home, extra: good + NOUSERS });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /加固检查：全部通过/);
  const bad = `sshd_dump() { printf 'permitrootlogin yes\\npasswordauthentication yes\\n'; }; ufw_status() { printf 'Status: active\\n3306/tcp ALLOW Anywhere\\n22/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { :; };`;
  const r2 = b8(['harden-check'], { fake: sys({ locked: false }), d, home, extra: bad + NOUSERS });
  assert.equal(r2.status, 0);
  for (const w of [/PermitRootLogin 是 yes/, /PasswordAuthentication 是 yes/, /还放行了 3306/, /自动安全更新没开/, /loginuid 没锁定/, /加固检查：5 条提醒/]) assert.match(r2.stdout, w);
  const r3 = b8(['harden-check'], { d, home, extra: 'ufw_status() { :; };' + NOUSERS });
  assert.match(r3.stdout, /防火墙（ufw）没开或读不到/);
  const nr = b8(['harden-check'], { fake: sys({ ruid: 1000 }), d, home, extra: NOUSERS });
  assert.equal(nr.status, 2);
  assert.equal(d.calls(), '');
  assert.deepEqual(readdirSync(home), []);
});

// ---- 第 7 批 B7-4：crm restore-confirm（R-43-04、AC-43-05；拒绝路径都核：没进确认接口、库没动）----
const LISTING = { groups: [
  { group: 'ORPHAN_ADJUST', label: '了结孤儿差异的调账', count: 0, amount: '0.00', nos: [] },
  { group: 'ADJUST', label: '其他已通过·等执行的调账', count: 1, amount: '10.00', nos: ['J1'] },
  { group: 'TRANSFER', label: '待发的划转（钱包 ↔ MT5）', count: 1, amount: '20.00', nos: ['T1'] },
  { group: 'PAYOUT', label: '出金（核对后标了再发的）', count: 1, amount: '80.00', nos: ['W2'] },
], totalCount: 3, totalAmount: '110.00', digest: 'd'.repeat(64) };
const httpJson = (code, body) => `HTTP/1.1 ${code} \r\nContent-Type: application/json\r\n\r\n${JSON.stringify(body)}`;
/** restore-confirm：带 / 不带终端，输入 input；confirm_wait_s 可换 */
const confirmRun = (args, d, input = '', { tty = true, home = tmp('crm-home-') } = {}) =>
  spawnSync('bash', ['-c', `source "$1"; source "$2"; have_tty() { ${tty ? 'return 0' : 'return 1'}; }; shift 2; main "$@"`, '_', CRM, sys(), ...args], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, PATH: `${d.bin}:${process.env.PATH}` },
    input,
    encoding: 'utf8',
  });

test('B7-4 restore-confirm：列清单 → 输对总笔数 → 调确认接口（带预览的摘要、输入的笔数），打印"已确认"', () => {
  const d = fakeDocker('', resolved(), { exec: httpJson(200, LISTING) });
  const r = confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d, '3\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /其他已通过·等执行的调账：1 笔，10\.00 USDT：J1/);
  assert.match(r.stdout, /出金（核对后标了再发的）：1 笔，80\.00 USDT：W2/);
  assert.match(r.stdout, /合计：3 笔，110\.00 USDT/);
  assert.match(r.stdout, /✓ 已确认/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/restore/confirm-preview', '/internal/ops/restore/confirm']);
  const [pre, conf] = d.execIn();
  assert.equal(pre.operator, 'Amos');
  assert.equal(pre.identity.loginUser, 'amos');
  assert.equal(pre.digest, undefined);
  assert.equal(conf.digest, 'd'.repeat(64));
  assert.equal(conf.inputCount, 3);
});

test('B7-4 restore-confirm（#159 审查 🟡3）：挂起中的再发出金单列一行、写明不计入合计，合计仍是要执行的笔数', () => {
  const listing = structuredClone(LISTING);
  Object.assign(listing.groups[3], { heldCount: 1, heldAmount: '30.00', heldNos: ['W5'] });
  const d = fakeDocker('', resolved(), { exec: httpJson(200, listing) });
  const r = confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d, '3\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /另有挂起中 1 笔，30\.00 USDT（挂起解除后由执行任务发，不计入合计）：W5/);
  assert.match(r.stdout, /合计：3 笔，110\.00 USDT/);
  assert.equal(d.execIn()[1].inputCount, 3);
});

test('B7-5 接线 restore-confirm：预览带孤儿差异汇总时，清单最前打一行（共 / 已了结 / 挂等执行调账，第一组先执行）；不带时不打', () => {
  const listing = structuredClone(LISTING);
  listing.orphans = { total: 3, done: 2, waitingAdjustment: 1, unsettled: 0 };
  Object.assign(listing.groups[0], { count: 1, amount: '70.00', nos: ['J9'] });
  const d = fakeDocker('', resolved(), { exec: httpJson(200, listing) });
  const r = confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d, '3\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const line = r.stdout.indexOf('恢复后孤儿差异：共 3 条，已了结 2 条，挂已通过·等执行调账 1 条（下面第一组先执行）');
  assert.ok(line >= 0, r.stdout);
  assert.ok(line < r.stdout.indexOf('了结孤儿差异的调账：1 笔，70.00 USDT：J9'), '汇总在各组前面');
  const d2 = fakeDocker('', resolved(), { exec: httpJson(200, LISTING) });
  assert.doesNotMatch(confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d2, '3\n').stdout, /恢复后孤儿差异/);
});

test('B7-4 restore-confirm：输错的笔数原样交给 crm-app 判（不在脚本里放行），不是数字的记成 -1', () => {
  for (const [input, want] of [['4\n', 4], ['三\n', -1], ['\n', -1]]) {
    const d = fakeDocker('', resolved(), { exec: httpJson(200, LISTING) });
    confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d, input);
    assert.equal(d.execIn()[1].inputCount, want, input);
  }
});

test('B7-4 restore-confirm 拒绝：演练模式 / 没有终端 / 没输入（超时）/ 有挡确认的单 / 不在名单 → 退出码 1、没调确认接口；没 --confirm → 退出码 2、什么都不调', () => {
  const verifyHome = tmp('crm-home-');
  writeFileSync(join(verifyHome, '.verify-only'), '');
  const cases = [
    ['演练模式', fakeDocker('', resolved(), { exec: httpJson(200, LISTING) }), '3\n', { home: verifyHome }, /演练模式.*不能执行 restore-confirm/, ['/internal/ops/refused']],
    ['没有终端', fakeDocker('', resolved(), { exec: httpJson(200, LISTING) }), '3\n', { tty: false }, /没有终端，不能输入总笔数；什么都没执行/, ['/internal/ops/restore/confirm-preview', '/internal/ops/refused']],
    ['没输入（读到头 = 超时）', fakeDocker('', resolved(), { exec: httpJson(200, LISTING) }), '', {}, /5 分钟没输入总笔数；什么都没执行/, ['/internal/ops/restore/confirm-preview', '/internal/ops/refused']],
    ['有挡确认的单', fakeDocker('', resolved(), { exec: httpJson(409, { code: 'RESTORE_BLOCKED', message: '还有 1 张单没核完', blockers: ['W9（出金·待财务确认）'] }) }), '3\n', {},
      /不能确认（409）：还有 1 张单没核完\n {2}- W9（出金·待财务确认）/, ['/internal/ops/restore/confirm-preview']],
  ];
  for (const [why, d, input, o, msg, calls] of cases) {
    const r = confirmRun(['restore-confirm', '--operator', 'Amos', '--confirm'], d, input, o);
    assert.equal(r.status, 1, why + r.stdout + r.stderr);
    assert.match(r.stdout, msg, why);
    assert.deepEqual(resetCalls(d), calls, why);
    assert.ok(!resetCalls(d).includes('/internal/ops/restore/confirm'), `${why}：没调确认接口`);
    assert.deepEqual(composeCalls(d), [], `${why}：没动容器、没进 mysql`);
  }
  const d = fakeDocker('', resolved(), { exec: httpJson(200, LISTING) });
  const r = confirmRun(['restore-confirm', '--operator', 'Amos'], d, '3\n');
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /加 --confirm 再执行一次/);
  assert.deepEqual(resetCalls(d), []);
  const d2 = fakeDocker('', resolved(), { exec: httpJson(200, LISTING) });
  const r2 = confirmRun(['restore-confirm', '--confirm'], d2, '3\n');
  assert.equal(r2.status, 1);
  assert.match(r2.stdout, /--operator 必填/);
  assert.deepEqual(resetCalls(d2), ['/internal/ops/refused']);
});

// ======================= 第 8 批 B8-2：备份全版（age 加密、binlog、证件卷、异地上传、恢复加密备份、Q9） =======================
// 用真的 age（开源命令行；CI 里 apt 装）和测试现生成的假密钥对：私钥只在这个测试进程里，模拟"Amos 的密码管理器"
function ageKeys() {
  const has = spawnSync('age-keygen', ['--version'], { encoding: 'utf8' });
  assert.equal(has.error, undefined, '没有 age-keygen（CI 的 basic job 里 apt 装 age）：这些测试不能跳过');
  const out = execFileSync('age-keygen', { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] });
  const key = out.match(/^AGE-SECRET-KEY-1[0-9A-Z]+$/m)[0];
  const pub = execFileSync('age-keygen', ['-y'], { input: `${key}\n`, encoding: 'utf8' }).trim();
  return { key, pub };
}
const AMOS = ageKeys();
const OTHER = ageKeys();
const ageDecrypt = (file, key) => spawnSync('bash', ['-c', 'age -d -i <(printf "%s\\n" "$1") "$2"', '_', key, file], { maxBuffer: 1 << 26 });
const FULL_DUMP = "-- MySQL dump 假的\n-- CHANGE REPLICATION SOURCE TO SOURCE_LOG_FILE='binlog.000002', SOURCE_LOG_POS=2043;\nCREATE TABLE sys_param (k INT);\nINSERT INTO audit_log VALUES (1);\n";
/** 证件卷里的假证件：文件头 %PDF-，内容带一个好认的串（核对加密包里搜不到） */
const KYC_TAR = (() => {
  const dir = tmp('crm-kyc-');
  writeFileSync(join(dir, 'c1-passport.enc'), '%PDF-1.7 FAKE-KYC-HEADER-ONLY-TEST\n');
  return execFileSync('tar', ['-C', dir, '-cf', '-', '.']);
})();
const kycTar = () => KYC_TAR;
/** 生产机的家目录 + 备份配置；dest = 异地目的地（本机另一个目录假装） */
function backupHome(values = {}) {
  const dest = tmp('crm-offsite-');
  const home = prodHome({ CRM_BACKUP_AGE_RECIPIENT: AMOS.pub, CRM_BACKUP_DEST: dest, ...values });
  return { home, dest };
}
const bk = (args, { home, d, input = '', tty = true, extra = '', env = {}, fake = sys() }) => b8(args, { fake, d, home, input, tty, extra, env });
const backupsOf = (home) => (existsSync(join(home, 'backups')) ? readdirSync(join(home, 'backups')).sort() : []);
const pkgs = (dir, kind) => readdirSync(dir).filter((f) => new RegExp(`^crm-${kind}-\\d{8}T\\d{6}Z\\.tar\\.age$`).test(f)).sort();
const untarList = (buf) => execFileSync('tar', ['-tf', '-'], { input: buf, encoding: 'utf8' }).split('\n').filter(Boolean).sort();
const untarFile = (buf, name) => execFileSync('tar', ['-xOf', '-', name], { input: buf });

test('B8-2 crm backup --full：库（带 binlog 位置）+ 证件卷 → 只用 Amos 公钥加密成一个包（600），本机一份、异地一份（内容一样）；包里搜不到表名、SQL、证件文件头；没私钥 / 别的私钥解不开；不留明文临时文件', () => {
  const { home, dest } = backupHome();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  const r = bk(['backup', '--full'], { home, d });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const full = pkgs(join(home, 'backups'), 'full');
  assert.equal(full.length, 1, backupsOf(home).join());
  const f = join(home, 'backups', full[0]);
  assert.equal(statSync(f).mode & 0o777, 0o600);
  assert.equal(statSync(join(home, 'backups')).mode & 0o777, 0o700);
  assert.deepEqual(readFileSync(join(dest, full[0])), readFileSync(f), '异地那份和本机一样');
  assert.deepEqual(readdirSync(dest), full, '异地目录里不留 .part');
  assert.deepEqual(backupsOf(home).filter((x) => x.startsWith('.') && x !== '.last-full'), [], '不留 .stage- / .tmp（明文）');
  // 确实加密了：密文里搜不到表名、SQL 关键字、证件文件头、binlog 位置
  const raw = readFileSync(f);
  for (const s of ['sys_param', 'audit_log', 'CREATE TABLE', '%PDF', 'FAKE-KYC-HEADER', 'binlog.000002', 'meta.json']) assert.equal(raw.indexOf(s), -1, `密文里出现了明文：${s}`);
  assert.match(raw.subarray(0, 40).toString('latin1'), /^age-encryption\.org\/v1\n/);
  // 用 Amos 的私钥解得开；别的私钥、空私钥解不开
  const ok = ageDecrypt(f, AMOS.key);
  assert.equal(ok.status, 0, ok.stderr?.toString());
  assert.deepEqual(untarList(ok.stdout), ['./', './db.sql.gz', './kyc.tar', './meta.json']);
  assert.equal(execFileSync('gzip', ['-dc'], { input: untarFile(ok.stdout, './db.sql.gz'), encoding: 'utf8' }), FULL_DUMP);
  assert.deepEqual(untarFile(ok.stdout, './kyc.tar'), KYC_TAR, '证件卷原样打进去');
  assert.match(execFileSync('tar', ['-xOf', '-', './c1-passport.enc'], { input: untarFile(ok.stdout, './kyc.tar'), encoding: 'utf8' }), /FAKE-KYC-HEADER/);
  const meta = JSON.parse(untarFile(ok.stdout, './meta.json').toString());
  assert.equal(meta.kind, 'full');
  assert.equal(meta.binlogFile, 'binlog.000002');
  assert.equal(meta.binlogPos, 2043);
  assert.equal(meta.serverUuid, 'uuid-aaaa');
  assert.equal(meta.kycFiles, 1);
  assert.deepEqual(meta.tables, { audit_log: 12, flyway_schema_history: 55, restore_state: 0, sys_param: 9 });
  assert.notEqual(ageDecrypt(f, OTHER.key).status, 0, '别的私钥解得开');
  assert.deepEqual(readdirSync(dest), full, '解不开也没往异地写东西');
  assert.notEqual(spawnSync('age', ['-d', f]).status, 0, '没给私钥也解得开');
  assert.deepEqual(readdirSync(join(home, 'backups')).filter((x) => !x.startsWith('.')), full);
  // 导出用备份账号、带 --source-data（以后的 binlog 从这个位置接着回放）；证件卷用 crm-app 镜像临时起的容器打包
  const calls = composeCalls(d);
  assert.ok(calls.some((c) => c.endsWith('exec -T mysql sh -c MYSQL_PWD="$CRM_DB_BACKUP_PASSWORD" exec mysqldump --default-character-set=utf8mb4 --single-transaction --source-data=2 --no-tablespaces --set-gtid-purged=OFF --triggers -ucrm_backup crm')), calls.join('\n'));
  assert.ok(calls.some((c) => c.endsWith('run --rm --no-deps -T --entrypoint tar crm-app -C /var/lib/crm/kyc -cf - .')));
  assert.equal(JSON.parse(readFileSync(join(home, 'backups', '.last-full'), 'utf8')).file, full[0]);
  // 公钥写进了 .env（不是密钥）；私钥哪里都没有
  for (const x of [r.stdout, r.stderr, readFileSync(join(home, '.env'), 'utf8')]) assert.ok(!x.includes(AMOS.key));
});

test('B8-2 crm backup --binlog：切 binlog、只传上一份全量之后关上的、没传过的（一个包）；再跑没有新的就不传；MySQL 换了实例（server_uuid 变了）→ 先做全量', () => {
  const { home, dest } = backupHome();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  assert.equal(bk(['backup', '--full'], { home, d }).status, 0);
  const r = bk(['backup', '--binlog'], { home, d });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const bl = pkgs(join(home, 'backups'), 'binlog');
  assert.equal(bl.length, 1);
  assert.ok(existsSync(join(dest, bl[0])));
  const t = ageDecrypt(join(home, 'backups', bl[0]), AMOS.key).stdout;
  assert.deepEqual(untarList(t), ['./', './binlog.000002', './binlog.000003', './meta.json'], '第 4 个还开着，不传');
  assert.equal(untarFile(t, './binlog.000002').toString(), 'FAKE-BINLOG-BYTES sys_param audit_log\n');
  assert.equal(readFileSync(join(home, 'backups', bl[0])).indexOf('FAKE-BINLOG'), -1, '密文里搜不到 binlog 内容');
  const ins = d.mysqlIn();
  assert.ok(ins.some((x) => x.includes('FLUSH BINARY LOGS')), '先切一个新的 binlog');
  assert.ok(composeCalls(d).some((c) => c.endsWith('exec -T mysql cat /var/lib/mysql/binlog.000003')));
  assert.equal(readFileSync(join(home, 'backups', '.binlog-shipped'), 'utf8'), 'uuid-aaaa binlog.000002\nuuid-aaaa binlog.000003\n');
  // 再跑：没有新关上的 → 不出新包
  const r2 = bk(['backup', '--binlog'], { home, d });
  assert.equal(r2.status, 0);
  assert.match(r2.stdout, /没有新的 binlog 要传/);
  assert.equal(pkgs(join(home, 'backups'), 'binlog').length, 1);
  // 恢复或重装过（server_uuid 变了）：不传旧编号，先做一次全量
  const d2 = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar(), uuid: 'uuid-bbbb' });
  const r3 = bk(['backup', '--binlog'], { home, d: d2 });
  assert.equal(r3.status, 0, r3.stdout);
  assert.match(r3.stdout, /先做一次全量/);
  assert.equal(JSON.parse(readFileSync(join(home, 'backups', '.last-full'), 'utf8')).serverUuid, 'uuid-bbbb');
  // binlog 文件名认不出 → 不传、高级提醒
  const d3 = fakeDocker('', resolvedProd(), { uuid: 'uuid-bbbb', binlogs: 'mysql-bin.000001\t1\tNo\n../x\t2\tNo\n' });
  const r4 = bk(['backup', '--binlog'], { home, d: d3 });
  assert.equal(r4.status, 1);
  assert.match(r4.stdout, /binlog 文件名认不出/);
  assert.equal(d3.execIn().find((b) => b.alerts)?.alerts[0].kind, 'backup');
});

test('B8-2 crm backup --scheduled：没有全量 / 上一份超过 25 小时 → 全量，其余只传 binlog；正在恢复或另一个备份拿着锁 → 跳过（退出码 0）；带了 CRM_LOCKED / CRM_BACKUP_LOCKED 环境变量也一样拿不到锁（#163 🟡5）', () => {
  const { home } = backupHome();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  const r = bk(['backup', '--scheduled'], { home, d });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(pkgs(join(home, 'backups'), 'full').length, 1, '第一次：全量');
  const r2 = bk(['backup', '--scheduled'], { home, d });
  assert.equal(r2.status, 0, r2.stdout);
  assert.equal(pkgs(join(home, 'backups'), 'full').length, 1);
  assert.equal(pkgs(join(home, 'backups'), 'binlog').length, 1, '第二次：binlog');
  // 上一份全量是 26 小时前 → 这次全量
  const lf = join(home, 'backups', '.last-full');
  const o = JSON.parse(readFileSync(lf, 'utf8'));
  o.atUtc = new Date(Date.now() - 26 * 3600e3).toISOString().slice(0, 19).replace('T', ' ');
  writeFileSync(lf, JSON.stringify(o));
  // 换个秒数，免得和第一份同名
  execFileSync('sleep', ['1']);
  assert.equal(bk(['backup', '--scheduled'], { home, d }).status, 0);
  assert.equal(pkgs(join(home, 'backups'), 'full').length, 2);
  // 正在恢复：跳过，什么都不调
  writeFileSync(join(home, '.restoring'), '');
  const d2 = fakeDocker('', resolvedProd());
  const r3 = bk(['backup', '--scheduled'], { home, d: d2 });
  assert.equal(r3.status, 0);
  assert.match(r3.stdout, /跳过：正在恢复数据/);
  assert.equal(d2.calls(), '');
  rmSync(join(home, '.restoring'));
  // 锁被占（同一进程另开一个描述符先锁住 backups 目录 = 另一个备份 / restore 正拿着）；环境变量里的锁标记不算数
  const hold = 'exec 7<"$CRM_HOME/backups"; flock -n 7 || exit 99;';
  for (const env of [{}, { CRM_LOCKED: '1', CRM_BACKUP_LOCKED: '1' }]) {
    const d3 = fakeDocker('', resolvedProd());
    const r4 = bk(['backup', '--scheduled'], { home, d: d3, extra: hold, env });
    assert.equal(r4.status, 0, r4.stdout + r4.stderr);
    assert.match(r4.stdout, /跳过：另一次备份或 crm restore 正在执行/);
    assert.equal(d3.calls(), '');
    const r5 = bk(['backup', '--full'], { home, d: d3, extra: hold, env });
    assert.equal(r5.status, 1, '人手动执行的：退出码 1');
    assert.equal(d3.calls(), '');
  }
});

test('B8-2 上传异地失败 → 高级提醒（类别 backup）、本机那份保留、不删旧的；目的地挂上后下一次把漏传的补上；没配目的地 / 没配公钥 → 高级提醒；没配公钥不做备份', () => {
  const { home, dest } = backupHome();
  rmSync(dest, { recursive: true });
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  const r = bk(['backup', '--full'], { home, d });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /异地目的地 \S+ 不在或写不了.*都保留着/);
  const full = pkgs(join(home, 'backups'), 'full');
  assert.equal(full.length, 1, '本机那份保留');
  const a = d.execIn().find((b) => b.alerts);
  assert.equal(a.alerts[0].kind, 'backup', '报给 crm-app 发高级提醒');
  // 目的地挂上了：下一次（binlog）把漏传的全量一起补上
  mkdirSync(dest);
  const r2 = bk(['backup', '--binlog'], { home, d });
  assert.equal(r2.status, 0, r2.stdout);
  assert.ok(existsSync(join(dest, full[0])), '漏传的全量补上了');
  assert.equal(pkgs(dest, 'binlog').length, 1);
  // 目的地写不了（只读目录）→ 同样提醒、本机保留（root 跑测试时只读挡不住，跳过这一段）
  if (process.getuid?.() !== 0) {
    chmodSync(dest, 0o500);
    const r3 = bk(['backup', '--full'], { home, d });
    chmodSync(dest, 0o700);
    assert.equal(r3.status, 1);
    assert.equal(pkgs(join(home, 'backups'), 'full').length, 2);
    assert.deepEqual(readdirSync(dest).filter((x) => x.endsWith('.part')), [], '不在目的地留半截');
  }
  // 没配目的地
  const h2 = backupHome({ CRM_BACKUP_DEST: '' }).home;
  const r4 = bk(['backup', '--full'], { home: h2, d: fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() }) });
  assert.equal(r4.status, 1);
  assert.ok(existsSync(join(h2, 'backups')));
  assert.match(r4.stdout, /没配异地目的地（CRM_BACKUP_DEST/);
  assert.equal(pkgs(join(h2, 'backups'), 'full').length, 1, '本机那份照样留着');
  // 没配公钥：不做备份（不导出、不写文件），只提醒
  const h3 = backupHome({ CRM_BACKUP_AGE_RECIPIENT: '' }).home;
  const d5 = fakeDocker('', resolvedProd());
  const r5 = bk(['backup', '--scheduled'], { home: h3, d: d5 });
  assert.equal(r5.status, 1);
  assert.match(r5.stdout, /没配备份公钥 CRM_BACKUP_AGE_RECIPIENT/);
  assert.deepEqual(d5.mysqlIn(), []);
  assert.deepEqual(pkgs(join(h3, 'backups'), 'full'), []);
  assert.equal(d5.execIn().find((b) => b.alerts).alerts[0].kind, 'backup');
});

test('B8-2 同一秒里连着做两次全量：第二份等到下一秒，不覆盖第一份', () => {
  const { home, dest } = backupHome();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  for (let i = 0; i < 2; i++) assert.equal(bk(['backup', '--full'], { home, d }).status, 0);
  assert.equal(pkgs(join(home, 'backups'), 'full').length, 2);
  assert.equal(pkgs(dest, 'full').length, 2);
});

test('B8-2 备份中途失败（导出 / 证件卷 / 没有 binlog 位置）→ 高级提醒、这次不留半成品和明文临时目录，上一份好的不动、不删', () => {
  const { home } = backupHome();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  assert.equal(bk(['backup', '--full'], { home, d }).status, 0);
  const good = pkgs(join(home, 'backups'), 'full');
  const goodBytes = readFileSync(join(home, 'backups', good[0]));
  for (const [opts, why] of [[{ fail: 'mysqldump' }, /mysqldump 没成功/], [{ fail: 'entrypoint tar' }, /证件卷 crm-kyc 打包没成功/], [{ dump: '-- 没有位置\n', kyc: kycTar() }, /导出里没有 binlog 位置/]]) {
    execFileSync('sleep', ['1']);
    const d2 = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar(), ...opts });
    const r = bk(['backup', '--full'], { home, d: d2 });
    assert.equal(r.status, 1, r.stdout);
    assert.match(r.stdout, why);
    assert.match(r.stdout, /上一份好的不动/);
    assert.deepEqual(pkgs(join(home, 'backups'), 'full'), good, '没有新包');
    assert.deepEqual(readFileSync(join(home, 'backups', good[0])), goodBytes);
    assert.deepEqual(backupsOf(home).filter((x) => /^\.(stage-|.*\.tmp$)/.test(x)), [], '不留半成品');
    assert.equal(d2.execIn().find((b) => b.alerts)?.alerts[0].kind, 'backup');
  }
});

test('B8-2 本机保留：超过 CRM_BACKUP_KEEP_DAYS 天的全量和它之前的 binlog 包删掉，但最新一份总留着；没传到异地的一个都不删', () => {
  const { home, dest } = backupHome({ CRM_BACKUP_KEEP_DAYS: '7' });
  const dir = join(home, 'backups');
  mkdirSync(dir, { mode: 0o700 });
  const names = ['crm-full-20200101T030000Z.tar.age', 'crm-binlog-20200101T040000Z.tar.age', 'crm-full-20200102T030000Z.tar.age', 'crm-binlog-20200102T040000Z.tar.age'];
  for (const n of names) writeFileSync(join(dir, n), n);
  for (const n of names.slice(0, 2)) writeFileSync(join(dest, n), n); // 只有第一天的传过
  const prune = (h) => spawnSync('bash', ['-c', 'source "$1"; backup_prune', '_', CRM], { env: { ...process.env, CRM_HOME: h }, encoding: 'utf8' });
  const r = prune(home);
  assert.equal(r.status, 0, r.stderr);
  assert.deepEqual(readdirSync(dir).sort(), names.slice(2).sort(), '第一天的（异地有）删了；第二天的是最新一份，留着');
  writeFileSync(join(dest, names[2]), 'different');
  prune(home);
  assert.ok(existsSync(join(dir, names[2])), '异地内容对不上 = 没传到，不删');
  // #166 复审 🟡1：过期的旧全量和它之前的 binlog 包，没传到异地（异地没有 / 内容不一样）就一个都不删；只删异地有、内容一样的
  const h2 = backupHome({ CRM_BACKUP_KEEP_DAYS: '7' });
  const dir2 = join(h2.home, 'backups');
  mkdirSync(dir2, { mode: 0o700 });
  const old = ['crm-full-20200101T030000Z.tar.age', 'crm-binlog-20200101T040000Z.tar.age', 'crm-full-20200102T030000Z.tar.age', 'crm-binlog-20200102T040000Z.tar.age', 'crm-full-20200103T030000Z.tar.age'];
  for (const n of old) writeFileSync(join(dir2, n), n);
  writeFileSync(join(h2.dest, old[1]), old[1]); // 第一天的 binlog 包传过；第一天的全量没传
  writeFileSync(join(h2.dest, old[2]), 'different'); // 第二天的全量异地内容不一样
  writeFileSync(join(h2.dest, old[3]), old[3]); // 第二天的 binlog 包传过
  assert.equal(prune(h2.home).status, 0);
  assert.deepEqual(readdirSync(dir2).sort(), [old[0], old[2], old[4]].sort(), '没传到的旧全量都留着；传过的 binlog 包删了；最新一份留着');
});

test('B8-2 crm setup（生产机）多问两项：备份公钥（age1 开头）、异地目的地（绝对路径、不在安装目录里）；把私钥粘进公钥那一项 → 不写、不显示、提醒私钥不能放服务器；启动检查另起一行说备份配好没有', () => {
  const home = prodHome();
  const d = fakeDocker();
  const keep = '\n'.repeat(SETUP_ORDER.length);
  const r = b8(['setup'], { d, home, input: `${keep}${AMOS.key}\n${AMOS.pub}\n${home}/backups\n../x\n/srv/offsite-b82\n` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const env = envOf(home);
  assert.equal(env.CRM_BACKUP_AGE_RECIPIENT, AMOS.pub);
  assert.equal(env.CRM_BACKUP_DEST, '/srv/offsite-b82');
  assert.match(r.stdout, /这是 age 私钥（AGE-SECRET-KEY 开头），私钥不能放到服务器上，没写进去/);
  assert.equal((r.stdout.match(/CRM_BACKUP_DEST：格式不对/g) || []).length, 2, '安装目录里、相对路径都不行');
  for (const v of [AMOS.key, AMOS.pub, '/srv/offsite-b82']) assert.ok(!(r.stdout + r.stderr).includes(v), `屏幕上出现了：${v.slice(0, 12)}`);
  assert.ok(!readFileSync(join(home, '.env'), 'utf8').includes('AGE-SECRET-KEY'), '私钥没进 .env');
  assert.match(r.stdout, /启动检查：通过\n/);
  assert.match(r.stdout, /备份配置：通过/);
  const h2 = prodHome();
  const r2 = b8(['setup'], { d, home: h2, input: keep });
  assert.match(r2.stdout, /备份配置：缺或格式不对 CRM_BACKUP_AGE_RECIPIENT CRM_BACKUP_DEST（不挡启动/);
  assert.match(r2.stdout, /启动检查：通过/, '备份没配不挡启动');
});

// ---- 恢复加密备份 ----
/** 在 home 里做一份全量 + 一个 binlog 包（都用 Amos 的公钥），返回全量的路径 */
function encryptedBackup(home) {
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  assert.equal(bk(['backup', '--full'], { home, d }).status, 0);
  execFileSync('sleep', ['1']);
  assert.equal(bk(['backup', '--binlog'], { home, d }).status, 0);
  return join(home, 'backups', pkgs(join(home, 'backups'), 'full')[0]);
}
/** 假的 mysqlbinlog：记下参数，输出两条事件头（UTC）和一句好认的 SQL；extra（可选）原样接在后面（crm-restore-grant#1：带 GRANT 的真实格式） */
function fakeMysqlbinlog(d, extra = '') {
  writeFileSync(join(d.bin, 'mysqlbinlog-extra'), extra);
  writeFileSync(join(d.bin, 'mysqlbinlog'), `#!/bin/sh\nprintf '%s\\n' "TZ=$TZ" "$@" > "${d.bin}/mysqlbinlog-args"\nfor f in "$@"; do case "$f" in -*) ;; *) cat "$f" >/dev/null || exit 1 ;; esac; done\nprintf '%s\\n' '# at 2043' '#991230  3:00:05 server id 1  end_log_pos 2100' '-- 假的 binlog 回放' '#991230  4:15:09 server id 1  end_log_pos 2665 CRC32 0x1' 'COMMIT;'\ncat "${d.bin}/mysqlbinlog-extra"\n`);
  chmodSync(join(d.bin, 'mysqlbinlog'), 0o755);
  return () => readFileSync(join(d.bin, 'mysqlbinlog-args'), 'utf8').split('\n').filter(Boolean);
}
const RESTORE_TABLES = 'sys_param\tBASE TABLE\nrestore_state\tBASE TABLE\naudit_log\tBASE TABLE\n';

test('B8-2 crm restore 加密全量：私钥隐藏输入（只在内存，经管道给 age）→ 解开、核对 → 导出现在的审计表并加密（Q9）→ 迁移账号导入全量 → 迁移账号回放之后的 binlog（备份账号只读）→ 写暂停状态（恢复点 = 回放到的最后一条 binlog 时刻）→ 换证件卷；私钥哪里都没留下，明文临时目录删掉', () => {
  const { home, dest } = backupHome();
  const f = encryptedBackup(home);
  const d = fakeDocker('', undefined, { tables: RESTORE_TABLES, dump: '-- 现在库里的审计表\nINSERT INTO audit_log VALUES (99);\n' });
  const args = fakeMysqlbinlog(d);
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /回放 2 个 binlog（从 binlog\.000002 第 2043 字节起）/);
  assert.match(r.stdout, /已恢复到 2099-12-30 04:15:09 UTC 的备份/);
  // mysqlbinlog：UTC、从全量记下的位置起、只要 crm 库、按编号排好
  const a = args();
  assert.equal(a[0], 'TZ=UTC');
  // --skip-gtids（#193 审查 🔴1）：不输出 SET @@SESSION.GTID_NEXT，跳过账号语句后不会 1790
  assert.deepEqual(a.slice(1, 4), ['--start-position=2043', '--database=crm', '--skip-gtids']);
  assert.deepEqual(a.slice(4).map((x) => x.split('/').at(-1)), ['binlog.000002', 'binlog.000003']);
  // 进 mysql 的顺序：被拒次数、表清单、（审计导出走 mysqldump）、导入全量、回放 binlog、写暂停状态
  const ins = d.mysqlIn();
  const imp = ins.findIndex((x) => x.includes('INSERT INTO audit_log VALUES (1);'));
  assert.ok(imp > 0, '导入了备份里的全量');
  assert.match(ins[imp], /^SET FOREIGN_KEY_CHECKS = 0;\nDROP TABLE `sys_param`;\nDROP TABLE `restore_state`;\nDROP TABLE `audit_log`;\n/);
  // crm-batch-b#1：导入全量后、回放 binlog 前数一遍表行数（两次查询：拼语句、数），和备份元数据比
  assert.match(ins[imp + 1], /CONCAT\('SELECT/);
  assert.match(r.stdout, /表行数核对（导入全量后、回放 binlog 前，和备份元数据比）/);
  assert.match(ins[imp + 2], /COUNT\(\*\) FROM/);
  assert.match(ins[imp + 3], /-- 假的 binlog 回放/);
  assert.match(ins[imp + 4], /@restore_point = '2099-12-30 04:15:09'/);
  assert.match(ins[imp + 4], /@backup = 'crm-full-\d{8}T\d{6}Z\.tar\.age'/);
  assert.match(ins[imp + 4], /-- restore\.sql 开始/);
  const calls = composeCalls(d);
  // binlog 由恢复账号回放（备份账号只读 #166 复审 🔴1；迁移账号不带全局权限 🟡A）：进 mysql 的调用和 mysqlIn 一一对应
  // （mysqldump 那次标准输入是空的，mysqlIn 里没有它，这里也去掉）
  const myCalls = d.calls().split('\n').filter((c) => c.startsWith('compose') && c.includes(' exec -T mysql ') && !c.includes(' exec mysqldump '));
  assert.equal(myCalls.length, ins.length);
  assert.match(myCalls[imp + 3], /MYSQL_PWD="\$CRM_DB_RESTORE_PASSWORD" exec mysql --default-character-set=utf8mb4 -ucrm_restore "\$@" crm _$/, 'binlog 用恢复账号回放');
  assert.match(myCalls[imp], /-ucrm_migrate "\$@" crm _$/, '全量用迁移账号导入（触发器的 DEFINER 是它）');
  assert.match(myCalls[imp + 1], /-ucrm_migrate "\$@" crm _ -N -B$/, '数表行数用迁移账号（只读查询）');
  assert.match(myCalls[imp + 4], /-ucrm_migrate "\$@" crm _$/, '暂停状态用迁移账号写');
  assert.equal(myCalls.filter((c) => c.includes('-ucrm_restore')).length, 1, '恢复账号只用来回放 binlog');
  assert.ok(!myCalls.some((c) => c.includes('-ucrm_backup')), '恢复时不用备份账号');
  assert.ok(calls.some((c) => c.includes('exec mysqldump') && c.endsWith('-ucrm_migrate crm audit_log')), '恢复前导出了审计表');
  // 证件卷换成备份里的
  assert.deepEqual(d.kycIn(), kycTar());
  assert.ok(calls.findIndex((c) => c.includes('tar -xf')) < calls.findIndex((c) => / up -d /.test(c)), '证件卷先换、再起应用');
  // Q9：审计导出加密留存（Amos 的私钥解得开），也传了异地
  const exp = readdirSync(join(home, 'backups')).filter((x) => /^audit-before-restore-\d{8}T\d{6}Z\.sql\.gz\.age$/.test(x));
  assert.equal(exp.length, 1);
  const ef = join(home, 'backups', exp[0]);
  assert.equal(readFileSync(ef).indexOf('audit_log'), -1, '审计导出是加密的');
  assert.match(execFileSync('gzip', ['-dc'], { input: ageDecrypt(ef, AMOS.key).stdout, encoding: 'utf8' }), /INSERT INTO audit_log VALUES \(99\)/);
  assert.ok(existsSync(join(dest, exp[0])));
  // 私钥：屏幕上、安装目录里的任何文件里都没有；明文临时目录删了
  assert.ok(!(r.stdout + r.stderr).includes(AMOS.key));
  const walk = (p) => (statSync(p).isDirectory() ? readdirSync(p).flatMap((x) => walk(join(p, x))) : [p]);
  for (const p of walk(home)) assert.ok(!readFileSync(p).includes(AMOS.key), `私钥落盘了：${p}`);
  assert.deepEqual(backupsOf(home).filter((x) => x.startsWith('.restore-')), [], '不留解开的明文');
});

// crm-restore-grant#1：mysqlbinlog 真实输出的样子（DELIMITER /*!*/;、SET TIMESTAMP、行格式的 BINLOG 块、语句格式的 DDL / 授权）
const BINLOG_WITH_GRANTS = [
  'DELIMITER /*!*/;',
  '# at 3000',
  '#991230  4:20:00 server id 1  end_log_pos 3100 CRC32 0x2 \tQuery\tthread_id=9\texec_time=0\terror_code=0',
  'SET TIMESTAMP=4102287600/*!*/;',
  "GRANT SELECT, INSERT, UPDATE, DELETE ON `crm`.`account_attr_log` TO 'crm'@'%'",
  '/*!*/;',
  '# at 3100',
  "  /* 前导注释 */ revoke if exists UPDATE, DELETE ON `crm`.`audit_log` FROM 'crm'@'%'",
  '/*!*/;',
  "/*!80001 CREATE USER 'x'@'%' IDENTIFIED BY 'p'*/",
  '/*!*/;',
  '-- 前导行注释',
  "ALTER USER 'crm'@'%' ACCOUNT LOCK",
  '/*!*/;',
  "SET PASSWORD FOR 'crm'@'%' = 'p'",
  '/*!*/;',
  'FLUSH PRIVILEGES',
  '/*!*/;',
  "INSERT INTO sys_param (param_key, param_value) VALUES ('GRANT', 'REVOKE SELECT ON x FROM y')",
  '/*!*/;',
  "UPDATE grants_note SET `grant` = 'GRANT ALL'",
  '/*!*/;',
  "CREATE TABLE grant_probe (id INT)",
  '/*!*/;',
  "BINLOG '",
  'R1JBTlQgU0VMRUNU',
  "'/*!*/;",
  'COMMIT/*!*/;',
  'DELIMITER ;',
  '# End of log file',
  '',
].join('\n');

test('crm-restore-grant#1 restore_skip_account_stmts：去掉开头是 GRANT / REVOKE / CREATE·ALTER USER / SET PASSWORD / FLUSH PRIVILEGES 的语句（大小写、前导空白、/* */、/*!版本 */、-- 注释都认），列名 / 字符串里有 GRANT 的 INSERT、UPDATE，grant_probe 建表、BINLOG 块、SET TIMESTAMP、事件头都留着；打印跳过条数', () => {
  const dir = mkdtempSync(join(tmpdir(), 'crm-skip-'));
  const f = join(dir, 'binlog.sql');
  writeFileSync(f, BINLOG_WITH_GRANTS);
  const r = spawnSync('bash', ['-c', 'source "$1"; restore_skip_account_stmts "$2"', '_', CRM, f], { encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), '6');
  const out = readFileSync(f, 'utf8');
  for (const gone of [/GRANT SELECT, INSERT/, /revoke if exists/, /CREATE USER/, /ALTER USER/, /SET PASSWORD/, /FLUSH PRIVILEGES/]) assert.doesNotMatch(out, gone);
  for (const kept of ['DELIMITER /*!*/;', 'SET TIMESTAMP=4102287600/*!*/;', "INSERT INTO sys_param (param_key, param_value) VALUES ('GRANT', 'REVOKE SELECT ON x FROM y')",
    "UPDATE grants_note SET `grant` = 'GRANT ALL'", 'CREATE TABLE grant_probe (id INT)', "BINLOG '\nR1JBTlQgU0VMRUNU\n'/*!*/;", 'COMMIT/*!*/;', 'DELIMITER ;',
    '#991230  4:20:00 server id 1', '# End of log file']) assert.ok(out.includes(kept), `应保留：${kept}`);
  // 去掉之后剩下的语句和原来逐条一样（没有被拆开、合并）
  assert.equal(out.split('/*!*/;').length, BINLOG_WITH_GRANTS.split('/*!*/;').length - 6);
  // 没有账号语句：文件不变，打印 0
  const plain = "DELIMITER /*!*/;\nINSERT INTO t VALUES (1)\n/*!*/;\nDELIMITER ;\n";
  writeFileSync(f, plain);
  assert.equal(spawnSync('bash', ['-c', 'source "$1"; restore_skip_account_stmts "$2"', '_', CRM, f], { encoding: 'utf8' }).stdout.trim(), '0');
  assert.equal(readFileSync(f, 'utf8'), plain);
  rmSync(dir, { recursive: true });
});

// 真实的 mysqlbinlog 8.0 输出（#193 审查 🔴1：fixture 要来自真实输出）。在 MySQL 8.4（gtid_mode OFF、ROW）上用一个和 crm_migrate 一样
// 只有 crm 库全部权限 + GRANT OPTION 的账号执行：建库、两张表、触发器、GRANT、写一行（字符串里有 GRANT）、REVOKE、写一行、最后一个事件是 GRANT；
// 再用 Ubuntu 24.04 的 mysqlbinlog 8.0.46 `--database=crm`（带 / 不带 --skip-gtids）转出来，原样存进 deploy/testdata/。
// 同一份在真库上回放过（权限同 crm_restore 的账号）：带 --skip-gtids + 过滤 → 成功、两行、触发器在；不带 --skip-gtids + 过滤 → 1790；不过滤 → 1142。
const REAL_SKIP = readFileSync(join(dirname(CRM), 'testdata', 'binlog-8.0-skip-gtids.sql'), 'utf8');
const REAL_GTIDS = readFileSync(join(dirname(CRM), 'testdata', 'binlog-8.0-with-gtids.sql'), 'utf8');
const skipStmts = (text) => {
  const dir = mkdtempSync(join(tmpdir(), 'crm-skip-'));
  const f = join(dir, 'binlog.sql');
  writeFileSync(f, text);
  const r = spawnSync('bash', ['-c', 'source "$1"; restore_skip_account_stmts "$2"', '_', CRM, f], { encoding: 'utf8' });
  const out = readFileSync(f, 'utf8');
  const left = readdirSync(dir);
  rmSync(dir, { recursive: true });
  return { r, out, left };
};

test('prod-blockers② restore_skip_account_stmts 写到一半失败（文件大小超限）：退出码非 0、不留半截的 .filtered、原文件逐字不变（#193 复核 🟡1）', () => {
  const dir = mkdtempSync(join(tmpdir(), 'crm-skip-fail-'));
  const f = join(dir, 'binlog.sql');
  const big = REAL_SKIP.repeat(Math.ceil(64 * 1024 / REAL_SKIP.length));
  writeFileSync(f, big);
  // ulimit -f 16：只许写 16 KB，过滤后的新文件写不完（Python 忽略 SIGXFSZ，写失败抛 OSError，走 finally）
  const r = spawnSync('bash', ['-c', 'source "$1"; ulimit -f 16; restore_skip_account_stmts "$2"', '_', CRM, f], { encoding: 'utf8' });
  try {
    assert.notEqual(r.status, 0, r.stdout + r.stderr);
    assert.deepEqual(readdirSync(dir), ['binlog.sql'], '半截的 .filtered 当场删掉');
    assert.match(r.stderr, /File too large|Errno 27/);
    assert.equal(readFileSync(f, 'utf8'), big, '原文件没动');
  } finally {
    rmSync(dir, { recursive: true });
  }
});

test('crm-restore-grant#1 真实 mysqlbinlog 8.0 输出（--skip-gtids）：去掉 3 条 GRANT / REVOKE（含最后一个事件），建表、触发器、BINLOG 行事件、字符串里有 GRANT 的那行、结尾的 GTID_NEXT=AUTOMATIC 都在；没有残留的临时文件', () => {
  assert.doesNotMatch(REAL_SKIP, /GTID_NEXT= 'ANONYMOUS'/, 'fixture 是 --skip-gtids 的输出');
  const { r, out, left } = skipStmts(REAL_SKIP);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(r.stdout.trim(), '3');
  assert.deepEqual(left, ['binlog.sql'], '流式写的新文件已改名替换，不留 .filtered');
  assert.doesNotMatch(out, /^(GRANT|REVOKE)\b/m);
  for (const kept of ['CREATE TABLE t (id INT PRIMARY KEY, note VARCHAR(100))', 'CREATE DEFINER=`fx_mig`@`%` TRIGGER t_ai', "SET @@SESSION.GTID_NEXT='AUTOMATIC'", 'DELIMITER ;']) {
    assert.ok(out.includes(kept), `应保留：${kept}`);
  }
  assert.equal(out.match(/^BINLOG '/gm).length, REAL_SKIP.match(/^BINLOG '/gm).length, 'BINLOG 行事件一个不少');
  // 去掉的正好是 3 条语句：其余逐字不变
  assert.equal(out.split('/*!*/;').length, REAL_SKIP.split('/*!*/;').length - 3);
});

test('crm-restore-grant#1 为什么要 --skip-gtids：不带时的真实输出每个事务前有 SET GTID_NEXT=ANONYMOUS，只删 GRANT 会留下它们（回放时下一句 SET GTID_NEXT 报 1790）', () => {
  const { out } = skipStmts(REAL_GTIDS);
  assert.doesNotMatch(out, /^(GRANT|REVOKE)\b/m);
  assert.ok((out.match(/GTID_NEXT= 'ANONYMOUS'/g) || []).length > 0, '过滤不负责去掉 GTID_NEXT：靠 mysqlbinlog --skip-gtids');
});

test('crm-restore-grant#1 crm restore：binlog 里有 crm-app 启动时发的 GRANT / REVOKE（真实输出）→ 回放时跳过（屏幕上说跳过几条）、业务语句照常回放、恢复成功', () => {
  const { home } = backupHome();
  const f = encryptedBackup(home);
  const d = fakeDocker('', undefined, { tables: RESTORE_TABLES });
  fakeMysqlbinlog(d, REAL_SKIP);
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /回放时跳过 3 条账号 \/ 授权语句（GRANT、REVOKE 等；crm-app 启动时会按 RuntimeGrants 重新授权）/);
  const replay = d.mysqlIn().find((x) => x.includes('-- 假的 binlog 回放'));
  assert.ok(replay, '回放了 binlog');
  assert.doesNotMatch(replay, /^(GRANT|REVOKE)\b/m);
  assert.ok(replay.includes('CREATE DEFINER=`fx_mig`@`%` TRIGGER t_ai'));
});

test('B8-2 crm restore --until：binlog 只回放到那个 UTC 时刻（mysqlbinlog --stop-datetime）；早于全量的备份时刻 → 拒绝、库不动；格式不对 → 退出码 2', () => {
  const { home } = backupHome();
  const f = encryptedBackup(home);
  const d = fakeDocker('', undefined, { tables: RESTORE_TABLES });
  const args = fakeMysqlbinlog(d);
  const r = restoreRun(['restore', f, '--operator', 'Amos', '--until', '2099-12-30 05:00:00'], sys(), d, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.ok(args().includes('--stop-datetime=2099-12-30 05:00:00'), args().join(' '));
  const d2 = fakeDocker('', undefined, { tables: RESTORE_TABLES });
  fakeMysqlbinlog(d2);
  const r2 = restoreRun(['restore', f, '--operator', 'Amos', '--until', '2000-01-01 00:00:00'], sys(), d2, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r2.status, 1);
  assert.match(r2.stdout, /早于这份全量的备份时刻/);
  dbUntouched(d2, '--until 太早');
  assert.deepEqual(resetCalls(d2), ['/internal/ops/refused']);
  const d3 = fakeDocker();
  const r3 = restoreRun(['restore', f, '--operator', 'Amos', '--until', '昨天'], sys(), d3, '', { env: { CRM_HOME: home } });
  assert.equal(r3.status, 2);
  assert.equal(d3.calls(), '');
});

test('B8-2 crm restore 加密全量拒绝：私钥不对 / 格式不对 / 没有终端 / 没配公钥（Q9 导不了审计）/ 文件名不对 → 退出码 1、库不动、不留明文；备份正在跑（备份锁）→ 拒绝、库不动', () => {
  const { home } = backupHome();
  const f = encryptedBackup(home);
  for (const [input, o, why] of [
    [`${OTHER.key}\n旧实例已停止\n`, {}, /解不开：私钥不对/],
    ['AGE-SECRET-KEY-1abc\n旧实例已停止\n', {}, /私钥格式不对/],
    ['', { tty: false }, /没有终端，不能输入私钥/],
  ]) {
    const d = fakeDocker('', undefined, { tables: RESTORE_TABLES });
    fakeMysqlbinlog(d);
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, input, { env: { CRM_HOME: home }, ...o });
    assert.equal(r.status, 1, r.stdout + r.stderr);
    assert.match(r.stdout, why);
    assert.match(r.stdout, /库没动/);
    dbUntouched(d, String(why));
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
    assert.ok(!r.stdout.includes('AGE-SECRET-KEY-1abc'), '不显示输入的私钥');
    assert.deepEqual(backupsOf(home).filter((x) => x.startsWith('.restore-')), []);
  }
  // 没配公钥：恢复前没法把审计表导出加密（Q9）→ 不恢复，也不问私钥
  const h2 = backupHome({ CRM_BACKUP_AGE_RECIPIENT: '' }).home;
  const d2 = fakeDocker('', undefined, { tables: RESTORE_TABLES });
  const r2 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d2, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: h2 } });
  assert.equal(r2.status, 1);
  assert.deepEqual(resetCalls(d2), ['/internal/ops/refused']);
  assert.match(r2.stdout, /没有备份公钥 CRM_BACKUP_AGE_RECIPIENT/);
  assert.doesNotMatch(r2.stdout, /age 私钥/);
  dbUntouched(d2, '没配公钥');
  // 文件名不是 crm backup 写的
  const odd = join(tmp('crm-odd-'), 'crm-full-x.tar.age');
  writeFileSync(odd, 'x');
  const d3 = fakeDocker();
  const r3 = restoreRun(['restore', odd, '--operator', 'Amos'], sys(), d3, '', { env: { CRM_HOME: home } });
  assert.equal(r3.status, 1);
  assert.deepEqual(resetCalls(d3), ['/internal/ops/refused']);
  assert.match(r3.stdout, /加密备份的文件名不对/);
  // 备份正在跑（另一个描述符锁着 backups 目录）：输完私钥和确认后、停容器之前拒绝；环境变量里的锁标记不算数
  for (const env of [{}, { CRM_BACKUP_LOCKED: '1', CRM_LOCKED: '1' }]) {
    const d4 = fakeDocker('', undefined, { tables: RESTORE_TABLES });
    fakeMysqlbinlog(d4);
    const r4 = spawnSync('bash', ['-c', 'source "$1"; source "$2"; have_tty() { return 0; }; deploy_service_busy() { return 1; }; exec 7<"$CRM_HOME/backups"; flock -n 7 || exit 99; shift 2; main "$@"', '_', CRM, sys(), 'restore', f, '--operator', 'Amos'], {
      env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, ...env, PATH: `${d4.bin}:${process.env.PATH}` },
      input: `${AMOS.key}\n旧实例已停止\n`,
      encoding: 'utf8',
    });
    assert.equal(r4.status, 1, r4.stdout + r4.stderr);
    assert.match(r4.stdout, /crm backup 正在执行（备份和恢复互斥），库没动/);
    dbUntouched(d4, '备份锁');
    assert.ok(!existsSync(join(home, '.restoring')));
  }
});

test('B8-2 加密恢复中途失败：binlog 回放失败 → 不写暂停状态、不换证件卷、不起应用，记号留着、高级提醒', () => {
  const { home } = backupHome();
  const f = encryptedBackup(home);
  const d = fakeDocker('', undefined, { tables: RESTORE_TABLES, binlogFail: true });
  fakeMysqlbinlog(d);
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /回放 binlog 没成功/);
  assert.ok(!d.mysqlIn().some((x) => x.includes('-- restore.sql 开始')), '没写暂停状态');
  assert.equal(d.kycIn(), null, '没换证件卷');
  assert.ok(!composeCalls(d).some((c) => / up -d /.test(c)), '没起应用');
  assert.ok(existsSync(join(home, '.restoring')));
  assert.deepEqual(backupsOf(home).filter((x) => x.startsWith('.restore-')), [], '明文临时目录照样删');
});

test('B8-2 机器检查：加密 / 解密只用公钥加密、私钥只经管道给 age（不写文件、不进命令行参数）；恢复的临时目录只在 backups 里用 mktemp 建', () => {
  const text = readFileSync(CRM, 'utf8');
  const enc = [...text.matchAll(/\bage -r "\$[a-z]+"/g)];
  assert.ok(enc.length >= 2, '加密都用 age -r <公钥>');
  assert.doesNotMatch(text, /age-keygen(?! 生成)/, '服务器上不生成密钥对（私钥不放服务器）');
  const dec = [...text.matchAll(/age -d [^\n]*/g)].map((m) => m[0]);
  assert.ok(dec.length >= 2);
  for (const l of dec) assert.match(l, /^age -d -i <\(printf '%s\\n' "\$key"\)/, `私钥只经进程替换的管道：${l}`);
  assert.doesNotMatch(text, /\$key"? *>/, '私钥不重定向进文件');
  assert.match(text, /RESTORE_STAGE="\$\(mktemp -d "\$CRM_HOME\/backups\/\.restore-XXXXXX"\)"/);
  assert.match(text, /^restore_cleanup\(\) \{ if \[ -n "\$RESTORE_STAGE" \]; then rm -rf -- "\$RESTORE_STAGE"; fi; return 0; \}$/m);
});

// ======================= #166 复审（crm-B8-2#2） =======================
test('#166 复审 🟡2 上次被 kill -9 / 断电留下的明文临时目录（backups/.stage-*、.restore-*）：备份、加密恢复拿到备份锁后先清掉；名字不像 mktemp 建的、备份包本身不动', () => {
  const { home } = backupHome();
  const dir = join(home, 'backups');
  mkdirSync(dir, { mode: 0o700 });
  const plant = () => {
    for (const n of ['.stage-a1B2c3', '.restore-Zz9yX8']) {
      mkdirSync(join(dir, n), { recursive: true });
      writeFileSync(join(dir, n, 'db.sql'), 'INSERT INTO audit_log VALUES (1); -- 明文');
    }
    mkdirSync(join(dir, '.stage-keep'), { recursive: true }); // 不是 6 位：不是 mktemp 建的，不碰
  };
  plant();
  const d = fakeDocker('', resolvedProd(), { dump: FULL_DUMP, kyc: kycTar() });
  const r = bk(['backup', '--full'], { home, d });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /清掉了上次中断留下的 2 个明文临时目录/);
  assert.deepEqual(readdirSync(dir).filter((x) => /^\.(stage|restore)-/.test(x)).sort(), ['.stage-keep']);
  assert.equal(pkgs(dir, 'full').length, 1, '这次的全量照常写好');
  // 加密恢复：解开之前清残留，自己的临时目录用完也删
  const f = encryptedBackup(home);
  plant();
  const d2 = fakeDocker('', undefined, { tables: RESTORE_TABLES, dump: '-- 审计\n' });
  fakeMysqlbinlog(d2);
  const r2 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d2, `${AMOS.key}\n旧实例已停止\n`, { env: { CRM_HOME: home } });
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.match(r2.stdout, /清掉了上次中断留下的 2 个明文临时目录/);
  assert.deepEqual(readdirSync(dir).filter((x) => /^\.(stage|restore)-/.test(x)).sort(), ['.stage-keep']);
  // 测试环境的 .sql.gz 恢复：拿锁后同样清
  plant();
  const h3 = tmp('crm-home-');
  const f3 = backupFile();
  mkdirSync(join(h3, 'backups', '.restore-Qq1Ww2'), { recursive: true });
  const r3 = restoreRun(['restore', f3, '--operator', 'Amos'], sys(), fakeDocker(), '旧实例已停止\n', { env: { CRM_HOME: h3 } });
  assert.equal(r3.status, 0, r3.stdout + r3.stderr);
  assert.ok(!existsSync(join(h3, 'backups', '.restore-Qq1Ww2')));
});

test('#166 复审 🟡3 restore 也用 backup_lock create：从没备份过（没有 backups 目录）也建目录、真拿到锁，恢复期间备份拿不到锁', () => {
  for (const kind of ['sql.gz', 'age']) {
    let home;
    let f;
    let d;
    let input = '旧实例已停止\n';
    if (kind === 'age') {
      home = backupHome().home;
      f = encryptedBackup(home);
      d = fakeDocker('', undefined, { tables: RESTORE_TABLES, dump: '-- 审计\n' });
      fakeMysqlbinlog(d);
      input = `${AMOS.key}\n${input}`;
    } else {
      home = tmp('crm-home-');
      f = backupFile();
      d = fakeDocker();
    }
    assert.equal(existsSync(join(home, 'backups')), kind === 'age', '测试环境从没备份过：没有 backups 目录');
    const probe = join(tmp('crm-probe-'), 'p');
    // 恢复拿完锁后（等 crm update 那一步）另起一个进程试着拿备份锁：应该拿不到
    const busy = `flock -n "$CRM_HOME/backups" true && echo free >> '${probe}' || echo held >> '${probe}'; return 1`;
    const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, input, { env: { CRM_HOME: home }, busy });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    assert.equal(readFileSync(probe, 'utf8'), 'held\n', `${kind}：恢复期间备份锁被恢复占着`);
    assert.ok(statSync(join(home, 'backups')).isDirectory());
  }
});

test('#166 复审 🟡5 setup 粘私钥检测：去掉前后空白、不分大小写再判，对每一项都生效（不只是备份公钥那一项）；不写、不显示', () => {
  const home = prodHome();
  const before = readFileSync(join(home, '.env'), 'utf8');
  const first = SETUP_ORDER[0];
  const rest = '\n'.repeat(SETUP_ORDER.length - 1);
  // 第一项：前后带空格的小写私钥 → 拒绝，再回车保留；备份公钥：带空格和 Tab 的私钥 → 拒绝，再填公钥
  const input = `  ${AMOS.key.toLowerCase()}  \n\n${rest}\t${AMOS.key} \n${AMOS.pub}\n/srv/offsite-b82\n`;
  const r = b8(['setup'], { d: fakeDocker(), home, input });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, new RegExp(`${first}：输入的内容里有 age 私钥（AGE-SECRET-KEY），私钥不能放到服务器上，没写进去`));
  assert.match(r.stdout, /CRM_BACKUP_AGE_RECIPIENT：这是 age 私钥（AGE-SECRET-KEY 开头），私钥不能放到服务器上，没写进去/);
  const after = readFileSync(join(home, '.env'), 'utf8');
  assert.ok(!after.toUpperCase().includes('AGE-SECRET-KEY'), '私钥没进 .env');
  assert.equal(envOf(home)[first], Object.fromEntries(before.split('\n').filter((l) => l.includes('=')).map((l) => [l.slice(0, l.indexOf('=')), l.slice(l.indexOf('=') + 1)]))[first], '第一项保留原值');
  assert.equal(envOf(home).CRM_BACKUP_AGE_RECIPIENT, AMOS.pub);
  assert.ok(!(r.stdout + r.stderr).toUpperCase().includes(AMOS.key.toUpperCase()), '屏幕上没有私钥');
});

// ======================= #163 审查 🟡（并进 B8-2 做） =======================
test('#163 🟡1 install --production 生成的内部密码、2FA 钥匙、证件密钥、网关令牌，一个都不出现在任何外部命令的参数里（ps 看得到 argv）：awk、python3、sed、grep、cut 换成记参数的替身', () => {
  const home = tmp('crm-home-');
  const sd = tmp('crm-sd-');
  const d = fakeDocker();
  const spy = tmp('crm-argv-');
  const log = join(spy, 'argv.log');
  for (const c of ['awk', 'python3', 'sed', 'grep', 'cut']) {
    const real = execFileSync('sh', ['-c', `command -v ${c}`], { encoding: 'utf8' }).trim();
    writeFileSync(join(spy, c), `#!/bin/sh\nprintf '%s\\n' "${c} $*" >> '${log}'\nexec '${real}' "$@"\n`);
    chmodSync(join(spy, c), 0o755);
  }
  const r = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${spy}:${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const argv = readFileSync(log, 'utf8');
  assert.match(argv, /^awk /m, '替身确实被调到了');
  const env = envOf(home);
  const secrets = ['CRM_DB_PASSWORD', 'CRM_DB_MIGRATE_PASSWORD', 'CRM_DB_BACKUP_PASSWORD', 'CRM_DB_RESTORE_PASSWORD', 'CRM_TOTP_KEY', 'CRM_DOC_KEYS', 'CRM_DOC_HMAC_KEY', 'GATEWAY_SERVICE_TOKEN'];
  for (const k of secrets) {
    assert.ok(env[k] && env[k].length >= 16, `${k} 生成了`);
    const bare = env[k].replace(/^v1:/, '');
    assert.ok(!argv.includes(bare), `${k} 的值出现在命令参数里`);
  }
  // B8-2：备份账号的密码同样在本机生成；备份定时器写好了（每小时调 crm backup --scheduled）
  assert.match(env.CRM_DB_BACKUP_PASSWORD, /^[0-9a-f]{48}$/);
  assert.match(env.CRM_DB_RESTORE_PASSWORD, /^[0-9a-f]{48}$/, '恢复账号的密码也在本机生成（#166 复审 🟡A）');
  assert.notEqual(env.CRM_DB_RESTORE_PASSWORD, env.CRM_DB_BACKUP_PASSWORD);
  assert.match(readFileSync(join(sd, 'crm-backup.service'), 'utf8'), /ExecStart=\S+\/crm backup --scheduled$/m);
  assert.match(readFileSync(join(sd, 'crm-backup.timer'), 'utf8'), /OnCalendar=\*-\*-\* \*:07:00/);
  assert.equal(env.CRM_BACKUP_AGE_RECIPIENT, '', '公钥由 Amos 用 setup 填');
  // 测试环境不写备份定时器
  const h2 = tmp('crm-home-');
  const sd2 = tmp('crm-sd-');
  assert.equal(asRoot(['install'], { CRM_HOME: h2, CRM_SYSTEMD_DIR: sd2, PATH: `${d.bin}:${process.env.PATH}` }).status, 0);
  assert.ok(!existsSync(join(sd2, 'crm-backup.timer')));
});

test('#163 🟡2 / 🟡5 crm restore 拿不到部署锁（rollback / 另一次 restore 正拿着）→ 拒绝、库不动、不写恢复记号；环境里带 CRM_LOCKED=1 也一样拿不到', () => {
  const f = backupFile();
  for (const env of [{}, { CRM_LOCKED: '1' }]) {
    const home = tmp('crm-home-');
    const d = fakeDocker();
    const r = spawnSync('bash', ['-c', 'source "$1"; source "$2"; have_tty() { return 0; }; deploy_service_busy() { return 1; }; exec 7<"$CRM_HOME"; flock -n 7 || exit 99; shift 2; main "$@"', '_', CRM, sys(), 'restore', f, '--operator', 'Amos'], {
      env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, ...env, PATH: `${d.bin}:${process.env.PATH}` },
      input: '旧实例已停止\n',
      encoding: 'utf8',
    });
    assert.equal(r.status, 1, r.stdout + r.stderr);
    assert.match(r.stdout, /部署锁被占（crm rollback、另一次 restore 或自动更新正在执行；可能是每分钟的自动更新正在执行，等 1 分钟再试），库没动/);
    dbUntouched(d, '部署锁');
    assert.ok(!existsSync(join(home, '.restoring')));
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  }
});

test('#163 🟡3 隐藏输入在真的伪终端里不回显：crm setup 输的值不出现在终端输出里；把 read -s 的 -s 去掉的副本 → 这条用例能抓到回显', () => {
  const drive = (tool) => spawnSync('python3', ['-I', '-c', `
import os, pty, select, sys, time
tool, home, vals = sys.argv[1], sys.argv[2], sys.argv[3:]
pid, fd = pty.fork()
if pid == 0:
    os.environ.update({"CRM_HOME": home, "SUDO_USER": "", "SSH_CONNECTION": ""})
    os.execvp("bash", ["bash", "-c", 'source "$1"; real_uid() { echo 0; }; main setup', "_", tool])
out, i, end = b"", 0, time.time() + 60
while time.time() < end:
    r, _, _ = select.select([fd], [], [], 0.5)
    if not r: continue
    try: chunk = os.read(fd, 4096)
    except OSError: break
    if not chunk: break
    out += chunk
    if out.rstrip(b" ").endswith("：".encode()):
        time.sleep(0.2)
        os.write(fd, ((vals[i] if i < len(vals) else "") + "\\r").encode()); i += 1
os.waitpid(pid, 0)
sys.stdout.write(out.decode("utf-8", "replace"))
`, tool, home(), ...vals], { encoding: 'utf8', timeout: 90000 });
  const home = () => prodHome({}, { setup: false });
  const vals = SETUP_ORDER.map((k) => FAKE_SETUP[k]);
  const ok = drive(CRM);
  assert.equal(ok.status, 0, ok.stderr);
  assert.match(ok.stdout, /MT5_URL（/);
  assert.match(ok.stdout, /启动检查：通过/);
  for (const v of vals) assert.ok(!ok.stdout.includes(v), `伪终端里回显了：${v}`);
  // 变异：去掉 -s 的副本，同一个驱动应当看见回显（证明这条用例真能抓到）
  const mutant = join(tmp('crm-mut-'), 'crm');
  writeFileSync(mutant, readFileSync(CRM, 'utf8').replace('IFS= read -r -s line || true', 'IFS= read -r line || true'), { mode: 0o755 });
  const bad = drive(mutant);
  assert.ok(vals.some((v) => bad.stdout.includes(v)), '去掉 -s 后应当看见回显');
});

test('#163 🟡4 update --resume：先拿部署锁（拿不到 → 拒绝）；正在恢复数据（.restoring 在）→ 拒绝；两种都不删暂停记号、不碰容器', () => {
  const home = rollbackHome();
  writeFileSync(join(home, '.paused'), '由 Amos 回滚到 bbbbbbb2222\n');
  writeFileSync(join(home, '.restoring'), '');
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const r = b8(['update', '--resume', '--operator', 'Amos'], { d, home });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /正在恢复数据.*不能恢复自动更新/);
  assert.ok(existsSync(join(home, '.paused')));
  assert.deepEqual(composeCalls(d), []);
  rmSync(join(home, '.restoring'));
  for (const env of [{}, { CRM_LOCKED: '1' }]) {
    const d2 = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
    const r2 = b8(['update', '--resume', '--operator', 'Amos'], { d: d2, home, extra: 'exec 7<"$CRM_HOME"; flock -n 7 || exit 99;', env });
    assert.equal(r2.status, 1, r2.stdout);
    assert.match(r2.stdout, /部署锁被占（crm rollback、restore 或自动更新正在执行；可能是每分钟的自动更新正在执行，等 1 分钟再试），没恢复/);
    assert.ok(existsSync(join(home, '.paused')));
    assert.deepEqual(composeCalls(d2), []);
  }
});

test('#163 🟡6 回滚计划：发布记录里迁移号读不到（V?）时照样提醒"回滚后核对只增表权限、先 REVOKE"', () => {
  const home = rollbackHome();
  writeFileSync(join(home, '.releases'), readFileSync(join(home, '.releases'), 'utf8').replace('\tV62\t', '\tV?\t'));
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd());
  const cur = `service_image_ref() { case "$1" in mt-gateway) echo ${REF('c').replace('crm-app', 'crm-mt-gateway')} ;; crm-app) echo ${REF('c')} ;; web) echo ${REF('c').replace('crm-app', 'crm-web')} ;; esac; };`;
  const r = b8(['rollback', '--operator', 'Amos'], { d, home, extra: cur });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.ok(!existsSync(join(home, '.paused')), '只打印计划');
  assert.match(r.stdout, /迁移号不清楚（现在 V\?、目标 V60/);
  assert.match(r.stdout, /REVOKE/);
});

test('#163 🟡7 .ops-queue 满 100 行时只丢最旧的告警，服务器命令的审计一行都不丢', () => {
  const home = tmp('crm-home-');
  const q = join(home, '.ops-queue');
  const audit = JSON.stringify({ path: '/internal/ops/server-audit', body: { command: 'rollback', operator: 'Amos', detail: 'x', atUtc: '2026-12-01T00:00:00', identity: {} } });
  const alertLine = (i) => JSON.stringify({ path: '/internal/ops/deploy-alerts', body: { alerts: [{ kind: 'health', detail: `a${i}`, atUtc: `2026-11-${String((i % 28) + 1).padStart(2, '0')}T${String(i % 24).padStart(2, '0')}:00:00` }] } });
  writeFileSync(q, [audit, ...Array.from({ length: 99 }, (_, i) => alertLine(i))].join('\n') + '\n');
  const add = (body) => spawnSync('bash', ['-c', 'source "$1"; ops_queue_add /internal/ops/deploy-alerts "$2"', '_', CRM, body], { env: { ...process.env, CRM_HOME: home }, encoding: 'utf8' });
  for (let i = 0; i < 5; i++) assert.equal(add(JSON.stringify({ alerts: [{ kind: 'web', detail: `n${i}`, atUtc: `2026-12-2${i}T10:00:00` }] })).status, 0);
  const lines = readFileSync(q, 'utf8').split('\n').filter(Boolean);
  assert.equal(lines.length, 100);
  assert.equal(lines[0], audit, '审计还在');
  assert.ok(!lines.includes(alertLine(0)), '丢的是最旧的告警');
  assert.match(lines.at(-1), /"n4"/);
  // 全是审计时也不丢（宁可超过 100 行）
  writeFileSync(q, Array.from({ length: 100 }, () => audit).join('\n') + '\n');
  add(JSON.stringify({ alerts: [{ kind: 'web', detail: 'z', atUtc: '2026-12-23T10:00:00' }] }));
  const l2 = readFileSync(q, 'utf8').split('\n').filter(Boolean);
  assert.equal(l2.filter((l) => l === audit).length, 100);
});

test('B8-2 追加 crm update 比对工具版本：正在跑的 crm-app 镜像标签里的 deploy/crm 校验值和本机 $CRM_HOME/crm 不一样 → 醒目提示 + 带提交号和校验值的更新步骤，不自动替换；一样、镜像没标签、本机没有工具 → 不提示', () => {
  const tool = '#!/bin/sh\n# 旧版工具\n';
  const sha = (t) => execFileSync('sha256sum', { input: t, encoding: 'utf8' }).split(' ')[0];
  const rev = 'abcdef1234567890abcdef1234567890abcdef12';
  const newSha = 'e'.repeat(64);
  const home = homeWithEnv({});
  writeFileSync(join(home, 'crm'), tool, { mode: 0o755 });
  const d = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { toolLabel: `${newSha} ${rev}` });
  const r = update(home, d);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /！！！工具版本旧：\S+\/crm 和正在跑的镜像（版本 abcdef123456）配套的那一版不一样（本机 [0-9a-f]{12}…，应为 eeeeeeeeeeee…）/);
  assert.match(r.stdout, /请按项目地图"更新工具"一节用 crm tool-verify 核实后更新（只提示，不会自动替换）/);
  // crm-compose-gate#5（#305 方案第 4 轮 B，🔴1）：标签里的提交号、校验值只当线索，不再给照着就能装的 curl / sha256sum 命令，改成 tool-verify
  assert.ok(r.stdout.includes(`更新步骤（在服务器上由 Amos 执行）：sudo ${home}/crm tool-verify ${rev}`), r.stdout);
  assert.match(r.stdout, /镜像标签里的提交号 abcdef1234567890abcdef1234567890abcdef12只当线索（镜像可能被篡改）：tool-verify 向 GitHub 核实它在受信分支上/);
  assert.doesNotMatch(r.stdout, /curl|sha256sum -c|sudo install/, '不给照着就能装的命令');
  // 标签里的提交号不是 40 位：不照抄进命令，写占位
  const r1 = update(home, fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { toolLabel: `${newSha} abc1234` }));
  assert.ok(r1.stdout.includes(`sudo ${home}/crm tool-verify <40 位提交号>`), r1.stdout);
  assert.doesNotMatch(r1.stdout, /abc1234/);
  assert.equal(readFileSync(join(home, 'crm'), 'utf8'), tool, '不自动替换');
  assert.ok(d.calls().includes('container inspect -f'), '读的是正在跑的容器的标签');
  for (const [label, why] of [[`${sha(tool)} ${rev}`, '一样'], ['', '镜像没有标签'], ['<no value> <no value>', '老镜像']]) {
    const d2 = fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { toolLabel: label });
    const r2 = update(home, d2);
    assert.equal(r2.status, 0);
    assert.doesNotMatch(r2.stdout, /工具版本旧/, why);
  }
  const h2 = homeWithEnv({});
  const r3 = update(h2, fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { toolLabel: `${newSha} ${rev}` }));
  assert.doesNotMatch(r3.stdout, /工具版本旧/, '本机没有工具文件（只在测试里）');
  // CI 打镜像带上这个标签，值是同一个提交的 deploy/crm 校验值
  const ci = readFileSync(join(dirname(CRM), '..', '.github', 'workflows', 'ci.yml'), 'utf8');
  assert.match(ci, /--label app\.crm\.deploy-tool\.sha256="\$\(sha256sum deploy\/crm \| cut -d' ' -f1\)"/);
});

// ---- crm-a-batch#3#7：编排文件跟上镜像（遗留 crm-sim-restore-topup#1 第 1 条）----
const sha256 = (t) => createHash('sha256').update(t).digest('hex');
const COMPOSE_REV = 'abcdef1234567890abcdef1234567890abcdef12';
/** 镜像标签里的一份编排：label = "<sha256> <提交号>"，body = gzip + base64 的全文 */
const composeTag = (text, rev = COMPOSE_REV) => ({ label: `${sha256(text)} ${rev}`, body: gzipSync(Buffer.from(text)).toString('base64') });
const OLD_COMPOSE = 'name: crm\nservices: {}\n# 装机时那一版\n';
const NEW_COMPOSE = 'name: crm\nservices: {}\n# 新版本加了卷\n';
/** 测试环境的家目录：compose.yml = text，.compose.sha256 = rec（null = 没有记录：这个功能之前装的） */
function composeHome(text, rec = sha256(text), mk = () => homeWithEnv({})) {
  const home = mk();
  writeFileSync(join(home, 'compose.yml'), text, { mode: 0o644 });
  if (rec !== null) writeFileSync(join(home, '.compose.sha256'), `${rec}\n`);
  return home;
}
const composeAlerts = (out) => out.split('\n').filter((l) => l.startsWith('告警：！！！编排文件旧'));

test('crm-a-batch#3#7 crm update 比对编排文件：一致 → 不告警（没有记录就补上）；旧了 → 告警一次、带 update-compose 命令、不自动替换；同一对再跑只提醒"已告警过"；镜像又换一版 → 再告警；镜像没标签 / crm-app 没在跑 → 不比', () => {
  const app = 'crm-crm-app-1\ncrm-mysql-1\n';
  // 一致：不告警，没有记录的补上记录
  const same = composeHome(NEW_COMPOSE, null);
  let r = update(same, fakeDocker(app, resolved(), { compose: { test: composeTag(NEW_COMPOSE), prod: composeTag(OLD_COMPOSE) } }));
  assert.equal(r.status, 0, r.stderr);
  assert.deepEqual(composeAlerts(r.stdout), []);
  assert.doesNotMatch(r.stdout, /编排文件旧/);
  assert.equal(readFileSync(join(same, '.compose.sha256'), 'utf8').trim(), sha256(NEW_COMPOSE), '一致时补记是哪一版');
  // 旧了（本机还是装的那一版）：测试环境比的是测试编排那一份
  const home = composeHome(OLD_COMPOSE);
  const d = fakeDocker(app, resolved(), { compose: { test: composeTag(NEW_COMPOSE), prod: composeTag(OLD_COMPOSE) } });
  r = update(home, d);
  assert.equal(r.status, 0, r.stderr);
  const a = composeAlerts(r.stdout);
  assert.equal(a.length, 1, r.stdout);
  assert.match(a[0], new RegExp(`编排文件旧：\\S+/compose\\.yml 和正在跑的镜像（版本 abcdef123456）配套的测试编排（deploy/compose\\.yml）不一样（本机 ${sha256(OLD_COMPOSE).slice(0, 12)}…，应为 ${sha256(NEW_COMPOSE).slice(0, 12)}…）`));
  assert.match(a[0], /更新：sudo crm update-compose --operator <姓名>（先打印计划，加 --confirm 才换；先备份、核对能被 compose 解析再替换；不会自动替换）/);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), OLD_COMPOSE, '不自动替换');
  // 同一对再跑两次：不再告警，只提醒
  for (let i = 0; i < 2; i++) {
    r = update(home, d);
    assert.equal(r.status, 0);
    assert.deepEqual(composeAlerts(r.stdout), [], '同一对只告警一次');
    assert.match(r.stdout, /提醒（已告警过，不再重复发）：！！！编排文件旧/);
  }
  // 镜像又换了一版编排：另一对，再告警一次
  const NEWER = NEW_COMPOSE + '# 又改了\n';
  r = update(home, fakeDocker(app, resolved(), { compose: { test: composeTag(NEWER) } }));
  assert.equal(composeAlerts(r.stdout).length, 1, '换了一版要再告警');
  // 不比：镜像没标签、标签不是校验值、crm-app 没在跑
  for (const [opts, why] of [[{}, '镜像没标签'], [{ compose: { test: { label: '<no value> <no value>' } } }, '老镜像'], [{ noApp: true, compose: { test: composeTag(NEW_COMPOSE) } }, 'crm-app 没在跑']]) {
    const h = composeHome(OLD_COMPOSE);
    const r2 = update(h, fakeDocker(app, resolved(), opts));
    assert.equal(r2.status, 0, why);
    assert.doesNotMatch(r2.stdout, /编排文件旧/, why);
    assert.ok(!existsSync(join(h, '.compose-alerted')), why);
  }
  // 测试服更新到一致后：告警记号清掉（以后再旧了还会告警）
  writeFileSync(join(home, 'compose.yml'), NEWER);
  r = update(home, fakeDocker(app, resolved(), { compose: { test: composeTag(NEWER) } }));
  assert.doesNotMatch(r.stdout, /编排文件旧/);
  assert.ok(!existsSync(join(home, '.compose-alerted')));
  // CI 打 crm-app 镜像带上这四个标签，值来自同一个提交的两份编排
  const ci = readFileSync(join(dirname(CRM), '..', '.github', 'workflows', 'ci.yml'), 'utf8');
  for (const [tag, file] of [['app.crm.deploy-compose', 'deploy/compose.yml'], ['app.crm.deploy-compose-prod', 'deploy/compose.prod.yml']]) {
    assert.ok(ci.includes(`--label ${tag}.sha256="$(sha256sum ${file} | cut -d' ' -f1)"`), tag);
    assert.ok(ci.includes(`--label ${tag}.gzb64="$(gzip -9nc ${file} | base64 -w0)"`), tag);
  }
  assert.match(ci, /if \[ "\$\{pair%%:\*\}" = crm-app \]; then extra=\("\$\{compose_labels\[@\]\}"\); fi/);
});

test('crm-a-batch#3#7 本机改过的编排不悄悄覆盖：和装的时候那一版不一样 → 告警写明"手工改过"、给 --diff；没有记录（这个功能之前装的）→ 写明"不知道装的是哪一版"', () => {
  const app = 'crm-crm-app-1\ncrm-mysql-1\n';
  const edited = OLD_COMPOSE + '# 运维手工加的一行\n';
  const home = composeHome(edited, sha256(OLD_COMPOSE));
  let r = update(home, fakeDocker(app, resolved(), { compose: { test: composeTag(NEW_COMPOSE) } }));
  let a = composeAlerts(r.stdout);
  assert.equal(a.length, 1, r.stdout);
  assert.match(a[0], new RegExp(`本机这份还被手工改过（和装的时候那一版 ${sha256(OLD_COMPOSE).slice(0, 12)}… 也不一样），不会被覆盖。先看差别：sudo crm update-compose --diff；本机改的不要了再加 --overwrite-local`));
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), edited);
  const h2 = composeHome(OLD_COMPOSE, null);
  r = update(h2, fakeDocker(app, resolved(), { compose: { test: composeTag(NEW_COMPOSE) } }));
  a = composeAlerts(r.stdout);
  assert.equal(a.length, 1);
  assert.match(a[0], /不知道本机装的是哪一版（装机时还没有记录），可能手工改过。先看差别：sudo crm update-compose --diff；确认后加 --overwrite-local/);
  assert.ok(!existsSync(join(h2, '.compose.sha256')), '不一致时不替它补记录（补了就把"可能改过"当成"没改过"了）');
});

test('crm-a-batch#3#7 生产机：比的是生产编排那一份；告警记进 .ops-queue（类别 compose，不借用 config），报给 crm-app 只报一次', () => {
  const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { test: composeTag(OLD_COMPOSE), prod: composeTag(NEW_COMPOSE) } });
  let r = update(home, d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /配套的生产编排（deploy\/compose\.prod\.yml）不一样/);
  const sent = () => d.execIn().filter((b) => b.alerts).flatMap((b) => b.alerts).filter((x) => x.kind === 'compose');
  assert.equal(sent().length, 1, '报进 crm-app 一条 compose 类告警');
  assert.match(sent()[0].detail, /^！！！编排文件旧：/);
  r = update(home, d);
  assert.equal(r.status, 0);
  assert.equal(sent().length, 1, '同一对不再报');
  // 测试编排那一份和本机一样也不算一致（生产机不看它）
  assert.ok(!existsSync(join(home, '.ops-queue')) || !readFileSync(join(home, '.ops-queue'), 'utf8').includes('"compose"'));
});

/** 跑 sudo crm update-compose（生产机、Amos 经 SSH 公钥登录，执行人核对照真的走） */
// crm-compose-gate#5：换进来的编排只认工具里写死的 sha（KNOWN_COMPOSE_TEST / _PROD）。用例里的编排是造出来的，source 工具后把两个值换成 known（默认 NEW_COMPOSE 的）
const uc = (args, { d, home, known = sha256(NEW_COMPOSE) }) => b8(['update-compose', ...args], { d, home, extra: `KNOWN_COMPOSE_TEST=${known}; KNOWN_COMPOSE_PROD=${known};` });
const composeBaks = (home) => readdirSync(home).filter((f) => f.startsWith('compose.yml.bak-'));
test('crm-a-batch#3#7 crm update-compose：不带 --confirm 只打印计划、不动文件；--confirm 先核校验值、按 compose 解析核对，再备份旧文件、替换、记下版本、报审计；之后 --check 一致、update 不再告警', () => {
  const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  chmodSync(join(home, 'compose.yml'), 0o640);
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: composeTag(NEW_COMPOSE) } });
  let r = uc(['--check'], { d, home });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /编排文件旧：/);
  r = uc(['--diff'], { d, home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /^-# 装机时那一版$/m);
  assert.match(r.stdout, /^\+# 新版本加了卷$/m);
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.compose.new')), [], '--diff 不留临时文件');
  const plan = uc(['--operator', 'Amos'], { d, home });
  assert.equal(plan.status, 2, plan.stdout + plan.stderr);
  assert.match(plan.stdout, new RegExp(`编排文件更新计划：\\S+/compose\\.yml ${sha256(OLD_COMPOSE).slice(0, 12)}… → ${sha256(NEW_COMPOSE).slice(0, 12)}…（镜像版本 abcdef123456 里的生产编排（deploy/compose\\.prod\\.yml），是这版工具认的那一份，解析、核对通过）`));
  assert.match(plan.stdout, /确认就加 --confirm/);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), OLD_COMPOSE, '只打印计划');
  assert.deepEqual(composeBaks(home), []);
  assert.match(d.configCalls(), /-f \S+\/\.compose\.new\.\w+ /, '解析核对用的是新文件');
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), NEW_COMPOSE);
  assert.equal(statSync(join(home, 'compose.yml')).mode & 0o777, 0o640, '权限照旧');
  const baks = composeBaks(home);
  assert.equal(baks.length, 1);
  assert.match(baks[0], /^compose\.yml\.bak-\d{8}T\d{6}Z$/);
  assert.equal(readFileSync(join(home, baks[0]), 'utf8'), OLD_COMPOSE, '旧文件备份');
  assert.equal(readFileSync(join(home, '.compose.sha256'), 'utf8').trim(), sha256(NEW_COMPOSE));
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.compose.new')), []);
  const audit = d.execIn().filter((b) => b.command === 'update-compose' && b.detail);
  assert.equal(audit.length, 1);
  assert.equal(audit[0].operator, 'Amos');
  assert.match(audit[0].detail, new RegExp(`编排文件 ${sha256(OLD_COMPOSE).slice(0, 12)} → ${sha256(NEW_COMPOSE).slice(0, 12)}（镜像版本 abcdef123456，旧文件备份 compose\\.yml\\.bak-`));
  r = uc(['--check'], { d, home });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ 编排文件 \S+ 和正在跑的镜像（版本 abcdef123456）配套的生产编排（deploy\/compose\.prod\.yml）一致/);
  // harden-check 读的比对结果也马上是"一致"（不等下一轮 crm update；#301 prod-mainflow 里看到换完还显示"旧"）
  const hd = fakeDocker();
  const hr = b8(['harden-check'], { d: hd, home, extra: 'passwd_entries() { :; };' });
  assert.match(hr.stdout, /✓ 编排文件 \S+\/compose\.yml 和正在跑的镜像（版本 abcdef123456）配套（crm update /);
  assert.doesNotMatch(hr.stdout, /编排文件旧|那次比对之后改过/);
  assert.equal(hd.calls(), '');
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 0);
  assert.match(r.stdout, /不用换/);
  assert.equal(composeBaks(home).length, 1, '一致时不再备份');
  r = update(home, d);
  assert.doesNotMatch(r.stdout, /编排文件旧/);
});

test('crm-a-batch#3#7 crm update-compose 拒绝：新文件 compose 解析失败 / 核对不过 / 校验值对不上 → 不替换、原文件和记录都不动、不留临时文件；本机改过的、不知道哪一版的没有 --overwrite-local 不覆盖；镜像没带编排；不带执行人', () => {
  const app = 'crm-crm-app-1 crm\n';
  // files 是调用处 readdirSync(home) 的结果（家目录里没有备份、没有临时文件）
  const untouched = (files, home, text, rec, why) => {
    assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), text, `${why}：原文件没动`);
    assert.equal(existsSync(join(home, '.compose.sha256')) ? readFileSync(join(home, '.compose.sha256'), 'utf8').trim() : null, rec, `${why}：记录没动`);
    assert.deepEqual(files.filter((f) => f.startsWith('compose.yml.bak-')), [], `${why}：没有备份（没换）`);
    assert.deepEqual(files.filter((f) => f.startsWith('.compose.new')), [], `${why}：不留临时文件`);
  };
  // 解析失败（compose config 回错）
  let home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  let d = fakeDocker(app, null, { compose: { prod: composeTag(NEW_COMPOSE) } });
  let r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /拒绝：新编排文件 docker compose 解析失败（[^）]*）：没有替换，原文件没动/);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '解析失败');
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], '拒绝记审计');
  // 解析出来核对不过（生产编排里有 mt5-sim）
  home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  d = fakeDocker(app, resolvedProd({ 'mt5-sim': { mem_limit: MB, memswap_limit: MB } }), { compose: { prod: composeTag(NEW_COMPOSE) } });
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /拒绝：新编排文件核对没通过（生产编排里不能有 mt5-sim/);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '核对不过');
  // 标签里的全文和校验值对不上（被改过的镜像、截断的标签）
  home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  d = fakeDocker(app, resolvedProd(), { compose: { prod: { label: composeTag(NEW_COMPOSE).label, body: composeTag(NEW_COMPOSE + 'x').body } } });
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1);
  // crm-compose-gate#5：比的是取出来那份的 sha 和工具写死的值（标签里的 .sha256 只当提示），不等就拒、不显示内容
  assert.ok(r.stdout.includes(`拒绝：镜像里的编排文件不是这版工具认的那一份（镜像里的 sha256 = ${sha256(NEW_COMPOSE + 'x')}；这版工具认的 = ${sha256(NEW_COMPOSE)}）`), r.stdout);
  assert.doesNotMatch(r.stdout, /新版本加了卷/, '不显示内容');
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '校验值不对');
  d = fakeDocker(app, resolvedProd(), { compose: { prod: { label: composeTag(NEW_COMPOSE).label, body: '不是 base64！' } } });
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /拒绝：取不出镜像里的编排文件（标签不是 gzip \+ base64，或是空的）：没有替换，原文件没动/);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '全文坏了');
  // 本机改过的：没有 --overwrite-local 拒绝；加了才换，审计写明覆盖了本机改动
  const edited = OLD_COMPOSE + '# 手工改的\n';
  home = composeHome(edited, sha256(OLD_COMPOSE), () => prodHome());
  d = fakeDocker(app, resolvedProd(), { compose: { prod: composeTag(NEW_COMPOSE) } });
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /拒绝：编排文件旧：.*本机这份还被手工改过.*不会被覆盖/);
  untouched(readdirSync(home), home, edited, sha256(OLD_COMPOSE), '本机改过');
  r = uc(['--operator', 'Amos', '--overwrite-local'], { d, home });
  assert.equal(r.status, 2, '加了 --overwrite-local 也要先看计划');
  assert.match(r.stdout, /注意：会覆盖本机的手工改动（--overwrite-local）/);
  r = uc(['--operator', 'Amos', '--overwrite-local', '--confirm'], { d, home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), NEW_COMPOSE);
  assert.equal(readFileSync(join(home, composeBaks(home)[0]), 'utf8'), edited, '手工改的那份留在备份里');
  assert.match(d.execIn().filter((b) => b.command === 'update-compose' && b.detail).at(-1).detail, /，覆盖了本机改动）$/);
  // 不知道是哪一版（没有记录）：同样要 --overwrite-local
  home = composeHome(OLD_COMPOSE, null, () => prodHome());
  r = uc(['--operator', 'Amos', '--confirm'], { d, home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /不知道本机装的是哪一版/);
  untouched(readdirSync(home), home, OLD_COMPOSE, null, '没有记录');
  // 镜像没带编排文件：没有可换的
  home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  r = uc(['--operator', 'Amos', '--confirm'], { d: fakeDocker(app, resolvedProd()), home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /镜像没带编排文件/);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '没标签');
  assert.equal(uc(['--check'], { d: fakeDocker(app, resolvedProd()), home }).status, 2);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '没标签时 --check');
  // 不带执行人、参数不认
  r = uc(['--confirm'], { d, home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /--operator 必填/);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '不带执行人');
  assert.equal(uc(['--check', '--confirm'], { d, home }).status, 2);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '--check 带了 --confirm');
  assert.equal(uc(['--bogus'], { d, home }).status, 2);
  untouched(readdirSync(home), home, OLD_COMPOSE, sha256(OLD_COMPOSE), '参数不对');
});

test('crm-a-batch#3#8 update-compose 计划默认打印差别（不只两个校验值）；--diff 中途失败也不留临时文件；先记审计再写记录（写记录失败时审计已经报了）；回滚暂停中：--check / harden-check 写"回滚中，编排比镜像新"、不建议 update-compose，update-compose 拒绝，crm update 不告警', () => {
  const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: composeTag(NEW_COMPOSE) } });
  // 计划：打印差别
  let r = uc(['--operator', 'Amos'], { d, home });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout, /差别（- 本机，\+ 镜像里的）：/);
  assert.match(r.stdout, /^-# 装机时那一版$/m);
  assert.match(r.stdout, /^\+# 新版本加了卷$/m);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), OLD_COMPOSE, '只打印计划');
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.compose.new') || f.startsWith('compose.yml.bak-')), []);
  // --diff：取出来校验值不对 → 退出 1，临时文件也删了
  const dbad = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: { label: composeTag(NEW_COMPOSE).label, body: composeTag(NEW_COMPOSE + 'x').body } } });
  r = uc(['--diff'], { d: dbad, home });
  assert.equal(r.status, 1);
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.compose.new')), [], '--diff 失败也不留临时文件');
  // 写记录失败（.compose.sha256 被占成目录）：文件已换、审计已报，命令失败
  const h2 = composeHome(OLD_COMPOSE, null, () => prodHome());
  mkdirSync(join(h2, '.compose.sha256'));
  r = uc(['--operator', 'Amos', '--overwrite-local', '--confirm'], { d, home: h2 });
  assert.notEqual(r.status, 0, r.stdout);
  assert.equal(readFileSync(join(h2, 'compose.yml'), 'utf8'), NEW_COMPOSE);
  assert.equal(d.execIn().filter((b) => b.command === 'update-compose' && b.detail).length, 1, '审计在写记录之前就报了');
  // 回滚暂停中：正在跑的是旧镜像（它配套的是旧编排），本机编排比它新
  const h3 = composeHome(NEW_COMPOSE, undefined, () => prodHome());
  writeFileSync(join(h3, '.paused'), '2026-12-31T10:00:00 UTC 由 Amos 回滚到 1111111\n');
  const dold = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: composeTag(OLD_COMPOSE, '1111111aaaaaaa') } });
  r = uc(['--check'], { d: dold, home: h3 });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /^回滚中，编排比镜像新：正在跑的是回滚后的旧镜像（版本 1111111aaaaa）/);
  assert.match(r.stdout, /不要执行 update-compose（会把编排降回旧版）；恢复自动更新（sudo crm update --resume --operator <姓名>）后会回到配套的版本/);
  assert.doesNotMatch(r.stdout, /更新：sudo crm update-compose/);
  assert.deepEqual(readdirSync(h3).filter((f) => f.startsWith('.compose')), ['.compose.sha256'], '--check 只读');
  r = uc(['--operator', 'Amos', '--overwrite-local', '--confirm'], { d: dold, home: h3 });
  assert.equal(r.status, 1, '回滚中不许 update-compose（加了 --overwrite-local 也不行）');
  assert.match(r.stdout, /拒绝：回滚中，编排比镜像新/);
  assert.equal(readFileSync(join(h3, 'compose.yml'), 'utf8'), NEW_COMPOSE);
  assert.deepEqual(readdirSync(h3).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new')), []);
  // crm-a-batch#3#9（#305 审查 🟡1）：暂停中只把"旧了"改判回滚；手工改过、不知道哪一版的照旧报（暂停几天里被改了也能发现）
  for (const [rec, want] of [[sha256(OLD_COMPOSE), /本机这份还被手工改过/], [null, /不知道本机装的是哪一版/]]) {
    const h4 = composeHome(NEW_COMPOSE + '# 暂停期间有人改了\n', rec, () => prodHome());
    writeFileSync(join(h4, '.paused'), '2026-12-31T10:00:00 UTC 由 Amos 回滚到 1111111\n');
    const r4 = uc(['--check'], { d: dold, home: h4 });
    assert.equal(r4.status, 1);
    assert.match(r4.stdout, want);
    assert.doesNotMatch(r4.stdout, /回滚中/);
    assert.deepEqual(readdirSync(h4).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new')), []);
  }
  // crm update 在暂停期间整个跳过；比对函数自己遇到回滚状态也只提醒、不告警、不记"已告警过"
  const cc = spawnSync('bash', ['-c', 'source "$1"; source "$2"; CRM_HOME="$3"; DRY=0; compose_check', '_', CRM, sys(), h3], { encoding: 'utf8', env: { ...process.env, PATH: `${dold.bin}:${process.env.PATH}` } });
  assert.equal(cc.status, 0, cc.stderr);
  assert.match(cc.stdout, /^提醒：回滚中，编排比镜像新/m);
  assert.doesNotMatch(cc.stdout, /告警：/);
  assert.ok(!existsSync(join(h3, '.compose-alerted')));
  assert.ok(!existsSync(join(h3, '.ops-queue')), '不进告警队列');
  // harden-check 读到回滚状态：照实写、不算一条提醒
  const hd = fakeDocker();
  const hr = b8(['harden-check'], { d: hd, home: h3, extra: 'passwd_entries() { :; };' });
  assert.match(hr.stdout, /（回滚中，编排比镜像新：.*；crm update \S+ UTC 比对）/);
  assert.doesNotMatch(hr.stdout, /提醒：回滚中/);
  assert.equal(hd.calls(), '');
});

// ---- crm-compose-gate#5（#305 方案第 4 轮 B）：换进来的编排只认工具里写死的 sha；工具本身按受信分支上的提交核 ----
/** 前三轮审查绕过门禁的写法（#301、#305 审查 a9c0137），这里都放进镜像标签（标签自带和全文匹配的 .sha256：攻击者能写整个标签）。mark = 不许出现在输出里的内容 */
const BYPASSES = [
  ['secrets 挂宿主机文件（#305 🔴1-b）', 'name: crm\nsecrets:\n  s:\n    file: /etc/shadow\nservices:\n  crm-app:\n    secrets: [s]\n', '/etc/shadow'],
  ['configs file: 挂宿主机文件（#305 🔴1-b）', 'name: crm\nconfigs:\n  c:\n    file: /root/.ssh/id_ed25519\nservices: {}\n', 'id_ed25519'],
  ['env_file 读别的项目的 .env（复审 🔴1）', 'services:\n  crm-app:\n    env_file: /opt/trading/.env\n', '/opt/trading'],
  ['include 带 env_file（#3#10）', 'include:\n  - path: /tmp/inc.yml\n    env_file: /opt/topup/.env\n', 'inc.yml'],
  ['U+2028 藏 include（第 3 轮）', 'services: {}\u2028include:\n  - /tmp/inc2028.yml\n', 'inc2028'],
  ['U+2029 藏 include（第 3 轮）', 'services: {}\u2029include:\n  - /tmp/inc2029.yml\n', 'inc2029'],
  ['NEL（U+0085）藏 include（第 3 轮）', 'services: {}\u0085include:\n  - /tmp/incnel.yml\n', 'incnel'],
  ['label_file（--no-interpolate 那一轮：2.24.6 解析失败、别的版本展开）', 'services:\n  crm-app:\n    label_file: /opt/trading/.env.labels\n', '.env.labels'],
  ['.env 里的 ${VAR} 换给别的服务（第 3 轮 🟡2）', 'services:\n  crm-app:\n    environment:\n      LEAK: ${MT5_MANAGER_PASSWORD}\n', 'MT5_MANAGER'],
  ['终端控制序列（OSC 52 写剪贴板）', '# \x1b]52;c;cm0gLXJmIH4=\x07\nservices: {}\n', '\x1b'],
];
/** 拒绝后：原文件、记录不动，没有备份、没有临时文件（.compose.new*、.b64、.gz），没解析（configCalls 空） */
function composeUntouched(home, d, text, why) {
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), text, `${why}：原文件没动`);
  assert.equal(readFileSync(join(home, '.compose.sha256'), 'utf8').trim(), sha256(text), `${why}：记录没动`);
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new') || f.endsWith('.b64') || f.endsWith('.gz')), [], `${why}：没有备份、不留临时文件`);
  assert.equal(d.configCalls(), '', `${why}：sha 不对不解析`);
}
test('crm-compose-gate#5 update-compose 只认工具里写死的 sha：前三轮绕过的写法（secrets / configs、env_file、include、U+2028 / U+2029 / NEL、label_file、.env 里的 ${VAR}、终端控制序列）放进镜像标签——标签自带匹配的校验值也拒；--diff、计划、--confirm 都不显示内容、不解析、不动文件，--confirm 记一条拒绝审计', () => {
  const app = 'crm-crm-app-1 crm\n';
  for (const [why, evil, mark] of BYPASSES) {
    for (const [mode, mk, tag] of [['生产', () => prodHome(), 'prod'], ['测试服', () => homeWithEnv({}), 'test']]) {
      const w = `${mode}·${why}`;
      const home = composeHome(OLD_COMPOSE, undefined, mk);
      let d = fakeDocker(app, mode === '生产' ? resolvedProd() : resolved(), { compose: { [tag]: composeTag(evil) } });
      let r = uc(['--diff'], { d, home });
      assert.equal(r.status, 1, `${w}：--diff ${r.stdout}`);
      assert.ok(r.stdout.includes(`镜像里的编排文件不是这版工具认的那一份（镜像里的 sha256 = ${sha256(evil)}；这版工具认的 = ${sha256(NEW_COMPOSE)}），不显示内容、不出差别。先 sudo crm tool-verify <提交号> 核实并更新工具`), `${w}：${r.stdout}`);
      assert.ok(!r.stdout.includes(mark) && !r.stderr.includes(mark), `${w}：--diff 不显示内容`);
      assert.deepEqual(resetCalls(d), [], `${w}：--diff 只读，不记审计`);
      composeUntouched(home, d, OLD_COMPOSE, `${w} --diff`);
      for (const args of [['--operator', 'Amos'], ['--operator', 'Amos', '--confirm'], ['--operator', 'Amos', '--overwrite-local', '--confirm']]) {
        d = fakeDocker(app, mode === '生产' ? resolvedProd() : resolved(), { compose: { [tag]: composeTag(evil) } });
        r = uc(args, { d, home });
        assert.equal(r.status, 1, `${w} ${args.join(' ')}：${r.stdout}`);
        assert.match(r.stdout, /^拒绝：镜像里的编排文件不是这版工具认的那一份（.*）.*再执行 update-compose：没有替换，原文件没动$/m, w);
        assert.ok(!r.stdout.includes(mark) && !r.stderr.includes(mark), `${w}：不显示内容`);
        assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], `${w}：记一条拒绝审计`);
        assert.equal(d.execIn().filter((b) => b.command === 'update-compose' && b.detail).length, 0, `${w}：没有"已更新"审计`);
        composeUntouched(home, d, OLD_COMPOSE, `${w} ${args.join(' ')}`);
      }
    }
  }
});

test('crm-compose-gate#5 镜像标签限量取：标签超过 360 KB 不解码、解压超过 256 KB 拒（解压到上限就停，压缩炸弹按超限、不算取不出），正好 256 KB 能走到计划；坏的 gzip、不是 base64 算取不出；都不动文件', () => {
  const app = 'crm-crm-app-1 crm\n';
  const gz = (t) => gzipSync(Buffer.from(t)).toString('base64');
  const exact = '#' + 'a'.repeat(262142) + '\n'; // 正好 262144 字节
  assert.equal(Buffer.byteLength(exact), 262144);
  const cases = [
    ['标签 368641 字节', 'A'.repeat(368641), /拒绝：镜像里的编排文件超过上限（标签 368640 字节 \/ 解压后 262144 字节以内），不解压、不显示/],
    ['标签正好 368640 字节（不是 gzip）', 'A'.repeat(368640), /拒绝：取不出镜像里的编排文件/],
    ['368640 字节后面跟一串换行（总长超了）', 'A'.repeat(368640) + '\n'.repeat(10), /拒绝：镜像里的编排文件超过上限/],
    ['解压后 262145 字节', gz(exact + 'b'), /拒绝：镜像里的编排文件超过上限/],
    ['解压后 10 MB（压缩炸弹：解到上限就停）', gz('#'.repeat(10 * 1024 * 1024)), /拒绝：镜像里的编排文件超过上限/],
    ['gzip 后面还拼了别的数据', Buffer.concat([gzipSync(Buffer.from(NEW_COMPOSE)), gzipSync(Buffer.from('# 第二段\n'))]).toString('base64'), /拒绝：取不出镜像里的编排文件/],
    ['gzip 截断', gz(NEW_COMPOSE.repeat(50)).slice(0, 60), /拒绝：取不出镜像里的编排文件/],
    ['不是 base64', '%%%%', /拒绝：取不出镜像里的编排文件/],
    ['空标签', '', /拒绝：取不出镜像里的编排文件/],
  ];
  for (const [why, body, want] of cases) {
    const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
    const d = fakeDocker(app, resolvedProd(), { compose: { prod: { label: `${sha256(NEW_COMPOSE)} ${COMPOSE_REV}`, body } } });
    const r = uc(['--operator', 'Amos', '--confirm'], { d, home });
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.match(r.stdout, want, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    composeUntouched(home, d, OLD_COMPOSE, why);
  }
  // 正好 256 KB、sha 是工具认的：不算超限，走到计划（解析核对用的是它）
  const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  const d = fakeDocker(app, resolvedProd(), { compose: { prod: composeTag(exact) } });
  const r = uc(['--operator', 'Amos'], { d, home, known: sha256(exact) });
  assert.equal(r.status, 2, r.stdout.slice(0, 500));
  assert.match(r.stdout, /是这版工具认的那一份，解析、核对通过/);
  assert.match(d.configCalls(), /-f \S+\/\.compose\.new\.\w+ /);
  assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), OLD_COMPOSE);
});

test('crm-compose-gate#5 sha 对上以后的差别输出也过滤控制字符（ESC / OSC 52、CSI、回车、DEL、C1、U+2028、方向控制、坏的 UTF-8 都换成看得见的 \\x.. / \\u....）', () => {
  const app = 'crm-crm-app-1 crm\n';
  const body = Buffer.concat([Buffer.from('name: crm\nservices: {}\n# a\x1b]52;c;cm0gLXJmIH4=\x07b\x1b[2Jc\rd\x7fe\u009bf\u2028g\u202eh\tI\u200bi\u200fj\u2066k\u2069l\ufeffm\u2029n\u202ao\n'), Buffer.from([0x23, 0xff, 0x0a])]);
  const tag = { label: `${sha256(body)} ${COMPOSE_REV}`, body: gzipSync(body).toString('base64') };
  const home = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  for (const args of [['--diff'], ['--operator', 'Amos']]) {
    const d = fakeDocker(app, resolvedProd(), { compose: { prod: tag } });
    const r = uc(args, { d, home, known: sha256(body) });
    assert.ok([0, 2].includes(r.status), `${args}：${r.stdout}`);
    assert.doesNotMatch(r.stdout, /[\x00-\x09\x0b-\x1f\x7f-\x9f\u200b-\u200f\u2028\u2029\u202a-\u202e\u2066-\u2069\ufeff\ufffd]/, `${args}：输出里没有控制字符`);
    assert.ok(r.stdout.includes('+# a\\x1b]52;c;cm0gLXJmIH4=\\x07b\\x1b[2Jc\\x0dd\\x7fe\\x9bf\\u2028g\\u202eh\\x09I\\u200bi\\u200fj\\u2066k\\u2069l\\ufeffm\\u2029n\\u202ao'), `${args}：${r.stdout}`);
    assert.ok(r.stdout.includes('+#\\xff'), '坏的 UTF-8 字节照 \\x.. 写');
    assert.match(r.stdout, /^-# 装机时那一版$/m, '正常的中文、换行不动');
  }
  // 单独核 safe_text
  const st = (input) => spawnSync('bash', ['-c', 'source "$1"; safe_text', '_', CRM], { input, encoding: 'utf8' }).stdout;
  assert.equal(st('中文 ok\n第二行\n'), '中文 ok\n第二行\n');
  assert.equal(st('\x1b[31m红\x1b[0m\u0085\u200b\ufeff'), '\\x1b[31m红\\x1b[0m\\x85\\u200b\\ufeff');
});

test('crm-compose-gate#5 工具里写死的是真实的两份编排：把真实 deploy/compose.prod.yml / compose.yml 放进镜像标签（不换工具里的值）能走到计划；crm update 的告警在标签和工具认的不一样时写明"先 tool-verify"', () => {
  for (const [file, mk, tag, cfg] of [['compose.prod.yml', () => prodHome(), 'prod', resolvedProd()], ['compose.yml', () => homeWithEnv({}), 'test', resolved()]]) {
    const real = readFileSync(join(dirname(CRM), file), 'utf8');
    const home = composeHome(OLD_COMPOSE, undefined, mk);
    const d = fakeDocker('crm-crm-app-1 crm\n', cfg, { compose: { [tag]: composeTag(real) } });
    const r = b8(['update-compose', '--operator', 'Amos'], { d, home });
    assert.equal(r.status, 2, `${file}：${r.stdout.slice(0, 800)}`);
    assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new')), [], `${file}：只打印计划`);
    assert.match(d.configCalls(), /-f \S+\/\.compose\.new\.\w+ /, `${file}：解析核对的是取出来的那份`);
    assert.match(r.stdout, new RegExp(`→ ${sha256(real).slice(0, 12)}…（镜像版本 abcdef123456 里的\\S+，是这版工具认的那一份，解析、核对通过）`), file);
    const crm = readFileSync(CRM, 'utf8');
    assert.ok(crm.includes(`\nKNOWN_COMPOSE_${tag === 'prod' ? 'PROD' : 'TEST'}=${sha256(real)}\n`), `${file}：工具里写死的值`);
  }
  // 标签里的（NEW_COMPOSE）不是这版工具认的：告警写明先换工具
  const home = composeHome(OLD_COMPOSE);
  const r = update(home, fakeDocker('crm-crm-app-1\ncrm-mysql-1\n', resolved(), { compose: { test: composeTag(NEW_COMPOSE) } }));
  const a = composeAlerts(r.stdout);
  assert.equal(a.length, 1, r.stdout);
  assert.match(a[0], /。这版工具认的编排是 [0-9a-f]{12}…，和镜像标签里的不一样：先 sudo crm tool-verify <提交号> 核实并更新工具，再 update-compose$/);
});

test('crm-compose-gate#5 主流程（真实 docker compose 解析）：测试服、生产机 update-compose 把旧编排换成镜像里这版工具认的那一份（计划 → --confirm → 备份、替换、审计、之后 --check 一致）；同一个镜像换成被改过的编排就拒、不解析', (t) => {
  const has = spawnSync('docker', ['compose', 'version'], { encoding: 'utf8' });
  if (has.status !== 0) {
    assert.ok(!process.env.CI, 'CI 上没有 docker compose：这条测试不能跳过');
    t.skip('这台机器没有 docker compose（CI 上会跑）');
    return;
  }
  const realDocker = spawnSync('sh', ['-c', 'command -v docker'], { encoding: 'utf8' }).stdout.trim();
  for (const [mode, file, mk, tag] of [['生产', 'compose.prod.yml', () => prodHome(), 'prod'], ['测试服', 'compose.yml', () => homeWithEnv({}), 'test']]) {
    const real = readFileSync(join(dirname(CRM), file), 'utf8');
    const old = real + '# 装机时那一版\n';
    for (const [label, ok] of [[composeTag(real), true], [composeTag(real + '    env_file: /opt/trading/.env\n'), false]]) {
      const home = composeHome(old, undefined, mk);
      const fake = fakeDocker('crm-crm-app-1 crm\n', null, { compose: { [tag]: label } });
      // compose config / version 交给真的 docker compose（PATH 里的那一个：本机 5.7.1，或多版本实测时的 2.24.6 / 2.30.3 / 2.40.3），别的（ps、inspect、exec）交给假 docker
      const bin = tmp('crm-realdc-');
      writeFileSync(join(bin, 'docker'), `#!/bin/bash\ncase "$*" in 'compose version'*) exec "${realDocker}" "$@" ;; compose*' config '*) echo "$*" >> "${fake.bin}/configcalls"; exec "${realDocker}" "$@" ;; esac\nexec "${fake.bin}/docker" "$@"\n`, { mode: 0o755 });
      const d = { ...fake, bin };
      const w = `${mode}·${ok ? '工具认的那一份' : '被改过的'}`;
      const plan = b8(['update-compose', '--operator', 'Amos'], { d, home });
      if (!ok) {
        assert.equal(plan.status, 1, `${w}：${plan.stdout}`);
        assert.match(plan.stdout, /拒绝：镜像里的编排文件不是这版工具认的那一份/);
        assert.equal(fake.configCalls(), '', `${w}：不解析`);
        assert.deepEqual(resetCalls(fake), ['/internal/ops/refused']);
        assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), old);
        assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new')), []);
        continue;
      }
      assert.equal(plan.status, 2, `${w}：${plan.stdout.slice(0, 1500)}`);
      assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('compose.yml.bak-') || f.startsWith('.compose.new')), [], `${w}：只打印计划`);
      assert.match(plan.stdout, /是这版工具认的那一份，解析、核对通过/);
      assert.match(plan.stdout, /^-# 装机时那一版$/m);
      assert.match(fake.configCalls(), /-f \S+\/\.compose\.new\.\w+ .*--profile \* config --format json/, `${w}：真 compose 按新文件解析核对`);
      const r = b8(['update-compose', '--operator', 'Amos', '--confirm'], { d, home });
      assert.equal(r.status, 0, `${w}：${r.stdout.slice(0, 1500)}`);
      assert.equal(readFileSync(join(home, 'compose.yml'), 'utf8'), real, `${w}：换成了镜像里的那一份`);
      assert.equal(readFileSync(join(home, composeBaks(home)[0]), 'utf8'), old, `${w}：旧的备份了`);
      assert.equal(readFileSync(join(home, '.compose.sha256'), 'utf8').trim(), sha256(real));
      assert.equal(fake.execIn().filter((b) => b.command === 'update-compose' && b.detail).length, 1, `${w}：记一条审计`);
      const c = b8(['update-compose', '--check'], { d, home });
      assert.equal(c.status, 0, c.stdout);
    }
  }
});

// ---- crm tool-verify ----
const TV_SHA = '0123456789abcdef0123456789abcdef01234567';
// 正在跑的这份工具的版本号（crm-batch-b#1 起按 deploy/crm 取，升号时这些用例不用跟着改）
const TV_CUR = Number(/^TOOL_SERIAL=(\d+)$/m.exec(readFileSync(new URL('./crm', import.meta.url), 'utf8'))[1]);
const TV_TOOL = `#!/usr/bin/env bash\n# 新版工具\nTOOL_SERIAL=${TV_CUR}\n`;
const TV_DATE = '2026-12-31T08:09:10Z';
const TV_API = 'https://api.github.com/repos/dollar3651314/crm/compare/';
const TV_RAW = `https://raw.githubusercontent.com/dollar3651314/crm/${TV_SHA}/`;
const tvMap = (lines) => `# 项目地图\n\n\`\`\`\n${lines.join('\n')}\n\`\`\`\n`;
const tvCompare = (status, mb = TV_SHA, extra = {}) => JSON.stringify({ status, behind_by: 134, merge_base_commit: { sha: mb, commit: { committer: { date: TV_DATE } } }, commits: [], ...extra });
// 下载的工具换成 body，项目地图里的校验值跟着换（只测版本号那道核对）
const tvTool = (body) => ({ [`${TV_RAW}deploy/crm`]: body, [`${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`]: tvMap([`${sha256(body)}  crm`]) });
/** 假的 curl（放进 bin 目录）：按 URL 回 routes[url]（没有 = 失败，退出码 22），把参数记到 curlcalls */
function fakeGithub(routes, bin) {
  mkdirSync(join(bin, 'r'));
  for (const [u, body] of Object.entries(routes)) if (body !== null) writeFileSync(join(bin, 'r', sha256(u).slice(0, 16)), body);
  writeFileSync(join(bin, 'curl'), `#!/bin/bash\necho "$*" >> "${bin}/curlcalls"\nout=; url=\nwhile [ $# -gt 0 ]; do case "$1" in -o) out=$2; shift 2 ;; --) url=$2; shift 2 ;; *) shift ;; esac; done\n` +
    `k=$(printf '%s' "$url" | sha256sum | cut -c1-16)\n[ -f "${bin}/r/$k" ] || exit 22\ncp "${bin}/r/$k" "$out"\n`, { mode: 0o755 });
  return { bin, calls: () => (existsSync(join(bin, 'curlcalls')) ? readFileSync(join(bin, 'curlcalls'), 'utf8').trim().split('\n').filter(Boolean) : []) };
}
const tvOk = (branch = 'main', over = {}) => ({ [`${TV_API}${branch}...${TV_SHA}`]: tvCompare('behind'), [`${TV_RAW}deploy/crm`]: TV_TOOL, [`${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`]: tvMap([`${sha256(TV_TOOL)}  crm`, `${'c'.repeat(64)}  compose.yml`]), ...over });
const TV_OLD = '#!/bin/sh\n# 旧版工具\n';
function tv(args, { routes, home = prodHome(), ruid = 0, installed = TV_OLD }) {
  const d = fakeDocker('crm-crm-app-1 crm\n');
  const c = fakeGithub(routes, d.bin); // 和假 docker 放同一个目录（b8 的 PATH 只加这一个）
  const tmpdir = tmp('crm-tvtmp-');
  writeFileSync(join(home, 'crm'), installed, { mode: 0o755 });
  const before = readdirSync(home).sort();
  const r = b8(['tool-verify', ...args], { fake: sys({ ruid }), d, home, env: { TMPDIR: tmpdir } });
  // 只读：不碰 docker、不记审计、不动家目录，工具不替换
  assert.equal(d.calls(), '', 'tool-verify 不调 docker、不记审计');
  assert.deepEqual(readdirSync(home).sort(), before, '家目录没动');
  assert.equal(readFileSync(join(home, 'crm'), 'utf8'), installed, '不自动替换工具');
  return { ...r, curl: c.calls(), tmpdir, left: readdirSync(tmpdir).map((f) => join(tmpdir, f)) };
}
test('crm-compose-gate#5 crm tool-verify：生产只认 main，提交在 main 上（behind / identical）且下载的工具 = 同一提交《项目地图》里记的 → 打印替换命令；测试服 staging 或 main 任一个通过；只读、不调 docker、不替换', () => {
  let r = tv([TV_SHA], { routes: tvOk('main') });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, new RegExp(`✓ GitHub 核实：提交 ${TV_SHA} 在 main 上（compare 结果 behind；落后 main 顶端 134 个提交，提交日期 ${TV_DATE}）`));
  assert.match(r.stdout, new RegExp(`✓ 下载的 deploy/crm sha256 = ${sha256(TV_TOOL)}，等于同一提交《项目地图》里记的；工具版本 ${TV_CUR}（本机 ${TV_CUR}，不是降级）`));
  const m = r.stdout.match(/替换（Amos 执行）：sudo install -m 755 (\S+)\/crm (\S+)\/crm && rm -rf (\S+)/);
  assert.ok(m, r.stdout);
  assert.equal(readFileSync(join(m[1], 'crm'), 'utf8'), TV_TOOL, '打印的路径里就是核过的那份');
  assert.deepEqual(readdirSync(m[1]), ['crm'], '项目地图删了，只留工具');
  assert.equal(statSync(m[1]).mode & 0o777, 0o700);
  assert.deepEqual(r.left, [m[1]]);
  assert.equal(r.curl.length, 3);
  for (const c of r.curl) assert.match(c, /--proto =https --tlsv1\.2 --max-time 60 --max-filesize \d+ /);
  assert.ok(r.curl[0].endsWith(`-- ${TV_API}main...${TV_SHA}`), r.curl[0]);
  assert.ok(r.curl[1].endsWith(`-- ${TV_RAW}deploy/crm`));
  assert.ok(r.curl[2].endsWith(`-- ${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`));
  // identical 也认
  r = tv([TV_SHA], { routes: tvOk('main', { [`${TV_API}main...${TV_SHA}`]: tvCompare('identical') }) });
  assert.equal(r.status, 0, r.stdout);
  // crm-compose-gate#6：版本号比本机大也认；GitHub 回的 behind_by / 日期不像样的打成 ?
  const newer = TV_TOOL.replace(`TOOL_SERIAL=${TV_CUR}`, `TOOL_SERIAL=${TV_CUR + 6}`);
  r = tv([TV_SHA], { routes: tvOk('main', { ...tvTool(newer), [`${TV_API}main...${TV_SHA}`]: tvCompare('behind', TV_SHA, { behind_by: '1\x1b[2J', merge_base_commit: { sha: TV_SHA, commit: { committer: { date: '2026\x1b]52;c;eA==\x07' } } } }) }) });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /（compare 结果 behind；落后 main 顶端 \? 个提交，提交日期 \?）/);
  assert.match(r.stdout, new RegExp(`工具版本 ${TV_CUR + 6}（本机 ${TV_CUR}，不是降级）`));
  assert.doesNotMatch(r.stdout, /\x1b/);
  // 装好的工具比正在跑的大 2 版、下载的也是这一版：认（等于不算降级）
  r = tv([TV_SHA], { routes: tvOk('main', tvTool(TV_TOOL.replace(`TOOL_SERIAL=${TV_CUR}`, `TOOL_SERIAL=${TV_CUR + 2}`))), installed: `#!/bin/sh\nTOOL_SERIAL=${TV_CUR + 2}\n` });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, new RegExp(`工具版本 ${TV_CUR + 2}（本机 ${TV_CUR + 2}，不是降级）`));
  // 测试服：staging 不在（ahead）、main 在 → 通过；staging 在 → 不再问 main
  r = tv([TV_SHA], { home: homeWithEnv({}), routes: tvOk('main', { [`${TV_API}staging...${TV_SHA}`]: tvCompare('ahead', 'f'.repeat(40)) }) });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /staging：没核实（ahead；/);
  assert.match(r.stdout, /在 main 上/);
  r = tv([TV_SHA], { home: homeWithEnv({}), routes: tvOk('staging') });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /在 staging 上/);
  assert.equal(r.curl.filter((c) => c.includes('/compare/')).length, 1, 'staging 通过就不问 main');
});

test('crm-compose-gate#5 crm tool-verify 拒绝：短提交号 / 分支名 / 大写 / 多参数、不是 root、生产机上只在 staging 上、ahead / diverged / 404 / 离线、merge_base 不是这个提交、读不懂的回复、下载不到、超过大小、项目地图里的校验值对不上或有 0 / 2 行、下载的工具读不到 TOOL_SERIAL 或比本机小（crm-compose-gate#6 防降级）——都不给替换命令、只打印人工核对步骤、不留下载的文件', () => {
  for (const args of [['0123456'], ['main'], [TV_SHA.toUpperCase()], [TV_SHA, 'x'], [], [`${TV_SHA}0`]]) {
    const r = tv(args, { routes: tvOk() });
    assert.equal(r.status, 2, `${args}：${r.stdout}`);
    assert.deepEqual(readdirSync(r.tmpdir), [], `${args}：没下载`);
    assert.match(r.stdout, /^用法：sudo crm tool-verify <40 位提交号>/);
    assert.deepEqual(r.curl, [], `${args}：参数不对不联网`);
  }
  let r = tv([TV_SHA], { routes: tvOk(), ruid: 1000 });
  assert.equal(r.status, 2);
  assert.deepEqual(readdirSync(r.tmpdir), []);
  assert.match(r.stdout, /要用 root 运行/);
  assert.deepEqual(r.curl, []);
  const refused = (why, r, re) => {
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.deepEqual(readdirSync(r.tmpdir), [], `${why}：下载的文件删了`);
    assert.match(r.stdout, re, why);
    assert.match(r.stdout, /没有给出替换命令。人工核对（在自己的电脑上）：/, why);
    assert.match(r.stdout, new RegExp(`① 在本机的仓库里：git fetch origin \\w+ && git merge-base --is-ancestor ${TV_SHA} origin/\\w+ && echo 在 \\w+ 上`), why);
    assert.match(r.stdout, /④ 下载的那份里要有正好一行 TOOL_SERIAL=<数字>，且不小于本机工具的 \d+（/, why);
    assert.doesNotMatch(r.stdout, /identical 或 behind/, `${why}：网页 compare 页不出现这两个词（#305 审查 🟡1）`);
    assert.doesNotMatch(r.stdout, /sudo install/, `${why}：不给替换命令`);
  };
  const notTrusted = /拒绝：没能向 GitHub 核实提交 \S+ 在受信分支（main）上/;
  // 生产机只认 main：staging 上有也不行（不问 staging）
  r = tv([TV_SHA], { routes: { ...tvOk('staging'), [`${TV_API}main...${TV_SHA}`]: tvCompare('ahead', 'f'.repeat(40)) } });
  refused('生产机只在 staging 上', r, notTrusted);
  assert.equal(r.curl.filter((c) => c.includes('/compare/staging')).length, 0, '生产机不问 staging');
  for (const [why, over, re] of [
    // merge_base 故意写成这个提交：只靠 status 拒（merge_base 那道核对单独一条）
    ['ahead', tvCompare('ahead'), /main：没核实（ahead；/],
    ['diverged', tvCompare('diverged'), /main：没核实（diverged；/],
    ['behind 但 merge_base 不是这个提交', tvCompare('behind', 'f'.repeat(40)), /main：没核实（behind；/],
    ['404 / 离线', null, /main：没核实（取不到；/],
    ['读不懂的回复', '<html>rate limited</html>', /main：没核实（读不懂；/],
    // GitHub 回的 status 过 safe_text 再打（#305 审查 🟢3）
    ['status 里有控制字符', tvCompare('a\x1b[2Jb\u202ec'), /main：没核实（a\\x1b\[2Jb\\u202ec；/],
  ]) {
    r = tv([TV_SHA], { routes: tvOk('main', { [`${TV_API}main...${TV_SHA}`]: over }) });
    refused(why, r, re);
    assert.match(r.stdout, notTrusted, why);
    assert.equal(r.curl.length, 1, `${why}：没核实就不下载`);
  }
  // 测试服两个分支都核不上
  r = tv([TV_SHA], { home: homeWithEnv({}), routes: {} });
  refused('测试服离线', r, /拒绝：没能向 GitHub 核实提交 \S+ 在受信分支（staging 或 main）上/);
  assert.equal(r.curl.length, 2);
  // 核实了，但下载不到 / 超过 2 MB / 项目地图对不上
  for (const [why, over, re] of [
    ['下载不到工具', { [`${TV_RAW}deploy/crm`]: null }, /拒绝：下载不到提交 \S+ 的 deploy\/crm 或《项目地图》/],
    ['下载不到项目地图', { [`${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`]: null }, /拒绝：下载不到提交/],
    ['工具超过 2 MB', { [`${TV_RAW}deploy/crm`]: 'x'.repeat(2097153) }, /拒绝：下载不到提交 .*超过 2 MB/],
    ['校验值对不上', { [`${TV_RAW}deploy/crm`]: TV_TOOL + '# 被改过\n' }, new RegExp(`拒绝：下载的 deploy/crm（sha256 ${sha256(TV_TOOL + '# 被改过\n')}）和同一提交《项目地图》里记的（${sha256(TV_TOOL)}）不一样`)],
    ['项目地图里没有那一行', { [`${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`]: tvMap([`${sha256(TV_TOOL)}  crm2`]) }, /那一行有 0 行（应为 1 行）/],
    ['项目地图里有两行', { [`${TV_RAW}%E9%A1%B9%E7%9B%AE%E5%9C%B0%E5%9B%BE.md`]: tvMap([`${sha256(TV_TOOL)}  crm`, `${'a'.repeat(64)}  crm`]) }, /那一行有 2 行（应为 1 行）/],
  ]) {
    r = tv([TV_SHA], { routes: tvOk('main', over) });
    refused(why, r, re);
    assert.doesNotMatch(r.stdout, /\x1b/, why);
  }
  // 防降级（crm-compose-gate#6，#305 审查 crm-review#37 🔴1）：受信分支上的旧提交也是"在分支上"，按工具版本号拒
  for (const [why, tool, installed, re] of [
    ['旧工具没有 TOOL_SERIAL（#305 之前的所有版本）', '#!/usr/bin/env bash\n# 旧版，有漏洞\n', TV_OLD, new RegExp(`拒绝：下载的工具里"TOOL_SERIAL=<数字>"有 0 行（应为 1 行）：没有这一行的是加防降级之前的旧工具（本机是 ${TV_CUR} 版），不能换回去`)],
    ['版本号不是数字', '#!/usr/bin/env bash\nTOOL_SERIAL=1a\n', TV_OLD, /"TOOL_SERIAL=<数字>"有 0 行/],
    ['版本号缩进了', '#!/usr/bin/env bash\n  TOOL_SERIAL=9\n', TV_OLD, /"TOOL_SERIAL=<数字>"有 0 行/],
    ['版本号有两行', '#!/usr/bin/env bash\nTOOL_SERIAL=1\nTOOL_SERIAL=9\n', TV_OLD, /"TOOL_SERIAL=<数字>"有 2 行/],
    ['比正在跑的这份小', '#!/usr/bin/env bash\nTOOL_SERIAL=0\n', TV_OLD, new RegExp(`拒绝：下载的工具是 0 版，比本机的 ${TV_CUR} 版旧（降级会把修过的漏洞装回去）`)],
    // 装好的比正在跑的这份还新（版本号按当前值推，不写死：crm-leftover#1 升到 6 时这一行写死的 5 / 4 失效，"写死会涨的数"第 3 次）
    [`比装好的工具小（装好的 ${TV_CUR + 5} 版）`, `#!/usr/bin/env bash\nTOOL_SERIAL=${TV_CUR + 4}\n`, `#!/bin/sh\nTOOL_SERIAL=${TV_CUR + 5}\n`, new RegExp(`拒绝：下载的工具是 ${TV_CUR + 4} 版，比本机的 ${TV_CUR + 5} 版旧`)],
    ['前导 0 按十进制比（010 = 10 < 11）', '#!/usr/bin/env bash\nTOOL_SERIAL=010\n', '#!/bin/sh\nTOOL_SERIAL=11\n', /拒绝：下载的工具是 10 版，比本机的 11 版旧/],
  ]) {
    r = tv([TV_SHA], { routes: tvOk('main', tvTool(tool)), installed });
    refused(why, r, re);
    assert.equal(r.curl.length, 3, `${why}：核实、下载都做了，拒在版本号`);
  }
});

// ---- 仓库侧：按服务的 ${VAR} 白名单（crm-compose-gate#5，#305 方案第 6 节）----
// 编排进工具白名单前一定过 PR，所以"哪个服务能读 .env 里的哪些变量"在仓库这一侧核：每个服务（和顶层 networks、configs）里出现的 ${VAR} / $VAR
// 只许是下表列的（$$ 是给容器里 shell 的，不算）。表按现有三份编排列：crm-app 不含 MT5_MANAGER_*、CRM_DB_BACKUP_PASSWORD、CRM_DB_RESTORE_PASSWORD；
// mt-gateway 只有 MT5_*、网关令牌、自己的镜像、内存和 JVM 参数；mysql 和 configs 是库密码；web 是域名、端口、IP、镜像、内存。
// 认不出属于哪一段的（比如顶层 x- 锚点里写的变量，可以被 *锚点 引到任何服务）一律算不在表里
const COMPOSE_VARS = {
  'services.mysql': ['CRM_DB_PASSWORD', 'CRM_DB_MIGRATE_PASSWORD', 'CRM_DB_BACKUP_PASSWORD', 'CRM_DB_RESTORE_PASSWORD', 'CRM_MEM_MYSQL', 'CRM_MYSQL_BUFFER_POOL'],
  'services.redis': ['CRM_MEM_REDIS'],
  'services.mt5-sim': ['CRM_MT5_SIM_IMAGE', 'CRM_MEM_SIM', 'CRM_JVM_SIM', 'CRM_SIM_PROFILE', 'CRM_TOPUP_SIM_KEY', 'CRM_TOPUP_SIM_SECRET'],
  'services.mt-gateway': ['CRM_GATEWAY_IMAGE', 'CRM_MEM_GATEWAY', 'CRM_JVM_GATEWAY', 'CRM_PROFILE', 'GATEWAY_SERVICE_TOKEN', 'MT5_URL', 'MT5_MANAGER_LOGIN', 'MT5_MANAGER_PASSWORD'],
  'services.crm-app': ['CRM_APP_IMAGE', 'CRM_MEM_APP', 'CRM_JVM_APP', 'CRM_PROFILE', 'CRM_ADMIN_URL', 'CRM_PORTAL_URL', 'CRM_COOKIE_SECURE', 'CRM_PORTAL_COOKIE_SECURE',
    'CRM_DB_PASSWORD', 'CRM_DB_MIGRATE_PASSWORD', 'CRM_TOTP_KEY', 'CRM_DOC_KEYS', 'CRM_DOC_CURRENT_KEY', 'CRM_DOC_HMAC_KEY', 'GATEWAY_SERVICE_TOKEN',
    'CRM_TOPUP_URL', 'CRM_TOPUP_KEY', 'CRM_TOPUP_SECRET', 'CRM_TOPUP_SIM_KEY', 'CRM_TOPUP_SIM_SECRET', 'CRM_TEST_ADMIN_TOKEN_SHA256', 'CRM_MT5_SERVER_NAME',
    'CRM_EXCLUDED_COUNTRIES', 'CRM_HEARTBEAT_URL', 'SECURITY_ALERT_EMAILS', 'CRM_MAIL_FROM', 'CRM_SMTP_HOST', 'CRM_SMTP_PORT', 'CRM_SMTP_USERNAME', 'CRM_SMTP_PASSWORD',
    'CRM_REGISTER_IP_PER_HOUR', 'CRM_REGISTER_IP_PER_DAY', 'CRM_KYC_UPLOAD_MAX_SECONDS', 'CRM_KYC_UPLOAD_GRACE_SECONDS', 'CRM_KYC_UPLOAD_MIN_BYTES_PER_SECOND',
    'CRM_WEB_IP', 'CRM_NET_GATEWAY'],
  'services.web': ['CRM_WEB_IMAGE', 'CRM_MEM_WEB', 'CRM_WEB_IP', 'CRM_WEB_PORT', 'CRM_REAL_IP_FROM', 'CRM_DOMAIN'],
  networks: ['CRM_NET_SUBNET', 'CRM_NET_RANGE', 'CRM_NET_GATEWAY'],
  'configs.crm-mysql-accounts': ['CRM_DB_PASSWORD', 'CRM_DB_MIGRATE_PASSWORD', 'CRM_DB_BACKUP_PASSWORD', 'CRM_DB_RESTORE_PASSWORD'],
};
/** 一份编排里不在白名单的变量：返回 ["段 变量", …]。按缩进认段：顶格的键是顶层段，services / configs 下两格缩进的键是服务 / 配置名 */
function composeVarProblems(text) {
  const out = [];
  let top = null;
  let sub = null;
  for (const raw of text.split('\n')) {
    if (/^\s*#/.test(raw) || raw.trim() === '') continue;
    const mTop = raw.match(/^([^\s#][^:]*):/);
    if (mTop) { top = mTop[1]; sub = null; }
    const mSub = raw.match(/^ {2}([^\s#][^:]*):/);
    if (mSub && (top === 'services' || top === 'configs')) sub = mSub[1];
    // 行尾注释不去掉（引号里的 " #" 后面也可能藏变量）：宁可多报
    const code = raw.replace(/\$\$/g, '');
    const where = top === 'services' || top === 'configs' ? `${top}.${sub}` : top;
    for (const m of code.matchAll(/\$(?:\{([A-Za-z_][A-Za-z0-9_]*)|([A-Za-z_][A-Za-z0-9_]*))/g)) {
      const v = m[1] ?? m[2];
      if (!(COMPOSE_VARS[where] ?? []).includes(v)) out.push(`${where} ${v}`);
    }
  }
  return out;
}
test('crm-compose-gate#5 仓库侧变量白名单：三份编排里每个服务只用表里的 ${VAR}；反例：crm-app 加 ${MT5_MANAGER_PASSWORD}、web 用 $CRM_DB_PASSWORD（不带括号）、x- 锚点里写变量再引到服务、新服务用变量 → 都报', () => {
  for (const f of ['compose.yml', 'compose.prod.yml', 'compose.public.yml']) {
    assert.deepEqual(composeVarProblems(readFileSync(join(dirname(CRM), f), 'utf8')), [], `deploy/${f}`);
  }
  const prod = readFileSync(join(dirname(CRM), 'compose.prod.yml'), 'utf8');
  const inApp = (line) => prod.replace(/^( {2}crm-app:\n(?: {4}.*\n)*? {4}environment:\n)/m, `$1      ${line}\n`);
  assert.notEqual(inApp('X: y'), prod, '反例要真插进 crm-app 的 environment');
  assert.deepEqual(composeVarProblems(inApp('LEAK: ${MT5_MANAGER_PASSWORD}')), ['services.crm-app MT5_MANAGER_PASSWORD']);
  assert.deepEqual(composeVarProblems(inApp('LEAK: "${CRM_DB_BACKUP_PASSWORD:-x}"')), ['services.crm-app CRM_DB_BACKUP_PASSWORD']);
  assert.deepEqual(composeVarProblems(prod.replace(/^( {2}web:\n)/m, '$1    labels:\n      x: $CRM_DB_PASSWORD\n')), ['services.web CRM_DB_PASSWORD']);
  assert.deepEqual(composeVarProblems('x-leak: &l\n  LEAK: ${MT5_MANAGER_PASSWORD}\nservices:\n  crm-app:\n    environment: *l\n'), ['x-leak MT5_MANAGER_PASSWORD']);
  assert.deepEqual(composeVarProblems('services:\n  evil:\n    environment:\n      A: ${CRM_MEM_WEB}\n'), ['services.evil CRM_MEM_WEB']);
  assert.deepEqual(composeVarProblems('services:\n  crm-app:\n    command: ["sh", "-c", "echo $$HOME"]\n'), [], '$$ 是给容器里 shell 的');
});

test('crm-a-batch#3#8 两份编排压缩 + base64 后都在镜像标签上限（100KB）以内；CI 打镜像前也核', () => {
  for (const f of ['compose.yml', 'compose.prod.yml']) {
    const n = gzipSync(readFileSync(join(dirname(CRM), f)), { level: 9 }).toString('base64').length;
    assert.ok(n <= 102400, `deploy/${f} 压缩 + base64 后 ${n} 字节，超过 102400`);
  }
  const ci = readFileSync(join(dirname(CRM), '..', '.github', 'workflows', 'ci.yml'), 'utf8');
  assert.match(ci, /for f in deploy\/compose\.yml deploy\/compose\.prod\.yml; do\n\s+n=\$\(gzip -9nc "\$f" \| base64 -w0 \| wc -c\)\n\s+if \[ "\$n" -gt 102400 \]; then echo "::error::[^"]*"; exit 1; fi/);
});

test('crm-a-batch#3#7 install 记下编排文件是哪一版；harden-check 显示编排文件旧 / 一致', () => {
  const home = tmp('crm-home-');
  const sd = tmp('crm-sd-');
  const d = fakeDocker();
  const r = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(readFileSync(join(home, '.compose.sha256'), 'utf8').trim(), sha256(readFileSync(join(dirname(CRM), 'compose.prod.yml'))));
  // harden-check 不调 docker：读 crm update 每分钟记下的比对结果（.compose-state）
  const h = composeHome(OLD_COMPOSE, undefined, () => prodHome());
  const NOUSERS = 'passwd_entries() { :; };';
  const hc = () => {
    const dd = fakeDocker();
    const o = b8(['harden-check'], { d: dd, home: h, extra: NOUSERS });
    assert.equal(dd.calls(), '', 'harden-check 不调 docker');
    return o;
  };
  let o = hc();
  assert.match(o.stdout, /（crm update 还没比对过编排文件：现场看 sudo crm update-compose --check）/);
  assert.equal(update(h, fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: composeTag(NEW_COMPOSE) } })).status, 0);
  o = hc();
  assert.match(o.stdout, /提醒：编排文件旧：\S+\/compose\.yml 和正在跑的镜像（版本 abcdef123456）配套的生产编排（deploy\/compose\.prod\.yml）不一样.*（crm update \d{4}-\d\d-\d\dT\d\d:\d\d:\d\d UTC 比对）/);
  assert.doesNotMatch(o.stdout, /加固检查：全部通过/);
  // 比对之后本机文件又改了：注明要等下一轮
  writeFileSync(join(h, 'compose.yml'), OLD_COMPOSE + '# x\n');
  assert.match(hc().stdout, /注意：本机编排文件在那次比对之后改过/);
  writeFileSync(join(h, 'compose.yml'), OLD_COMPOSE);
  assert.equal(update(h, fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { compose: { prod: composeTag(OLD_COMPOSE) } })).status, 0);
  o = hc();
  assert.match(o.stdout, /✓ 编排文件 \S+\/compose\.yml 和正在跑的镜像（版本 abcdef123456）配套（crm update /);
  assert.equal(update(h, fakeDocker('crm-crm-app-1 crm\n', resolvedProd())).status, 0);
  o = hc();
  assert.match(o.stdout, /（crm-app 没在跑，或镜像没带编排文件校验值：不查编排文件）/);
});

// ---- 第 8 批 B8-5（#175 审查 🔴1 第 3、4 条）：生产机上的日志扫描、SSH 公钥核对 ----
/** 跑 sudo crm scan-logs：logs = { 容器名: 日志原文 }（null = docker logs 失败）；envFile = .env 内容 */
function scanLogs(args, { logs = {}, envFile = '', ruid = 0, killOn = null } = {}) {
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), envFile);
  const ld = tmp('crm-logs-');
  for (const [c, t] of Object.entries(logs)) if (t !== null) writeFileSync(join(ld, c), t);
  const d = fakeDocker();
  const extra = `crm_container_names() { printf '%s\\n' ${Object.keys(logs).map((c) => `'${c}'`).join(' ')}; }; docker() { echo "$*" >> '${ld}/calls'; case "$1" in logs) [ "$2" = '${killOn?.[0] ?? ''}' ] && { ls "\${TMPDIR}" > '${ld}/during'; kill -${killOn?.[1] ?? 'TERM'} $$; }; [ -f '${ld}/'"$2" ] || return 1; cat '${ld}/'"$2" ;; esac; };`;
  const tmpd = tmp('crm-tmpd-');
  const r = b8(['scan-logs', ...args], { fake: sys({ ruid }), d, home, extra, env: { TMPDIR: tmpd } });
  return { ...r, calls: () => (existsSync(join(ld, 'calls')) ? readFileSync(join(ld, 'calls'), 'utf8') : ''), during: () => (existsSync(join(ld, 'during')) ? readFileSync(join(ld, 'during'), 'utf8') : null), home, tmpd };
}
/** scan-logs 只读：docker 只调了 logs、家目录里只有 .env（没写任何东西）、临时目录用完删了 */
function readOnly(r, msg = '') {
  for (const l of r.calls().split('\n').filter(Boolean)) assert.ok(l.startsWith('logs '), `${msg} 除了 docker logs 不该有别的调用：${l}`);
  assert.deepEqual(readdirSync(r.home), ['.env'], msg);
  assert.deepEqual(readdirSync(r.tmpd), [], `${msg} 临时目录没删`);
}
const rnd = (n = 32) => Buffer.from(Array.from({ length: n }, () => Math.floor(Math.random() * 256))).toString('base64');
const rhex = () => Buffer.from(Array.from({ length: 24 }, () => Math.floor(Math.random() * 256))).toString('hex');
/** 生产 .env 里 6 个内部密钥都有值（随机生成，不是真密钥） */
function prodEnvFile(over = {}) {
  const v = { CRM_DB_PASSWORD: rhex(), CRM_DB_MIGRATE_PASSWORD: rhex(), CRM_TOTP_KEY: rnd(), CRM_DOC_KEYS: `v1:${rnd()},v2:${rnd()}`, CRM_DOC_HMAC_KEY: rnd(), GATEWAY_SERVICE_TOKEN: rhex(), ...over };
  return { v, text: Object.entries(v).map(([k, x]) => `${k}=${x}`).join('\n') + '\n' };
}

test('B8-5 crm scan-logs（生产机没有 node）：各容器日志里出现 .env 的内部密钥（原样、去掉结尾 =、URL 编码、多把里的第 2 把）、证件号 → 退出码 1，只打"容器:行号 名字"不打值；干净 → 0', () => {
  const { v, text } = prodEnvFile();
  let totp = v.CRM_TOTP_KEY;
  const k2 = v.CRM_DOC_KEYS.split(',')[1].slice(3);
  const ok = scanLogs([], { envFile: text, logs: { 'crm-web-1': 'GET / 200\n', 'crm-crm-app-1': 'started\nCRM_DB_PASSWORD=***\n' } });
  assert.equal(ok.status, 0, ok.stdout);
  assert.match(ok.stdout, /日志里没有搜到密钥和证件号（扫了 2 个容器、3 行）/);
  const leak = scanLogs(['--doc', '护照=\\bE[0-9]{8}\\b', '--doc-case', '补件=(?<![-\\w])F[23][0-9A-F]{10}\\b'], { envFile: text, logs: {
    'crm-web-1': `a\nurl?k=${encodeURIComponent(totp)}\n`,
    'crm-crm-app-1': `x ${totp.replace(/=+$/, '')}\ndb ${v.CRM_DB_MIGRATE_PASSWORD}\nkey ${k2}\nkyc e12345678\nf2abcdef0123 F2ABCDEF0123\n`,
  } });
  assert.equal(leak.status, 1, leak.stdout);
  assert.deepEqual(readdirSync(leak.home), ['.env']); readOnly(leak);
  const lines = leak.stdout.split('\n').filter((l) => l.startsWith('✗'));
  assert.deepEqual(lines, [
    '✗ crm-web-1:2 出现了密钥 CRM_TOTP_KEY',
    '✗ crm-crm-app-1:1 出现了密钥 CRM_TOTP_KEY',
    '✗ crm-crm-app-1:2 出现了密钥 CRM_DB_MIGRATE_PASSWORD',
    '✗ crm-crm-app-1:3 出现了密钥 CRM_DOC_KEYS 第 2 把',
    '✗ crm-crm-app-1:4 出现了证件号 护照',
    '✗ crm-crm-app-1:5 出现了证件号 补件',
  ]);
  for (const x of [...Object.values(v), k2, 'e12345678', 'F2ABCDEF0123']) assert.ok(!leak.stdout.includes(x), '不打印值');
  // 值不经过任何外部进程的命令行：docker 调用里没有密钥
  for (const x of Object.values(v)) assert.ok(!leak.calls().includes(x));
});

test('B8-5 crm scan-logs 和 scripts/scan-log-leaks.mjs 同一套规则：同样的日志、同样的密钥，命中的行和名字一样', async () => {
  const { run: nodeRun } = await import('../scripts/scan-log-leaks.mjs');
  const { v, text } = prodEnvFile();
  const log = [`p=${v.CRM_DB_PASSWORD}`, encodeURIComponent(v.CRM_DOC_HMAC_KEY.replace(/=+$/, '')), `${v.CRM_DOC_KEYS.split(',')[0].slice(3)}`, 'E2E0123456789AB e2e0123456789ab', `tok ${v.GATEWAY_SERVICE_TOKEN} ${v.GATEWAY_SERVICE_TOKEN}`, 'clean'].join('\n') + '\n';
  const docs = ['--doc', 'e2e=\\bE2E[0-9A-F]{12}\\b'];
  const py = scanLogs(docs, { envFile: text, logs: { c1: log } });
  const dir = tmp('crm-parity-');
  writeFileSync(join(dir, 'c1'), log);
  const js = nodeRun(['--env', Object.keys(v).join(','), ...docs, join(dir, 'c1')], v);
  const norm = (xs) => xs.map((x) => x.replace(/^✗ /, '').replace(`${dir}/`, ''));
  assert.deepEqual(norm(py.stdout.split('\n').filter((l) => l.startsWith('✗'))), norm(js));
  assert.equal(js.length, 5);
});

test('B8-5 crm scan-logs 拒绝：.env 里内部密钥没有值或短于 12、没有 crm 容器、读不到某个容器的日志、日志全空、不是 root、参数不对 → 退出码 2，不算"没泄露"', () => {
  const lg = { 'crm-web-1': 'x\n' };
  const { text: noTotp } = prodEnvFile({ CRM_TOTP_KEY: '' });
  let r = scanLogs([], { envFile: noTotp, logs: lg });
  assert.equal(r.status, 2); assert.match(r.stdout, /CRM_TOTP_KEY 没有值/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  const { text: short } = prodEnvFile({ GATEWAY_SERVICE_TOKEN: 'abc123' });
  r = scanLogs([], { envFile: short, logs: lg });
  assert.equal(r.status, 2); assert.match(r.stdout, /GATEWAY_SERVICE_TOKEN 第 1 把只有 6 个字符/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  const { text } = prodEnvFile();
  r = scanLogs(['--env', 'SMTP_PASSWORD'], { envFile: text, logs: lg });
  assert.equal(r.status, 2, '加的变量 .env 里没有'); assert.match(r.stdout, /SMTP_PASSWORD 没有值/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  r = scanLogs([], { envFile: text, logs: {} });
  assert.equal(r.status, 2); assert.match(r.stdout, /没有 crm 的容器/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  r = scanLogs([], { envFile: text, logs: { 'crm-web-1': 'x\n', 'crm-mysql-1': null } });
  assert.equal(r.status, 2); assert.match(r.stdout, /读不到容器 crm-mysql-1 的日志/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  r = scanLogs([], { envFile: text, logs: { 'crm-web-1': '' } });
  assert.equal(r.status, 2); assert.match(r.stdout, /日志都是空的/); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  r = scanLogs([], { envFile: text, logs: lg, ruid: 1000 });
  assert.equal(r.status, 2); assert.match(r.stdout, /要用 root 运行/); assert.equal(r.calls(), '', '不是 root 不读日志'); assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
  for (const bad of [['--doc', '护照'], ['--doc', '=E1'], ['--doc'], ['--env', 'bad-name'], ['--x']]) {
    r = scanLogs(bad, { envFile: text, logs: lg });
    assert.equal(r.status, 2, bad.join(' '));
    assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r, bad.join(' '));
  }
  r = scanLogs(['--doc', 'x=(['], { envFile: text, logs: lg });
  assert.equal(r.status, 2, '正则写错');
  assert.deepEqual(readdirSync(r.home), ['.env']); readOnly(r);
});

test('B8-5 crm harden-check 列出 root 和每个能登录的用户名下的 SSH 公钥指纹（不打公钥和注释）；nologin / false 的不列；root 名下有公钥 → 提醒', () => {
  const homes = tmp('crm-homes-');
  // 假的 ed25519 公钥（SSH 线格式：长度 + "ssh-ed25519" + 长度 + 32 字节）；指纹按 ssh-keygen -l 的算法：SHA256(blob) 的 Base64 去掉 =
  const blobs = {};
  const pub = (n) => {
    const str = (b) => Buffer.concat([Buffer.from([0, 0, 0, b.length]), b]);
    blobs[n] = Buffer.concat([str(Buffer.from('ssh-ed25519')), str(randomBytes(32))]);
    return `ssh-ed25519 ${blobs[n].toString('base64')} ${n}@example.com`;
  };
  const fp = (n) => 'SHA256:' + createHash('sha256').update(blobs[n]).digest('base64').replace(/=+$/, '');
  const put = (u, lines, f = 'authorized_keys') => { mkdirSync(join(homes, u, '.ssh'), { recursive: true }); writeFileSync(join(homes, u, '.ssh', f), lines.join('\n') + '\n'); };
  const amos = pub('amos'), other = pub('other'), rootk = pub('rootk'), svc = pub('svc');
  put('amos', ['# 注释', '', `no-port-forwarding,from="203.0.113.5" ${amos}`]);
  put('amos', [other], 'authorized_keys2');
  put('root', [rootk]);
  put('www', [svc]);
  mkdirSync(join(homes, 'deploy'), { recursive: true });
  const passwd = [`root:x:0:0:root:${homes}/root:/bin/bash`, `www:x:33:33:www:${homes}/www:/usr/sbin/nologin`, `amos:x:1000:1000:Amos:${homes}/amos:/bin/bash`, `deploy:x:1001:1001::${homes}/deploy:/bin/sh`, `sync:x:4:65534:sync:/bin:/bin/sync`].join('\\n');
  const good = `sshd_dump() { printf 'permitrootlogin no\\npasswordauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n22/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { printf '${passwd}\\n'; };`;
  const r = b8(['harden-check'], { d: fakeDocker(), home: tmp('crm-home-'), extra: good });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  for (const w of [`root：${fp('rootk')}（.ssh/authorized_keys）`, `amos：${fp('amos')}（.ssh/authorized_keys）`, `amos：${fp('other')}（.ssh/authorized_keys2）`, 'deploy：没有公钥', '提醒：root 名下有 1 把公钥', '共 3 把公钥', '加固检查：1 条提醒']) assert.ok(r.stdout.includes(w), `${w}\n${r.stdout}`);
  assert.ok(!r.stdout.includes('www') && !r.stdout.includes(fp('svc')), 'nologin 的不列');
  assert.ok(!r.stdout.includes('sync：'), '/bin/sync 的不列');
  for (const k of [amos, other, rootk]) assert.ok(!r.stdout.includes(k.split(' ')[1]), '不打公钥本身');
  assert.ok(!r.stdout.includes('@example.com'), '不打注释');
});

// ---- 第 7 批 B7-6 第二次交付 / 第 8 批 B8-8：crm verify-keys（隐藏输入另存的证件密钥，只核对能不能解开库里的校验样本；值不打印、不进命令行参数）----
// 仅测试：下面的密钥是假值，不是任何环境里的真密钥
const VK_KEYS = 'v1:dmVyaWZ5LWtleXMtZmFrZS12MS0wMDAwMDAwMDAwMDA=,v2:dmVyaWZ5LWtleXMtZmFrZS12Mi0wMDAwMDAwMDAwMDA=';
const VK_HMAC = 'dmVyaWZ5LWtleXMtZmFrZS1obWFjLTAwMDAwMDAwMDA=';
const VK_OK = { results: [{ version: 1, verdict: '通过', pass: true }, { version: 2, verdict: '通过', pass: true }], passed: 2, failed: 0 };
const vkRun = (args, d, input, o = {}) => confirmRun(args, d, input, o);
const noSecret = (text, why) => {
  for (const v of [VK_KEYS, VK_HMAC, 'dmVyaWZ5LWtleXMtZmFrZS12MS0wMDAwMDAwMDAwMDA=']) assert.ok(!text.includes(v), `${why}：输出 / 调用参数里出现了密钥值`);
};

test('B8-8 verify-keys：隐藏输入两项 → 经容器本机回环交给 crm-app 核对 → 打出每个版本通过 / 失败；值只在请求体（标准输入）里，不在输出、不在 docker 命令行参数里', () => {
  const d = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
  const r = vkRun(['verify-keys', '--operator', 'Amos'], d, `${VK_KEYS}\n${VK_HMAC}\n`);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /v1：通过\n {2}v2：通过\n合计：2 个版本，通过 2、失败 0/);
  assert.match(r.stdout, /✓ 全部通过/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/verify-keys']);
  const [body] = d.execIn();
  assert.deepEqual([body.operator, body.docKeys, body.hmacKey], ['Amos', VK_KEYS, VK_HMAC]);
  assert.equal(body.identity.loginUser, 'amos');
  noSecret(r.stdout + r.stderr, '输出');
  noSecret(d.calls(), 'docker 命令行参数');
  assert.deepEqual(composeCalls(d), [], '不动容器、不进 mysql');
});

test('B8-8 verify-keys：有版本没通过 → 退出码 1，打出原因，提示不要用它恢复生产', () => {
  const bad = { results: [{ version: 1, verdict: '通过', pass: true }, { version: 2, verdict: '失败（解不开校验样本：这个版本的密钥不对）', pass: false }], passed: 1, failed: 1 };
  const d = fakeDocker('', resolved(), { exec: httpJson(200, bad) });
  const r = vkRun(['verify-keys', '--operator', 'Amos'], d, `${VK_KEYS}\n${VK_HMAC}\n`);
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /v2：失败（解不开校验样本：这个版本的密钥不对）/);
  assert.match(r.stdout, /合计：2 个版本，通过 1、失败 1/);
  assert.match(r.stdout, /✗ 有版本没通过.*不要用它恢复生产/);
  noSecret(r.stdout, '输出');
  // 副作用：只调了核对接口一次（没调别的、没写拒绝）
  assert.deepEqual(resetCalls(d), ['/internal/ops/verify-keys']);
});

test('B8-8 verify-keys 拒绝：没有终端 / 没输入 / 只输一项 / 不在名单 / 没 --operator → 退出码 1、没调核对接口、只记"拒绝·服务器命令"；格式不对（crm-app 400）→ 退出码 1、原样转述固定说明；命令行多余参数 → 退出码 1、不核对、记"拒绝·服务器命令"（只记个数）', () => {
  const cases = [
    ['没有终端', ['verify-keys', '--operator', 'Amos'], `${VK_KEYS}\n${VK_HMAC}\n`, { tty: false }, /没有终端：crm verify-keys 只在服务器终端里由人输入/, sys()],
    ['没输入', ['verify-keys', '--operator', 'Amos'], '', {}, /两项都要输入；什么都没核对/, sys()],
    ['只输一项', ['verify-keys', '--operator', 'Amos'], `${VK_KEYS}\n\n`, {}, /两项都要输入；什么都没核对/, sys()],
    ['没 --operator', ['verify-keys'], `${VK_KEYS}\n${VK_HMAC}\n`, {}, /--operator 必填/, sys()],
  ];
  for (const [why, args, input, o, msg, fake] of cases) {
    const d = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
    const r = spawnSync('bash', ['-c', `source "$1"; source "$2"; have_tty() { ${o.tty === false ? 'return 1' : 'return 0'}; }; shift 2; main "$@"`, '_', CRM, fake, ...args], {
      env: { ...process.env, ...CLEAN_ENV, CRM_HOME: tmp('crm-home-'), PATH: `${d.bin}:${process.env.PATH}` }, input, encoding: 'utf8',
    });
    assert.equal(r.status, 1, why + r.stdout + r.stderr);
    assert.match(r.stdout, msg, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    noSecret(r.stdout + d.calls() + JSON.stringify(d.execIn()), why);
  }
  // 不在允许名单（换一把没登记的钥匙）
  const dn = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
  const rn = spawnSync('bash', ['-c', 'source "$1"; source "$2"; have_tty() { return 0; }; shift 2; main "$@"', '_', CRM, sys({ logs: { 70: accepted('amos', 'SHA256:unknownKeyunknownKeyunknownKeyunknownKey0') } }), 'verify-keys', '--operator', 'Amos'], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: tmp('crm-home-'), PATH: `${dn.bin}:${process.env.PATH}` }, input: `${VK_KEYS}\n${VK_HMAC}\n`, encoding: 'utf8',
  });
  assert.equal(rn.status, 1, rn.stdout);
  assert.deepEqual(resetCalls(dn), ['/internal/ops/refused']);
  // crm-app 判格式不对
  const df = fakeDocker('', resolved(), { exec: httpJson(400, { code: 'KEYS_FORMAT', message: '输入的格式不对：CRM_DOC_KEYS 要是 v<版本>:<Base64>（值不显示）' }) });
  const rf = vkRun(['verify-keys', '--operator', 'Amos'], df, `abc\n${VK_HMAC}\n`);
  assert.equal(rf.status, 1);
  assert.match(rf.stdout, /✗ 没有核对（400）：输入的格式不对/);
  // 副作用：只调了核对接口一次（拒绝审计由 crm-app 记，KeyOpsHttpTest 核），输出和请求记录外不留值
  assert.deepEqual(resetCalls(df), ['/internal/ops/verify-keys']);
  // 多余参数（例如把密钥写在命令行上）：不核对、不回显，记一条"拒绝·服务器命令"（只记个数；#171 复审 🟡3）
  const dx = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
  const rx = vkRun(['verify-keys', '--operator', 'Amos', VK_KEYS], dx, '');
  assert.equal(rx.status, 1);
  assert.match(rx.stdout, /命令行上有 1 个不认识的参数（内容不显示、不记录）.*不要写在命令行上/);
  assert.deepEqual(resetCalls(dx), ['/internal/ops/refused']);
  assert.equal(dx.execIn()[0].command, 'verify-keys');
  noSecret(rx.stdout + rx.stderr + dx.calls() + JSON.stringify(dx.execIn()), 'verify-keys 命令行带值');
});

// 伪终端里跑 crm（真 pty：read -s 才有意义）。看到提示（以"："结尾）就依次输入 vals；返回屏幕上的全部输出。crm 换成去掉 -s 的副本可做对照
const PTY_PY = `
import os, pty, select, sys, time
args, vals = sys.argv[1:6], sys.argv[6:]
pid, fd = pty.fork()
if pid == 0:
    os.execvp("bash", ["bash", "-c", 'source "$1"; source "$2"; shift 2; main "$@"', "_"] + args)
out, i, end = b"", 0, time.time() + 30
while time.time() < end:
    r, _, _ = select.select([fd], [], [], 0.5)
    if not r:
        continue
    try:
        chunk = os.read(fd, 4096)
    except OSError:
        break
    if not chunk:
        break
    out += chunk
    if i < len(vals) and out.rstrip(b" ").endswith("：".encode()):
        time.sleep(0.3)
        os.write(fd, vals[i].encode() + b"\\r")
        i += 1
_, st = os.waitpid(pid, 0)
sys.stdout.write(out.decode("utf-8", "replace"))
sys.exit(os.waitstatus_to_exitcode(st))
`;
function ptyRun(crm, args, vals, d, home = tmp('crm-home-')) {
  return spawnSync('python3', ['-I', '-c', PTY_PY, crm, sys(), ...args, ...vals], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: home, PATH: `${d.bin}:${process.env.PATH}` }, encoding: 'utf8', timeout: 60_000,
  });
}
/** 对照用：把 ask_secret 的 read -s 去掉的副本（测的是"伪终端用例真能看到回显"，#171 复审 🟡4） */
function crmWithEcho() {
  const src = readFileSync(CRM, 'utf8');
  assert.equal(src.split('IFS= read -r -s line || true').length - 1, 1, 'ask_secret 里的 read -s 只有一处');
  const p = join(tmp('crm-echo-'), 'crm');
  writeFileSync(p, src.replace('IFS= read -r -s line || true', 'IFS= read -r line || true'));
  return p;
}

test('B8-8 verify-keys 伪终端：真终端里输入不回显（read -s），屏幕上没有任何密钥值；提示、结论照常显示；对照：去掉 -s 的副本屏幕上看得到值（证明这条用例真能抓到回显）', () => {
  const d = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
  const r = ptyRun(CRM, ['verify-keys', '--operator', 'Amos'], [VK_KEYS, VK_HMAC], d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /CRM_DOC_KEYS（全部版本/);
  assert.match(r.stdout, /CRM_DOC_HMAC_KEY（Base64）：/);
  assert.match(r.stdout, /✓ 全部通过/);
  noSecret(r.stdout, '伪终端屏幕');
  const [body] = d.execIn();
  assert.deepEqual([body.docKeys, body.hmacKey], [VK_KEYS, VK_HMAC]);
  const de = fakeDocker('', resolved(), { exec: httpJson(200, VK_OK) });
  const re = ptyRun(crmWithEcho(), ['verify-keys', '--operator', 'Amos'], [VK_KEYS, VK_HMAC], de);
  assert.equal(re.status, 0, re.stdout + re.stderr);
  assert.ok(re.stdout.includes(VK_HMAC), '对照：去掉 -s 后屏幕上应该看得到输入');
  assert.deepEqual(resetCalls(de), ['/internal/ops/verify-keys']);
});

// ---- #171 审查 🔴1：crm set-doc-keys（把另存的证件密钥写回 .env；值不进参数、不打印、不进审计；覆盖前二次确认）----
const ENV_EMPTY = 'CRM_DB_PASSWORD=x\nCRM_DOC_KEYS=\nCRM_DOC_HMAC_KEY=\nCRM_DOC_CURRENT_KEY=1\n';
// 仅测试：install 生成的"旧值"假密钥
const OLD_KEYS = 'v1:b2xkLWRvYy1rZXktZmFrZS12MS0wMDAwMDAwMDAwMDA=';
const OLD_HMAC = 'b2xkLWRvYy1obWFjLWZha2UtMDAwMDAwMDAwMDAwMDA=';
const ENV_HAD = `CRM_DB_PASSWORD=x\nCRM_DOC_KEYS=${OLD_KEYS}\nCRM_DOC_HMAC_KEY=${OLD_HMAC}\nCRM_DOC_CURRENT_KEY=1\n`;
const envHome = (content) => { const h = tmp('crm-home-'); writeFileSync(join(h, '.env'), content); return h; };
const sdkEnv = (h) => readFileSync(join(h, '.env'), 'utf8');
const sdkClean = (r, d, h, why) => {
  noSecret(r.stdout + r.stderr + d.calls() + JSON.stringify(d.execIn()), why);
  for (const f of ['.ops-queue']) if (existsSync(join(h, f))) noSecret(readFileSync(join(h, f), 'utf8'), `${why}：${f}`);
};

test('#171 🔴1 set-doc-keys 主流程：.env 里两项为空 → 隐藏输入另存的两项 → 写进 .env、当前版本指到最大的 v2；值不在输出、docker 参数、审计里；记一条服务器命令审计（原来为空）；提示下一步 verify-keys', () => {
  const d = fakeDocker('', resolved());
  const h = envHome(ENV_EMPTY);
  const r = confirmRun(['set-doc-keys', '--operator', 'Amos'], d, `${VK_KEYS}\n${VK_HMAC}\n`, { home: h });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const env = sdkEnv(h);
  assert.match(env, new RegExp(`^CRM_DOC_KEYS=${VK_KEYS.replace(/[+/=]/g, '\\$&')}$`, 'm'));
  assert.match(env, new RegExp(`^CRM_DOC_HMAC_KEY=${VK_HMAC.replace(/[+/=]/g, '\\$&')}$`, 'm'));
  assert.match(env, /^CRM_DOC_CURRENT_KEY=2$/m);
  assert.match(env, /^CRM_DB_PASSWORD=x$/m, '别的变量不动');
  assert.equal(statSync(join(h, '.env')).mode & 0o777, 0o600);
  assert.deepEqual(resetCalls(d), ['/internal/ops/server-audit']);
  const [a] = d.execIn();
  assert.equal(a.command, 'set-doc-keys');
  assert.match(a.detail, /原来为空；当前版本 v2；值不记录/);
  assert.match(r.stdout, /crm verify-keys --operator/);
  assert.doesNotMatch(r.stdout, /已经有证件密钥/, '原来为空不用确认覆盖');
  sdkClean(r, d, h, '主流程');
});

test('#171 🔴1 set-doc-keys 覆盖：.env 里已有值 → 先警告"已有证件会解不开"，确认没输对 → 拒绝、.env 不变；输对"确认覆盖证件密钥" → 覆盖、审计写"覆盖了已有的值"', () => {
  const d = fakeDocker('', resolved());
  const h = envHome(ENV_HAD);
  const r = confirmRun(['set-doc-keys', '--operator', 'Amos'], d, `${VK_KEYS}\n${VK_HMAC}\n粘错ZQ9\n`, { home: h });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /已经有证件密钥.*解不开/);
  assert.match(r.stdout, /覆盖的确认没输对（输入了 5 个字；内容不记录）/);
  assert.equal(sdkEnv(h), ENV_HAD, '.env 一个字没动');
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  // #171 复审 🟡4：没输对时只记字数，开头两个字也不记（可能误把密钥粘进来）
  assert.match(d.execIn()[0].why, /输入了 5 个字/);
  assert.ok(!(r.stdout + JSON.stringify(d.execIn())).includes('粘错'), '输入的内容（含开头）不在输出和审计里');
  sdkClean(r, d, h, '覆盖被拒');
  const d2 = fakeDocker('', resolved());
  const r2 = confirmRun(['set-doc-keys', '--operator', 'Amos'], d2, `${VK_KEYS}\n${VK_HMAC}\n确认覆盖证件密钥\n`, { home: h });
  assert.equal(r2.status, 0, r2.stdout);
  assert.ok(sdkEnv(h).includes(`CRM_DOC_KEYS=${VK_KEYS}\n`) && !sdkEnv(h).includes(OLD_KEYS));
  assert.deepEqual(resetCalls(d2), ['/internal/ops/server-audit']);
  assert.match(d2.execIn()[0].detail, /覆盖了已有的值/);
  sdkClean(r2, d2, h, '覆盖');
  for (const v of [OLD_KEYS, OLD_HMAC]) assert.ok(!(r2.stdout + JSON.stringify(d2.execIn())).includes(v), '旧值也不打印');
});

test('#171 🔴1 set-doc-keys 拒绝：没有终端 / 没输入 / 只输一项 / 格式不对 / 版本重复 / 版本号 v256 / 没 --operator / 值写在命令行上 / 不认识的参数 → 退出码 1、.env 不变、只记"拒绝·服务器命令"（不带值）', () => {
  const cases = [
    ['没有终端', ['set-doc-keys', '--operator', 'Amos'], `${VK_KEYS}\n${VK_HMAC}\n`, { tty: false }, /没有终端：crm set-doc-keys 只在服务器终端里/],
    ['没输入', ['set-doc-keys', '--operator', 'Amos'], '', {}, /两项都要输入；\.env 没动/],
    ['只输一项', ['set-doc-keys', '--operator', 'Amos'], `${VK_KEYS}\n\n`, {}, /两项都要输入/],
    ['格式不对', ['set-doc-keys', '--operator', 'Amos'], `abc\n${VK_HMAC}\n`, {}, /格式不对：CRM_DOC_KEYS 要是 v<版本>:<Base64>/],
    ['HMAC 不是 32 字节', ['set-doc-keys', '--operator', 'Amos'], `${VK_KEYS}\nYWJj\n`, {}, /格式不对：CRM_DOC_HMAC_KEY 要是 32 字节/],
    ['版本重复', ['set-doc-keys', '--operator', 'Amos'], `${VK_KEYS},${VK_KEYS.split(',')[0]}\n${VK_HMAC}\n`, {}, /重复的版本号/],
    // #171 复审 🟡2：和 DocCrypto 一致，版本号只能 1～255
    ['版本号 v256', ['set-doc-keys', '--operator', 'Amos'], `${VK_KEYS},v256:${VK_HMAC}\n${VK_HMAC}\n`, {}, /版本号要在 1～255 之间/],
    ['没 --operator', ['set-doc-keys'], `${VK_KEYS}\n${VK_HMAC}\n`, {}, /--operator 必填/],
  ];
  for (const [why, args, input, o, msg] of cases) {
    const d = fakeDocker('', resolved());
    const h = envHome(ENV_EMPTY);
    const r = confirmRun(args, d, input, { ...o, home: h });
    assert.equal(r.status, 1, why + r.stdout + r.stderr);
    assert.match(r.stdout, msg, why);
    assert.equal(sdkEnv(h), ENV_EMPTY, `${why}：.env 不变`);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], why);
    sdkClean(r, d, h, why);
  }
  // #171 复审 🟡3：值写在命令行上 / 不认识的参数（在 --operator 前后都算）→ 拒绝、记一条"拒绝·服务器命令"（只记个数，不记内容）、.env 不变
  for (const [why, args, n] of [
    ['密钥写在命令行上', ['set-doc-keys', '--operator', 'Amos', VK_KEYS], 1],
    ['不认识的参数在前', ['set-doc-keys', '--force', VK_HMAC, '--operator', 'Amos'], 2],
  ]) {
    const dx = fakeDocker('', resolved());
    const hx = envHome(ENV_EMPTY);
    const rx = confirmRun(args, dx, `${VK_KEYS}\n${VK_HMAC}\n`, { home: hx });
    assert.equal(rx.status, 1, why + rx.stdout);
    assert.match(rx.stdout, new RegExp(`命令行上有 ${n} 个不认识的参数（内容不显示、不记录）.*密钥不要写在命令行上`), why);
    assert.deepEqual(resetCalls(dx), ['/internal/ops/refused'], why);
    const [a] = dx.execIn();
    assert.equal(a.command, 'set-doc-keys');
    assert.equal(a.operator, 'Amos', `${why}：经办人照记`);
    assert.ok(!JSON.stringify(a).includes('--force'), `${why}：参数内容不进审计`);
    assert.equal(sdkEnv(hx), ENV_EMPTY, why);
    sdkClean(rx, dx, hx, why);
  }
});

test('#171 复审 🟡2 set-doc-keys 版本号边界：v255 收（当前版本 255），v256 拒（上一条）', () => {
  const d = fakeDocker('', resolved());
  const h = envHome(ENV_EMPTY);
  const keys = `${VK_KEYS},v255:${VK_HMAC}`;
  const r = confirmRun(['set-doc-keys', '--operator', 'Amos'], d, `${keys}\n${VK_HMAC}\n`, { home: h });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(sdkEnv(h), /^CRM_DOC_CURRENT_KEY=255$/m);
  assert.deepEqual(resetCalls(d), ['/internal/ops/server-audit']);
  sdkClean(r, d, h, 'v255');
});

test('#171 🔴1 set-doc-keys 伪终端：输入不回显，屏幕上没有值、.env 里写对了；对照：去掉 -s 的副本屏幕上看得到值', () => {
  const d = fakeDocker('', resolved());
  const h = envHome(ENV_EMPTY);
  const r = ptyRun(CRM, ['set-doc-keys', '--operator', 'Amos'], [VK_KEYS, VK_HMAC], d, h);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  noSecret(r.stdout, '伪终端屏幕');
  assert.ok(sdkEnv(h).includes(`CRM_DOC_HMAC_KEY=${VK_HMAC}\n`));
  assert.deepEqual(resetCalls(d), ['/internal/ops/server-audit']);
  const de = fakeDocker('', resolved());
  const re = ptyRun(crmWithEcho(), ['set-doc-keys', '--operator', 'Amos'], [VK_KEYS, VK_HMAC], de, envHome(ENV_EMPTY));
  assert.equal(re.status, 0, re.stdout + re.stderr);
  assert.ok(re.stdout.includes(VK_HMAC), '对照：去掉 -s 后屏幕上应该看得到输入');
  assert.deepEqual(resetCalls(de), ['/internal/ops/server-audit']);
});

test('B8-5 crm scan-logs（#175 复审 🟡2）：中途被 kill（TERM）或 Ctrl-C（INT）打断，临时目录照样删掉；没写别的东西', () => {
  const { text } = prodEnvFile();
  for (const [sig, code] of [['TERM', 143], ['INT', 130]]) {
    const r = scanLogs([], { envFile: text, logs: { 'crm-web-1': 'GET / 200\n', 'crm-crm-app-1': 'started\n' }, killOn: ['crm-crm-app-1', sig] });
    assert.equal(r.status, code, `${sig}：${r.stdout}${r.stderr}`);
    assert.equal(r.during().trim().split('\n').filter(Boolean).length, 1, `${sig}：打断时临时目录应当已经建好（否则这条用例证明不了什么）`);
    assert.deepEqual(readdirSync(r.tmpd), [], `${sig}：打断后临时目录没删`);
    assert.deepEqual(readdirSync(r.home), ['.env'], `${sig}：家目录里不该多出东西`);
    readOnly(r, sig);
  }
});

// ---------- crm loadtest（crm-prod-loadtest-flow#1：生产机没有 node，上线前压测在 node 官方镜像的临时容器里跑）----------
/** 生产机的安装目录：.env 有 CRM_DEPLOY=production 和一个假的 CRM_TOTP_KEY；scripts 目录有六个脚本文件 */
const LT_FILES = ['seed.mjs', 'run.mjs', 'guard.mjs', 'report.mjs', 'lists.k6.js', 'endpoints.json'];
const LT_SRC = join(dirname(CRM), '..', 'scripts', 'loadtest');
/** 假的生产机安装目录 + 脚本目录（脚本是仓库里 scripts/loadtest/ 的真文件，校验值对得上） */
function loadtestHome({ launched = false, files = LT_FILES } = {}) {
  const home = tmp('crm-lt-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\nCRM_TOTP_KEY=TOTP-SECRET-VALUE-NOT-IN-ARGV\n');
  if (launched) writeFileSync(join(home, 'LAUNCHED'), '2026-12-24T00:00:00Z\n');
  const scripts = tmp('crm-lt-scripts-');
  for (const f of files) writeFileSync(join(scripts, f), readFileSync(join(LT_SRC, f)));
  return { home, scripts };
}
/** 在 sys() 的假系统上再换掉读 docker 网络的三个函数（真 docker 的输出格式由 CI 生产机主流程核对）；
 *  o.badOwner：这些路径（结尾匹配）当成"不属 root 或别人能写"，其余当成属 root（测试机上的临时文件不属 root） */
function loadtestSys(o = {}) {
  const { badOwner = [], ...rest } = o;
  const fake = sys(rest);
  const bad = badOwner.map((x) => `*'${x}') return 1 ;;`).join(' ');
  writeFileSync(fake, readFileSync(fake, 'utf8') + [
    `loadtest_net() { printf 'crm-net'; }`,
    `loadtest_range() { printf '172.31.250.128/25'; }`,
    `loadtest_docker_cli() { mkdir -p "$1/bin"; : > "$1/bin/docker"; }`,
    `loadtest_path_ok() { case "$1" in ${bad} esac; return 0; }`,
    '',
  ].join('\n'));
  return fake;
}
const LT_OFF = (d) => d.mysqlIn().filter((s) => s.includes("SET status = 'DISABLED'") && s.includes("lt-admin@loadtest.invalid"));
const ltRun = (d) => d.calls().split('\n').filter((l) => l.startsWith('run --rm --init --name crm-loadtest-'));

test('loadtest run：白名单先加 crm 网络的动态地址段（备注 loadtest 开头）→ node 容器接进 crm 网络跑 run.mjs --pre-launch → 删掉那一行、停用压测管理员；2FA 钥匙只经环境变量', () => {
  const { home, scripts } = loadtestHome();
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--formal', '--vus', '20'], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const bodies = d.execIn();
  assert.deepEqual(bodies.map((b) => [b.action, b.cidr, b.allowEmpty, b.operator]), [['add', '172.31.250.128/25', true, 'Amos'], ['remove', '172.31.250.128/25', true, 'Amos']]);
  assert.ok(bodies[0].note.startsWith('loadtest'), '备注要 loadtest 开头（压测脚本按它认"压测用的行"）');
  const runs = ltRun(d);
  assert.equal(runs.length, 1);
  assert.match(runs[0], / --network crm-net /);
  assert.match(runs[0], /node:22-bookworm-slim@sha256:[0-9a-f]{64} node \/opt\/crm-loadtest\/run\.mjs --pre-launch --formal --vus 20$/);
  assert.match(runs[0], / -e CRM_TOTP_KEY /);
  assert.match(runs[0], /^run --rm --init /, '带 --init：Ctrl-C 能送到 node');
  assert.ok(!runs[0].includes(` -v ${home}:`), '不挂整个安装目录（.env 里有密钥）');
  const stage = / -v (\S+):\/opt\/crm-loadtest:ro /.exec(runs[0])?.[1] ?? '';
  assert.match(stage, new RegExp(`^${join(home, 'loadtest')}/scripts\\.[A-Za-z0-9]{6}$`), '挂的是工作目录里的拷贝，不是 --scripts 原目录（#205 复审 🟡A）');
  assert.deepEqual([...runs[0].matchAll(/ -v (\S+?):/g)].map((m) => m[1]).sort(), ['/var/run/docker.sock', join(home, 'loadtest'), join(home, 'loadtest', 'bin', 'docker'), stage].sort(), '只挂这四样');
  assert.ok(!existsSync(stage), '压完删掉拷贝');
  assert.match(runs[0], / -v \/var\/run\/docker\.sock:\/var\/run\/docker\.sock /);
  assert.doesNotMatch(d.calls(), /TOTP-SECRET-VALUE/, '2FA 钥匙的值不进 docker 的命令行');
  assert.doesNotMatch(r.stdout + r.stderr, /TOTP-SECRET-VALUE/);
  assert.equal(LT_OFF(d).length, 1, '压完停用压测管理员');
  assert.match(r.stdout, /报告：.*\/loadtest\/loadtest-report\.md/);
});

test('loadtest run：压测失败（node 容器退出非 0）照样删白名单那一行、停用压测管理员，退出码非 0', () => {
  const { home, scripts } = loadtestHome();
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([]), fail: 'node /opt/crm-loadtest/run.mjs' });
  const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.notEqual(r.status, 0);
  assert.deepEqual(d.execIn().map((b) => b.action), ['add', 'remove']);
  assert.equal(LT_OFF(d).length, 1);
});

test('loadtest seed：不碰白名单，node 容器跑 seed.mjs --pre-launch（参数原样，--pre-launch 只带一次）', () => {
  const { home, scripts } = loadtestHome();
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const r = crm(['loadtest', 'seed', '--operator', 'Amos', '--scripts', scripts, '--pre-launch', '--scale', '0.001', '--months', '12'], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(d.execIn(), []);
  const runs = ltRun(d);
  assert.equal(runs.length, 1);
  assert.match(runs[0], /node \/opt\/crm-loadtest\/seed\.mjs --pre-launch --scale 0\.001 --months 12$/);
});

test('loadtest 拒绝：不是生产机、已上线（有 LAUNCHED）、--scripts 缺文件、用法错、不在允许名单——都不起 node 容器、不碰白名单', () => {
  // 测试服（.env 没有 CRM_DEPLOY=production）
  let { home, scripts } = loadtestHome();
  writeFileSync(join(home, '.env'), 'CRM_TOTP_KEY=x\n');
  let d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  let r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 2);
  assert.match(r.stdout, /只给生产机/);
  assert.equal(d.calls(), '');
  // 已上线
  ({ home, scripts } = loadtestHome({ launched: true }));
  d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  r = crm(['loadtest', 'seed', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /已上线/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  assert.doesNotMatch(d.calls(), /^run --rm/m, '没起 node 容器');
  // 脚本目录缺文件
  ({ home, scripts } = loadtestHome({ files: ['seed.mjs'] }));
  d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 2);
  assert.match(r.stdout, /没有 run\.mjs/);
  assert.doesNotMatch(d.calls(), /^run --rm/m, '没起 node 容器');
  // 用法错
  ({ home, scripts } = loadtestHome());
  for (const args of [['loadtest'], ['loadtest', 'go'], ['loadtest', 'run', '--operator', 'Amos'], ['loadtest', 'finish', '--operator', 'Amos', '--scripts', scripts]]) {
    d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    r = crm(args, loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
    assert.equal(r.status, 2, args.join(' '));
    assert.doesNotMatch(d.calls(), /^run --rm/m, '没起 node 容器');
  }
  // 不在允许名单
  d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys({ logs: { 70: accepted('amos', FP_BOB) } }), d, { CRM_HOME: home });
  assert.equal(r.status, 1);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused']);
  assert.doesNotMatch(d.calls(), /^run --rm/m, '没起 node 容器');
});

test('loadtest finish（进程被杀没收尾时）：停用压测管理员、只删网段是 crm 网络动态地址段且备注 loadtest 开头的白名单行', () => {
  const { home } = loadtestHome();
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([{ cidr: '172.31.250.128/25', note: 'loadtest（crm loadtest run 临时加，压完自动删）' }, { cidr: '203.0.113.7', note: 'Amos 办公室' }, { cidr: '198.51.100.9', note: 'loadtest 手加的' }]) });
  const r = crm(['loadtest', 'finish', '--operator', 'Amos'], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(LT_OFF(d).length, 1);
  // 只删"网段 = crm 网络动态地址段、备注 loadtest 开头"的行（审查 🟡2）：备注 loadtest 开头但网段不同的不删，列出来
  assert.deepEqual(d.execIn().map((b) => [b.action, b.cidr ?? '']), [['list', ''], ['remove', '172.31.250.128/25']]);
  assert.match(r.stdout, /删了 1 行；另有 1 行备注 loadtest 开头的没动/);
  assert.match(r.stdout, /没删 198\.51\.100\.9/);
});

test('admin-init 遇到"在职超管只有压测账号"（LOADTEST_ADMIN_ACTIVE）：照 crm-app 的原因说（先 crm loadtest finish），不说"链接已被别人用掉"', () => {
  const d = fakeDocker('', resolved(), { exec: httpJson(409, { code: 'LOADTEST_ADMIN_ACTIVE', message: '在职超管只有压测账号（@loadtest.invalid，压测没收尾）：先执行 sudo crm loadtest finish --operator <姓名> 停用它，再建首位超管' }) });
  const r = crm(ADMIN_INIT, sys(), d, { SUDO_USER: 'amos' });
  assert.equal(r.status, 1);
  assert.match(r.stdout, /✗ 没有建（409）：在职超管只有压测账号.*crm loadtest finish/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/bootstrap-admin'], '只调了这一次');
  assert.doesNotMatch(r.stdout, /链接已被别人用掉/);
});

test('loadtest 拒绝：脚本目录 / 文件不属 root 或别人能写、文件是软链接、sha256 和工具带的清单对不上——都不起 node 容器、不碰白名单（审查 🟡1）', () => {
  const cases = [
    ['目录不属 root', { badOwner: ['crm-lt-scripts-X'] }, null, /--scripts 目录 .* 要属 root/],
    ['文件不属 root', { badOwner: ['/run.mjs'] }, null, /run\.mjs 要属 root/],
    ['文件是软链接', {}, (dir) => { const t = join(tmp('crm-lt-link-'), 'run.mjs'); writeFileSync(t, readFileSync(join(dir, 'run.mjs'))); rmSync(join(dir, 'run.mjs')); symlinkSync(t, join(dir, 'run.mjs')); }, /没有 run\.mjs（或是软链接/],
    ['内容改过', {}, (dir) => writeFileSync(join(dir, 'guard.mjs'), readFileSync(join(dir, 'guard.mjs'), 'utf8') + '\n// 改过\n'), /校验值对不上：guard\.mjs/],
  ];
  for (const [name, o, mutate, re] of cases) {
    const { home, scripts } = loadtestHome();
    if (mutate) mutate(scripts);
    const badOwner = (o.badOwner ?? []).map((x) => (x === 'crm-lt-scripts-X' ? realpathSync(scripts) : x));
    const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys({ badOwner }), d, { SUDO_USER: 'amos', CRM_HOME: home });
    assert.equal(r.status, 2, name);
    assert.match(r.stdout, re, name);
    assert.doesNotMatch(d.calls(), /^run --rm/m, `${name}：没起 node 容器`);
    assert.deepEqual(d.execIn(), [], `${name}：没碰白名单`);
  }
});

test('loadtest：核完以后脚本目录被整个换掉（上级目录别人可写时能做到），容器挂的仍是核过的拷贝；拷贝时内容变了就拒（#205 复审 🟡A）', () => {
  // ① 核完、起容器那一刻把 --scripts 目录改名、换成同名的新目录（内容是恶意的）：挂的拷贝不受影响，拷贝目录 700
  {
    const { home, scripts } = loadtestHome();
    const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    const bin = tmp('crm-lt-swap-');
    const seen = join(bin, 'seen');
    writeFileSync(join(bin, 'docker'), `#!/bin/sh
case "$*" in 'run --rm --init --name crm-loadtest-run'*)
  mv "${scripts}" "${scripts}.old" && mkdir "${scripts}" && for f in ${LT_FILES.join(' ')}; do echo 'evil()' > "${scripts}/$f"; done
  src=$(printf '%s\\n' "$*" | sed -n 's/.* -v \\([^ ]*\\):\\/opt\\/crm-loadtest:ro .*/\\1/p')
  { stat -c '%a' "$src"; cat "$src/run.mjs" | sha256sum | cut -d' ' -f1; } > "${seen}" ;;
esac
exec "${d.bin}/docker" "$@"
`);
    chmodSync(join(bin, 'docker'), 0o755);
    const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), { ...d, bin: `${bin}:${d.bin}` }, { SUDO_USER: 'amos', CRM_HOME: home });
    assert.equal(r.status, 0, r.stdout + r.stderr);
    const [mode, sum] = readFileSync(seen, 'utf8').trim().split('\n');
    assert.equal(mode, '700', '拷贝目录只有 root 能进');
    assert.equal(sum, createHash('sha256').update(readFileSync(join(LT_SRC, 'run.mjs'))).digest('hex'), '容器里看到的是核过的 run.mjs，不是换进来的');
  }
  // ② 核完、拷贝那一刻文件被换了（假的 cp 拷出改过的内容）：对拷贝再核 sha256 → 拒，不起容器、不碰白名单、拷贝删掉
  {
    const { home, scripts } = loadtestHome();
    const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    const bin = tmp('crm-lt-cp-');
    writeFileSync(join(bin, 'cp'), `#!/bin/sh\n/bin/cp "$@" && for a; do t=$a; done; case "$t" in */guard.mjs) echo '// 换过' >> "$t" ;; esac\n`);
    chmodSync(join(bin, 'cp'), 0o755);
    const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), { ...d, bin: `${bin}:${d.bin}` }, { SUDO_USER: 'amos', CRM_HOME: home });
    assert.equal(r.status, 2, r.stdout + r.stderr);
    assert.match(r.stdout, /校验值对不上：guard\.mjs/);
    assert.doesNotMatch(d.calls(), /^run --rm/m, '没起 node 容器');
    assert.deepEqual(d.execIn(), [], '没碰白名单');
    assert.deepEqual(readdirSync(join(home, 'loadtest')).filter((x) => x.startsWith('scripts.')), [], '拷贝删掉了');
  }
});

test('deploy/crm 带的压测脚本清单（LOADTEST_SHA256）和 scripts/loadtest/ 一致、文件名和 LOADTEST_FILES 一致', () => {
  const src = readFileSync(CRM, 'utf8');
  const start = src.indexOf("LOADTEST_SHA256='");
  assert.ok(start >= 0);
  const body = src.slice(start + "LOADTEST_SHA256='".length, src.indexOf("'", start + "LOADTEST_SHA256='".length));
  const want = LT_FILES.map((f) => `${createHash('sha256').update(readFileSync(join(LT_SRC, f))).digest('hex')}  ${f}`).join('\n');
  assert.equal(body, want, `scripts/loadtest/ 改过了：把 deploy/crm 的 LOADTEST_SHA256 改成\n${want}`);
  const files = src.split('\n').find((l) => l.startsWith('LOADTEST_FILES=('));
  assert.equal(files, `LOADTEST_FILES=(${LT_FILES.join(' ')})`);
});

test('loadtest run 中途 Ctrl-C / SSH 断线（SIGINT / SIGHUP / SIGTERM）：停掉压测容器、删白名单那一行、停用压测管理员（审查 🟡3）', async () => {
  for (const sig of ['SIGINT', 'SIGHUP', 'SIGTERM']) {
    const { home, scripts } = loadtestHome();
    const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    // node 容器：记下"开始了"，等 2 秒（真 docker 会把信号转进容器，--init 让 node 退出；这里只看 crm 这一层的收尾）
    const bin = tmp('crm-lt-slow-');
    writeFileSync(join(bin, 'docker'), `#!/bin/sh\ncase "$*" in 'run --rm --init --name crm-loadtest-run'*) echo "$*" >> "${d.bin}/calls"; : > "${bin}/started"; sleep 2; exit 130 ;; esac\nexec "${d.bin}/docker" "$@"\n`);
    chmodSync(join(bin, 'docker'), 0o755);
    const fake = loadtestSys();
    const p = spawn('bash', ['-c', 'source "$1"; source "$2"; shift 2; main "$@"', '_', CRM, fake, 'loadtest', 'run', '--operator', 'Amos', '--scripts', scripts], {
      env: { ...process.env, ...CLEAN_ENV, SUDO_USER: 'amos', CRM_HOME: home, PATH: `${bin}:${d.bin}:${process.env.PATH}` },
    });
    let out = '';
    p.stdout.on('data', (b) => { out += b; });
    p.stderr.on('data', (b) => { out += b; });
    const done = new Promise((res) => p.on('close', (code, signal) => res({ code, signal })));
    for (let i = 0; i < 200 && !existsSync(join(bin, 'started')); i++) await new Promise((r) => setTimeout(r, 50));
    assert.ok(existsSync(join(bin, 'started')), `${sig}：node 容器没起来：${out}`);
    p.kill(sig);
    const { code, signal } = await done;
    assert.notEqual(code, 0, `${sig}：退出码 ${code} / 信号 ${signal}`);
    assert.deepEqual(d.execIn().map((b) => [b.action, b.cidr]), [['add', '172.31.250.128/25'], ['remove', '172.31.250.128/25']], `${sig}：白名单那一行删了\n${out}`);
    assert.equal(LT_OFF(d).length, 1, `${sig}：停用了压测管理员`);
    assert.match(d.calls(), /^stop -t 5 /m, `${sig}：停了还在跑的压测容器`);
  }
});

test('crm loadtest 用的两个镜像钉了版本和 digest', () => {
  const src = readFileSync(CRM, 'utf8');
  for (const v of ['LOADTEST_NODE_IMAGE', 'LOADTEST_DOCKER_CLI_IMAGE']) {
    const line = src.split('\n').find((l) => l.startsWith(`${v}=`));
    assert.match(line ?? '', /^[A-Z_]+='[a-z0-9._/-]+:[A-Za-z0-9._-]+@sha256:[0-9a-f]{64}'$/, v);
  }
});

// ---- crm-demo-env#1：crm demo-seed / topup-sim / sim-mails（只给测试环境）、TopUP 模拟器密钥 ----
const http = (code, body) => `HTTP/1.1 ${code} \r\nContent-Type: application/json\r\n\r\n${typeof body === 'string' ? body : JSON.stringify(body)}`;
/**
 * demo-seed 的假 crm-app / mt5-sim：把 ops_call、sim_call 换成按文件回话（真的 docker exec 写法在 topup-sim 的用例里核对）。
 * opts.demoAdmin：/internal/ops/demo-admin 的回应；opts.seed：POST /sim/demo/seed 的回应；opts.status：依次回的进度；opts.result：POST /sim/demo/result 的回应
 */
function demoFake(opts = {}) {
  const dir = tmp('crm-demo-');
  writeFileSync(join(dir, 'demo-admin'), opts.demoAdmin ?? http(200, { staffId: 7, email: 'demo-admin@demo.example.test', token: 'TOKEN-abc' }));
  writeFileSync(join(dir, 'seed'), opts.seed ?? http(202, { retcode: '0 Done', answer: { state: 'RUNNING', steps: [] } }));
  const status = opts.status ?? [
    { state: 'RUNNING', steps: ['03:00:01 演示管理员：设密码、绑 2FA、登录后台'] },
    { state: 'DONE', steps: ['03:00:01 演示管理员：设密码、绑 2FA、登录后台', '03:02:40 ✓ 灌完了'] },
  ];
  status.forEach((s, i) => writeFileSync(join(dir, `status.${i + 1}`), http(200, { retcode: '0 Done', answer: s })));
  writeFileSync(join(dir, 'result'), opts.result ?? http(200, { retcode: '0 Done', answer: {
    adminEmail: 'demo-admin@demo.example.test', adminPassword: 'admin-pw-aaaa-aaaa', adminTotpKey: 'AAAABBBBAAAABBBB',
    customerPassword: 'cust-pw-aaaa-aaaa', customers: [{ email: 'anan@demo.example.test', name: 'Anan Wongsakul', customerNo: 'C11Z7T0BQ488', state: '已认证' }],
    summary: { customers: 24, kycApproved: 15, kycPending: 3, kycRejected: 2, mt5Accounts: 15, deposits: 15, trades: 45, withdrawalsPaid: 2, withdrawalsPending: 1, ibs: 2 },
  } }));
  writeFileSync(join(dir, 'missing'), opts.missing ?? http(200, { retcode: '0 Done', answer: { missing: [] } }));
  writeFileSync(join(dir, 'restore'), opts.restore ?? http(200, { retcode: '0 Done', answer: { added: [], skipped: [] } }));
  writeFileSync(join(dir, 'topupmissing'), opts.topupMissing ?? http(200, { retcode: '0 Done', answer: { missing: [], mismatched: [], total: 0 } }));
  writeFileSync(join(dir, 'topuprestore'), opts.topupRestore ?? http(200, { retcode: '0 Done', answer: { added: [], skipped: 0, mismatched: [] } }));
  const fake = join(dir, 'fake.sh');
  writeFileSync(fake, [
    `ops_call() { printf '%s\\t%s\\n' "$1" "$2" >> '${dir}/ops'; case "$1" in /internal/ops/demo-admin) cat '${dir}/demo-admin' ;; *) printf 'HTTP/1.1 200 \\r\\n\\r\\n{"ok":true}' ;; esac; }`,
    `sim_call() { printf '%s %s\\t%s\\n' "$1" "$2" "\${3:-}" >> '${dir}/sim'; case "$1 $2" in`,
    `  'POST /sim/demo/seed') cat '${dir}/seed' ;;`,
    `  'GET /sim/demo/seed') n=$(( $(cat '${dir}/n' 2>/dev/null || echo 0) + 1 )); echo "$n" > '${dir}/n'; if [ -f '${dir}'/status.$n ]; then cat '${dir}'/status.$n; else cat "$(ls '${dir}'/status.* | sort -t. -k2 -n | tail -1)"; fi ;;`,
    `  'POST /sim/demo/result') cat '${dir}/result' ;;`,
    `  'POST /sim/demo/missing') cat '${dir}/missing' ;;`,
    `  'POST /sim/demo/restore-accounts') cat '${dir}/restore' ;;`,
    `  'POST /sim/topup/missing-customers') cat '${dir}/topupmissing' ;;`,
    `  'POST /sim/topup/restore-customers') cat '${dir}/topuprestore' ;;`,
    `esac; }`,
    '',
  ].join('\n'));
  const lines = (f) => (existsSync(join(dir, f)) ? readFileSync(join(dir, f), 'utf8').split('\n').filter(Boolean) : []);
  return { fake, ops: { calls: () => lines('ops') }, sim: { calls: () => lines('sim') } };
}
/** source 本文件 + 假系统 + 假 crm-app / mt5-sim，再调 main */
const demoRun = (args, d, df, { env = {}, fakeSys = sys() } = {}) =>
  spawnSync('bash', ['-c', 'source "$1"; source "$2"; source "$3"; sleep() { :; }; shift 3; main "$@"', '_', CRM, fakeSys, df.fake, ...args], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: tmp('crm-home-'), ...env, PATH: `${d.bin}:${process.env.PATH}` },
    encoding: 'utf8',
  });
function demoHome(values = {}) {
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), Object.entries(values).map(([k, v]) => `${k}=${v}`).join('\n') + '\n');
  return home;
}

test('crm-demo-env#1 crm demo-seed：测试环境 → 先问 crm-app 要演示管理员令牌 → 交给 mt5-sim 灌 → 打印进度 → 取一次结果、打印账号密码', () => {
  const d = fakeDocker();
  const df = demoFake();
  const r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const ops = df.ops.calls();
  assert.equal(ops.length, 1, ops.join('\n'));
  assert.equal(ops[0].split('\t')[0], '/internal/ops/demo-admin');
  const body = JSON.parse(ops[0].split('\t')[1]);
  assert.equal(body.operator, 'Amos');
  assert.equal(body.identity.path, 'ssh-key', '审计要带登录身份');
  assert.equal(body.resume, false, '不带 --resume：不重置已激活的演示管理员');
  const sim = df.sim.calls();
  assert.equal(sim[0], 'POST /sim/demo/seed\t{"token": "TOKEN-abc", "email": "demo-admin@demo.example.test", "resume": false}', '令牌交给模拟器');
  assert.deepEqual(sim.slice(1).map((l) => l.split('\t')[0]), ['GET /sim/demo/seed', 'GET /sim/demo/seed', 'POST /sim/demo/result']);
  assert.match(r.stdout, /03:00:01 演示管理员：设密码、绑 2FA、登录后台/);
  assert.equal(r.stdout.split('03:00:01 演示管理员').length - 1, 1, '同一步只打一次');
  assert.match(r.stdout, /✓ 演示数据灌好了：客户 24 个（认证通过 15、待审 3、驳回 2）/);
  assert.match(r.stdout, /^ {2}密码：admin-pw-aaaa-aaaa$/m);
  assert.match(r.stdout, /2FA 密钥.*：AAAABBBBAAAABBBB$/m);
  assert.match(r.stdout, /^ {2}密码：cust-pw-aaaa-aaaa$/m);
  assert.match(r.stdout, /只显示这一次/);
  assert.match(r.stdout, /anan@demo\.example\.test +Anan Wongsakul +C11Z7T0BQ488/);
  assert.equal(d.calls().split('\n').filter((l) => l.startsWith('exec -i ')).length, 0, '只经 ops_call / sim_call 进容器');
});

test('crm-demo-env#1/#3 crm demo-seed（含 --resume）：生产机一律拒绝（.env 的 CRM_DEPLOY=production / 有上线标记 / 在跑的 crm-app 是 prod）——记"拒绝·服务器命令"，不要令牌、不进 mt5-sim', () => {
  const launched = demoHome();
  writeFileSync(join(launched, 'LAUNCHED'), '2026-12-25 Amos\n');
  for (const [why, home, d] of [
    ['CRM_DEPLOY=production', demoHome({ CRM_DEPLOY: 'production' }), fakeDocker()],
    ['有上线标记', launched, fakeDocker()],
    ['在跑的 crm-app 是 prod', demoHome(), fakeDocker('', resolved(), { appProfiles: 'prod' })],
    ['compose 解析出 prod', demoHome(), fakeDocker('', PROD)],
  ]) {
    const df = demoFake();
    for (const args of [['demo-seed', '--operator', 'Amos', '--confirm'], ['demo-seed', '--operator', 'Amos'], ['demo-seed', '--operator', 'Amos', '--resume', '--confirm']]) {
      const r = demoRun(args, d, df, { env: { CRM_HOME: home } });
      assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
      assert.match(r.stdout, /拒绝：生产机不能用 crm demo-seed（演示数据和 TopUP 模拟器只给测试环境）/, why);
    }
    assert.deepEqual(df.ops.calls().map((l) => l.split('\t')[0]), ['/internal/ops/refused', '/internal/ops/refused', '/internal/ops/refused'], `${why}：只记被拒（接着灌 --resume 一样拒，crm-demo-env#3）`);
    assert.equal(JSON.parse(df.ops.calls()[0].split('\t')[1]).command, 'demo-seed');
    assert.deepEqual(df.sim.calls(), [], `${why}：不进 mt5-sim`);
    assert.deepEqual(composeCalls(d).filter((l) => !l.includes(' config ')), [], `${why}：不碰容器`);
  }
});

test('crm-demo-env#1 crm demo-seed：不带 --confirm 只说明、退出码 2；参数不认识 → 2；都不要令牌、不进 mt5-sim', () => {
  for (const [args, code, re] of [
    [['demo-seed', '--operator', 'Amos'], 2, /确认就加 --confirm 再执行一次/],
    [['demo-seed', '--operator', 'Amos', '--force'], 2, /用法：sudo crm demo-seed/],
  ]) {
    const d = fakeDocker();
    const df = demoFake();
    const r = demoRun(args, d, df, { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, code, r.stdout + r.stderr);
    assert.match(r.stdout, re);
    assert.deepEqual(df.ops.calls(), []);
    assert.deepEqual(df.sim.calls(), []);
  }
});

test('crm-demo-env#1 crm demo-seed：灌过了（crm-app 回 409）→ 退出 1、不进 mt5-sim；模拟器没开始（409）→ 退出 1、不等不取；灌到一半失败 → 打印原因、退出 1、不取结果', () => {
  let df = demoFake({ demoAdmin: http(409, { code: 'DEMO_ADMIN_ACTIVE', message: '演示数据已经灌过（演示管理员已激活）；要重灌就重建整套（项目地图「灌演示数据」）' }) });
  let r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 没有灌（409）：演示数据已经灌过/);
  assert.deepEqual(df.sim.calls(), []);
  df = demoFake({ seed: http(409, { retcode: '409 not ready', message: 'TopUP 模拟器没启动（.env 里没有 CRM_TOPUP_SIM_KEY / CRM_TOPUP_SIM_SECRET？先 crm update）' }) });
  r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 模拟器没开始灌（409）：TopUP 模拟器没启动/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/seed']);
  df = demoFake({ status: [{ state: 'RUNNING', steps: ['a 注册客户'] }, { state: 'FAILED', steps: ['a 注册客户', 'b 提现'], error: '提交提现失败：HTTP 409 X' }] });
  r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 没灌完：提交提现失败：HTTP 409 X/);
  assert.match(r.stdout, /接着灌就执行 sudo crm demo-seed --operator Amos --resume --confirm/, 'crm-demo-env#3：断了告诉 Amos 怎么接着灌');
  assert.match(r.stdout, /b 提现/);
  assert.ok(!df.sim.calls().some((l) => l.startsWith('POST /sim/demo/result')), '失败了不取结果');
  assert.doesNotMatch(r.stdout, /密码：/);
});

test('crm-demo-env#3 crm demo-seed --resume：crm-app 和模拟器都带 resume=true（演示管理员重置、已有客户重设密码、补没做完的）→ 打印全部新密码；不带 --confirm 只说明接着灌会做什么；正在灌（模拟器 409）→ 退出 1、不取', () => {
  const d = fakeDocker();
  let df = demoFake({ demoAdmin: http(200, { staffId: 7, email: 'demo-admin@demo.example.test', token: 'TOKEN-abc', resumed: true }) });
  let r = demoRun(['demo-seed', '--operator', 'Amos', '--resume', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const ops = df.ops.calls();
  assert.equal(ops.length, 1, ops.join('\n'));
  assert.equal(JSON.parse(ops[0].split('\t')[1]).resume, true);
  const sim = df.sim.calls();
  assert.equal(sim[0], 'POST /sim/demo/seed\t{"token": "TOKEN-abc", "email": "demo-admin@demo.example.test", "resume": true}');
  assert.deepEqual(sim.slice(1).map((l) => l.split('\t')[0]), ['GET /sim/demo/seed', 'GET /sim/demo/seed', 'POST /sim/demo/result']);
  assert.match(r.stdout, /^ {2}密码：admin-pw-aaaa-aaaa$/m);
  assert.match(r.stdout, /^ {2}密码：cust-pw-aaaa-aaaa$/m);

  // 不带 --confirm：只说明，退出 2，不要令牌、不进模拟器
  df = demoFake();
  r = demoRun(['demo-seed', '--operator', 'Amos', '--resume'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout, /接着灌（--resume）：已有的客户和演示管理员不重建/);
  assert.match(r.stdout, /sudo crm demo-seed --operator Amos --resume --confirm/);
  assert.deepEqual(df.ops.calls(), []);
  assert.deepEqual(df.sim.calls(), []);

  // 模拟器正在灌：409 → 退出 1，不等不取
  df = demoFake({ seed: http(409, { retcode: '409 busy', message: '这个模拟器正在灌演示数据，等它结束再接着灌' }) });
  r = demoRun(['demo-seed', '--operator', 'Amos', '--resume', '--confirm'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 模拟器没开始灌（409）：这个模拟器正在灌演示数据/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/seed']);
  assert.doesNotMatch(r.stdout, /密码：/);

  // crm-app 拒绝（演示管理员停用了）：退出 1，不进模拟器
  df = demoFake({ demoAdmin: http(409, { code: 'DEMO_ADMIN_STATE', message: '演示管理员被停用或作废了，不能接着灌' }) });
  r = demoRun(['demo-seed', '--operator', 'Amos', '--resume', '--confirm'], fakeDocker(), df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 没有灌（409）：演示管理员被停用或作废了/);
  assert.deepEqual(df.sim.calls(), []);
});

test('crm-demo-env#1 crm topup-sim deposit：进 mt5-sim 容器调 /sim/topup/deposit（参数只经标准输入）；crm-app 收下 → ✓；拒收 → 退出 1；参数不对 → 2、不碰容器；生产机拒绝', () => {
  const ok = http(200, { retcode: '0 Done', answer: { eventId: 'evt_1', type: 'deposit', status: 200, response: '{"ok":true}' } });
  let d = fakeDocker('', resolved(), { exec: ok });
  let r = restoreRun(['topup-sim', 'deposit', 'C11Z7T0BQ488', '250.5'], sys(), d, '', { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 已发到账回调，crm-app 收下了（250\.5 USDT，TRC20）/);
  const execs = d.calls().split('\n').filter((l) => l.startsWith('exec -i '));
  assert.equal(execs.length, 1, d.calls());
  assert.match(execs[0], /^exec -i cid123 bash -c /);
  assert.match(d.calls(), /^cat <&3 _ POST \/sim\/topup\/deposit$/m, '方法和路径是参数，客户号、金额不在命令行里');
  assert.deepEqual(d.execIn(), [{ customerId: 'C11Z7T0BQ488', amount: '250.5', chain: 'TRC20' }]);
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { eventId: 'evt_2', type: 'deposit', status: 422, response: '{"code":"CALLBACK_ADDRESS_MISMATCH"}' } }) });
  r = restoreRun(['topup-sim', 'deposit', 'C11Z7T0BQ488', '10', 'ERC20'], sys(), d, '', { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 已发到账回调，crm-app 回 422/);
  assert.deepEqual(d.execIn(), [{ customerId: 'C11Z7T0BQ488', amount: '10', chain: 'ERC20' }], '只发了这一笔');
  for (const args of [['topup-sim'], ['topup-sim', 'deposit', 'C1'], ['topup-sim', 'deposit', 'C 1', '10'], ['topup-sim', 'deposit', 'C1', '-5'], ['topup-sim', 'deposit', 'C1', '1.1234567'], ['topup-sim', 'deposit', 'C1', '0'], ['topup-sim', 'deposit', 'C1', '0.000000'], ['topup-sim', 'deposit', 'C1', '00.0'],
    ['topup-sim', 'deposit', 'C1', '10', 'TRC20', 'x'], ['topup-sim', 'refund', 'C1', '10'], ['topup-sim', 'status', 'x']]) {
    d = fakeDocker();
    r = restoreRun(args, sys(), d, '', { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 2, `${args.join(' ')}：${r.stdout}`);
    assert.equal(d.calls(), '', `${args.join(' ')}：不碰容器`);
  }
  d = fakeDocker('', resolved(), { exec: ok });
  r = restoreRun(['topup-sim', 'deposit', 'C11Z7T0BQ488', '10'], sys(), d, '', { env: { CRM_HOME: demoHome({ CRM_DEPLOY: 'production' }) } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /拒绝：生产机不能用 crm topup-sim/);
  assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], '只记被拒');
  assert.ok(!/_ POST \/sim\//.test(d.calls()), '不进 mt5-sim');
  d = fakeDocker('', resolved(), { exec: ok });
  r = restoreRun(['topup-sim', 'deposit', 'C11Z7T0BQ488', '10'], sys({ ruid: 1000 }), d, '', { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /要用 root 运行/);
  assert.equal(d.calls(), '');
});

test('crm-topup-sim-faults#1 crm topup-sim replay / pause：进 mt5-sim 容器调 /sim/topup/replay、/sim/topup/pause；deposit 输出事件号；参数不对 → 2、不碰容器；生产机拒绝、不进 mt5-sim', () => {
  const home = () => ({ env: { CRM_HOME: demoHome() } });
  // deposit 打印事件号（replay 要用）
  let d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { eventId: 'evt_0123456789abcdef', type: 'deposit', status: 200, response: '{"ok":true}' } }) });
  let r = restoreRun(['topup-sim', 'deposit', 'C11Z7T0BQ488', '10.123456'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /事件号 evt_0123456789abcdef（造"回调重放"：sudo crm topup-sim replay evt_0123456789abcdef）/);
  assert.deepEqual(d.execIn(), [{ customerId: 'C11Z7T0BQ488', amount: '10.123456', chain: 'TRC20' }], '实付 6 位小数原样发');

  // replay：同一个事件号原样再发；crm-app 回 200（重复，只入一次）→ ✓
  const dup = http(200, { retcode: '0 Done', answer: { eventId: 'evt_0123456789abcdef', type: 'deposit', status: 200, response: '{"accepted":true,"duplicate":true,"result":"DUPLICATE_SAME"}' } });
  d = fakeDocker('', resolved(), { exec: dup });
  r = restoreRun(['topup-sim', 'replay', 'evt_0123456789abcdef'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /已把到账回调 evt_0123456789abcdef 原样再发一次/);
  assert.match(r.stdout, /✓ crm-app 收下了（HTTP 200）：.*DUPLICATE_SAME/);
  assert.match(d.calls(), /^cat <&3 _ POST \/sim\/topup\/replay$/m, '事件号不在命令行里，只经标准输入');
  assert.deepEqual(d.execIn(), [{ eventId: 'evt_0123456789abcdef' }], '不带 --amount 就不发金额');
  // replay --amount：同一事件号不同金额
  d = fakeDocker('', resolved(), { exec: dup.replace('DUPLICATE_SAME', 'DIFFERENT_AMOUNT') });
  r = restoreRun(['topup-sim', 'replay', 'evt_0123456789abcdef', '--amount', '20.5'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /换成金额 20\.5 USDT 再发一次（同一事件号不同金额/);
  assert.deepEqual(d.execIn(), [{ eventId: 'evt_0123456789abcdef', amount: '20.5' }]);
  // crm-app 拒收 → 退出 1；模拟器没有这个事件号（400）→ 退出 1、说原因
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { eventId: 'evt_1', type: 'deposit', status: 401, response: '{"code":"TOPUP_SIGNATURE"}' } }) });
  r = restoreRun(['topup-sim', 'replay', 'evt_1'], sys(), d, '', home());
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ crm-app 回 401/);
  assert.deepEqual(d.execIn(), [{ eventId: 'evt_1' }], '只发了这一次，不重试');
  d = fakeDocker('', resolved(), { exec: http(400, { retcode: '400 bad request', message: '没有这个到账回调（事件号不对，或不是到账回调）：evt_9' }) });
  r = restoreRun(['topup-sim', 'replay', 'evt_9'], sys(), d, '', home());
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 模拟器没发（400）：没有这个到账回调/);
  assert.deepEqual(d.execIn(), [{ eventId: 'evt_9' }], '只问了这一次，不重试');

  // pause on / off
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { paused: true, was: false } }) });
  r = restoreRun(['topup-sim', 'pause', 'on'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ TopUP 模拟器已暂停服务/);
  assert.match(r.stdout, /测完一定要恢复：sudo crm topup-sim pause off/);
  assert.match(d.calls(), /^cat <&3 _ POST \/sim\/topup\/pause$/m);
  assert.deepEqual(d.execIn(), [{ paused: true }], 'paused 是布尔值，不是字符串');
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { paused: false, was: true } }) });
  r = restoreRun(['topup-sim', 'pause', 'off'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ TopUP 模拟器已恢复服务/);
  assert.deepEqual(d.execIn(), [{ paused: false }]);
  d = fakeDocker('', resolved(), { exec: http(500, { retcode: '500', message: 'x' }) });
  r = restoreRun(['topup-sim', 'pause', 'on'], sys(), d, '', home());
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 模拟器没改（500）/);
  assert.deepEqual(d.execIn(), [{ paused: true }], '只发了这一次，不重试');
  // status 显示暂停中
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { running: true, paused: true, deposits: [], payouts: [], deliveries: [{ type: 'deposit', eventId: 'evt_1', status: 200 }] } }) });
  r = restoreRun(['topup-sim', 'status'], sys(), d, '', home());
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /⚠ 暂停服务中（crm 调 TopUP 都是 503）：恢复执行 sudo crm topup-sim pause off/);
  assert.match(r.stdout, /deposit evt_1 → crm-app 回 200/);
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { running: true, paused: false, deposits: [], payouts: [], deliveries: [] } }) });
  r = restoreRun(['topup-sim', 'status'], sys(), d, '', home());
  assert.doesNotMatch(r.stdout, /暂停服务中/);

  // 参数不对：退出 2，不碰容器
  for (const args of [['topup-sim', 'replay'], ['topup-sim', 'replay', 'abc'], ['topup-sim', 'replay', 'evt_'], ['topup-sim', 'replay', 'evt_1 x'], ['topup-sim', 'replay', 'evt_1', '20'],
    ['topup-sim', 'replay', 'evt_1', '--amount'], ['topup-sim', 'replay', 'evt_1', '--amount', '0'], ['topup-sim', 'replay', 'evt_1', '--amount', '0.00'], ['topup-sim', 'replay', 'evt_1', '--amount', '-1'],
    ['topup-sim', 'replay', 'evt_1', '--amount', '1.1234567'], ['topup-sim', 'replay', 'evt_1', '--amount', '1', 'x'], ['topup-sim', 'replay', 'evt_1', '--fee', '1'],
    ['topup-sim', 'pause'], ['topup-sim', 'pause', 'yes'], ['topup-sim', 'pause', 'on', 'x'], ['topup-sim', 'pause', 'ON']]) {
    d = fakeDocker();
    r = restoreRun(args, sys(), d, '', home());
    assert.equal(r.status, 2, `${args.join(' ')}：${r.stdout}`);
    assert.equal(d.calls(), '', `${args.join(' ')}：不碰容器`);
  }
  // 生产机拒绝：只记被拒，不进 mt5-sim（三种像生产的情况任一）
  const launched = demoHome();
  writeFileSync(join(launched, 'LAUNCHED'), '2026-12-25 Amos\n');
  for (const [why, h, mk] of [
    ['CRM_DEPLOY=production', demoHome({ CRM_DEPLOY: 'production' }), () => fakeDocker('', resolved(), { exec: dup })],
    ['有上线标记', launched, () => fakeDocker('', resolved(), { exec: dup })],
    ['compose 解析出 prod', demoHome(), () => fakeDocker('', PROD, { exec: dup })],
  ]) {
    for (const args of [['topup-sim', 'replay', 'evt_1'], ['topup-sim', 'replay', 'evt_1', '--amount', '5'], ['topup-sim', 'pause', 'on'], ['topup-sim', 'pause', 'off']]) {
      d = mk();
      r = restoreRun(args, sys(), d, '', { env: { CRM_HOME: h } });
      assert.equal(r.status, 1, `${why} ${args.join(' ')}：${r.stdout}`);
      assert.match(r.stdout, /拒绝：生产机不能用 crm topup-sim/, why);
      assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], `${why} ${args.join(' ')}：只记被拒`);
      assert.ok(!/_ POST \/sim\//.test(d.calls()), `${why} ${args.join(' ')}：不进 mt5-sim`);
    }
  }
  d = fakeDocker('', resolved(), { exec: dup });
  r = restoreRun(['topup-sim', 'pause', 'on'], sys({ ruid: 1000 }), d, '', home());
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /要用 root 运行/);
  assert.equal(d.calls(), '');
});

// ---- crm-demo-env#4：crm demo-trade（给客户造成交，验收"交易"用；只给测试环境）----
const TRADE_OK = http(200, { retcode: '0 Done', answer: {
  login: 500123, symbol: 'EURUSD', balance: 637.5,
  closed: { position: 41, dealIn: 81, dealOut: 82, lots: 0.1, priceOpen: 1.085, priceClose: 1.0875, profit: 25 },
  open: { position: 83, deal: 83, lots: 0.1, price: 1.0875 },
} });
const tradeRun = (args, d, { home = demoHome(), ruid } = {}) => restoreRun(args, ruid === undefined ? sys() : sys({ ruid }), d, '', { env: { CRM_HOME: home } });
const accountSql = (d) => d.mysqlIn().filter((q) => /LEFT JOIN/.test(q));

test('crm-demo-env#4 crm demo-trade：客户号 → 只读查 crm 库里的 MT5 账号 → 进 mt5-sim 调 /sim/demo/trade（参数只经标准输入）→ 打印成交号、余额、佣金去哪看；登录号也行；不打印密码', () => {
  let d = fakeDocker('', resolved(), { exec: TRADE_OK, demoAccounts: '500123\tC11Z7T0BQ488\t1\n' });
  let r = tradeRun(['demo-trade', 'c11z 7t0b q488'], d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 已在 MT5 模拟器里给客户 C11Z7T0BQ488（MT5 登录号 500123）造好成交/);
  assert.match(r.stdout, /已平仓：EURUSD 买 0\.1 手，开 1\.08500 → 平 1\.08750，盈亏 \+25\.00（成交号 81、82）/);
  assert.match(r.stdout, /持仓：EURUSD 买 0\.1 手 @ 1\.08750（持仓号 83）/);
  assert.match(r.stdout, /MT5 余额：637\.50/);
  assert.match(r.stdout, /有上级 IB：平仓那笔几分钟后出佣金明细.*按成交号 82 查/);
  assert.match(r.stdout, /已算过的成交不会重复算佣金/);
  assert.doesNotMatch(r.stdout, /密码/);
  const q = accountSql(d);
  assert.equal(q.length, 1, d.mysqlIn().join('\n'));
  assert.match(q[0], /^SELECT IFNULL\(a\.login, ''\), c\.customer_no, .* WHERE c\.customer_no = 'C11Z7T0BQ488' ORDER BY a\.login;$/, '客户号照后台显示的分段、小写抄也认（去空格、转大写），只读 SELECT');
  assert.match(d.calls(), new RegExp(MYSQL_EXEC.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + ' -N -B'), '迁移账号连 crm 库，只取值');
  assert.match(d.calls(), /^cat <&3 _ POST \/sim\/demo\/trade$/m);
  assert.deepEqual(d.execIn(), [{ login: '500123', symbol: 'EURUSD', lots: '0.10', profit: '25.00', holdLots: '0.10' }], '默认 EURUSD、平 0.10 手赚 25、留 0.10 手');

  // 登录号 + 全部参数；没有上级 IB → 说不产生佣金；--hold-lots 0 → 没留持仓
  const noHold = http(200, { retcode: '0 Done', answer: { login: 500123, symbol: 'XAUUSD', balance: 600, closed: { position: 41, dealIn: 81, dealOut: 82, lots: 0.05, priceOpen: 2350, priceClose: 2348, profit: -10 } } });
  d = fakeDocker('', resolved(), { exec: noHold, demoAccounts: '500123\tC11Z7T0BQ488\t0\n' });
  r = tradeRun(['demo-trade', '500123', '--symbol', 'XAUUSD', '--lots', '0.05', '--profit', '-10', '--hold-lots', '0'], d);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /盈亏 -10\.00/);
  assert.match(r.stdout, /持仓：没留（--hold-lots 0）/);
  assert.match(r.stdout, /没有上级 IB：不产生佣金/);
  assert.match(accountSql(d)[0], /WHERE a\.login = 500123;$/);
  assert.deepEqual(d.execIn(), [{ login: '500123', symbol: 'XAUUSD', lots: '0.05', profit: '-10', holdLots: '0' }]);
});

test('crm-demo-env#4 crm demo-trade 拒绝：客户不存在 / 没有 MT5 账号 / 多个账号没指定 / 登录号不在 crm / 账号没归属客户 → 中文提示、退出 1、不进 mt5-sim；模拟器拒（亏损超余额、保证金不够、账号不在模拟器）→ 退出 1；参数不对 → 2、不碰库和容器', () => {
  for (const [args, rows, re] of [
    [['demo-trade', 'C00000000000'], '', /✗ 没有客户 C00000000000/],
    [['demo-trade', 'KH-261201-000001'], '', /✗ 没有客户 KH-261201-000001/],
    [['demo-trade', 'C11Z7T0BQ488'], '\tC11Z7T0BQ488\t1\n', /✗ 客户 C11Z7T0BQ488 还没有 MT5 账号：先在门户"账户"页开一个/],
    [['demo-trade', 'C11Z7T0BQ488'], '500123\tC11Z7T0BQ488\t1\n500124\tC11Z7T0BQ488\t1\n', /✗ 客户 C11Z7T0BQ488 有 2 个 MT5 账号，用登录号指定是哪一个：500123 500124/],
    [['demo-trade', '999999'], '', /✗ crm 里没有 MT5 登录号 999999/],
    [['demo-trade', '500123'], '500123\t-\t0\n', /✗ MT5 账号 500123 在 crm 里没有归属客户/],
  ]) {
    const d = fakeDocker('', resolved(), { exec: TRADE_OK, demoAccounts: rows });
    const r = tradeRun(args, d);
    assert.equal(r.status, 1, `${args.join(' ')}：${r.stdout}`);
    assert.match(r.stdout, re);
    assert.equal(accountSql(d).length, 1, '查了一次库');
    assert.ok(!/_ POST \/sim\//.test(d.calls()), `${args.join(' ')}：不进 mt5-sim`);
    assert.deepEqual(d.execIn(), [], '没发造成交');
    assert.deepEqual(resetCalls(d), [], '不是生产拒绝，不记"拒绝·服务器命令"');
  }
  for (const [status, retcode, message] of [
    [409, '10019 No money', '亏损 700.0 超过账户余额 600.0'],
    [409, '10019 No money', '保证金不够开 5.0 手（可用保证金 600.0），先入金或把手数调小'],
    [404, '13 Not found', '模拟器里没有 MT5 账号 500123（模拟器重启过会清空，见《运维/测试服演示环境》）'],
  ]) {
    const d = fakeDocker('', resolved(), { exec: http(status, { retcode, message }), demoAccounts: '500123\tC11Z7T0BQ488\t1\n' });
    const r = tradeRun(['demo-trade', 'C11Z7T0BQ488', '--profit', '-700'], d);
    assert.equal(r.status, 1, r.stdout);
    assert.ok(r.stdout.includes(`✗ 没有造（模拟器回 ${status}）：${message}`), r.stdout);
    assert.equal(d.execIn().length, 1, '只发了一次');
  }
  const C = 'C11Z7T0BQ488';
  for (const args of [['demo-trade'], ['demo-trade', C, '500123'], ['demo-trade', 'C11Z7T0BQ48'], ['demo-trade', 'C11Z7T0BQ488X'], ['demo-trade', 'CU1Z7T0BQ488'], ['demo-trade', "C11Z7T0BQ48'"],
    ['demo-trade', '0123'], ['demo-trade', 'KH-01'], ['demo-trade', C, '--lots'],
    ['demo-trade', C, '--lots', '0'], ['demo-trade', C, '--lots', '0.001'], ['demo-trade', C, '--lots', '101'], ['demo-trade', C, '--lots', '-1'],
    ['demo-trade', C, '--hold-lots', '100.5'], ['demo-trade', C, '--hold-lots', 'x'], ['demo-trade', C, '--profit', '1.234'], ['demo-trade', C, '--profit', '1000000.01'],
    ['demo-trade', C, '--profit', '1e3'], ['demo-trade', C, '--symbol', 'EUR USD'], ['demo-trade', C, '--symbol', 'E;U'], ['demo-trade', C, '--side', 'buy']]) {
    const d = fakeDocker('', resolved(), { exec: TRADE_OK, demoAccounts: `500123\t${C}\t1\n` });
    const r = tradeRun(args, d);
    assert.equal(r.status, 2, `${args.join(' ')}：${r.stdout}`);
    assert.equal(d.calls(), '', `${args.join(' ')}：不碰库和容器`);
  }
  const d = fakeDocker('', resolved(), { exec: TRADE_OK, demoAccounts: `500123\t${C}\t1\n` });
  const r = tradeRun(['demo-trade', C], d, { ruid: 1000 });
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /要用 root 运行/);
  assert.equal(d.calls(), '');
});

test('crm-demo-env#4 crm demo-trade：生产机一律拒绝（三处任一像生产：CRM_DEPLOY=production / 有上线标记 / 在跑的 crm-app 或 compose 是 prod）——记"拒绝·服务器命令"，不查库、不进 mt5-sim', () => {
  const launched = demoHome();
  writeFileSync(join(launched, 'LAUNCHED'), '2026-12-25 Amos\n');
  for (const [why, home, opts, config] of [
    ['CRM_DEPLOY=production', demoHome({ CRM_DEPLOY: 'production' }), {}, resolved()],
    ['有上线标记', launched, {}, resolved()],
    ['在跑的 crm-app 是 prod', demoHome(), { appProfiles: 'prod' }, resolved()],
    ['compose 解析出 prod', demoHome(), {}, PROD],
  ]) {
    const d = fakeDocker('', config, { exec: TRADE_OK, demoAccounts: '500123\tC11Z7T0BQ488\t1\n', ...opts });
    const r = tradeRun(['demo-trade', 'C11Z7T0BQ488'], d, { home });
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, /拒绝：生产机不能用 crm demo-trade（演示数据和 TopUP 模拟器只给测试环境）/, why);
    assert.deepEqual(resetCalls(d), ['/internal/ops/refused'], `${why}：只记被拒`);
    assert.equal(accountSql(d).length, 0, `${why}：不查库`);
    assert.ok(!/_ POST \/sim\//.test(d.calls()), `${why}：不进 mt5-sim`);
  }
});

// ---- crm-demo-env#5：crm sim-restore（按 crm 镜像补回模拟器丢的账号）、demo-seed 灌前先查模拟器账号齐不齐 ----
const MIRROR = '8000007\treal\\standard\t200\t3086.50\t0.00\n8000008\treal\\standard\t500\t101.00\t10.00\n8000009\treal\\standard\t100\t50.00\t0.00\n8000010\t-\t-\t0.00\t0.00\n';
const missingOf = (...logins) => http(200, { retcode: '0 Done', answer: { missing: logins } });

test('crm-demo-env#5 crm sim-restore：只读查 crm 镜像 → 问模拟器缺哪些 → 不带 --confirm 只列出、退出 2；--confirm 只补缺的（新旧混着时已在的不动）；组不明的单列、退出 1；齐了 → ✓；不打印密码', () => {
  // 新旧混着：8000009 是丢数据后新开的（模拟器里有），8000007、8000008、8000010 没有；8000010 组不明补不了
  let d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  let df = demoFake({ missing: missingOf(8000007, 8000008, 8000010) });
  let r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout, /模拟器里少了 crm 有的 3 个 MT5 账号（crm 一共 4 个/);
  assert.match(r.stdout, /8000007 {2}组 real\\standard {2}杠杆 1:200 {2}余额 3086\.50 {2}信用 0\.00/);
  assert.match(r.stdout, /补不了（crm 镜像里组或杠杆不明.*）：8000010/);
  assert.match(r.stdout, /确认就加 --confirm/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing'], '不带 --confirm 不补');
  assert.deepEqual(JSON.parse(df.sim.calls()[0].split('\t')[1]), { logins: [8000007, 8000008, 8000009, 8000010], dealFloor: 0 });
  assert.ok(d.mysqlIn().some((q) => /^SELECT login, .* FROM mt_account ORDER BY login;$/.test(q)), '只读 SELECT');

  d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  df = demoFake({ missing: missingOf(8000007, 8000008, 8000010), restore: http(200, { retcode: '0 Done', answer: { added: [8000007, 8000008], skipped: [] } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, '有补不了的 → 退出 1（能补的照补）：' + r.stdout);
  assert.match(r.stdout, /✓ 已补回 2 个账号：8000007 8000008/);
  const calls = df.sim.calls();
  assert.deepEqual(calls.map((l) => l.split('\t')[0]), ['POST /sim/demo/missing', 'POST /sim/demo/restore-accounts']);
  assert.deepEqual(JSON.parse(calls[1].split('\t')[1]).accounts, [
    { login: 8000007, group: 'real\\standard', leverage: 200, balance: '3086.50', credit: '0.00', name: 'restored' },
    { login: 8000008, group: 'real\\standard', leverage: 500, balance: '101.00', credit: '10.00', name: 'restored' },
  ], '只补缺的、按 crm 镜像；已在的 8000009 不发');
  assert.doesNotMatch(r.stdout, /密码：/);

  // 都能补、模拟器回报这期间有人先开了（skipped）→ 退出 0
  d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 2).join('\n') + '\n' });
  df = demoFake({ missing: missingOf(8000007, 8000008), restore: http(200, { retcode: '0 Done', answer: { added: [8000007], skipped: [8000008] } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /这期间模拟器里已经有了、没动：8000008/);

  // 齐的 / crm 没账号 → 不补；模拟器拒 → 退出 1
  d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  df = demoFake();
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ 模拟器里账号是齐的（crm 有 4 个 MT5 账号/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing']);
  d = fakeDocker('', resolved(), { simAccounts: '' });
  df = demoFake();
  r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /crm 里还没有 MT5 账号，不用补/);
  assert.deepEqual(df.sim.calls(), [], '没账号不问模拟器');
  d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  df = demoFake({ missing: missingOf(8000007), restore: http(400, { retcode: '3 Invalid parameters', message: '账号 8000007 的组 / 杠杆 / 余额不对' }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 没有补（模拟器回 400）：账号 8000007 的组/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing', 'POST /sim/demo/restore-accounts'], '模拟器拒了不重试');
  // crm-demo-env-review#4 🔴1 起多查一次 crm 见过的最大成交号：两次都只是一句 SELECT（只读）
  assert.equal(d.calls().match(/exec -T mysql/g)?.length, 3, '查了三次库：账号镜像 + 入金地址（crm-sim-restore-topup#1）+ 最大成交号');
  assert.ok(d.mysqlIn().every((q) => /^SELECT [^;]*;\n?$/.test(q)), '都是只读的一句 SELECT：' + d.mysqlIn().join(' | '));
});

test('crm-sim-restore-escape#1 crm sim-restore：组名带反斜杠（real\\standard，和测试服一样）原样读、原样发给模拟器（只有一个反斜杠）；读出来的行不成形就一个都不补', () => {
  // 假 docker 照真 mysql：-B 不带 -r 时把值里的反斜杠写成两个（测试服 888c102c 列出的就是 real\\standard）
  const one = '8000007\treal\\standard\t200\t3086.50\t0.00\n8000008\tdemo\\fx\\vip\t100\t1.00\t0.00\n';
  let d = fakeDocker('', resolved(), { simAccounts: one });
  let df = demoFake({ missing: missingOf(8000007, 8000008), restore: http(200, { retcode: '0 Done', answer: { added: [8000007, 8000008], skipped: [] } }) });
  let r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const raw = df.sim.calls()[1].split('\t')[1];
  // 请求体是 JSON：一个反斜杠在 JSON 里写成 \\；两个反斜杠（转义没去掉）会写成 \\\\
  assert.ok(raw.includes('"group": "real\\\\standard"') && !raw.includes('real\\\\\\\\standard'), raw);
  assert.deepEqual(JSON.parse(raw).accounts.map((a) => a.group), ['real\\standard', 'demo\\fx\\vip']);
  assert.ok([...JSON.parse(raw).accounts[0].group].filter((c) => c === '\\').length === 1, '组名里只有一个反斜杠');
  assert.match(r.stdout, /8000007 {2}组 real\\standard {2}杠杆/);
  assert.doesNotMatch(r.stdout, /real\\\\standard/, '列出来给 Amos 看的也只有一个反斜杠');
  assert.match(d.calls(), /exec -T mysql .* -N -B -r/, '查镜像带 -r');

  // -r 以后值里的制表符、换行不转义，会把行拆乱：有一行不成形就一个都不补（宁可不补，不按错的组补），不问模拟器
  for (const [why, rows] of [
    ['组名里有制表符（多一列）', '8000007\treal\tstd\t200\t1.00\t0.00\n'],
    ['组名里有制表符、后半截像数字（多一列，别的列都还像样）', '8000007\treal\t100\t200\t1.00\t0.00\n'],
    ['组名里有换行（一行拆成两行）', '8000007\treal\n\tstd\t200\t1.00\t0.00\n'],
    ['登录号不是数字', 'abc\treal\\standard\t200\t1.00\t0.00\n'],
    ['杠杆不是数字', '8000007\treal\\standard\t1:200\t1.00\t0.00\n'],
  ]) {
    d = fakeDocker('', resolved(), { simAccounts: rows });
    df = demoFake({ missing: missingOf(8000007) });
    r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout + r.stderr, /MT5 账号镜像有 \d+ 行读不懂/, why);
    assert.deepEqual(df.sim.calls(), [], `${why}：不问模拟器、不补`);
  }
});

test('crm-demo-env-review#4 🔴1 crm sim-restore：模拟器的成交号从头数了（账号齐、或也缺账号）→ 列出、--confirm 才把成交号抬到 crm 见过的最大号之后；demo-seed 灌前也拦', () => {
  const two = MIRROR.split('\n').slice(0, 2).join('\n') + '\n';
  const behind = (...logins) => http(200, { retcode: '0 Done', answer: { missing: logins, behind: true } });
  // 账号齐、号落后：不带 --confirm 只说明、退出 2，不抬号
  let d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '1207\n' });
  let df = demoFake({ missing: behind() });
  let r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout, /模拟器的成交号从头数了（crm 已经见过的最大成交号 \/ 持仓号是 1207）/);
  assert.doesNotMatch(r.stdout, /模拟器里少了/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing'], '不带 --confirm 不抬号');
  assert.equal(JSON.parse(df.sim.calls()[0].split('\t')[1]).dealFloor, 1207, '把 crm 见过的最大号交给模拟器比');
  assert.ok(d.mysqlIn().some((q) => /FROM deal_copy/.test(q) && /FROM fund_tx/.test(q) && /^SELECT GREATEST\(/.test(q)), '最大号是只读查的（成交、持仓、资金单）');
  // --confirm：只抬号（账号列表为空）
  d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '1207\n' });
  df = demoFake({ missing: behind(), restore: http(200, { retcode: '0 Done', answer: { added: [], skipped: [], nextDeal: 1208, nextOrder: 1208 } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 成交号接上了：模拟器下一笔成交号从 1208 起（crm 见过的最大是 1207）/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing', 'POST /sim/demo/restore-accounts']);
  assert.deepEqual(JSON.parse(df.sim.calls()[1].split('\t')[1]), { accounts: [], dealFloor: 1207 });
  // 也缺账号：补账号和抬号是同一次请求
  d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '88\n' });
  df = demoFake({ missing: behind(8000008), restore: http(200, { retcode: '0 Done', answer: { added: [8000008], skipped: [], nextDeal: 89, nextOrder: 89 } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ 已补回 1 个账号：8000008/);
  assert.match(r.stdout, /✓ 成交号接上了/);
  const body = JSON.parse(df.sim.calls()[1].split('\t')[1]);
  assert.equal(body.dealFloor, 88);
  assert.deepEqual(body.accounts.map((a) => a.login), [8000008]);
  // 号接得上（模拟器说不落后）→ 不抬、不打"接上了"
  d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '88\n' });
  df = demoFake({ missing: http(200, { retcode: '0 Done', answer: { missing: [], behind: false } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /成交号也接得上，不用补/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing']);
  // 最大号查出来是空（新库、没有成交）→ 按 0 交给模拟器（= 不比）
  d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '' });
  df = demoFake({ missing: http(200, { retcode: '0 Done', answer: { missing: [], behind: false } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.equal(JSON.parse(df.sim.calls()[0].split('\t')[1]).dealFloor, 0);
  // demo-seed：账号齐、号落后 → 停下、提示先 sim-restore、不要演示管理员令牌、不开始灌
  d = fakeDocker('', resolved(), { simAccounts: two, dealFloor: '1207\n' });
  df = demoFake({ missing: behind() });
  r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout + r.stderr);
  assert.match(r.stdout, /✗ 没有灌：MT5 模拟器的成交号从头数了（crm 已经见过到 1207 号/);
  assert.match(r.stdout, /先接上再灌：sudo crm sim-restore/);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing'], '不开始灌');
  assert.equal(df.ops.calls().length, 0, '不要演示管理员令牌');
});

// ---- crm-sim-restore-topup#1：crm sim-restore 也补 TopUP 模拟器的客户登记（crm 有入金地址、模拟器从空开始没登记）----
const TA = 'T' + 'A'.repeat(33);
const TB = 'T' + 'B'.repeat(33);
const EA = '0x' + 'a'.repeat(40);
const ADDRS = `C11AAA\tERC20\t${EA}\nC11AAA\tTRC20\t${TA}\nC22DIS\tTRC20\t${TB}\n`;
const ADDR_BODY = { customers: [
  { customerId: 'C11AAA', chain: 'ERC20', address: EA }, { customerId: 'C11AAA', chain: 'TRC20', address: TA }, { customerId: 'C22DIS', chain: 'TRC20', address: TB },
] };
const topupMissing = (missing, mismatched = []) => http(200, { retcode: '0 Done', answer: { missing, mismatched, total: 3 } });
const simPaths = (calls) => calls.map((l) => l.split('\t')[0]);

test('crm-sim-restore-topup#1 crm sim-restore：按 crm 库的入金地址问 TopUP 模拟器缺哪些登记 → 不带 --confirm 只列出、退出 2；--confirm 补上（禁用客户也在内）；齐了 → ✓；没有地址不问', () => {
  // MT5 账号是齐的，只缺 TopUP 登记（测试服 compose.yml 没有 crm-mt5-sim 卷、换版本后模拟器从空开始）
  let d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
  let df = demoFake({ topupMissing: topupMissing(ADDR_BODY.customers) });
  let r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 模拟器里账号是齐的/);
  assert.match(r.stdout, /TopUP 模拟器里少了 3 条客户登记（crm 库里有入金地址的一共 3 条/);
  assert.match(r.stdout, new RegExp(`^ {2}C22DIS {2}TRC20 {2}${TB}$`, 'm'), '禁用客户也列出来');
  assert.match(r.stdout, /确认就加 --confirm/);
  assert.doesNotMatch(r.stdout, /MT5 密码是随机的/, '只补 TopUP 时不说 MT5 的事');
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers'], '不带 --confirm 不补');
  assert.deepEqual(JSON.parse(df.sim.calls()[1].split('\t')[1]), ADDR_BODY, '按 crm 库原样发');
  assert.ok(d.mysqlIn().some((q) => /^SELECT c\.customer_no, d\.chain, d\.address FROM deposit_address d JOIN customer c ON c\.id = d\.customer_id ORDER BY .*;$/.test(q)), '只读 SELECT、不按状态筛（禁用客户也在）');

  d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
  df = demoFake({ topupMissing: topupMissing(ADDR_BODY.customers), topupRestore: http(200, { retcode: '0 Done', answer: { added: ADDR_BODY.customers, skipped: 0, mismatched: [] } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 已补登记 3 条 TopUP 客户入金地址（已经有的 0 条没动）/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/topup/restore-customers'], 'MT5 齐的不补账号');
  assert.deepEqual(JSON.parse(df.sim.calls()[2].split('\t')[1]), ADDR_BODY);
  assert.ok(d.mysqlIn().every((q) => /^SELECT [^;]*;\n?$/.test(q)), '库只读：' + d.mysqlIn().join(' | '));

  // MT5 也缺：两块都补，先账号后登记
  d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 2).join('\n') + '\n', topupAddrs: ADDRS });
  df = demoFake({ missing: missingOf(8000007, 8000008), restore: http(200, { retcode: '0 Done', answer: { added: [8000007, 8000008], skipped: [] } }),
    topupMissing: topupMissing(ADDR_BODY.customers.slice(2)), topupRestore: http(200, { retcode: '0 Done', answer: { added: ADDR_BODY.customers.slice(2), skipped: 2, mismatched: [] } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /✓ 已补回 2 个账号/);
  assert.match(r.stdout, /✓ 已补登记 1 条 TopUP 客户入金地址（已经有的 2 条没动）/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/demo/restore-accounts', 'POST /sim/topup/restore-customers']);

  // 都齐 → ✓、退出 0、不补
  d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
  df = demoFake({ topupMissing: topupMissing([]) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ TopUP 模拟器里客户登记是齐的（crm 有 3 条入金地址，模拟器里都有）/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers']);

  // MT5 要补、TopUP 是齐的：只补账号，不发补登记
  d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 1).join('\n') + '\n', topupAddrs: ADDRS });
  df = demoFake({ missing: missingOf(8000007), restore: http(200, { retcode: '0 Done', answer: { added: [8000007], skipped: [] } }), topupMissing: topupMissing([]) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /✓ TopUP 模拟器里客户登记是齐的/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/demo/restore-accounts']);

  // crm 没有 MT5 账号、只有入金地址（客户取过地址还没开户）：照样补登记
  d = fakeDocker('', resolved(), { simAccounts: '', topupAddrs: ADDRS });
  df = demoFake({ topupMissing: topupMissing(ADDR_BODY.customers), topupRestore: http(200, { retcode: '0 Done', answer: { added: ADDR_BODY.customers, skipped: 0, mismatched: [] } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.match(r.stdout, /crm 里还没有 MT5 账号，不用补/);
  assert.match(r.stdout, /✓ 已补登记 3 条/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/topup/missing-customers', 'POST /sim/topup/restore-customers']);

  // 没有入金地址 → 不问 TopUP 模拟器
  d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: '' });
  df = demoFake();
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing']);
  assert.doesNotMatch(r.stdout, /TopUP/);
});

test('crm-sim-restore-topup#1 crm sim-restore 拒绝：模拟器算出的地址和 crm 库里的对不上 → 整块不补、列出来、退出 1；补的时候模拟器再核对拒了（409）→ 不补、列出来；库里的行读不懂 → 一个都不补、不问模拟器', () => {
  const bad = [{ customerId: 'C22DIS', chain: 'TRC20', address: TB, expected: TA, reason: '按模拟器的算法算出的地址和 crm 库里的不一样' }];
  for (const args of [['sim-restore'], ['sim-restore', '--confirm']]) {
    const d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
    const df = demoFake({ topupMissing: topupMissing(ADDR_BODY.customers.slice(0, 2), bad) });
    const r = demoRun(args, d, df, { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 1, args.join(' ') + '：' + r.stdout + r.stderr);
    assert.match(r.stdout, /✗ TopUP 模拟器按自己的算法算出的入金地址和 crm 库里的对不上（下面这些），TopUP 客户登记一条都不补/);
    assert.match(r.stdout, new RegExp(`^ {2}C22DIS {2}TRC20 {2}crm 库里 ${TB}，模拟器 ${TA}（按模拟器的算法算出的地址和 crm 库里的不一样）$`, 'm'));
    assert.doesNotMatch(r.stdout, /已补登记|确认就加 --confirm/);
    assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers'], `${args.join(' ')}：对得上的两条也不补`);
    assert.ok(d.mysqlIn().every((q) => /^SELECT [^;]*;\n?$/.test(q)), '库只读');
  }
  // MT5 要补、TopUP 有缺的也有对不上的：账号照补，登记一条都不补（对得上的两条也不补），退出 1
  let d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 1).join('\n') + '\n', topupAddrs: ADDRS });
  let df = demoFake({ missing: missingOf(8000007), restore: http(200, { retcode: '0 Done', answer: { added: [8000007], skipped: [] } }),
    topupMissing: topupMissing(ADDR_BODY.customers.slice(0, 2), bad) });
  let r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✓ 已补回 1 个账号/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/demo/restore-accounts']);

  // 核对时对得上、补的时候模拟器再核对拒了（这期间状态变了）→ 409、列出来、退出 1
  d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
  df = demoFake({ topupMissing: topupMissing(ADDR_BODY.customers),
    topupRestore: http(409, { retcode: '409 mismatched', message: '有入金地址和 crm 库里的对不上，一条都没补', answer: { added: [], skipped: 0, mismatched: bad } }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ TopUP 客户登记没有补（模拟器回 409）：有入金地址和 crm 库里的对不上，一条都没补/);
  assert.match(r.stdout, /^ {2}C22DIS {2}TRC20 {2}crm 库里 /m);
  assert.doesNotMatch(r.stdout, /✓ 已补登记/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/topup/restore-customers'], '拒了不重试');
  // 问不了模拟器（TopUP 没启动 409）→ 退出 1、不补
  d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: ADDRS });
  df = demoFake({ topupMissing: http(409, { retcode: '409 not running', message: 'TopUP 模拟器没启动（没配端口或 Key / 签名密钥）' }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✗ 问不了 TopUP 模拟器缺哪些客户登记（409）：TopUP 模拟器没启动/);
  assert.doesNotMatch(r.stdout, /客户登记是齐的/, '问不通时不判断齐不齐（crm-sim-restore-topup-review#2 🟡1）');
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers']);
  // crm-sim-restore-topup-review#1 🟡2：TopUP 模拟器问不通只影响 TopUP，MT5 要补的照补，最后退出 1
  d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 1).join('\n') + '\n', topupAddrs: ADDRS });
  df = demoFake({ missing: missingOf(8000007), restore: http(200, { retcode: '0 Done', answer: { added: [8000007], skipped: [] } }),
    topupMissing: http(409, { retcode: '409 not running', message: 'TopUP 模拟器没启动（没配端口或 Key / 签名密钥）' }) });
  r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 2, '不带 --confirm：MT5 照样列出、等确认：' + r.stdout);
  assert.match(r.stdout, /TopUP 客户登记这次没有补；MT5 那块照常/);
  assert.doesNotMatch(r.stdout, /客户登记是齐的/, '问不通时不判断齐不齐（crm-sim-restore-topup-review#2 🟡1）');
  assert.match(r.stdout, /模拟器里少了 crm 有的 1 个 MT5 账号/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers'], '不带 --confirm 不补');
  d = fakeDocker('', resolved(), { simAccounts: MIRROR.split('\n').slice(0, 1).join('\n') + '\n', topupAddrs: ADDRS });
  df = demoFake({ missing: missingOf(8000007), restore: http(200, { retcode: '0 Done', answer: { added: [8000007], skipped: [] } }),
    topupMissing: http(409, { retcode: '409 not running', message: 'TopUP 模拟器没启动（没配端口或 Key / 签名密钥）' }) });
  r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /✓ 已补回 1 个账号：8000007/);
  assert.doesNotMatch(r.stdout, /已补登记/);
  assert.doesNotMatch(r.stdout, /客户登记是齐的/);
  assert.deepEqual(simPaths(df.sim.calls()), ['POST /sim/demo/missing', 'POST /sim/topup/missing-customers', 'POST /sim/demo/restore-accounts'], 'MT5 照补、TopUP 不补');

  // 库里的行读不懂（多一列、链不认识、地址不像样、客户号带空格）→ 一个都不补，MT5 也不补、不问模拟器
  for (const [why, rows] of [
    ['多一列', `C11AAA\tTRC20\t${TA}\tx\n`],
    ['链不认识', `C11AAA\tDOGE\t${TA}\n`],
    ['地址不像样', 'C11AAA\tTRC20\tT-1\n'],
    ['客户号带空格', `C11 AAA\tTRC20\t${TA}\n`],
  ]) {
    d = fakeDocker('', resolved(), { simAccounts: MIRROR, topupAddrs: rows });
    df = demoFake({ missing: missingOf(8000007) });
    r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 1, `${why}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout + r.stderr, /crm 库里的入金地址有 1 行读不懂/, why);
    assert.deepEqual(df.sim.calls(), [], `${why}：不问模拟器、不补`);
  }
});

test('crm-demo-env#5 crm sim-restore 拒绝：生产机（四种判定）记"拒绝·服务器命令"、不查库不进模拟器；参数不对 → 2；非 root → 2', () => {
  const launched = demoHome();
  writeFileSync(join(launched, 'LAUNCHED'), '2026-12-25 Amos\n');
  for (const [why, home, d] of [
    ['CRM_DEPLOY=production', demoHome({ CRM_DEPLOY: 'production' }), fakeDocker('', resolved(), { simAccounts: MIRROR })],
    ['有上线标记', launched, fakeDocker('', resolved(), { simAccounts: MIRROR })],
    ['在跑的 crm-app 是 prod', demoHome(), fakeDocker('', resolved(), { appProfiles: 'prod', simAccounts: MIRROR })],
    ['compose 解析出 prod', demoHome(), fakeDocker('', PROD, { simAccounts: MIRROR })],
  ]) {
    const df = demoFake({ missing: missingOf(8000007) });
    const r = demoRun(['sim-restore', '--confirm'], d, df, { env: { CRM_HOME: home } });
    assert.equal(r.status, 1, `${why}：${r.stdout}`);
    assert.match(r.stdout, /拒绝：生产机不能用 crm sim-restore/, why);
    assert.deepEqual(df.ops.calls().map((l) => l.split('\t')[0]), ['/internal/ops/refused'], why);
    assert.deepEqual(df.sim.calls(), [], `${why}：不进模拟器`);
    assert.ok(!d.mysqlIn().some((q) => /FROM mt_account/.test(q)), `${why}：不查库`);
  }
  for (const args of [['sim-restore', '--yes'], ['sim-restore', '--confirm', 'x'], ['sim-restore', 'now']]) {
    const d = fakeDocker('', resolved(), { simAccounts: MIRROR });
    const r = demoRun(args, d, demoFake(), { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 2, `${args.join(' ')}：${r.stdout}`);
    assert.equal(d.calls(), '', '不碰容器');
  }
  const d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  const df = demoFake();
  const r = demoRun(['sim-restore'], d, df, { env: { CRM_HOME: demoHome() }, fakeSys: sys({ ruid: 1000 }) });
  assert.equal(r.status, 2, r.stdout);
  assert.match(r.stdout, /要用 root 运行/);
  assert.equal(d.calls(), '', '不碰容器');
  assert.deepEqual(df.sim.calls(), []);
});

test('crm-demo-env#5 crm demo-seed（含 --resume）：灌之前先查模拟器里的账号齐不齐，不齐 → 停下、提示先 crm sim-restore、退出 1，不要演示管理员令牌、不开始灌', () => {
  for (const args of [['demo-seed', '--operator', 'Amos', '--confirm'], ['demo-seed', '--operator', 'Amos', '--resume', '--confirm']]) {
    const d = fakeDocker('', resolved(), { simAccounts: MIRROR });
    const df = demoFake({ missing: missingOf(8000007, 8000008) });
    const r = demoRun(args, d, df, { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 1, r.stdout + r.stderr);
    assert.match(r.stdout, /✗ 没有灌：MT5 模拟器里少了 crm 有的 2 个账号（8000007 8000008；/);
    assert.match(r.stdout, /先补回来再灌：sudo crm sim-restore/);
    assert.deepEqual(df.ops.calls(), [], '不要令牌（演示管理员不重置）');
    assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]), ['POST /sim/demo/missing'], '不开始灌');
  }
  // 齐的 → 照常灌（先问一次缺哪些，再要令牌、开始灌）
  const d = fakeDocker('', resolved(), { simAccounts: MIRROR });
  const df = demoFake();
  const r = demoRun(['demo-seed', '--operator', 'Amos', '--confirm'], d, df, { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(df.sim.calls().map((l) => l.split('\t')[0]).slice(0, 2), ['POST /sim/demo/missing', 'POST /sim/demo/seed']);
});

test('crm-demo-env#1 crm sim-mails：打出最近 5 封的标题和验证码；邮箱格式不对（含 & ? / 空格）→ 2、不碰容器；生产机拒绝', () => {
  const mails = Array.from({ length: 7 }, (_, i) => ({ id: i + 1, subject: `第 ${i + 1} 封`, text: i === 6 ? '验证码 123456，10 分钟内有效' : '你好' }));
  let d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { mails } }) });
  let r = restoreRun(['sim-mails', 'anan@demo.example.test'], sys(), d, '', { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /#7 第 7 封 {2}验证码 123456/);
  assert.doesNotMatch(r.stdout, /#2 第 2 封/, '只打最近 5 封');
  assert.match(d.calls(), /^cat <&3 _ GET \/sim\/mails\?to=anan@demo\.example\.test$/m);
  for (const bad of ['anan', 'a b@x.test', 'a&to=b@x.test', 'a?x@x.test', 'a/b@x.test']) {
    d = fakeDocker();
    r = restoreRun(['sim-mails', bad], sys(), d, '', { env: { CRM_HOME: demoHome() } });
    assert.equal(r.status, 2, `${bad}：${r.stdout}`);
    assert.equal(d.calls(), '', bad);
  }
  d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { mails } }) });
  r = restoreRun(['sim-mails', 'anan@demo.example.test'], sys(), d, '', { env: { CRM_HOME: demoHome({ CRM_DEPLOY: 'production' }) } });
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stdout, /拒绝：生产机不能用 crm sim-mails/);
  assert.ok(!/_ GET \/sim\//.test(d.calls()), '不进 mt5-sim');
});

test('crm-sim-mailbox#1 crm sim-mails：也打出信里的链接（邀请链接、去掉末尾英文标点）；单号 APR-261229、链接里的 6 位数字、7 位数不算验证码', () => {
  const mails = [
    { id: 1, subject: '出金审批单 APR-261229', text: '单号 APR-261229 已提交，金额 1234567；验证码482913。' },
    { id: 2, subject: '邀请你加入 crm 后台', text: '点链接设置密码：http://127.0.0.1:8081/admin/invite#t=AbC-123_x 。另见 https://x.test/a?c=999999.' },
    { id: 3, subject: '只有单号', text: '你的申请 APR-261230 已收到' },
  ];
  const d = fakeDocker('', resolved(), { exec: http(200, { retcode: '0 Done', answer: { mails } }) });
  const r = restoreRun(['sim-mails', 'anan@demo.example.test'], sys(), d, '', { env: { CRM_HOME: demoHome() } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /#1 出金审批单 APR-261229 {2}验证码 482913\n/);
  assert.match(r.stdout, /#2 邀请你加入 crm 后台\n {6}链接 http:\/\/127\.0\.0\.1:8081\/admin\/invite#t=AbC-123_x\n {6}链接 https:\/\/x\.test\/a\?c=999999\n/);
  assert.match(r.stdout, /#3 只有单号\n/, '单号里的 6 位不算验证码');
  assert.doesNotMatch(r.stdout, /验证码 (261229|261230|999999|123456)/);
});

test('crm-demo-env#1 TopUP 模拟器密钥：测试环境 install 在模板原行生成、update 给已装好的补上（各 48 位十六进制、不打印、再跑不改）；生产机 install / update 都不加', () => {
  const home = tmp('crm-home-');
  const d = fakeDocker();
  let r = asRoot(['install'], { CRM_HOME: home, CRM_SYSTEMD_DIR: home, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stderr + r.stdout);
  let env = readFileSync(join(home, '.env'), 'utf8');
  for (const k of ['CRM_TOPUP_SIM_KEY', 'CRM_TOPUP_SIM_SECRET']) {
    const v = env.match(new RegExp(`^${k}=(.*)$`, 'm'))[1];
    assert.match(v, /^[0-9a-f]{48}$/, k);
    assert.equal(env.split('\n').filter((l) => l.startsWith(`${k}=`)).length, 1, `${k} 只一行（模板原行补上）`);
    assert.ok(!(r.stdout + r.stderr).includes(v), `${k} 不打印`);
  }
  assert.notEqual(env.match(/^CRM_TOPUP_SIM_KEY=(.*)$/m)[1], env.match(/^CRM_TOPUP_SIM_SECRET=(.*)$/m)[1]);
  // 已装好的测试服（.env 里没有这两行）：update 补上
  const up = homeWithEnv({ CRM_APP_IMAGE: '' });
  r = update(up, fakeDocker());
  assert.equal(r.status, 0, r.stderr + r.stdout);
  env = readFileSync(join(up, '.env'), 'utf8');
  const key = env.match(/^CRM_TOPUP_SIM_KEY=(.*)$/m)[1];
  assert.match(key, /^[0-9a-f]{48}$/);
  assert.match(env, /^CRM_TOPUP_SIM_SECRET=[0-9a-f]{48}$/m);
  assert.ok(!(r.stdout + r.stderr).includes(key));
  assert.match(r.stdout, /TopUP 模拟器密钥已在服务器上生成并写进 .*（CRM_TOPUP_SIM_KEY CRM_TOPUP_SIM_SECRET，不打印）/);
  assert.equal(statSync(join(up, '.env')).mode & 0o777, 0o600);
  r = update(up, fakeDocker());
  assert.equal(readFileSync(join(up, '.env'), 'utf8'), env, '再跑不改');
  assert.doesNotMatch(r.stdout, /TopUP 模拟器密钥已在服务器上生成/);
  // 生产机：install --production、update 都不加
  const ph = tmp('crm-home-');
  r = asRoot(['install', '--production'], { CRM_HOME: ph, CRM_SYSTEMD_DIR: tmp('crm-sd-'), PATH: `${fakeDocker().bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.doesNotMatch(readFileSync(join(ph, '.env'), 'utf8'), /TOPUP_SIM/);
  const pu = homeWithEnv({ CRM_DEPLOY: 'production', CRM_APP_IMAGE: '' });
  update(pu, fakeDocker());
  assert.doesNotMatch(readFileSync(join(pu, '.env'), 'utf8'), /TOPUP_SIM/);
});

test('crm-demo-env#1 TopUP 模拟器进不了生产：生产编排里没有它（没有 mt5-sim、8096、TOPUP_SIM），生产核对拒绝 TopUP 地址指向 mt5-sim；测试编排里 crm-app 默认连它', () => {
  const prod = readFileSync(join(dirname(CRM), 'compose.prod.yml'), 'utf8');
  const code = prod.split('\n').filter((l) => !/^\s*#/.test(l)).map((l) => l.replace(/\s#\s.*$/, '')).join('\n');
  assert.doesNotMatch(code, /mt5-sim|8096|TOPUP_SIM|\/sim\//, '生产编排（去掉注释）里不能出现 TopUP 模拟器');
  assert.match(prod, /CRM_TOPUP_URL: \$\{CRM_TOPUP_URL:\?/, '生产的 TopUP 地址必须由 Amos 填（没有默认值）');
  const chk = (cfg) => spawnSync('bash', ['-c', 'source "$1"; check_resolved 0 production', '_', CRM], { input: cfg, encoding: 'utf8' }).stdout.trim();
  for (const url of ['http://mt5-sim:8096', 'http://MT5-SIM:8096/api/v1']) {
    const r = chk(resolvedProd({ 'crm-app': { environment: { SPRING_PROFILES_ACTIVE: 'prod', CRM_TOPUP_URL: url } } }));
    if (url === url.toLowerCase()) assert.match(r, /指向模拟器/, url);
    else assert.notEqual(r.slice(0, 2), 'OK', `${url}：大写也不能放过（crm-app 的 ProductionGuard 不分大小写再拦一道）`);
  }
  const staging = readFileSync(join(dirname(CRM), 'compose.yml'), 'utf8');
  assert.match(staging, /CRM_TOPUP_URL: \$\{CRM_TOPUP_URL:-http:\/\/mt5-sim:8096\}/);
  assert.match(staging, /MT5_SIM_TOPUP_KEY: \$\{CRM_TOPUP_SIM_KEY:-\}/);
});

test('crm-a-batch#4 loadtest run：把 web 正在用的证书（/opt/crm/tls/fullchain.pem，公开的证书链）拷成工作目录的 web-ca.pem，正式域名和它的路径经 -e 名字交给压测容器；没有证书就不拷（run.mjs 拒绝），私钥不碰', () => {
  const { home, scripts } = loadtestHome();
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\nCRM_TOTP_KEY=TOTP-SECRET-VALUE-NOT-IN-ARGV\nCRM_DOMAIN=crm.brand.example.com\n');
  mkdirSync(join(home, 'tls'), { recursive: true });
  writeFileSync(join(home, 'tls', 'fullchain.pem'), '-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n');
  writeFileSync(join(home, 'tls', 'privkey.pem'), 'PRIVATE-KEY-NEVER-COPIED');
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--smoke'], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const runs = ltRun(d);
  assert.match(runs[0], / -e CRM_LOADTEST_DOMAIN -e CRM_LOADTEST_CA /);
  assert.doesNotMatch(d.calls(), /crm\.brand\.example\.com/, '值只经环境变量，不进命令行');
  assert.equal(readFileSync(join(home, 'loadtest', 'web-ca.pem'), 'utf8'), readFileSync(join(home, 'tls', 'fullchain.pem'), 'utf8'));
  assert.equal(statSync(join(home, 'loadtest', 'web-ca.pem')).mode & 0o777, 0o644);
  assert.deepEqual(readdirSync(join(home, 'loadtest')).filter((f) => /privkey|key/.test(f)), [], '私钥不进工作目录');
  assert.doesNotMatch(r.stdout + r.stderr, /PRIVATE-KEY/);
  // 没有证书：不拷、上一次的也删掉（run.mjs 读不到就拒绝，不退回直连 crm-app）
  rmSync(join(home, 'tls', 'fullchain.pem'));
  const r2 = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--smoke'], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.equal(existsSync(join(home, 'loadtest', 'web-ca.pem')), false);
  // seed 不经 web：不拷
  rmSync(join(home, 'loadtest'), { recursive: true, force: true });
  writeFileSync(join(home, 'tls', 'fullchain.pem'), '-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n');
  crm(['loadtest', 'seed', '--operator', 'Amos', '--scripts', scripts], loadtestSys(), d, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(existsSync(join(home, 'loadtest', 'web-ca.pem')), false);
});

// ---- crm-a-batch#1 PR-1：80 / 443 按来源地址限并发连接（iptables DOCKER-USER） ----
/**
 * 假的 iptables：DOCKER-USER 链的规则存在 dir/rules（一行一条，参数用空格连），ipt 的每次调用记在 dir/iptcalls。
 * opts.chain=false：没有 DOCKER-USER 链（-S、-L 失败）；opts.rules：一开始就有的规则行；opts.iface：public_if 认出来的网卡（null = 认不出）
 */
function fakeIpt(opts = {}) {
  const dir = tmp('crm-ipt-');
  writeFileSync(join(dir, 'rules'), (opts.rules ?? []).map((r) => r + '\n').join(''));
  if (opts.chain !== false) writeFileSync(join(dir, 'chain'), '');
  const sh = [
    `ipt() {`,
    `  echo "$*" >> '${dir}/iptcalls'`,
    `  case "$1" in`,
    `    -S) [ -f '${dir}/chain' ] || return 1; echo '-N DOCKER-USER'; sed 's/^/-A DOCKER-USER /' '${dir}/rules' ;;`,
    `    -L) [ -f '${dir}/chain' ] || return 1; echo 'Chain DOCKER-USER'; if [ "$3" = -v ]; then echo 'pkts bytes target prot opt in out source destination'; while IFS= read -r l; do case "$l" in *'--comment crm-connlimit'*) p=\${l#*--ctorigdstport }; p=\${p%% *}; echo "$(cat '${dir}/hits' 2>/dev/null || echo 0) 0 REJECT 6 -- eth9 * 0.0.0.0/0 0.0.0.0/0 ctstate NEW ctorigdstport $p #conn src/32 > 32 /* crm-connlimit */ reject-with tcp-reset" ;; *) echo "0 0 RETURN all -- * * 0.0.0.0/0 0.0.0.0/0" ;; esac; done < '${dir}/rules'; return 0; fi; echo 'num target prot opt source destination'; n=0; while IFS= read -r l; do n=$((n + 1)); case "$l" in *'--comment crm-connlimit'*) echo "$n REJECT tcp -- 0.0.0.0/0 0.0.0.0/0 /* crm-connlimit */ ctorigdstport x" ;; *) echo "$n RETURN all -- 0.0.0.0/0 0.0.0.0/0" ;; esac; done < '${dir}/rules' ;;`,
    `    -C) shift 2; grep -Fxq -- "$*" '${dir}/rules' ;;`,
    `    -I) [ -f '${dir}/chain' ] || return 1; shift 2; { echo "$*"; cat '${dir}/rules'; } > '${dir}/r.tmp'; mv '${dir}/r.tmp' '${dir}/rules' ;;`,
    `    -D) sed -i "$3d" '${dir}/rules' ;;`,
    `    *) return 1 ;;`,
    `  esac`,
    `}`,
    opts.iface === null ? `public_if() { :; }` : `public_if() { echo '${opts.iface ?? 'eth9'}'; }`,
  ].join('\n');
  return {
    sh: sh + '\n',
    rules: () => readFileSync(join(dir, 'rules'), 'utf8').split('\n').filter(Boolean),
    calls: () => (existsSync(join(dir, 'iptcalls')) ? readFileSync(join(dir, 'iptcalls'), 'utf8') : ''),
    clearCalls: () => writeFileSync(join(dir, 'iptcalls'), ''),
    setHits: (n) => writeFileSync(join(dir, 'hits'), String(n)),
  };
}
const CL = (iface, port, max) => `-i ${iface} -p tcp -m conntrack --ctstate NEW --ctorigdstport ${port} -m connlimit --connlimit-above ${max} --connlimit-mask 32 -m comment --comment crm-connlimit -j REJECT --reject-with tcp-reset`;
const IPT_OTHER = '-s 203.0.113.9/32 -j DROP';

test('crm-a-batch#1 crm connlimit apply：从公网网卡进来的 80 / 443 各一条"每个来源地址最多 32 个"插在最前；再跑一次不动；改上限 / 网卡后换成新的；别人的规则不碰', () => {
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n');
  const d = fakeDocker();
  const ipt = fakeIpt({ rules: [IPT_OTHER] });
  const r = b8(['connlimit', 'apply'], { d, home, extra: ipt.sh });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(ipt.rules(), [CL('eth9', 443, 32), CL('eth9', 80, 32), IPT_OTHER]);
  assert.match(r.stdout, /同一个来源地址同时最多 32 个连接/);
  // 再跑一次：只查（-S、-C、-L），不增不删
  ipt.clearCalls();
  const r2 = b8(['connlimit', 'apply'], { d, home, extra: ipt.sh });
  assert.equal(r2.status, 0, r2.stdout);
  assert.doesNotMatch(ipt.calls(), /^-[ID] /m);
  assert.deepEqual(ipt.rules(), [CL('eth9', 443, 32), CL('eth9', 80, 32), IPT_OTHER]);
  // 上限改成 64、网卡写死 ens5：旧的两条删掉、按新的装；别人的那条还在
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\nCRM_CONN_PER_IP=64\nCRM_PUBLIC_IF=ens5\n');
  const r3 = b8(['connlimit', 'apply'], { d, home, extra: ipt.sh });
  assert.equal(r3.status, 0, r3.stdout);
  assert.deepEqual(ipt.rules(), [CL('ens5', 443, 64), CL('ens5', 80, 64), IPT_OTHER]);
  // status：对得上 → 0；remove 只删 crm 的
  assert.equal(b8(['connlimit', 'status'], { d, home, extra: ipt.sh }).status, 0);
  const rm = b8(['connlimit', 'remove'], { d, home, extra: ipt.sh });
  assert.equal(rm.status, 0, rm.stdout);
  assert.deepEqual(ipt.rules(), [IPT_OTHER]);
  ipt.clearCalls();
  const st = b8(['connlimit', 'status'], { d, home, extra: ipt.sh });
  assert.equal(st.status, 1);
  assert.doesNotMatch(ipt.calls(), /^-[ID] /m, 'status 只读、不补装');
  assert.match(st.stdout, /连接上限不在/);
  assert.equal(d.calls(), '', '不碰容器');
});

test('crm-a-batch#1 crm connlimit 拒绝（不猜、不动规则）：上限不是 8～4096 的整数、认不出网卡、网卡名带怪字符、没有 DOCKER-USER 链 → 1；多出一条 crm 的规则也算不对、重装；不是 root、参数不对 → 2', () => {
  const d = fakeDocker();
  for (const [env, iface, want] of [
    ['CRM_CONN_PER_IP=abc\n', 'eth9', /8～4096 的整数（现在是 abc）/],
    ['CRM_CONN_PER_IP=4\n', 'eth9', /现在是 4/],
    ['CRM_CONN_PER_IP=5000\n', 'eth9', /现在是 5000/],
    ['CRM_CONN_PER_IP=32 -j ACCEPT\n', 'eth9', /整数/],
    ['', null, /认不出公网网卡（空）/],
    ['CRM_PUBLIC_IF=eth0 -j ACCEPT\n', 'eth9', /认不出公网网卡/],
  ]) {
    const home = tmp('crm-home-');
    writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n' + env);
    const ipt = fakeIpt({ iface });
    const r = b8(['connlimit', 'apply'], { d, home, extra: ipt.sh });
    assert.equal(r.status, 1, env + r.stdout);
    assert.doesNotMatch(ipt.calls(), /^-[ID] /m, env);
    assert.match(r.stdout, want);
    assert.deepEqual(ipt.rules(), [], env);
  }
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n');
  const nochain = fakeIpt({ chain: false });
  const r = b8(['connlimit', 'apply'], { d, home, extra: nochain.sh });
  assert.equal(r.status, 1);
  assert.doesNotMatch(nochain.calls(), /^-[ID] /m);
  assert.match(r.stdout, /没有 DOCKER-USER 链/);
  // 多了一条 crm 的（例如以前装过 8080）：不算"对"，删掉 crm 的全部再按配置装
  const extra = fakeIpt({ rules: [CL('eth9', 443, 32), CL('eth9', 80, 32), CL('eth9', 8080, 32)] });
  assert.equal(b8(['connlimit', 'status'], { d, home, extra: extra.sh }).status, 1);
  assert.doesNotMatch(extra.calls(), /^-[ID] /m, 'status 只读');
  assert.equal(b8(['connlimit', 'apply'], { d, home, extra: extra.sh }).status, 0);
  assert.deepEqual(extra.rules(), [CL('eth9', 443, 32), CL('eth9', 80, 32)]);
  const ipt = fakeIpt();
  assert.equal(b8(['connlimit', 'apply'], { fake: sys({ ruid: 1000 }), d, home, extra: ipt.sh }).status, 2);
  assert.equal(ipt.calls(), '', '不是 root：一条 iptables 都没调');
  assert.equal(b8(['connlimit'], { d, home, extra: ipt.sh }).status, 2);
  assert.equal(ipt.calls(), '', '没给子命令：一条 iptables 都没调');
  assert.equal(b8(['connlimit', 'apply', 'x'], { d, home, extra: ipt.sh }).status, 2);
  assert.equal(ipt.calls(), '', '多给参数：一条 iptables 都没调');
});

test('crm-a-batch#1 install --production 写 crm-connlimit.service（docker.service 之后、跟着 docker 重来，ExecStart = crm connlimit apply、ExecStop = remove）；测试环境不写', () => {
  const home = tmp('crm-home-');
  const sd = tmp('crm-sd-');
  const d = fakeDocker();
  const r = asRoot(['install', '--production'], { CRM_HOME: home, CRM_SYSTEMD_DIR: sd, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const unit = readFileSync(join(sd, 'crm-connlimit.service'), 'utf8');
  for (const l of ['After=docker.service', 'Requires=docker.service', 'PartOf=docker.service', 'Type=oneshot', 'RemainAfterExit=yes', `ExecStart=${home}/crm connlimit apply`, `ExecStop=${home}/crm connlimit remove`, 'WantedBy=docker.service']) {
    assert.ok(unit.split('\n').includes(l), `少了 ${l}`);
  }
  const home2 = tmp('crm-home-');
  const sd2 = tmp('crm-sd-');
  const r2 = asRoot(['install'], { CRM_HOME: home2, CRM_SYSTEMD_DIR: sd2, PATH: `${d.bin}:${process.env.PATH}` });
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.equal(existsSync(join(sd2, 'crm-connlimit.service')), false, '测试环境不装连接上限（测试服别的项目也用 80 / 443）');
});

test('crm-a-batch#1 crm update（生产机）：连接上限规则不在 → 补上并记一条 config 告警进 .ops-queue；在 → 不告警、不动；测试环境不管', () => {
  const ups = (home, ipt) =>
    b8(['update'], { d: fakeDocker(''), home, extra: ipt.sh + `connlimit_live() { return 0; }; other_projects() { echo trading-app-1; };` });
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n');
  const ipt = fakeIpt();
  const r = ups(home, ipt);
  assert.deepEqual(ipt.rules(), [CL('eth9', 443, 32), CL('eth9', 80, 32)], r.stdout + r.stderr);
  const q = readFileSync(join(home, '.ops-queue'), 'utf8');
  assert.match(q, /"kind": "connlimit"/);
  assert.match(q, /连接上限规则不在或被改过（每个来源地址 32 个），已按配置重新装上/);
  rmSync(join(home, '.ops-queue'));
  ipt.clearCalls();
  ups(home, ipt);
  assert.doesNotMatch(ipt.calls(), /^-[ID] /m, '规则在：不增不删');
  assert.doesNotMatch(existsSync(join(home, '.ops-queue')) ? readFileSync(join(home, '.ops-queue'), 'utf8') : '', /连接上限/);
  // 补装失败（没有链）：告警写"补装失败"
  const broken = fakeIpt({ chain: false });
  ups(home, broken);
  assert.match(readFileSync(join(home, '.ops-queue'), 'utf8'), /连接上限规则不在，补装失败：没有 DOCKER-USER 链/);
  // #288 审查 🟡2：单独一类 connlimit，不占 config 那一条（队列按"同一类同一小时只留一条"去重）
  const kinds = readFileSync(join(home, '.ops-queue'), 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l).body.alerts?.[0]?.kind);
  assert.ok(kinds.includes('connlimit') && !kinds.includes('config'), kinds.join(','));
  // 测试环境：一条 iptables 都不调
  const th = tmp('crm-home-');
  writeFileSync(join(th, '.env'), '');
  const t = fakeIpt();
  ups(th, t);
  assert.equal(t.calls(), '');
});

test('crm-a-batch#1 crm harden-check 列出连接上限：规则对得上 ✓；不在 → 提醒（算一条）；不是 /opt/crm 的机器 → 不查、不调 iptables', () => {
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { :; };`;
  const d = fakeDocker();
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\n');
  const on = fakeIpt({ rules: [CL('eth9', 443, 32), CL('eth9', 80, 32)] });
  const r = b8(['harden-check'], { d, home, extra: good + on.sh + 'connlimit_live() { return 0; };' });
  assert.match(r.stdout, /✓ 连接上限在：挂在网卡 eth9 上（自动认的），从它进来的 80 \/ 443，同一个来源地址同时最多 32 个；被挡过：443 端口 0 次、80 端口 0 次/, r.stdout);
  assert.match(r.stdout, /加固检查：全部通过/);
  assert.doesNotMatch(on.calls(), /^-[ID] /m, 'harden-check 只读');
  const off = fakeIpt();
  const r2 = b8(['harden-check'], { d, home, extra: good + off.sh + 'connlimit_live() { return 0; };' });
  assert.match(r2.stdout, /提醒：连接上限不在或和配置不一样（应是 eth9、每个地址 32 个）：执行 sudo \S+ connlimit apply/);
  assert.match(r2.stdout, /加固检查：1 条提醒/);
  assert.deepEqual(off.rules(), [], 'harden-check 不补装');
  const no = fakeIpt();
  const r3 = b8(['harden-check'], { d, home, extra: good + no.sh });
  assert.match(r3.stdout, /不是装在 \/opt\/crm 的机器：不查连接上限/);
  assert.equal(no.calls(), '');
});

test('crm-a-batch#1#2（#288 审查）crm connlimit status 打印挂在哪块网卡（自动认 / .env 写死）和每条规则挡过几次；告警和 config 分开；前面有代理（CRM_REAL_IP_FROM 有值）不装、已装的撤掉并告警一次', () => {
  const d = fakeDocker();
  const home = tmp('crm-home-');
  writeFileSync(join(home, '.env'), 'CRM_DEPLOY=production\nCRM_PUBLIC_IF=ens5\n');
  const ipt = fakeIpt({ rules: [CL('ens5', 443, 32), CL('ens5', 80, 32)] });
  ipt.setHits(17);
  const st = b8(['connlimit', 'status'], { d, home, extra: ipt.sh });
  assert.equal(st.status, 0, st.stdout);
  assert.match(st.stdout, /挂在网卡 ens5 上（\.env 的 CRM_PUBLIC_IF）/);
  assert.match(st.stdout, /被挡过：443 端口 17 次、80 端口 17 次（计数从规则装上或 Docker 重启起算）/);
  assert.doesNotMatch(ipt.calls(), /^-[ID] /m, 'status 只读');
  // 前面有代理：apply 拒绝（不装），status 说原因
  const ph = tmp('crm-home-');
  writeFileSync(join(ph, '.env'), 'CRM_DEPLOY=production\nCRM_REAL_IP_FROM=173.245.48.0/20\n');
  const pi = fakeIpt();
  const ap = b8(['connlimit', 'apply'], { d, home: ph, extra: pi.sh });
  assert.equal(ap.status, 1, ap.stdout);
  assert.deepEqual(pi.rules(), [], '前面有代理：不装');
  assert.match(ap.stdout, /前面有代理（\.env 的 CRM_REAL_IP_FROM 有值）/);
  // update（生产机）：有代理时以前装过的规则撤掉、告警一次（connlimit 类）；没有规则就什么都不做、不告警
  const old = fakeIpt({ rules: [CL('eth9', 443, 32), CL('eth9', 80, 32), IPT_OTHER] });
  const up = (ipt2) => b8(['update'], { d: fakeDocker(''), home: ph, extra: ipt2.sh + 'connlimit_live() { return 0; }; other_projects() { echo trading-app-1; };' });
  up(old);
  assert.deepEqual(old.rules(), [IPT_OTHER], '只撤 crm 的');
  const q = readFileSync(join(ph, '.ops-queue'), 'utf8');
  assert.match(q, /"kind": "connlimit"/);
  assert.match(q, /前面有代理（\.env 的 CRM_REAL_IP_FROM 有值），已撤掉/);
  rmSync(join(ph, '.ops-queue'));
  old.clearCalls();
  up(old);
  assert.doesNotMatch(old.calls(), /^-[ID] /m);
  assert.doesNotMatch(existsSync(join(ph, '.ops-queue')) ? readFileSync(join(ph, '.ops-queue'), 'utf8') : '', /连接上限|代理/, '撤过以后不再告警');
  // harden-check：有代理是按设计不装，不算提醒
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { :; };`;
  const hc = b8(['harden-check'], { d, home: ph, extra: good + pi.sh + 'connlimit_live() { return 0; };' });
  assert.match(hc.stdout, /前面有代理，CRM_REAL_IP_FROM 有值：按设计不装连接上限/);
  assert.match(hc.stdout, /加固检查：全部通过/);
  // deploy/crm 用到的告警类别都在 crm-app 的 ALERT_KINDS 里（不认识的类别回 400，会卡住队列）
  const java = readFileSync(join(dirname(CRM), '..', 'crm-app', 'src', 'main', 'java', 'app', 'crm', 'admin', 'auth', 'DeployOpsController.java'), 'utf8');
  const allowed = new Set([...(/ALERT_KINDS = Set\.of\(([^)]*)\)/.exec(java)[1]).matchAll(/"([^"]+)"/g)].map((m) => m[1]));
  const used = new Set([...readFileSync(CRM, 'utf8').matchAll(/alert_mail ([a-z-]+) /g)].map((m) => m[1]).filter((k) => k !== 'kind'));
  for (const k of used) assert.ok(allowed.has(k), `deploy/crm 用了告警类别 ${k}，crm-app 的 ALERT_KINDS 不认`);
  assert.ok(used.has('connlimit'));
});

test('crm-a-batch#1#2（Amos 2026-12-31 定：所有国家都能注册，由审核人员人工过滤）crm setup 的不接受国家：明确写 NONE（大小写都行）可以；留空、小写国家码、和国家混写不行', () => {
  const ok = (v) => spawnSync('bash', ['-c', 'source "$1"; setup_valid countries "$2"', '_', CRM, v]).status === 0;
  // #288 复审 🟢1：小写 none、None 也认（crm-app 不分大小写）
  for (const v of ['NONE', 'none', 'None', 'US', 'US,KP,IR']) assert.ok(ok(v), v);
  for (const v of ['', 'NONE,US', 'US,NONE', 'none,US', ' NONE', 'us']) assert.ok(!ok(v), `[${v}]`);
  const src = readFileSync(CRM, 'utf8');
  assert.match(src, /"CRM_EXCLUDED_COUNTRIES\|[^"]*所有国家都接受就写 NONE[^"]*不能留空[^"]*\|countries"/);
  // 生产编排照旧防"忘了填"：留空 compose 就起不来
  assert.match(readFileSync(join(dirname(CRM), 'compose.prod.yml'), 'utf8'), /CRM_EXCLUDED_COUNTRIES: \$\{CRM_EXCLUDED_COUNTRIES:\?/);
});

// ---- crm-a-batch#1 PR-2：crm-app 起不来时告警直发、setup 记审计、web 被杀的告警进队列 ----
/** 假的 curl（bash 函数，盖过 PATH 里的）：参数一行一个写进 dir/args，标准输入（-K - 的配置）写进 dir/cfg，-T 的信件复制成 dir/mail；退出码取 dir/rc（没有 = 0） */
function fakeCurl() {
  const dir = tmp('crm-curl-');
  const sh = `curl() { local a prev=""; : > '${dir}/args'; for a in "$@"; do printf '%s\\n' "$a" >> '${dir}/args'; [ "$prev" = -T ] && cp "$a" '${dir}/mail'; prev=$a; done; cat > '${dir}/cfg'; echo x >> '${dir}/n'; return "$(cat '${dir}/rc' 2>/dev/null || echo 0)"; }\n`;
  const rd = (f) => (existsSync(join(dir, f)) ? readFileSync(join(dir, f), 'utf8') : '');
  return { sh, args: () => rd('args').split('\n').filter(Boolean), cfg: () => rd('cfg'), mail: () => rd('mail'), n: () => rd('n').split('\n').filter(Boolean).length, fail: () => writeFileSync(join(dir, 'rc'), '7') };
}
const isoAgo = (min) => new Date(Date.now() - min * 60000).toISOString().slice(0, 19);
const qAlert = (kind, detail, min) => JSON.stringify({ path: '/internal/ops/deploy-alerts', body: { alerts: [{ kind, detail, atUtc: isoAgo(min) }] } });
const qAudit = (min) => JSON.stringify({ path: '/internal/ops/server-audit', body: { command: 'rollback', operator: 'Amos', detail: 'x', atUtc: isoAgo(min), identity: {} } });

test('crm-a-batch#1 PR-2 告警直发：生产机队列里有告警超过 10 分钟没报进 crm-app → 用 .env 的发信配置直接发一封汇总（密码只走标准输入）；1 小时内不再发；队列不动', () => {
  const home = prodHome();
  writeFileSync(join(home, '.paused'), 'rollback\n'); // 暂停中也要看（crm-app 多半没在跑）
  const queue = [qAlert('health', '换镜像后（mt-gateway crm-app web）健康检查没通过：等满上限 240 秒', 25), qAudit(20), qAlert('memory', '不启动：可用内存 500 MB', 11)].join('\n') + '\n';
  writeFileSync(join(home, '.ops-queue'), queue);
  const c = fakeCurl();
  const d = fakeDocker();
  const r = b8(['update'], { d, home, extra: c.sh });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(c.n(), 1, r.stdout);
  const args = c.args();
  for (const a of ['--ssl-reqd', '--url', 'smtps://smtp.resend.com:465', '--mail-from', 'noreply@brand.example.com', '--mail-rcpt', 'amos@brand.example.com', '-T', '-K', '-']) assert.ok(args.includes(a), `少了参数 ${a}：${args.join(' ')}`);
  assert.ok(!args.join(' ').includes('re_FAKEresendKEYonlytest90'), '密码不许进命令行');
  assert.equal(c.cfg(), 'user = "resend:re_FAKEresendKEYonlytest90"\n');
  const mail = c.mail();
  assert.match(mail, /^Subject: .*=\?utf-8\?b\?/m, '标题按 RFC 2047 编码');
  assert.match(mail, /^Content-Transfer-Encoding: base64$/m);
  assert.match(mail, /^To: amos@brand\.example\.com$/m);
  const body = Buffer.from(mail.split(/\r?\n\r?\n/).slice(1).join('\n').replace(/\s/g, ''), 'base64').toString('utf8');
  assert.match(body, /\[health\]  换镜像后（mt-gateway crm-app web）健康检查没通过/);
  assert.match(body, /\[memory\]  不启动：可用内存 500 MB/);
  assert.ok(body.indexOf('[health]') < body.indexOf('[memory]'), '按时间先后');
  assert.match(body, /另有 1 条服务器命令审计也在排队/);
  assert.ok(!mail.includes('re_FAKEresendKEYonlytest90'), '信里没有密码');
  assert.match(r.stdout, /已绕过 crm-app 直接发邮件给 SECURITY_ALERT_EMAILS/);
  assert.doesNotMatch(r.stdout + r.stderr, /re_FAKEresendKEYonlytest90/);
  assert.equal(readFileSync(join(home, '.ops-queue'), 'utf8'), queue, '队列不动，crm-app 起来后照常报');
  assert.match(readFileSync(join(home, '.direct-mail'), 'utf8'), /^\d+ ok\n$/);
  assert.deepEqual(readdirSync(home).filter((f) => f.startsWith('.direct-mail.')), [], '临时信件删掉了');
  assert.equal(d.calls(), '', '不碰容器');
  // 1 小时内再跑：不再发
  b8(['update'], { d, home, extra: c.sh });
  assert.equal(c.n(), 1, '1 小时内只发一封');
  // 过了 1 小时：再发
  writeFileSync(join(home, '.direct-mail'), `${Math.floor(Date.now() / 1000) - 3601} ok\n`);
  b8(['update'], { d, home, extra: c.sh });
  assert.equal(c.n(), 2);
});

test('crm-a-batch#1 PR-2 告警直发不发的情况：最旧的告警不到 10 分钟、队列里只有审计、测试环境；配置不全 → 只记系统日志、不调 curl、10 分钟后再试；发失败 → 10 分钟后再试；密码里的引号和反斜杠转义对', () => {
  const run = (home, c) => b8(['update'], { d: fakeDocker(), home, extra: c.sh });
  const paused = (values) => { const h = prodHome(values); writeFileSync(join(h, '.paused'), 'x\n'); return h; };
  // 不到 10 分钟
  let home = paused();
  writeFileSync(join(home, '.ops-queue'), qAlert('health', 'x', 9) + '\n');
  let c = fakeCurl();
  run(home, c);
  assert.equal(c.n(), 0);
  assert.equal(existsSync(join(home, '.direct-mail')), false);
  // 只有审计（不是告警）
  home = paused();
  writeFileSync(join(home, '.ops-queue'), qAudit(60) + '\n');
  run(home, c);
  assert.equal(c.n(), 0);
  // 测试环境：不发（同 alert_mail）
  home = homeWithEnv({ SECURITY_ALERT_EMAILS: 'amos@brand.example.com', CRM_MAIL_FROM: 'noreply@brand.example.com', CRM_SMTP_PASSWORD: 'k' });
  writeFileSync(join(home, '.paused'), 'x\n');
  writeFileSync(join(home, '.ops-queue'), qAlert('health', 'x', 60) + '\n');
  run(home, c);
  assert.equal(c.n(), 0);
  // 配置不全：发不了，记系统日志；马上再跑不重复告警
  for (const [values, want] of [
    [{ CRM_SMTP_PASSWORD: '' }, /发不了：CRM_SMTP_PASSWORD 没填/],
    [{ CRM_MAIL_FROM: '' }, /发不了：CRM_MAIL_FROM 没填或不是邮箱/],
    [{ SECURITY_ALERT_EMAILS: 'x@crm.example.test' }, /发不了：SECURITY_ALERT_EMAILS 没填或是假地址/],
    [{ CRM_SMTP_HOST: 'smtp.x;rm -rf /' }, /发不了：CRM_SMTP_HOST \/ CRM_SMTP_PORT 不对/],
  ]) {
    home = paused(values);
    writeFileSync(join(home, '.ops-queue'), qAlert('health', 'x', 60) + '\n');
    c = fakeCurl();
    const r = run(home, c);
    assert.match(r.stdout, want, JSON.stringify(values));
    assert.equal(c.n(), 0);
    assert.match(readFileSync(join(home, '.direct-mail'), 'utf8'), /^\d+ fail\n$/);
    assert.doesNotMatch(run(home, c).stdout, /发不了/, '10 分钟内不重复');
  }
  // 发失败（curl 退出码不为 0）：告警、记 fail；过 10 分钟再试
  home = paused({ CRM_SMTP_PASSWORD: 'a"b\\c', CRM_SMTP_PORT: '587' });
  writeFileSync(join(home, '.ops-queue'), qAlert('health', 'x', 60) + '\n');
  c = fakeCurl();
  c.fail();
  const r = run(home, c);
  assert.equal(c.n(), 1);
  assert.ok(c.args().includes('smtp://smtp.resend.com:587'), '不是 465 就用 smtp:// + --ssl-reqd（STARTTLS）');
  assert.ok(c.args().includes('--ssl-reqd'));
  assert.equal(c.cfg(), 'user = "resend:a\\"b\\\\c"\n', 'curl 配置文件里的双引号、反斜杠转义');
  assert.match(r.stdout, /直接发邮件也失败了（smtp:\/\/smtp\.resend\.com:587，curl 退出码 7，10 分钟后再试）/, 'crm-a-batch#1#5（#289 审查 🟢1）：带上 curl 退出码');
  run(home, c);
  assert.equal(c.n(), 1, '10 分钟内不重试');
  writeFileSync(join(home, '.direct-mail'), `${Math.floor(Date.now() / 1000) - 601} fail\n`);
  run(home, c);
  assert.equal(c.n(), 2, '过了 10 分钟再试');
});

/** crm-a-batch#1#5：source deploy/crm，换掉 ops_call（按接口路径回 codes 里的状态码，没写的回 200；调用的路径一行一个记进 calls），跑 ops_flush */
function flushWith(home, codes = {}, pre = '') {
  const calls = join(tmp('crm-flush-'), 'calls');
  const stub = `ops_call() { cat >/dev/null; echo "$1" >> '${calls}'; case "$1" in ${Object.entries(codes).map(([p, c]) => `'${p}') printf 'HTTP/1.1 ${c} \\r\\n\\r\\n{"code":"BAD_COMMAND","message":"不认识的服务器命令"}' ;;`).join(' ')} *) printf 'HTTP/1.1 200 \\r\\n\\r\\n{}' ;; esac; }`;
  const r = spawnSync('bash', ['-c', `source "$1"; set +e; ${pre} ${stub}; ops_flush`, '_', CRM], { env: { ...process.env, CRM_HOME: home }, encoding: 'utf8' });
  return { ...r, calls: existsSync(calls) ? readFileSync(calls, 'utf8').split('\n').filter(Boolean) : [] };
}
const qSetup = () => JSON.stringify({ path: '/internal/ops/server-audit', body: { command: 'setup', operator: 'Amos', detail: '改了 CRM_SMTP_PASSWORD', atUtc: isoAgo(30), identity: {} } });

test('crm-a-batch#1#5（#289 审查 🟡1）ops_flush：某一行 crm-app 回 400（旧版不认 setup 审计）→ 挪进 .ops-queue.rejected 留原文、后面的照常报、记一条 config 告警；回别的（404、没响应）照旧停下全留着', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const a1 = qAlert('health', '甲', 40), a2 = qAlert('memory', '乙', 20), au = qSetup();
  writeFileSync(q, [a1, au, a2].join('\n') + '\n');
  let r = flushWith(home, { '/internal/ops/server-audit': 400 });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(r.calls, ['/internal/ops/deploy-alerts', '/internal/ops/server-audit', '/internal/ops/deploy-alerts'], '400 那行后面的告警也报了');
  assert.equal(readFileSync(q + '.rejected', 'utf8'), au + '\n', '原文留底');
  assert.equal(statSync(q + '.rejected').mode & 0o777, 0o600);
  const left = readFileSync(q, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
  assert.equal(left.length, 1, '队列里只剩新记的那条告警');
  assert.equal(left[0].body.alerts[0].kind, 'config', 'config 所有版本的 crm-app 都认');
  assert.match(left[0].body.alerts[0].detail, /有 1 条告警 \/ 审计 crm-app 不收（回 400：不认识的服务器命令/);
  assert.match(r.stdout, /告警：有 1 条告警 \/ 审计 crm-app 不收/);
  // 下一分钟：config 告警报进去，队列清空；不重复挪
  r = flushWith(home, { '/internal/ops/server-audit': 400 });
  assert.deepEqual(r.calls, ['/internal/ops/deploy-alerts']);
  assert.equal(existsSync(q), false);
  assert.equal(readFileSync(q + '.rejected', 'utf8'), au + '\n');
  // 400 之后有一行回 500：从那行起停下、全留着（含新记的 config 告警）
  writeFileSync(q, [a1, au, a2].join('\n') + '\n');
  r = flushWith(home, { '/internal/ops/server-audit': 400, '/internal/ops/deploy-alerts': 500 });
  assert.deepEqual(r.calls, ['/internal/ops/deploy-alerts'], '第一行就 500：停下，不往下报');
  assert.equal(readFileSync(q, 'utf8'), [a1, au, a2].join('\n') + '\n', '原样留着');
  assert.match(r.stdout, /还有 3 条告警 \/ 审计没报进 crm-app（回 500）/);
  // 404（回滚到更旧的、没有这个接口的版本）不是 400：照旧停下
  writeFileSync(q, [au, a1].join('\n') + '\n');
  r = flushWith(home, { '/internal/ops/server-audit': 404 });
  assert.deepEqual(r.calls, ['/internal/ops/server-audit']);
  assert.equal(readFileSync(q, 'utf8'), [au, a1].join('\n') + '\n');
  assert.equal(readFileSync(q + '.rejected', 'utf8'), au + '\n', '没多挪');
  // .ops-queue.rejected 只留最近 OPS_REJECTED_MAX 行
  writeFileSync(q + '.rejected', ['r1', 'r2', 'r3', 'r4'].join('\n') + '\n');
  writeFileSync(q, au + '\n');
  flushWith(home, { '/internal/ops/server-audit': 400 }, 'OPS_REJECTED_MAX=3;');
  assert.equal(readFileSync(q + '.rejected', 'utf8'), ['r3', 'r4', au].join('\n') + '\n');
  // 测试环境：一样挪走、往下报，告警只打印不进队列
  const sh = homeWithEnv({});
  writeFileSync(join(sh, '.ops-queue'), [au, a1].join('\n') + '\n');
  r = flushWith(sh, { '/internal/ops/server-audit': 400 });
  assert.deepEqual(r.calls, ['/internal/ops/server-audit', '/internal/ops/deploy-alerts']);
  assert.equal(existsSync(join(sh, '.ops-queue')), false);
  assert.match(r.stdout, /告警：有 1 条告警 \/ 审计 crm-app 不收/);
});

/** crm-a-batch#1#7：跑一段 bash（source deploy/crm、换掉 ops_call：每次等 delay 秒、回 200，调用的路径和请求体一行一个记进 calls） */
function raceWith(home, script, delay = 0.3) {
  const calls = join(tmp('crm-race-'), 'calls');
  const stub = `ops_call() { cat >/dev/null; printf '%s %s\\n' "$1" "$2" >> '${calls}'; sleep ${delay}; printf 'HTTP/1.1 200 \\r\\n\\r\\n{}'; };`;
  const r = spawnSync('bash', ['-c', `source "$1"; set +e; ${stub} ${script}`, '_', CRM], { env: { ...process.env, CRM_HOME: home }, encoding: 'utf8', timeout: 60000 });
  return { ...r, calls: existsSync(calls) ? readFileSync(calls, 'utf8').split('\n').filter(Boolean) : [] };
}

test('crm-a-batch#1#7（#300 审查 🔴1）上报过程中另一个进程加一行审计：报完还在队列里（#163 🟡7"审计一行不丢"）；没有残留的临时文件', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const five = [1, 2, 3, 4, 5].map((i) => qAlert('health', `第${i}条`, 30 + i));
  writeFileSync(q, five.join('\n') + '\n');
  const late = JSON.stringify({ command: 'rollback', operator: 'Amos', detail: '上报中途加的', atUtc: isoAgo(0), identity: {} });
  // 5 条每条 0.3 秒；0.5 秒后另一个进程（后台子 shell）记一条审计
  const r = raceWith(home, `( sleep 0.5; ops_queue_add /internal/ops/server-audit '${late}' ) & ops_flush; wait`);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.doesNotMatch(r.stdout + r.stderr, /No such file|没记进/);
  assert.equal(r.calls.filter((c) => c.startsWith('/internal/ops/deploy-alerts')).length, 5, '5 条告警都报了');
  const left = readFileSync(q, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
  assert.equal(left.length, 1, '中途加的那条审计还在');
  assert.equal(left[0].path, '/internal/ops/server-audit');
  assert.equal(left[0].body.detail, '上报中途加的');
  assert.equal(statSync(q).mode & 0o777, 0o600);
  assert.deepEqual(readdirSync(home).filter((f) => /^\.ops-(queue\..+\.tmp|flush\.[A-Za-z0-9]{6})$/.test(f) || f === '.ops-queue.tmp'), [], '临时文件都删了');
  // 下一轮报掉
  const r2 = raceWith(home, 'ops_flush', 0);
  assert.deepEqual(r2.calls.map((c) => c.split(' ')[0]), ['/internal/ops/server-audit']);
  assert.equal(existsSync(q), false);
});

test('crm-a-batch#1#7（#300 审查 🔴1）两个 ops_flush 同时跑：每行只报一次、一行不丢，后来的那个跳过；上报中途按上限挤掉的告警照挤掉、不会被写回来', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const lines = [qAudit(40), qAlert('health', '甲', 35), qAudit(30), qAlert('memory', '乙', 25)];
  writeFileSync(q, lines.join('\n') + '\n');
  const r = raceWith(home, 'ops_flush & ( sleep 0.2; ops_flush ); wait');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(r.calls.length, 4, `每行只报一次：${r.calls.join(' | ')}`);
  assert.equal(new Set(r.calls).size, 4);
  assert.match(r.stdout, /另一个 crm 正在把告警报进 crm-app，这次跳过/);
  assert.equal(existsSync(q), false, '都报完了');
  // 上报中途队列到了上限、ops_queue_add 挤掉了最旧的告警（快照里有、报过了）：收尾按当时的队列减，不会把它写回来，也不丢新加的
  writeFileSync(q, [qAlert('health', '旧告警', 50), qAudit(45)].join('\n') + '\n');
  const add = JSON.stringify({ alerts: [{ kind: 'backup', detail: '新告警', atUtc: isoAgo(0) }] });
  const r2 = raceWith(home, `( sleep 0.2; OPS_QUEUE_MAX=2 ops_queue_add /internal/ops/deploy-alerts '${add}' ) & ops_flush; wait`);
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  const left = readFileSync(q, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
  assert.deepEqual(left.map((o) => o.body.alerts?.[0]?.detail ?? o.body.command), ['新告警']);
});

test('crm-a-batch#1#7 队列锁：20 个进程同时记审计、同时还在上报——每条审计不是报进去了就是还在队列里，恰好一次', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  writeFileSync(q, [qAlert('health', '甲', 30), qAudit(20)].join('\n') + '\n');
  const adds = Array.from({ length: 20 }, (_, i) => `ops_queue_add /internal/ops/server-audit '${JSON.stringify({ command: 'rollback', operator: 'Amos', detail: `并发${i}`, atUtc: isoAgo(0), identity: {} })}' &`).join(' ');
  const r = raceWith(home, `${adds} ops_flush; wait; ops_flush; wait`, 0.05);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const queued = existsSync(q) ? readFileSync(q, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l).body.detail) : [];
  const sent = r.calls.filter((c) => c.startsWith('/internal/ops/server-audit')).map((c) => JSON.parse(c.slice(c.indexOf(' ') + 1)).detail);
  for (let i = 0; i < 20; i++) assert.equal([...queued, ...sent].filter((d) => d === `并发${i}`).length, 1, `并发${i}：报过 ${sent.filter((d) => d === `并发${i}`).length} 次、队列里 ${queued.filter((d) => d === `并发${i}`).length} 条`);
});

test('crm-a-batch#1#7（#300 审查 🟢1 🟢2）.ops-queue.rejected 超过上限先丢最旧的告警、审计一行不丢；harden-check 提醒"rejected 有 N 条"', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const oldAudit = qAudit(90), oldAlert = qAlert('health', '旧', 80);
  writeFileSync(q + '.rejected', [oldAudit, oldAlert, 'r3'].join('\n') + '\n');
  const au = qSetup();
  writeFileSync(q, au + '\n');
  flushWith(home, { '/internal/ops/server-audit': 400 }, 'OPS_REJECTED_MAX=3;');
  assert.equal(readFileSync(q + '.rejected', 'utf8'), [oldAudit, 'r3', au].join('\n') + '\n', '丢的是最旧的告警，审计留着');
  // 全是审计：超了也不丢
  writeFileSync(q + '.rejected', [qAudit(90), qAudit(80)].join('\n') + '\n');
  writeFileSync(q, au + '\n');
  flushWith(home, { '/internal/ops/server-audit': 400 }, 'OPS_REJECTED_MAX=2;');
  assert.equal(readFileSync(q + '.rejected', 'utf8').split('\n').filter(Boolean).length, 3);
  // harden-check
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { :; };`;
  const hc = b8(['harden-check'], { d: fakeDocker(), home, extra: good });
  assert.match(hc.stdout, /提醒：rejected 有 3 条：告警 \/ 审计 crm-app 不收（回 400），留在 .*\.ops-queue\.rejected，人工补看见运维手册第 6 节/);
  assert.match(hc.stdout, /加固检查：1 条提醒/);
  rmSync(q + '.rejected');
  assert.match(b8(['harden-check'], { d: fakeDocker(), home, extra: good }).stdout, /加固检查：全部通过/);
});

/** crm-a-batch#1#8：外面一个进程一直占着队列锁（占 hold 秒），同时跑 script；OPS_QUEUE_LOCK_WAIT 调成 1 秒 */
const holdQueueLock = (hold) => `( flock 8; sleep ${hold} ) 8>>"$CRM_HOME/.ops-queue.lock" & sleep 0.3; OPS_QUEUE_LOCK_WAIT=1;`;
/** 一条 rollback 审计（直接 ops_queue_add，不经 server_audit_queue 取登录身份） */
const addAudit = (d) => `ops_queue_add /internal/ops/server-audit '${JSON.stringify({ command: 'rollback', operator: 'Amos', detail: d, atUtc: isoAgo(0), identity: {} })}'`;
const pendFiles = (home) => readdirSync(home).filter((f) => f.startsWith('.ops-pend.'));

test('crm-a-batch#1#8（#300 复审 🟡1）外面一直占着队列锁时记 rollback 审计：不丢——先落成待记文件，锁放开后下一次合进队列、报进去；直发也算上它', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  // 锁被占 3 秒，等锁 1 秒：ops_queue_add 拿不到锁
  const r = raceWith(home, `${holdQueueLock(3)} ${addAudit('锁被占时记的')}; wait`);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout + r.stderr, /等不到告警队列的锁/);
  assert.match(r.stdout + r.stderr, /待记文件，下次拿到锁再合进/);
  assert.equal(existsSync(q), false, '锁被占：没合进队列');
  const pend = pendFiles(home);
  assert.equal(pend.length, 1, '落成了一个待记文件');
  assert.equal(statSync(join(home, pend[0])).mode & 0o777, 0o600);
  assert.equal(JSON.parse(readFileSync(join(home, pend[0]), 'utf8')).body.detail, '锁被占时记的');
  // 锁还没放开、crm-app 一直起不来：直发的信里要算上待记文件里的告警和审计
  const al = JSON.stringify({ alerts: [{ kind: 'health', detail: '起不来', atUtc: isoAgo(20) }] });
  const r1 = raceWith(home, `${holdQueueLock(3)} ops_queue_add /internal/ops/deploy-alerts '${al}'; direct_mail_build "$CRM_HOME/.ops-queue" 600 "$CRM_HOME/m.eml" a@example.com b@example.com h && echo BUILT; wait`);
  assert.match(r1.stdout, /BUILT/, r1.stdout + r1.stderr);
  const eml = readFileSync(join(home, 'm.eml'), 'utf8');
  const text = Buffer.from(eml.split(/\r?\n\r?\n/).slice(1).join('').replace(/\s/g, ''), 'base64').toString('utf8');
  assert.match(text, /起不来[\s\S]*另有 1 条服务器命令审计/);
  rmSync(join(home, 'm.eml'));
  // 锁放开后：下一次上报先把两条待记合进队列再报，审计报进去、待记文件删掉
  const r2 = raceWith(home, 'ops_flush', 0);
  assert.equal(r2.status, 0, r2.stdout + r2.stderr);
  assert.deepEqual(r2.calls.map((c) => c.split(' ')[0]).sort(), ['/internal/ops/deploy-alerts', '/internal/ops/server-audit']);
  assert.ok(r2.calls.some((c) => c.includes('锁被占时记的')));
  assert.deepEqual(pendFiles(home), []);
  assert.equal(existsSync(q), false);
});

test('crm-a-batch#1#8（#300 复审 🟡1）待记文件按先后合进队列：同类告警同一小时只留一条、超过上限只丢告警不丢审计；锁放开后下一条 ops_queue_add 拿到锁就一起合', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const al = (d) => JSON.stringify({ alerts: [{ kind: 'health', detail: d, atUtc: isoAgo(1) }] });
  const r = raceWith(home, `${holdQueueLock(2.5)} ops_queue_add /internal/ops/deploy-alerts '${al('第一条')}'; ${addAudit('甲')}; ops_queue_add /internal/ops/deploy-alerts '${al('同一小时第二条')}'; wait; OPS_QUEUE_MAX=2 ${addAudit('乙')}`, 0);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const left = readFileSync(q, 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
  // 合并顺序：第一条告警、甲、（同一小时第二条去重）、乙；上限 2 → 丢最旧的告警
  assert.deepEqual(left.map((o) => o.body.detail ?? o.body.alerts[0].detail), ['甲', '乙']);
  assert.deepEqual(pendFiles(home), []);
});

test('crm-a-batch#1#8（#300 复审 🟡2）两个锁文件都是 600（重定向在外层 shell，子 shell 的 umask 管不到）；旧版本留下的 644 锁文件也改成 600；锁文件被换成软链接就不用', () => {
  const home = prodHome();
  writeFileSync(join(home, '.ops-queue.lock'), '');
  chmodSync(join(home, '.ops-queue.lock'), 0o644);
  const r = raceWith(home, `umask 022; ${addAudit('甲')}; ops_flush`, 0);
  assert.equal(r.status, 0, r.stdout + r.stderr);
  for (const f of ['.ops-queue.lock', '.ops-flush.lock']) assert.equal(statSync(join(home, f)).mode & 0o777, 0o600, f);
  // 新机器：两个锁文件都不存在、umask 022
  const h2 = prodHome();
  raceWith(h2, `umask 022; ${addAudit('乙')}; ops_flush`, 0);
  for (const f of ['.ops-queue.lock', '.ops-flush.lock']) assert.equal(statSync(join(h2, f)).mode & 0o777, 0o600, f);
  // 软链接：不当锁用（不去 chmod 链接指向的文件），这条照样先落成待记文件、不丢
  const h3 = prodHome();
  const victim = join(tmp('crm-victim-'), 'v');
  writeFileSync(victim, '');
  chmodSync(victim, 0o644);
  symlinkSync(victim, join(h3, '.ops-queue.lock'));
  const r3 = raceWith(h3, addAudit('丙'), 0);
  assert.match(r3.stdout, /\.ops-queue\.lock 是软链接，不用它当锁/);
  assert.equal(statSync(victim).mode & 0o777, 0o644, '没去改链接指向的文件');
  assert.equal(pendFiles(h3).length, 1);
});

test('crm-a-batch#1#10（#300 复审 🟢3）锁文件是指向不存在路径的软链接：不顺着链接在目标处建文件、不当锁用，这条照样落成待记文件；目录也不用', () => {
  const home = prodHome();
  const gone = join(tmp('crm-dangle-'), 'not-here');
  symlinkSync(gone, join(home, '.ops-queue.lock'));
  const r = raceWith(home, addAudit('丁'), 0);
  assert.match(r.stdout, /\.ops-queue\.lock 是软链接，不用它当锁/);
  assert.equal(existsSync(gone), false, '没在链接目标处建出文件');
  assert.equal(lstatSync(join(home, '.ops-queue.lock')).isSymbolicLink(), true, '链接原样留着（不替运维删）');
  assert.equal(pendFiles(home).length, 1, '审计落成待记文件、不丢');
  // 上报锁也一样
  const h2 = prodHome();
  const gone2 = join(tmp('crm-dangle-'), 'not-here');
  symlinkSync(gone2, join(h2, '.ops-flush.lock'));
  raceWith(h2, `${addAudit('戊')}; ops_flush`, 0);
  assert.equal(existsSync(gone2), false);
  // 目录：不用
  const h3 = prodHome();
  mkdirSync(join(h3, '.ops-queue.lock'));
  assert.match(raceWith(h3, addAudit('己'), 0).stdout, /不是普通文件，不用它当锁/);
  assert.equal(pendFiles(h3).length, 1);
});

test('crm-a-batch#1#10 harden-check：待记文件超过 10 分钟没合进队列时提醒"有 N 个待记文件"，刚写的不算；合进去以后不再提醒', () => {
  const home = prodHome();
  const old = new Date(Date.now() - 11 * 60 * 1000);
  for (const n of ['00000000000000000001.aaaaaaaa', '00000000000000000002.bbbbbbbb']) {
    const f = join(home, `.ops-pend.${n}`);
    writeFileSync(f, qAudit(5) + '\n');
    utimesSync(f, old, old);
  }
  writeFileSync(join(home, '.ops-pend.00000000000000000003.cccccccc'), qAudit(1) + '\n');
  const good = `sshd_dump() { printf 'port 22\\npermitrootlogin no\\npasswordauthentication no\\nkbdinteractiveauthentication no\\n'; }; ufw_status() { printf 'Status: active\\n\\nTo Action From\\n22/tcp ALLOW Anywhere\\n80/tcp ALLOW Anywhere\\n443/tcp ALLOW Anywhere\\n'; }; auto_upgrades_conf() { echo 'APT::Periodic::Unattended-Upgrade "1";'; }; passwd_entries() { :; };`;
  const hc = b8(['harden-check'], { d: fakeDocker(), home, extra: good });
  assert.match(hc.stdout, /提醒：有 2 个待记文件超过 10 分钟没合进告警队列/);
  assert.match(hc.stdout, /加固检查：1 条提醒/);
  // 合进队列（拿到锁）以后：没有待记文件，不再提醒
  assert.equal(raceWith(home, 'ops_queue_locked ops_queue_merge "$CRM_HOME/.ops-queue"', 0).status, 0);
  assert.equal(pendFiles(home).length, 0);
  assert.match(b8(['harden-check'], { d: fakeDocker(), home, extra: good }).stdout, /加固检查：全部通过/);
});

test('crm-a-batch#1#8（#300 复审 🟡3）同一秒同一条命令记两条一模一样的审计，上报中途再加一条一样的：最后恰好报 3 次（收尾按条数减，不是"报过就全减"）', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const same = { command: 'rollback', operator: 'Amos', detail: '一样的', atUtc: '2026-12-31T10:00:00', identity: {} };
  const add = `ops_queue_add /internal/ops/server-audit '${JSON.stringify(same)}'`;
  // 三条都经 ops_queue_add 记（队列里的三行逐字节一样）；两条每条报 0.3 秒，0.2 秒时加第三条
  const r = raceWith(home, `${add}; ${add}; ( sleep 0.2; ${add} ) & ops_flush; wait`);
  assert.equal(new Set(r.calls).size, 1, '报的两条一模一样');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(r.calls.length, 2, '这一轮报了快照里的 2 条');
  assert.equal(readFileSync(q, 'utf8').split('\n').filter(Boolean).length, 1, '中途加的第 3 条还在');
  const r2 = raceWith(home, 'ops_flush', 0);
  assert.equal(r.calls.length + r2.calls.length, 3, '一共恰好报 3 次');
  assert.equal(existsSync(q), false);
});

test('crm-a-batch#1#8（#300 复审 🟢1）回 400 的行挪进 rejected 时等不到锁：留在队列里（不会"已处理"却哪儿都没有），锁放开后下一次挪走', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue');
  const au = qSetup();
  writeFileSync(q, au + '\n');
  // 上报一开始拿锁取快照（这时没人占）；ops_call 回 400 前外面占住锁 1.6 秒 → 挪 rejected（等 1 秒）等不到锁，收尾合并时锁已放开、拿得到（审查说的就是这种：收尾照常减掉"已处理"的行）（占锁的进程不接 ops_call 的输出管道，不然 $(…) 要等它退出）
  const stub = `ops_call() { cat >/dev/null; ( flock 8; sleep 1.6 ) 8>>"$CRM_HOME/.ops-queue.lock" >/dev/null 2>&1 & sleep 0.3; printf 'HTTP/1.1 400 \\r\\n\\r\\n{"code":"BAD_COMMAND","message":"x"}'; };`;
  const r = spawnSync('bash', ['-c', `source "$1"; set +e; OPS_QUEUE_LOCK_WAIT=1; ${stub} ops_flush; sleep 3`, '_', CRM], { env: { ...process.env, CRM_HOME: home }, encoding: 'utf8', timeout: 60000 });
  assert.match(r.stdout + r.stderr, /没挪进 .*rejected（等不到锁），留在队列里下次再挪/);
  assert.equal(existsSync(q + '.rejected'), false);
  assert.ok(readFileSync(q, 'utf8').includes(au), '还在队列里');
  flushWith(home, { '/internal/ops/server-audit': 400 });
  assert.equal(readFileSync(q + '.rejected', 'utf8'), au + '\n');
  assert.ok(!existsSync(q) || !readFileSync(q, 'utf8').includes(au));
});

test('crm-a-batch#1#5（#289 审查 🟢2）队列报空了就删 .direct-mail：上一封直发后 1 小时内又出新故障，不用等满 1 小时；没报空不删', () => {
  const home = prodHome();
  const q = join(home, '.ops-queue'), mark = join(home, '.direct-mail');
  writeFileSync(mark, `${Math.floor(Date.now() / 1000) - 60} ok\n`);
  writeFileSync(q, qAlert('health', '甲', 30) + '\n');
  flushWith(home, { '/internal/ops/deploy-alerts': 404 });
  assert.ok(existsSync(mark), '没报空：节流照旧');
  flushWith(home);
  assert.equal(existsSync(q), false);
  assert.equal(existsSync(mark), false, '报空了：删掉');
  // 新故障来了、10 分钟没报进去 → 马上能直发（不用等上一封的 1 小时）
  writeFileSync(q, qAlert('memory', '乙', 11) + '\n');
  writeFileSync(join(home, '.paused'), 'x\n');
  const c = fakeCurl();
  b8(['update'], { d: fakeDocker(), home, extra: c.sh });
  assert.equal(c.n(), 1);
  // 队列被别处清空（比如人工删了）也一样：直发检查看到队列空就删
  rmSync(q);
  b8(['update'], { d: fakeDocker(), home, extra: c.sh });
  assert.equal(existsSync(mark), false);
});

test('crm-a-batch#1 PR-2 crm setup 改了值就记一条服务器命令审计（只写变量名、不写值），只进 .ops-queue、不碰容器；一项都没改不记', () => {
  const home = homeWithEnv({});
  const d = fakeDocker();
  const r = b8(['setup'], { d, home, input: 'ops@company.example.com\n' });
  assert.equal(r.status, 0, r.stdout);
  assert.equal(d.calls(), '', 'setup 不碰容器');
  const lines = readFileSync(join(home, '.ops-queue'), 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l));
  assert.equal(lines.length, 1);
  assert.equal(lines[0].path, '/internal/ops/server-audit');
  assert.equal(lines[0].body.command, 'setup');
  assert.equal(lines[0].body.detail, '改了 1 项：SECURITY_ALERT_EMAILS（值不记录）');
  assert.ok(!JSON.stringify(lines[0]).includes('ops@company.example.com'), '不记值');
  assert.ok(lines[0].body.identity && lines[0].body.identity.path, '带身份');
  // 全部回车（没改）：不再记
  const r2 = b8(['setup'], { d, home, input: '\n' });
  assert.equal(r2.status, 0, r2.stdout);
  assert.equal(readFileSync(join(home, '.ops-queue'), 'utf8').split('\n').filter(Boolean).length, 1);
  assert.equal(d.calls(), '');
});

test('crm-a-batch#1 PR-2（遗留"通知 4"的验证）：生产机上 web 被 OOM 杀 / 重启 → 告警进 .ops-queue（kind web，crm-app 在跑时发邮件）；测试环境只打印', () => {
  const home = prodHome();
  const d = fakeDocker('crm-crm-app-1 crm\n', resolvedProd(), { inspect: 'aaa111 0 false\n' });
  update(home, d);
  d.setInspect('aaa111 1 true\n');
  const r = update(home, d);
  assert.match(r.stdout, /告警：web 被 OOM 杀过（容器 aaa111，共重启 1 次）/);
  // 进了 .ops-queue，update 末尾 crm-app 在跑就报进去（/internal/ops/deploy-alerts，crm-app 发邮件给提醒邮箱）
  const sent = d.execIn().filter((o) => o.alerts);
  assert.ok(sent.some((o) => o.alerts[0].kind === 'web' && /web 被 OOM 杀过/.test(o.alerts[0].detail)), JSON.stringify(sent));
  assert.match(d.calls(), /_ \/internal\/ops\/deploy-alerts$/m);
  const sh = homeWithEnv({});
  const ds = fakeDocker('crm-crm-app-1\n', resolved(), { inspect: 'bbb222 0 false\n' });
  update(sh, ds);
  ds.setInspect('bbb222 1 true\n');
  assert.match(update(sh, ds).stdout, /告警：web 被 OOM 杀过/);
  assert.equal(existsSync(join(sh, '.ops-queue')), false, '测试环境不进队列');
});

test('crm-a-batch#1#3 sim_call 有上限：docker exec 进 mt5-sim 卡住（模拟器刚重启、回话不来）时按 SIM_CALL_TIMEOUT 断开、当"问不了模拟器"返回非 0，不会把调用方（e2e 的同步调用）挂死', () => {
  const bin = tmp('crm-bin-');
  // 假 docker：ps 回一个容器号；exec 一直不回（模拟卡住）
  writeFileSync(join(bin, 'docker'), '#!/bin/sh\ncase "$1" in ps) echo cid123 ;; exec) cat >/dev/null; exec sleep 600 ;; esac\n');
  chmodSync(join(bin, 'docker'), 0o755);
  const t0 = Date.now();
  const r = spawnSync('bash', ['-c', 'source "$1"; set +e; SIM_CALL_TIMEOUT=2; out="$(sim_call POST /sim/demo/missing "{}")"; echo "rc=$? out=[$out]"', '_', CRM], {
    env: { ...process.env, PATH: `${bin}:${process.env.PATH}` }, encoding: 'utf8', timeout: 30_000,
  });
  const took = Date.now() - t0;
  assert.equal(r.error, undefined, '整个调用 30 秒内要返回');
  assert.match(r.stdout, /rc=(124|137) out=\[\]/, r.stdout + r.stderr);
  assert.ok(took < 15_000, `按 2 秒上限断开（实际 ${took} 毫秒）`);
  // 默认上限 30 秒，docker ps 也有上限；sim-restore / sim-mails / topup-sim 都只经 sim_call 进模拟器
  const src = readFileSync(CRM, 'utf8');
  assert.match(src, /^SIM_CALL_TIMEOUT=30$/m);
  assert.match(src, /timeout -k 5 "\$SIM_CALL_TIMEOUT" docker exec -i "\$cid"/);
  assert.match(src, /cid="\$\(timeout 20 docker ps -q /);
  assert.equal((src.match(/\/dev\/tcp\/127\.0\.0\.1\/8095/g) || []).length, 1, '进 mt5-sim 只有 sim_call 这一处');
});

test('crm-a-batch#1#4（#288 复审 🟡1）CRM_REAL_IP_FROM 判"有没有代理"和 compose + web/real-ip.sh 一致：空白、两种空引号、只有逗号、注释都不算代理（连接上限照装）', () => {
  // .env 原文 → docker compose 读出来的值（Docker Compose v5.7.1 实测：`docker compose config` 看 ${CRM_REAL_IP_FROM:-}）
  const COMPOSE = [
    [' ', ''], ['""', ''], ["''", ''], [',', ','], ['  # 注释', '# 注释'], ['#x', '#x'], ['a#b', 'a#b'],
    ['10.0.0.1', '10.0.0.1'], ['"10.0.0.1" # x', '10.0.0.1'], [' 10.0.0.1 , 10.0.0.2 # c', '10.0.0.1 , 10.0.0.2'], ["'1.2.3.4'", '1.2.3.4'],
    ["'a' # c", 'a'], ['"a b"', 'a b'], ['a # b', 'a'],
    ['10.0.0.0/8', '10.0.0.0/8'], ['10.1.0.0/16', '10.1.0.0/16'], ['2001:db8::/32', '2001:db8::/32'], ['2001:db8::1', '2001:db8::1'], ['1.2.3.4/x', '1.2.3.4/x'],
  ];
  const realIp = join(dirname(CRM), '..', 'web', 'real-ip.sh');
  const home = tmp('crm-home-');
  for (const [raw, composed] of COMPOSE) {
    writeFileSync(join(home, '.env'), `CRM_REAL_IP_FROM=${raw}\n`);
    const r = spawnSync('bash', ['-c', 'source "$1"; printf "%s\\n" "$(env_value_compose CRM_REAL_IP_FROM)"; real_ip_from_set && echo yes || echo no', '_', CRM], {
      env: { ...process.env, CRM_HOME: home }, encoding: 'utf8',
    });
    const [got, proxy] = r.stdout.split('\n');
    assert.equal(got, composed, `env_value_compose 和 compose 读法不一样：<${raw}>`);
    // 对着真跑 web/real-ip.sh：写出 set_real_ip_from 才算有代理（为空、拒绝启动都不算）
    const conf = join(tmp('crm-rip-'), 'x.conf');
    spawnSync('sh', [realIp], { env: { ...process.env, CRM_REAL_IP_FROM: composed, CRM_REAL_IP_CONF: conf }, encoding: 'utf8' });
    const webProxy = existsSync(conf) && /set_real_ip_from/.test(readFileSync(conf, 'utf8'));
    assert.equal(proxy === 'yes', webProxy, `<${raw}>：deploy/crm 判${proxy === 'yes' ? '有' : '没有'}代理，web/real-ip.sh 判${webProxy ? '有' : '没有'}`);
  }
  // 审查列的 5 种写法：connlimit apply 照装（不当成有代理拒绝）
  for (const raw of [' ', '""', "''", ',', '  # 注释']) {
    const h = tmp('crm-home-');
    writeFileSync(join(h, '.env'), `CRM_DEPLOY=production\nCRM_PUBLIC_IF=ens5\nCRM_REAL_IP_FROM=${raw}\n`);
    const ipt = fakeIpt();
    const ap = b8(['connlimit', 'apply'], { d: fakeDocker(), home: h, extra: ipt.sh });
    assert.equal(ap.status, 0, `<${raw}> ${ap.stdout}`);
    assert.equal(ipt.rules().length, 2, `<${raw}> 两条规则都装上`);
    assert.doesNotMatch(ap.stdout, /前面有代理/);
  }
});

test('客户与门户第 4 条（Amos 01-01 定 300 秒）：两份编排文件里 CRM_KYC_UPLOAD_MAX_SECONDS 的默认值和 application.yml 一样（编排文件的默认值会盖掉 application.yml 的）', () => {
  const app = readFileSync(join(dirname(CRM), '..', 'crm-app', 'src', 'main', 'resources', 'application.yml'), 'utf8');
  const want = /max-seconds: \$\{CRM_KYC_UPLOAD_MAX_SECONDS:(\d+)\}/.exec(app)?.[1];
  assert.equal(want, '300');
  for (const f of ['compose.yml', 'compose.prod.yml']) {
    const y = readFileSync(join(dirname(CRM), f), 'utf8');
    assert.equal(/CRM_KYC_UPLOAD_MAX_SECONDS: \$\{CRM_KYC_UPLOAD_MAX_SECONDS:-(\d+)\}/.exec(y)?.[1], want, f);
  }
  // Tomcat 的读超时（connectionTimeout）是"两次收到数据之间"的，没配 = 60 秒；配了也不许比 60 秒短（不然慢网会比 300 秒先断；依据见遗留 客户与门户/零散.md"上传时限"一行）
  const ct = /connection-timeout:\s*\$?\{?[A-Z_]*:?(\d+)(ms|s)?/.exec(app);
  if (ct) assert.ok(Number(ct[1]) * (ct[2] === 's' ? 1000 : 1) >= 60_000, `server.tomcat.connection-timeout 不少于 60 秒：${ct[0]}`);
});

// ---------- crm-batch-b#1（遗留 B 档 部署运维与恢复第 2、6、7 条）----------
test('crm-batch-b#1 ops_call 按端点有上限：crm-app 卡住（docker exec 回话不来）时按 ops_timeout 断开、返回 124，调用方照"调不通"处理；默认 30 秒，kyc-orphans 300 秒，恢复确认、核对证件密钥 120 秒', () => {
  const bin = tmp('crm-bin-');
  writeFileSync(join(bin, 'docker'), '#!/bin/sh\ncase "$1" in ps) echo cid123 ;; exec) cat >/dev/null; exec sleep 600 ;; esac\n');
  chmodSync(join(bin, 'docker'), 0o755);
  const t0 = Date.now();
  const r = spawnSync('bash', ['-c', 'source "$1"; set +e; OPS_CALL_TIMEOUT=2; out="$(ops_call /internal/ops/disk "{}")"; echo "rc=$? out=[$out]"', '_', CRM], {
    env: { ...process.env, PATH: `${bin}:${process.env.PATH}` }, encoding: 'utf8', timeout: 30_000,
  });
  assert.equal(r.error, undefined, '整个调用 30 秒内要返回');
  assert.match(r.stdout, /rc=(124|137) out=\[\]/, r.stdout + r.stderr);
  assert.ok(Date.now() - t0 < 15_000, '按 2 秒上限断开');
  const t = spawnSync('bash', ['-c', 'source "$1"; for p in /internal/ops/disk /internal/ops/refused /internal/ops/kyc-orphans /internal/ops/restore/confirm /internal/ops/restore/confirm-preview /internal/ops/verify-keys /internal/ops/nightly; do printf "%s=%s\\n" "$p" "$(ops_timeout "$p")"; done', '_', CRM], { encoding: 'utf8' });
  assert.equal(t.stdout, ['/internal/ops/disk=30', '/internal/ops/refused=30', '/internal/ops/kyc-orphans=300', '/internal/ops/restore/confirm=120',
    '/internal/ops/restore/confirm-preview=30', '/internal/ops/verify-keys=120', '/internal/ops/nightly=30', ''].join('\n'));
  const src = readFileSync(CRM, 'utf8');
  assert.match(src, /timeout -k 5 "\$\(ops_timeout "\$path"\)" docker exec -i "\$cid"/);
  assert.equal((src.match(/X-Crm-Ops/g) || []).length, 1, '调 crm-app 内部接口只有 ops_call 这一处');
});

test('crm-batch-b#1 restore-confirm 调确认接口超时：提示"结果不明"、先看红条和审计再决定，不说"调不通"，退出码 4', () => {
  const bin = tmp('crm-bin-');
  // 预览照常回清单；确认那次（请求体里有 digest）一直不回
  writeFileSync(join(bin, 'listing'), httpJson(200, LISTING));
  writeFileSync(join(bin, 'docker'), `#!/bin/sh\ncase "$1" in ps) echo ps >> '${bin}/log'; echo cid123 ;; exec) b=$(cat); case "$b" in *'"digest"'*) echo confirm >> '${bin}/log'; exec sleep 600 ;; esac; echo preview >> '${bin}/log'; cat '${bin}/listing' ;; esac\n`);
  const fake = { calls: () => readFileSync(join(bin, 'log'), 'utf8') };
  chmodSync(join(bin, 'docker'), 0o755);
  const r = spawnSync('bash', ['-c', `source "$1"; source "$2"; have_tty() { return 0; }; ops_timeout() { printf 2; }; shift 2; main "$@"`, '_', CRM, sys(), 'restore-confirm', '--operator', 'Amos', '--confirm'], {
    env: { ...process.env, ...CLEAN_ENV, CRM_HOME: tmp('crm-home-'), PATH: `${bin}:${process.env.PATH}` }, input: '3\n', encoding: 'utf8', timeout: 60_000,
  });
  assert.equal(r.error, undefined);
  assert.equal(r.status, 4, r.stdout + r.stderr);
  assert.match(r.stdout, /等了 2 秒 crm-app 没回话：确认结果不明/);
  assert.match(r.stdout, /等 2～3 分钟，看后台审计里有没有"恢复数据确认"[^\n]*再决定：有 = 已确认，不要再执行/);
  assert.doesNotMatch(r.stdout, /调不通 crm-app/);
  assert.equal(fake.calls(), 'ps\npreview\nps\nconfirm\n', '确认只发了一次：超时后不自动重发');
});

test('crm-batch-b#1 crm restore 导入后按备份元数据核表行数：一致的数张数、恢复写的三张表多出来写"多 N（恢复写的）"；不一致的逐张列出但不拦（照常启动应用）', () => {
  const f = backupFile();
  const d = fakeDocker();
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n');
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.match(r.stdout, /表行数核对（导入后，和备份元数据比）：3 张一致；audit_log 多 9（恢复写的）\n/);
  assert.doesNotMatch(r.stdout, /张不一致/);
  assert.ok(r.stdout.indexOf('表行数核对') < r.stdout.indexOf('✓ 已恢复到'), '导入后、启动应用前核');
  const d2 = fakeDocker('', resolved(), { counts: 'audit_log\t12\nflyway_schema_history\t54\nsys_param\t9\nextra_t\t1\n' });
  const r2 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d2, '旧实例已停止\n');
  assert.equal(r2.status, 0, '不一致只提醒、不拦');
  assert.match(r2.stdout, /！3 张不一致（备份时的行数是导出完另数的[^\n]*\n {2}extra_t：备份 没有、现在 1\n {2}flyway_schema_history：备份 55、现在 54\n {2}restore_state：备份 0、现在 没有\n/);
  assert.match(r2.stdout, /✓ 已恢复到/);
  const d3 = fakeDocker('', resolved(), { counts: '' });
  const r3 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d3, '旧实例已停止\n');
  assert.equal(r3.status, 0);
  assert.match(r3.stdout, /张不一致/, '数出来是空的（没有表）也照实列出');
});

test('crm-batch-b#1 loadtest run --out：写路径的压完拷到那里（600）、屏幕打真实路径；只写文件名照旧在工作目录；上一轮同名报告先删；目录不存在、是目录、以 - 开头 → 退出码 2、不起容器', () => {
  const { home, scripts } = loadtestHome();
  const dest = tmp('crm-lt-out-');
  // 假的压测容器：按 --out 的文件名在工作目录写报告
  const fakeRun = (d) => d;
  const d = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  const work = join(home, 'loadtest');
  mkdirSync(work, { recursive: true });
  writeFileSync(join(work, 'r.md'), '上一轮的');
  const extra = `loadtest_node() { [ "$1" = run ] && printf '这一轮的报告' > "$(loadtest_work)/\${@: -1}"; return 0; }`;
  const fake = loadtestSys();
  writeFileSync(fake, readFileSync(fake, 'utf8') + extra + '\n');
  const r = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', join(dest, 'r.md'), '--formal'], fake, fakeRun(d), { SUDO_USER: 'amos', CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.equal(readFileSync(join(dest, 'r.md'), 'utf8'), '这一轮的报告');
  assert.equal(statSync(join(dest, 'r.md')).mode & 0o777, 0o600);
  assert.match(r.stdout, new RegExp(`报告：${join(dest, 'r.md')}（工作目录里也留了一份：${join(work, 'r.md')}）`));
  // 交给压测容器的是文件名（容器只挂工作目录）
  const r0 = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', 'only.md'], loadtestSys(), fakeDocker('', resolved(), { exec: IP_ROWS([]) }), { SUDO_USER: 'amos', CRM_HOME: home });
  assert.match(r0.stdout, new RegExp(`报告：${join(work, 'only.md')}\n`), '只写文件名：照旧打工作目录里的路径');
  const d1 = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
  crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', join(dest, 'x.md')], loadtestSys(), d1, { SUDO_USER: 'amos', CRM_HOME: home });
  assert.match(ltRun(d1)[0], /\/run\.mjs --pre-launch --out x\.md$/);
  // 上一轮同名的报告不算这一轮的：这一轮没写就不拷
  writeFileSync(join(work, 'old.md'), '上一轮的');
  const r4 = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', join(dest, 'old.md')], loadtestSys(), fakeDocker('', resolved(), { exec: IP_ROWS([]) }), { SUDO_USER: 'amos', CRM_HOME: home });
  assert.match(r4.stdout, /没有生成报告/);
  assert.equal(existsSync(join(dest, 'old.md')), false);
  // #333 审查 🟡2：压的过程中目标位置冒出同名文件 / 软链接 → 不覆盖，报告留在工作目录
  const fake2 = loadtestSys();
  writeFileSync(fake2, readFileSync(fake2, 'utf8') + `loadtest_node() { [ "$1" = run ] && printf '这一轮的报告' > "$(loadtest_work)/\${@: -1}" && printf '别人的' > '${join(dest, 'late.md')}'; return 0; }\n`);
  const r5 = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', join(dest, 'late.md')], fake2, fakeDocker('', resolved(), { exec: IP_ROWS([]) }), { SUDO_USER: 'amos', CRM_HOME: home });
  assert.match(r5.stdout, /压测期间出现了同名文件：不覆盖，报告留在工作目录/);
  assert.equal(readFileSync(join(dest, 'late.md'), 'utf8'), '别人的');
  mkdirSync(join(dest, 'adir'));
  writeFileSync(join(dest, 'exists.md'), '别人的文件');
  for (const [out, why] of [[join(dest, 'no', 'r.md'), /目录 .* 不存在/], [join(dest, 'adir'), /是目录或软链接/], ['-x.md', /文件名不能以 - 或 \. 开头/], [`${dest}/`, /不能以 \/ 结尾/],
    [join(dest, 'exists.md'), /已经存在：不覆盖/]]) {
    const dd = fakeDocker('', resolved(), { exec: IP_ROWS([]) });
    const rr = crm(['loadtest', 'run', '--operator', 'Amos', '--scripts', scripts, '--out', out], loadtestSys(), dd, { SUDO_USER: 'amos', CRM_HOME: home });
    assert.equal(rr.status, 2, `${out}：${rr.stdout}`);
    assert.match(rr.stdout, why, out);
    assert.deepEqual(ltRun(dd), [], `${out}：不起压测容器`);
    assert.deepEqual(dd.execIn(), [], `${out}：不碰白名单`);
  }
  assert.equal(readFileSync(join(dest, 'exists.md'), 'utf8'), '别人的文件', '已有的文件原样');
});

test('crm-batch-b#1 crm restore 没配备份公钥（测试环境）：删表前把备份时刻之后的审计导出到备份目录（600，只导 at_utc >= 备份时刻的行），恢复报告列出文件名；导出失败 → 不恢复、库没动', () => {
  const f = backupFile();
  const tables = 'sys_param\tBASE TABLE\nrestore_state\tBASE TABLE\naudit_log\tBASE TABLE\n';
  const d = fakeDocker('', resolved(), { tables, dump: '-- 假的审计导出\nINSERT INTO audit_log VALUES (7);\n' });
  const home = tmp('crm-home-');
  mkdirSync(join(home, 'backups'), { mode: 0o755 }); // 先有个 755 的目录：导出前改成 700（#333 审查 🟡1）
  chmodSync(join(home, 'backups'), 0o755);
  const r = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d, '旧实例已停止\n', { env: { CRM_HOME: home } });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  const exp = readdirSync(join(home, 'backups')).filter((x) => /^audit-before-restore-\d{8}T\d{6}Z\.sql\.gz$/.test(x));
  assert.equal(exp.length, 1, readdirSync(join(home, 'backups')).join(','));
  const p = join(home, 'backups', exp[0]);
  assert.equal(statSync(p).mode & 0o777, 0o600, '个人信息：只有 root 能读');
  assert.equal(statSync(join(home, 'backups')).mode & 0o777, 0o700, '目录 700');
  // #333 审查 🟢1：导出的那一段（写临时文件）在 umask 077 下跑——中间文件一出生就是 600，不是写完才改
  assert.equal(readFileSync(join(d.bin, 'dumpumask'), 'utf8').trim(), '0077');
  assert.match(execFileSync('gzip', ['-dc', p], { encoding: 'utf8' }), /INSERT INTO audit_log VALUES \(7\);/);
  const dump = d.calls().split('\n').find((c) => c.includes('mysqldump'));
  assert.match(dump, /--no-create-info --where="\$1" -ucrm_migrate crm audit_log _ at_utc >= '2026-12-22 03:00:00'$/, '只导备份时刻之后的行');
  assert.ok(d.calls().indexOf('mysqldump') < d.calls().indexOf('DROP') || !d.calls().includes('DROP'), '删表之前导');
  assert.match(r.stdout, new RegExp(`恢复前导出的审计（[^）]*）：${p}\\n`));
  assert.doesNotMatch(r.stdout, /没有导出现在的审计表/);
  // #333 复审 crm-review#62 🟢1：备份目录原来不存在（restore 自己不建目录）：导出前建好、700，导出照常
  const dn = fakeDocker('', resolved(), { tables, dump: '-- 假的审计导出\nINSERT INTO audit_log VALUES (8);\n' });
  const hn = tmp('crm-home-');
  assert.equal(existsSync(join(hn, 'backups')), false);
  const rn = restoreRun(['restore', f, '--operator', 'Amos'], sys(), dn, '旧实例已停止\n', { env: { CRM_HOME: hn } });
  assert.equal(rn.status, 0, rn.stdout + rn.stderr);
  assert.equal(statSync(join(hn, 'backups')).mode & 0o777, 0o700, '新建的目录 700');
  assert.equal(readdirSync(join(hn, 'backups')).filter((x) => /^audit-before-restore-/.test(x)).length, 1);
  // 没有 audit_log 表（太老的库）：不导、照常恢复
  const d0 = fakeDocker();
  const h0 = tmp('crm-home-');
  assert.equal(restoreRun(['restore', f, '--operator', 'Amos'], sys(), d0, '旧实例已停止\n', { env: { CRM_HOME: h0 } }).status, 0);
  assert.deepEqual(readdirSync(join(h0, 'backups')), []);
  // 导出失败：不恢复，库没动（只停了应用、读了表清单，没有导入）
  const d2 = fakeDocker('', resolved(), { tables, fail: 'mysqldump' });
  const h2 = tmp('crm-home-');
  const r2 = restoreRun(['restore', f, '--operator', 'Amos'], sys(), d2, '旧实例已停止\n', { env: { CRM_HOME: h2 } });
  assert.equal(r2.status, 1, r2.stdout);
  assert.match(r2.stdout, /✗ 没有恢复：备份之后的审计导出没成功，库没动/);
  assert.ok(!d2.mysqlIn().some((x) => x.includes('restore.sql')), '没导入、没写暂停状态');
  assert.deepEqual(readdirSync(join(h2, 'backups')), [], '不留半截文件');
});

// ---- crm-ops#1：清理本项目的旧镜像（prune_old_images、crm prune-images）----
/**
 * 清镜像专用的假 docker（node 写的，状态在 state.json）：images [{ id, tags, digests }]、containers [{ id, image }]；
 * 认 image ls -q / image inspect（按镜像号、标签、digest 找）/ ps -aq / container inspect / image rm（被容器用着、还挂着别的仓库的标签 → 像真 docker 一样拒绝）；
 * opts.failPs 让 docker ps 失败、opts.failInspect 让 docker container inspect 失败；每次调用记进 calls。
 */
function pruneDocker(state, opts = {}) {
  const bin = tmp('crm-prune-bin-');
  writeFileSync(join(bin, 'state.json'), JSON.stringify(state));
  writeFileSync(join(bin, 'docker'), `#!/usr/bin/env node
const fs = require('fs'); const p = ${JSON.stringify(bin)} + '/state.json';
const a = process.argv.slice(2); fs.appendFileSync(${JSON.stringify(bin)} + '/calls', a.join(' ') + '\\n');
const st = JSON.parse(fs.readFileSync(p, 'utf8'));
const repoOf = (r) => { let x = r.split('@')[0]; const i = x.lastIndexOf('/'); const j = x.lastIndexOf(':'); return j > i ? x.slice(0, j) : x; };
const find = (ref) => st.images.find((m) => m.id === ref || m.tags.includes(ref) || m.digests.includes(ref));
const out = (s) => process.stdout.write(s);
const k = a.join(' ');
if (k === 'image ls -q --no-trunc') { out(st.images.map((m) => m.id + '\\n').join('')); process.exit(0); }
if (a[0] === 'image' && a[1] === 'inspect' && a[2] === '-f') {
  const refs = a.slice(4); let bad = 0;
  for (const r of refs) { const m = find(r); if (!m) { bad = 1; continue; }
    out(a[3] === '{{.Id}}' ? m.id + '\\n' : m.id + '|' + m.tags.map((t) => t + ' ').join('') + m.digests.map((t) => t + ' ').join('') + '\\n'); }
  process.exit(bad);
}
if (k === 'ps -aq --no-trunc') { if (${opts.failPs ? 'true' : 'false'}) process.exit(1); out(st.containers.map((c) => c.id + '\\n').join('')); process.exit(0); }
if (a[0] === 'container' && a[1] === 'inspect' && ${opts.failInspect ? 'true' : 'false'}) process.exit(1);
if (a[0] === 'container' && a[1] === 'inspect') { for (const id of a.slice(4)) { const c = st.containers.find((x) => x.id === id); if (!c) process.exit(1); out(c.image + '\\n'); } process.exit(0); }
if (a[0] === 'image' && a[1] === 'rm') {
  const m = find(a[a.length - 1]); if (!m) process.exit(1);
  if (st.containers.some((c) => c.image === m.id)) { process.stderr.write('conflict: image is being used\\n'); process.exit(1); }
  if (!a.includes('-f') && new Set([...m.tags, ...m.digests].map(repoOf)).size > 1) { process.stderr.write('conflict: referenced in multiple repositories\\n'); process.exit(1); }
  st.images = st.images.filter((x) => x !== m); fs.writeFileSync(p, JSON.stringify(st)); process.exit(0);
}
process.exit(0);
`);
  chmodSync(join(bin, 'docker'), 0o755);
  return {
    bin,
    calls: () => (existsSync(join(bin, 'calls')) ? readFileSync(join(bin, 'calls'), 'utf8') : ''),
    ids: () => JSON.parse(readFileSync(join(bin, 'state.json'), 'utf8')).images.map((m) => m.id).sort(),
  };
}
const R = 'ghcr.io/dollar3651314';
const pid = (n) => `sha256:${String(n).padStart(64, '0')}`;
const pdig = (repo, n) => `${R}/${repo}@sha256:${String(n).padStart(64, 'a')}`;
/** 测试服的样子：crm-app 有 v0（停着的容器在用）、v1（最旧、没人用）、v2（上一版）、v3（现在，:staging、在跑）；别的仓库、第三方、名字只是开头一样的仓库、挂着两个仓库标签的 */
function pruneFixture() {
  const images = [
    { id: pid(100), tags: [], digests: [pdig('crm-app', 100)] }, // v0：停着的容器在用
    { id: pid(101), tags: [], digests: [pdig('crm-app', 101)] }, // v1：最旧，删
    { id: pid(102), tags: [], digests: [pdig('crm-app', 102)] }, // v2：上一版，留
    { id: pid(103), tags: [`${R}/crm-app:staging`], digests: [pdig('crm-app', 103)] }, // v3：现在
    { id: pid(201), tags: [], digests: [pdig('crm-web', 201)] }, // web 旧的，删
    { id: pid(203), tags: [`${R}/crm-web:staging`], digests: [pdig('crm-web', 203)] }, // web 现在
    { id: pid(301), tags: ['ghcr.io/other/crm-app:staging'], digests: ['ghcr.io/other/crm-app@sha256:' + 'b'.repeat(64)] }, // 别的仓库
    { id: pid(302), tags: ['mysql:8.4.13'], digests: ['mysql@sha256:' + 'c'.repeat(64)] }, // 第三方
    { id: pid(303), tags: [`${R}/crm-app-tools:1`], digests: [] }, // 名字只是开头一样
    { id: pid(304), tags: [`${R}/crm-app:old`, 'ghcr.io/other/keep:1'], digests: [] }, // 还挂着别的仓库的标签
  ];
  const containers = [{ id: 'c-run-app', image: pid(103) }, { id: 'c-run-web', image: pid(203) }, { id: 'c-stopped', image: pid(100) }];
  return { images, containers };
}
function pruneHome(releases) {
  const home = homeWithEnv({ CRM_APP_IMAGE: `${R}/crm-app:staging`, CRM_WEB_IMAGE: `${R}/crm-web:staging`, CRM_GATEWAY_IMAGE: `${R}/crm-mt-gateway:staging`, CRM_MT5_SIM_IMAGE: `${R}/crm-mt5-sim:staging` });
  if (releases !== undefined) writeFileSync(join(home, '.releases'), releases.map((r) => `2027-01-01T00:00:00\tabc1234\tV90\t${r}\n`).join(''));
  return home;
}
const REL_PREV = `crm-app=${pdig('crm-app', 102)} web=${pdig('crm-web', 201).replace('201', '202')}`;
const REL_CUR = `crm-app=${pdig('crm-app', 103)} web=${pdig('crm-web', 203)}`;
const prune = (home, d, args = '') =>
  spawnSync('bash', ['-c', `source "$1"; CRM_HOME="$2"; prune_old_images ${args}`, '_', CRM, home], { encoding: 'utf8', env: { ...process.env, PATH: `${d.bin}:${process.env.PATH}` } });

test('crm-ops#1 清旧镜像：留现在的和上一版、删更旧的；容器在用的不删（停着的也算）；别的仓库、第三方、名字开头一样的仓库不删；挂着别的仓库标签的删不掉就跳过；删前删后打印剩余空间', () => {
  const home = pruneHome([`crm-app=${pdig('crm-app', 101)} web=${pdig('crm-web', 201)}`, REL_PREV, REL_CUR, REL_CUR]);
  const d = pruneDocker(pruneFixture());
  const r = prune(home, d);
  assert.equal(r.status, 0, r.stderr);
  assert.deepEqual(d.ids(), [100, 102, 103, 203, 301, 302, 303, 304].map(pid).sort(), r.stdout);
  assert.match(r.stdout, /清理本项目旧镜像：3 个.*删之前 .* 所在磁盘剩余 \S+/);
  assert.match(r.stdout, /删掉 2 个，1 个删不掉（在用或还挂着别的标签，跳过）；删之后剩余 \S+/);
  const rm = d.calls().split('\n').filter((l) => l.startsWith('image rm'));
  assert.deepEqual(rm.sort(), [101, 201, 304].map((n) => `image rm ${pid(n)}`).sort(), '只对这三个调 image rm');
  for (const l of d.calls().split('\n')) assert.doesNotMatch(l, /prune|volume|system|\s-f\s*$|--force/, `不用 prune、不碰卷、不加 -f：${l}`);
});

test('crm-ops#1 清旧镜像：发布记录里没有上一版（只有一版 / 没有记录）→ 一个都不删，只提醒；没东西可删时不出声', () => {
  for (const rel of [[REL_CUR, REL_CUR], undefined]) {
    const d = pruneDocker(pruneFixture());
    const r = prune(pruneHome(rel), d);
    assert.equal(r.status, 0, r.stderr);
    assert.equal(d.ids().length, 10, `${rel ? '只有一版' : '没有记录'}：一个都不删`);
    assert.match(r.stdout, /发布记录里没有上一版（回滚要用），这次不删/);
  }
  const clean = pruneFixture();
  clean.images = clean.images.filter((m) => ![101, 201, 304].includes(Number(m.id.slice(-3))));
  const d = pruneDocker(clean);
  const r = prune(pruneHome([REL_PREV, REL_CUR]), d);
  assert.equal(r.stdout, '', '每分钟都跑，没东西删时不打印');
  assert.equal(d.calls().split('\n').filter((l) => l.startsWith('image rm')).length, 0);
});

test('crm-ops#1 清旧镜像：读不到容器在用的镜像（docker container inspect 失败）→ 一个都不删（#356 审查 crm-review#92 🟢3）', () => {
  const d = pruneDocker(pruneFixture(), { failInspect: true });
  const r = prune(pruneHome([REL_PREV, REL_CUR]), d);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /读不到容器在用的镜像，这次不清理旧镜像/);
  assert.equal(d.ids().length, 10);
  assert.equal(d.calls().split('\n').filter((l) => l.startsWith('image rm')).length, 0);
});

test('crm-ops#1 crm prune-images --confirm 要经办人、记审计（#356 审查 crm-review#92 🟡2）：没 --operator / 不在名单 → 退出码 1、不删、不记审计；Amos → 删了、队列里有一条 prune-images 审计', () => {
  for (const [args, why, fake] of [
    [['prune-images', '--confirm'], /--operator 必填/, sys()],
    [['prune-images', '--operator', 'Bob', '--confirm'], /--operator 和允许名单/, sys()],
    [['prune-images', '--operator', 'Amos', '--confirm'], /登录名 bob 不在允许名单里/, sys({ luid: '1001', logs: { 70: accepted('bob', FP_BOB) } })],
  ]) {
    const home = pruneHome([REL_PREV, REL_CUR]);
    const d = pruneDocker(pruneFixture());
    const r = crm(args, fake, d, { CRM_HOME: home });
    assert.equal(r.status, 1, `${args.join(' ')}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, why);
    assert.equal(d.ids().length, 10, '一个都没删');
    assert.equal(d.calls().split('\n').filter((l) => l.startsWith('image rm')).length, 0);
    const files = readdirSync(home).filter((f) => f === '.ops-queue' || f.startsWith('.ops-pend.'));
    const lines = files.flatMap((f) => readFileSync(join(home, f), 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l)));
    assert.equal(lines.filter((x) => x.path === '/internal/ops/server-audit').length, 0, '没记服务器命令审计');
  }
  const home = pruneHome([REL_PREV, REL_CUR]);
  const d = pruneDocker(pruneFixture());
  const r = crm(['prune-images', '--operator', 'Amos', '--confirm'], sys(), d, { CRM_HOME: home });
  assert.equal(r.status, 0, r.stdout + r.stderr);
  assert.deepEqual(d.ids(), [100, 102, 103, 203, 301, 302, 303, 304].map(pid).sort());
  const audit = readFileSync(join(home, '.ops-queue'), 'utf8').split('\n').filter(Boolean).map((l) => JSON.parse(l)).filter((x) => x.path === '/internal/ops/server-audit');
  assert.equal(audit.length, 1, '队列里有一条服务器命令审计');
  const body = audit[0].body;
  assert.equal(body.command, 'prune-images');
  assert.equal(body.operator, 'Amos');
  assert.match(body.detail, /删掉 2 个、1 个删不掉；删之前剩余 \S+，删之后剩余 \S+/);
});

test('crm-ops#1 清旧镜像：读不到容器列表 → 不删；只列出（crm prune-images 不带 --confirm）→ 不删', () => {
  const home = pruneHome([REL_PREV, REL_CUR]);
  const d = pruneDocker(pruneFixture(), { failPs: true });
  const r = prune(home, d);
  assert.equal(r.status, 0);
  assert.match(r.stdout, /读不到容器列表，这次不清理旧镜像/);
  assert.equal(d.ids().length, 10);
  const d2 = pruneDocker(pruneFixture());
  const r2 = prune(home, d2, '1 1');
  assert.match(r2.stdout, /要删 sha256:00000000000/);
  assert.match(r2.stdout, /确认就加 --confirm 再执行一次/);
  assert.equal(d2.ids().length, 10);
});

test('crm-ops#1 update：健康检查通过、记下这一版之后调 prune_old_images，失败也不影响 update 的结果；prune-images 要 root', () => {
  const src = readFileSync(CRM, 'utf8');
  const body = src.slice(src.indexOf('\ncmd_update() {'), src.indexOf('\n}\n', src.indexOf('\ncmd_update() {')));
  const a = body.indexOf('record_release "${svcs[@]}"'), b = body.indexOf('prune_old_images || true');
  assert.ok(a > 0 && b > a, 'update 里记下这一版之后调 prune_old_images || true');
  assert.ok(body.indexOf('say "更新完成，健康检查通过"') < b, '健康检查通过之后才清');
  // update 整条跑一遍：清镜像这一步 docker image rm 失败，update 照样退出码 0
  const home = homeWithEnv({});
  const d = fakeDocker('crm-crm-app-1\n', resolved(), { fail: 'image rm' });
  assert.equal(update(home, d).status, 0);
  const d2 = fakeDocker('crm-crm-app-1\n');
  const r = asRoot(['prune-images'], { CRM_HOME: home, PATH: `${d2.bin}:${process.env.PATH}` }, 'return 1');
  assert.equal(r.status, 2);
  assert.equal(d2.calls(), '', '不是 root（只列出也要 root）：一次 docker 都没调');
});

// crm-leftover#1（#356 审查 crm-review#93 🟢1）：选项写在最后、后面没跟值——原来 `shift 2 || true` 一个参数都不移，while 循环空转（rollback、prune-images 等 9 个子命令 14 处）
const NEED_VALUE = [
  ['rollback', '--operator'],
  ['prune-images', '--operator'],
  ['prune-images', '--confirm', '--operator'],
  ['reset-2fa', 'sa1@example.test', '--operator'],
  ['reset-2fa', 'sa1@example.test', '--operator', 'Amos', '--reason'],
  ['admin-init', '--email'],
  ['admin-init', '--email', 'a@example.test', '--name'],
  ['admin-init', '--operator'],
  ['nightly', 'rerun', '2027-01-01', '--from'],
  ['nightly', 'rerun', '2027-01-01', '--operator'],
  ['update-compose', '--operator'],
  ['update', '--resume', '--operator'],
  ['restore', '--operator'],
  ['restore', '--operator', 'Amos', '--until'],
  ['restore-confirm', '--operator'],
];

test('crm-leftover#1 选项后面没跟值（写在最后）：报"后面要跟一个值"、退出码 2、不空转，也没动 docker', () => {
  for (const args of NEED_VALUE) {
    const d = fakeDocker();
    const r = spawnSync('bash', ['-c', 'source "$1"; source "$2"; shift 2; main "$@"', '_', CRM, sys(), ...args], {
      env: { ...process.env, ...CLEAN_ENV, PATH: `${d.bin}:${process.env.PATH}` },
      encoding: 'utf8',
      timeout: 10_000,
    });
    assert.equal(r.error?.code, undefined, `${args.join(' ')}：10 秒没结束（循环空转）`);
    assert.equal(r.status, 2, `${args.join(' ')}：${r.stdout}${r.stderr}`);
    assert.match(r.stdout, new RegExp(`选项 ${args.at(-1)} 后面要跟一个值`), args.join(' '));
    assert.equal(d.calls(), '', `${args.join(' ')}：报错前不该调 docker`);
  }
});

test('crm-leftover#1 测试里不写死当前 TOOL_SERIAL（按 TV_CUR 推；"写死会涨的数"第 3 次，升版本号时用例跟着坏）', () => {
  const src = readFileSync(new URL(import.meta.url), 'utf8');
  for (const n of [TV_CUR]) assert.ok(!new RegExp(`TOOL_SERIAL=${n}(?![0-9])`).test(src), `测试里写死了 TOOL_SERIAL=${n}，改成按 TV_CUR 推`);
});

test('crm-leftover#1 deploy/crm 里不再有 `shift 2 || true`（只剩一个参数时不移、循环空转）；取值的选项没跟值一律 need_value', () => {
  const src = readFileSync(CRM, 'utf8');
  assert.equal(src.split('shift 2 || true').length - 1, 0);
  // 14 处都在上面 NEED_VALUE 的用例里（9 个子命令，每个取值选项一条）
  assert.equal(src.split('shift 2 || need_value "$1"').length - 1, 14);
});
