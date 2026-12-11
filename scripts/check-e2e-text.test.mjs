// scripts/check-e2e-text.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { checkSource, checkRepo, codeOnly } from './check-e2e-text.mjs';

test('exact: true、正则、多行参数里的 exact: true：通过', () => {
  const src = [
    "await expect(box.getByText(reason, { exact: true })).toBeVisible();",
    "await expect(page.getByText(/^已撤回/)).toBeVisible();",
    "await page.getByText(",
    "  '3 小时后（看橙色）',",
    "  { exact: true },",
    ").click();",
  ].join('\n');
  assert.deepEqual(checkSource('a.spec.ts', src), []);
});

test('2026-12-11 审批挂起用例的原写法：拦下并给出行号', () => {
  const src = "const box = page.getByTestId('test-box');\nawait expect(box.getByText(reason)).toBeVisible();";
  const p = checkSource('approvals.spec.ts', src);
  assert.equal(p.length, 1);
  assert.match(p[0], /^approvals\.spec\.ts:2：getByText 默认按子串匹配/);
});

test('绕过：exact: false、exact 只写在注释或字符串里、取成员当别名、方括号取成员都拦', () => {
  const bad = [
    "page.getByText('入金冲正', { exact: false })",
    "page.getByText('入金冲正' /* exact: true */)",
    "page.getByText('exact: true')",
    "const g = page.getByText; g('入金冲正', { exact: true })",
    "page['getByText']('入金冲正')",
  ];
  for (const s of bad) assert.equal(checkSource('x.ts', s).length, 1, s);
});

test('绕过：模板字符串 ${…} 里调的 getByText 也查；注释、字符串里提到 getByText 不算', () => {
  assert.equal(checkSource('x.ts', 'const s = `${await page.getByText(name).textContent()}`;').length, 1);
  assert.deepEqual(checkSource('x.ts', "// 用 getByText('x') 会子串匹配\nconst why = 'getByText(x)';"), []);
});

test('正则字面量里的引号不会让后面的代码被当成字符串', () => {
  const src = "const r = /it's/;\npage.getByText(name);";
  assert.equal(checkSource('x.ts', src).length, 1);
  assert.equal(codeOnly('a\n// b\nc').split('\n').length, 3);
});

test('仓库里现在的 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
