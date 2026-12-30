import { expect, type Locator, type Page } from '@playwright/test';
import { contrastProblems } from './contrast';

// 通用排版检查（第 1 批 D4-2 PR #27 联合审查；C165：窄屏 / 宽屏排版出问题已经多次，改成机器检查）。
// 在真浏览器里量页面上看得见的元素，报四类问题。文字一律按"整个元素 / 整个格子"的文字算（D4-3，PR #27 复审 🟡2）：
// 先把元素里所有文本节点的字按文档顺序连起来、逐字量位置，再判断。拆成几个 inline 的 span / b、或者几个光秃秃的 inline-block /
// inline-flex / inline-grid（没有看得见的框：≥ 1px 的有色边框、≥ 1px 的左右内边距或外边距、不透明度 > 0 的底色、画得出来的 box-shadow）
// 都按一个词算，不影响结果；拆成几个块（div、display:block、flex / grid 项、表格单元格），
// 或者拆进几个看得出是单独一个框的 inline-block（像两个 .ant-tag），就当成几个词——那在页面上本来就是分开的几块。
//   ① 词被拆到两行：
//      - 表头、标签、按钮、表单说明、统计卡标题、卡片标题、标签页里，2～14 个字的词（连续的汉字，或连续的字母数字）跨了两行（"数据范/围"、"在/职"）。
//        更长的串本来就允许折行（没空格的长英文），不查。
//      - 表格数据格里，短块（一块不超过 8 个字宽：汉字算 2、其余算 1）里 2～4 个字的短词跨了两行（"已绑/定"），以及整格只有一点字却折了行（"Staff/1"）。
//        长句子里的汉字本来就能在任意两个字之间折，不按词查；词不跨块（"释放"和下一行的类别"审批"不是一个词）。同一格已经报了④就不再逐词报。
//   ② 表格的格子太窄：看得见的 th / td 宽度小于 minCell（默认 56px）。勾选列、展开列、Ant Design 量宽度用的隐藏行不算。
//   ③ 内容超出格子：td / th 里的内容比格子宽（不折行的长串压到隔壁列上），scrollWidth > clientWidth。
//   ④ 正文被挤成竖条（PR #27 第 3 轮复审起）：td 里一段文字被"挤着折行"成 ≥ 3 行、而最宽的一行也不到 7 个字宽（按实际渲染宽度，
//      1 个字宽 = 1em，即这段字的字号；D4-3 🟢3：以前按字母个数估，全大写英文、粗体数字每个字比估的宽，会误报；不取平均，免得开头、结尾的短行把正常折行的长串拉成"竖条"）。
//      "挤着折行" = 这一行剩下的空位放不下下一行开头的那个词（浏览器是因为放不下才折的）；块和块之间的换行（动作 / ★ / 类别 各占一块）不算，
//      所以几块本来就分行的短字不报。
// 查不到的（有意不查，或者规则管不到）：
//   - 每个字单独放进一个块元素（div / display:block）或一个带边框、内边距的 inline-block 里——那是有意竖排或分开的几块，不在这里查。
//   - 只用 outline、背景图 / 渐变、::before / ::after 画出来的框：不认，这样的 inline-block 当光秃的（会按一个词算，可能多报）。
//   - inline-flex / inline-grid 里面的子元素会被浏览器变成 flex / grid 项（display 变成 block），按块算，不和外面的字连成词。
//   - "已绑定 在职"这种中间带空格、合成一块的格子：整块超过 8 个字宽，不按短词查，"已绑/定 在职"折成两行不报（④ 要 ≥ 3 行）。
//   - 全角字母、全角数字（"ＡＢＣＤ"）：既不算汉字也不算字母数字，不成词。表头、标签、按钮里折 2 行不报；数据格里超过 8 个字宽
//     （4 个全角字以上）的只折 2 行也不报（④ 要 ≥ 3 行）。
//   - 钱包地址这类没空格的长串放进 100px 左右的格子会被 ③ 或 ④ 报出来——那是真问题（格子给窄了或没加省略），改页面，不改这里的规则。
// 反例页面在 tests/layout-check.spec.ts：故意做坏的表格和标签（含英文、中文挤压表格、拆成多个元素、短词折 2 行、inline-block 拆字、
// tag 里 inline-block、透明边框 / 0.5px 内边距 / 全透明底色 / 光秃 inline-flex 拆字），证明都抓得到；正例证明不误报
// （含两个相邻的 .ant-tag 折行、只有边框 / 内边距 / 外边距 / 底色 / 阴影其中一样的框、光秃 inline-block 挨着阴影框）。
export const WORD_SELECTORS = [
  'th',
  '.ant-tag',
  'button',
  'label',
  '.field-label',
  '.kpi .k',
  '.ant-segmented-item-label',
  '.ant-select-selection-placeholder',
  '.dl-card-title',
  '.tabs a',
].join(', ');

export interface LayoutOptions {
  /** th / td 最小宽度（px） */
  minCell?: number;
  /** 只查这个元素里面（默认整页）：选择器，或 Locator（弹窗用 shownDialog 返回的那个，不在字符串里写弹窗选择器） */
  scope?: string | Locator;
}

/** 返回问题清单（空 = 没问题）；每条写清是哪个元素、哪个词 / 多宽 */
export async function layoutProblems(page: Page, opts: LayoutOptions = {}): Promise<string[]> {
  const scopeEl = typeof opts.scope === 'object' ? await opts.scope.elementHandle() : null;
  const scope = typeof opts.scope === 'string' ? opts.scope : null;
  return page.evaluate(
    ({ minCell, scope, scopeEl, wordSel }) => {
      const root: ParentNode = (scopeEl as Element | null) ?? (scope ? document.querySelector(scope) ?? document : document);
      const out: string[] = [];
      const visible = (el: Element) => {
        const r = el.getBoundingClientRect();
        if (r.width === 0 || r.height === 0) return false;
        const cs = getComputedStyle(el);
        return cs.visibility !== 'hidden' && cs.display !== 'none';
      };
      const name = (el: Element) => {
        const t = (el.textContent ?? '').replace(/\s+/g, ' ').trim().slice(0, 30);
        return `<${el.tagName.toLowerCase()}${el.className && typeof el.className === 'string' ? ` class="${el.className.split(/\s+/).slice(0, 3).join(' ')}"` : ''}>${t}`;
      };
      const CJK1 = /[㐀-鿿豈-﫿]/;
      const WIDE = /[㐀-鿿豈-﫿　-〿＀-￯]/;
      const ALNUM = /[A-Za-z0-9]/;

      // 一个元素里看得见的每个字（跳过空白），按文档顺序：字、位置、所在的块（最近的非 inline 祖先）、前面隔没隔空白
      interface Ch {
        c: string;
        left: number;
        right: number;
        top: number;
        block: Element;
        gap: boolean;
      }
      // "块"= 词的边界：block、flex / grid 项、表格单元格，以及看得出是单独一个框的 inline-block / inline-flex / inline-grid（像 .ant-tag）。
      // 光秃秃的（没有看得见的框）只是把字包了一层，不算边界（D4-3 第 2 轮 🟡1："已绑"和"定"各包一个 inline-block、每个字一个 inline-block、
      // .ant-tag 里"在""职"各一个 inline-block，以前都当成两块、报 0 条）。
      // "看得见的框"只认（PR #28 复审：以前只要有一点内边距、透明边框、全透明底色就算框，这几种写法能躲开检查）：
      //   - 任一边的边框 ≥ 1px 且颜色不透明度 > 0（透明边框不算）；
      //   - 左或右内边距 ≥ 1px（0.5px 不算）、左或右外边距 ≥ 1px（字和字之间空出来了，看得出是两块）；
      //   - 底色不透明度 > 0（rgba(255,255,255,0) 这类全透明的不算，不只认 transparent 和 rgba(0, 0, 0, 0) 两种写法）；
      //   - box-shadow 画出来的框（颜色不透明度 > 0，偏移、模糊、扩散任一 ≥ 1px；PR #28 复审：光秃 inline-block 紧挨着用阴影画框的元素被误报）。
      const alpha = (c: string) => {
        if (!c || c === 'transparent') return 0;
        const m = /^rgba?\(([^)]*)\)$/.exec(c.trim());
        if (!m) return 1; // 别的写法（color(...) 等）当不透明：宁可当成框、少报，不误报
        const parts = m[1].split(/[\s,/]+/).filter(Boolean);
        if (parts.length < 4) return 1;
        const a = parts[3];
        return a.endsWith('%') ? parseFloat(a) / 100 : parseFloat(a);
      };
      const px = (v: string) => parseFloat(v) || 0;
      const shadowVisible = (v: string) => {
        if (!v || v === 'none') return false;
        // 多个阴影用顶层逗号分开（rgb(...) 里的逗号不算）
        const shadows: string[] = [];
        let depth = 0;
        let cur = '';
        for (const ch of v) {
          if (ch === '(') depth++;
          if (ch === ')') depth--;
          if (ch === ',' && depth === 0) {
            shadows.push(cur);
            cur = '';
          } else cur += ch;
        }
        shadows.push(cur);
        return shadows.some((sh) => {
          const color = /rgba?\([^)]*\)/.exec(sh)?.[0] ?? 'rgb(0, 0, 0)';
          const lens = sh.replace(/rgba?\([^)]*\)/, '').match(/-?[\d.]+px/g) ?? [];
          return alpha(color) > 0 && lens.some((l) => Math.abs(parseFloat(l)) >= 1);
        });
      };
      const boxed = (s: CSSStyleDeclaration) =>
        (['Top', 'Right', 'Bottom', 'Left'] as const).some((side) => px(s[`border${side}Width`]) >= 1 && alpha(s[`border${side}Color`]) > 0) ||
        ['paddingLeft', 'paddingRight', 'marginLeft', 'marginRight'].some((k) => px(s[k as 'paddingLeft']) >= 1) ||
        alpha(s.backgroundColor) > 0 ||
        shadowVisible(s.boxShadow);
      // 光秃的 inline-flex、inline-grid 和光秃的 inline-block 一样处理（PR #28 复审）
      const INLINE_BOX = ['inline-block', 'inline-flex', 'inline-grid'];
      const blockOf = (n: Node): Element => {
        let el = n.parentElement;
        while (el) {
          const s = getComputedStyle(el);
          const d = s.display;
          if (d !== 'inline' && d !== 'contents' && !(INLINE_BOX.includes(d) && !boxed(s))) return el;
          el = el.parentElement;
        }
        return document.documentElement;
      };
      const charsOf = (el: Element): Ch[] => {
        const cs: Ch[] = [];
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
        let gap = false;
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          const text = n.textContent ?? '';
          let block: Element | null = null;
          for (let i = 0; i < text.length; i++) {
            const c = text[i];
            if (/\s/.test(c)) {
              gap = true;
              continue;
            }
            const r = document.createRange();
            r.setStart(n, i);
            r.setEnd(n, i + 1);
            const rect = r.getBoundingClientRect();
            if (rect.width === 0) continue;
            block ??= blockOf(n);
            cs.push({ c, left: rect.left, right: rect.right, top: rect.top, block, gap });
            gap = false;
          }
        }
        return cs;
      };
      // 分行：按文档顺序，位置往下（或换了块）就算新的一行
      const linesOf = (cs: Ch[]): Ch[][] => {
        const lines: Ch[][] = [];
        for (const ch of cs) {
          const last = lines[lines.length - 1];
          const prev = last?.[last.length - 1];
          if (prev && Math.abs(ch.top - prev.top) <= 2 && ch.block === prev.block) last.push(ch);
          else lines.push([ch]);
        }
        return lines;
      };
      // 两个字是不是同一个词（中间没空白，都是字母数字；汉字之间浏览器本来就能断，每个汉字自成一词）
      const sameWord = (a: Ch, b: Ch) => !b.gap && ALNUM.test(a.c) && ALNUM.test(b.c);
      const contentRight = new Map<Element, number>();
      const rightOf = (el: Element) => {
        let v = contentRight.get(el);
        if (v === undefined) {
          const r = el.getBoundingClientRect();
          const s = getComputedStyle(el);
          v = r.right - parseFloat(s.paddingRight) - parseFloat(s.borderRightWidth);
          contentRight.set(el, v);
        }
        return v;
      };
      // 第 i 行折到下一行是不是"挤着折的"：同一个块里，这一行剩下的空位放不下下一行开头的那个词
      const softWrap = (lines: Ch[][], i: number) => {
        const a = lines[i];
        const b = lines[i + 1];
        if (!b || a[0].block !== b[0].block) return false;
        let end = 0;
        while (end + 1 < b.length && sameWord(b[end], b[end + 1])) end++;
        const word = b[end].right - b[0].left;
        const room = rightOf(a[0].block) - a[a.length - 1].right;
        return room < word + 1;
      };
      const units = (cs: Ch[]) => cs.reduce((n, ch) => n + (WIDE.test(ch.c) ? 2 : 1), 0);
      const lineCount = (cs: Ch[]) => cs.filter((t, i) => i === 0 || Math.abs(t.top - cs[i - 1].top) > 2).length;

      // ① 词被拆到两行：在整个元素的字里找词（拆成几个 span 也连得起来），量词里每个字所在的行
      const splitWords = (el: Element, cs: Ch[], minLen: number, maxLen: number) => {
        let i = 0;
        while (i < cs.length) {
          const kind = CJK1.test(cs[i].c) ? 'cjk' : ALNUM.test(cs[i].c) ? 'alnum' : '';
          if (!kind) {
            i++;
            continue;
          }
          let j = i + 1;
          // 词不跨块："释放"和下面一行的类别"审批"各在一个块里，连起来不是一个词
          while (j < cs.length && !cs[j].gap && cs[j].block === cs[j - 1].block && (kind === 'cjk' ? CJK1.test(cs[j].c) : ALNUM.test(cs[j].c))) j++;
          const w = cs.slice(i, j);
          if (w.length >= minLen && w.length <= maxLen) {
            const lines = lineCount(w);
            if (lines > 1) out.push(`词"${w.map((x) => x.c).join('')}"被拆成 ${lines} 行：${name(el)}`);
          }
          i = j;
        }
      };
      const seen = new Set<Element>();
      for (const el of Array.from(root.querySelectorAll(wordSel))) {
        if (!visible(el)) continue;
        // 外层元素已经查过（按钮里的 label 等）就不重复报
        if (Array.from(seen).some((s) => s.contains(el))) continue;
        seen.add(el);
        splitWords(el, charsOf(el), 2, 14);
      }
      // ② 表格的格子太窄
      for (const cell of Array.from(root.querySelectorAll('th, td'))) {
        if (!visible(cell)) continue;
        if (cell.closest('.ant-table-measure-row, .ant-table-placeholder')) continue;
        if (cell.matches('.ant-table-selection-column, .ant-table-row-expand-icon-cell')) continue;
        const w = cell.getBoundingClientRect().width;
        if (w < minCell) out.push(`格子宽 ${Math.round(w)}px < ${minCell}px：${name(cell)}`);
        // ③ 内容超出格子
        if (cell.scrollWidth > cell.clientWidth + 1) out.push(`内容超出格子 ${cell.scrollWidth - cell.clientWidth}px：${name(cell)}`);
        // ④ 正文被挤成竖条（只看数据格；整格的字一起算）
        if (cell.tagName !== 'TD') continue;
        const cs = charsOf(cell);
        if (cs.length === 0) continue;
        const lines = linesOf(cs);
        let squeezed = false;
        // 一串"挤着折行"连起来的行算一段
        for (let i = 0; i < lines.length && !squeezed; ) {
          let j = i;
          while (softWrap(lines, j)) j++;
          const run = lines.slice(i, j + 1);
          if (run.length >= 3) {
            const em = parseFloat(getComputedStyle(run[0][0].block).fontSize) || 14;
            // 按这段里最宽的一行算（≈ 这段字能用的宽度）：取平均会被开头 / 结尾的短行拉低，长串在 165px 的格子里正常折行也会误报
            const widest = Math.max(...run.map((l) => l[l.length - 1].right - l[0].left)) / em;
            if (widest < 7) {
              const n = run.reduce((k, l) => k + l.length, 0);
              out.push(`正文被挤成竖条：一段 ${n} 个字折成 ${run.length} 行（最宽的一行约 ${widest.toFixed(1)} 个字宽），格子宽 ${Math.round(w)}px：${name(cell)}`);
              squeezed = true;
            }
          }
          i = j + 1;
        }
        if (squeezed) continue;
        // ① 的数据格部分：短块（一块不超过 8 个字宽，像状态、"已绑定"、"释放审批"）里 2～4 个字的词跨行、整格只有一点字却折了行。
        // 长句子里的汉字本来就能在任意两个字之间折（"释放了 12 张/审批单"），不按词查
        const byBlock = new Map<Element, Ch[]>();
        for (const ch of cs) byBlock.set(ch.block, [...(byBlock.get(ch.block) ?? []), ch]);
        for (const part of byBlock.values()) if (units(part) <= 8) splitWords(cell, part, 2, 4);
        if (units(cs) <= 8 && lines.some((_, i) => softWrap(lines, i))) {
          out.push(`短词"${cs.map((x) => x.c).join('')}"折成 ${lines.length} 行：${name(cell)}`);
        }
      }
      return out;
    },
    { minCell: opts.minCell ?? 56, scope, scopeEl, wordSel: WORD_SELECTORS },
  );
}

/** 断言没有排版问题，顺带查 .ant-tag、主按钮的文字对比度（support/contrast.ts）；失败时把问题清单（最多 10 条）写进报错 */
export async function expectNoLayoutProblems(page: Page, label: string, opts: LayoutOptions = {}) {
  const p = [...(await layoutProblems(page, opts)), ...(await contrastProblems(page, { scope: opts.scope }))];
  expect(p, `${label}：${p.length} 处排版问题\n${p.slice(0, 10).join('\n')}`).toEqual([]);
}

/**
 * 页头贴顶的部分不能太高（crm-sticky-tabs#2 审查 🟡4：员工详情、模板编辑、客户详情、审批详情在 390 宽按钮换行后页头很高，整个贴顶占屏太多）。
 * 贴顶时露出来的高度 = 页头高 −（顶栏高 --top-h − 页头的 sticky top），按样式算，不靠页面够不够长：不超过屏幕高度的 1/6。
 * 页头不贴顶（position 不是 sticky，例如有二级菜单的页）不量。再往下翻 600px（翻不了那么多就翻到底）：标题整行在顶栏下面、看得见。
 * 返回页头本身的高度（报告里写"实际多高"用）。
 */
export async function expectPinnedHeadShort(page: Page, label: string): Promise<number> {
  const head = page.locator('.page-head').first();
  const title = head.locator('h1').first();
  const bar = page.locator('.topbar, .ptop').first();
  await expect(head).toBeVisible();
  await expect(title).toBeVisible();
  await expect(bar).toBeVisible();
  const s = await head.evaluate((h) => {
    const cs = getComputedStyle(h);
    const topH = parseFloat(getComputedStyle(document.documentElement).getPropertyValue('--top-h'));
    return { sticky: cs.position === 'sticky', headH: h.getBoundingClientRect().height, shift: topH - parseFloat(cs.top), vh: window.innerHeight };
  });
  if (s.sticky) {
    const shown = s.headH - s.shift;
    expect(shown, `${label}：贴顶的页头高 ${Math.round(shown)}px（页头本身 ${Math.round(s.headH)}px），超过屏幕 ${s.vh}px 的 1/6`).toBeLessThanOrEqual(s.vh / 6);
  }
  await page.evaluate(() => window.scrollTo(0, Math.min(600, document.documentElement.scrollHeight - window.innerHeight)));
  await page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(r))));
  const [t, b, scrolled] = await Promise.all([title.boundingBox(), bar.boundingBox(), page.evaluate(() => window.scrollY)]);
  const m = { scrolled, titleTop: t!.y, titleBottom: t!.y + t!.height, barBottom: b!.y + b!.height, vh: s.vh };
  if (s.sticky && m.scrolled > 0) {
    expect(m.titleTop, `${label}：页头标题被顶栏盖住（标题上沿 ${Math.round(m.titleTop)}，顶栏下沿 ${Math.round(m.barBottom)}）`).toBeGreaterThanOrEqual(m.barBottom - 1);
    expect(m.titleBottom, `${label}：页头标题出了屏幕`).toBeLessThanOrEqual(m.vh);
  }
  await page.evaluate(() => window.scrollTo(0, 0));
  return Math.round(s.headH);
}
