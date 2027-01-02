// scripts/check-e2e-text.mjs 的测试（node --test scripts/）。
// PR #21 审查 🟡1 的绕法 a～d 各一个反例，每个反例只违反一条规则（同一行的正例对照着写在旁边）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { checkSource, checkRepo, configTestDir } from './check-e2e-text.mjs';

const count = (src) => checkSource('x.spec.ts', src).length;
/** 只数第三条规则（下拉选择器）的；第四条规则（crm-e2e#1）加上以后，第三条的正例照样要求它不报 */
const count3 = (src) => checkSource('x.spec.ts', src).filter((p) => p.includes('antd 下拉选择器')).length;
/** 只数第四条规则（点选项要经 chooseOption） */
const count4 = (src) => checkSource('x.spec.ts', src).filter((p) => p.includes('chooseOption')).length;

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

// 第二条规则：弹窗用 shownDialog（C165 ③ 第 2 次：PR #21 动画中点击落空、PR #43 动画中量坐标）
test('弹窗 正例：shownDialog 拿的弹窗照常点和量；断言弹窗不在（toBeHidden / toHaveCount(0) / not.toBeVisible / not.toBeAttached）放行；别的 role 不管', () => {
  const src = [
    'const d = await shownDialog(page);',
    "await d.getByRole('button', { name: /确\\s*定/ }).click();",
    "await expect(page.getByRole('dialog')).toBeHidden();",
    "await expect(page.getByRole('dialog')).toHaveCount(0);",
    "await expect(page.getByRole('dialog')).not.toBeVisible();",
    "await expect(admin.getByRole('alertdialog')).not.toBeAttached();",
    "await page.getByRole('button', { name: '新建' }).click(); page.getByRole('combobox');",
  ].join('\n');
  assert.deepEqual(checkSource('a.spec.ts', src), []);
  // fixtures.ts 里 shownDialog 自己可以直接拿
  assert.deepEqual(checkSource('e2e/support/fixtures.ts', "export async function shownDialog(page) { const d = page.getByRole('dialog'); return d; }"), []);
});

test('弹窗 PR #43 staff-roles-layout 的原写法：拦下并给出行号', () => {
  const p = checkSource('l.spec.ts', "await btn.click();\nconst dialog = page.getByRole('dialog');\nconst k = await dialog.getByRole('checkbox').boundingBox();");
  assert.equal(p.length, 1);
  assert.match(p[0], /^l\.spec\.ts:2：直接 getByRole\('dialog'\)/);
});

test('绕过：弹窗换写法——双引号、模板字符串、括号、方括号取成员、大小写和空格、alertdialog 都拦', () => {
  assert.equal(count('page.getByRole("dialog").click();'), 1);
  assert.equal(count('page.getByRole(`dialog`).click();'), 1);
  assert.equal(count("page.getByRole(('dialog')).click();"), 1);
  assert.equal(count("page['getByRole']('dialog').click();"), 1);
  assert.equal(count("page.getByRole(' Dialog ').click();"), 1);
  assert.equal(count("page.getByRole('alertdialog').click();"), 1);
});

test('绕过：role 不写字面量（变量、拼接、带 ${} 的模板）、getByRole 取成员当别名 / 解构 / bind 都拦', () => {
  assert.equal(count("const r = 'dialog'; page.getByRole(r).click();"), 1);
  assert.equal(count("page.getByRole('dia' + 'log').click();"), 1);
  assert.equal(count("const x = 'log'; page.getByRole(`dia${x}`).click();"), 1);
  assert.equal(count("const g = page.getByRole; g('dialog');"), 1);
  assert.equal(count("const { getByRole } = page; getByRole('dialog');"), 1);
  assert.equal(count("page.getByRole.bind(page)('dialog');"), 1);
});

test('绕过：用选择器拿弹窗（[role=dialog]、role=dialog、.ant-modal）都拦', () => {
  assert.equal(count("page.locator('[role=dialog]').click();"), 1);
  assert.equal(count("page.locator('role=dialog');"), 1);
  assert.equal(count("page.locator('.ant-modal-content').boundingBox();"), 1);
  assert.equal(count("page.frameLocator('[role=\"dialog\"]');"), 1);
});

test('绕过：伪装成"断言不在"——toBeVisible、not.toBeHidden、toHaveCount(1)、expect 之后接着点、包在别的函数里、fixtures.ts 里别的函数，都拦', () => {
  assert.equal(count("await expect(page.getByRole('dialog')).toBeVisible();"), 1);
  assert.equal(count("await expect(page.getByRole('dialog')).not.toBeHidden();"), 1);
  assert.equal(count("await expect(page.getByRole('dialog')).toHaveCount(1);"), 1);
  assert.equal(count("await expect(page.getByRole('dialog').getByRole('button')).toBeHidden();"), 1);
  assert.equal(count("await expect(wrap(page.getByRole('dialog'))).toBeHidden();"), 1);
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function other(page) { return page.getByRole('dialog'); }").length, 1);
  assert.equal(checkSource('e2e/tests/x.spec.ts', "async function shownDialog(page) { return page.getByRole('dialog'); }").length, 1);
});

// PR #45 审查 🟡：选择器不经过 locator 字面量参数也能拿到弹窗
test('绕过：弹窗选择器先存进常量、waitForSelector、page.click、page.$、模板字面量的静态部分，都拦', () => {
  assert.equal(count("const SEL = '.ant-modal'; await page.locator(SEL).click();"), 1);
  assert.equal(count("await page.waitForSelector('.ant-modal-wrap');"), 1);
  assert.equal(count("await page.click('.ant-modal button');"), 1);
  assert.equal(count("const d = await page.$('[role=dialog]');"), 1);
  assert.equal(count("const d = await page.$('[role=\"alertdialog\"]');"), 1);
  assert.equal(count("await page.locator(`${root} .ant-modal-footer button`).click();"), 1);
  assert.equal(count("await page.locator(`${root}[role = dialog]`).click();"), 1);
  assert.equal(count("await expectNoLayoutProblems(page, 'x', { scope: '.ANT-MODAL' });"), 1);
});

test('弹窗选择器 正例：断言不在 expect(page.locator(\'.ant-modal\')).toBeHidden() 放行；shownDialog 自己放行；Locator 当 scope 不报；别的 ant- 类不管', () => {
  assert.equal(count("await expect(page.locator('.ant-modal')).toBeHidden();"), 0);
  assert.equal(count("await expect(page.locator('.ant-modal-wrap')).toHaveCount(0);"), 0);
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function shownDialog(page) { return page.locator('.ant-modal'); }").length, 0);
  assert.equal(count("const d = await shownDialog(page); await expectNoLayoutProblems(page, 'x', { scope: d });"), 0);
  assert.equal(count("await page.locator('.ant-picker-dropdown').click();"), 0);
  // 断言不在之后又拿来点：照样拦
  assert.equal(count("await page.locator('.ant-modal').click();"), 1);
});

test('下拉 2026-12-22 L19 IB 列表 390 宽的原写法：拦下并给出行号；修好的写法放行', () => {
  const p = checkSource('list-range-all-layout.spec.ts', "await span.click();\nawait page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)').getByTitle('Last 30 days', { exact: true }).click();");
  assert.equal(p.length, 1);
  assert.match(p[0], /^list-range-all-layout\.spec\.ts:2：字符串里写了 antd 下拉选择器/);
  // crm-e2e#1 起这两种写法归第四条规则报（直接 .click() 选项）；第三条照旧不报
  assert.equal(count3("await span.click();\nawait (await shownSelectDropdown(page)).getByTitle('Last 30 days', { exact: true }).click();"), 0);
  assert.equal(count3("await dropdownOption(await shownSelectDropdown(page), /^销售B2C1$/).click();"), 0);
  assert.equal(count("await span.click();\nawait chooseOption((await shownSelectDropdown(page)).getByTitle('Last 30 days', { exact: true }));"), 0);
  assert.equal(count("await chooseOption(dropdownOption(await shownSelectDropdown(page), /^销售B2C1$/));"), 0);
});

test('绕过：下拉换写法——只拿选项（.ant-select-item-option）、双引号、模板字符串静态部分、先存常量、大小写、waitForSelector / page.click，都拦', () => {
  assert.equal(count("await page.locator('.ant-select-item-option', { hasText: '泰国' }).first().click();"), 1);
  assert.equal(count('await page.locator(".ant-select-dropdown .ant-select-item").click();'), 1);
  assert.equal(count("await page.locator(`.ant-select-dropdown [title=\"${t}\"]`).click();"), 1);
  assert.equal(count("const DD = '.ANT-SELECT-DROPDOWN'; await page.locator(DD).click();"), 1);
  assert.equal(count("await page.waitForSelector('.ant-select-dropdown'); await page.click('.ant-select-item-option');"), 2);
  assert.equal(count("const b = await page.locator('.ant-select-dropdown').boundingBox();"), 1);
});

test('下拉 正例：断言下拉不在放行；fixtures.ts 的 shownSelectDropdown / dropdownOption 放行、里面别的函数不放行；正则查类名不管', () => {
  assert.equal(count("await expect(page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)')).toHaveCount(0);"), 0);
  assert.equal(count("await expect(page.locator('.ant-select-dropdown')).toBeHidden();"), 0);
  assert.equal(count("await expect(opt).toHaveClass(/ant-select-item-option-disabled/);"), 0);
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function shownSelectDropdown(page) { return page.locator('.ant-select-dropdown'); }\nexport function dropdownOption(d, t) { return d.locator('.ant-select-item-option', { hasText: t }); }").length, 0);
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function other(page) { return page.locator('.ant-select-dropdown'); }").length, 1);
  assert.equal(checkSource('x/fixtures.ts', "export async function shownSelectDropdown(page) { return page.locator('.ant-select-dropdown'); }").length, 1);
  // 断言不在之后又拿来点：照样拦
  assert.equal(count("await page.locator('.ant-select-dropdown').click();"), 1);
});

test('点选项 crm-e2e#1 portal-kyc-ui 的原写法：拦下并给出行号；改成 chooseOption 放行', () => {
  const src = "async function pick(page, label, name) {\n  const sel = page.getByRole('combobox', { name: label });\n  await sel.click();\n  await sel.fill(name);\n  await dropdownOption(await shownSelectDropdown(page), name).first().click();\n}";
  const p = checkSource('portal-kyc-ui.spec.ts', src);
  assert.equal(p.length, 1);
  assert.match(p[0], /^portal-kyc-ui\.spec\.ts:5：下拉选项直接 \.click\(\)/);
  assert.equal(count(src.replace('await dropdownOption(await shownSelectDropdown(page), name).first().click();', 'await chooseOption(dropdownOption(await shownSelectDropdown(page), name).first());')), 0);
  // 点选择框本身（不经这两个函数）不管
  assert.equal(count4("await page.getByRole('combobox', { name: '国籍' }).click();"), 0);
});

test('绕过：点选项换写法——getByTitle、nth / filter 链、括号、先存变量、别名套别名、返回选项的箭头函数、dblclick / tap / dispatchEvent、取成员不调用，都拦', () => {
  assert.equal(count4("await (await shownSelectDropdown(page)).getByTitle('未读', { exact: true }).click();"), 1);
  assert.equal(count4("await dropdownOption(d, '泰国').nth(0).filter({ visible: true }).click({ force: true });"), 1);
  assert.equal(count4("await ((dropdownOption(d, '泰国'))).click();"), 1);
  assert.equal(count4("const o = dropdownOption(d, '泰国');\nawait o.click();"), 1);
  assert.equal(count4("const o = dropdownOption(d, '泰国');\nconst o2 = o.first();\nconst o3 = o2;\nawait o3.click();"), 1);
  assert.equal(count4("const opt = async (t) => (await shownSelectDropdown(page)).getByTitle(t, { exact: true });\nawait (await opt('近 30 天')).click();"), 1);
  assert.equal(count4("const d = await shownSelectDropdown(page);\nawait d.getByTitle('x', { exact: true }).click();"), 1);
  assert.equal(count4("await dropdownOption(d, 'a').dblclick(); await dropdownOption(d, 'b').tap(); await dropdownOption(d, 'c').dispatchEvent('click');"), 3);
  assert.equal(count4("const c = dropdownOption(d, 'a').click;"), 1);
  assert.equal(count4("await dropdownOption(d, 'a')['click']();"), 1);
});

test('点选项 正例：chooseOption 包住放行；只断言选项不点放行；chooseOption 里点的是参数不报；没有按文件 / 函数名的放行', () => {
  assert.equal(count4("const opt = dropdownOption(d, 'x');\nawait expect(opt).toHaveClass(/ant-select-item-option-disabled/);\nawait expect(opt).toHaveText('x');"), 0);
  assert.equal(count4("const o = dropdownOption(d, '泰国');\nawait chooseOption(o);"), 0);
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function chooseOption(option) { await option.click(); }\nexport function dropdownOption(d, t) { return d; }").length, 0);
  // fixtures.ts 里照样拦；叫 chooseOption 的函数里直接点 dropdownOption(…) 也拦（不按名字放行）
  assert.equal(checkSource('e2e/support/fixtures.ts', "export async function other(d) { await dropdownOption(d, 'x').click(); }").filter((p) => p.includes('chooseOption')).length, 1);
  assert.equal(count4("async function chooseOption(d) { await dropdownOption(d, 'x').click(); }"), 1);
  // 变量名撞车：同名变量不分作用域，宁可多报
  assert.equal(count4("function a() { const o = dropdownOption(d, 'x'); }\nfunction b(o) { return o.click(); }"), 1);
});

test('仓库里现在的 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
