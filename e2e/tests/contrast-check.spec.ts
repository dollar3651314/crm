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

// PR #28 复审：贴着阈值的反例 + 每种变异各一个对应的反例 / 正例（变异清单和结果在 PR 说明里）
const EDGE = `<!doctype html><html><body style="font:14px sans-serif;margin:0;background:#fff">
<span class="ant-tag" style="color:#389e0d;background:#f6ffed">已通过</span>
<span class="ant-tag" style="color:rgba(0,0,0,0.3);background:#fff">半透明字</span>
<span class="ant-tag" style="color:#000;background:#fff">外层黑字<span style="color:#bbb">内层浅字</span></span>
<div style="background:#000"><span class="ant-tag" style="color:#fff;background:rgba(255,255,255,0.7)">半透明白底</span></div>
<span class="ant-tag" style="visibility:hidden;color:#000;background:#fff"><span style="visibility:visible;color:#ccc">改回可见</span></span>
</body></html>`;

test('对比度检查反例（贴着阈值、半透明字、内层字色、半透明底、隐藏标签里改回可见的字）：#389e0d 配 #f6ffed（3.37:1）、30% 黑字叠白底、外层黑字里的浅色 span、黑底上 70% 白底配白字、visibility:hidden 标签里 visibility:visible 的浅字都被抓到', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 400 });
  await page.setContent(EDGE);
  const p = await contrastProblems(page);
  const ratio = (text: string) => Number(/对比度 ([\d.]+):1/.exec(p.find((s) => s.includes(`>${text}（`)) ?? '')?.[1]);
  expect(p.length, p.join('\n')).toBe(5);
  // 阈值附近：比 4.5 低 1.13，阈值改成 3 就漏
  expect(ratio('已通过'), p.join('\n')).toBeCloseTo(3.37, 2);
  // 字色要先叠到底色上（30% 黑叠白 ≈ #b3b3b3，约 2.1:1）；不叠就按纯黑算成 21:1
  expect(ratio('半透明字'), p.join('\n')).toBeLessThan(2.5);
  // 只看外层元素的字色就会漏掉里面的浅色 span（外层黑字本身 21:1，不报）
  expect(ratio('内层浅字'), p.join('\n')).toBeLessThan(2.5);
  expect(p.some((s) => s.includes('>外层黑字')), p.join('\n')).toBe(false);
  // 半透明底要叠到外层的黑底上（≈ #b3b3b3，白字约 2.1:1）；只取不透明的那层就按黑底算成 21:1
  expect(ratio('半透明白底'), p.join('\n')).toBeLessThan(2.5);
  // visibility 会被子元素改回 visible：外层隐藏不等于里面的字看不见
  expect(ratio('改回可见'), p.join('\n')).toBeLessThan(2);
});

const HIDDEN = `<!doctype html><html><body style="font:14px sans-serif;margin:0;background:#fff">
<span class="ant-tag" style="visibility:hidden;color:#eee;background:#fff">整个隐藏</span>
<span class="ant-tag" style="visibility:collapse;color:#eee;background:#fff">折叠</span>
<span class="ant-tag" style="color:#237804;background:#f6ffed">已发<span style="visibility:collapse;color:#eee">折叠的浅字</span></span>
<span class="ant-tag" style="color:#237804;background:#f6ffed">已发<span style="visibility:hidden;color:#eee">隐藏的浅字</span></span>
<span class="ant-tag" style="color:#237804;background:#f6ffed">已发<span style="display:none;color:#eee">不显示的浅字</span></span>
<span class="ant-tag" style="color:#237804;background:#f6ffed">已发<span style="display:none"><b style="color:#eee">祖先不显示</b></span></span>
<span class="ant-tag" style="display:inline-block;width:0;height:0;overflow:hidden;padding:0;border:0;color:#eee;background:#fff">宽高为 0</span>
</body></html>`;

test('对比度检查正例（隐藏的不查）：visibility:hidden 或 collapse 的标签、标签里 visibility:hidden / collapse 或 display:none（自己或祖先）的浅色字、宽高为 0 的标签都不报（collapse：PR #29 第 2 轮 🟢4，只认 hidden 的写法会漏）', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 400 });
  await page.setContent(HIDDEN);
  expect(await contrastProblems(page)).toEqual([]);
});

// crm-fixes-c#1：悬停态也量。亮色主按钮悬停色原来是 antd 从品牌色 #1b7f73 自动算出的 #348c7f，白字 4.04:1（本机 e2e 实测）；静止态 4.85 量不出来。
// 悬停色写在样式表的 :hover 里、带 2 秒过渡动画（不关掉动画就会量到过渡中间的颜色）
const HOVER = `<!doctype html><html><head><style>
.ant-btn-primary{transition:background-color 2s}
#old{color:#fff;background:#1b7f73}#old:hover{background:#348c7f}
#new{color:#fff;background:#1b7f73}#new:hover{background:#187065}
#tag{color:#fff;background:#1b7f73}#tag:hover{background:#9fd8cf}
</style></head><body style="font:14px sans-serif;margin:0;background:#fffdf8">
<button class="ant-btn ant-btn-primary" id="old">改前悬停</button>
<button class="ant-btn ant-btn-primary" id="new">改后悬停</button>
<span class="ant-tag" id="tag">标签不量悬停</span>
<button class="ant-btn ant-btn-primary" id="dis" disabled style="color:#fff;background:#1b7f73">禁用</button>
</body></html>`;

test('对比度检查悬停态（crm-fixes-c#1）：主按钮悬停色 #348c7f 配白字 4.04:1 被抓到、写明"悬停时"；悬停色 #187065 不报；静止态都够；标签、禁用按钮不量悬停；量完撤掉强制悬停', async ({ page }) => {
  await page.setViewportSize({ width: 800, height: 400 });
  await page.setContent(HOVER);
  const p = await contrastProblems(page);
  expect(p.length, p.join('\n')).toBe(1);
  expect(p[0], p.join('\n')).toContain('悬停时');
  expect(p[0], p.join('\n')).toContain('改前悬停');
  expect(Number(/对比度 ([\d.]+):1/.exec(p[0])?.[1]), p.join('\n')).toBeCloseTo(4.04, 2);
  // 量完不留痕：不再是悬停色、过渡动画还在
  const after = await page.locator('#old').evaluate((el) => [getComputedStyle(el).backgroundColor, getComputedStyle(el).transitionDuration]);
  expect(after).toEqual(['rgb(27, 127, 115)', '2s']);
});
