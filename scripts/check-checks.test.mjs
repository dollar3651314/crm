// scripts/check-checks.mjs 的测试（node --test scripts/）：真仓库通过；文件头列的"能拦的骗法"每种都有反例（PR #15 测试审查 🟡1🟡2 的 14 种写法逐条在下面）。
// 字面上必须带 skip / todo 的反例不标"绕过："（白名单不许绕过组用例里出现这两个词），照常断言被拦下。
import test from 'node:test';
import assert from 'node:assert/strict';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { auditChecks, auditRepo, auditTestFile, auditCi, auditHandScan, HAND_SCAN, stripJsComments, blankStrings, topLevelTests, RUNNER, RUN_LINE, SELF_LINE } from './check-checks.mjs';

const root = join(fileURLToPath(import.meta.url), '..', '..');
const CI = `jobs:\n  basic:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - name: 检查脚本的绕过组\n        run: ${SELF_LINE}\n      - name: 检查脚本自己的测试\n        run: ${RUN_LINE}\n      - name: 下一步\n        run: echo ok\n  ci-ok:\n    needs: [basic]\n    runs-on: ubuntu-latest\n    steps:\n      - run: echo ok\n`;
const SH = `#!/usr/bin/env bash\n# 注释\n${RUNNER.join('\n')}\n`;
const HEAD = "import test from 'node:test';\nimport assert from 'node:assert/strict';\nimport { check } from './check-x.mjs';\n";
const GOOD = `${HEAD}\ntest('绕过：注释里的写法也拦', () => {\n  assert.deepEqual(check('/* x */ y'), ['y']);\n});\n`;
/** 只看测试文件 check-x.test.mjs 的问题 */
const issues = (src) => auditTestFile('check-x.mjs', src).join('\n');
const ci = (c, r = SH) => auditCi(c, r).join('\n');

test('真仓库：每个 scripts/check-*.mjs 都有测试和有效的绕过组用例，CI 照常跑', () => {
  assert.deepEqual(auditRepo(root), []);
});

test('正例：有效的绕过组用例、辅助函数、子进程、async、单独的 assert(x)、解构出来的断言、除号后面注释里的 .only（PR #15 测试审查 🟢5 误报）', () => {
  assert.deepEqual(auditChecks({ 'scripts/check-x.mjs': '', 'scripts/check-x.test.mjs': GOOD }, CI, SH), []);
  const ok = [
    `${HEAD}const bad = (s) => assert.ok(check(s).length > 0, s);\n\ntest('绕过：辅助函数包一层', () => {\n  bad("x");\n});\n`,
    "import test from 'node:test';\nimport assert from 'node:assert/strict';\nimport { spawnSync } from 'node:child_process';\nconst run = (d) => spawnSync('node', ['scripts/check-x.mjs'], { cwd: d });\n\ntest('绕过：子进程', () => {\n  assert.equal(run('/tmp').status, 1);\n});\n",
    `${HEAD}test('绕过：async', async () => {\n  const r = await check('a');\n  assert(r);\n});\n`,
    `${HEAD}const { deepEqual } = assert;\ntest('绕过：解构', () => {\n  deepEqual(check('a'), []);\n});\n`,
    "import test from 'node:test';\nimport { deepEqual } from 'node:assert/strict';\nimport { check } from './check-x.mjs';\ntest('绕过：具名引入', () => {\n  deepEqual(check('a'), []);\n});\n",
    `${HEAD}const margin = 4;\nconst half = margin / 2; // 别用 test.only(…)\ntest('绕过：除号', () => {\n  assert.equal(check(half), 1);\n});\n`,
  ];
  for (const v of ok) assert.equal(issues(v), '', v);
});

test('绕过：没有测试文件、测试文件不引用被测脚本（测的是拷贝）', () => {
  assert.match(auditChecks({ 'scripts/check-x.mjs': '' }, CI, SH).join(), /没有 scripts\/check-x\.test\.mjs/);
  const copy = "import test from 'node:test';\nimport assert from 'node:assert/strict';\nconst check = (s) => [s];\n\ntest('绕过：拷贝', () => {\n  assert.deepEqual(check('a'), ['a']);\n});\n";
  assert.match(issues(copy), /没有引用 \.\/check-x\.mjs/);
  assert.match(issues(copy), /用例体里没调被测脚本/);
});

test('绕过：标记写在注释里、普通字符串里、多行模板字符串里的一行（审查 H）、缩进的用例里、模板字符串拼出来——都不算绕过组', () => {
  const variants = [
    `${HEAD}// test('绕过：只在注释里', () => { assert.ok(check(1)); });\ntest('普通', () => { assert.ok(check(1)); });\n`,
    `${HEAD}/*\ntest('绕过：块注释', () => { assert.ok(check(1)); });\n*/\n`,
    `${HEAD}const s = "test('绕过：字符串里', () => {})";\ntest('普通', () => { assert.ok(check(s)); });\n`,
    `${HEAD}const s = \`\ntest('绕过：模板里的一行', () => { assert.ok(check(1)); });\n\`;\ntest('普通', () => { assert.ok(check(s)); });\n`,
    `${HEAD}describe('组', () => {\n  test('绕过：缩进的', () => { assert.ok(check(1)); });\n});\n`,
    `${HEAD}const x = '';\ntest(\`\${x}绕过：拼出来的\`, () => { assert.ok(check(1)); });\n`,
  ];
  for (const v of variants) assert.match(issues(v), /没有绕过组用例/, v);
});

test('绕过：用例边界按括号配对——用例后面顶格定义、没人调用的函数里的断言不算（审查 F）', () => {
  const f = `${HEAD}test('绕过：f', () => {\n  check('a');\n});\nfunction later() {\n  assert.deepEqual(check('a'), []);\n}\n`;
  assert.match(issues(f), /没有真的断言/);
  const { tests } = topLevelTests(f);
  assert.equal(tests.length, 1);
  assert.doesNotMatch(f.slice(tests[0].start, tests[0].end), /later/);
});

test('跳过类骗法（字面上带 skip / todo，不标绕过组）：修饰、选项（字面量、计算属性、变量、展开）、t.skip / t[…]、子测试、换掉 test、别的用例 .only、describe.skip（审查 c 类）', () => {
  const body = "() => {\n  assert.deepEqual(check('a'), []);\n}";
  const cases = [
    [`test.skip('绕过：a', ${body});\n`, /test\.skip 不许/],
    [`test.todo('绕过：a', ${body});\n`, /test\.todo 不许/],
    [`test('绕过：a', { skip: true }, ${body});\n`, /只许两个参数/],
    [`test('绕过：a', { ['skip']: true }, ${body});\n`, /只许两个参数/],
    [`const opts = { skip: true };\ntest('绕过：a', opts, ${body});\n`, /只许两个参数/],
    [`const S = { skip: true };\ntest('绕过：a', { ...S }, ${body});\n`, /只许两个参数/],
    [`test('绕过：a', { todo: '以后' }, ${body});\n`, /只许两个参数/],
    ["test('绕过：a', (t) => {\n  t.skip();\n  assert.deepEqual(check('a'), []);\n});\n", /不带参数的箭头函数/],
    ["test('绕过：a', (t) => {\n  t['sk' + 'ip']();\n  assert.deepEqual(check('a'), []);\n});\n", /不带参数的箭头函数/],
    ["test('绕过：a', async (t) => {\n  await t.test('s', { skip: true }, () => assert.deepEqual(check('a'), []));\n});\n", /不带参数的箭头函数/],
    ["test('绕过：a', function () {\n  this.skip?.();\n  assert.deepEqual(check('a'), []);\n});\n", /不带参数的箭头函数/],
    ["test('绕过：a', () => {\n  test('s', { skip: true }, () => assert.deepEqual(check('a'), []));\n});\n", /子测试/],
    ["test('绕过：a', () => {\n  const why = 'skip';\n  assert.deepEqual(check(why), []);\n});\n", /skip \/ todo 字样/],
    ["const go = (s) => { if (s) return 'todo'; return check(s); };\ntest('绕过：a', () => {\n  assert.deepEqual(go('a'), []);\n});\n", /辅助函数里出现了 skip \/ todo/],
  ];
  for (const [v, re] of cases) assert.match(issues(HEAD + v), re, v);
  // 换掉 test：import { test as t0 } … const test = t0.skip
  const swap = "import { test as t0 } from 'node:test';\nimport assert from 'node:assert/strict';\nimport { check } from './check-x.mjs';\nconst test = t0.skip;\n" + `test('绕过：a', ${body});\n`;
  assert.match(issues(swap), /重新绑定了 test/);
  assert.match(issues(`import { it as test } from 'node:test';\n${HEAD.split('\n').slice(1).join('\n')}test('绕过：a', ${body});\n`), /重新绑定了 test/);
  assert.match(issues(`import { test } from './my-test.mjs';\nimport assert from 'node:assert/strict';\nimport { check } from './check-x.mjs';\ntest('绕过：a', ${body});\n`), /只许从 node:test 引进来/);
  assert.match(issues(`${GOOD}test.only('别的', () => { assert.ok(check(1)); });\n`), /\.only/);
  assert.match(issues(`${GOOD}test('别的', { only: true }, () => { assert.ok(check(1)); });\n`), /\.only/);
  assert.match(issues(`${GOOD}describe.skip('组', () => {});\n`), /describe\.skip/);
});

test('绕过：用例体没调被测脚本、没有断言、断言只有字面量、改掉断言、提前退出进程', () => {
  assert.match(issues(`${HEAD}test('绕过：没调', () => {\n  assert.deepEqual([1], [1]);\n});\n`), /没调被测脚本/);
  assert.match(issues(`${HEAD}test('绕过：没断言', () => {\n  check('a');\n});\n`), /没有真的断言/);
  assert.match(issues(`${HEAD}test('绕过：恒真', () => {\n  check('a');\n  assert.ok(true);\n  assert.equal(1, 1, 'x');\n});\n`), /没有真的断言/);
  assert.match(issues(`${HEAD}test('绕过：字符串', () => {\n  const y = [1];\n  assert.deepEqual(y, ["check('a')"]);\n});\n`), /没调被测脚本/);
  assert.match(issues(`${HEAD}assert.deepEqual = () => {};\n${GOOD.slice(HEAD.length)}`), /改了断言 assert 的成员/);
  assert.match(issues(`${HEAD}assert['ok'] = () => {};\n${GOOD.slice(HEAD.length)}`), /改了断言 assert 的成员/);
  for (const p of ['process.exit(0);', 'process.exitCode = 0;', "process.on('exit', () => {});"]) assert.match(issues(`${GOOD}${p}\n`), /碰了 process/, p);
});

test('绕过：CI 那一步不在、加条件、吞掉失败、job 级 if、前面的步骤塞环境变量、ci-ok 不等（审查 f 类）', () => {
  assert.equal(ci(CI), '');
  assert.match(ci('jobs: {}\n'), /没有跑 scripts\/node-junit\.sh/);
  const step = '      - name: 检查脚本自己的测试\n';
  assert.match(ci(CI.replace(step, `${step}        if: false\n`)), /只许有 name、run（多了 if）/);
  assert.match(ci(CI.replace(step, `${step}        continue-on-error: true\n`)), /多了 continue-on-error/);
  assert.match(ci(CI.replace(step, `${step}        env:\n          A: b\n`)), /多了 env/);
  assert.match(ci(CI.replace(step, `${step}        shell: bash\n`)), /多了 shell/);
  for (const tail of [' || true', ' || echo x', '; exit 0']) assert.match(ci(CI.replace(RUN_LINE, RUN_LINE + tail)), /run 只许是这一行/, tail);
  assert.match(ci(CI.replace(`run: ${RUN_LINE}`, `run: |\n          set +e\n          ${RUN_LINE}`)), /run 只许是这一行/);
  assert.match(ci(CI.replace(`run: ${RUN_LINE}`, `run: |\n          ${RUN_LINE}\n          echo ok`)), /run 只许是这一行/);
  assert.equal(ci(CI.replace(`run: ${RUN_LINE}`, `run: |\n          ${RUN_LINE}`)), '');
  assert.match(ci(CI.replace('    runs-on: ubuntu-latest\n    steps:\n      - uses', "    runs-on: ubuntu-latest\n    if: github.actor == 'x'\n    steps:\n      - uses")), /job basic 只许有 .*（多了 if/);
  assert.match(ci(CI.replace('    runs-on: ubuntu-latest\n    steps:\n      - uses', '    runs-on: ubuntu-latest\n    continue-on-error: true\n    steps:\n      - uses')), /job basic 只许有 .*（多了 continue-on-error/);
  assert.match(ci(CI.replace('      - uses: actions/checkout@v4\n', '      - uses: actions/checkout@v4\n      - run: echo "A=1" >> "$GITHUB_ENV"\n')), /GITHUB_ENV/);
  assert.match(ci(CI.replace('needs: [basic]', 'needs: [other]')), /ci-ok 的 needs 里没有 basic/);
});

test('绕过：check-checks 自己那一步也按白名单（PR #15 运维安全审查 🟢2）：加 continue-on-error、if、|| true、换成别的命令、整步删掉', () => {
  const self = '      - name: 检查脚本的绕过组\n';
  assert.match(ci(CI.replace(self, `${self}        continue-on-error: true\n`)), /跑 check-checks 的那一步只许有 name、run（多了 continue-on-error）/);
  assert.match(ci(CI.replace(self, `${self}        if: false\n`)), /跑 check-checks 的那一步只许有 name、run（多了 if）/);
  assert.match(ci(CI.replace(`run: ${SELF_LINE}`, `run: ${SELF_LINE} || true`)), /跑 check-checks 的那一步 run 只许是这一行/);
  assert.match(ci(CI.replace(`run: ${SELF_LINE}`, 'run: node scripts/check-checks.mjs; exit 0')), /跑 check-checks 的那一步 run 只许是这一行/);
  assert.match(ci(CI.replace(`${self}        run: ${SELF_LINE}\n`, '')), /没有跑 node scripts\/check-checks\.mjs 的那一步/);
  // 同一个 job 的问题只报一次
  const twice = ci(CI.replace('    runs-on: ubuntu-latest\n    steps:\n      - uses', "    runs-on: ubuntu-latest\n    if: github.actor == 'x'\n    steps:\n      - uses"));
  assert.equal(twice.split('\n').filter((l) => /job basic 只许有 .*（多了 if/.test(l)).length, 1);
});

test('绕过：带引号的键、shell、defaults、合并键 <<、流式写法、锚点（PR #16 测试审查 🟡1 的 ①～⑥：以前用正则认键名，这些都报 0 个问题）', () => {
  const self = '      - name: 检查脚本的绕过组\n';
  const tests = '      - name: 检查脚本自己的测试\n';
  const job = '    runs-on: ubuntu-latest\n    steps:\n      - uses';
  const cases = [
    // ① 步骤加 "if": false
    [CI.replace(self, `${self}        "if": false\n`), /跑 check-checks 的那一步只许有 name、run（多了 if）/],
    [CI.replace(tests, `${tests}        "if": false\n`), /跑检查脚本测试的那一步只许有 name、run（多了 if）/],
    // ② 'continue-on-error': true
    [CI.replace(self, `${self}        'continue-on-error': true\n`), /多了 continue-on-error/],
    // ③ "shell": "true {0}"（命令被换成 true）
    [CI.replace(self, `${self}        "shell": "true {0}"\n`), /多了 shell/],
    [CI.replace(self, `${self}        "shell": "true {0}"\n`), /步骤不许写 shell（jobs\.basic\.steps\[1\]）/],
    // ④ 顶层 defaults
    [`defaults:\n  run:\n    shell: "true {0}"\n${CI}`, /不许有 defaults（\.defaults）/],
    // ⑤ job 级 "continue-on-error"、job 级 defaults
    [CI.replace(job, `    runs-on: ubuntu-latest\n    "continue-on-error": true\n    steps:\n      - uses`), /job basic 只许有 .*（多了 continue-on-error/],
    [CI.replace(job, `    runs-on: ubuntu-latest\n    defaults:\n      run:\n        shell: "true {0}"\n    steps:\n      - uses`), /不许有 defaults（\.jobs\.basic\.defaults）/],
    // ⑥ 合并键
    [CI.replace(self, `${self}        <<: {continue-on-error: true}\n`), /不许用合并键 <</],
    // 别的步骤写 shell 也报
    [CI.replace('      - uses: actions/checkout@v4\n', '      - uses: actions/checkout@v4\n      - run: echo hi\n        shell: bash\n'), /步骤不许写 shell（jobs\.basic\.steps\[1\]）/],
    // 流式写法、锚点 / 别名：解析器还原成真正的键
    [CI.replace(`${self}        run: ${SELF_LINE}\n`, `      - { name: 检查脚本的绕过组, run: ${SELF_LINE}, continue-on-error: true }\n`), /跑 check-checks 的那一步只许有 name、run（多了 continue-on-error）/],
    [`x-anchor: &bad\n  if: false\n${CI.replace(`${self}        run: ${SELF_LINE}\n`, `      - name: 检查脚本的绕过组\n        run: ${SELF_LINE}\n        x: *bad\n`)}`, /多了 x/],
    // 重复的键：解析器报错
    [CI.replace(self, `${self}        run: echo 先\n`), /解析不了/],
  ];
  for (const [doc, re] of cases) assert.match(ci(doc), re, doc);
  // 对照：真正的 ci.yml 写法照常通过
  assert.equal(ci(CI), '');
});

test('node-junit.sh 白名单、NODE_OPTIONS（字面上带 skip，不标绕过组）：exit 0、set +e、筛用例、|| fail=1 只在注释里（审查 f 类）', () => {
  assert.match(ci(CI.replace('    runs-on: ubuntu-latest\n    steps:\n      - uses', '    runs-on: ubuntu-latest\n    env:\n      NODE_OPTIONS: --test-skip-pattern=绕过\n    steps:\n      - uses')), /NODE_OPTIONS/);
  assert.match(ci(CI.replace(step0(), `${step0()}        env:\n          NODE_OPTIONS: --test-skip-pattern=绕过\n`)), /NODE_OPTIONS/);
  const bad = [
    SH.replace('exit $fail', 'exit 0'),
    SH.replace('set -euo pipefail', 'set +e'),
    SH.replace('--test-reporter=spec', '--test-skip-pattern=绕过 --test-reporter=spec'),
    SH.replace('--test-reporter=spec', '--test-name-pattern=普通 --test-reporter=spec'),
    SH.replace('--test-reporter=spec', '--test-only --test-reporter=spec'),
    SH.replace(' || fail=1', ' # || fail=1'),
    SH.replace(' || fail=1', ' || true # || fail=1'),
    `${SH}exit 0\n`,
    SH.replace('exit $fail\n', ''),
  ];
  for (const r of bad) assert.match(ci(CI, r), /node-junit\.sh 去掉注释和空行后要和/, r);
});

function step0() {
  return '      - name: 检查脚本自己的测试\n';
}

test('去注释、去字符串：长度不变；字符串、模板字符串（含 ${…} 嵌套）、正则里的 // 不当注释；变量名以 in 结尾后的 / 是除号', () => {
  const x = "const u = 'http://x'; // 注释\nconst r = /\\/\\//; /* 块 */ const t = `a//b${`c//d`}e//f`;";
  const s = stripJsComments(x);
  assert.equal(s.length, x.length);
  assert.match(s, /'http:\/\/x'/);
  assert.match(s, /`a\/\/b\$\{`c\/\/d`\}e\/\/f`/);
  assert.doesNotMatch(s, /注释|块/);
  assert.equal(blankStrings("a('test.skip(')").includes('skip'), false);
  const m = 'const half = margin / 2; // 注释 x\nconst y = 1;';
  assert.equal(blankStrings(m).length, m.length);
  assert.match(blankStrings(m), /const y = 1;/);
  assert.match(blankStrings('return /a b/.test(s);'), /^return \/ {3}\/\.test\(s\);$/);
});

test('先选解析器：真仓库的 HAND_SCAN 名单每行都有效；没用正则的脚本不用登记', () => {
  const files = { 'scripts/check-a.mjs': "import ts from 'typescript';\n// 注释里的 /x/ 不算\nconst s = 'new RegExp(1)';\n" };
  assert.deepEqual(auditHandScan(files, {}), []);
  assert.deepEqual(auditHandScan({ 'scripts/check-a.mjs': 'const r = /x/;' }, { 'check-a.mjs': 'Dockerfile 没有解析器，按行认格式' }), []);
  assert.ok(Object.keys(HAND_SCAN).length > 0);
});

test('绕过：用了正则字面量没登记、new RegExp / RegExp(…) 没登记都拦', () => {
  for (const src of ['const r = /x/;', "const r = new RegExp('x');", "const r = RegExp('x');", 'const r = {}/2; const q = /y/;']) {
    assert.match(auditHandScan({ 'scripts/check-a.mjs': src }, {}).join('\n'), /没在 check-checks\.mjs 的 HAND_SCAN 登记理由/, src);
  }
});

test('绕过：名单里的脚本已删除、已不用正则、理由太短都算无效行', () => {
  assert.match(auditHandScan({}, { 'check-gone.mjs': '这是一条足够长的登记理由' }).join(), /已经不存在了/);
  assert.match(auditHandScan({ 'scripts/check-a.mjs': 'const s = 1;' }, { 'check-a.mjs': '这是一条足够长的登记理由' }).join(), /已经不用正则了/);
  assert.match(auditHandScan({ 'scripts/check-a.mjs': 'const r = /x/;' }, { 'check-a.mjs': '短' }).join(), /至少 10 个字/);
});

test('绕过：真仓库入口一定带 HAND_SCAN——没登记的正则脚本放进真仓库的文件集也拦', () => {
  const files = { 'scripts/check-new.mjs': 'const r = /x/;', 'scripts/check-new.test.mjs': GOOD.replace('./check-x.mjs', './check-new.mjs').replace('check(', 'check(') };
  assert.match(auditChecks(files, CI, SH, HAND_SCAN).join('\n'), /check-new\.mjs：用了正则/);
});

test('绕过（PR #21 第 2 轮复审 🟢1）：RegExp 别名、globalThis.RegExp、Reflect.construct、.match / .matchAll / .search 传字符串都算用了正则', () => {
  const srcs = [
    'const R = RegExp; const r = R("x");',
    'const r = new globalThis.RegExp("x");',
    'const r = Reflect.construct(RegExp, ["x"]);',
    'const m = s.match("a.b");',
    'const m = [...s.matchAll("a")];',
    'const k = s.search("a");',
  ];
  for (const src of srcs) assert.match(auditHandScan({ 'scripts/check-a.mjs': src }, {}).join('\n'), /没在 check-checks\.mjs 的 HAND_SCAN 登记理由/, src);
});

test('绕过（PR #21 第 2 轮复审 🟢1）：不叫 check-*.mjs 的脚本、子目录里的辅助模块也扫；import 到 scripts 外面的报；解析不了的报', () => {
  assert.match(auditHandScan({ 'scripts/lib/scan.mjs': 'export const r = /x/;' }, {}).join(), /scripts\/lib\/scan\.mjs：用了正则/);
  assert.match(auditHandScan({ 'scripts/report.mjs': 'const r = /x/;' }, {}).join(), /scripts\/report\.mjs：用了正则/);
  assert.match(auditHandScan({ 'scripts/check-a.mjs': "import { scan } from '../tools/scan.mjs';" }, {}).join(), /import 了 scripts\/ 外面的本地模块/);
  assert.match(auditHandScan({ 'scripts/check-a.mjs': 'const x = ;' }, {}).join(), /解析不了/);
  assert.deepEqual(auditHandScan({ 'scripts/node_modules/x/a.mjs': 'const r = /x/;', 'scripts/check-a.test.mjs': 'const r = /x/;' }, {}), []);
});
