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
