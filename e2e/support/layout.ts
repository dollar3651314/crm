import { expect, type Page } from '@playwright/test';

// 通用排版检查（第 1 批 D4-2 PR #27 联合审查；C165：窄屏 / 宽屏排版出问题已经多次，改成机器检查）。
// 在真浏览器里量页面上看得见的元素，报三类问题：
//   ① 词被拆到两行：表头、标签、按钮、表单说明、统计卡标题、卡片标题里，2～14 个字的词（连续的汉字，或连续的字母数字）
//      用 Range 量每个字所在的行，跨了两行就算（"数据范/围"、"在/职"）。更长的串本来就允许折行（没空格的长英文），不查。
//   ② 表格的格子太窄：看得见的 th / td 宽度小于 minCell（默认 56px）。勾选列、展开列、Ant Design 量宽度用的隐藏行不算。
//   ③ 内容超出格子：td / th 里的内容比格子宽（不折行的长串压到隔壁列上），scrollWidth > clientWidth。
//   ④ 正文被挤成竖条（PR #27 第 3 轮复审：只靠 ①② 时英文挤压表格报 0 条、中文 81px 的列也不报）：td 里的每一段文字（一个文本节点）
//      折成 ≥ 3 行、而每行平均不到 12 个字宽（汉字算 2、其余算 1），就算——不看表头、不看语言、不看格子宽多少 px。
//      一段文字自己折行才算：动作 / ★ / 类别这种本来就分几行的短块（每段一行）不报。
// 反例页面在 tests/layout-check.spec.ts：故意做坏的表格和标签（含英文、中文挤压表格），证明这四类都抓得到。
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
  /** 只查这个元素里面（默认整页） */
  scope?: string;
}

/** 返回问题清单（空 = 没问题）；每条写清是哪个元素、哪个词 / 多宽 */
export async function layoutProblems(page: Page, opts: LayoutOptions = {}): Promise<string[]> {
  return page.evaluate(
    ({ minCell, scope, wordSel }) => {
      const root: ParentNode = scope ? document.querySelector(scope) ?? document : document;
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
      // ① 词被拆到两行
      const WORD = /[㐀-鿿豈-﫿]{2,14}|[A-Za-z0-9]{2,14}/g;
      const seen = new Set<Element>();
      for (const el of Array.from(root.querySelectorAll(wordSel))) {
        if (!visible(el)) continue;
        // 外层元素已经查过（按钮里的 label 等）就不重复报
        if (Array.from(seen).some((s) => s.contains(el))) continue;
        seen.add(el);
        const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          const text = n.textContent ?? '';
          for (const m of text.matchAll(WORD)) {
            const w = m[0];
            const start = m.index ?? 0;
            // 前后紧挨着同类字符的不是独立的词（比如 20 个字母的长串的一截）
            const before = text[start - 1] ?? '';
            const after = text[start + w.length] ?? '';
            const sameKind = (c: string) => (/[A-Za-z0-9]/.test(w[0]) ? /[A-Za-z0-9]/.test(c) : /[㐀-鿿豈-﫿]/.test(c));
            if ((before && sameKind(before)) || (after && sameKind(after))) continue;
            const tops: number[] = [];
            for (let i = 0; i < w.length; i++) {
              const r = document.createRange();
              r.setStart(n, start + i);
              r.setEnd(n, start + i + 1);
              const rect = r.getBoundingClientRect();
              if (rect.width > 0) tops.push(rect.top);
            }
            if (tops.length < 2) continue;
            const lines = tops.filter((t, i) => i === 0 || Math.abs(t - tops[i - 1]) > 2).length;
            if (lines > 1) out.push(`词"${w}"被拆成 ${lines} 行：${name(el)}`);
          }
        }
      }
      const CJK = /[\u3400-\u9fff\uf900-\ufaff\u3000-\u303f\uff00-\uffef]/;
      // ② 表格的格子太窄
      for (const cell of Array.from(root.querySelectorAll('th, td'))) {
        if (!visible(cell)) continue;
        if (cell.closest('.ant-table-measure-row, .ant-table-placeholder')) continue;
        if (cell.matches('.ant-table-selection-column, .ant-table-row-expand-icon-cell')) continue;
        const w = cell.getBoundingClientRect().width;
        if (w < minCell) out.push(`格子宽 ${Math.round(w)}px < ${minCell}px：${name(cell)}`);
        // ③ 内容超出格子
        if (cell.scrollWidth > cell.clientWidth + 1) out.push(`内容超出格子 ${cell.scrollWidth - cell.clientWidth}px：${name(cell)}`);
        // ④ 正文被挤成竖条（只看数据格）
        if (cell.tagName !== 'TD') continue;
        const walker = document.createTreeWalker(cell, NodeFilter.SHOW_TEXT);
        for (let n = walker.nextNode(); n; n = walker.nextNode()) {
          const text = n.textContent ?? '';
          let units = 0;
          const tops: number[] = [];
          for (let i = 0; i < text.length; i++) {
            const c = text[i];
            if (/\s/.test(c)) continue;
            const r = document.createRange();
            r.setStart(n, i);
            r.setEnd(n, i + 1);
            const rect = r.getBoundingClientRect();
            if (rect.width === 0) continue;
            units += CJK.test(c) ? 2 : 1;
            tops.push(rect.top);
          }
          tops.sort((a, b) => a - b);
          const lines = tops.filter((t, i) => i === 0 || t - tops[i - 1] > 2).length;
          if (lines >= 3 && units / lines < 12) {
            out.push(`正文被挤成竖条：一段 ${units} 个字宽折成 ${lines} 行（每行约 ${Math.round(units / lines)}），格子宽 ${Math.round(w)}px：${name(cell)}`);
            break;
          }
        }
      }
      return out;
    },
    { minCell: opts.minCell ?? 56, scope: opts.scope ?? null, wordSel: WORD_SELECTORS },
  );
}

/** 断言没有排版问题；失败时把问题清单（最多 10 条）写进报错 */
export async function expectNoLayoutProblems(page: Page, label: string, opts: LayoutOptions = {}) {
  const p = await layoutProblems(page, opts);
  expect(p, `${label}：${p.length} 处排版问题\n${p.slice(0, 10).join('\n')}`).toEqual([]);
}
