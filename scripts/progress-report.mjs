#!/usr/bin/env node
// 工作进度表（Amos 2026-12-16"工作进度表维护好，也验证好，别再丢功能"）：从仓库里能机器核对的三处算每一批做到哪了，
// 不靠人记——
//   ① 验收对照/对照表.json：每批 AC 总数、完整（有存在的自动化用例且没标 partial）、只覆盖一半（partial）、没用例；
//   ② web/admin/src/config/menu.ts 的 MENU（每页标了 batch）和 App.tsx 的 DONE：后台每页是真页面还是占位页；
//   ③ web/admin/src/adminParams.test.ts 的 ALLOW：后端有、后台前端没发的接口参数（"后端有能力、界面没入口"）。
// 口径：AC 统计直接用 check-coverage 的 check()（PR #39 审查 🟡2）；MENU / DONE / ALLOW 读不到、DONE 的页没有路由都报错（🟡1）。
// 用法：node scripts/progress-report.mjs            打印 Markdown 进度表（贴进公司仓库《工作进度表》）
//       node scripts/progress-report.mjs --check    门禁：readyForAcceptance（要交 Amos 验收）里的批次，后台不许还有占位页、
//                                                   AC 不许有没用例或只覆盖一半的、ALLOW 不许非空；不满足退出码 1（CI basic 跑）。
// "第 N 批完成"只按 --check 能过、且这一批在 readyForAcceptance 里说；其余一律说"后端已合 / 页面未做 / AC x/y"。
import { readFileSync, existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { check } from './check-coverage.mjs';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');

/**
 * 每批 AC 统计，口径和 check-coverage 一致（PR #39 审查 🟡2）：先跑 check-coverage 的 check()（它给每条 AC 标 _auto =
 * "用例文件在测试目录、存在、用例名里有这个编号"），再按它的三栏分：完整（无条件）/ 有条件（依赖推断实现）/ 人工 /
 * 只覆盖一半（partial 且有用例）/ 没覆盖（含 partial 但一个用例都没有的）。
 */
export function acStats(table, opts = {}) {
  check(table, { ...opts, pinned: false });
  const by = new Map();
  for (const a of table.acs) {
    if (a.batch == null) continue;
    const s = by.get(a.batch) ?? { total: 0, done: 0, conditional: 0, manual: 0, partial: 0, none: 0, missing: [] };
    s.total++;
    const manual = typeof a.manual === 'string' && a.manual.startsWith('人工：') && a.manual.trim().length > 3;
    if (a.partial && a._auto) s.partial++;
    else if (a._auto && !a.partial) a.dependsOnInferred ? s.conditional++ : s.done++;
    else if (manual && !a.partial) s.manual++;
    else {
      s.none++;
      s.missing.push(a.id);
    }
    by.set(a.batch, s);
  }
  return by;
}

/** 用 TypeScript 编译器读源码，找名字叫 name 的变量的初始值（不用正则读 TS） */
function initOf(src, name) {
  const sf = ts.createSourceFile('x.ts', src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  let found;
  const visit = (n) => {
    if (!found && ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.name.text === name) found = n.initializer;
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return found;
}

const strings = (arr) => (arr && ts.isArrayLiteralExpression(arr) ? arr.elements.filter(ts.isStringLiteralLike).map((e) => e.text) : []);
const propName = (p) => (p.name && (ts.isIdentifier(p.name) || ts.isStringLiteralLike(p.name)) ? p.name.text : undefined);

const NOT_PAGES = ['PlaceholderPage', 'NotFoundPage'];

/** 后台页面：MENU 里每页（batch 必须是数字字面量）、DONE 里的 key 必须真有 path="/key" 的路由（PR #39 审查 🟡1：只写进 DONE 不做页面骗不过） */
export function adminPages(menuSrc, appSrc) {
  const errors = [];
  const doneInit = initOf(appSrc, 'DONE');
  if (!doneInit || !ts.isNewExpression(doneInit)) errors.push('App.tsx 里找不到 const DONE = new Set([...])（改名了要同步改本脚本）');
  const done = new Set(doneInit && ts.isNewExpression(doneInit) ? strings(doneInit.arguments?.[0]) : []);
  // 只认 <Route path="/x" element={<真页面 />}>：element 的组件要从 ./pages/ 导入，且不是占位页、404、跳转（PR #41 审查 🟡1）
  const routes = new Set();
  const sf = ts.createSourceFile('App.tsx', appSrc, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const pageComps = new Set();
  for (const st of sf.statements) {
    if (ts.isImportDeclaration(st) && ts.isStringLiteral(st.moduleSpecifier) && st.moduleSpecifier.text.startsWith('./pages/')) {
      const nb = st.importClause?.namedBindings;
      if (st.importClause?.name) pageComps.add(st.importClause.name.text);
      if (nb && ts.isNamedImports(nb)) for (const e of nb.elements) pageComps.add(e.name.text);
    }
  }
  for (const k of NOT_PAGES) pageComps.delete(k);
  const strAttr = (init) => {
    if (!init) return undefined;
    if (ts.isStringLiteral(init)) return init.text;
    if (ts.isJsxExpression(init) && init.expression && ts.isStringLiteralLike(init.expression)) return init.expression.text;
    return undefined;
  };
  const visitApp = (n) => {
    const open = ts.isJsxSelfClosingElement(n) ? n : ts.isJsxElement(n) ? n.openingElement : undefined;
    if (open && open.tagName.getText(sf) === 'Route') {
      const attrs = Object.fromEntries(open.attributes.properties.filter(ts.isJsxAttribute).map((a) => [a.name.getText(sf), a.initializer]));
      const path = strAttr(attrs.path);
      const el = attrs.element && ts.isJsxExpression(attrs.element) ? attrs.element.expression : undefined;
      const tag = el && (ts.isJsxSelfClosingElement(el) ? el.tagName : ts.isJsxElement(el) ? el.openingElement.tagName : undefined);
      if (path && tag && pageComps.has(tag.getText(sf))) routes.add(path);
    }
    ts.forEachChild(n, visitApp);
  };
  visitApp(sf);
  const pages = [];
  const visit = (n) => {
    if (ts.isObjectLiteralExpression(n)) {
      // 简写、展开、计算键读不出来，一律报错，不静默丢页（PR #41 审查 🟡2）
      if (n.properties.some((p) => !ts.isPropertyAssignment(p) || propName(p) === undefined)) errors.push(`menu.ts 的 MENU 里有简写、展开或计算键（${n.getText().slice(0, 60)}），本脚本读不出来，请写成 key: '...', batch: 数字`);
      const props = Object.fromEntries(n.properties.filter(ts.isPropertyAssignment).map((p) => [propName(p), p.initializer]));
      if (props.key && !props.items) {
        if (!ts.isStringLiteralLike(props.key)) errors.push(`menu.ts 里有一页的 key 不是字符串字面量`);
        else if (!props.batch || !ts.isNumericLiteral(props.batch)) errors.push(`menu.ts 里 ${props.key.text} 的 batch 不是数字字面量`);
        else pages.push({ key: props.key.text, batch: Number(props.batch.text), done: done.has(props.key.text) });
      }
    }
    ts.forEachChild(n, visit);
  };
  const menu = initOf(menuSrc, 'MENU');
  if (menu) visit(menu);
  if (!pages.length) errors.push('menu.ts 里读不到任何页面（MENU 改名或写法变了，要同步改本脚本）');
  for (const k of done) {
    if (!pages.some((p) => p.key === k)) errors.push(`DONE 里的 ${k} 不在菜单里`);
    else if (!routes.has(`/${k}`)) errors.push(`DONE 里的 ${k} 没有 path="/${k}" 的真页面路由（写进 DONE 却没做页面）`);
  }
  return Object.assign(pages, { errors });
}

export function allowKeys(src) {
  const allow = initOf(src, 'ALLOW');
  if (!allow || !ts.isObjectLiteralExpression(allow)) throw new Error('adminParams.test.ts 里找不到 const ALLOW = {...}（改名了要同步改本脚本）');
  // 展开、计算键会被读成空，让"ALLOW 非空"那关失效，所以直接报错（PR #41 审查 🟡3）
  for (const p of allow.properties) if (!ts.isPropertyAssignment(p) || propName(p) === undefined) throw new Error(`adminParams.test.ts 的 ALLOW 里有展开或计算键（${p.getText().slice(0, 60)}），本脚本读不出来`);
  return allow.properties.map(propName);
}

export function problems(table, stats, pages, allow) {
  const bad = [...(pages.errors ?? [])];
  for (const b of table.readyForAcceptance ?? []) {
    const s = stats.get(b);
    if (s?.none) bad.push(`第 ${b} 批要交验收，但 ${s.none} 条 AC 没覆盖：${s.missing.slice(0, 10).join('、')}${s.none > 10 ? '……' : ''}`);
    if (s?.partial) bad.push(`第 ${b} 批要交验收，但 ${s.partial} 条 AC 只覆盖一半`);
    const ph = pages.filter((p) => p.batch <= b && !p.done).map((p) => p.key);
    if (ph.length) bad.push(`第 ${b} 批要交验收，但后台还有第 ${b} 批及以前的占位页：${ph.join('、')}`);
  }
  if ((table.readyForAcceptance ?? []).length && allow.length) bad.push(`有批次要交验收，但 ALLOW 里还有 ${allow.length} 条"后端有、页面没发"的参数`);
  return bad;
}

function main() {
  const table = JSON.parse(readFileSync(join(ROOT, '验收对照/对照表.json'), 'utf8'));
  const stats = acStats(table);
  const pages = adminPages(readFileSync(join(ROOT, 'web/admin/src/config/menu.ts'), 'utf8'), readFileSync(join(ROOT, 'web/admin/src/App.tsx'), 'utf8'));
  const allow = allowKeys(readFileSync(join(ROOT, 'web/admin/src/adminParams.test.ts'), 'utf8'));
  if (process.argv.includes('--check')) {
    const bad = problems(table, stats, pages, allow);
    for (const b of bad) console.error(`✗ ${b}`);
    if (bad.length) process.exit(1);
    console.log(`进度门禁通过（readyForAcceptance：${JSON.stringify(table.readyForAcceptance ?? [])}）`);
    return;
  }
  const out = ['| 批 | 已标交付 | 交验收 | AC 总数 | 完整 | 有条件 | 人工 | 只覆盖一半 | 没覆盖 | 后台页（真页面 / 占位） |', '|---|---|---|---|---|---|---|---|---|---|'];
  for (const b of [...stats.keys()].sort((x, y) => x - y)) {
    const s = stats.get(b);
    const ps = pages.filter((p) => p.batch === b);
    const pg = ps.length ? `${ps.filter((p) => p.done).length} / ${ps.filter((p) => !p.done).map((p) => p.key).join('、') || '0'}` : '—';
    out.push(`| ${b} | ${(table.delivered ?? []).includes(b) ? '是' : '否'} | ${(table.readyForAcceptance ?? []).includes(b) ? '是' : '否'} | ${s.total} | ${s.done} | ${s.conditional} | ${s.manual} | ${s.partial} | ${s.none} | ${pg} |`);
  }
  out.push('', `后端有、后台前端没发的参数（ALLOW）：${allow.length} 条${allow.length ? '：' + [...new Set(allow.map((k) => k.split(' ')[0]))].join('、') : ''}`);
  console.log(out.join('\n'));
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
