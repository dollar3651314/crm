// scripts/check-e2e-text.mjs 的测试（node --test scripts/）。
// PR #21 审查 🟡1 的绕法 a～d 各一个反例，每个反例只违反一条规则（同一行的正例对照着写在旁边）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { checkSource, checkRepo } from './check-e2e-text.mjs';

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

test('仓库里现在的 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
