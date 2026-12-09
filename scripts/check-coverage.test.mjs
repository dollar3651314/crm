// scripts/check-coverage.test.mjs：scripts/check-coverage.mjs 的测试（node --test scripts/）。
// 注意：这个文件本身是 AC-39-02 的用例文件，里面不能直接写推断实现的命令名（静态扫会要求 AC-39-02 标 dependsOnInferred）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { check, isTestFile, inTestName, stripComments, parseJUnit, readReports, jobOf, INFERRED_COMMANDS, PINNED } from './check-coverage.mjs';
import { mkdtempSync, mkdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const INFERRED_CMD = INFERRED_COMMANDS[8];
const files = {
  'x/src/test/A.java': '@Test @DisplayName("AC-01-01 主路径用例") void a() {}\n@Test @Tag("AC-01-02") void b() {}',
  'x/src/test/B.java': '// AC-01-01 只在注释里\nString s = "AC-01-01";',
  'a.test.mjs': "test('AC-01-01 主路径用例', () => {});\ntest.describe('AC-01-02 分支', () => {});",
  'docs/a.md': "test('AC-01-01 不是测试目录')",
  'e2e/tests/inf.spec.ts': `test('AC-01-02 用到推断', async () => { await api('/api/${INFERRED_CMD}'); });`,
};
const readFile = (p) => (p in files ? files[p] : null);
const opts = (extra = {}) => ({ readFile, pinned: false, base: null, staticOnly: true, ...extra });
const base = () => ({
  delivered: [],
  readyForAcceptance: [],
  acs: [
    { id: 'AC-01-01', batch: 2, priority: 'P0', tests: [] },
    { id: 'AC-01-02', batch: 2, priority: 'P1', tests: [] },
    { id: 'AC-01-03', batch: 3, priority: 'P0', tests: [], altPath: true },
    { id: 'AC-05-51', batch: null, priority: '—', void: '作废', tests: [] },
  ],
  paths: [
    { id: 'W①-1', type: '主路径', ac: 'AC-01-01' },
    { id: 'W①-2', type: '分支', ac: 'AC-01-02' },
  ],
});
const problems = (t, o) => check(t, opts(o)).problems.join('\n');

test('AC-39-02 CI 输出 AC 覆盖统计（三栏）和 P0 未覆盖清单', () => {
  const t = base();
  t.delivered = [2];
  t.acs[0].tests = ['a.test.mjs'];
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.some((r) => r.startsWith('已自动化 1 / 2（走查路径，只算无条件）')));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖（只算无条件）：1 / 3（另有作废 1 条）；P0 1 / 2')));
  assert.ok(report.includes('三栏：无条件 1 / 有条件（依赖推断实现）0 / 没覆盖 2'));
  assert.ok(report.some((r) => r.startsWith('第 2 批（已交付）：无条件 1 / 有条件 0 / 没覆盖 1（共 2）')));
});

test('AC-39-02 依赖推断实现的 AC 有用例也不算进主数字，只算有条件', () => {
  const t = base();
  t.acs[0].tests = ['a.test.mjs'];
  t.acs[0].dependsOnInferred = true;
  t.acs[1].tests = ['x/src/test/A.java'];
  t.acs[1].dependsOnInferred = true;
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.some((r) => r.startsWith('已自动化 0 / 2（走查路径，只算无条件）；另有有条件 2 条')));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖（只算无条件）：0 / 3')));
  assert.ok(report.includes('三栏：无条件 0 / 有条件（依赖推断实现）2 / 没覆盖 1'));
  assert.ok(report.some((r) => r.includes('初标 2 条')));
});

test('门禁①：批次没交付时只统计不拦，交付后主路径没有用例就失败；有条件的算但单列', () => {
  const t = base();
  assert.deepEqual(check(t, opts()).problems, []);
  t.delivered = [2];
  assert.match(problems(t), /门禁①.*W①-1 AC-01-01/);
  t.acs[0].tests = ['a.test.mjs'];
  t.acs[0].dependsOnInferred = true;
  const r = check(t, opts());
  assert.deepEqual(r.problems, []);
  assert.ok(r.report.includes('门禁①里依赖推断实现、只算有条件的：AC-01-01'));
});

test('门禁①：替代路径和主路径一样，交付后要有用例', () => {
  const t = base();
  t.delivered = [3];
  assert.match(problems(t), /门禁①：第 3 批已交付，替代路径 AC-01-03/);
  t.acs[2].tests = ['x/src/test/A.java'];
  files['x/src/test/A.java'] += '\n@DisplayName("AC-01-03 替代路径") void c() {}';
  assert.deepEqual(check(t, opts()).problems, []);
});

test('主路径和替代路径不能标人工', () => {
  const t = base();
  t.acs[0].manual = '人工：要看真实邮件';
  t.acs[2].manual = '人工：不想写';
  const p = problems(t);
  assert.match(p, /不能标人工：W①-1 AC-01-01/);
  assert.match(p, /不能标人工：替代路径 AC-01-03/);
});

test('用例只认测试目录里、以编号命名的用例', () => {
  const t = base();
  t.acs[0].tests = ['missing.test.mjs'];
  assert.match(problems(t), /不存在：missing.test.mjs/);
  t.acs[0].tests = ['x/src/test/B.java'];
  assert.match(problems(t), /没有以这个编号命名的用例：x\/src\/test\/B.java/);
  t.acs[0].tests = ['docs/a.md'];
  assert.match(problems(t), /不是测试目录里的文件：docs\/a.md/);
  assert.ok(isTestFile('crm-app/src/test/java/X.java') && isTestFile('web/a.test.ts') && isTestFile('e2e/tests/smoke.spec.ts'));
  assert.ok(!isTestFile('crm-app/src/main/java/X.java') && !isTestFile('e2e/playwright.config.ts'));
  assert.ok(inTestName('@Tag("AC-01-02")', 'AC-01-02') && !inTestName('@Tag("AC-01-021")', 'AC-01-02'));
  assert.ok(inTestName("it('AC-01-02 x')", 'AC-01-02') && inTestName('test.only(`AC-01-02`)', 'AC-01-02'));
  assert.ok(!inTestName('// AC-01-02', 'AC-01-02') && !inTestName('const id = "AC-01-02"', 'AC-01-02'));
});

// 测试复审 🔴：被注释掉、被跳过、@Disabled 的用例都不算"存在的用例"
const notCounted = (name, text) => {
  const t = base();
  files[name] = text;
  t.acs[0].tests = [name];
  assert.match(check(t, opts()).problems.join('\n'), new RegExp(`AC-01-01 指向的用例文件里没有以这个编号命名的用例：${name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`), text);
};

test('注释掉的用例不算（// 和 /* */，Java 和 JS 都一样）', () => {
  notCounted('c1.test.mjs', "// test('AC-01-01 主路径', () => {});\ntest('别的', () => {});");
  notCounted('c2.test.mjs', "/*\ntest('AC-01-01 主路径', () => {});\n*/");
  notCounted('x/src/test/C3.java', '// @Test @DisplayName("AC-01-01 主路径") void a() {}\n@Test void b() {}');
  notCounted('x/src/test/C4.java', '/* @Tag("AC-01-01") */ @Test void a() {}');
  // 字符串里的 // 不是注释，后面真的用例照算
  files['c5.test.mjs'] = "const u = 'http://x'; test('AC-01-01 主路径', () => {});";
  assert.ok(inTestName(files['c5.test.mjs'], 'AC-01-01'));
  // 字符串里写的"用例"不算
  assert.ok(!inTestName('const s = "test(\'AC-01-01 x\', () => {})";', 'AC-01-01'));
  const x = 'a // b\nc /* d */ "//"';
  assert.equal(stripComments(x).length, x.length);
});

test('跳过的用例不算：skip、fixme、todo、xit、describe.skip、用例里调 test.skip()', () => {
  notCounted('s1.test.mjs', "test.skip('AC-01-01 主路径', () => {});");
  notCounted('s2.test.mjs', "test.fixme('AC-01-01 主路径', async () => {});");
  notCounted('s3.test.mjs', "it.skip('AC-01-01 主路径', () => {});");
  notCounted('s4.test.mjs', "test.todo('AC-01-01 主路径');");
  notCounted('s5.test.mjs', "xit('AC-01-01 主路径', () => {});");
  notCounted('s6.test.mjs', "describe.skip('一组', () => {\n  it('AC-01-01 主路径', () => {});\n});");
  notCounted('e2e/tests/s7.spec.ts', "test.describe.skip('一组', () => {\n  test('AC-01-01 主路径', async () => {});\n});");
  notCounted('e2e/tests/s8.spec.ts', "test('AC-01-01 主路径', async ({ page }) => {\n  test.skip();\n  await page.goto('/');\n});");
  notCounted('e2e/tests/s9.spec.ts', "test('AC-01-01 主路径', async () => {\n  test.fixme(true, '还没做');\n});");
  // 别的用例被跳过，不影响这一条
  files['s10.test.mjs'] = "test.skip('别的', () => {});\ntest('AC-01-01 主路径', () => {});";
  assert.ok(inTestName(files['s10.test.mjs'], 'AC-01-01'));
});

test('@Disabled 的方法或类不算', () => {
  notCounted('x/src/test/D1.java', '@Test\n@Disabled\n@DisplayName("AC-01-01 主路径")\nvoid a() { assertThat(1).isEqualTo(1); }');
  notCounted('x/src/test/D2.java', '@Test @DisplayName("AC-01-01 主路径") @Disabled("以后再说") void a() { if (x) { y("}"); } }');
  notCounted('x/src/test/D3.java', '@Tag("AC-01-01") @org.junit.jupiter.api.Disabled @Test void a() {}');
  notCounted('x/src/test/D4.java', '@Disabled\nclass T {\n  @Test @DisplayName("AC-01-01 主路径") void a() {}\n}');
  // 别的方法 @Disabled，不影响这一条
  files['x/src/test/D5.java'] = '@Test @Disabled void z() {}\n@Test @DisplayName("AC-01-01 主路径") void a() {}';
  assert.ok(inTestName(files['x/src/test/D5.java'], 'AC-01-01'));
});

test('用例文件用到推断实现的命令，AC 必须标 dependsOnInferred', () => {
  const t = base();
  t.acs[1].tests = ['e2e/tests/inf.spec.ts'];
  assert.match(problems(t), new RegExp(`AC-01-02 的用例文件 e2e/tests/inf.spec.ts 用到推断实现的命令（${INFERRED_CMD}`));
  t.acs[1].dependsOnInferred = true;
  assert.deepEqual(check(t, opts()).problems, []);
});

test('推断命令清单和 mt5-sim 的 MarkerFilter 一致', () => {
  const src = readFileSync(new URL('../mt5-sim/src/main/java/app/crm/mt5sim/MarkerFilter.java', import.meta.url), 'utf8');
  const set = src.match(/INFERRED\s*=\s*Set\.of\(([^)]*)\)/s)[1].match(/"\/api\/([^"]+)"/g).map((s) => s.slice(6, -1));
  assert.deepEqual([...INFERRED_COMMANDS].filter((c) => c !== INFERRED_COMMANDS.at(-1)).sort(), set.sort());
  assert.match(src, /\/api\/group\/get/);
});

test('门禁②：交验收的批次必须已交付，每条 AC 都要有归属，人工要写原因；列出有条件通过清单', () => {
  const t = base();
  t.readyForAcceptance = [2];
  t.acs[0].tests = ['a.test.mjs'];
  assert.match(problems(t), /门禁②：第 2 批要交验收，但还没标已交付/);
  t.delivered = [2];
  assert.match(problems(t), /门禁②.*AC-01-02/);
  t.acs[1].manual = '人工：';
  assert.match(problems(t), /门禁②.*AC-01-02/);
  t.acs[1].manual = '人工：要看真实邮件';
  assert.deepEqual(check(t, opts()).problems, []);
  t.acs[0].dependsOnInferred = true;
  assert.ok(check(t, opts()).report.includes('门禁②第 2 批：Q6 之前只算有条件通过 1 条：AC-01-01'));
});

test('只能往前走：已交付、交验收不能去掉，已交付批次里的 AC 不能换批', () => {
  const staging = base();
  staging.delivered = [2];
  staging.readyForAcceptance = [2];
  staging.acs[0].tests = ['a.test.mjs'];
  staging.acs[1].manual = '人工：要看真实邮件';
  const t = structuredClone(staging);
  assert.deepEqual(check(t, opts({ base: staging })).problems, []);
  t.delivered = [];
  t.readyForAcceptance = [];
  t.acs[1].batch = 5;
  const p = problems(t, { base: staging });
  assert.match(p, /第 2 批在 staging 上已标已交付，这里去掉了/);
  assert.match(p, /第 2 批在 staging 上已标交验收，这里去掉了/);
  assert.match(p, /AC-01-02 在已交付的第 2 批，不能改到第 5 批/);
});

test('格式：重复编号、作废没写原因、路径指向不存在的 AC', () => {
  const t = base();
  t.acs.push({ id: 'AC-01-01', batch: 2, priority: 'P0', tests: [] });
  t.acs.push({ id: 'AC-02-01', batch: null, priority: 'P0', tests: [] });
  t.paths.push({ id: 'W②-9', type: '主路径', ac: 'AC-02-09' });
  const p = problems(t);
  assert.match(p, /AC 编号重复：AC-01-01/);
  assert.match(p, /AC-02-01 没有归批/);
  assert.match(p, /W②-9 指向的 AC 不存在/);
});

test('总数钉死：小表对不上就报，真实对照表对得上', () => {
  const p = problems(base(), { pinned: true });
  assert.match(p, /AC 应为 449/);
  assert.match(p, /路径 应为 145/);
  assert.match(p, /主路径编号和钉死的 17 条不一致/);
  assert.match(p, /替代路径和钉死的 5 条不一致/);
  const real = JSON.parse(readFileSync(new URL('../验收对照/对照表.json', import.meta.url), 'utf8'));
  assert.deepEqual(check(real, { base: null }).problems, []);
  // 删一条主路径、把一条主路径改成分支，都拦
  const t = structuredClone(real);
  t.paths.find((x) => x.id === 'W⑤-1').type = '分支';
  assert.match(check(t, { base: null }).problems.join('\n'), /主路径 应为 17/);
  assert.equal(PINNED.mainPaths.length, 17);
});

// 第 1 批：按测试报告核对"真的跑过并通过"（测试复审 6258699044 🟡：条件跳过静态看不出来）
const xml = (cases) => `<?xml version="1.0"?><testsuites><testsuite name="s">${cases
  .map(([name, st, cls = '']) => `<testcase classname="${cls}" name="${name}">${st === 'skipped' ? '<skipped/>' : st === 'failed' ? '<failure message="x"/>' : ''}</testcase>`)
  .join('')}</testsuite></testsuites>`;
const runs = (byJob, inferred = []) => {
  const dir = mkdtempSync(join(tmpdir(), 'reports-'));
  for (const [job, cases] of Object.entries(byJob)) {
    mkdirSync(join(dir, job), { recursive: true });
    writeFileSync(join(dir, job, 'TEST-x.xml'), xml(cases));
  }
  if (inferred.length) writeFileSync(join(dir, Object.keys(byJob)[0], 'inferred-hits-x.txt'), inferred.join('\n') + '\n');
  return readReports(dir);
};
const delivered2 = () => {
  const t = base();
  t.delivered = [2];
  files['scripts/a.test.mjs'] = files['a.test.mjs'];
  t.acs[0].tests = ['scripts/a.test.mjs']; // 归 basic job
  return t;
};

test('报告解析：通过、失败、跳过；名字带上级标题；XML 转义', () => {
  const c = parseJUnit('<testcase classname="一组 &gt; 子组" name="AC-01-01 &quot;x&quot;" time="0.1"></testcase><testcase name="b"><skipped/></testcase><testcase name="c"><error/></testcase><testcase name="d"/>');
  assert.deepEqual(c, [
    { name: '一组 > 子组 AC-01-01 "x"', status: 'passed' },
    { name: 'b', status: 'skipped' },
    { name: 'c', status: 'failed' },
    { name: 'd', status: 'passed' },
  ]);
  assert.equal(jobOf('crm-app/src/test/java/X.java'), 'backend');
  assert.equal(jobOf('web/admin/src/a.test.tsx'), 'web');
  assert.equal(jobOf('e2e/tests/a.spec.ts'), 'e2e');
});

test('门禁①按报告：跑过并通过才算；条件跳过（报告里是 skipped）、失败、报告里没有都不算', () => {
  const t = delivered2();
  assert.deepEqual(check(t, opts({ staticOnly: false, runs: runs({ basic: [['AC-01-01 主路径', 'passed']] }) })).problems, []);
  // @DisabledIf / assumeTrue(false) / t.skip() / describe.configure({ mode: 'skip' }) / { skip: true } 在报告里都是 skipped
  let p = check(delivered2(), opts({ staticOnly: false, runs: runs({ basic: [['AC-01-01 主路径', 'skipped']] }) })).problems.join('\n');
  assert.match(p, /AC-01-01 的用例没有真的跑过并通过（跳过：AC-01-01 主路径）/);
  assert.match(p, /门禁①：第 2 批已交付，W①-1 AC-01-01 没有存在的自动化用例/);
  p = check(delivered2(), opts({ staticOnly: false, runs: runs({ basic: [['AC-01-01 主路径', 'passed'], ['AC-01-01 另一个', 'failed']] }) })).problems.join('\n');
  assert.match(p, /失败：AC-01-01 另一个/);
  p = check(delivered2(), opts({ staticOnly: false, runs: runs({ basic: [['别的用例', 'passed']] }) })).problems.join('\n');
  assert.match(p, /测试报告里没有这个编号的用例/);
  // AC-01-011 不算 AC-01-01
  p = check(delivered2(), opts({ staticOnly: false, runs: runs({ basic: [['AC-01-011 x', 'passed']] }) })).problems.join('\n');
  assert.match(p, /测试报告里没有这个编号的用例/);
});

test('用例所在的 job 这次按改动路径没跑：沿用上一次，单列出来', () => {
  const r = check(delivered2(), opts({ staticOnly: false, runs: runs({ backend: [['x', 'passed']] }) }));
  assert.deepEqual(r.problems, []);
  assert.ok(r.report.some((x) => x.includes('沿用上一次的：AC-01-01')));
});

test('已交付有第 1 批及以后时，不给报告又没写 --static 就失败', () => {
  const t = delivered2();
  assert.match(check(t, opts({ staticOnly: false })).problems.join('\n'), /必须给 --reports/);
  assert.ok(check(t, opts()).report.some((x) => x.includes('coverage-run job 按测试报告再查')));
});

test('运行时碰到推断实现的接口（响应头）的用例，AC 要标 dependsOnInferred', () => {
  const t = delivered2();
  const r = runs({ basic: [['AC-01-01 主路径', 'passed']] }, ['AC-01-01 主路径']);
  assert.match(check(t, opts({ staticOnly: false, runs: r })).problems.join('\n'), /AC-01-01 的用例运行时调到了推断实现的接口/);
  t.acs[0].dependsOnInferred = true;
  assert.deepEqual(check(t, opts({ staticOnly: false, runs: r })).problems, []);
});

test('e2e 用例都从 support/fixtures 引 test（不然不记推断标记）', async () => {
  const { readdirSync } = await import('node:fs');
  const dir = new URL('../e2e/tests/', import.meta.url);
  for (const f of readdirSync(dir).filter((x) => /\.(spec|test)\.ts$/.test(x))) {
    const text = readFileSync(new URL(f, dir), 'utf8');
    assert.doesNotMatch(text, /from ['"]@playwright\/test['"]/, f);
    assert.match(text, /from ['"]\.\.\/support\/fixtures['"]/, f);
  }
});
