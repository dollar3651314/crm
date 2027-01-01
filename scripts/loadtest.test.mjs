// scripts/loadtest/ 的用例（第 8 批 B8-4）：造数、压测只对非生产配置、本机构建的整套；生产 / 测试服配置拒绝且不碰库；造数可重复、按规模缩放；
// 接口清单盖住后台列表；报告格式（小规模标记、容器里看到的限制）；并发按 web 的单地址连接数分到几个 k6 容器。
// 跑法：node --test scripts/loadtest.test.mjs（不要 docker：真 docker 换成 PATH 里的假 docker，记下每次调用）
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { createServer } from 'node:http';
import { createServer as createHttpsServer, request as httpsRequest } from 'node:https';
import { createDecipheriv, createHash } from 'node:crypto';
import { chmodSync, existsSync, mkdtempSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { NON_PROD, containerRefusal, envRefusal, javaNonProd, profileRefusal } from './loadtest/guard.mjs';
import { DISABLED_BCRYPT, FULL, LAUNCHED_FILE, LAUNCHED_SQL, MARK_DOMAIN, checkChar, installDir as installDirOf, prodReason, customerNo, generateAll, parseArgs as seedArgs, plan, rng, target } from './loadtest/seed.mjs';
import { ERR_LIMIT, P95_LIMIT_MS, mergeSummaries, parseSummary, render, verdict } from './loadtest/report.mjs';
import { ADMIN_OFF_SQL, CLEAR_RL_LUA, K6_IMAGE, K6_LABEL, LIMITS_SH, MAX_VUS, PASSWORD, PASSWORD_BCRYPT, PER_IP_LIMIT, PER_SHARD, adminOnSql, baseRefusal, clearRateLimits, encryptTotp, fillEndpoints, parseArgs as runArgs, pinnedFetch, prelaunchWeb, shardVus, totp } from './loadtest/run.mjs';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');
const read = (p) => readFileSync(join(ROOT, p), 'utf8');

// ---------- 生产 / 测试服配置拒绝 ----------
const inspectOf = ({ files = '/w/deploy/compose.yml,/w/deploy/compose.build.yml', profile = 'e2e' } = {}) => ({
  Config: { Labels: { 'com.docker.compose.project.config_files': files }, Env: ['A=1', ...(profile === null ? [] : [`SPRING_PROFILES_ACTIVE=${profile}`])] },
});

test('profile：和 ProductionGuard 一样默认按生产对待', () => {
  for (const ok of ['e2e', 'dev', 'test', 'staging', 'e2e,foo', ' staging , x ']) assert.equal(profileRefusal(ok), null, ok);
  for (const bad of ['', undefined, 'prod', 'prod,e2e', 'e2e,prod', 'foo', 'Staging', 'production']) assert.ok(profileRefusal(bad), String(bad));
});

test('非生产名单和 Java ProductionGuard.NON_PROD 逐字一致', () => {
  const java = javaNonProd(read('crm-app/src/main/java/app/crm/common/guard/ProductionGuard.java'));
  assert.ok(java, '读不到 Java 的 NON_PROD');
  assert.deepEqual([...java].sort(), [...NON_PROD].sort());
});

test('环境：项目名要显式给，docker 只许本机', () => {
  assert.match(envRefusal({}), /CRM_LOADTEST_PROJECT/);
  assert.equal(envRefusal({ CRM_LOADTEST_PROJECT: 'b' }), null);
  assert.equal(envRefusal({ CRM_LOADTEST_PROJECT: 'b', DOCKER_HOST: 'unix:///var/run/docker.sock' }), null);
  for (const h of ['tcp://10.0.0.5:2375', 'ssh://root@server', 'unix:///tmp/other.sock']) assert.match(envRefusal({ CRM_LOADTEST_PROJECT: 'b', DOCKER_HOST: h }), /不是本机/, h);
});

test('容器：生产编排、生产 profile 拒绝', () => {
  assert.match(containerRefusal(null), /找不到/);
  assert.match(containerRefusal(inspectOf({ files: '/opt/crm/compose.prod.yml', profile: 'e2e' })), /生产编排/);
  assert.match(containerRefusal(inspectOf({ profile: 'prod' })), /prod/);
  assert.match(containerRefusal(inspectOf({ profile: null })), /按生产对待/);
  assert.equal(containerRefusal(inspectOf()), null);
});

// 假 docker：按服务名回容器号，inspect 回给定的结果，其余调用记下来（核"被拒后没碰库"）
function fakeDocker(inspect, { withMysql = true, counts = null } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'lt-docker-'));
  const log = join(dir, 'calls.log');
  writeFileSync(join(dir, 'inspect.json'), JSON.stringify([inspect]));
  if (counts !== null) writeFileSync(join(dir, 'counts.txt'), counts);
  writeFileSync(join(dir, 'docker'), `#!/bin/sh
printf '%s\\n' "$*" >> "${log}"
case "$*" in
  *service=crm-app*) echo app1 ;;
  *service=mysql*) ${withMysql ? 'echo my1' : 'true'} ;;
  *service=*) true ;;
  "inspect app1") cat "${join(dir, 'inspect.json')}" ;;
  "exec -i my1 "*) ${counts !== null ? `cat >> "${join(dir, 'stdin.log')}"; cat "${join(dir, 'counts.txt')}"` : 'echo "假 docker 不该 exec" >&2; exit 97'} ;;
  *) echo "假 docker 不该被这样调：$*" >&2; exit 97 ;;
esac
`);
  chmodSync(join(dir, 'docker'), 0o755);
  return { dir, stdin: () => { try { return readFileSync(join(dir, 'stdin.log'), 'utf8'); } catch { return ''; } }, calls: () => { try { return readFileSync(log, 'utf8').trim().split('\n').filter(Boolean); } catch { return []; } } };
}
const runVia = (d) => (args, input) => spawnSync(join(d.dir, 'docker'), args, { encoding: 'utf8', input }).stdout;
const runScript = (script, args, d, env = {}) => spawnSync(process.execPath, [join(ROOT, 'scripts/loadtest', script), ...args], {
  encoding: 'utf8', env: { PATH: `${d.dir}:${process.env.PATH}`, CRM_TOTP_KEY: Buffer.alloc(32, 7).toString('base64'), ...env },
});

const REFUSED = [
  ['生产机（生产编排 + prod）', { files: '/opt/crm/compose.prod.yml,/opt/crm/compose.public.yml', profile: 'prod' }, /生产机.*prod.*--pre-launch/],
  ['生产编排被改成 e2e profile', { files: '/opt/crm/compose.prod.yml', profile: 'e2e' }, /生产编排.*--pre-launch/],
  ['测试服（crm install 的 compose.yml，staging，不是本机构建）', { files: '/opt/crm/compose.yml', profile: 'staging' }, /compose\.build\.yml.*测试服、生产机都不造数/],
  ['本机构建但带了 prod', { profile: 'e2e,prod' }, /prod profile.*--pre-launch/],
  ['本机构建但没带 profile', { profile: null }, /按生产对待/],
];

for (const [name, cfg, why] of REFUSED) {
  test(`造数拒绝运行：${name}——退出码 2、说明原因、没进 mysql`, () => {
    const d = fakeDocker(inspectOf(cfg));
    const r = runScript('seed.mjs', ['--scale', '0.001'], d, { CRM_LOADTEST_PROJECT: 'crm' });
    assert.equal(r.status, 2, r.stdout + r.stderr);
    assert.match(r.stderr, /不造数/);
    assert.match(r.stderr, why);
    assert.ok(d.calls().length > 0, '确实问过 docker');
    assert.ok(!d.calls().some((c) => /^exec /.test(c)), `被拒后不该 exec 进容器：${d.calls().join(' | ')}`);
    assert.doesNotMatch(r.stdout, /造数：/);
  });
  test(`压测拒绝运行：${name}——退出码 2、没进 mysql、没起 k6`, () => {
    const d = fakeDocker(inspectOf(cfg));
    const r = runScript('run.mjs', ['--smoke'], d, { CRM_LOADTEST_PROJECT: 'crm' });
    assert.equal(r.status, 2, r.stdout + r.stderr);
    assert.match(r.stderr, /不压测/);
    assert.match(r.stderr, why);
    assert.ok(!d.calls().some((c) => /^(exec|run) /.test(c)), d.calls().join(' | '));
  });
}

test('造数拒绝运行：没给项目名、docker 连远端——一次 docker 都不调', () => {
  for (const env of [{}, { CRM_LOADTEST_PROJECT: 'crm', DOCKER_HOST: 'ssh://root@prod' }]) {
    const d = fakeDocker(inspectOf());
    const r = runScript('seed.mjs', [], d, env);
    assert.equal(r.status, 2, r.stderr);
    assert.deepEqual(d.calls(), []);
  }
});

test('本机构建的非生产整套：target 放行（对照组，证明上面被拒不是因为假 docker 不全）', () => {
  const d = fakeDocker(inspectOf());
  const calls = [];
  const run = (args) => {
    calls.push(args.join(' '));
    const r = spawnSync(join(d.dir, 'docker'), args, { encoding: 'utf8' });
    return r.stdout;
  };
  assert.deepEqual(target({ CRM_LOADTEST_PROJECT: 'crm' }, run), { app: 'app1', mysql: 'my1' });
  const d2 = fakeDocker(inspectOf(), { withMysql: false });
  assert.match(target({ CRM_LOADTEST_PROJECT: 'crm' }, (a) => spawnSync(join(d2.dir, 'docker'), a, { encoding: 'utf8' }).stdout).refusal, /没有 mysql/);
});

// ---------- 生产机：未上线 + --pre-launch 才放行，已上线一律拒（prod-blockers② / Q3） ----------
// 生产机真实的样子：crm install --production 把 compose.prod.yml 复制成安装目录的 compose.yml，.env 里 CRM_DEPLOY=production，profile 写死 prod
const PROD = (dir) => inspectOf({ files: `${dir}/compose.yml,${dir}/compose.public.yml`, profile: 'prod' });
const installDir = () => {
  const dir = mkdtempSync(join(tmpdir(), 'lt-install-'));
  writeFileSync(join(dir, '.env'), 'CRM_DEPLOY=production\nCRM_WEB_PUBLIC=1\n');
  return dir;
};

test('认生产机：prod profile、编排文件叫 compose.prod.yml、安装目录 .env 有 CRM_DEPLOY=production，任一条都算；测试服、本机构建都不是', () => {
  const none = () => null;
  assert.match(prodReason(inspectOf({ files: '/opt/crm/compose.yml', profile: 'prod' }), '/opt/crm/compose.yml', none), /prod profile/);
  assert.match(prodReason(inspectOf({ profile: 'e2e' }), '/w/deploy/compose.prod.yml', none), /生产编排/);
  const envOf = (text) => (p) => (p === '/opt/crm/.env' ? text : null);
  assert.match(prodReason(inspectOf({ profile: 'staging' }), '/opt/crm/compose.yml,/opt/crm/compose.public.yml', envOf('A=1\nCRM_DEPLOY=production\n')), /CRM_DEPLOY=production/);
  assert.equal(prodReason(inspectOf({ profile: 'staging' }), '/opt/crm/compose.yml,/opt/crm/compose.public.yml', envOf('CRM_DEPLOY=\nX=production\n')), null, '测试服');
  assert.equal(prodReason(inspectOf(), '/w/deploy/compose.yml,/w/deploy/compose.build.yml', none), null, '本机构建');
  assert.equal(installDirOf('/opt/crm/compose.yml,/opt/crm/compose.public.yml'), '/opt/crm');
});

test('生产机 · 未上线 + --pre-launch：放行（没有上线标记、库里只有压测数据）；只查了一次库、查的是只读 SELECT', () => {
  const dir = installDir();
  const d = fakeDocker(PROD(dir), { counts: '0\t0\t0\t0\n' });
  assert.deepEqual(target({ CRM_LOADTEST_PROJECT: 'crm' }, runVia(d), { preLaunch: true }), { app: 'app1', mysql: 'my1', prod: true });
  assert.equal(d.calls().filter((c) => /^exec /.test(c)).length, 1, d.calls().join(' | '));
  assert.equal(d.stdin(), LAUNCHED_SQL);
  assert.equal(LAUNCHED_SQL, "SELECT (SELECT COUNT(*) FROM customer WHERE email_lc NOT LIKE '%@loadtest.invalid'), (SELECT COUNT(*) FROM fund_tx WHERE tx_no NOT LIKE 'LT%'),"
    + " (SELECT COUNT(*) FROM staff WHERE email_lc NOT LIKE '%@loadtest.invalid'), (SELECT COUNT(*) FROM admin_ip_allow WHERE note NOT LIKE 'loadtest%');\n");
});

const PROD_REFUSED = [
  ['生产机 · 没带 --pre-launch', [], null, null, /生产机.*prod profile.*--pre-launch/, 0],
  ['生产机 · 已上线（有上线标记）', ['--pre-launch'], 'marker', '0\t0\t0\t0\n', /已上线.*LAUNCHED/, 0],
  ['生产机 · 已上线（库里有真实客户）', ['--pre-launch'], null, '3\t0\t0\t0\n', /已上线.*3 个压测以外的客户/, 1],
  ['生产机 · 已上线（库里有真实入金）', ['--pre-launch'], null, '0\t5\t0\t0\n', /已上线.*5 笔压测以外的资金单/, 1],
  ['生产机 · 已上线（有首位超管等压测以外的员工）', ['--pre-launch'], null, '0\t0\t1\t0\n', /已上线.*1 个压测以外的员工/, 1],
  ['生产机 · 已上线（后台 IP 白名单有压测以外的行）', ['--pre-launch'], null, '0\t0\t0\t2\n', /已上线.*白名单 2 行压测以外的/, 1],
  ['生产机 · 查不出（旧的两列输出）', ['--pre-launch'], null, '0\t0\n', /按已上线对待/, 1],
  ['生产机 · 查不出有没有真实客户', ['--pre-launch'], null, 'ERROR 1045\n', /按已上线对待/, 1],
];
for (const [name, flags, marker, counts, why, selects] of PROD_REFUSED) {
  for (const [script, words, extra] of [['seed.mjs', /不造数/, ['--scale', '0.001']], ['run.mjs', /不压测/, ['--smoke']]]) {
    test(`${script === 'seed.mjs' ? '造数' : '压测'}拒绝运行：${name}——退出码 2、说明原因、最多只读查一次库、没写库没起 k6`, () => {
      const dir = installDir();
      if (marker) writeFileSync(join(dir, LAUNCHED_FILE), '2026-12-23T00:00:00Z\n');
      const d = fakeDocker(PROD(dir), { counts });
      const r = runScript(script, [...extra, ...flags], d, { CRM_LOADTEST_PROJECT: 'crm' });
      assert.equal(r.status, 2, r.stdout + r.stderr);
      assert.match(r.stderr, words);
      assert.match(r.stderr, why);
      const execs = d.calls().filter((c) => /^(exec|run) /.test(c));
      assert.equal(execs.length, selects, execs.join(' | '));
      assert.equal(d.stdin(), selects ? LAUNCHED_SQL : '', '只许那一句只读查询');
    });
  }
}

test('测试服、本机构建的整套带 --pre-launch：拒（这个开关只给生产机），一次 exec 都没有；不带时测试服照旧拒、本机构建照旧放行', () => {
  for (const cfg of [{ files: '/opt/crm/compose.yml', profile: 'staging' }, {}]) {
    const d = fakeDocker(inspectOf(cfg), { counts: '0\t0\t0\t0\n' });
    assert.match(target({ CRM_LOADTEST_PROJECT: 'crm' }, runVia(d), { preLaunch: true }).refusal, /--pre-launch 只用于生产机/);
    assert.ok(!d.calls().some((c) => /^exec /.test(c)), d.calls().join(' | '));
    const r = runScript('seed.mjs', ['--pre-launch'], d, { CRM_LOADTEST_PROJECT: 'crm' });
    assert.equal(r.status, 2, r.stderr);
    assert.match(r.stderr, /--pre-launch 只用于生产机/);
  }
  const ts = fakeDocker(inspectOf({ files: '/opt/crm/compose.yml', profile: 'staging' }));
  assert.match(target({ CRM_LOADTEST_PROJECT: 'crm' }, runVia(ts)).refusal, /测试服、生产机都不造数/);
  const lb = fakeDocker(inspectOf());
  assert.deepEqual(target({ CRM_LOADTEST_PROJECT: 'crm' }, runVia(lb)), { app: 'app1', mysql: 'my1' });
});

test('生产机 · 找不到安装目录（crm-app 没有编排文件标签）：按已上线对待，一次 exec 都没有', () => {
  const d = fakeDocker(inspectOf({ files: '', profile: 'prod' }), { counts: '0\t0\t0\t0\n' });
  assert.match(target({ CRM_LOADTEST_PROJECT: 'crm' }, runVia(d), { preLaunch: true }).refusal, /找不到安装目录.*按已上线对待/);
  assert.ok(!d.calls().some((c) => /^exec /.test(c)), d.calls().join(' | '));
});

test('参数：--pre-launch 两个脚本都认', () => {
  assert.equal(seedArgs(['--pre-launch']).preLaunch, true);
  assert.equal(runArgs(['--pre-launch']).preLaunch, true);
  assert.equal(runArgs([]).preLaunch, false);
});

test('压测目标只许本机地址', () => {
  for (const ok of ['http://127.0.0.1:8081', 'http://localhost:8081']) assert.equal(baseRefusal(ok), null, ok);
  for (const bad of ['https://crm.example.com', 'http://10.0.0.5:8081', 'http://127.0.0.1.example.com']) assert.ok(baseRefusal(bad), bad);
});

// ---------- 造数：可重复、规模参数化、只造假数据 ----------
const small = (o = {}) => plan({ scale: 0.001, months: 1, endDay: '2026-12-22', ...o });
const BASES = { staff: 1, customer: 1, wallet: 1, ib_node: 1, login: 990000000, deal: 1 };
const hash = (s) => createHash('sha256').update(s).digest('hex');

test('造数可重复：同参数同种子逐字节相同；换种子、换截止日就不同', () => {
  const a = generateAll(small(), BASES);
  assert.equal(hash(a.sql), hash(generateAll(small(), BASES).sql));
  assert.notEqual(hash(a.sql), hash(generateAll(small({ seed: 7 }), BASES).sql));
  assert.notEqual(hash(a.sql), hash(generateAll(small({ endDay: '2026-12-21' }), BASES).sql));
  const r1 = rng(5);
  const r2 = rng(5);
  for (let i = 0; i < 5; i++) assert.equal(r1(), r2());
});

test('规模：按 scale 乘、至少 1，月数不缩；参数越界拒绝', () => {
  const p = plan({ scale: 1, endDay: '2026-12-22' });
  assert.equal(p.customers, FULL.customers);
  assert.equal(p.dealsPerDay, FULL.dealsPerDay);
  assert.equal(p.months, 12);
  assert.ok(p.days >= 365 && p.days <= 366, p.days);
  const s = small();
  assert.equal(s.customers, 20);
  assert.equal(s.ibs, 2);
  assert.equal(s.dealsPerDay, 200);
  assert.equal(plan({ scale: 0.00001, endDay: '2026-12-22' }).ibs, 1);
  const { counts } = generateAll(s, BASES);
  assert.equal(counts.customer, 20);
  assert.equal(counts.mt_account, 40);
  assert.equal(counts.deal_copy, 200 * s.days);
  assert.equal(counts.audit_log, 5 * s.days);
  for (const bad of [{ scale: 0 }, { scale: 1.5 }, { scale: Number.NaN }, { months: 0 }, { months: 25 }]) assert.throws(() => plan({ endDay: '2026-12-22', ...bad }), JSON.stringify(bad));
  assert.throws(() => seedArgs(['--nope']));
  assert.deepEqual(seedArgs(['--scale', '0.5', '--months', '3', '--sql-only']), { scale: 0.5, months: 3, sqlOnly: true });
});

test('只造假数据：邮箱都在 .invalid 域、密码哈希对不上任何密码、单号 LT 开头、客户号是合法格式且 CZZ 开头', () => {
  const { sql } = generateAll(small(), BASES);
  const mails = sql.match(/'[^',\s]+@[^',\s]+'/g) ?? [];
  assert.ok(mails.length > 0);
  for (const m of mails) assert.ok(m.endsWith(`@${MARK_DOMAIN}'`), m);
  assert.doesNotMatch(sql, /\$2a\$10\$oe\.h/, '造数不带能登录的密码（压测时 run.mjs 才给压测管理员设）');
  const nos = [...sql.matchAll(/'(C[0-9A-Z]{11})'/g)].map((m) => m[1]);
  assert.equal(new Set(nos).size, 20);
  for (const n of nos) {
    assert.ok(n.startsWith('CZZ'), n);
    assert.equal(checkChar(n.slice(1, 11)), n[11], n);
  }
  // 校验字符和 crm-app CustomerNoTest 的已知值一致
  assert.equal(checkChar('8M3QZ7KD2X'), '6');
  assert.equal(customerNo(0), 'CZZ000000002');
  assert.match(sql, /'LTWIT\d{8}\d{9}'|'LTDEP\d{8}\d{9}'/);
});

// ---------- 压测管理员只在压测时在职（crm-prod-loadtest-flow#1：生产机上压测在建首位超管之前，在职的压测超管会挡住 crm admin-init） ----------
test('造数：压测管理员造出来是停用的（超管、@loadtest.invalid）；销售照旧在职', () => {
  const { sql } = generateAll(small(), BASES);
  assert.match(sql, new RegExp(`'lt-admin@${MARK_DOMAIN}','压测管理员',\\(SELECT id FROM role WHERE code = 'sa'\\),'DISABLED'`));
  assert.doesNotMatch(sql, /'lt-admin@[^']+','压测管理员',\(SELECT id FROM role WHERE code = 'sa'\),'ACTIVE'/);
  assert.match(sql, /'lt-sales-0@[^']+','压测销售 0',\(SELECT id FROM role WHERE code = 'sl'\),'ACTIVE'/);
});

test('压测管理员：启用那句只认数字编号和十六进制密文；停用那句停用、换回对不上的密码哈希、清 2FA，只动压测管理员这一行', () => {
  assert.match(adminOnSql(7, 'ab12'), /^UPDATE staff SET status = 'ACTIVE', password_hash = '\$2a\$10\$oe\.h.*UNHEX\('ab12'\).* WHERE id = 7;$/);
  assert.throws(() => adminOnSql('7 OR 1=1', 'ab'));
  assert.throws(() => adminOnSql(7, "ab'); DROP TABLE staff; --"));
  assert.equal(ADMIN_OFF_SQL, `UPDATE staff SET status = 'DISABLED', password_hash = '${DISABLED_BCRYPT}', totp_secret_enc = NULL, failed_count = 0, locked_until = NULL WHERE email_lc = 'lt-admin@${MARK_DOMAIN}';`);
  assert.notEqual(DISABLED_BCRYPT, PASSWORD_BCRYPT);
});

test('crm loadtest finish 停用压测管理员用的 SQL 和 run.mjs 的 ADMIN_OFF_SQL 逐字相同；crm-app 认压测账号的域名和 MARK_DOMAIN 一样', () => {
  const crm = read('deploy/crm');
  const line = crm.split('\n').find((l) => l.startsWith('LOADTEST_ADMIN_OFF_SQL='));
  assert.ok(line, 'deploy/crm 里要有 LOADTEST_ADMIN_OFF_SQL=');
  assert.equal(line.slice('LOADTEST_ADMIN_OFF_SQL='.length), `"${ADMIN_OFF_SQL.replaceAll('$', '\\$')}"`);
  const java = read('crm-app/src/main/java/app/crm/admin/auth/StaffAuthRepo.java');
  assert.ok(java.includes(`static final String LOADTEST_DOMAIN = "${MARK_DOMAIN}";`));
});

// ---------- 接口清单 ----------
test('接口清单盖住后台的列表（L1～L23，除了跳过的），路径在页面源码里出现', () => {
  const cat = JSON.parse(read('scripts/loadtest/endpoints.json'));
  const lists = JSON.parse(read('web/admin/src/config/listCatalog.json')).lists;
  const skipped = new Set(Object.keys(cat.skipped));
  assert.deepEqual([...skipped].sort(), ['L16', 'L17', 'L18'], '跳过的要在项目索引第 9 节写理由');
  const covered = new Set(cat.endpoints.map((e) => e.id.split('-')[0]).filter((x) => /^L\d+$/.test(x)));
  for (const l of lists) if (!skipped.has(l.id)) assert.ok(covered.has(l.id), `${l.id} ${l.name} 没压`);
  for (const id of ['D-customer', 'D-withdrawal', 'D-ib']) assert.ok(cat.endpoints.some((e) => e.id === id), id);
  const src = lists.flatMap((l) => l.files).map((f) => read(f)).join('\n');
  for (const e of cat.endpoints) {
    assert.match(e.path, /^\/api\/admin\//, e.id);
    const stem = e.path.replace(/^\/api\/admin/, '').split('?')[0].replace(/\{\w+\}.*$/, '').replace(/\/$/, '');
    assert.ok(src.includes(stem), `${e.id} 的 ${stem} 在 listCatalog 登记的页面源码里找不到`);
  }
  assert.equal(new Set(cat.endpoints.map((e) => e.id)).size, cat.endpoints.length, '编号不重复');
});

test('填编号：缺哪个就去掉用到它的接口', () => {
  const eps = [{ id: 'a', path: '/x' }, { id: 'b', path: '/c/{customerId}' }, { id: 'c', path: '/i/{ibNo}/s' }];
  const r = fillEndpoints(eps, { customerId: '5', ibNo: null });
  assert.deepEqual(r.endpoints, [{ id: 'a', path: '/x' }, { id: 'b', path: '/c/5' }]);
  assert.deepEqual(r.dropped, ['c']);
});

// ---------- 压测参数、并发分片 ----------
test('压测参数：并发 1～32（web 全站 32 个连接）、时长格式、smoke 和 formal 互斥', () => {
  assert.deepEqual(runArgs([]), { vus: 20, duration: '5m', out: 'loadtest-report.md', smoke: false, formal: false, preLaunch: false });
  assert.equal(MAX_VUS, 32);
  for (const bad of [['--vus', '0'], ['--vus', '33'], ['--vus', '2.5'], ['--duration', '5'], ['--duration', '1d'], ['--smoke', '--formal'], ['--x'], ['--vus']]) assert.throws(() => runArgs(bad), bad.join(' '));
});

test('并发分片：每个 k6 容器不超过 10 个（web 按来源地址最多 16 个连接），合计等于要的并发', () => {
  assert.equal(PER_SHARD, 10);
  const nginx = read('web/nginx.conf');
  const perIp = Number(/limit_conn crm_api_ip (\d+);/.exec(nginx)[1]);
  const all = Number(/limit_conn crm_admin_all (\d+);/.exec(nginx)[1]);
  assert.ok(PER_SHARD < perIp, `每片 ${PER_SHARD} 要小于 web 的单地址上限 ${perIp}`);
  const perIpAll = [...nginx.matchAll(/limit_conn crm_api_ip (\d+);/g)].map((m) => Number(m[1]));
  assert.ok(perIpAll.length > 0 && perIpAll.every((n) => n === PER_IP_LIMIT), `报告里写的单地址上限 ${PER_IP_LIMIT} 要和 nginx.conf 每处一致：${perIpAll}`);
  assert.equal(MAX_VUS, all, '并发上限跟 web 的全站上限走');
  for (let v = 1; v <= MAX_VUS; v++) {
    const s = shardVus(v);
    assert.equal(s.reduce((a, b) => a + b, 0), v);
    assert.ok(Math.max(...s) <= PER_SHARD && Math.max(...s) - Math.min(...s) <= 1, `${v} → ${s}`);
  }
  assert.deepEqual(shardVus(20), [10, 10]);
});

test('k6 镜像钉了 digest；压测管理员的密码和 e2e 同一个假密码', () => {
  assert.match(K6_IMAGE, /^grafana\/k6:[\d.]+@sha256:[0-9a-f]{64}$/);
  const be = read('e2e/support/backend.ts');
  assert.ok(be.includes(`E2E_PASSWORD = '${PASSWORD}'`));
  assert.ok(be.includes(`'${PASSWORD_BCRYPT}'`));
});

test('2FA：加密格式和 crm-app 一样（AES-256-GCM，nonce‖密文‖tag，AAD staff:<id>）；TOTP 是 RFC 6238 的值', () => {
  const key = Buffer.alloc(32, 3);
  const secret = Buffer.from('12345678901234567890');
  const enc = encryptTotp(key.toString('base64'), 42, secret);
  const d = createDecipheriv('aes-256-gcm', key, enc.subarray(0, 12));
  d.setAAD(Buffer.from('staff:42'));
  d.setAuthTag(enc.subarray(enc.length - 16));
  assert.deepEqual(Buffer.concat([d.update(enc.subarray(12, enc.length - 16)), d.final()]), secret);
  // RFC 6238 附录 B（SHA1，T = 59 s → 94287082 的后 6 位）
  assert.equal(totp(secret, 1), '287082');
});

// ---------- 报告 ----------
const sum = (eps, total = {}) => ({
  metrics: {
    http_req_duration: { values: { 'p(95)': 30, med: 10, max: 90, count: 100, avg: 12, ...total } },
    http_req_failed: { values: { rate: 0, passes: 0, fails: 100 } },
    ...Object.fromEntries(eps.flatMap(([id, p95, fail = 0, count = 50]) => [
      [`http_req_duration{ep:${id}}`, { values: { 'p(95)': p95, med: p95 / 2, max: p95 * 2, count, avg: p95 / 2 } }],
      [`http_req_failed{ep:${id}}`, { values: { rate: fail, passes: Math.round(fail * count), fails: count - Math.round(fail * count) } }],
    ])),
  },
});
const INFO = {
  when: '2026-12-23T00:00:00Z', smoke: true, scale: 0.001, params: '--scale 0.001', host: { cpus: 4, memGb: '15.7', os: 'Linux x' },
  limits: { 'crm-app': { nproc: '4', cpuMax: '-1 100000 (v1)', memMax: '331350016 (v1)' }, mysql: { nproc: '4', cpuMax: 'max 100000', memMax: '402653184' } },
  rows: { customer: 20 }, vus: 20, duration: '60s', base: 'http://172.31.250.10:80', shards: 2, split: [10, 10], perIp: 16,
};

test('报告：小规模标记、机器和容器里的限制、每个接口按 P95 从慢到快、慢接口单列', () => {
  const { markdown, verdict: v } = render(sum([['L1', 40], ['L5', 2500], ['L2', 20, 0.02]]), INFO);
  assert.match(markdown, /^# 压测报告（AC-35-08）——小规模，不代表正式结果$/m);
  assert.match(markdown, /\*\*小规模，不代表正式结果\*\*/);
  assert.match(markdown, /宿主机：4 核、内存 15\.7 GB/);
  assert.match(markdown, /\| crm-app \| 4 \| -1 100000 \(v1\) \| 331350016 \(v1\) \|/);
  assert.match(markdown, /\| mysql \| 4 \| max 100000 \| 402653184 \|/);
  assert.match(markdown, /库里行数：customer 20/);
  assert.match(markdown, /- 结论：[^\n]*\n- 已知限制：并发分 2 个 k6 容器跑（各 10 \/ 10 个并发），每个容器一个地址 = 假设真实用户来自不同地址；web 同一地址最多 16 个连接，超出 503（BUSY）/);
  assert.match(markdown, /多个 k6 容器的结果：请求数、错误率按次数合并/);
  const rows = markdown.split('\n').filter((l) => /^\| L\d/.test(l)).map((l) => l.split('|')[1].trim());
  assert.deepEqual(rows, ['L5', 'L1', 'L2']);
  assert.match(markdown, /## 慢的 \/ 出错的接口\n\n- L5：P95 2500 ms、错误率 0\.00%\n- L2：P95 20 ms、错误率 2\.00%/);
  assert.equal(v.pass, true, '总的达标（总 P95 30、错误率 0）——慢接口另列');
  // 正式规模、不是 smoke：没有小规模标记
  const formal = render(sum([['L1', 40]]), { ...INFO, smoke: false, scale: 1, shards: 1, split: [8], vus: 8 }).markdown;
  assert.match(formal, /^# 压测报告（AC-35-08）$/m);
  assert.doesNotMatch(formal, /小规模/);
  assert.match(formal, /已知限制：并发分 1 个 k6 容器跑（各 8 个并发）/);
  assert.doesNotMatch(formal, /多个 k6 容器的结果/);
  assert.match(render(sum([]), { ...INFO, smoke: false, scale: 0.5 }).markdown, /小规模，不代表正式结果/);
});

test('判定：总 P95 < 2 秒且错误率 < 1%，一个请求都没有不算达标', () => {
  assert.equal(P95_LIMIT_MS, 2000);
  assert.equal(ERR_LIMIT, 0.01);
  const r = (p95, failRate, count = 10) => verdict({ total: { p95, failRate, count } });
  assert.equal(r(1999, 0.0099).pass, true);
  assert.equal(r(2000, 0).pass, false);
  assert.equal(r(10, 0.01).pass, false);
  assert.equal(r(10, 0, 0).pass, false);
  assert.equal(r(undefined, 0).pass, false);
});

test('分片汇总：请求数、错误次数相加；P95 取最大（偏保守）', () => {
  const a = sum([['L1', 40, 0, 50]]);
  const b = sum([['L1', 70, 0.1, 50]], { 'p(95)': 80, count: 300 });
  const m = parseSummary(mergeSummaries([a, b]));
  assert.equal(m.total.count, 400);
  assert.equal(m.total.p95, 80);
  const l1 = m.eps.find((e) => e.id === 'L1');
  assert.equal(l1.count, 100);
  assert.equal(l1.p95, 70);
  assert.equal(l1.failRate, 5 / 100);
  assert.equal(mergeSummaries([a]), a);
});

test('限制读法：cgroup v2 和 v1 都认，读不到写 -', () => {
  assert.match(LIMITS_SH, /^nproc; /);
  assert.match(LIMITS_SH, /\/sys\/fs\/cgroup\/cpu\.max/);
  assert.match(LIMITS_SH, /cpu\.cfs_quota_us/);
  assert.match(LIMITS_SH, /\/sys\/fs\/cgroup\/memory\.max/);
  assert.match(LIMITS_SH, /memory\.limit_in_bytes/);
  const r = spawnSync('sh', ['-c', LIMITS_SH], { encoding: 'utf8' });
  assert.equal(r.status, 0);
  assert.equal(r.stdout.trim().split('\n').length, 3, r.stdout);
});

// ---- crm-prod-loadtest-flow#2 审查 🟡4：run.mjs 自己在 finally 里停用压测管理员（变异：去掉 finally 里那句 → 下面第一条红） ----
// 真跑 run.mjs（子进程），PATH 前面放一个假 docker（记下每次调用和标准输入，按调用回生产机未上线的样子）；
// web 的"网络地址"指向本机一个假后台（HTTPS，证书是给 LT_DOMAIN 签的自签证书）：登录第一步回 500（压测中途出错）或一直不回（等着发信号）。
// crm-a-batch#4 起生产机压测经 web 的 443（以前直连 crm-app 的 8080）
function fakeRun(webAddr, { ca = LT_CERT().certPath, domain = LT_DOMAIN } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'lt-fake-docker-'));
  const log = join(dir, 'calls.jsonl');
  writeFileSync(join(dir, 'docker'), `#!/usr/bin/env node
const fs = require('fs');
const args = process.argv.slice(2);
let input = '';
if (args[0] === 'exec') { try { input = fs.readFileSync(0, 'utf8'); } catch {} }
fs.appendFileSync(${JSON.stringify(log)}, JSON.stringify({ args, input }) + '\\n');
const svc = (args.join(' ').match(/com\\.docker\\.compose\\.service=([\\w-]+)/) || [])[1];
if (args[0] === 'ps') { process.stdout.write({ 'crm-app': 'app1\\n', mysql: 'mysql1\\n', web: 'web1\\n' }[svc] || ''); process.exit(0); }
if (args[0] === 'inspect' && args[1] === 'web1') { process.stdout.write(JSON.stringify([{ NetworkSettings: { Networks: { 'crm-net': { IPAddress: ${JSON.stringify(webAddr)} } } } }])); process.exit(0); }
if (args[0] === 'inspect' && args[1] === 'app1') {
  process.stdout.write(JSON.stringify([{ Config: { Env: ['SPRING_PROFILES_ACTIVE=prod'], Labels: { 'com.docker.compose.project.config_files': ${JSON.stringify(join(dir, 'compose.yml'))} } }, NetworkSettings: { Networks: { 'crm-net': { IPAddress: '172.31.250.200' } } } }]));
  process.exit(0);
}
if (args[0] === 'exec') {
  if (input.includes('NOT LIKE')) process.stdout.write('0\\t0\\t0\\t0\\n');
  else if (input.includes('SELECT id FROM staff')) process.stdout.write('7\\n');
  process.exit(0);
}
process.exit(0);
`);
  chmodSync(join(dir, 'docker'), 0o755);
  const calls = () => (existsSync(log) ? readFileSync(log, 'utf8').trim().split('\n').filter(Boolean).map((l) => JSON.parse(l)) : []);
  const sqls = () => calls().filter((c) => c.args[0] === 'exec').map((c) => c.input.trim());
  const start = () => spawn(process.execPath, [join(ROOT, 'scripts', 'loadtest', 'run.mjs'), '--pre-launch', '--smoke'], {
    env: { ...process.env, PATH: `${dir}:${process.env.PATH}`, CRM_LOADTEST_PROJECT: 'crm', CRM_TOTP_KEY: Buffer.alloc(32, 1).toString('base64'), DOCKER_HOST: '', CRM_LOADTEST_DOMAIN: domain, CRM_LOADTEST_CA: ca },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  return { calls, sqls, start };
}
/** 压测用的正式域名和它的自签证书（openssl 现场生成，只生成一次）：假 web 用它，run.mjs 只信它 */
const LT_DOMAIN = 'crm.lt.example.com';
let ltCert;
function LT_CERT(domain = LT_DOMAIN) {
  if (ltCert && ltCert.domain === domain) return ltCert;
  const dir = mkdtempSync(join(tmpdir(), 'lt-cert-'));
  const r = spawnSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1', '-subj', `/CN=${domain}`, '-addext', `subjectAltName=DNS:${domain}`, '-keyout', join(dir, 'key.pem'), '-out', join(dir, 'cert.pem')], { encoding: 'utf8' });
  assert.equal(r.status, 0, `openssl 生成自签证书失败：${r.stderr}`);
  const c = { domain, certPath: join(dir, 'cert.pem'), cert: readFileSync(join(dir, 'cert.pem')), key: readFileSync(join(dir, 'key.pem')) };
  if (domain === LT_DOMAIN) ltCert = c;
  return c;
}
/**
 * 和正式证书同形状的三级链（crm-a-batch#4#2，#292 复审 🔴1）：根（自签 CA）→ 中间（CA）→ 叶（domain）。
 * fullchain = 叶 + 中间、不含根（Let's Encrypt 的 fullchain.pem 就是这样）；web 发的也是叶 + 中间
 */
const chains = new Map();
function LT_CHAIN(domain = LT_DOMAIN, tag = 'a') {
  const k = `${domain}|${tag}`;
  if (chains.has(k)) return chains.get(k);
  const dir = mkdtempSync(join(tmpdir(), 'lt-chain-'));
  const f = (n) => join(dir, n);
  const ossl = (...a) => { const r = spawnSync('openssl', a, { encoding: 'utf8' }); assert.equal(r.status, 0, `openssl ${a[0]} 失败：${r.stderr}`); };
  writeFileSync(f('ca.ext'), 'basicConstraints=critical,CA:true\nkeyUsage=critical,keyCertSign,cRLSign\n');
  writeFileSync(f('leaf.ext'), `basicConstraints=critical,CA:false\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:${domain}\n`);
  ossl('req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '2', '-subj', `/CN=LT Root ${tag}`, '-addext', 'basicConstraints=critical,CA:true', '-addext', 'keyUsage=critical,keyCertSign,cRLSign', '-keyout', f('root.key'), '-out', f('root.pem'));
  ossl('req', '-newkey', 'rsa:2048', '-nodes', '-subj', `/CN=LT Intermediate ${tag}`, '-keyout', f('int.key'), '-out', f('int.csr'));
  ossl('x509', '-req', '-in', f('int.csr'), '-CA', f('root.pem'), '-CAkey', f('root.key'), '-CAcreateserial', '-days', '2', '-extfile', f('ca.ext'), '-out', f('int.pem'));
  ossl('req', '-newkey', 'rsa:2048', '-nodes', '-subj', `/CN=${domain}`, '-keyout', f('leaf.key'), '-out', f('leaf.csr'));
  ossl('x509', '-req', '-in', f('leaf.csr'), '-CA', f('int.pem'), '-CAkey', f('int.key'), '-CAcreateserial', '-days', '1', '-extfile', f('leaf.ext'), '-out', f('leaf.pem'));
  const full = Buffer.concat([readFileSync(f('leaf.pem')), readFileSync(f('int.pem'))]);
  writeFileSync(f('fullchain.pem'), full);
  const c = { domain, certPath: f('fullchain.pem'), cert: full, key: readFileSync(f('leaf.key')), root: readFileSync(f('root.pem')) };
  chains.set(k, c);
  return c;
}
/** 本机假 web（HTTPS，证书默认给 LT_DOMAIN）：reply(req, res)；返回 { addr（给 inspect 的 IPAddress：host:port/ ，run.mjs 拼上 :443 后按网址解析，端口取这里的）, close } */
async function fakeAdmin(reply, cert = LT_CERT()) {
  const srv = createHttpsServer({ cert: cert.cert, key: cert.key }, reply);
  await new Promise((r) => srv.listen(0, '127.0.0.1', r));
  return { addr: `127.0.0.1:${srv.address().port}/`, close: () => { srv.closeAllConnections?.(); srv.close(); } };
}
const done = (p) => new Promise((res) => { let out = ''; p.stdout.on('data', (b) => { out += b; }); p.stderr.on('data', (b) => { out += b; }); p.on('close', (code, signal) => res({ code, signal, out })); });

test('run.mjs：启用压测管理员之后压测出错（登录 500），finally 里自己停用它（ADMIN_OFF_SQL 是最后一句 SQL）', async () => {
  let hits = 0;
  const admin = await fakeAdmin((req, res) => { hits++; res.writeHead(500); res.end('{}'); });
  try {
    const f = fakeRun(admin.addr);
    const r = await done(f.start());
    assert.notEqual(r.code, 0, r.out);
    assert.equal(hits, 1, `登录打到了假 web（HTTPS、按域名核过证书）：${r.out}`);
    const sqls = f.sqls();
    const on = sqls.findIndex((x) => x.includes("SET status = 'ACTIVE'"));
    assert.ok(on >= 0, `先启用了压测管理员：${JSON.stringify(sqls)}`);
    assert.equal(sqls.at(-1), ADMIN_OFF_SQL, '最后一句是停用');
    assert.ok(sqls.indexOf(ADMIN_OFF_SQL) > on);
  } finally {
    admin.close();
  }
});

test('run.mjs：压到一半收到 SIGINT / SIGTERM / SIGHUP（crm loadtest 的容器带 --init，Ctrl-C、断线会送到这里），先停用压测管理员再退出', async () => {
  for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) {
    let hit;
    const got = new Promise((r) => { hit = r; });
    const admin = await fakeAdmin(() => hit()); // 一直不回，压测停在登录这一步
    try {
      const f = fakeRun(admin.addr);
      const p = f.start();
      const d = done(p);
      await got;
      p.kill(sig);
      const r = await d;
      assert.notEqual(r.code, 0, `${sig}：${r.out}`);
      assert.equal(f.sqls().at(-1), ADMIN_OFF_SQL, `${sig}：收到信号后停用了压测管理员：${r.out}`);
    } finally {
      admin.close();
    }
  }
});

test('k6 容器的标签：run.mjs 的 K6_LABEL 和 deploy/crm 的 LOADTEST_K6_LABEL 相同（crm loadtest 中断收尾按它停 k6）', () => {
  const line = read('deploy/crm').split('\n').find((l) => l.startsWith('LOADTEST_K6_LABEL='));
  assert.equal(line, `LOADTEST_K6_LABEL='${K6_LABEL}'`);
  assert.ok(read('scripts/loadtest/run.mjs').includes("['run', '--rm', '--label', K6_LABEL,"), 'k6 容器带这个标签');
});


// ---- crm-a-batch#4：生产机压测经 web 的 443（和真实客户同一条路），不再直连 crm-app ----
test('crm-a-batch#4 run.mjs（生产机）：登录经 web 的 443——HTTPS、SNI 和 Host 都是正式域名、路径是后台登录接口，不连 crm-app 的 8080', async () => {
  const seen = [];
  const admin = await fakeAdmin((req, res) => { seen.push({ host: req.headers.host, sni: req.socket.servername, path: req.url, method: req.method }); res.writeHead(500); res.end('{}'); });
  try {
    const f = fakeRun(admin.addr);
    const r = await done(f.start());
    assert.notEqual(r.code, 0, r.out);
    assert.deepEqual(seen, [{ host: LT_DOMAIN, sni: LT_DOMAIN, path: '/api/admin/auth/login', method: 'POST' }], r.out);
    assert.ok(!f.calls().some((c) => c.args[0] === 'inspect' && c.args[1] === 'app1' && JSON.stringify(c).includes('8080')));
    assert.equal(f.sqls().at(-1), ADMIN_OFF_SQL, '出错后停用了压测管理员');
  } finally {
    admin.close();
  }
});

test('crm-a-batch#4 run.mjs（生产机）拒绝、不退回直连 crm-app：没有域名、域名不对、没有证书、证书文件不是证书 → 退出码 2，压测管理员一次都没启用、假 web 一次都没打到', async () => {
  let hits = 0;
  const admin = await fakeAdmin((req, res) => { hits++; res.writeHead(500); res.end('{}'); });
  const notCert = join(mkdtempSync(join(tmpdir(), 'lt-nc-')), 'x.pem');
  writeFileSync(notCert, 'hello\n');
  try {
    for (const [opt, want] of [
      [{ domain: '' }, /正式域名没给或不对（CRM_LOADTEST_DOMAIN = 空/],
      [{ domain: 'CRM.Example.com' }, /正式域名没给或不对/],
      [{ domain: 'crm' }, /正式域名没给或不对/],
      [{ ca: '' }, /web 还没有证书（没给 CRM_LOADTEST_CA 读不到）：先按运维手册第 8 节申请证书/],
      [{ ca: '/nonexistent/web-ca.pem' }, /web 还没有证书（\/nonexistent\/web-ca\.pem 读不到）/],
      [{ ca: notCert }, /web 还没有证书/],
    ]) {
      const f = fakeRun(admin.addr, opt);
      const r = await done(f.start());
      assert.equal(r.code, 2, `${JSON.stringify(opt)}：${r.out}`);
      assert.match(r.out, want, JSON.stringify(opt));
      assert.ok(!f.sqls().some((x) => x.includes("SET status = 'ACTIVE'")), '没启用压测管理员');
      assert.equal(hits, 0);
    }
  } finally {
    admin.close();
  }
});

test('crm-a-batch#4 pinnedFetch：证书不是给这个域名的、或不是信任的那张 → 握手失败（不跳过校验）；只许连正式域名', async () => {
  const other = LT_CERT('other.example.com');
  const admin = await fakeAdmin((req, res) => { res.writeHead(200); res.end('{"ok":true}'); }, other);
  try {
    const addr = admin.addr.replace(/\/$/, '');
    // 信任的是 other 那张、但按 LT_DOMAIN 核：名字对不上
    await assert.rejects(pinnedFetch({ domain: LT_DOMAIN, addr, ca: other.cert })(`https://${LT_DOMAIN}/x`), /altnames|Hostname|certificate/i);
    // 按 other 的域名核，但只信 LT_DOMAIN 那张：链对不上
    await assert.rejects(pinnedFetch({ domain: 'other.example.com', addr, ca: LT_CERT().cert })(`https://other.example.com/x`), /self[- ]signed|certificate|issuer/i);
    // 都对：通
    const ok = await pinnedFetch({ domain: 'other.example.com', addr, ca: other.cert })('https://other.example.com/x?y=1');
    assert.equal(ok.status, 200);
    assert.deepEqual(await ok.json(), { ok: true });
    await assert.rejects(pinnedFetch({ domain: 'other.example.com', addr, ca: other.cert })('https://evil.example.com/x'), /只连 other\.example\.com/);
  } finally {
    admin.close();
  }
});

test('crm-a-batch#4 prelaunchWeb：目标是 web 容器的地址:443、网址是 https://<域名>；k6 按域名连、只信 web 的证书（CRM_LT_HOSTS、SSL_CERT_FILE 经 -e 名字传）；报告写明经 web、不经过 iptables 的连接上限', () => {
  const t = prelaunchWeb({ CRM_LOADTEST_DOMAIN: LT_DOMAIN, CRM_LOADTEST_CA: LT_CERT().certPath }, { net: 'crm-net', ip: '172.31.250.10' });
  assert.equal(t.refusal, undefined);
  assert.equal(t.addr, '172.31.250.10:443');
  assert.equal(t.base, `https://${LT_DOMAIN}`);
  assert.equal(t.net, 'crm-net');
  assert.match(prelaunchWeb({ CRM_LOADTEST_DOMAIN: LT_DOMAIN, CRM_LOADTEST_CA: LT_CERT().certPath }, null).refusal, /找不到 web 容器/);
  const run = read('scripts/loadtest/run.mjs');
  assert.ok(run.includes("'-e', 'CRM_LT_HOSTS', '-e', 'SSL_CERT_FILE', K6_IMAGE"), 'k6 容器拿到域名映射和证书路径（只传名字）');
  assert.ok(run.includes("SSL_CERT_FILE: '/lt/ca.pem'"));
  assert.match(run, /经 web 的 443，HTTPS、正式域名，和真实客户同一条路/);
  assert.match(run, /不经过 80 \/ 443 的按来源地址连接上限/);
  assert.doesNotMatch(run, /:8080`/, '不再直连 crm-app 的 8080');
  assert.match(read('scripts/loadtest/lists.k6.js'), /hosts: JSON\.parse\(__ENV\.CRM_LT_HOSTS\)/);
  assert.doesNotMatch(read('scripts/loadtest/lists.k6.js'), /insecureSkipTLSVerify/, '不跳过证书校验');
});

test('crm-a-batch#4#2（#292 复审 🔴1）正式证书形状的三级链：web 发叶 + 中间、信任的 fullchain 不含根 → pinnedFetch 照样通；只信 fullchain、不许部分链（改前的写法）就握手失败', async () => {
  const chain = LT_CHAIN();
  const admin = await fakeAdmin((req, res) => { res.writeHead(200); res.end('{"ok":true}'); }, chain);
  try {
    const addr = admin.addr.replace(/\/$/, '');
    const r = await pinnedFetch({ domain: LT_DOMAIN, addr, ca: chain.cert })(`https://${LT_DOMAIN}/api/ping`);
    assert.equal(r.status, 200);
    // 改前的写法（ca = fullchain，不带 allowPartialTrustChain）：链要终止在自签的根上，fullchain 里没有根 → 失败（复审原话 UNABLE_TO_GET_ISSUER_CERT）
    const [host, port] = addr.split(':');
    const old = await new Promise((res) => {
      const q = httpsRequest({ host, port: Number(port), servername: LT_DOMAIN, ca: chain.cert, path: '/', headers: { host: LT_DOMAIN } }, (x) => { x.resume(); res('通'); });
      q.on('error', (e) => res(e.code || e.message));
      q.end();
    });
    assert.match(old, /UNABLE_TO_GET_ISSUER_CERT/);
    // 另一条链（别的根、别的中间，同一个域名）发的证书：不信
    const other = LT_CHAIN(LT_DOMAIN, 'b');
    await assert.rejects(pinnedFetch({ domain: LT_DOMAIN, addr, ca: other.cert })(`https://${LT_DOMAIN}/x`), /certificate|issuer|verify/i);
    // 域名不对：照样拒
    await assert.rejects(pinnedFetch({ domain: 'other.example.com', addr, ca: chain.cert })('https://other.example.com/x'), /altnames|Hostname|certificate/i);
  } finally {
    admin.close();
  }
});

test('crm-a-batch#4#2 run.mjs 整条走三级链：CRM_LOADTEST_CA 是不含根的 fullchain，登录、预检经 web 的 443 通（压测在登录之后才起 k6，这里看到登录打到假 web 就够）', async () => {
  const chain = LT_CHAIN();
  let login = 0;
  const admin = await fakeAdmin((req, res) => { if (req.url === '/api/admin/auth/login') login++; res.writeHead(500); res.end('{}'); }, chain);
  try {
    const f = fakeRun(admin.addr, { ca: chain.certPath });
    const r = await done(f.start());
    assert.equal(login, 1, `登录经三级链打到了假 web：${r.out}`);
    assert.doesNotMatch(r.out, /UNABLE_TO_GET_ISSUER_CERT|unable to get issuer/i);
  } finally {
    admin.close();
  }
});

test('crm-e2e-redis137#2（crm-batch-b#1）压测前清 rl:* 不 exec 进 redis 容器：在它的网络上起一次性容器（redis 自己的镜像 ID、不拉取）跑 EVAL；回的不是整数就抛错', () => {
  const calls = [];
  const fake = (reply) => (args) => {
    calls.push(args);
    if (args[0] === 'inspect') return 'sha256:abc\nbridge \ncrm_default 172.31.250.5\n';
    return reply;
  };
  assert.equal(clearRateLimits('r1', fake('3\n')), 3);
  assert.deepEqual(calls[1], ['run', '--rm', '--pull', 'never', '--network', 'crm_default', 'sha256:abc', 'redis-cli', '-h', '172.31.250.5', 'EVAL', CLEAR_RL_LUA, '0', 'rl:*']);
  assert.ok(!calls.some((a) => a[0] === 'exec'), '不 exec 进 redis 容器');
  assert.throws(() => clearRateLimits('r1', fake('ERR unknown command\n')), /清 rl:\* 失败.*ERR unknown command/);
  assert.throws(() => clearRateLimits('r1', () => 'sha256:abc\nbridge \n'), /不在任何有地址的网络上/);
  assert.doesNotMatch(read('scripts/loadtest/run.mjs'), /docker\(\['exec', redis/, 'run.mjs 里不再有 exec 进 redis 的写法');
});


// ---------- deploy/crm 带的压测脚本清单（crm-batch-b#1，#338；问题索引《部署运维与恢复》"LOADTEST_SHA256 没跟着改"第 2 次 → 机器检查，C165 ③） ----------
// deploy/crm.test.mjs 也核这一条，但它在 e2e job 里、二十分钟后才红；这里放进 basic（scripts/*.test.mjs），改了 scripts/loadtest/ 没改清单当场红。
// 项目地图整段里 deploy/crm 的校验值由 scripts/paste-block.test.mjs 管（同在 basic），这里不重复。
const LT_FILES_RE = /^LOADTEST_FILES=\(([^)]*)\)$/m;
const LT_SHA_RE = /^LOADTEST_SHA256='([^']*)'$/m;

/**
 * deploy/crm 的文本 + 读压测脚本的函数 + scripts/loadtest/ 目录里的文件名 → 对不上的地方（空数组 = 一致）。
 * 目录里的文件（去掉测试文件 *.test.*）要和 LOADTEST_FILES 完全一致（#338 审查 crm-review#61 🟡2：新加 helper.mjs 被 run.mjs import、
 * 却不进清单，原来全绿，部署到服务器上找不到模块）
 */
export function loadtestManifestProblems(crmSrc, readLt, dirFiles) {
  const files = crmSrc.match(LT_FILES_RE);
  const sums = crmSrc.match(LT_SHA_RE);
  if (!files || !sums) return ['deploy/crm 里找不到 LOADTEST_FILES=(…) 或 LOADTEST_SHA256=\'…\''];
  const names = files[1].trim().split(/\s+/);
  const onDisk = dirFiles.filter((f) => !/\.test\./.test(f)).sort();
  const listed = [...names].sort();
  if (onDisk.join('\n') !== listed.join('\n')) {
    const extra = onDisk.filter((f) => !listed.includes(f));
    const gone = listed.filter((f) => !onDisk.includes(f));
    return [`scripts/loadtest/ 里的文件和 deploy/crm 的 LOADTEST_FILES 不一致：目录里多了 ${extra.join('、') || '（无）'}，清单里多了 ${gone.join('、') || '（无）'}`
      + '——部署只下发清单里的文件，漏进清单的会在服务器上找不到'];
  }
  const want = names.map((f) => `${createHash('sha256').update(readLt(f)).digest('hex')}  ${f}`).join('\n');
  return sums[1] === want ? [] : [`scripts/loadtest/ 改过了：把 deploy/crm 的 LOADTEST_SHA256 改成\n${want}\n（同一提交还要升 TOOL_SERIAL、改项目地图整段里 deploy/crm 的校验值）`];
}

const LT_DIR_FILES = () => readdirSync(join(ROOT, 'scripts/loadtest'));

test('deploy/crm 的 LOADTEST_SHA256 和 scripts/loadtest/ 现在的文件一致（basic 里就红，不等 e2e）', () => {
  const problems = loadtestManifestProblems(read('deploy/crm'), (f) => readFileSync(join(ROOT, 'scripts/loadtest', f)), LT_DIR_FILES());
  assert.deepEqual(problems, []);
});

test('必拦自测：run.mjs 改了一个字、清单少一行、找不到清单、目录里多一个没进清单的文件、清单里的文件目录里没有 → 都报；原样、多一个测试文件 → 不报', () => {
  const crm = read('deploy/crm');
  const real = (f) => readFileSync(join(ROOT, 'scripts/loadtest', f));
  const dir = LT_DIR_FILES();
  assert.deepEqual(loadtestManifestProblems(crm, real, dir), []);
  assert.deepEqual(loadtestManifestProblems(crm, real, [...dir, 'helper.test.mjs']), [], '测试文件不下发，不算');
  const touched = (f) => (f === 'run.mjs' ? Buffer.concat([real(f), Buffer.from('\n')]) : real(f));
  assert.match(loadtestManifestProblems(crm, touched, dir).join('\n'), /把 deploy\/crm 的 LOADTEST_SHA256 改成/);
  const dropped = crm.replace(/^[0-9a-f]{64} {2}run\.mjs\n/m, '');
  assert.notEqual(dropped, crm, '自测要真的删掉了一行');
  assert.match(loadtestManifestProblems(dropped, real, dir).join('\n'), /LOADTEST_SHA256 改成/);
  assert.match(loadtestManifestProblems(crm.replace(/^LOADTEST_SHA256=/m, 'X_SHA256='), real, dir).join('\n'), /找不到/);
  // 审查 🟡2 的绕过：新加 helper.mjs（run.mjs import 它）但没进 LOADTEST_FILES
  assert.match(loadtestManifestProblems(crm, real, [...dir, 'helper.mjs']).join('\n'), /目录里多了 helper\.mjs/);
  assert.match(loadtestManifestProblems(crm, real, dir.filter((f) => f !== 'report.mjs')).join('\n'), /清单里多了 report\.mjs/);
});
