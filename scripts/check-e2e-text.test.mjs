// scripts/check-e2e-text.mjs 的测试（node --test scripts/）。
// PR #21 审查 🟡1 的绕法 a～d 各一个反例，每个反例只违反一条规则（同一行的正例对照着写在旁边）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { checkSource, checkRepo, configTestDir } from './check-e2e-text.mjs';

const count = (src) => checkSource('x.spec.ts', src).length;

test('正例：exact: true、正则、多行参数、方括号写法、引号键、四个方法都认', () => {
  const src = [
    "await expect(box.getByText(reason, { exact: true })).toBeVisible();",
    "await expect(page.getByText(/^已撤回/)).toBeVisible();",
    "await page.getByText(",
    "  '3 小时后（看橙色）',",
    "  { exact: true },",
    ").click();",
    "page['getByText']('a', { 'exact': true });",
    "page.getByPlaceholder('邮箱', { exact: true }); page.getByAltText(/logo/); page.getByTitle('t', { exact: true });",
    "const r = {}/2; page.getByText('b', { exact: true });",
  ].join('\n');
  assert.deepEqual(checkSource('a.spec.ts', src), []);
});

test('2026-12-11 审批挂起用例的原写法：拦下并给出行号', () => {
  const p = checkSource('approvals.spec.ts', "const box = page.getByTestId('test-box');\nawait expect(box.getByText(reason)).toBeVisible();");
  assert.equal(p.length, 1);
  assert.match(p[0], /^approvals\.spec\.ts:2：getByText 默认按子串匹配/);
});

test('绕过 a：首参以注释开头（注释里写正则或 exact 都不算）', () => {
  assert.equal(count('page.getByText(/* /x/ */ x);'), 1);
  assert.equal(count('page.getByText(/* c */ /x/);'), 0);
});

test('绕过 b：exact 出现在嵌套对象、第三个参数、函数调用、模板字符串里都不算', () => {
  assert.equal(count('page.getByText(x, { y: { exact: true } });'), 1);
  assert.equal(count('page.getByText(x, {}, { exact: true });'), 1);
  assert.equal(count('page.getByText(f({ exact: true }));'), 1);
  assert.equal(count('page.getByText(`${ {exact: true} }`);'), 1);
  assert.equal(count('page.getByText(x, { exact: false });'), 1);
  assert.equal(count("page.getByText(x /* , { exact: true } */);"), 1);
  assert.equal(count("page.getByText('exact: true');"), 1);
});

test('绕过 c：以正则开头的表达式不算正则', () => {
  assert.equal(count('page.getByText(/a/.source ? x : y);'), 1);
  assert.equal(count('page.getByText(/a/);'), 0);
});

test('绕过 d：{}/2 之类词法歧义不会吞掉同一行后面的调用', () => {
  assert.equal(count('const r = {}/2; page.getByText(x);'), 1);
  assert.equal(count("const r = /it's/; page.getByText(x);"), 1);
});

test('绕过：取成员当别名、解构、bind、方括号取成员、模板字符串里的调用、新纳入的三个方法都拦', () => {
  assert.equal(count("const g = page.getByText; g('入金冲正', { exact: true });"), 1);
  assert.equal(count("const { getByText } = page; getByText('a', { exact: true });"), 1);
  assert.equal(count("page.getByText.bind(page)('a', { exact: true });"), 1);
  assert.equal(count("page['getByText']('入金冲正');"), 1);
  assert.equal(count('const s = `${await page.getByText(name).textContent()}`;'), 1);
  assert.equal(count("page.getByPlaceholder('邮箱'); page.getByAltText('logo'); page.getByTitle('t');"), 3);
});

test('注释、字符串里提到 getByText 不算；否定断言写正则放行', () => {
  assert.equal(count("// 用 getByText('x') 会子串匹配\nconst why = 'getByText(x)';"), 0);
  assert.equal(count("await expect(box.getByText(/风控限制出金/)).toHaveCount(0);"), 0);
});

test('绕过（第 2 轮复审 🟡1）：exact: true 后面的展开、重复键能改回 false，都拦', () => {
  assert.equal(count('page.getByText(x, { exact: true, ...o });'), 1);
  assert.equal(count('page.getByText(x, { ...o, exact: true });'), 1);
  assert.equal(count('page.getByText(x, { exact: true, exact: false });'), 1);
  assert.equal(count("page.getByText(x, { exact: true, ['exact']: false });"), 1);
  assert.equal(count('page.getByText(x, { exact: true, [k]: false });'), 1);
  assert.equal(count('page.getByText(x, { exact: true });'), 0);
});

test('绕过（第 2 轮复审 🟢2）：第二个参数是变量也报', () => {
  assert.equal(count('const o = { exact: false }; page.getByText(x, o);'), 1);
});

test('绕过（第 2 轮复审 🟢3）：计算键解构、赋值解构、括号包住的方括号键都拦', () => {
  assert.equal(count("const { ['getByText']: g } = page; g(x, { exact: true });"), 1);
  assert.equal(count('let g; ({ getByText: g } = page); g(x, { exact: true });'), 1);
  assert.equal(count("page[('getByText')](x);"), 1);
  assert.equal(count("page[('getByText')](x, { exact: true });"), 0);
});

test('绕过：解析不了的文件直接报，不按容错树查；按后缀选 ScriptKind（tsx / jsx 里的 JSX 能解析）', () => {
  assert.match(checkSource('x.spec.ts', 'page.getByText(x, { exact: true ').join(), /解析不了/);
  assert.deepEqual(checkSource('x.spec.tsx', "const e = <div/>; page.getByText(x, { exact: true });"), []);
  assert.equal(checkSource('x.spec.jsx', 'const e = <div/>; page.getByText(x);').length, 1);
  assert.match(checkSource('x.spec.ts', 'const e = <div/>;').join(), /解析不了/);
});

/** 临时仓库：files { 相对路径: 内容 }，返回 checkRepo 的问题 */
function repoWith(files) {
  const root = mkdtempSync(join(tmpdir(), 'e2e-text-'));
  try {
    for (const [f, c] of Object.entries(files)) {
      mkdirSync(join(root, f, '..'), { recursive: true });
      writeFileSync(join(root, f), c);
    }
    return checkRepo(root);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test('绕过（第 2 轮复审 🟡2）：.js、.tsx、.mts、点目录、node_modules 之外都扫；testDir 指到 e2e 外的目录也扫', () => {
  const bad = 'page.getByText(x);\n';
  for (const f of ['e2e/tests/zz.spec.js', 'e2e/tests/zz2.spec.tsx', 'e2e/tests/zz3.spec.mts', 'e2e/tests/.hid/zz5.spec.ts', 'e2e/tests/zz6.spec.cjs']) {
    assert.equal(repoWith({ [f]: bad }).length, 1, f);
  }
  assert.deepEqual(repoWith({ 'e2e/node_modules/x/a.spec.ts': bad }), []);
  assert.equal(repoWith({ 'e2e/playwright.config.ts': "export default defineConfig({ testDir: '../other' });", 'other/a.spec.ts': bad }).length, 1);
});

test('绕过：配置里 testDir 不是字符串字面量就报，不静默缩小范围', () => {
  assert.match(configTestDir('c.ts', 'const d = "x"; export default defineConfig({ testDir: d });').error, /不是字符串字面量/);
  assert.equal(configTestDir('c.ts', "export default defineConfig({ testDir: './tests' });").dir, './tests');
  assert.match(repoWith({ 'e2e/playwright.config.ts': 'export default defineConfig({ testDir: D });' }).join(), /不是字符串字面量/);
});

test('仓库里现在的 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
