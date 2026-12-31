// scripts/check-leak-baseline.mjs 的测试（node --test scripts/）。PR #31 审查 🟡5：编号泄露的已知问题只许删不许加。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { tmpdir } from 'node:os';
import { execFileSync } from 'node:child_process';
import { checkBaseline, main, FILE } from './check-leak-baseline.mjs';

const src = (baseline, pending) =>
  [
    'class ExternalIdLeakContractTest {',
    '  // BASELINE = Set.of("注释里的不算");',
    `  static final Set<String> BASELINE = Set.of(${baseline});`,
    `  static final Map<String, String> PENDING = Map.of(${pending});`,
    '}',
  ].join('\n');

const BASE = src('"A", "B", "C"', '"A", "B1", "B", "B1", "C", "B2"');

test('正例：和 base 一样、删一行（基线和 PENDING 一起删）、删到只剩一行', () => {
  assert.deepEqual(checkBaseline(BASE, BASE).problems, []);
  assert.deepEqual(checkBaseline(src('"A", "C"', '"A", "B1", "C", "B2"'), BASE).problems, []);
  assert.deepEqual(checkBaseline(src('"C"', '"C", "B2"'), BASE).problems, []);
});

test('绕过（B1 核对 🟡3）：只删 PENDING 不删基线（以后就能从 PENDING 加回来）；同类：PENDING 删光、删两行', () => {
  assert.deepEqual(checkBaseline(src('"A", "B", "C"', '"A", "B1", "C", "B2"'), BASE).problems, ['BASELINE 有、PENDING 没有（修好了就两边一起删）：B']);
  assert.deepEqual(checkBaseline(src('"A", "B", "C"', ''), BASE).problems, ['A', 'B', 'C'].map((x) => `BASELINE 有、PENDING 没有（修好了就两边一起删）：${x}`));
  assert.deepEqual(checkBaseline(src('"A", "B", "C"', '"A", "B1"'), BASE).problems, ['B', 'C'].map((x) => `BASELINE 有、PENDING 没有（修好了就两边一起删）：${x}`));
  // 第一次引入（base 上没有）也查
  assert.equal(checkBaseline(src('"A", "B"', '"A", "1"'), null).problems.length, 1);
});

test('正例：base 上还没有这个文件（第一次引入）只查当前文件', () => {
  const r = checkBaseline(BASE, null);
  assert.deepEqual(r.problems, []);
  assert.match(r.notes[0], /第一次引入/);
});

test('绕过（crm-a-batch#3#5，#291 复审 🟡2 同类）：base 上有文件但 BASELINE 被改名 / 删掉 / 换了写法 → 不当第一次引入，直接报', () => {
  for (const b of [BASE.replace('Set<String> BASELINE =', 'Set<String> BASELINE_OLD ='), BASE.replace(/static final Set<String> BASELINE = [^;]*;/, ''),
    BASE.replace('Set<String> BASELINE = Set.of(', 'Set<String> BASELINE = new HashSet<>(List.of(')]) {
    const r = checkBaseline(src('"A", "B", "C", "D"', '"A", "1", "B", "1", "C", "1", "D", "1"'), b);
    assert.ok(r.problems.some((x) => /base：找不到 BASELINE/.test(x)), JSON.stringify(r.problems));
    assert.ok(!r.notes.some((x) => /第一次引入/.test(x)));
  }
});

test('绕过：往基线加一行', () => {
  const r = checkBaseline(src('"A", "B", "C", "D"', '"A", "1", "B", "1", "C", "1", "D", "1"'), BASE);
  assert.deepEqual(r.problems, ['BASELINE 比 base 多了一行（只许删不许加；要加须按底线 6 报 Amos）：D']);
});

test('绕过：改基线一行的字（等于删一行加一行）', () => {
  const r = checkBaseline(src('"A", "B", "C2"', '"A", "1", "B", "1", "C2", "1"'), BASE);
  assert.equal(r.problems.length, 1);
  assert.match(r.problems[0], /多了一行.*C2/);
});

test('绕过：PENDING 加一行不在基线里的键', () => {
  const r = checkBaseline(src('"A", "B", "C"', '"A", "1", "B", "1", "C", "1", "X", "1"'), BASE);
  assert.deepEqual(r.problems, ['PENDING 加了基线里没有的一行（只许删不许加；要加须按底线 6 报 Amos）：X']);
});

test('绕过：基线写成常量、拼接、方法调用、结尾多逗号（看不出内容）', () => {
  for (const b of ['"A", EXTRA', '"A", "B" + x', '"A", f()', '"A", "B",']) {
    const r = checkBaseline(src(b, '"A", "B1"'), BASE);
    assert.ok(r.problems.some((p) => p.includes('只许是字符串字面量')), b);
  }
  const r2 = checkBaseline(src('"A"', '"A", KEY'), BASE);
  assert.ok(r2.problems.some((p) => p.includes('PENDING 的参数只许是字符串字面量')));
});

test('绕过：表改名、只写在注释或字符串里、声明两次、基线重复', () => {
  const renamed = BASE.replace('String> BASELINE = Set', 'String> BASELINE2 = Set');
  assert.ok(checkBaseline(renamed, BASE).problems.some((p) => p.includes('找不到 BASELINE')));
  const inString = 'class T { String s = "BASELINE = Set.of(\\"A\\");"; static final Map<String, String> PENDING = Map.of(); }';
  assert.ok(checkBaseline(inString, BASE).problems.some((p) => p.includes('找不到 BASELINE')));
  const twice = 'class T { static final Set<String> BASELINE = Set.of("A"); static final Map<String, String> PENDING = Map.of(); static { BASELINE = Set.of("Z"); } }';
  assert.ok(checkBaseline(twice, BASE).problems.some((p) => p.includes('声明了 2 次')));
  assert.ok(checkBaseline(src('"A", "A"', '"A", "B1"'), BASE).problems.some((p) => p.includes('重复：A')));
  assert.deepEqual(checkBaseline(null, BASE).problems, [`找不到 ${FILE}`]);
});

test('绕过：命令行不给 --base-ref（不许悄悄只查一半）、ref 取不到直接失败', () => {
  assert.match(main([]).problems[0], /必须给 base/);
  const dir = mkdtempSync(join(tmpdir(), 'leak-baseline-'));
  try {
    const git = (...a) => execFileSync('git', a, { cwd: dir, stdio: 'pipe', encoding: 'utf8' });
    git('init', '-q');
    git('config', 'user.email', 't@t.test');
    git('config', 'user.name', 't');
    mkdirSync(join(dir, dirname(FILE)), { recursive: true });
    writeFileSync(join(dir, FILE), BASE);
    git('add', '.');
    git('commit', '-qm', 'base');
    git('branch', 'base');
    assert.throws(() => main(['--base-ref', 'no-such-ref'], dir), /取不到 no-such-ref/);
    assert.deepEqual(main(['--base-ref', 'base'], dir).problems, []);
    writeFileSync(join(dir, FILE), src('"A", "B", "C", "D"', '"A", "1", "B", "1", "C", "1", "D", "1"'));
    assert.deepEqual(main(['--base-ref', 'base'], dir).problems, ['BASELINE 比 base 多了一行（只许删不许加；要加须按底线 6 报 Amos）：D']);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
