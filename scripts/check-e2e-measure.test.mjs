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
/** 修好的写法：量之前等导航五项，再等 LOGO、时区、语言按钮（被量的每一段都等到） */
const NEW_HEADER = OLD_HEADER.replace(
  "toBeVisible();\n  const boxes",
  "toBeVisible();\n  await expect(page.locator('.ptop .pnav a:visible, .tabbar a:visible'), `${label}：导航到齐`).toHaveCount(5);\n  await expect(page.locator('.ptop .lg, .ptop .server-tz, .ptop > .ant-btn')).toHaveCount(3);\n  const boxes",
);

test('#114 的原写法（只等了时区标记）要报，行号指到 evaluate', () => {
  const p = checkSource('e2e/tests/portal-accounts.spec.ts', OLD_HEADER);
  assert.equal(p.length, 1);
  assert.match(p[0], /^e2e\/tests\/portal-accounts\.spec\.ts:4：evaluate 量的是 \.ptop \.lg, \.ptop \.pnav a/);
});

test('修好的写法（导航五项 + LOGO、时区、语言按钮，被量的每一段都等到）通过', () => {
  assert.notEqual(NEW_HEADER, OLD_HEADER);
  assert.deepEqual(checkSource('e2e/tests/portal-accounts.spec.ts', NEW_HEADER), []);
});

test('正例：evaluateAll 前 toHaveCount / toBeAttached / toHaveText([…]) / waitFor 同一个 locator（变量）都认', () => {
  const ok = [
    "test('a', async ({ page }) => { await expect(page.locator('td span')).toHaveCount(2); const t = await page.locator('td span').evaluateAll((els) => els.map((e) => e.getBoundingClientRect().top)); });",
    "test('a', async ({ page }) => { const k = page.locator('.kpi'); await expect(k).toBeAttached(); await expect(k).toHaveText(['a', 'b']); await k.evaluateAll((es) => es.map((e) => e.offsetLeft)); });",
    "test('a', async ({ page }) => { const k = page.getByTestId('x'); await k.waitFor(); await k.evaluateAll((es) => es.map((e) => e.clientWidth)); });",
    "test('a', async ({ page }) => { await page.waitForSelector('.a'); await page.evaluate(() => document.querySelector('.a')!.scrollWidth); });",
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

test('拦不了 1：整页测量（document / window）前没等内容、boundingBox()、动态拼出来的成员名，都不报', () => {
  assert.equal(count("async function m(page) { return page.evaluate(() => document.documentElement.scrollWidth); }"), 0);
  assert.equal(count("async function m(page) { return page.locator('.a').boundingBox(); }"), 0);
  assert.equal(count("async function m(page) { return page.locator('.a').evaluateAll((es) => es.map((e) => e['get' + 'BoundingClientRect']().top)); }"), 0);
});

test('绕过：h 审查实测的写法：#114 原代码把时区标记换成 page.locator 写的 .ptop .server-tz（等了早出来的一段，导航没等），要报', () => {
  const v = OLD_HEADER.replace("page.getByTestId('server-tz')", "page.locator('.ptop .server-tz')");
  assert.notEqual(v, OLD_HEADER);
  const p = checkSource('x.spec.ts', v);
  assert.equal(p.length, 1);
  assert.match(p[0], /其中 \.ptop \.lg, \.ptop \.pnav a, \.ptop > \.ant-btn, \.tabbar a 之前没等到/);
});

test('绕过：i #114 原代码的 3 种等价改写（只等 LOGO、waitForSelector 时区、变量 + waitFor 语言按钮）都要报', () => {
  const variants = [
    OLD_HEADER.replace("await expect(page.getByTestId('server-tz')).toBeVisible();", "await expect(page.locator('.ptop .lg')).toBeVisible();"),
    OLD_HEADER.replace("await expect(page.getByTestId('server-tz')).toBeVisible();", "await page.waitForSelector('.ptop .server-tz');"),
    OLD_HEADER.replace("await expect(page.getByTestId('server-tz')).toBeVisible();", "const btn = page.locator('.ptop > .ant-btn');\n  await btn.waitFor();"),
  ];
  for (const v of variants) {
    assert.notEqual(v, OLD_HEADER);
    assert.equal(count(v), 1, v);
  }
});

test('绕过：j 拿一批元素逐个量（locator.all()、page.$$、page.$、elementHandles、evaluateHandle 里 querySelectorAll）之前没等，报；等了就过', () => {
  assert.equal(count("async function m(page) { for (const el of await page.locator('.a').all()) await el.boundingBox(); }"), 1);
  assert.equal(count("async function m(page) { await expect(page.locator('.a')).toHaveCount(3); for (const el of await page.locator('.a').all()) await el.boundingBox(); }"), 0);
  assert.equal(count("async function m(page) { const hs = await page.$$('.a'); }"), 1);
  assert.equal(count("async function m(page) { const h = await page.$('.a'); }"), 1);
  assert.equal(count("async function m(page) { await page.waitForSelector('.a'); const h = await page.$('.a'); }"), 0);
  assert.equal(count("async function m(page) { const hs = await page.locator('.a').elementHandles(); }"), 1);
  assert.equal(count("async function m(page) { const h = await page.evaluateHandle(() => document.querySelectorAll('.a')); }"), 1);
  // Promise.all 带参数，不是 locator.all()
  assert.equal(count("async function m(page) { await Promise.all([page.goto('/')]); }"), 0);
});

test('绕过：k 量一批（evaluateAll、$$eval、querySelectorAll）时只等了 first() / nth() / waitForSelector（等到一个就返回），不算', () => {
  assert.equal(count("async function m(page) { const k = page.locator('.a'); await expect(k.first()).toBeVisible(); await k.evaluateAll((es) => es.map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page) { await expect(page.locator('.a').nth(0)).toBeVisible(); await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page) { await page.waitForSelector('.a'); return page.$$eval('.a', (es) => es.map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page) { await page.waitForSelector('.a'); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.offsetTop)); }"), 1);
});

test('绕过：l 等的是别的对象（dialog 里的同名选择器），量的是 page 上的，不算', () => {
  assert.equal(count("async function m(page, dialog) { await expect(dialog.locator('.a')).toHaveCount(2); await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page, dialog) { await expect(dialog.locator('.a')).toHaveCount(2); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.offsetTop)); }"), 1);
  assert.equal(count("async function m(page) { const nav = page.locator('.a'); await expect(nav).toHaveCount(2); return page.evaluate(() => [...document.querySelectorAll('.a')].map((e) => e.offsetTop)); }"), 0);
});

test('放行：expect.poll / toPass 里量（会一直重试）、同一个 page 刚 setContent 的静态页', () => {
  assert.equal(count("async function m(page) { await expect.poll(async () => page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop))).toEqual([1, 2]); }"), 0);
  assert.equal(count("async function m(page) { await expect(async () => { await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }).toPass(); }"), 0);
  assert.equal(count("async function m(page) { await page.setContent('<i class=a></i>'); await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }"), 0);
  // setContent 的是别的 page 不算
  assert.equal(count("async function m(page, other) { await other.setContent('<i class=a></i>'); await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }"), 1);
});

test('拦不了 2：try / catch 吞掉的等、动态拼出来的成员名、toHaveCount(n) 里 n 是值为 0 的变量，都当成等过', () => {
  const tail = "await page.locator('.a').evaluateAll((es) => es.map((e) => e.offsetTop)); }";
  assert.equal(count(`async function m(page) { try { await expect(page.locator('.a')).toHaveCount(2); } catch {} ${tail}`), 0);
  assert.equal(count(`async function m(page) { const n = 0; await expect(page.locator('.a')).toHaveCount(n); ${tail}`), 0);
  assert.equal(count("async function m(page) { return page.locator('.a')['evaluate' + 'All']((es) => es.map((e) => e.offsetTop)); }"), 0);
});

test('解析不了的文件直接报', () => {
  const p = checkSource('x.spec.ts', 'await page.evaluate(() => {');
  assert.equal(p.length, 1);
  assert.match(p[0], /解析不了/);
});

test('扫真仓库：现有 e2e 全部通过', () => {
  assert.deepEqual(checkRepo(), []);
});
