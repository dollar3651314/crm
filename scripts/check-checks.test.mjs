// scripts/check-checks.mjs 的测试（node --test scripts/）：真仓库通过；文件头列的"能拦的骗法"每种都有反例。
import test from 'node:test';
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { auditChecks, auditRepo, auditTestFile, auditCi, stripJsComments, blankStrings } from './check-checks.mjs';

const root = join(fileURLToPath(import.meta.url), '..', '..');
const CI = 'jobs:\n  basic:\n    steps:\n      - name: 检查脚本自己的测试\n        run: |\n          scripts/node-junit.sh reports scripts/*.test.mjs\n      - name: 下一步\n        run: echo ok\n';
const RUNNER = 'for f in "$@"; do\n  node --test --test-reporter=spec "$f" || fail=1\ndone\nexit $fail\n';
const HEAD = "import test from 'node:test';\nimport assert from 'node:assert/strict';\nimport { check } from './check-x.mjs';\n";
const GOOD = `${HEAD}\ntest('绕过：注释里的写法也拦', () => {\n  assert.deepEqual(check('/* x */ y'), ['y']);\n});\n`;
/** 只看测试文件 check-x.test.mjs 的问题 */
const issues = (src) => auditTestFile('check-x.mjs', src).join('\n');

test('真仓库：每个 scripts/check-*.mjs 都有测试和有效的绕过组用例，CI 照常跑', () => {
  assert.deepEqual(auditRepo(root), []);
});

test('正例：有效的绕过组用例、辅助函数里的断言和调用、字符串里写的 test.skip 不算跳过', () => {
  assert.deepEqual(auditChecks({ 'scripts/check-x.mjs': '', 'scripts/check-x.test.mjs': GOOD }, CI, RUNNER), []);
  const helper = `${HEAD}const bad = (s) => assert.ok(check(s).length > 0, s);\n\ntest('绕过：辅助函数包一层', () => {\n  bad("test.skip('x')");\n});\n`;
  assert.equal(issues(helper), '');
  // 子进程跑脚本的写法：写了脚本文件名也算调到
  const spawn = "import test from 'node:test';\nimport assert from 'node:assert/strict';\nimport { spawnSync } from 'node:child_process';\nconst run = (d) => spawnSync('node', ['scripts/check-x.mjs'], { cwd: d });\n\ntest('绕过：子进程', () => {\n  assert.equal(run('/tmp').status, 1);\n});\n";
  assert.equal(issues(spawn), '');
});

test('绕过：没有测试文件、测试文件不引用被测脚本（测的是拷贝）', () => {
  assert.match(auditChecks({ 'scripts/check-x.mjs': '' }, CI, RUNNER).join(), /没有 scripts\/check-x\.test\.mjs/);
  const copy = "import test from 'node:test';\nimport assert from 'node:assert/strict';\nconst check = (s) => [s];\n\ntest('绕过：拷贝', () => {\n  assert.deepEqual(check('a'), ['a']);\n});\n";
  assert.match(issues(copy), /没有引用 \.\/check-x\.mjs/);
  assert.match(issues(copy), /用例体里没调被测脚本/);
});

test('绕过：标记写在注释里、普通字符串里、缩进的用例里、模板字符串拼出来——都不算绕过组', () => {
  const variants = [
    `${HEAD}// test('绕过：只在注释里', () => { assert.ok(check(1)); });\ntest('普通', () => { assert.ok(check(1)); });\n`,
    `${HEAD}/*\ntest('绕过：块注释', () => { assert.ok(check(1)); });\n*/\n`,
    `${HEAD}const s = "test('绕过：字符串里', () => {})";\ntest('普通', () => { assert.ok(check(s)); });\n`,
    `${HEAD}describe('组', () => {\n  test('绕过：缩进的', () => { assert.ok(check(1)); });\n});\n`,
    `${HEAD}const x = '';\ntest(\`\${x}绕过：拼出来的\`, () => { assert.ok(check(1)); });\n`,
  ];
  for (const v of variants) assert.match(issues(v), /没有绕过组用例/, v);
});

test('绕过：绕过组用例 skip / todo / only，选项里 skip，用例里 t.skip()，文件里别的用例 .only、describe.skip', () => {
  const body = "() => {\n  assert.deepEqual(check('a'), []);\n}";
  for (const v of [`test.skip('绕过：a', ${body});\n`, `test.todo('绕过：a', ${body});\n`, `test('绕过：a', { skip: true }, ${body});\n`,
    `test('绕过：a', { todo: '以后' }, ${body});\n`, "test('绕过：a', (t) => {\n  t.skip();\n  assert.deepEqual(check('a'), []);\n});\n"]) {
    assert.match(issues(HEAD + v), /不算：.*(跳过|skip)/, v);
  }
  assert.match(issues(`${GOOD}test.only('别的', () => { assert.ok(check(1)); });\n`), /\.only/);
  assert.match(issues(`${GOOD}describe.skip('组', () => {});\n`), /describe\.skip/);
});

test('绕过：绕过组用例没调被测脚本、没有断言、断言只有字面量', () => {
  assert.match(issues(`${HEAD}test('绕过：没调', () => {\n  assert.deepEqual([1], [1]);\n});\n`), /没调被测脚本/);
  assert.match(issues(`${HEAD}test('绕过：没断言', () => {\n  check('a');\n});\n`), /没有真的断言/);
  assert.match(issues(`${HEAD}test('绕过：恒真', () => {\n  check('a');\n  assert.ok(true);\n  assert.equal(1, 1, 'x');\n});\n`), /没有真的断言/);
  // 被测脚本的名字只出现在字符串里不算调到
  assert.match(issues(`${HEAD}test('绕过：字符串', () => {\n  const y = [1];\n  assert.deepEqual(y, ["check('a')"]);\n});\n`), /没调被测脚本/);
});

test('绕过：CI 那一步不在、吞掉失败；node-junit.sh 筛用例或不记失败', () => {
  assert.match(auditCi('jobs: {}\n', RUNNER).join(), /没有 scripts\/node-junit\.sh/);
  assert.match(auditCi(CI.replace('scripts/*.test.mjs', 'scripts/*.test.mjs || true'), RUNNER).join(), /吞掉了失败/);
  assert.match(auditCi(CI.replace('      - name: 检查脚本自己的测试\n', '      - name: 检查脚本自己的测试\n        continue-on-error: true\n'), RUNNER).join(), /吞掉了失败/);
  assert.match(auditCi(CI, RUNNER.replace('--test-reporter=spec', '--test-skip-pattern=绕过')).join(), /筛掉用例/);
  assert.match(auditCi(CI, RUNNER.replace('--test-reporter=spec', '--test-name-pattern=普通')).join(), /筛掉用例/);
  assert.match(auditCi(CI, RUNNER.replace(' || fail=1', '')).join(), /没有把 node --test 的失败记下来/);
  assert.deepEqual(auditCi(CI, RUNNER), []);
});

test('去注释、去字符串：长度不变；字符串、模板字符串、正则里的 // 不当注释', () => {
  const x = "const u = 'http://x'; // 注释\nconst r = /\\/\\//; /* 块 */ const t = `a//b`;";
  const s = stripJsComments(x);
  assert.equal(s.length, x.length);
  assert.match(s, /'http:\/\/x'/);
  assert.match(s, /`a\/\/b`/);
  assert.doesNotMatch(s, /注释|块/);
  assert.equal(blankStrings("a('test.skip(')").includes('skip'), false);
});
