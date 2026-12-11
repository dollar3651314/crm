#!/usr/bin/env node
// e2e 按文字找元素必须精确匹配（C165 ③：Playwright 默认按子串匹配，同一类问题第 3 次——
//   ① 第 1 批 D1、② 第 1 批 D3a：`getByRole('link', { name })` 子串匹配点到了别人；
//   ③ 2026-12-11 审批挂起用例：`box.getByText('入金冲正')` 匹配到测试用区说明文字"（风控限制、入金冲正……）"，等待立刻通过，接口还没提交就查库，CI 偶发"期望 2 实际 1"。
//   前两次升成了做法"按名字找元素尽量 exact: true"，第 3 次改成这个机器检查）。不依赖任何库。CI basic 跑。
//
// 规则：e2e/ 下（不含 node_modules）的 .ts 文件里，每个 getByText( … ) 要么第一个参数是正则字面量（/…/），要么参数里写了 exact: true。
//   getByText 后面不是直接跟 "("（取成员再调、page['getByText'] 之类）一律报，免得借别名躲开。
//   注释、字符串里的 getByText / exact: true 不算（先把注释、字符串、正则、模板字符串的内容换成空格再找）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没写 exact、exact: false、exact: true 只写在注释或字符串里、取成员当别名、方括号取成员、多行参数、模板字符串里的 ${…getByText(…)}。
//   拦不了（只能靠审查）：getByRole / getByLabel / filter({ hasText }) / toContainText 的子串匹配（getByRole 的 name 有八十多处，没一起改）；
//     正则写得太宽（/入金冲正/ 一样是子串）；locator('text=…')、locator(':has-text(…)') 之类 CSS / 文字选择器；动态拼出来的成员名。
// 用法：node scripts/check-e2e-text.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

/** 前一个有效字符是这些时，"/" 开头的是正则字面量（不是除号） */
const REGEX_BEFORE = new Set(['', '(', ',', '=', ':', '[', '!', '&', '|', '?', '{', '}', ';', '+', '-', '*', '%', '<', '>', '~', '^']);

/**
 * 把注释、字符串、正则、模板字符串的内容换成空格（换行保留，行号不变），只剩代码。
 * 模板字符串里 ${…} 的部分当代码保留（里面也可能调 getByText）。
 */
export function codeOnly(src) {
  const out = src.split('');
  const blank = (from, to) => {
    for (let k = from; k < to; k++) if (out[k] !== '\n') out[k] = ' ';
  };
  let i = 0;
  let prev = '';
  const tplDepth = []; // 每层模板字符串里 ${ 的花括号深度
  const n = src.length;
  while (i < n) {
    const c = src[i];
    const c2 = src[i + 1];
    if (tplDepth.length && c === '}' && tplDepth[tplDepth.length - 1] === 0) {
      // ${…} 结束，回到模板字符串
      tplDepth.pop();
      i = skipTemplate(i + 1);
      prev = '`';
      continue;
    }
    if (c === '/' && c2 === '/') {
      const e = src.indexOf('\n', i);
      const end = e < 0 ? n : e;
      blank(i, end);
      i = end;
      continue;
    }
    if (c === '/' && c2 === '*') {
      const e = src.indexOf('*/', i + 2);
      const end = e < 0 ? n : e + 2;
      blank(i, end);
      i = end;
      continue;
    }
    if (c === "'" || c === '"') {
      let j = i + 1;
      while (j < n && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      blank(i + 1, j);
      i = j + 1;
      prev = c;
      continue;
    }
    if (c === '`') {
      i = skipTemplate(i + 1);
      prev = '`';
      continue;
    }
    if (c === '/' && REGEX_BEFORE.has(prev)) {
      let j = i + 1;
      let cls = false;
      while (j < n && src[j] !== '\n') {
        if (src[j] === '\\') j += 2;
        else {
          if (src[j] === '[') cls = true;
          else if (src[j] === ']') cls = false;
          else if (src[j] === '/' && !cls) break;
          j++;
        }
      }
      blank(i + 1, j);
      i = j + 1;
      prev = '/';
      continue;
    }
    if (tplDepth.length) {
      if (c === '{') tplDepth[tplDepth.length - 1]++;
      else if (c === '}') tplDepth[tplDepth.length - 1]--;
    }
    if (!/\s/.test(c)) prev = /[A-Za-z0-9_$)\]]/.test(c) ? 'x' : c;
    i++;
  }
  return out.join('');

  /** 从模板字符串内容的第一个字符开始，换成空格直到结束的 ` 或 ${；返回下一个要看的位置 */
  function skipTemplate(j) {
    while (j < n) {
      if (src[j] === '\\') {
        blank(j, j + 2);
        j += 2;
      } else if (src[j] === '`') {
        return j + 1;
      } else if (src[j] === '$' && src[j + 1] === '{') {
        tplDepth.push(0);
        return j + 2;
      } else {
        blank(j, j + 1);
        j++;
      }
    }
    return j;
  }
}

/** 一个文件的问题：['文件:行：说明'] */
export function checkSource(name, src) {
  const code = codeOnly(src);
  const problems = [];
  const lineOf = (k) => src.slice(0, k).split('\n').length;
  // 方括号取成员 page['getByText']：字符串内容已被换成空格，按原文找
  for (const b of src.matchAll(/\[\s*(['"`])getByText\1\s*\]/g)) {
    if (code[b.index] === '[') problems.push(`${name}:${lineOf(b.index)}：用方括号取 getByText，这里看不出有没有 exact: true，直接写 getByText(…, { exact: true })`);
  }
  const re = /\bgetByText\b/g;
  let m;
  while ((m = re.exec(code))) {
    const at = m.index;
    let k = at + m[0].length;
    while (k < code.length && /\s/.test(code[k])) k++;
    if (code[k] !== '(') {
      problems.push(`${name}:${lineOf(at)}：getByText 没有直接调用（取成员、当别名用），这里看不出有没有 exact: true，直接写 getByText(…, { exact: true })`);
      continue;
    }
    let depth = 0;
    let end = k;
    for (; end < code.length; end++) {
      if (code[end] === '(') depth++;
      else if (code[end] === ')' && --depth === 0) break;
    }
    const argsCode = code.slice(k + 1, end);
    const first = src.slice(k + 1, end).trimStart();
    if (first.startsWith('/')) continue;
    if (/\bexact\s*:\s*true\b/.test(argsCode)) continue;
    problems.push(`${name}:${lineOf(at)}：getByText 默认按子串匹配（页面上别处的文字含它就算找到），写 { exact: true } 或用正则`);
  }
  return problems;
}

function walk(dir, acc) {
  for (const e of readdirSync(dir)) {
    if (e === 'node_modules' || e.startsWith('.')) continue;
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, acc);
    else if (p.endsWith('.ts')) acc.push(p);
  }
  return acc;
}

export function checkRepo(root = ROOT) {
  const dir = join(root, 'e2e');
  if (!existsSync(dir)) return ['找不到 e2e/ 目录'];
  return walk(dir, []).flatMap((f) => checkSource(relative(root, f), readFileSync(f, 'utf8')));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const problems = checkRepo();
  if (problems.length) {
    console.error(`e2e 按文字找元素要精确匹配，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('e2e 的 getByText 都是精确匹配或正则');
}
