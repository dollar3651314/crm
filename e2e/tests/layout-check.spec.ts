import { expect, test } from '../support/fixtures';
import { layoutProblems } from '../support/layout';

// support/layout.ts 的反例页面（第 1 批 D4-2 PR #27 联合审查）：故意做坏的排版要被抓到，好的排版一条都不报——
// 证明接到审计、通知、员工页用例里的检查不是空转。不连后端，页面用 setContent 直接写。

const BAD = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:300px;border-collapse:collapse">
  <thead><tr><th style="width:30px">数据范围</th><th style="width:270px">邮箱</th></tr></thead>
  <tbody><tr><td>全部</td><td>a@example.test</td></tr></tbody>
</table>
<table style="table-layout:fixed;width:400px"><tbody><tr><td style="width:200px"><span style="white-space:nowrap">WithdrawalVerificationForCustomer</span></td><td style="width:200px">改了什么</td></tr></tbody></table>
<span class="ant-tag" style="display:inline-block;width:16px">在职</span>
<button style="width:40px;overflow-wrap:anywhere">Change</button>
<div class="dl-card-title" style="width:300px">WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces</div>
</body></html>`;

const GOOD = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="width:600px"><thead><tr><th>数据范围</th><th>Email</th></tr></thead><tbody><tr><td>全部</td><td>a@example.test</td></tr></tbody></table>
<span class="ant-tag">在职</span><button>Change role</button>
<div class="dl-card-title" style="width:200px">WithdrawalVerificationForCustomerAccountNumber51002993WithoutSpaces</div>
<div class="dl-card-title" style="width:120px">Alexandra Konstantinopolskaya</div>
</body></html>`;

test('排版检查反例：表头"数据范围"折成两行、格子 30px、标签"在职"逐字竖排、按钮里的英文词折断、不折行的长串压到隔壁列都被抓到', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 600 });
  await page.setContent(BAD);
  const p = await layoutProblems(page);
  expect(p.some((s) => s.startsWith('词"数据范围"被拆成')), p.join('\n')).toBe(true);
  expect(p.some((s) => s.startsWith('词"在职"被拆成')), p.join('\n')).toBe(true);
  expect(p.some((s) => s.startsWith('词"Change"被拆成')), p.join('\n')).toBe(true);
  // 30px 的表头格、同一列的 30px 数据格
  expect(p.filter((s) => /^格子宽 3\dpx < 56px/.test(s)).length, p.join('\n')).toBe(2);
  // 不折行的长串压到隔壁列上
  expect(p.some((s) => /^内容超出格子 \d+px：<td>WithdrawalVerificationForCusto/.test(s)), p.join('\n')).toBe(true);
  // 没空格的长串（> 14 个字母）本来就允许折行，不报
  expect(p.some((s) => s.startsWith('词') && s.includes('Withdrawal')), p.join('\n')).toBe(false);
});

test('排版检查正例：正常的表格、标签、按钮、长串折行的卡片标题、按空格折行的名字一条都不报', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 600 });
  await page.setContent(GOOD);
  expect(await layoutProblems(page)).toEqual([]);
});

// PR #27 第 3 轮复审：把审计表的样式换回 be697b6 时，英文 1280 / 1440 下 Operator 92px、Changes 94px、Reason 82px，每行约 6 个字母，
// 但表头没拆、格子也 ≥ 56px，①② 都不报。下面两张表照这个样子做：表头短、格子都 ≥ 56px，只有 ④（正文被挤成竖条）能抓到。
const SQUEEZED_EN = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:900px;border-collapse:collapse"><thead><tr>
  <th style="width:540px">Time</th><th style="width:92px">Operator</th><th style="width:94px">Changes</th><th style="width:82px">Reason</th><th style="width:92px">IP</th>
</tr></thead><tbody><tr>
  <td>2026-12-10 09:58:00</td>
  <td style="overflow-wrap:anywhere">SupervisorWithdrawalVerificationForCustomerAccountNumber51002993</td>
  <td style="overflow-wrap:anywhere">Status: Active → Disabled; note: WithdrawalVerificationForCustomer</td>
  <td style="overflow-wrap:anywhere">Verified WithdrawalVerificationForCustomerAccountNumber51002993</td>
  <td>203.0.113.45</td>
</tr></tbody></table></body></html>`;
const SQUEEZED_ZH = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:1100px;border-collapse:collapse"><thead><tr>
  <th style="width:860px">时间</th><th style="width:81px">改动</th><th style="width:71px">原因</th><th style="width:88px">IP</th>
</tr></thead><tbody><tr>
  <td>2026-12-10 09:58:00</td>
  <td style="overflow-wrap:anywhere">状态：在职 → 已禁用；附带：下线了 3 个登录会话</td>
  <td style="overflow-wrap:anywhere">已核对 WithdrawalVerificationForCustomerAccountNumber51002993</td>
  <td>203.0.113.45</td>
</tr></tbody></table></body></html>`;

test('排版检查反例（英文挤压表格）：表头没拆、格子都 ≥ 56px，正文每行只剩几个字母——只靠"正文被挤成竖条"抓到经办人、改动、原因三格', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(SQUEEZED_EN);
  const p = await layoutProblems(page);
  expect(p.filter((s) => !s.startsWith('正文被挤成竖条')), p.join('\n')).toEqual([]);
  expect(p.filter((s) => s.startsWith('正文被挤成竖条')).map((s) => s.replace(/^.*：<td[^>]*>/, '').slice(0, 8)), p.join('\n')).toEqual(['Supervis', 'Status: ', 'Verified']);
});

test('排版检查反例（中文 1440 挤压表格）："改动"81px、"原因"71px 只靠"正文被挤成竖条"抓到；时间、IP 不报', async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 600 });
  await page.setContent(SQUEEZED_ZH);
  const p = await layoutProblems(page);
  expect(p.filter((s) => !s.startsWith('正文被挤成竖条')), p.join('\n')).toEqual([]);
  expect(p.filter((s) => s.startsWith('正文被挤成竖条')).map((s) => s.replace(/^.*：<td[^>]*>/, '').slice(0, 3)), p.join('\n')).toEqual(['状态：', '已核对']);
});

// D4-3（PR #27 复审 🟡2）：第④类以前按单个文本节点算，每个字包一层 span / b 后 60～70px 的窄格也不报；只折 2 行的短词（"已绑/定"）也漏。
// 下面的表照员工列表 1280 中文的样子做：表头短、格子都 ≥ 56px。
const SPLIT = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:1000px;border-collapse:collapse"><thead><tr>
  <th style="width:758px">时间</th><th style="width:66px">改动</th><th style="width:66px">原因</th><th style="width:110px">IP</th>
</tr></thead><tbody><tr>
  <td>2026-12-10 09:58:00</td>
  <td>${[...'状态：在职变成已禁用，附带下线了三个登录会话'].map((c) => `<span>${c}</span>`).join('')}</td>
  <td style="overflow-wrap:anywhere">${[...'Verified withdrawal request'].map((c) => (c === ' ' ? ' ' : `<b>${c}</b>`)).join('')}</td>
  <td>203.0.113.45</td>
</tr></tbody></table></body></html>`;
const SHORT = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:600px;border-collapse:collapse"><thead><tr>
  <th style="width:420px">邮箱</th><th style="width:60px">2FA</th><th style="width:60px">名字</th><th style="width:60px">状态</th>
</tr></thead><tbody><tr>
  <td>a@example.test</td><td style="padding:0 16px">已绑定</td><td style="padding:0 16px">Staff 1</td><td style="padding:0 16px"><span>已</span><span>绑</span><span>定</span></td>
</tr></tbody></table></body></html>`;

test('排版检查反例（拆成多个元素）：每个字包一层 span / b 的窄格照样按整格算，"改动""原因"两格报"正文被挤成竖条"', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(SPLIT);
  const p = await layoutProblems(page);
  expect(p.filter((s) => s.startsWith('正文被挤成竖条')).map((s) => s.replace(/^.*：<td[^>]*>/, '').slice(0, 3)), p.join('\n')).toEqual(['状态：', 'Ver']);
  expect(p.filter((s) => !s.startsWith('正文被挤成竖条')), p.join('\n')).toEqual([]);
});

test('排版检查反例（短词折 2 行）："已绑定"折成"已绑/定"（含拆成 3 个 span 的写法）、"Staff 1"折成两行都报；只折 2 行的不算竖条', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(SHORT);
  const p = await layoutProblems(page);
  expect(p.filter((s) => s.startsWith('正文被挤成竖条')), p.join('\n')).toEqual([]);
  expect(p.filter((s) => s.startsWith('词"已绑定"被拆成 2 行')).length, p.join('\n')).toBe(2);
  expect(p.filter((s) => s.startsWith('短词"已绑定"折成 2 行')).length, p.join('\n')).toBe(2);
  expect(p.some((s) => s.startsWith('短词"Staff1"折成 2 行')), p.join('\n')).toBe(true);
});

// D4-3（PR #27 复审 🟢3）：以前按字母个数估宽度（汉字 2、其余 1），全大写英文、粗体数字每个字比估的宽，110px 的格子每行不到 12 个"字"就误报。
// 现在按实际渲染宽度（最宽的一行不到 7em 才算），这两格每行约 7.6em，不报。
const WIDE_CHARS = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:700px;border-collapse:collapse"><thead><tr>
  <th style="width:480px">时间</th><th style="width:110px">Code</th><th style="width:110px">Amount</th>
</tr></thead><tbody><tr>
  <td>2026-12-10 09:58:00</td>
  <td style="overflow-wrap:anywhere">WITHDRAWALVERIFICATIONMANDATORYDOCUMENTREVIEW</td>
  <td style="overflow-wrap:anywhere;font-weight:700">4111111111111111222233334444555566667777</td>
</tr></tbody></table></body></html>`;

test('排版检查正例（按实际宽度）：110px 格子里的全大写英文、粗体数字折成几行不算"被挤成竖条"', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(WIDE_CHARS);
  expect(await layoutProblems(page)).toEqual([]);
});

// D4-3 第 2 轮（🟡1）：以前把 inline-block 也当成一块，"已绑"和"定"各包一个 inline-block、每个字一个 inline-block、
// .ant-tag 里"在""职"各一个 inline-block，折成 2 行都报 0 条。现在光秃秃的 inline-block（没有内边距、边框、外边距、底色）不算边界。
const IB = 'style="display:inline-block"';
const INLINE_BLOCK = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:600px;border-collapse:collapse"><thead><tr>
  <th style="width:480px">邮箱</th><th style="width:60px">2FA</th><th style="width:60px">状态</th>
</tr></thead><tbody><tr>
  <td>a@example.test</td>
  <td style="padding:0 16px"><span ${IB}>已绑</span><span ${IB}>定</span></td>
  <td style="padding:0 16px">${[...'已绑定'].map((c) => `<span ${IB}>${c}</span>`).join('')}</td>
</tr></tbody></table>
<span class="ant-tag" style="display:inline-block;width:16px;padding:0 4px;border:1px solid #999"><span ${IB}>在</span><span ${IB}>职</span></span>
</body></html>`;

test('排版检查反例（inline-block 拆字）："已绑"+"定"两个 inline-block、每个字一个 inline-block，折成 2 行都报', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(INLINE_BLOCK);
  const p = await layoutProblems(page, { scope: 'table' });
  expect(p.filter((s) => s.startsWith('词"已绑定"被拆成 2 行')).length, p.join('\n')).toBe(2);
  expect(p.filter((s) => s.startsWith('短词"已绑定"折成 2 行')).length, p.join('\n')).toBe(2);
  expect(p.filter((s) => !/^(词|短词)"已绑定"/.test(s)), p.join('\n')).toEqual([]);
});

test('排版检查反例（tag 里 inline-block）：.ant-tag 里"在""职"各一个 inline-block、逐字竖排，报"在职"被拆', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(INLINE_BLOCK);
  const p = await layoutProblems(page);
  expect(p.filter((s) => s.startsWith('词"在职"被拆成 2 行')).length, p.join('\n')).toBe(1);
});

// 正例：两个相邻的 .ant-tag（有内边距、边框、外边距，看得出是两个框）在窄格里一个一行，不当成一个词"超管财务"。
// PR #28 复审：以前用"超管 + 审批员"，连起来 5 个字、10 个字宽，超过短块的 8 个字宽，就算检查把两个 tag 当成一个词也不报——正例抓不住"框不算边界"的变异；
// 换成"超管 + 财务"（合起来 8 个字宽）后，那种变异会报"超管财务"被拆
const TAGS = `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:600px;border-collapse:collapse"><thead><tr>
  <th style="width:500px">邮箱</th><th style="width:100px">角色</th>
</tr></thead><tbody><tr>
  <td>a@example.test</td>
  <td style="padding:0 8px">${['超管', '财务'].map((t) => `<span class="ant-tag" style="display:inline-block;padding:0 7px;border:1px solid #999;margin-right:8px">${t}</span>`).join('')}</td>
</tr></tbody></table></body></html>`;

test('排版检查正例（相邻的 tag）：两个 .ant-tag 在窄格里各占一行，不报', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(TAGS);
  await expect(page.locator('td .ant-tag')).toHaveCount(2);
  const tops = await page.locator('td .ant-tag').evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
  expect(new Set(tops).size, '两个 tag 应该各占一行').toBe(2);
  expect(await layoutProblems(page)).toEqual([]);
});

// PR #28 复审：只有"看得见的框"才算词的边界。下面每页一个 64px 的格子（左右内边距 16px，内容宽 32px，放得下一个两字块、放不下两个），
// 放两个两字的 inline 盒子"超管""财务"，各折一行。
const pair = (style: string) => `<!doctype html><html><body style="font:14px sans-serif;margin:0">
<table style="table-layout:fixed;width:600px;border-collapse:collapse"><thead><tr>
  <th style="width:536px">邮箱</th><th style="width:64px">角色</th>
</tr></thead><tbody><tr>
  <td>a@example.test</td>
  <td style="padding:0 16px">${['超管', '财务'].map((t) => `<span style="${style}">${t}</span>`).join('')}</td>
</tr></tbody></table></body></html>`;

// 反例：看不见的"框"不算边界，两个盒子按一个词"超管财务"算，折成两行要报
const INVISIBLE_BOXES: [string, string][] = [
  ['透明边框', 'display:inline-block;border:1px solid transparent'],
  ['0.5px 内边距', 'display:inline-block;padding:0 0.5px'],
  ['全透明的白底 rgba(255,255,255,0)', 'display:inline-block;background:rgba(255,255,255,0)'],
  ['光秃的 inline-flex', 'display:inline-flex'],
  ['光秃的 inline-grid', 'display:inline-grid'],
  ['透明阴影', 'display:inline-block;box-shadow:0 0 0 1px transparent'],
  ['偏移、模糊、扩散都是 0 的阴影', 'display:inline-block;box-shadow:0 0 0 0 #999'],
];
for (const [label, style] of INVISIBLE_BOXES) {
  test(`排版检查反例（看不见的框）：${label}的两个盒子按一个词算，"超管财务"折成两行被报`, async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 600 });
    await page.setContent(pair(style));
    await expect(page.locator('td span')).toHaveCount(2);
    await expect(page.locator('td span')).toHaveCount(2);
  const tops = await page.locator('td span').evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
    expect(new Set(tops).size, '两个盒子应该各占一行').toBe(2);
    const p = await layoutProblems(page);
    expect(p.filter((x) => x.startsWith('词"超管财务"被拆成 2 行')).length, p.join('\n')).toBe(1);
  });
}

// 正例：只有其中一样看得见的框（边框、内边距、外边距、底色、阴影），两个盒子就是两块，各占一行不报；
// 光秃的 inline-block 紧挨着用 box-shadow 画框的元素也不报（PR #28 复审指出的误报）
const VISIBLE_BOXES: [string, string][] = [
  ['1px 灰边框', 'display:inline-block;border:1px solid #999'],
  ['1px 内边距', 'display:inline-block;padding:0 1px'],
  ['1px 外边距', 'display:inline-block;margin-right:1px'],
  ['不透明度 0.04 的底色', 'display:inline-block;background:rgba(0,0,0,0.04)'],
  ['box-shadow 画的框', 'display:inline-block;box-shadow:0 0 0 1px #999'],
  // 浏览器对 oklch() 写的颜色原样返回（不换成 rgb），认不出的颜色写法要当成看得见
  ['oklch() 写颜色的边框', 'display:inline-block;border:1px solid oklch(60% 0 0)'],
];
for (const [label, style] of VISIBLE_BOXES) {
  test(`排版检查正例（看得见的框）：只有${label}的两个盒子各占一行，不报`, async ({ page }) => {
    await page.setViewportSize({ width: 1280, height: 600 });
    await page.setContent(pair(style));
    await expect(page.locator('td span')).toHaveCount(2);
    await expect(page.locator('td span')).toHaveCount(2);
  const tops = await page.locator('td span').evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
    expect(new Set(tops).size, '两个盒子应该各占一行').toBe(2);
    expect(await layoutProblems(page)).toEqual([]);
  });
}

test('排版检查正例（光秃 inline-block 挨着阴影框）："超管"是光秃的 inline-block、"财务"用 box-shadow 画框，各占一行不报', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 600 });
  await page.setContent(
    pair('display:inline-block').replace(/<span style="display:inline-block">财务<\/span>/, '<span style="display:inline-block;box-shadow:0 0 0 1px #d9d9d9">财务</span>'),
  );
  expect(await page.locator('td span').nth(1).evaluate((e) => getComputedStyle(e).boxShadow)).toContain('1px');
  await expect(page.locator('td span')).toHaveCount(2);
  const tops = await page.locator('td span').evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
  expect(new Set(tops).size, '两个盒子应该各占一行').toBe(2);
  expect(await layoutProblems(page)).toEqual([]);
});
