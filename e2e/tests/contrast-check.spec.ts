import { expect, test } from '../support/fixtures';
import { contrastProblems } from '../support/contrast';

// support/contrast.ts 的反例和正例（D4-3 第 2 轮 🟡2、🟢1）：故意做的低对比度标签、主按钮要被抓到，够的不报。不连后端，页面用 setContent 直接写。

const BAD = `<!doctype html><html><body style="font:14px sans-serif;margin:0;background:#fffdf8">
<span class="ant-tag" id="sent" style="color:#59c623;background:#f6ffed">测试邮件已发</span>
<span class="ant-tag" id="sending" style="color:#208175;background:#b4bfbc">发送中</span>
<button class="ant-btn ant-btn-primary" id="dark" style="color:#fff;background:#29b7a5">添加</button>
<div style="background:#070b14"><span class="ant-tag" id="mix" style="color:color-mix(in srgb,#e8eef8 30%,#070b14);background:rgba(255,255,255,.04)"><span>半透明底</span></span></div>
<button class="ant-btn ant-btn-primary" disabled style="color:#ccc;background:#ddd">禁用的不算</button>
</body></html>`;

const GOOD = `<!doctype html><html><body style="font:14px sans-serif;margin:0;background:#fffdf8">
<span class="ant-tag" style="color:#237804;background:#f6ffed">测试邮件已发</span>
<span class="ant-tag" style="color:#135f56;background:#e6f4f1">发送中</span>
<button class="ant-btn ant-btn-primary" style="color:#04201c;background:#29b7a5">添加</button>
<button class="ant-btn ant-btn-primary" style="color:#fff;background:#1b7f73">保存</button>
<div style="background:#070b14"><span class="ant-tag" style="color:color-mix(in oklab,#2dd4bf 78%,#fff);background:rgba(45,212,191,.13)">在职</span></div>
</body></html>`;

test('对比度检查反例：浅绿字"已发"、灰底"发送中"、暗色白字主按钮、color-mix 字色叠半透明底都被抓到；禁用按钮不算', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 400 });
  await page.setContent(BAD);
  const p = await contrastProblems(page);
  const ratio = (text: string) => Number(/对比度 ([\d.]+):1/.exec(p.find((s) => s.includes(`>${text}（`)) ?? '')?.[1]);
  expect(p.length, p.join('\n')).toBe(4);
  // 审查里量的值：2.15、2.49；暗色主按钮约 2.5
  expect(ratio('测试邮件已发'), p.join('\n')).toBeCloseTo(2.15, 1);
  expect(ratio('发送中'), p.join('\n')).toBeCloseTo(2.49, 1);
  expect(ratio('添加'), p.join('\n')).toBeCloseTo(2.5, 1);
  expect(ratio('半透明底'), p.join('\n')).toBeLessThan(4.5);
  expect(p.some((s) => s.includes('禁用的不算')), p.join('\n')).toBe(false);
});

test('对比度检查正例：深一档的标签字色、暗色主按钮深色字、浅色主按钮白字、暗底上的 color-mix 字色都不报', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 400 });
  await page.setContent(GOOD);
  expect(await contrastProblems(page)).toEqual([]);
});
