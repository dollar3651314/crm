import { expect, type Locator, type Page } from '@playwright/test';

// 文字对比度检查（D4-3 第 2 轮 🟡2、🟢1）：页面上看得见的 .ant-tag 和主按钮（.ant-btn-primary，禁用的不算），
// 字色和它实际落在上面的底色（从字所在的元素往外一层层叠半透明底色，直到不透明为止）的对比度要 ≥ 4.5:1（WCAG AA 正文）。
// 颜色一律交给浏览器换算成 sRGB（canvas 填色再读回），color-mix()、oklab() 这类写法也能算。
// 跳过：宽高为 0 的元素、visibility 不是 visible 的带字元素（按带字的那个元素判，外层隐藏、里面改回 visible 的照样查）、不渲染的字（自己或任一层祖先 display:none，PR #28 复审：以前会被误报）。
// 查不到的（这里算不准，要人看截图）：
//   - ::before / ::after 生成的字（不是文本节点，走不到）和它们画的底色；
//   - 不是祖先、而是靠绝对定位 / 固定定位 / 负 z-index 叠在字下面的底色（底色只沿 DOM 祖先一层层往外找，找不到就按白色算）；
//   - 背景图、渐变、透明度（opacity）、阴影、mix-blend-mode、滤镜；
//   - 字号、粗细不分：一律按正文的 4.5:1，大字本来 3:1 就够的也按 4.5 查（宁可多报）。
// 已经接进 expectNoLayoutProblems（support/layout.ts）：每个排版检查都顺带查一遍；亮色、暗色都跑的在 tests/home-alerts-layout.spec.ts、tests/contrast-check.spec.ts。
export const CONTRAST_SELECTORS = ['.ant-tag', '.ant-btn-primary:not(:disabled)'].join(', ');
/**
 * 悬停态也量（crm-fixes-c#1：亮色主按钮悬停色 #348c7f 配白字只有 4.04:1（本机 e2e 实测），静止态 4.85 量不出来）：主按钮（含危险主按钮）。
 * 不动鼠标：用 Chrome DevTools 协议给这些元素强制加上 :hover（CSS.forcePseudoState），同时临时关掉过渡动画（transition:none），量完撤掉。
 * 只在 Chromium 上做（e2e 只跑 Chromium）；别的浏览器拿不到 CDP，就只量静止态。
 * 查不到的：:active（按下）、:focus-visible 态；悬停时才出现的提示框、下拉。
 */
export const HOVER_SELECTORS = '.ant-btn-primary:not(:disabled)';
export const MIN_CONTRAST = 4.5;

/** 给 HOVER_SELECTORS 的元素强制加上 :hover 再跑 fn，跑完撤掉；拿不到 CDP（非 Chromium）返回 null */
async function withForcedHover<T>(page: Page, fn: () => Promise<T>): Promise<T | null> {
  let cdp;
  try {
    cdp = await page.context().newCDPSession(page);
  } catch {
    return null;
  }
  const style = await page.addStyleTag({ content: '*,*::before,*::after{transition:none!important;animation:none!important}' });
  const forced: number[] = [];
  try {
    await cdp.send('DOM.enable');
    await cdp.send('CSS.enable');
    const { root } = await cdp.send('DOM.getDocument', { depth: -1, pierce: false });
    const { nodeIds } = await cdp.send('DOM.querySelectorAll', { nodeId: root.nodeId, selector: HOVER_SELECTORS });
    for (const nodeId of nodeIds) {
      await cdp.send('CSS.forcePseudoState', { nodeId, forcedPseudoClasses: ['hover'] });
      forced.push(nodeId);
    }
    return await fn();
  } finally {
    for (const nodeId of forced) await cdp.send('CSS.forcePseudoState', { nodeId, forcedPseudoClasses: [] }).catch(() => {});
    // 先在关着动画时把样式算一遍（回到静止态的颜色），再撤掉 transition:none，免得撤掉后从悬停色慢慢过渡回来
    await page.evaluate((sel) => document.querySelectorAll(sel).forEach((e) => getComputedStyle(e).backgroundColor), HOVER_SELECTORS).catch(() => {});
    await style.evaluate((el) => el.remove()).catch(() => {});
    await cdp.detach().catch(() => {});
  }
}

/**
 * 静止态（.ant-tag、主按钮）+ 悬停态（主按钮，报告前面写"悬停时"）。
 * only 是内部用的：只量这一组选择器、只量当前状态（悬停那一遍自己调自己时传 HOVER_SELECTORS）。
 */
export async function contrastProblems(page: Page, opts: { scope?: string | Locator; min?: number; only?: string } = {}): Promise<string[]> {
  if (opts.only === undefined) {
    const still = await contrastProblems(page, { ...opts, only: CONTRAST_SELECTORS });
    const hover = (await withForcedHover(page, () => contrastProblems(page, { ...opts, only: HOVER_SELECTORS }))) ?? [];
    // 悬停时颜色没变（静止态已经报过同一句）的不重复报
    return [...still, ...hover.filter((x) => !still.includes(x)).map((x) => `悬停时${x}`)];
  }
  const sel = opts.only;
  const scopeEl = typeof opts.scope === 'object' ? await opts.scope.elementHandle() : null;
  const scope = typeof opts.scope === 'string' ? opts.scope : null;
  return page.evaluate(
    ({ sel, scope, scopeEl, min }) => {
      const root: ParentNode = (scopeEl as Element | null) ?? (scope ? document.querySelector(scope) ?? document : document);
      const ctx = document.createElement('canvas').getContext('2d', { willReadFrequently: true })!;
      ctx.canvas.width = ctx.canvas.height = 1;
      // 任意 CSS 颜色 → [r, g, b, a]（0～255，a 是 0～1）
      const rgba = (c: string): [number, number, number, number] => {
        ctx.clearRect(0, 0, 1, 1);
        ctx.fillStyle = '#000';
        ctx.fillStyle = c;
        ctx.fillRect(0, 0, 1, 1);
        const d = ctx.getImageData(0, 0, 1, 1).data;
        return [d[0], d[1], d[2], d[3] / 255];
      };
      const over = (top: number[], bottom: number[]) => [0, 1, 2].map((i) => top[i] * top[3] + bottom[i] * (1 - top[3])).concat(1);
      const bgOf = (el: Element) => {
        const layers: number[][] = [];
        for (let e: Element | null = el; e; e = e.parentElement) {
          const c = rgba(getComputedStyle(e).backgroundColor);
          if (c[3] > 0) layers.push(c);
          if (c[3] >= 1) break;
        }
        let out = [255, 255, 255, 1];
        for (let i = layers.length - 1; i >= 0; i--) out = over(layers[i], out);
        return out;
      };
      const lum = (c: number[]) => {
        const f = (v: number) => {
          const s = v / 255;
          return s <= 0.03928 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
        };
        return 0.2126 * f(c[0]) + 0.7152 * f(c[1]) + 0.0722 * f(c[2]);
      };
      const hex = (c: number[]) => '#' + c.slice(0, 3).map((v) => Math.round(v).toString(16).padStart(2, '0')).join('');
      const out: string[] = [];
      for (const el of Array.from(root.querySelectorAll(sel))) {
        const r = el.getBoundingClientRect();
        // visibility 不在这里判：它会被子元素改回 visible（隐藏的标签里 visibility:visible 的字照样显示），按每个带字元素判
        if (r.width === 0 || r.height === 0) continue;
        // 元素里每个直接带字的元素（字可能在里面的 span 里，颜色也可能不同）
        const owners = new Set<Element>();
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          if (!(n.textContent ?? '').trim() || !n.parentElement) continue;
          // 不渲染的字（自己或祖先 display:none）没有排版框，不查
          const range = document.createRange();
          range.selectNodeContents(n);
          if (range.getClientRects().length === 0) continue;
          owners.add(n.parentElement);
        }
        for (const o of owners) {
          if (getComputedStyle(o).visibility !== 'visible') continue;
          const bg = bgOf(o);
          const fg = over(rgba(getComputedStyle(o).color), bg);
          const [a, b] = [lum(fg), lum(bg)].sort((x, y) => y - x);
          const ratio = (a + 0.05) / (b + 0.05);
          if (ratio < min) {
            const text = (o.textContent ?? '').replace(/\s+/g, ' ').trim().slice(0, 20);
            const cls = typeof el.className === 'string' ? el.className.split(/\s+/).filter((c) => c.startsWith('ant-')).slice(0, 3).join(' ') : '';
            out.push(`对比度 ${ratio.toFixed(2)}:1 < ${min}：<${el.tagName.toLowerCase()} class="${cls}">${text}（字 ${hex(fg)} / 底 ${hex(bg)}）`);
          }
        }
      }
      return out;
    },
    { sel, scope, scopeEl, min: opts.min ?? MIN_CONTRAST },
  );
}

export async function expectGoodContrast(page: Page, label: string, opts: { scope?: string | Locator } = {}) {
  const p = await contrastProblems(page, opts);
  expect(p, `${label}：${p.length} 处对比度不够\n${p.slice(0, 10).join('\n')}`).toEqual([]);
}
