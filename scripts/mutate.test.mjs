// scripts/mutate.mjs 的测试（node --test scripts/）。
// 每条用例在临时目录里搭一个假的 crm-app（源文件 + target/classes），"跑测试的命令"用 node 小脚本模拟编译、写 JUnit 报告、成功或失败。
// 重点是"还原后 class 比源文件新"（D4-1 那行第 3 次）：模拟命令把变异体编成 class，还原后这个 class 必须被处理掉。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, readFileSync, existsSync, utimesSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { runSpec, restoreFromJournal, validate, classFilesOf, readReports, format, JOURNAL } from './mutate.mjs';

const SCRIPT = fileURLToPath(new URL('./mutate.mjs', import.meta.url));
const SRC = 'crm-app/src/main/java/app/crm/x/Svc.java';
const ORIGINAL = 'class Svc {\n  boolean ok(String s) {\n    if (!"REFUNDED".equals(s)) return false;\n    return true;\n  }\n}\n';
const OLD = new Date('2026-01-01T00:00:00Z');

/** 临时仓库：源文件时间拨到很早（模拟"备份带着旧时间"），target/classes 里有一份旧 class */
function repo() {
  const root = mkdtempSync(join(tmpdir(), 'mutate-'));
  mkdirSync(join(root, 'crm-app/src/main/java/app/crm/x'), { recursive: true });
  mkdirSync(join(root, 'crm-app/target/classes/app/crm/x'), { recursive: true });
  writeFileSync(join(root, SRC), ORIGINAL);
  utimesSync(join(root, SRC), OLD, OLD);
  writeFileSync(join(root, 'fake.cjs'), FAKE);
  writeFileSync(join(root, 'crm-app/target/classes/app/crm/x/Svc.class'), 'old');
  utimesSync(join(root, 'crm-app/target/classes/app/crm/x/Svc.class'), OLD, OLD);
  return root;
}

/** 模拟"编译 + 跑测试"的小脚本（写进临时目录）：把当前源文件抄成 class（Svc.class 和内部类），写一份 JUnit 报告，按参数退出 */
const FAKE = `
const fs = require('fs');
const o = JSON.parse(process.argv[2]);
const src = fs.readFileSync(o.src, 'utf8');
fs.writeFileSync('crm-app/target/classes/app/crm/x/Svc.class', src);
fs.writeFileSync('crm-app/target/classes/app/crm/x/Svc$Inner.class', src);
fs.mkdirSync('crm-app/target/surefire-reports', { recursive: true });
const cases = o.failed.map((n) => '<testcase classname="app.crm.x.SvcTest" name="' + n + '"><failure message="x"/></testcase>').join('');
fs.writeFileSync('crm-app/target/surefire-reports/TEST-app.crm.x.SvcTest.xml',
  '<testsuite name="app.crm.x.SvcTest" tests="' + o.tests + '" failures="' + o.failed.length + '">' + cases + '<testcase classname="app.crm.x.SvcTest" name="other"/></testsuite>');
setTimeout(() => process.exit(o.exit), o.sleepMs);
`;
function fakeRun({ exit = 1, tests = 2, failed = ['Svc.ok'], sleepMs = 0 } = {}) {
  const arg = JSON.stringify({ src: SRC, exit, tests, failed, sleepMs }).replace(/'/g, "'\\''");
  return `node fake.cjs '${arg}'`;
}

const M6 = { name: '改判不判已退回', file: SRC, from: 'if (!"REFUNDED".equals(s)) return false;', to: 'if (false) return false;', test: 'SvcTest' };

test('还原后 class 比源文件新（D4-1 第 3 次的样子）：变异体编出来的 class 和内部类 class 都删掉，源文件时间刷成现在、内容回到原文', async () => {
  const root = repo();
  const before = Date.now();
  const r = await runSpec({ cmd: fakeRun(), mutations: [M6] }, { root, installSignals: false });
  assert.equal(r[0].result, 'KILLED');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.ok(statSync(join(root, SRC)).mtimeMs >= before - 1000, '源文件时间刷成现在');
  assert.deepEqual(classFilesOf(root, SRC), [], '变异体的 class 一个不留，下次一定重编');
  assert.ok(!existsSync(join(root, JOURNAL)));
});

test('反例（旧做法）：只写回原文、不刷时间不删 class，就会留下比源文件新的变异体 class——说明上一条测的是真问题', () => {
  const root = repo();
  writeFileSync(join(root, 'crm-app/target/classes/app/crm/x/Svc.class'), ORIGINAL.replace('!"REFUNDED".equals(s)', 'false'));
  writeFileSync(join(root, SRC), ORIGINAL);
  utimesSync(join(root, SRC), OLD, OLD); // mv / shutil.move 还原：带着备份的旧时间
  const cls = join(root, 'crm-app/target/classes/app/crm/x/Svc.class');
  assert.ok(statSync(cls).mtimeMs > statSync(join(root, SRC)).mtimeMs, 'class 比源文件新 → Maven 增量编译不会重编');
  assert.match(readFileSync(cls, 'utf8'), /if \(false\)/);
});

test('没抓到：测试命令退出 0 且跑到了用例 → SURVIVED，照样还原、删 class', async () => {
  const root = repo();
  const r = await runSpec({ cmd: fakeRun({ exit: 0, failed: [] }), mutations: [M6] }, { root, installSignals: false });
  assert.equal(r[0].result, 'SURVIVED');
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), []);
});

test('无效：测试命令退出 0 但报告里 0 条用例（-Dtest 匹配不到）→ INVALID，不算没抓到也不算抓到', async () => {
  const root = repo();
  const r = await runSpec({ cmd: fakeRun({ exit: 0, tests: 0, failed: [] }), mutations: [M6] }, { root, installSignals: false });
  assert.equal(r[0].result, 'INVALID');
  assert.match(format(r), /无效（没跑到用例）/);
});

test('跑之前清掉上一次的报告：上一个变异留下的报告不能让这一个看起来"跑到了用例"', async () => {
  const root = repo();
  mkdirSync(join(root, 'crm-app/target/surefire-reports'), { recursive: true });
  writeFileSync(join(root, 'crm-app/target/surefire-reports/TEST-old.xml'), '<testsuite tests="9"></testsuite>');
  const r = await runSpec({ cmd: 'exit 0', mutations: [M6] }, { root, installSignals: false });
  assert.equal(r[0].result, 'INVALID');
});

test('一次多个变异：逐个改、逐个还原，报告按顺序，失败的用例名列出来', async () => {
  const root = repo();
  const M2 = { ...M6, name: '恒真', from: 'return true;', to: 'return false;' };
  const r = await runSpec({ cmd: fakeRun(), mutations: [M6, M2] }, { root, installSignals: false });
  assert.deepEqual(r.map((x) => [x.name, x.result]), [['改判不判已退回', 'KILLED'], ['恒真', 'KILLED']]);
  assert.deepEqual(r[0].failed, ['app.crm.x.SvcTest.Svc.ok']);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('清单里任何一条 from 不是恰好一次 → 整份清单一条都不改，直接报错', async () => {
  const root = repo();
  const bad = { ...M6, name: '写错', from: 'return' }; // 出现 2 次
  await assert.rejects(runSpec({ cmd: fakeRun(), mutations: [M6, bad] }, { root, installSignals: false }), /出现 2 次/);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.equal(statSync(join(root, SRC)).mtimeMs, OLD.getTime(), '没动过');
  assert.throws(() => validate(root, { mutations: [{ ...M6, from: '不存在' }] }), /出现 0 次/);
  assert.throws(() => validate(root, { mutations: [{ ...M6, test: '' }] }), /缺 test/);
});

test('测试命令起不来（命令不存在）也还原', async () => {
  const root = repo();
  const r = await runSpec({ cmd: 'definitely-not-a-command-xyz', reports: null, mutations: [M6] }, { root, installSignals: false });
  assert.equal(r[0].result, 'KILLED'); // reports: null 时只看退出码；命令起不来算非 0
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
});

test('跑到一半收到 SIGTERM：子进程停掉，源文件还原、class 删掉、日志删掉，退出码 130', async () => {
  const root = repo();
  writeFileSync(join(root, 'spec.json'), JSON.stringify({ cmd: fakeRun({ sleepMs: 20000 }), mutations: [M6] }));
  const p = spawn(process.execPath, [SCRIPT, 'spec.json'], { cwd: root, stdio: 'ignore' });
  // 等到变异体编成 class（模拟命令已经在跑）
  const cls = join(root, 'crm-app/target/classes/app/crm/x/Svc$Inner.class');
  for (let i = 0; i < 200 && !existsSync(cls); i++) await new Promise((r) => setTimeout(r, 50));
  assert.ok(existsSync(cls), '模拟命令已经开始');
  assert.match(readFileSync(join(root, SRC), 'utf8'), /if \(false\)/, '此刻源文件是变异体');
  const code = await new Promise((res) => { p.on('close', (c) => res(c)); p.kill('SIGTERM'); });
  assert.equal(code, 130);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), []);
  assert.ok(!existsSync(join(root, JOURNAL)));
});

test('kill -9 之后：日志还在 → 再跑拒绝开工；--restore 按日志还原、删 class', async () => {
  const root = repo();
  writeFileSync(join(root, SRC), ORIGINAL.replace('!"REFUNDED".equals(s)', 'false'));
  writeFileSync(join(root, JOURNAL), JSON.stringify({ files: [{ file: SRC, original: Buffer.from(ORIGINAL).toString('base64') }] }));
  await assert.rejects(runSpec({ cmd: 'exit 1', mutations: [M6] }, { root, installSignals: false }), /--restore/);
  const code = await new Promise((res) => spawn(process.execPath, [SCRIPT, '--restore'], { cwd: root, stdio: 'ignore' }).on('close', res));
  assert.equal(code, 0);
  assert.equal(readFileSync(join(root, SRC), 'utf8'), ORIGINAL);
  assert.deepEqual(classFilesOf(root, SRC), []);
  assert.ok(!existsSync(join(root, JOURNAL)));
  assert.deepEqual(restoreFromJournal(root), [], '再还原一次什么都不做');
});

test('命令行：全部抓到退出 0，有没抓到退出 1；结果写到标准输出', async () => {
  const root = repo();
  const run = (spec) => new Promise((res) => {
    writeFileSync(join(root, 'spec.json'), JSON.stringify(spec));
    let out = '';
    const p = spawn(process.execPath, [SCRIPT, 'spec.json'], { cwd: root });
    p.stdout.on('data', (d) => { out += d; });
    p.on('close', (c) => res({ c, out }));
  });
  const a = await run({ cmd: fakeRun(), mutations: [M6] });
  assert.equal(a.c, 0);
  assert.match(a.out, /抓到 {2}改判不判已退回/);
  const b = await run({ cmd: fakeRun({ exit: 0, failed: [] }), mutations: [M6] });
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

test('报告解析：多个 testsuite 相加，自闭合的 testcase 不算失败', () => {
  const root = mkdtempSync(join(tmpdir(), 'mutate-rep-'));
  writeFileSync(join(root, 'a.xml'), '<testsuite tests="3"><testcase name="a"/><testcase classname="C" name="b"><error/></testcase></testsuite>');
  writeFileSync(join(root, 'b.xml'), '<testsuite tests="2"></testsuite>');
  assert.deepEqual(readReports(root), { tests: 5, failed: ['C.b'] });
  assert.deepEqual(readReports(join(root, 'nope')), { tests: 0, failed: [] });
  writeFileSync(join(root, 'c.xml'), '<testsuite tests="1"><testcase classname="D" name="回&quot;已付款&quot; &amp;quot; &lt;x&gt;"><failure/></testcase></testsuite>');
  assert.deepEqual(readReports(root).failed.sort(), ['C.b', 'D.回"已付款" &quot; <x>']);
});
