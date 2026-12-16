#!/usr/bin/env node
// 工作进度表（Amos 2026-12-16"工作进度表维护好，也验证好，别再丢功能"）：从仓库里能机器核对的三处算每一批做到哪了，
// 不靠人记——
//   ① 验收对照/对照表.json：每批 AC 总数、完整（有存在的自动化用例且没标 partial）、只覆盖一半（partial）、没用例；
//   ② web/admin/src/config/menu.ts 的 MENU（每页标了 batch）和 App.tsx 的 DONE：后台每页是真页面还是占位页；
//   ③ web/admin/src/adminParams.test.ts 的 ALLOW：后端有、后台前端没发的接口参数（"后端有能力、界面没入口"）。
// 用法：node scripts/progress-report.mjs            打印 Markdown 进度表（贴进公司仓库《工作进度表》）
//       node scripts/progress-report.mjs --check    门禁：readyForAcceptance（要交 Amos 验收）里的批次，后台不许还有占位页、
//                                                   AC 不许有没用例或只覆盖一半的、ALLOW 不许非空；不满足退出码 1（CI basic 跑）。
// "第 N 批完成"只按 --check 能过、且这一批在 readyForAcceptance 里说；其余一律说"后端已合 / 页面未做 / AC x/y"。
import { readFileSync, existsSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = join(dirname(fileURLToPath(import.meta.url)), '..');

export function acStats(table, exists = (f) => existsSync(join(ROOT, f))) {
  const by = new Map();
  for (const a of table.acs) {
    if (a.batch == null) continue;
    const s = by.get(a.batch) ?? { total: 0, done: 0, partial: 0, none: 0, missing: [] };
    s.total++;
    const tests = (a.tests ?? []).filter(exists);
    if (a.partial) s.partial++;
    else if (tests.length || (a.manual && a.manual.startsWith('人工'))) s.done++;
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

export function adminPages(menuSrc, appSrc) {
  const doneInit = initOf(appSrc, 'DONE');
  const done = new Set(doneInit && ts.isNewExpression(doneInit) ? strings(doneInit.arguments?.[0]) : []);
  const pages = [];
  const visit = (n) => {
    if (ts.isObjectLiteralExpression(n)) {
      const props = Object.fromEntries(n.properties.filter(ts.isPropertyAssignment).map((p) => [propName(p), p.initializer]));
      if (props.key && ts.isStringLiteralLike(props.key) && props.batch && ts.isNumericLiteral(props.batch)) {
        pages.push({ key: props.key.text, batch: Number(props.batch.text), done: done.has(props.key.text) });
      }
    }
    ts.forEachChild(n, visit);
  };
  const menu = initOf(menuSrc, 'MENU');
  if (menu) visit(menu);
  return pages;
}

export function allowKeys(src) {
  const allow = initOf(src, 'ALLOW');
  return allow && ts.isObjectLiteralExpression(allow) ? allow.properties.map(propName).filter(Boolean) : [];
}

export function problems(table, stats, pages, allow) {
  const bad = [];
  for (const b of table.readyForAcceptance ?? []) {
    const s = stats.get(b);
    if (s?.none) bad.push(`第 ${b} 批要交验收，但 ${s.none} 条 AC 没有存在的用例：${s.missing.slice(0, 10).join('、')}${s.none > 10 ? '……' : ''}`);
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
  const out = ['| 批 | 已合 staging | 交验收 | AC 总数 | 完整 | 只覆盖一半 | 没用例 | 后台页（真页面 / 占位） |', '|---|---|---|---|---|---|---|---|'];
  for (const b of [...stats.keys()].sort((x, y) => x - y)) {
    const s = stats.get(b);
    const ps = pages.filter((p) => p.batch === b);
    const pg = ps.length ? `${ps.filter((p) => p.done).length} / ${ps.filter((p) => !p.done).map((p) => p.key).join('、') || '0'}` : '—';
    out.push(`| ${b} | ${(table.delivered ?? []).includes(b) ? '是' : '否'} | ${(table.readyForAcceptance ?? []).includes(b) ? '是' : '否'} | ${s.total} | ${s.done} | ${s.partial} | ${s.none} | ${pg} |`);
  }
  out.push('', `后端有、后台前端没发的参数（ALLOW）：${allow.length} 条${allow.length ? '：' + [...new Set(allow.map((k) => k.split(' ')[0]))].join('、') : ''}`);
  console.log(out.join('\n'));
}

if (process.argv[1] === fileURLToPath(import.meta.url)) main();
