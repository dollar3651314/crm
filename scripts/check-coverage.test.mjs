// scripts/check-coverage.test.mjs：scripts/check-coverage.mjs 的测试（node --test scripts/）。
// 注意：这个文件本身是 AC-39-02 的用例文件，里面不能直接写推断实现的命令名（静态扫会要求 AC-39-02 标 dependsOnInferred）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { check, isTestFile, inTestName, stripComments, parseJUnit, readReports, jobOf, caseFile, INFERRED_COMMANDS, PINNED } from './check-coverage.mjs';
import { mkdtempSync, mkdirSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const INFERRED_CMD = INFERRED_COMMANDS[8];
const files = {
  'crm-app/src/test/java/A.java': '@Test @DisplayName("AC-01-01 主路径用例") void a() {}\n@Test @Tag("AC-01-02") void b() {}',
  'crm-app/src/test/java/B.java': '// AC-01-01 只在注释里\nString s = "AC-01-01";',
  'scripts/a.test.mjs': "test('AC-01-01 主路径用例', () => {});\ntest.describe('AC-01-02 分支', () => {});",
  'docs/a.md': "test('AC-01-01 不是测试目录')",
  'e2e/tests/inf.spec.ts': `test('AC-01-02 用到推断', async () => { await api('/api/${INFERRED_CMD}'); });`,
};
const readFile = (p) => (p in files ? files[p] : null);
const opts = (extra = {}) => ({ readFile, pinned: false, base: null, staticOnly: true, listE2e: () => Object.keys(files).filter((f) => f.startsWith('e2e/tests/')), ...extra });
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
  t.acs[0].tests = ['scripts/a.test.mjs'];
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.some((r) => r.startsWith('已自动化 1 / 2（走查路径，只算无条件）')));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖（只算无条件）：1 / 3（另有作废 1 条）；P0 1 / 2')));
  assert.ok(report.includes('三栏：无条件 1 / 有条件（依赖推断实现）0 / 没覆盖 2；另有只覆盖一半 0（不算进主数字）'));
  assert.ok(report.some((r) => r.startsWith('第 2 批（已交付）：无条件 1 / 有条件 0 / 没覆盖 1（共 2）')));
});

test('只覆盖一半的 AC（partial）单独列出来；partial 不能是空的', () => {
  const t = base();
  t.acs[0].tests = ['scripts/a.test.mjs'];
  t.acs[0].partial = '界面在第 3 批';
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.includes('只覆盖了一半（有用例也不能当完成，另一半在后面的批次补）：AC-01-01（界面在第 3 批）'));
  t.acs[0].partial = ' ';
  assert.match(problems(t), /AC-01-01 的 partial 要写清还差哪一半/);
});

test('AC 上出现检查不认识的键就报错（PR-③ 审查 🟡4：不要用 "portal" 这种键）', () => {
  const t = base();
  t.acs[0].portal = '门户页面等前端';
  assert.match(problems(t), /AC-01-01 有不认识的键：portal（只认 id、batch、priority、tests、manual、partial、dependsOnInferred、altPath、staging、void、realEnv）/);
  delete t.acs[0].portal;
  t.acs[0].partial = '页面级等前端';
  assert.deepEqual(check(t, opts()).problems, []);
});

test('staging 上还没验证的 AC 单独列一行"staging 未验证"，不改三栏统计；staging 要写成"未验证：原因"（PR #10 测试复审 🟡1）', () => {
  const t = base();
  t.acs[0].tests = ['scripts/a.test.mjs'];
  t.acs[0].staging = '未验证：白名单 on 时只核拒绝';
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.includes('staging 未验证（本地用例照算，测试服上还没验证的部分）：AC-01-01（白名单 on 时只核拒绝）'));
  assert.ok(report.includes('三栏：无条件 1 / 有条件（依赖推断实现）0 / 没覆盖 2；另有只覆盖一半 0（不算进主数字）'));
  for (const bad of ['', '已验证', '未验证：', 1]) {
    t.acs[0].staging = bad;
    assert.match(problems(t), /AC-01-01 的 staging 要写成"未验证：原因"/, String(bad));
  }
});

test('partial 的 AC 不算进主数字；要交验收（门禁②）时还标着 partial 就不通过（PR #8 产品复审 🟡4）', () => {
  const t = base();
  t.acs[0].tests = ['scripts/a.test.mjs'];
  t.acs[1].tests = ['crm-app/src/test/java/A.java'];
  t.acs[0].partial = '界面在第 3 批';
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.some((r) => r.startsWith('已自动化 1 / 2（走查路径，只算无条件）；另有有条件 0 条、只覆盖一半 1 条')), report.join('\n'));
  assert.ok(report.some((r) => r.startsWith('第 2 批（未交付）：无条件 1 / 有条件 0 / 没覆盖 0（共 2，其中只覆盖一半 1）；P0 没有无条件用例 1 条')));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖（只算无条件）：1 / 3')));
  assert.ok(report.includes('三栏：无条件 1 / 有条件（依赖推断实现）0 / 没覆盖 1；另有只覆盖一半 1（不算进主数字）'));
  t.delivered = [2];
  t.readyForAcceptance = [2];
  assert.match(problems(t), /门禁②：第 2 批要交验收，AC-01-01 还只覆盖了一半（界面在第 3 批）/);
  delete t.acs[0].partial;
  assert.doesNotMatch(problems(t), /门禁②/);
});

test('AC-39-02 依赖推断实现的 AC 有用例也不算进主数字，只算有条件', () => {
  const t = base();
  t.acs[0].tests = ['scripts/a.test.mjs'];
  t.acs[0].dependsOnInferred = true;
  t.acs[1].tests = ['crm-app/src/test/java/A.java'];
  t.acs[1].dependsOnInferred = true;
  const { problems: p, report } = check(t, opts());
  assert.deepEqual(p, []);
  assert.ok(report.some((r) => r.startsWith('已自动化 0 / 2（走查路径，只算无条件）；另有有条件 2 条')));
  assert.ok(report.some((r) => r.startsWith('AC 覆盖（只算无条件）：0 / 3')));
  assert.ok(report.includes('三栏：无条件 0 / 有条件（依赖推断实现）2 / 没覆盖 1；另有只覆盖一半 0（不算进主数字）'));
  assert.ok(report.some((r) => r.includes('初标 2 条')));
});

test('门禁①：批次没交付时只统计不拦，交付后主路径没有用例就失败；有条件的算但单列', () => {
  const t = base();
  assert.deepEqual(check(t, opts()).problems, []);
  t.delivered = [2];
  assert.match(problems(t), /门禁①.*W①-1 AC-01-01/);
  t.acs[0].tests = ['scripts/a.test.mjs'];
  t.acs[0].dependsOnInferred = true;
  const r = check(t, opts());
  assert.deepEqual(r.problems, []);
  assert.ok(r.report.includes('门禁①里依赖推断实现、只算有条件的：AC-01-01'));
});

test('门禁①：替代路径和主路径一样，交付后要有用例', () => {
  const t = base();
  t.delivered = [3];
  assert.match(problems(t), /门禁①：第 3 批已交付，替代路径 AC-01-03/);
  t.acs[2].tests = ['crm-app/src/test/java/A.java'];
  files['crm-app/src/test/java/A.java'] += '\n@DisplayName("AC-01-03 替代路径") void c() {}';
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
  t.acs[0].tests = ['scripts/missing.test.mjs'];
  assert.match(problems(t), /不存在：scripts\/missing.test.mjs/);
  t.acs[0].tests = ['crm-app/src/test/java/B.java'];
  assert.match(problems(t), /没有以这个编号命名的用例：crm-app\/src\/test\/java\/B.java/);
  t.acs[0].tests = ['docs/a.md'];
  assert.match(problems(t), /不是测试目录里的文件：docs\/a.md/);
  assert.ok(isTestFile('crm-app/src/test/java/X.java') && isTestFile('web/admin/a.test.ts') && isTestFile('e2e/tests/smoke.spec.ts'));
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

test('绕过：注释掉的用例不算（// 和 /* */，Java 和 JS 都一样）', () => {
  notCounted('scripts/c1.test.mjs', "// test('AC-01-01 主路径', () => {});\ntest('别的', () => {});");
  notCounted('scripts/c2.test.mjs', "/*\ntest('AC-01-01 主路径', () => {});\n*/");
  notCounted('crm-app/src/test/java/C3.java', '// @Test @DisplayName("AC-01-01 主路径") void a() {}\n@Test void b() {}');
  notCounted('crm-app/src/test/java/C4.java', '/* @Tag("AC-01-01") */ @Test void a() {}');
  // 字符串里的 // 不是注释，后面真的用例照算
  files['scripts/c5.test.mjs'] = "const u = 'http://x'; test('AC-01-01 主路径', () => {});";
  assert.ok(inTestName(files['scripts/c5.test.mjs'], 'AC-01-01'));
  // 字符串里写的"用例"不算
  assert.ok(!inTestName('const s = "test(\'AC-01-01 x\', () => {})";', 'AC-01-01'));
  const x = 'a // b\nc /* d */ "//"';
  assert.equal(stripComments(x).length, x.length);
});

test('跳过的用例不算（字面上带 skip / todo，不标绕过组）：skip、fixme、todo、xit、describe.skip、用例里调 test.skip()', () => {
  notCounted('scripts/s1.test.mjs', "test.skip('AC-01-01 主路径', () => {});");
  notCounted('scripts/s2.test.mjs', "test.fixme('AC-01-01 主路径', async () => {});");
  notCounted('scripts/s3.test.mjs', "it.skip('AC-01-01 主路径', () => {});");
  notCounted('scripts/s4.test.mjs', "test.todo('AC-01-01 主路径');");
  notCounted('scripts/s5.test.mjs', "xit('AC-01-01 主路径', () => {});");
  notCounted('scripts/s6.test.mjs', "describe.skip('一组', () => {\n  it('AC-01-01 主路径', () => {});\n});");
  notCounted('e2e/tests/s7.spec.ts', "test.describe.skip('一组', () => {\n  test('AC-01-01 主路径', async () => {});\n});");
  notCounted('e2e/tests/s8.spec.ts', "test('AC-01-01 主路径', async ({ page }) => {\n  test.skip();\n  await page.goto('/');\n});");
  notCounted('e2e/tests/s9.spec.ts', "test('AC-01-01 主路径', async () => {\n  test.fixme(true, '还没做');\n});");
  // 别的用例被跳过，不影响这一条
  files['scripts/s10.test.mjs'] = "test.skip('别的', () => {});\ntest('AC-01-01 主路径', () => {});";
  assert.ok(inTestName(files['scripts/s10.test.mjs'], 'AC-01-01'));
});

test('@Disabled 的方法或类不算', () => {
  notCounted('crm-app/src/test/java/D1.java', '@Test\n@Disabled\n@DisplayName("AC-01-01 主路径")\nvoid a() { assertThat(1).isEqualTo(1); }');
  notCounted('crm-app/src/test/java/D2.java', '@Test @DisplayName("AC-01-01 主路径") @Disabled("以后再说") void a() { if (x) { y("}"); } }');
  notCounted('crm-app/src/test/java/D3.java', '@Tag("AC-01-01") @org.junit.jupiter.api.Disabled @Test void a() {}');
  notCounted('crm-app/src/test/java/D4.java', '@Disabled\nclass T {\n  @Test @DisplayName("AC-01-01 主路径") void a() {}\n}');
  // 别的方法 @Disabled，不影响这一条
  files['crm-app/src/test/java/D5.java'] = '@Test @Disabled void z() {}\n@Test @DisplayName("AC-01-01 主路径") void a() {}';
  assert.ok(inTestName(files['crm-app/src/test/java/D5.java'], 'AC-01-01'));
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
  t.acs[0].tests = ['scripts/a.test.mjs'];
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
  staging.acs[0].tests = ['scripts/a.test.mjs'];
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

test('真实环境回归一列（B8-0）：真实对照表每条 AC 都要填 true / false，缺一条、填成别的都拦；小表要求时也拦', () => {
  const real = JSON.parse(readFileSync(new URL('../验收对照/对照表.json', import.meta.url), 'utf8'));
  assert.ok(real.acs.every((a) => typeof a.realEnv === 'boolean'));
  const t = structuredClone(real);
  delete t.acs[3].realEnv;
  t.acs[5].realEnv = '是';
  const p = check(t, { base: null }).problems.join('\n');
  assert.match(p, new RegExp(`${t.acs[3].id} 的 realEnv（真实环境回归：是 / 否）要填 true 或 false`));
  assert.match(p, new RegExp(`${t.acs[5].id} 的 realEnv`));
  const s = base();
  assert.equal(problems(s), '');
  assert.match(problems(s, { requireRealEnv: true }), /AC-01-01 的 realEnv/);
  s.acs.forEach((a) => { a.realEnv = a.id === 'AC-01-01'; });
  assert.equal(problems(s, { requireRealEnv: true }), '');
  assert.match(check(s, opts()).report.join('\n'), /真实环境回归（第 8 批在真实 MT5、TopUP、邮件、生产机上回归）：1 条/);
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

// 第 1 批：按测试报告核对"真的跑过并通过"（测试复审 6258699044 🟡：条件跳过静态看不出来；PR #6 测试审查 🔴1～3）
// cases：[name, status, classname]；status 是 passed / failed / skipped / xfail（Playwright test.fail：只有 <property name="fail">）
const xml = (cases) => `<?xml version="1.0"?><testsuites><testsuite name="s">${cases
  .map(([name, st, cls = '']) => `<testcase classname="${cls}" name="${name}">${st === 'skipped' ? '<skipped/>' : st === 'failed' ? '<failure message="x"/>' : st === 'xfail' ? '<properties><property name="fail" value=""/></properties>' : ''}</testcase>`)
  .join('')}</testsuite></testsuites>`;
/** byJob：{ job: { 报告文件名: cases } }；inferred：{ job: [行] } */
const runs = (byJob, inferred = {}) => {
  const dir = mkdtempSync(join(tmpdir(), 'reports-'));
  for (const [job, reports] of Object.entries(byJob)) {
    mkdirSync(join(dir, `test-reports-${job}`), { recursive: true });
    for (const [f, cases] of Object.entries(reports)) writeFileSync(join(dir, `test-reports-${job}`, f), xml(cases));
  }
  for (const [job, lines] of Object.entries(inferred)) writeFileSync(join(dir, `test-reports-${job}`, 'inferred-hits-x.txt'), lines.join('\n') + '\n');
  return readReports(dir);
};
/** node --test 的报告：每个文件一份，文件名带路径 */
const nodeReport = (path, cases) => ({ [`node~${encodeURIComponent(path)}.xml`]: cases.map(([n, st]) => [n, st, 'test']) });
const delivered2 = () => {
  const t = base();
  t.delivered = [2];
  t.acs[0].tests = ['scripts/a.test.mjs']; // 归 basic job
  return t;
};
const ran = (t, r, extra = {}) => check(t, opts({ staticOnly: false, runs: r, expected: ['basic'], ...extra })).problems.join('\n');

test('报告解析：通过、失败、跳过、期望失败；XML 转义；CDATA 和注释里的标签不算', () => {
  const c = parseJUnit(`<?xml version="1.0"?><!-- <testcase name="注释里"/> --><testcase classname="一组 &gt; 子组" name="AC-01-01 &quot;x&quot;" time="0.1"></testcase>
    <testcase name="b"><skipped/></testcase><testcase name="c" file="scripts/c.test.mjs"><error/></testcase><testcase name="d"/>
    <testcase classname="e.spec.ts" name="e"><properties><property name="fail" value=""/></properties></testcase>
    <testcase name="f" classname="a&gt;b"><system-out><![CDATA[dump </testcase> <failure>]]></system-out><failure message="x > y"/></testcase>`);
  assert.deepEqual(c.map((x) => [x.classname, x.name, x.file, x.status]), [
    ['一组 > 子组', 'AC-01-01 "x"', '', 'passed'],
    ['', 'b', '', 'skipped'],
    ['', 'c', 'scripts/c.test.mjs', 'failed'],
    ['', 'd', '', 'passed'],
    ['e.spec.ts', 'e', '', 'failed'], // Playwright test.fail：期望失败，不算通过
    ['a>b', 'f', '', 'failed'], // 输出里的 </testcase> 不截断
  ]);
  assert.throws(() => parseJUnit('<testcase name="x">'), /不完整/);
  assert.equal(jobOf('crm-app/src/test/java/X.java'), 'backend');
  assert.equal(jobOf('web/admin/src/a.test.tsx'), 'web-admin');
  assert.equal(jobOf('web/portal/src/a.test.tsx'), 'web-portal');
  assert.equal(jobOf('e2e/tests/a.spec.ts'), 'e2e');
  assert.equal(jobOf('tools/x.test.mjs'), null);
  assert.equal(caseFile({ classname: 'app.crm.X$Inner', name: 'a' }, 'backend'), 'crm-app/src/test/java/app/crm/X.java');
  assert.equal(caseFile({ classname: 'smoke.spec.ts', name: 'a' }, 'e2e'), 'e2e/tests/smoke.spec.ts');
  assert.equal(caseFile({ classname: 'src/App.test.tsx', name: 'a' }, 'web-admin'), 'web/admin/src/App.test.tsx');
});

test('认不出归哪个 job 的用例文件直接报错（不会静默沿用）', () => {
  const t = base();
  files['tools/x.test.mjs'] = "test('AC-01-01 主路径', () => {});";
  t.acs[0].tests = ['tools/x.test.mjs'];
  assert.match(problems(t), /tools\/x.test.mjs 不归任何 CI job/);
});

test('绕过：期望失败（test.fail、it.fails）静态也不算', () => {
  notCounted('e2e/tests/f1.spec.ts', "test.fail('AC-01-01 主路径', async () => {});");
  notCounted('e2e/tests/f2.spec.ts', "test('AC-01-01 主路径', async () => {\n  test.fail();\n});");
  notCounted('web/admin/src/f3.test.ts', "it.fails('AC-01-01 主路径', () => {});");
});

test('绕过：直接改 testInfo.expectedStatus 也不算覆盖：静态拦写法，运行时按 e2e 夹具记的 expected-status 文件判失败（PR #6 测试复审 🟡1）', () => {
  const t = base();
  files['e2e/tests/es.spec.ts'] = "test('AC-01-01 主路径', async ({}, testInfo) => {\n  testInfo.expectedStatus = 'failed';\n});";
  t.acs[0].tests = ['e2e/tests/es.spec.ts'];
  assert.match(check(t, opts()).problems.join('\n'), /AC-01-01 的用例文件 e2e\/tests\/es.spec.ts 改了 expectedStatus/);
  const d = delivered2();
  const r = runs({ basic: nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'passed']]) });
  assert.equal(ran(d, r), '');
  r.notPassing = new Set(['test\tAC-01-01 主路径']);
  assert.match(ran(delivered2(), r), /失败或期望失败：AC-01-01 主路径/);
  // 报告目录里的 expected-status*.txt 会被读进来
  const dir = mkdtempSync(join(tmpdir(), 'reports-'));
  mkdirSync(join(dir, 'test-reports-e2e'));
  writeFileSync(join(dir, 'test-reports-e2e', 'expected-status-e2e.txt'), 'smoke.spec.ts\tAC-01-01 x\n');
  assert.deepEqual([...readReports(dir).notPassing], ['smoke.spec.ts\tAC-01-01 x']);
});

test('门禁①按报告：跑过并通过才算；条件跳过（报告里是 skipped）、失败、期望失败、报告里没有都不算', () => {
  const ok = nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'passed']]);
  assert.equal(ran(delivered2(), runs({ basic: ok })), '');
  // @DisabledIf / assumeTrue(false) / t.skip() / test.describe.skip / describe 里 test.skip() / { skip: true } 在报告里都是 skipped
  let p = ran(delivered2(), runs({ basic: nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'skipped']]) }));
  assert.match(p, /AC-01-01 的用例没有真的跑过并通过（跳过：AC-01-01 主路径）/);
  assert.match(p, /门禁①：第 2 批已交付，W①-1 AC-01-01 没有存在的自动化用例/);
  p = ran(delivered2(), runs({ basic: nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'passed'], ['AC-01-01 另一个', 'failed']]) }));
  assert.match(p, /失败或期望失败：AC-01-01 另一个/);
  p = ran(delivered2(), runs({ basic: nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'xfail']]) }));
  assert.match(p, /失败或期望失败：AC-01-01 主路径/);
  p = ran(delivered2(), runs({ basic: nodeReport('scripts/a.test.mjs', [['别的用例', 'passed']]) }));
  assert.match(p, /报告里没有这个文件里带编号的用例/);
  // AC-01-011 不算 AC-01-01
  p = ran(delivered2(), runs({ basic: nodeReport('scripts/a.test.mjs', [['AC-01-011 x', 'passed']]) }));
  assert.match(p, /报告里没有这个文件里带编号的用例/);
});

test('只认 AC 自己的用例文件在所属 job 报告里的用例：别的文件、别的 job 同编号的用例顶替不了', () => {
  const t = base();
  t.delivered = [2];
  files['crm-app/src/test/java/app/crm/AT.java'] = '@Test @DisplayName("AC-01-01 主路径") void a() {}';
  t.acs[0].tests = ['crm-app/src/test/java/app/crm/AT.java'];
  const e = ['basic', 'backend', 'e2e'];
  // backend 报告里没有这条（类级 @EnabledIf 没出 testcase、改名去掉了编号），e2e 里另有同编号的用例通过
  let p = ran(t, runs({ backend: { 'TEST-a.xml': [['别的', 'passed', 'app.crm.AT']] }, e2e: { 'junit-e2e.xml': [['AC-01-01 主路径', 'passed', 'x.spec.ts']] }, basic: {} }), { expected: e });
  assert.match(p, /AC-01-01 的用例没有真的跑过并通过（crm-app\/src\/test\/java\/app\/crm\/AT.java：报告里没有这个文件里带编号的用例）/);
  // 同一 job 里别的类同编号也不算
  p = ran(t, runs({ backend: { 'TEST-b.xml': [['AC-01-01 主路径', 'passed', 'app.crm.Other']] }, e2e: {}, basic: {} }), { expected: e });
  assert.match(p, /报告里没有这个文件里带编号的用例/);
  assert.equal(ran(t, runs({ backend: { 'TEST-a.xml': [['AC-01-01 主路径', 'passed', 'app.crm.AT']] }, e2e: {}, basic: {} }), { expected: e }), '');
  // 多个用例文件：每个文件都要有
  files['e2e/tests/at.spec.ts'] = "test('AC-01-01 页面', async () => {});";
  t.acs[0].tests.push('e2e/tests/at.spec.ts');
  p = ran(t, runs({ backend: { 'TEST-a.xml': [['AC-01-01 主路径', 'passed', 'app.crm.AT']] }, e2e: {}, basic: {} }), { expected: e });
  assert.match(p, /e2e\/tests\/at.spec.ts：报告里没有这个文件里带编号的用例/);
});

test('该跑的 job 没有报告就失败；没列为该跑的才沿用上一次；全部都跑时不许沿用', () => {
  // 用例在 basic，basic 该跑却没有报告
  let p = ran(delivered2(), runs({ backend: { 'TEST-x.xml': [['x', 'passed', 'a.B']] } }), { expected: ['basic', 'backend'] });
  assert.match(p, /job basic 这次该跑，却没有测试报告/);
  assert.match(p, /scripts\/a.test.mjs：job basic 没有报告/);
  // basic 不在该跑名单：沿用上一次，单列
  const r = check(delivered2(), opts({ staticOnly: false, runs: runs({ backend: { 'TEST-x.xml': [['x', 'passed', 'a.B']] } }), expected: ['backend'] }));
  assert.deepEqual(r.problems, []);
  assert.ok(r.report.some((x) => x.includes('沿用上一次的：AC-01-01')));
  // 全部都跑
  p = ran(delivered2(), runs({ backend: { 'TEST-x.xml': [['x', 'passed', 'a.B']] } }), { expected: ['backend'], full: true });
  assert.match(p, /这次全部都跑，job basic 却没有报告/);
  assert.match(ran(delivered2(), runs({ basic: {} }), { expected: ['nope'] }), /不认识的 job：nope/);
});

test('已交付有第 1 批及以后时，不给报告又没写 --static 就失败', () => {
  const t = delivered2();
  assert.match(check(t, opts({ staticOnly: false })).problems.join('\n'), /必须给 --reports/);
  assert.ok(check(t, opts()).report.some((x) => x.includes('coverage-run job 按测试报告再查')));
});

test('运行时碰到推断实现的接口（响应头）的用例，AC 要标 dependsOnInferred（按 classname + 用例名精确对）', () => {
  const t = delivered2();
  const rep = nodeReport('scripts/a.test.mjs', [['AC-01-01 主路径', 'passed']]);
  assert.match(ran(t, runs({ basic: rep }, { basic: ['test\tAC-01-01 主路径'] })), /AC-01-01 的用例运行时调到了推断实现的接口/);
  // 只是标题结尾一样的别的用例不算
  assert.equal(ran(t, runs({ basic: rep }, { basic: ['test\t前缀 AC-01-01 主路径', 'other\tAC-01-01 主路径'] })), '');
  t.acs[0].dependsOnInferred = true;
  assert.equal(ran(t, runs({ basic: rep }, { basic: ['test\tAC-01-01 主路径'] })), '');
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

test('绕过：e2e 用例里出现 inferredHits 一律报错（PR #6 测试 🟡②：test.extend 覆盖自动夹具会绕过 expected-status 和推断计数），没被对照表引用的文件也查', () => {
  const t = base();
  files['e2e/tests/ov.spec.ts'] = "import { test as b } from '../support/fixtures';\nconst test = b.extend({ inferredHits: [async ({}, use) => use(), { auto: true }] });\ntest('AC-01-01 主路径', async () => {});";
  t.acs[0].tests = ['e2e/tests/ov.spec.ts'];
  const p = check(t, opts()).problems.join('\n');
  assert.match(p, /AC-01-01 的用例文件 e2e\/tests\/ov.spec.ts 出现 inferredHits/);
  assert.match(p, /e2e\/tests\/ov.spec.ts 里出现 inferredHits/);
  delete files['e2e/tests/ov.spec.ts'];
  files['e2e/tests/sub/x.spec.ts'] = "test('不在对照表里', async ({ inferredHits }) => {});";
  assert.match(check(base(), opts()).problems.join('\n'), /e2e\/tests\/sub\/x.spec.ts 里出现 inferredHits/);
  delete files['e2e/tests/sub/x.spec.ts'];
  files['e2e/tests/ok.spec.ts'] = "test('AC-01-01 主路径', async () => {});";
  assert.doesNotMatch(check(base(), opts()).problems.join('\n'), /inferredHits/);
  delete files['e2e/tests/ok.spec.ts'];
});

test('默认按真实目录列 e2e/tests：仓库里现有的 e2e 用例都没有 inferredHits', () => {
  assert.doesNotMatch(check({ acs: [], paths: [] }, { pinned: false, staticOnly: true }).problems.join('\n'), /inferredHits/);
});

// 只重跑失败的 job 时同一个 run 里同一个 job 有新旧两份报告（PR #7 的 coverage-run 读到了失败那次的旧报告）：每个 job 只认次数最大的那份
test('重跑：同一个 job 有几份报告时只认 --a 次数最大的（按数字比，a10 比 a9 新），旧的那次不读', () => {
  const dir = mkdtempSync(join(tmpdir(), 'reports-'));
  const put = (sub, cases) => {
    mkdirSync(join(dir, sub), { recursive: true });
    writeFileSync(join(dir, sub, 'r.xml'), xml(cases));
  };
  put('test-reports-e2e--a1', [['旧的那次', 'failed', 'login.spec.ts']]);
  put('test-reports-e2e--a10', [['AC-14-56 新的那次', 'passed', 'login.spec.ts']]);
  put('test-reports-e2e--a9', [['倒数第二次', 'passed', 'login.spec.ts']]);
  put('test-reports-backend--a1', [['AC-14-03 后端', 'passed', 'app.crm.X']]);
  put('test-reports-basic', [['本机不带后缀', 'passed', 'test']]);
  mkdirSync(join(dir, 'gitleaks-results.sarif'));
  const r = readReports(dir);
  assert.deepEqual([...r.jobsRan].sort(), ['backend', 'basic', 'e2e']);
  assert.deepEqual(r.cases.filter((c) => c.job === 'e2e').map((c) => c.name), ['AC-14-56 新的那次']);
  assert.equal(r.cases.length, 3);
});

test('CI：每个测试报告 artifact 的名字都带 --a${{ github.run_attempt }}，coverage-run 按 test-reports-* 收齐', () => {
  const ci = readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8');
  const names = [...ci.matchAll(/^\s+name: (test-reports-.+?)\s*$/gm)].map((m) => m[1]);
  assert.ok(names.length >= 6, `只找到 ${names.length} 个测试报告 artifact`);
  for (const n of names) assert.match(n, /--a\$\{\{ github\.run_attempt \}\}$/, `${n} 没带第几次运行`);
  assert.match(ci, /pattern: test-reports-\*/);
});

test('后台任务调到推断接口（job-inferred-hits*.txt）：单列一行显示，不算到任何用例头上、不改三栏（#94 审查第 1 条）', () => {
  // 接口名用假的（这个文件是 AC-39-02 的用例，静态扫会把真的推断命令名当成"用到推断"）
  const dir = mkdtempSync(join(tmpdir(), 'reports-'));
  mkdirSync(join(dir, 'test-reports-e2e'));
  writeFileSync(join(dir, 'test-reports-e2e', 'job-inferred-hits-e2e.txt'), 'demo/cmd_a\t12\ndemo/cmd_b\t1\n');
  writeFileSync(join(dir, 'test-reports-e2e', 'inferred-hits-e2e.txt'), 'smoke.spec.ts\tAC-01-01 x\n');
  const r = readReports(dir);
  assert.deepEqual([...r.jobInferred], [['demo/cmd_a', 12], ['demo/cmd_b', 1]]);
  assert.deepEqual([...r.inferred], ['smoke.spec.ts\tAC-01-01 x'], '后台任务的不进用例的推断名单');
  const out = check(base(), { ...opts(), runs: r });
  assert.match(out.report.join('\n'), /后台任务调到推断实现的接口.*demo\/cmd_a 12 次、demo\/cmd_b 1 次/);
  // 没有这个文件：不出这一行
  const empty = mkdtempSync(join(tmpdir(), 'reports-'));
  mkdirSync(join(empty, 'test-reports-e2e'));
  assert.doesNotMatch(check(base(), { ...opts(), runs: readReports(empty) }).report.join('\n'), /后台任务/);
});
