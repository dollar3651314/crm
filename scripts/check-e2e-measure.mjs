#!/usr/bin/env node
// e2e 量排版之前要先等"被量的那些元素"（C165 ③：同类第 2 次，做法 02 第 15 行"等具体的接口返回或页面上的某个标记"已经写了还犯，改成机器检查）：
//   ① 2026-12-11 approvals.spec：等到的"可见"是说明文字，接口还没提交就查库；
//   ② 2026-12-21 PR #114 e2e：portal-accounts 的 headerFits 只等了时区标记（/api/ping），顶栏导航要等 /api/portal/auth/me 才渲染，量早了收到 3 个（PR #116 修）。
// 用 TypeScript 编译器 API 解析（和 check-e2e-text 同一个 typescript，钉在 scripts/package.json），扫的文件也和它一样（e2e/ 全部 + playwright*.config 的 testDir）。
//
// 什么叫"量排版"：调用名是 evaluate / evaluateAll / evaluateHandle / $eval / $$eval（含 x['evaluate'] 写法），
//   传进去的函数（写在调用里的箭头函数或 function）里读了 LAYOUT 里的任一个（getBoundingClientRect、offsetWidth、scrollWidth……，含 el['…'] 写法）。
//   传的不是写在调用里的函数（变量、别处定义的函数、字符串）→ 报"看不出量不量排版"；这几个名字不直接调用（取成员当别名、解构、bind）→ 也报。
//
// 量的是哪些元素（S）：
//   a $eval / $$eval：第一个参数的选择器；
//   b 函数里有 querySelector / querySelectorAll(字面量)：这些选择器（按顶层逗号拆开）；参数不是字面量 → 报"看不出量的是哪些元素"；
//   c 都没有、函数只读 document / window（整页横滑之类）：整页；
//   d 其余（读传进来的元素）：调用者那个 locator（变量就顺着 const 找到它的初值）。
// 什么叫"等过"：**同一个函数里、在量之前**（不算嵌在里面的回调、不算别的函数里的），有带 await 的
//   expect(L).toBeVisible()（不带 visible: 非 true）/ expect(L).toHaveCount(n)（n 不是 0）/ L.waitFor()（state 不写或 visible、attached）/ page.waitForSelector('…')。
//   对得上的规则：
//   a b：等的 locator 是 X.locator('选择器')（可以带 :visible），它拆出来的每一段都在 S 里（等 S 的一部分也算）；
//   c：任何一个"等过"都算（整页不分元素）；
//   d：等的 locator 和量的是同一个（顺着 const 找到初值后比源码，去掉末尾 .first() / .last() / .nth(…)），或两边都是 X.locator('…') 且等的那几段都在量的里面。
//   等了别的元素（例如只等了时区标记 getByTestId('server-tz')）不算——这正是 #114 的写法。
// 放行（扫描型，找到问题才报，没渲染完只会漏报不会误报；调用方自己先等页面内容）：SWEEP 里列的两个函数。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：只等了别的元素、等在别的函数里（包括调用前的辅助函数、嵌在回调里）、等写在量之后、等了没 await、
//     expect(…).not.toBeVisible() / toHaveCount(0) / toBeVisible({ visible: false })、量的函数传变量或字符串、evaluate 取成员当别名或解构、
//     querySelectorAll 的选择器是变量或带 ${…} 的模板、$$eval、方括号取 evaluate、el['getBoundingClientRect']。
//   拦不了（只能靠审查，测试里写成"拦不了"用例）：等的是被量集合的一部分（只等 LOGO 也算等过，规则就是"S 或它的子集"）；
//     整页测量（c）前等的是不相关的元素；getComputedStyle（颜色、字号）不算排版；boundingBox()（Playwright 自己会等这一个元素出现，不在范围内）；
//     动态拼出来的成员名（el['get' + 'BoundingClientRect']、page[k]）；条件分支里的等（if (x) await expect(…)）照样算等过；
//     等过之后页面又变了（重新 goto、切主题）再量——只看前面有没有等，不看中间有没有让它失效（循环里每次 goto 后要重新等，靠审查）。
// 用法：node scripts/check-e2e-measure.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { EXTS, configTestDir } from './check-e2e-text.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const READS = new Set(['evaluate', 'evaluateAll', 'evaluateHandle', '$eval', '$$eval']);
export const LAYOUT = new Set([
  'getBoundingClientRect', 'getClientRects',
  'offsetWidth', 'offsetHeight', 'offsetLeft', 'offsetTop',
  'clientWidth', 'clientHeight', 'clientLeft', 'clientTop',
  'scrollWidth', 'scrollHeight', 'scrollLeft', 'scrollTop',
]);
/** 扫描型（见文件头）：[文件, 函数名] */
export const SWEEP = [['e2e/support/layout.ts', 'layoutProblems'], ['e2e/support/contrast.ts', 'contrastProblems']];

function scriptKind(name) {
  if (name.endsWith('.tsx')) return ts.ScriptKind.TSX;
  if (name.endsWith('.jsx')) return ts.ScriptKind.JSX;
  if (['.js', '.mjs', '.cjs'].some((x) => name.endsWith(x))) return ts.ScriptKind.JS;
  return ts.ScriptKind.TS;
}
const unparen = (n) => { while (n && (ts.isParenthesizedExpression(n) || ts.isNonNullExpression(n) || ts.isAsExpression(n))) n = n.expression; return n; };
const literalText = (n) => { n = unparen(n); return n && (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) ? n.text : null; };
function memberName(node) {
  if (ts.isPropertyAccessExpression(node)) return node.name.text;
  if (ts.isElementAccessExpression(node)) return literalText(node.argumentExpression);
  return null;
}
const isFn = (n) => !!n && (ts.isArrowFunction(n) || ts.isFunctionExpression(n) || ts.isFunctionDeclaration(n) || ts.isMethodDeclaration(n) || ts.isConstructorDeclaration(n) || ts.isGetAccessor(n) || ts.isSetAccessor(n));
const fnName = (f) => (f.name && ts.isIdentifier(f.name) ? f.name.text : f.parent && ts.isVariableDeclaration(f.parent) && ts.isIdentifier(f.parent.name) ? f.parent.name.text : null);

/** 连续空白（空格、换行、制表符）合成一个空格 */
const squash = (s) => [...s].map((c) => (c.trim() === '' ? ' ' : c)).join('').split(' ').filter(Boolean).join(' ');
/** 对象字面量的键名：标识符、字符串；别的 → null */
const propName = (k) => (k && (ts.isIdentifier(k) || ts.isStringLiteral(k)) ? k.text : null);

/** 选择器按顶层逗号拆开（括号、方括号、引号里的逗号不算），去掉 :visible、多余空格 */
export function selectorParts(sel) {
  const out = [];
  let depth = 0;
  let q = null;
  let cur = '';
  for (const ch of sel) {
    if (q) { if (ch === q) q = null; cur += ch; continue; }
    if (ch === '"' || ch === "'") q = ch;
    else if (ch === '(' || ch === '[') depth++;
    else if (ch === ')' || ch === ']') depth--;
    else if (ch === ',' && depth === 0) { out.push(cur); cur = ''; continue; }
    cur += ch;
  }
  out.push(cur);
  return out.map((s) => squash(s.split(':visible').join('')).split('>').map((x) => x.trim()).join(' > ').trim()).filter(Boolean);
}

/** 函数体里（不进嵌套的函数也行——浏览器里跑的函数整个算）有没有读排版属性 */
function readsLayout(fn) {
  let hit = false;
  const v = (n) => {
    if (hit) return;
    const m = memberName(n);
    if (m && LAYOUT.has(m)) hit = true;
    ts.forEachChild(n, v);
  };
  v(fn.body ?? fn);
  return hit;
}

/** 浏览器函数里 querySelector(All) 的选择器：{ parts, bad: 节点（参数不是字面量）, any: 有没有 } ；读没读 document / window */
function browserSelectors(fn) {
  const parts = new Set();
  let bad = null;
  let any = false;
  let doc = false;
  const v = (n) => {
    if (ts.isCallExpression(n)) {
      const m = memberName(unparen(n.expression));
      if (m === 'querySelector' || m === 'querySelectorAll') {
        any = true;
        const t = literalText(n.arguments[0]);
        if (t === null) bad = bad ?? n;
        else for (const p of selectorParts(t)) parts.add(p);
      }
    }
    if (ts.isIdentifier(n) && (n.text === 'document' || n.text === 'window')) doc = true;
    ts.forEachChild(n, v);
  };
  v(fn.body ?? fn);
  return { parts, bad, any, doc };
}

/** 往外层找 const / let 声明的初值（只认在 at 之前声明的）；找不到 → null */
function declInit(id, at) {
  for (let p = at.parent; p; p = p.parent) {
    const stmts = ts.isBlock(p) || ts.isSourceFile(p) || ts.isModuleBlock(p) ? p.statements : null;
    const found = [];
    const look = (s) => {
      if (ts.isVariableStatement(s)) for (const d of s.declarationList.declarations) if (ts.isIdentifier(d.name) && d.name.text === id && d.initializer && d.pos < at.pos) found.push(d.initializer);
    };
    if (stmts) stmts.forEach(look);
    if ((ts.isForOfStatement(p) || ts.isForStatement(p)) && p.initializer && ts.isVariableDeclarationList(p.initializer)) {
      for (const d of p.initializer.declarations) if (ts.isIdentifier(d.name) && d.name.text === id && d.initializer) found.push(d.initializer);
    }
    if (found.length) return found[found.length - 1];
  }
  return null;
}

/** locator 表达式的描述：{ text（顺着 const 展开、去掉末尾 first/last/nth/await）, parts（只有一层 X.locator('…') 时） } */
function describe(expr, sf, depth = 0) {
  let e = unparen(expr);
  if (e && ts.isAwaitExpression(e)) e = unparen(e.expression);
  while (e && ts.isCallExpression(e) && ['first', 'last', 'nth'].includes(memberName(unparen(e.expression)) ?? '')) e = unparen(e.expression.expression);
  if (e && ts.isIdentifier(e) && depth < 5) {
    const init = declInit(e.text, e);
    if (init) return describe(init, sf, depth + 1);
  }
  const text = e ? [...e.getText(sf)].filter((c) => c.trim() !== '').join('') : '';
  let parts = null;
  if (e && ts.isCallExpression(e) && memberName(unparen(e.expression)) === 'locator') {
    const t = literalText(e.arguments[0]);
    if (t !== null && e.arguments.length === 1) parts = new Set(selectorParts(t));
  }
  return { text, parts };
}

/** 函数 f 里、位置在 before 之前、带 await 的"等过"：[{ text, parts }] */
function waitsIn(f, before, sf) {
  const out = [];
  const awaited = (n) => { let p = n.parent; while (p && ts.isParenthesizedExpression(p)) p = p.parent; return !!p && ts.isAwaitExpression(p); };
  const v = (n) => {
    if (n !== f && isFn(n)) return;
    if (n.pos >= before) return;
    if (ts.isCallExpression(n) && n.end <= before && awaited(n)) {
      const callee = unparen(n.expression);
      const m = memberName(callee);
      // expect(L).toBeVisible() / toHaveCount(n)
      if ((m === 'toBeVisible' || m === 'toHaveCount') && ts.isPropertyAccessExpression(callee)) {
        const ex = unparen(callee.expression);
        if (ex && ts.isCallExpression(ex) && ts.isIdentifier(unparen(ex.expression)) && unparen(ex.expression).text === 'expect' && ex.arguments[0]) {
          let ok = true;
          if (m === 'toHaveCount') { const a = unparen(n.arguments[0]); ok = !!a && !(ts.isNumericLiteral(a) && a.text === '0'); }
          if (m === 'toBeVisible' && n.arguments[0]) {
            const o = unparen(n.arguments[0]);
            if (!ts.isObjectLiteralExpression(o)) ok = false;
            else for (const p of o.properties) {
              if (ts.isSpreadAssignment(p)) ok = false;
              else if (p.name && propName(p.name) === 'visible' && !(ts.isPropertyAssignment(p) && p.initializer.kind === ts.SyntaxKind.TrueKeyword)) ok = false;
            }
          }
          if (ok) out.push(describe(ex.arguments[0], sf));
        }
      }
      // L.waitFor() / L.waitFor({ state: 'visible' | 'attached' })
      if (m === 'waitFor' && ts.isPropertyAccessExpression(callee)) {
        const o = n.arguments[0] && unparen(n.arguments[0]);
        let ok = !o;
        if (o && ts.isObjectLiteralExpression(o)) {
          const st = o.properties.find((p) => p.name && propName(p.name) === 'state');
          ok = !o.properties.some((p) => ts.isSpreadAssignment(p)) && (!st || (ts.isPropertyAssignment(st) && ['visible', 'attached'].includes(literalText(st.initializer))));
        }
        if (ok) out.push(describe(callee.expression, sf));
      }
      // page.waitForSelector('…')
      if (m === 'waitForSelector') {
        const t = literalText(n.arguments[0]);
        if (t !== null) out.push({ text: `waitForSelector(${t})`, parts: new Set(selectorParts(t)) });
      }
    }
    ts.forEachChild(n, v);
  };
  v(f.body ?? f);
  return out;
}

const subsetOf = (a, b) => a.size > 0 && [...a].every((x) => b.has(x));

/** 一个文件的问题：['文件:行：说明'] */
export function checkSource(name, src) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, scriptKind(name));
  const diags = sf.parseDiagnostics ?? [];
  if (diags.length) return [`${name}：解析不了（${ts.flattenDiagnosticMessageText(diags[0].messageText, ' ')}），这里不按容错树猜`];
  const problems = [];
  const line = (n) => sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
  const say = (n, why) => problems.push(`${name}:${line(n)}：${why}`);
  const HOW = '同一个函数里、量之前先 await expect(被量的 locator).toBeVisible() / toHaveCount(n)（或 await 它.waitFor()）；等别的元素不算（#114：只等了时区标记，导航还没渲染）';

  const visit = (node) => {
    // 解构出 evaluate 之类
    if (ts.isBindingElement(node)) {
      const k = node.propertyName ? (ts.isIdentifier(node.propertyName) || ts.isStringLiteral(node.propertyName) ? node.propertyName.text : null) : ts.isIdentifier(node.name) ? node.name.text : null;
      if (k && READS.has(k)) say(node, `${k} 被解构，看不出量不量排版、量之前等没等；直接写 locator.${k}(…)`);
    }
    const m = memberName(node);
    if (m && READS.has(m)) {
      const call = node.parent;
      if (!call || !ts.isCallExpression(call) || call.expression !== node) {
        say(node, `${m} 没有直接调用（取成员、当别名用），看不出量不量排版`);
      } else {
        const fnArg = unparen(call.arguments[m === '$eval' || m === '$$eval' ? 1 : 0]);
        if (!fnArg || !(ts.isArrowFunction(fnArg) || ts.isFunctionExpression(fnArg))) {
          say(node, `${m} 传的不是写在调用里的函数，看不出量不量排版；把函数直接写在 ${m}(…) 里`);
        } else if (readsLayout(fnArg)) {
          checkMeasure(call, m, fnArg);
        }
      }
    }
    ts.forEachChild(node, visit);
  };

  function checkMeasure(call, m, fnArg) {
    let f = call.parent;
    while (f && !isFn(f) && !ts.isSourceFile(f)) f = f.parent;
    if (f && isFn(f) && SWEEP.some(([file, fn]) => file === name && fnName(f) === fn)) return;
    const waits = waitsIn(f, call.getStart(sf), sf);
    const callee = unparen(call.expression);
    if (m === '$eval' || m === '$$eval') {
      const t = literalText(call.arguments[0]);
      if (t === null) return say(call, `${m} 的选择器不是字面量，看不出量的是哪些元素；${HOW}`);
      const parts = new Set(selectorParts(t));
      if (!waits.some((w) => w.parts && subsetOf(w.parts, parts))) say(call, `${m}('${t}') 量排版之前没等这些元素；${HOW}`);
      return;
    }
    const bs = browserSelectors(fnArg);
    if (bs.bad) return say(bs.bad, `量排版的函数里 querySelector 的选择器不是字面量，看不出量的是哪些元素；${HOW}`);
    if (bs.any) {
      if (!waits.some((w) => w.parts && subsetOf(w.parts, bs.parts))) say(call, `${m} 里量的是 ${[...bs.parts].join(', ')}，之前没等它们（或其中一部分）；${HOW}`);
      return;
    }
    // evaluate 收到元素（locator / handle 上调用）：Playwright 自己会等这一个元素出现再跑，不在范围内
    if (m !== 'evaluateAll' && fnArg.parameters.length >= 1 && (call.arguments.length === 1 || fnArg.parameters.length >= 2)) return;
    // 整页（document / window，没有选择器）：没有"被量的元素"可等，不在范围内（见文件头"拦不了"）
    if (m !== 'evaluateAll') return;
    const target = describe(callee.expression, sf);
    const ok = waits.some((w) => w.text === target.text || (w.parts && target.parts && subsetOf(w.parts, target.parts)));
    if (!ok) say(call, `${callee.expression.getText(sf)}.${m} 量排版之前没等它；${HOW}`);
  }

  visit(sf);
  return problems;
}

function walk(dir, acc) {
  if (!existsSync(dir)) return acc;
  for (const e of readdirSync(dir)) {
    if (e === 'node_modules') continue;
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, acc);
    else if (EXTS.some((x) => p.endsWith(x))) acc.push(p);
  }
  return acc;
}

export function checkRepo(root = ROOT) {
  const e2e = join(root, 'e2e');
  if (!existsSync(e2e)) return ['找不到 e2e/ 目录'];
  const problems = [];
  const dirs = new Set([e2e]);
  for (const f of readdirSync(e2e)) {
    if (!f.startsWith('playwright') || !f.includes('.config.')) continue;
    const r = configTestDir(`e2e/${f}`, readFileSync(join(e2e, f), 'utf8'));
    if (r.error) problems.push(r.error);
    else dirs.add(resolve(e2e, r.dir));
  }
  const files = new Set([...dirs].flatMap((d) => walk(d, [])));
  for (const f of [...files].sort()) problems.push(...checkSource(relative(root, f), readFileSync(f, 'utf8')));
  return problems;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const problems = checkRepo();
  if (problems.length) {
    console.error(`e2e 量排版之前要先等被量的元素，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('e2e 量排版（evaluate 里读 getBoundingClientRect / scrollWidth 等）之前都等过被量的元素');
}
