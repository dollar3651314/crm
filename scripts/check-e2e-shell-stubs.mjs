#!/usr/bin/env node
// e2e 固定数据页面要接住后台外壳的全局请求（C165 ③：同类第 4 次改成机器检查）。
// 后台外壳（AppLayout）每个页面都会发几条全局请求：铃铛未读数、首页待办数、恢复数据红条（第 7 批 B7-1）。
// 用 page.route 固定数据的 e2e 只接住了其中几条时，漏的那条打到真后端回 401，外壳把页面带去登录页，
// 用例表现成"表格一行都没有 / 元素找不到"，看不出原因：
//   ① 第 1 批 D3a 铃铛、② 第 1 批 D4-b 首页待办——当时逐个文件补，写进注释；
//   ③ 第 7 批 B7-1 红条：补了 18 个文件（项目索引问题索引"外壳全局请求没被固定数据 e2e 接住"）；
//   ④ 第 6 批 B6-9f / B6-9g 新写的两处固定数据页面在 B7-1 之前写的，合进来后 12 条 e2e 红（#143 CI）。
// 规则：e2e/ 下每个文件里，接住 SHELL 任一条的次数，必须和接住其余每一条的次数相同（一个 open() 里一起接，几处 open 就几次）。
// 用 TypeScript 解析器取出全部字符串字面量（'…'、"…"、不带插值的 `…`），文字里含这段路径、而且路径后面不是字母数字 / - _（更长的路径不算）就记一次；
// 注释里的不算。解析出错直接报"解析不了"。拦不了：把路径拼出来（'/api/admin/' + x）、带插值的模板、在别的文件的辅助函数里接
// ——这几种写法现在 e2e 里没有，出现了只能靠审查。外壳新加全局请求时把路径加进 SHELL。
// 用法：node scripts/check-e2e-shell-stubs.mjs [目录…]（默认 e2e）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

export const SHELL = ['/api/admin/notices/badge', '/api/admin/home/todos', '/api/admin/restore/status'];

function scriptKind(name) {
  if (name.endsWith('.tsx')) return ts.ScriptKind.TSX;
  if (name.endsWith('.jsx')) return ts.ScriptKind.JSX;
  if (name.endsWith('.js') || name.endsWith('.mjs') || name.endsWith('.cjs')) return ts.ScriptKind.JS;
  return ts.ScriptKind.TS;
}

const WORD = new Set('abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_/');

/** 这段文字里含几次 path（后面紧跟字母数字、-、_、/ 的是更长的路径，不算） */
function occurrences(text, path) {
  let n = 0;
  for (let i = text.indexOf(path); i >= 0; i = text.indexOf(path, i + 1)) {
    if (!WORD.has(text.charAt(i + path.length))) n++;
  }
  return n;
}

/** 一段源码里每条外壳请求在字符串字面量里出现的次数；解析不了抛错 */
export function counts(src, name = 'x.ts') {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, scriptKind(name));
  if (sf.parseDiagnostics && sf.parseDiagnostics.length) throw new Error(`${name} 解析不了：${ts.flattenDiagnosticMessageText(sf.parseDiagnostics[0].messageText, ' ')}`);
  const out = Object.fromEntries(SHELL.map((p) => [p, 0]));
  const visit = (node) => {
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
      for (const p of SHELL) out[p] += occurrences(node.text, p);
    }
    ts.forEachChild(node, visit);
  };
  visit(sf);
  return out;
}

/** 有问题返回说明，没有返回 null */
export function check(src, name = 'x.ts') {
  const c = counts(src, name);
  const vals = Object.values(c);
  if (vals.every((v) => v === 0)) return null;
  const max = Math.max(...vals);
  const missing = SHELL.filter((p) => c[p] !== max);
  if (missing.length === 0) return null;
  return `接住外壳全局请求的次数不一致（${SHELL.map((p) => `${p} ${c[p]} 次`).join('，')}）：少接的 ${missing.join('、')} 会打到真后端回 401、页面被带去登录页`;
}

const EXT = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'];

function walk(dir, out) {
  for (const n of readdirSync(dir)) {
    if (n === 'node_modules' || n === 'test-results' || n === 'playwright-report') continue;
    const p = join(dir, n);
    const st = statSync(p);
    if (st.isDirectory()) walk(p, out);
    else if (EXT.some((e) => n.endsWith(e))) out.push(p);
  }
  return out;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const root = join(dirname(fileURLToPath(import.meta.url)), '..');
  const dirs = process.argv.slice(2).length ? process.argv.slice(2) : [join(root, 'e2e')];
  let bad = 0;
  for (const d of dirs) {
    if (!existsSync(d)) {
      console.error(`没有这个目录：${d}`);
      process.exit(1);
    }
    for (const f of walk(d, [])) {
      const why = check(readFileSync(f, 'utf8'), f);
      if (why) {
        bad++;
        console.log(`✗ ${relative(root, f)}：${why}`);
      }
    }
  }
  if (bad) {
    console.log(`\n${bad} 个文件没接全后台外壳的全局请求（做法：在同一个 open() 里和铃铛、首页待办一起 page.route 接住）`);
    process.exit(1);
  }
  console.log('e2e 外壳全局请求检查通过');
}
