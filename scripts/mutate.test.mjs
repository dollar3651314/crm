// scripts/mutate.mjs 的测试（node --test scripts/）。
// 每条用例在临时目录里搭一个假的 crm-app（源文件 + target/classes），"跑测试的命令"用 node 小脚本模拟编译、写 JUnit 报告、成功或失败。
// 模拟脚本看源文件：是原文就当基线（全绿），是变异体就按参数红 / 绿 / 崩 / 慢。
// 重点：① "还原后 class 比源文件新"（D4-1 那行第 3 次）；② 判"抓到"要报告里真有红的用例（#121 审查 🔴1）；③ 中断时测试命令整组停干净（🔴2）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, existsSync, utimesSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { runSpec, restoreFromJournal, validate, classFilesOf, readReports, format, judge, checkReportsDir, alive, JOURNAL, resetHint } from './mutate.mjs';

const SCRIPT = fileURLToPath(new URL('./mutate.mjs', import.meta.url));
const SRC = 'crm-app/src/main/java/app/crm/x/Svc.java';
const CLS = 'crm-app/target/classes/app/crm/x/Svc.class';
const ORIGINAL = 'class Svc {\n  boolean ok(String s) {\n    if (!"REFUNDED".equals(s)) return false;\n    return true;\n  }\n}\n';
const OLD = new Date('2026-01-01T00:00:00Z');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 临时仓库：源文件时间拨到很早（模拟"备份带着旧时间"），target/classes 里有一份旧 class */
function repo() {
  const root = mkdtempSync(join(tmpdir(), 'mutate-'));
  mkdirSync(join(root, 'crm-app/src/main/java/app/crm/x'), { recursive: true });
  mkdirSync(join(root, 'crm-app/target/classes/app/crm/x'), { recursive: true });
  writeFileSync(join(root, SRC), ORIGINAL);
  utimesSync(join(root, SRC), OLD, OLD);
  writeFileSync(join(root, 'fake.cjs'), FAKE);
  writeFileSync(join(root, CLS), 'old');
  utimesSync(join(root, CLS), OLD, OLD);
  return root;
}

/**
 * 模拟"编译 + 跑测试"（写进临时目录）：把当前源文件抄成 class（Svc.class 和内部类），按参数写 JUnit 报告、退出。
 * 源文件是原文 = 基线：用例 names 和 other 全过、退出 0（base 可改，例如模拟库连不上）。
 * 变异体：failed 里的用例红（setup = 出错信息是上下文起不来）、classLevel 加一条类级失败、skipAll 全跳过、noReport 不写报告、
 * pidFile 记下自己的进程号、sleepMs 后退出、lateWrite 退出前再写一次变异体 class（模拟 mvn 慢一步写 class）、
 * orphanMs 自己马上退出但留一个孙进程过 orphanMs 再写变异体 class（pidFile 记孙进程号）。
 */
const FAKE = `
const fs = require('fs');
const o = JSON.parse(process.argv[2]);
const src = fs.readFileSync(o.src, 'utf8');
const base = src === o.orig;
const m = base ? { exit: 0, failed: [], ...(o.base || {}) } : o;
if (o.pidFile && !base && !o.orphanMs) fs.writeFileSync(o.pidFile, String(process.pid));
if (o.orphanMs && !base) {
  // 留一个同进程组的孙进程：自己先退出，它过一会儿再把变异体 class 写回来（模拟 mvn 的分叉进程比 bash 晚结束）
  const kid = require('child_process').spawn(process.execPath, ['-e', 'setTimeout(() => require("fs").writeFileSync(' + JSON.stringify('crm-app/target/classes/app/crm/x/Svc.class') + ', ' + JSON.stringify(src) + '), ' + o.orphanMs + ')'], { stdio: 'ignore' });
  fs.writeFileSync(o.pidFile, String(kid.pid));
}
const cls = 'crm-app/target/classes/app/crm/x/Svc.class';
fs.writeFileSync(cls, src);
fs.writeFileSync('crm-app/target/classes/app/crm/x/Svc$Inner.class', src);
if (!m.noReport) {
  fs.mkdirSync('crm-app/target/surefire-reports', { recursive: true });
  const one = (n, bad) => '<testcase classname="app.crm.x.SvcTest" name="' + n + '">' +
    (m.skipAll ? '<skipped/>' : bad ? (m.setup ? '<error message="Failed to load ApplicationContext"/>' : '<failure message="x"/>') : '') + '</testcase>';
  const cases = m.tests === 0 ? '' : [...o.names, 'other'].map((n) => one(n, m.failed.includes(n))).join('') +
    (m.classLevel ? '<testcase classname="app.crm.x.SvcTest" name="SvcTest"><error message="boom"/></testcase>' : '');
  fs.writeFileSync('crm-app/target/surefire-reports/TEST-app.crm.x.SvcTest.xml', '<testsuite name="app.crm.x.SvcTest">' + cases + '</testsuite>');
}
setTimeout(() => {
  if (o.lateWrite && !base) fs.writeFileSync(cls, src);
  process.exit(m.exit);
}, base ? 0 : o.sleepMs);
`;

/** 测试命令：故意写成复合命令（bash 不 exec，node 是孙进程），和 "cd crm-app && mvn …" 一样 */
function fakeRun(opts = {}) {
  const o = { src: SRC, orig: ORIGINAL, names: ['Svc.ok'], exit: 1, failed: ['Svc.ok'], sleepMs: 0, ...opts };
  return `node fake.cjs '${JSON.stringify(o).replace(/'/g, "'\\''")}'; exit $?`;
}

const M6 = { name: '改判不判已退回', file: SRC, from: 'if (!"REFUNDED".equals(s)) return false;', to: 'if (false) return false;', test: 'SvcTest' };
const run = (root, spec, more = {}) => runSpec(spec, { root, installSignals: false, ...more });

test('还原后 class 比源文件新（D4-1 第 3 次的样子）：变异体编出来的 class 和内部类 class 都删掉，源文件时间刷成现在、内容回到原文', async () => {
  const root = repo();
  const before = Date.now();
  const r = await run(root, { cmd: fakeRun(), mutations: [M6] });
  assert.equal(r[0].result, 'KILLED');
  assert.deepEqual(r[0].failed, ['app.crm.x.SvcTest.Svc.ok']);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.ok(statSync(join(root, SRC)).mtimeMs >= before - 1000, '源文件时间刷成现在');
  assert.deepEqual(classFilesOf(root, SRC), [], '变异体的 class 一个不留，下次一定重编');
  assert.ok(!existsSync(join(root, JOURNAL)));
});

test('反例（旧做法）：只写回原文、不刷时间不删 class，就会留下比源文件新的变异体 class——说明上一条测的是真问题', () => {
  const root = repo();
  writeFileSync(join(root, CLS), ORIGINAL.replace('!"REFUNDED".equals(s)', 'false'));
  writeFileSync(join(root, SRC), ORIGINAL);
  utimesSync(join(root, SRC), OLD, OLD); // mv / shutil.move 还原：带着备份的旧时间
  assert.ok(statSync(join(root, CLS)).mtimeMs > statSync(join(root, SRC)).mtimeMs, 'class 比源文件新 → Maven 增量编译不会重编');
  assert.match(readFileSync(join(root, CLS), 'utf8'), /if \(false\)/);
});

test('没抓到：退出 0、真跑到了用例、没红的 → SURVIVED，照样还原、删 class', async () => {
  const root = repo();
  const r = await run(root, { cmd: fakeRun({ exit: 0, failed: [] }), mutations: [M6] });
  assert.equal(r[0].result, 'SURVIVED');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), []);
});

test('基线（#121 🔴1）：原代码上先跑，红了（例如库连不上）→ 一条变异都不做，源文件没动过', async () => {
  const root = repo();
  await assert.rejects(run(root, { cmd: fakeRun({ base: { exit: 1, failed: ['Svc.ok'] } }), mutations: [M6] }), /基线没通过/);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.equal(statSync(join(root, SRC)).mtimeMs, OLD.getTime(), '没动过');
  await assert.rejects(run(root, { cmd: fakeRun({ base: { exit: 1, failed: [] } }), mutations: [M6] }), /基线没通过.*退出码 1/);
  await assert.rejects(run(root, { cmd: fakeRun({ base: { exit: 0, tests: 0 } }), mutations: [M6] }), /基线没通过.*没跑到用例/);
});

test('命令起不来（不存在）→ 基线就没通过，不会被当成"抓到"', async () => {
  const root = repo();
  await assert.rejects(run(root, { cmd: 'definitely-not-a-command-xyz {test}', mutations: [M6] }), /基线没通过.*退出码 127/);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('无效（#121 🔴1）：退出码非 0 但报告里没有红的用例（进程崩了 / 编译失败），不算抓到', async () => {
  const root = repo();
  const r = await run(root, { cmd: fakeRun({ exit: 137, failed: [] }), mutations: [M6] });
  assert.equal(r[0].result, 'INVALID');
  assert.match(r[0].why, /没有红的用例/);
});

test('无效（#121 🔴1）：只有准备阶段红（上下文起不来）、只有类级失败，都不算抓到', async () => {
  const root = repo();
  const a = await run(root, { cmd: fakeRun({ setup: true }), mutations: [M6] });
  assert.equal(a[0].result, 'INVALID');
  assert.match(a[0].why, /准备阶段/);
  const b = await run(root, { cmd: fakeRun({ failed: [], classLevel: true }), mutations: [M6] });
  assert.equal(b[0].result, 'INVALID');
  assert.match(b[0].why, /基线里没有/);
});

test('无效：0 条用例（-Dtest 匹配不到）、全部跳过（#121 🟡3）、退出 0 但报告有红的', async () => {
  const root = repo();
  const a = await run(root, { cmd: fakeRun({ exit: 0, tests: 0, failed: [] }), mutations: [M6] });
  assert.equal(a[0].result, 'INVALID');
  assert.match(format(a), /无效 {2}改判不判已退回 {2}（没跑到用例/);
  const b = await run(root, { cmd: fakeRun({ exit: 0, failed: [], skipAll: true }), mutations: [M6] });
  assert.equal(b[0].result, 'INVALID');
  assert.equal(b[0].why, '全部跳过');
  const c = await run(root, { cmd: fakeRun({ exit: 0 }), mutations: [M6] });
  assert.equal(c[0].result, 'INVALID');
});

test('跑之前清掉上一次的报告：这一次没写报告，不能拿基线留下的报告算"跑到了用例"', async () => {
  const root = repo();
  const r = await run(root, { cmd: fakeRun({ noReport: true }), mutations: [M6] });
  assert.equal(r[0].result, 'INVALID');
  assert.equal(r[0].tests, 0);
});

test('一次多个变异：基线每个 test 只跑一遍，逐个改、逐个还原，报告按顺序', async () => {
  const root = repo();
  const M2 = { ...M6, name: '恒真', from: 'return true;', to: 'return false;' };
  const r = await run(root, { cmd: fakeRun(), mutations: [M6, M2] });
  assert.deepEqual(r.map((x) => [x.name, x.result]), [['改判不判已退回', 'KILLED'], ['恒真', 'KILLED']]);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('清单检查：from 不是恰好一次、file 不在仓库里（🟡5）、test 带 $ ; 空格（🟡4）、reports 是 null（🔴1）或不在 target 下（🟡1）→ 整份一条都不改', async () => {
  const root = repo();
  const bad = { ...M6, name: '写错', from: 'return' }; // 出现 2 次
  await assert.rejects(run(root, { cmd: fakeRun(), mutations: [M6, bad] }), /出现 2 次/);
  assert.equal(statSync(join(root, SRC)).mtimeMs, OLD.getTime(), '没动过');
  assert.throws(() => validate(root, { mutations: [{ ...M6, from: '不存在' }] }), /出现 0 次/);
  assert.throws(() => validate(root, { mutations: [{ ...M6, test: '' }] }), /缺 test/);
  writeFileSync(join(tmpdir(), 'mutate-outside.java'), ORIGINAL);
  assert.throws(() => validate(root, { mutations: [{ ...M6, file: join(tmpdir(), 'mutate-outside.java') }] }), /不在仓库里/);
  assert.throws(() => validate(root, { mutations: [{ ...M6, file: '../x/Svc.java' }] }), /不在仓库里/);
  for (const t of ['Outer$InnerTest', 'SvcTest; rm -rf .', 'Svc Test', 'a`id`', '$&']) {
    assert.throws(() => validate(root, { mutations: [{ ...M6, test: t }] }), /test 只许/, t);
  }
  assert.doesNotThrow(() => validate(root, { mutations: [{ ...M6, test: 'SvcTest#ok+other,Other*Test' }] }));
  assert.throws(() => validate(root, { reports: null, mutations: [M6] }), /reports 不能是 null/);
  for (const r of ['.', '..', '/tmp', 'crm-app', 'crm-app/target', '../crm-app/target/surefire-reports']) {
    assert.throws(() => validate(root, { reports: r, mutations: [M6] }), /target 目录下面/, r);
  }
  assert.ok(checkReportsDir(root, 'web/admin/target/vitest-reports').endsWith('web/admin/target/vitest-reports'));
});

test('跑到一半收到 SIGTERM（#121 🔴2）：复合命令里的孙进程也停掉、等它退出再还原；之后不会再有变异体 class 写回来；退出码 130', async () => {
  const root = repo();
  const pidFile = join(root, 'fake.pid');
  writeFileSync(join(root, 'spec.json'), JSON.stringify({ cmd: fakeRun({ sleepMs: 1500, lateWrite: true, pidFile }), mutations: [M6] }));
  const p = spawn(process.execPath, [SCRIPT, 'spec.json'], { cwd: root, stdio: 'ignore' });
  for (let i = 0; i < 200 && !existsSync(pidFile); i++) await sleep(50);
  assert.ok(existsSync(pidFile), '变异体的测试命令已经开始');
  const pid = Number(readFileSync(pidFile, 'utf8'));
  assert.ok(alive(pid), '孙进程此刻还活着');
  assert.match(readFileSync(join(root, SRC), 'utf8'), /if \(false\)/, '此刻源文件是变异体');
  const code = await new Promise((res) => { p.on('close', (c) => res(c)); p.kill('SIGTERM'); });
  assert.equal(code, 130);
  assert.equal(alive(pid), false, '测试命令的孙进程已经停了');
  await sleep(2000); // 过了它本来要"慢一步写 class"的时刻
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), [], '没有变异体 class 被写回来');
  assert.ok(!existsSync(join(root, JOURNAL)));
});

test('命令正常结束但留了孙进程（#121 🔴2）：还原前把整组停掉，之后不会再有变异体 class 写回来', async () => {
  const root = repo();
  const pidFile = join(root, 'orphan.pid');
  const r = await run(root, { cmd: fakeRun({ orphanMs: 800, pidFile }), mutations: [M6] });
  assert.equal(r[0].result, 'KILLED');
  const pid = Number(readFileSync(pidFile, 'utf8'));
  assert.equal(alive(pid), false, '孙进程已经停了');
  await sleep(1300);
  assert.deepEqual(classFilesOf(root, SRC), [], '没有变异体 class 被写回来');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('--restore（#121 🔴2）：上一轮的测试命令进程组还活着 → 拒绝、不还原；停掉后再还原', async () => {
  const root = repo();
  const MUTANT = ORIGINAL.replace('!"REFUNDED".equals(s)', 'false');
  writeFileSync(join(root, SRC), MUTANT);
  const g = spawn('sleep', ['30'], { detached: true, stdio: 'ignore' });
  writeFileSync(join(root, JOURNAL), JSON.stringify({ runner: null, pgid: g.pid, files: [{ file: SRC, original: Buffer.from(ORIGINAL).toString('base64') }] }));
  const restore = () => new Promise((res) => {
    let err = '';
    const p = spawn(process.execPath, [SCRIPT, '--restore'], { cwd: root });
    p.stderr.on('data', (d) => { err += d; });
    p.on('close', (c) => res({ c, err }));
  });
  const a = await restore();
  assert.notEqual(a.c, 0);
  assert.match(a.err, /还在跑/);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), MUTANT, '没还原');
  assert.ok(existsSync(join(root, JOURNAL)));
  process.kill(-g.pid, 'SIGKILL');
  for (let i = 0; i < 100 && alive(-g.pid); i++) await sleep(20);
  const b = await restore();
  assert.equal(b.c, 0);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('kill -9 之后：日志还在 → 再跑拒绝开工；--restore 按日志还原、删 class', async () => {
  const root = repo();
  writeFileSync(join(root, SRC), ORIGINAL.replace('!"REFUNDED".equals(s)', 'false'));
  writeFileSync(join(root, JOURNAL), JSON.stringify({ files: [{ file: SRC, original: Buffer.from(ORIGINAL).toString('base64') }] }));
  await assert.rejects(run(root, { cmd: 'exit 1', mutations: [M6] }), /--restore/);
  const code = await new Promise((res) => spawn(process.execPath, [SCRIPT, '--restore'], { cwd: root, stdio: 'ignore' }).on('close', res));
  assert.equal(code, 0);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), []);
  assert.ok(!existsSync(join(root, JOURNAL)));
  assert.deepEqual(restoreFromJournal(root), [], '再还原一次什么都不做');
});

test('命令行：全部抓到退出 0，有没抓到退出 1；结果写到标准输出', async () => {
  const root = repo();
  const cli = (spec) => new Promise((res) => {
    writeFileSync(join(root, 'spec.json'), JSON.stringify(spec));
    let out = '';
    const p = spawn(process.execPath, [SCRIPT, 'spec.json'], { cwd: root });
    p.stdout.on('data', (d) => { out += d; });
    p.on('close', (c) => res({ c, out }));
  });
  const a = await cli({ cmd: fakeRun(), mutations: [M6] });
  assert.equal(a.c, 0);
  assert.match(a.out, /抓到 {2}改判不判已退回/);
  const b = await cli({ cmd: fakeRun({ exit: 0, failed: [] }), mutations: [M6] });
  assert.equal(b.c, 1);
  assert.match(b.out, /没抓到 {2}改判不判已退回/);
});

test('class 对应关系：main → classes、test → test-classes，只认同名和内部类，不误删同前缀的别的类', () => {
  const root = repo();
  writeFileSync(join(root, 'crm-app/target/classes/app/crm/x/Svc$1.class'), '');
  writeFileSync(join(root, 'crm-app/target/classes/app/crm/x/SvcOther.class'), '');
  const got = classFilesOf(root, SRC).map((p) => p.split('/').pop()).sort();
  assert.deepEqual(got, ['Svc$1.class', 'Svc.class']);
  assert.deepEqual(classFilesOf(root, 'web/admin/src/x.ts'), []);
  mkdirSync(join(root, 'crm-app/src/test/java/app'), { recursive: true });
  mkdirSync(join(root, 'crm-app/target/test-classes/app'), { recursive: true });
  writeFileSync(join(root, 'crm-app/target/test-classes/app/T.class'), '');
  assert.equal(classFilesOf(root, 'crm-app/src/test/java/app/T.java').length, 1);
});

test('报告解析：按 testcase 数，跳过的单算，准备阶段的红单列，用例名还原 XML 转义', () => {
  const root = mkdtempSync(join(tmpdir(), 'mutate-rep-'));
  writeFileSync(join(root, 'a.xml'), '<testsuite tests="3"><testcase name="a"/><testcase classname="C" name="b"><error/></testcase><testcase classname="C" name="s"><skipped/></testcase></testsuite>');
  writeFileSync(join(root, 'b.xml'), '<testsuite tests="2"><testcase classname="C" name="ctx"><error message="Failed to load ApplicationContext for x"/></testcase></testsuite>');
  const r = readReports(root);
  assert.equal(r.tests, 3);
  assert.equal(r.skipped, 1);
  assert.deepEqual(r.passed, ['a']);
  assert.deepEqual(r.failed, ['C.b']);
  assert.deepEqual(r.setupFailed, ['C.ctx']);
  assert.deepEqual(readReports(join(root, 'nope')), { tests: 0, skipped: 0, passed: [], failed: [], setupFailed: [], failedText: {} });
  writeFileSync(join(root, 'c.xml'), '<testsuite tests="1"><testcase classname="D" name="回&quot;已付款&quot; &amp;quot; &lt;x&gt;"><failure/></testcase></testsuite>');
  assert.deepEqual(readReports(root).failed.sort(), ['C.b', 'D.回"已付款" &quot; <x>']);
});

test('判定表：抓到要"退出非 0 且有基线里通过的用例红了"', () => {
  const base = new Set(['C.a', 'C.b']);
  const rep = (o) => ({ tests: 2, skipped: 0, passed: [], failed: [], setupFailed: [], ...o });
  assert.equal(judge(1, rep({ failed: ['C.a'] }), base).result, 'KILLED');
  assert.equal(judge(0, rep({}), base).result, 'SURVIVED');
  assert.equal(judge(1, rep({}), base).result, 'INVALID');
  assert.equal(judge(1, rep({ failed: ['C.new'] }), base).result, 'INVALID');
  assert.equal(judge(1, rep({ setupFailed: ['C.a'] }), base).result, 'INVALID');
  assert.equal(judge(0, rep({ failed: ['C.a'] }), base).result, 'INVALID');
  assert.equal(judge(0, rep({ tests: 0, skipped: 2 }), base).why, '全部跳过');
});

test('判定表：类级守卫失败写了 expectClassFailure 且信息对得上才算抓到；信息对不上、没写、退出 0、只红了准备阶段都不算（PR #145）', () => {
  const base = new Set(['C.a']);
  const rep = (o) => ({ tests: 1, skipped: 0, passed: ['C.a'], failed: [], setupFailed: [], failedText: {}, ...o });
  const cls = { failed: ['C'], failedText: { C: '测试类 C 跑完，业务表里留下了本类造的行' } };
  const k = judge(1, rep(cls), base, '业务表里留下了本类造的行');
  assert.equal(k.result, 'KILLED');
  assert.deepEqual(k.real, ['C']);
  assert.equal(judge(1, rep(cls), base, '共用表和开始时不一样').result, 'INVALID');
  assert.equal(judge(1, rep(cls), base).result, 'INVALID');
  assert.equal(judge(0, rep(cls), base, '业务表里留下了本类造的行').result, 'INVALID');
  assert.equal(judge(1, rep({ setupFailed: ['C'] }), base, '业务表里留下了本类造的行').result, 'INVALID');
});

test('报告解析：红的用例记下出错信息（还原 XML 转义），准备阶段的不记', () => {
  const root = mkdtempSync(join(tmpdir(), 'mutate-txt-'));
  writeFileSync(join(root, 'a.xml'), '<testsuite tests="2"><testcase classname="C" name=""><error message="测试类 C 跑完，业务表里留下了本类造的行：&quot;x&quot;"/></testcase>'
    + '<testcase classname="D" name="ctx"><error message="Failed to load ApplicationContext"/></testcase></testsuite>');
  const r = readReports(root);
  assert.ok(r.failedText['C.'].includes('业务表里留下了本类造的行："x"'));
  assert.equal(r.failedText['D.ctx'], undefined);
});

test('清单检查：expectClassFailure 写了就要是非空字符串', () => {
  const root = mkdtempSync(join(tmpdir(), 'mutate-ecf-'));
  mkdirSync(join(root, 'crm-app/src/main/java/app'), { recursive: true });
  writeFileSync(join(root, 'crm-app/src/main/java/app/S.java'), 'class S { int x = 1; }');
  const m = { name: 'n', file: 'crm-app/src/main/java/app/S.java', from: 'x = 1', to: 'x = 2', test: 'STest' };
  assert.doesNotThrow(() => validate(root, { mutations: [{ ...m, expectClassFailure: '留下了' }] }));
  assert.throws(() => validate(root, { mutations: [{ ...m, expectClassFailure: ' ' }] }), /expectClassFailure/);
  assert.throws(() => validate(root, { mutations: [{ ...m, expectClassFailure: 3 }] }), /expectClassFailure/);
});

// ⑧ 测试库残留（crm-B8-8 #171：变异体往测试库补了一条样本，源码还原了、库里的行还在，之后原代码的用例误红）
/** 假"测试库"：变异体跑的时候往 db.txt 追加一行；reset 清空它，并记下清的时候源文件是不是已经还原 */
const DB_WRITE = `node -e 'const fs=require("fs");if(fs.readFileSync(${JSON.stringify(SRC)},"utf8")!==${JSON.stringify(ORIGINAL).replace(/'/g, "'\\''")})fs.appendFileSync("db.txt","mutant\\n")'`;
const RESET = `node -e 'const fs=require("fs");const clean=fs.readFileSync(${JSON.stringify(SRC)},"utf8")===${JSON.stringify(ORIGINAL).replace(/'/g, "'\\''")};fs.appendFileSync("reset.log",(clean?"源码已还原":"源码还是变异体")+"\\n");fs.writeFileSync("db.txt","")'`;

/** 每次跑测试开头记下"测试库"里已有几行（基线和变异应当看到同样干净的库） */
const DB_SEEN = `node -e 'const fs=require("fs");fs.appendFileSync("seen.log",(fs.existsSync("db.txt")?fs.readFileSync("db.txt","utf8").split("\\n").filter(Boolean).length:0)+"\\n")'`;

test('⑧ reset：每次跑测试之前清一次（基线每个 test 前、每条变异改源码前；#173 审查 🟡2），基线和每条变异看到的库都是干净的', async () => {
  const root = repo();
  const M7 = { ...M6, name: '第二条', from: 'return true;', to: 'return false;' };
  const order = [];
  const r = await run(root, { cmd: `${DB_SEEN}; ${DB_WRITE}; ${fakeRun()}`, reset: RESET, mutations: [M6, M7] },
    { log: (t) => { const m = t.match(/=== (清理|基线|变异)/); if (m) order.push(m[1]); } });
  assert.deepEqual(r.map((x) => x.result), ['KILLED', 'KILLED']);
  assert.deepEqual(order, ['清理', '基线', '清理', '变异', '清理', '变异'], '每次跑测试紧挨着前面清一次，变异之后不清');
  assert.deepEqual(readFileSync(join(root, 'reset.log'), 'utf8').trim().split('\n'), ['源码已还原', '源码已还原', '源码已还原'], '清的时候源码都是原文（变异改源码之前）');
  assert.deepEqual(readFileSync(join(root, 'seen.log'), 'utf8').trim().split('\n'), ['0', '0', '0'], '基线、第一条、第二条开跑时库里都是 0 行（第一条写的行在第二条之前清掉了）');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('⑧ 反例：不写 reset，变异体写进"测试库"的行留下来（就是 #171 本机误红的样子）；结果后面要打提醒', async () => {
  const root = repo();
  const spec = { cmd: `${DB_WRITE}; ${fakeRun()}`, mutations: [M6] };
  const r = await run(root, spec);
  assert.equal(r[0].result, 'KILLED');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL, '源码还原了');
  assert.equal(readFileSync(join(root, 'db.txt'), 'utf8'), 'mutant\n', '库里的行还在');
  assert.match(resetHint(spec), /只还原源码，不还原测试库/);
  assert.equal(resetHint({ ...spec, reset: 'true' }), '', '写了 reset 就不提醒');
});

/** 第 n 次 reset 起失败（退出码 3），前面的成功 */
const resetFailFrom = (n) => `c=$(cat rc 2>/dev/null || echo 0); c=$((c+1)); echo $c > rc; [ $c -lt ${n} ] || exit 3`;

test('⑧ reset 失败就停：抛错说明后面的结果不可信，带上已判好的结果；源码已还原、日志删掉；不再跑后面的变异', async () => {
  const root = repo();
  const M7 = { ...M6, name: '第二条', from: 'return true;', to: 'return false;' };
  let calls = 0;
  let err;
  await assert.rejects(
    run(root, { cmd: fakeRun(), reset: resetFailFrom(3), mutations: [M6, M7] }, { log: (t) => { if (t.includes('=== 变异')) calls++; } }),
    (e) => { err = e; return /清理命令（reset）退出码 3（变异"第二条"之前）.*源码已还原/.test(e.message); },
  );
  assert.equal(calls, 1, '第二条变异没跑');
  assert.deepEqual(err.results.map((x) => [x.name, x.result]), [['改判不判已退回', 'KILLED']], '已判好的第一条带出来');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.ok(!existsSync(join(root, JOURNAL)));
});

test('⑧ reset 失败时命令行先打已判好的结果、再打停下的原因；退出码 2，不出最终结论（#173 审查 🟡3）', async () => {
  const root = repo();
  const M7 = { ...M6, name: '第二条', from: 'return true;', to: 'return false;' };
  writeFileSync(join(root, 'spec.json'), JSON.stringify({ cmd: fakeRun(), reset: resetFailFrom(3), mutations: [M6, M7] }));
  const { code, out, err } = await new Promise((res) => {
    let out = '';
    let err = '';
    const p = spawn(process.execPath, [SCRIPT, 'spec.json'], { cwd: root });
    p.stdout.on('data', (d) => { out += d; });
    p.stderr.on('data', (d) => { err += d; });
    p.on('close', (c) => res({ code: c, out, err }));
  });
  assert.equal(code, 2);
  assert.match(out, /已判好的 1 条（没跑完，不出结论）：\n抓到 {2}改判不判已退回/);
  assert.doesNotMatch(out, /共 \d+ 个变异/, '不出最终结论');
  assert.doesNotMatch(out, /第二条/);
  assert.match(err, /清理命令（reset）退出码 3（变异"第二条"之前）.*停下/);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('⑧ reset 在基线前就失败：一条都没判，也不跑测试；带出的已判结果是空的', async () => {
  const root = repo();
  let runs = 0;
  await assert.rejects(
    run(root, { cmd: fakeRun(), reset: 'exit 4', mutations: [M6] }, { log: (t) => { if (/=== (基线|变异)/.test(t)) runs++; } }),
    (e) => /退出码 4（基线 SvcTest 之前）/.test(e.message) && e.results.length === 0,
  );
  assert.equal(runs, 0);
});

test('⑧ 清单校验：reset 不是非空字符串 → 一条都不改', () => {
  const root = repo();
  for (const bad of ['', '  ', 3, ['x'], null]) assert.throws(() => validate(root, { reset: bad, mutations: [M6] }), /reset 要是一条非空的命令/);
  validate(root, { reset: 'true', mutations: [M6] });
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});
