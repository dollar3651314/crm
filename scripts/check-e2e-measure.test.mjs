// scripts/check-e2e-measure.mjs 的测试（node --test scripts/）。
// 先是 #114 的原写法（要报）和 PR #116 修好的写法（要过），再是绕过组（每条一种绕法，旁边对照着写放行的写法），最后是"拦不了"和扫真仓库。
import test from 'node:test';
import assert from 'node:assert/strict';
import { checkSource, checkRepo, selectorParts } from './check-e2e-measure.mjs';

const count = (src, name = 'x.spec.ts') => checkSource(name, src).length;

/** #114 时 portal-accounts.spec.ts 的 headerFits（只等了时区标记） */
const OLD_HEADER = `
async function headerFits(page: Page, label: string) {
  await expect(page.getByTestId('server-tz')).toBeVisible();
  const boxes = await page.evaluate(() =>
    [...document.querySelectorAll('.ptop .lg, .ptop .pnav a, .ptop .server-tz, .ptop > .ant-btn, .tabbar a')]
      .map((el) => { const r = el.getBoundingClientRect(); return { l: r.left }; }),
  );
  expect(boxes.length, label).toBeGreaterThanOrEqual(7);
}`;
/** PR #116 修好的写法：量之前等导航五项 */
const NEW_HEADER = OLD_HEADER.replace(
  "toBeVisible();\n  const boxes",
  "toBeVisible();\n  await expect(page.locator('.ptop .pnav a:visible, .tabbar a:visible'), `${label}：导航到齐`).toHaveCount(5);\n  const boxes",
);

test('#114 的原写法（只等了时区标记）要报，行号指到 evaluate', () => {
  const p = checkSource('e2e/tests/portal-accounts.spec.ts', OLD_HEADER);
  assert.equal(p.length, 1);
  assert.match(p[0], /^e2e\/tests\/portal-accounts\.spec\.ts:4：evaluate 里量的是 \.ptop \.lg, \.ptop \.pnav a/);
});

test('PR #116 修好的写法（先等导航五项）通过', () => {
  assert.notEqual(NEW_HEADER, OLD_HEADER);
  assert.deepEqual(checkSource('e2e/tests/portal-accounts.spec.ts', NEW_HEADER), []);
});

test('正例：evaluateAll 前 toHaveCount / toBeVisible / waitFor 同一个 locator（变量、.first()）都认', () => {
  const ok = [
    "test('a', async ({ page }) => { await expect(page.locator('td span')).toHaveCount(2); const t = await page.locator('td span').evaluateAll((els) => els.map((e) => e.getBoundingClientRect().top)); });",
    "test('a', async ({ page }) => { const k = page.locator('.kpi'); await expect(k.first()).toBeVisible(); await k.evaluateAll((es) => es.map((e) => e.offsetLeft)); });",
    "test('a', async ({ page }) => { const k = page.getByTestId('x'); await k.waitFor(); await k.evaluateAll((es) => es.map((e) => e.clientWidth)); });",
    "test('a', async ({ page }) => { await page.waitForSelector('.a'); await page.evaluate(() => document.querySelectorAll('.a').length && document.querySelector('.a')!.scrollWidth); });",
  ];
  for (const src of ok) assert.deepEqual(checkSource('x.spec.ts', src), [], src);
});

test('不读排版的 evaluate、locator.evaluate（Playwright 自己等这一个元素）、整页横滑不在范围内', () => {
  const src = [
    "test('a', async ({ page }) => {",
    "  await page.evaluate(() => localStorage.setItem('k', 'v'));",
    "  await page.locator('.box').evaluate((el) => [el.scrollWidth, el.clientWidth]);",
    "  await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth);",
    "});",
  ].join('\n');
  assert.deepEqual(checkSource('x.spec.ts', src), []);
});

test('绕过：a 等写在别的函数里（量之前调的辅助函数、嵌在回调里）不算', () => {
  const inHelper = `async function ready(page) { await expect(page.locator('.a')).toHaveCount(3); }
async function m(page) { await ready(page); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.getBoundingClientRect().top)); }`;
  assert.equal(count(inHelper), 1);
  const inCallback = `async function m(page) { [1].forEach(async () => { await expect(page.locator('.a')).toHaveCount(3); });
  return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.getBoundingClientRect().top)); }`;
  assert.equal(count(inCallback), 1);
  assert.equal(count(inHelper.replace('await ready(page);', "await expect(page.locator('.a')).toHaveCount(3);")), 0);
});

test('绕过：b 等的是别的选择器 / 别的 locator（#114 就是只等了时区标记）不算', () => {
  const other = `async function m(page) { await expect(page.locator('.b')).toBeVisible(); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.getBoundingClientRect().top)); }`;
  assert.equal(count(other), 1);
  const otherLoc = `async function m(page) { await expect(page.getByTestId('tz')).toBeVisible(); await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }`;
  assert.equal(count(otherLoc), 1);
  // 等的选择器比量的多出一段也不算（不是被量集合的子集）
  const wider = `async function m(page) { await expect(page.locator('.a, .z')).toHaveCount(2); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.getBoundingClientRect().top)); }`;
  assert.equal(count(wider), 1);
});

test('绕过：c 量的函数不写在调用里（辅助函数、变量、字符串），一律报', () => {
  assert.equal(count("const read = () => [...document.querySelectorAll('.a')].map((e) => e.getBoundingClientRect().top);\nasync function m(page) { return page.evaluate(read); }"), 1);
  assert.equal(count("async function m(page) { return page.evaluate(\"document.querySelector('.a').getBoundingClientRect().top\"); }"), 1);
  assert.equal(count("async function m(page, loc) { return loc.evaluateAll(readTops); }"), 1);
  assert.equal(count("async function m(page) { return page.$$eval('.a', readTops); }"), 1);
});

test('绕过：d querySelectorAll 的选择器是带 ${…} 的模板或变量，看不出量的是谁，报；纯模板字面量照字面量算', () => {
  const tpl = "async function m(page) { await expect(page.locator('.a')).toHaveCount(1); return page.evaluate(() => [...document.querySelectorAll(`.${'a'}`)].map((e) => e.getBoundingClientRect().top)); }";
  assert.equal(count(tpl), 1);
  const plain = "async function m(page) { await expect(page.locator('.a')).toHaveCount(1); return page.evaluate(() => [...document.querySelectorAll(`.a`)].map((e) => e.getBoundingClientRect().top)); }";
  assert.equal(count(plain), 0);
  const viaArg = "async function m(page, sel) { await expect(page.locator(sel)).toHaveCount(1); return page.evaluate((s) => [...document.querySelectorAll(s)].map((e) => e.getBoundingClientRect().top), sel); }";
  assert.equal(count(viaArg), 1);
});

test('绕过：e $$eval / $eval / 方括号取 evaluateAll 量排版之前没等，报；等了同一个选择器就过', () => {
  assert.equal(count("async function m(page) { return page.$$eval('.a', (es) => es.map((e) => e.getBoundingClientRect().top)); }"), 1);
  assert.equal(count("async function m(page) { return page.$eval('.a', (e) => e.offsetWidth); }"), 1);
  assert.equal(count("async function m(page) { return page.locator('.a')['evaluateAll']((es) => es.map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page) { await expect(page.locator('.a')).toHaveCount(2); return page.$$eval('.a', (es) => es.map((e) => e.getBoundingClientRect().top)); }"), 0);
});

test('绕过：f 等没 await、写在量之后、否定断言（not / toHaveCount(0) / visible: false）都不算', () => {
  const tail = "return page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }";
  assert.equal(count(`async function m(page) { expect(page.locator('.a')).toHaveCount(2); ${tail}`), 1);
  assert.equal(count(`async function m(page) { const t = await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); await expect(page.locator('.a')).toHaveCount(2); return t; }`), 1);
  assert.equal(count(`async function m(page) { await expect(page.locator('.a')).not.toBeVisible(); ${tail}`), 1);
  assert.equal(count(`async function m(page) { await expect(page.locator('.a')).toHaveCount(0); ${tail}`), 1);
  assert.equal(count(`async function m(page) { await expect(page.locator('.a')).toBeVisible({ visible: false }); ${tail}`), 1);
  assert.equal(count(`async function m(page) { await page.locator('.a').waitFor({ state: 'hidden' }); ${tail}`), 1);
  assert.equal(count(`async function m(page) { await expect(page.locator('.a')).toHaveCount(2); ${tail}`), 0);
});

test('绕过：g evaluate 取成员当别名、解构、bind，一律报；el[\'getBoundingClientRect\'] 照样认作量排版', () => {
  assert.equal(count("async function m(page) { const ev = page.evaluate; }"), 1);
  assert.equal(count("async function m(page) { const { evaluateAll } = page.locator('.a'); }"), 1);
  assert.equal(count("async function m(page) { page.evaluate.bind(page); }"), 1);
  assert.equal(count("async function m(page) { return page.locator('.a').evaluateAll((es) => es.map((e) => e['getBoundingClientRect']().top)); }"), 1);
});

test('放行只认 support/layout.ts 的 layoutProblems、support/contrast.ts 的 contrastProblems（扫描型）；别处同名函数照报', () => {
  const sweep = "export async function layoutProblems(page) { return page.evaluate(({ s }) => [...document.querySelectorAll(s)].map((e) => e.getBoundingClientRect().width), { s: 'td' }); }";
  assert.deepEqual(checkSource('e2e/support/layout.ts', sweep), []);
  assert.equal(checkSource('e2e/tests/x.spec.ts', sweep).length, 1);
});

test('选择器按顶层逗号拆，括号、引号里的逗号不拆，:visible 去掉', () => {
  assert.deepEqual(selectorParts('.ptop .pnav a:visible, .tabbar a'), ['.ptop .pnav a', '.tabbar a']);
  assert.deepEqual(selectorParts(':is(.a, .b) > i, [title="x,y"]'), [':is(.a, .b) > i', '[title="x,y"]']);
});

test('拦不了 1：只等了被量集合里的一部分（比如只等 LOGO），按规则"S 或它的子集"放行，只能靠审查', () => {
  const partial = OLD_HEADER.replace("page.getByTestId('server-tz')", "page.locator('.ptop .lg')");
  assert.equal(count(partial), 0);
});

test('拦不了 2：整页测量（document / window）前没等内容、boundingBox()、动态拼出来的成员名，都不报', () => {
  assert.equal(count("async function m(page) { return page.evaluate(() => document.documentElement.scrollWidth); }"), 0);
  assert.equal(count("async function m(page) { return page.locator('.a').boundingBox(); }"), 0);
  assert.equal(count("async function m(page) { return page.locator('.a').evaluateAll((es) => es.map((e) => e['get' + 'BoundingClientRect']().top)); }"), 0);
});

test('解析不了的文件直接报', () => {
  const p = checkSource('x.spec.ts', 'await page.evaluate(() => {');
  assert.equal(p.length, 1);
  assert.match(p[0], /解析不了/);
});

test('扫真仓库：现有 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
