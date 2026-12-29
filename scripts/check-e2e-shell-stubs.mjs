#!/usr/bin/env node
// e2e 固定数据页面要接住后台外壳的全局请求（C165 ③：同类第 4 次改成机器检查）。
// 后台外壳（AppLayout）每个页面都会发几条全局请求：铃铛未读数、首页待办数、恢复数据红条（第 7 批 B7-1）。
// 用 page.route 固定数据的 e2e 只接住了其中几条时，漏的那条打到真后端回 401，外壳把页面带去登录页，
// 用例表现成"表格一行都没有 / 元素找不到"，看不出原因：
//   ① 第 1 批 D3a 铃铛、② 第 1 批 D4-b 首页待办——当时逐个文件补，写进注释；
//   ③ 第 7 批 B7-1 红条：补了 18 个文件（项目索引问题索引"外壳全局请求没被固定数据 e2e 接住"）；
//   ④ 第 6 批 B6-9f / B6-9g 新写的两处固定数据页面在 B7-1 之前写的，合进来后 12 条 e2e 红（#143 CI）。
// 规则（#143 复审 🟡1 收紧）：只数 `xxx.route(第一个参数, 处理函数)` 这种调用——第一个参数（字符串、或 (u) => u.pathname === '…' 这种函数）
//   里的字符串字面量含这段路径，而且处理函数里调了 `.fulfill(…)`，才算"接住"一次；标题、注释、别处的字符串不算，处理函数只 fallback / continue / abort 的不算。
//   ① 每个文件里三条被接住的次数要一样（一个 open() 里一起接，几处 open 就几次）；
//   ② 三条都没接、却用 route + fulfill 固定了别的 `/api/admin/` 接口的文件也报（外壳的请求照样打到真后端）。
//   路径后面紧跟字母数字 / - _ 的是更长的路径，不算。用 TypeScript 解析器，解析出错直接报"解析不了"。
// 拦不了：把路径拼出来（'/api/admin/' + x）、带插值的模板、处理函数写成变量或放在别的文件的辅助函数里（这时不算接住，会多报，不会漏报）；
//   第一个参数是变量（for 循环里的 `u.pathname === p`）里没有字面量，不算。外壳新加全局请求时把路径加进 SHELL。
// 用法：node scripts/check-e2e-shell-stubs.mjs [目录…]（默认 e2e）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { dirname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

export const SHELL = ['/api/admin/notices/badge', '/api/admin/home/todos', '/api/admin/restore/status'];
// 门户外壳（crm-proto-gap#1 第 2 项 #222 起）：已登录的每一页都问未读消息数（铃铛 / 底部"消息"红点）。
// 固定了门户登录（/api/portal/auth/me）的文件，未读数要接住同样多次，不然打到真后端回 401、外壳带去登录页（#222 CI 第一次就红在 list-range-all-layout）。
export const PORTAL_LOGIN = '/api/portal/auth/me';
export const PORTAL_SHELL = ['/api/portal/notices/unread'];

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

/** 子树里全部字符串字面量的文字 */
function strings(node) {
  const out = [];
  const visit = (n) => {
    if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) out.push(n.text);
    ts.forEachChild(n, visit);
  };
  visit(node);
  return out;
}

/** 子树里有没有 xxx.fulfill(…) 调用 */
function callsFulfill(node) {
  let found = false;
  const visit = (n) => {
    if (found) return;
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && n.expression.name.text === 'fulfill') found = true;
    else ts.forEachChild(n, visit);
  };
  visit(node);
  return found;
}

/** 源码里所有"route(第一个参数, 处理函数里调了 fulfill)"的第一个参数里的字符串；解析不了抛错 */
function fulfilledRoutes(src, name) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, scriptKind(name));
  if (sf.parseDiagnostics && sf.parseDiagnostics.length) throw new Error(`${name} 解析不了：${ts.flattenDiagnosticMessageText(sf.parseDiagnostics[0].messageText, ' ')}`);
  const out = [];
  const visit = (n) => {
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && n.expression.name.text === 'route' && n.arguments.length >= 2 && callsFulfill(n.arguments[1])) {
      out.push(strings(n.arguments[0]));
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}

/** 每条外壳请求被接住（route 第一个参数含这段路径、处理函数调了 fulfill）的次数 */
export function counts(src, name = 'x.ts') {
  const out = Object.fromEntries(SHELL.map((p) => [p, 0]));
  for (const texts of fulfilledRoutes(src, name)) {
    for (const p of SHELL) if (texts.some((t) => occurrences(t, p) > 0)) out[p]++;
  }
  return out;
}

/** 门户：固定了登录的次数和每条门户外壳请求被接住的次数 */
export function portalCounts(src, name = 'x.ts') {
  const out = Object.fromEntries([PORTAL_LOGIN, ...PORTAL_SHELL].map((p) => [p, 0]));
  for (const texts of fulfilledRoutes(src, name)) {
    for (const p of Object.keys(out)) if (texts.some((t) => occurrences(t, p) > 0)) out[p]++;
  }
  return out;
}

function checkPortal(src, name) {
  const c = portalCounts(src, name);
  const missing = PORTAL_SHELL.filter((p) => c[p] < c[PORTAL_LOGIN]);
  if (missing.length === 0) return null;
  return `固定了门户登录 ${c[PORTAL_LOGIN]} 次，门户外壳请求少接（${missing.map((p) => `${p} ${c[p]} 次`).join('，')}）：会打到真后端回 401、页面被带去登录页`;
}

/** 有问题返回说明，没有返回 null */
export function check(src, name = 'x.ts') {
  const portal = checkPortal(src, name);
  if (portal) return portal;
  const routes = fulfilledRoutes(src, name);
  const c = counts(src, name);
  const vals = Object.values(c);
  if (vals.every((v) => v === 0)) {
    const admin = routes.some((texts) => texts.some((t) => t.includes('/api/admin/')));
    return admin ? `用 route 固定了后台接口，却一条外壳全局请求都没接住（${SHELL.join('、')}）：它们会打到真后端回 401、页面被带去登录页` : null;
  }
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
    console.log(`\n${bad} 个文件没接全后台 / 门户外壳的全局请求（做法：在同一个 open() 里和铃铛、首页待办（门户：和 /api/portal/auth/me）一起 page.route 接住）`);
    process.exit(1);
  }
  console.log('e2e 外壳全局请求检查通过');
}
