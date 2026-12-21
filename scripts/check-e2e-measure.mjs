#!/usr/bin/env node
// e2e 量排版之前要先等"被量的那些元素"（C165 ③：同类第 2 次，做法 02 第 15 行"等具体的接口返回或页面上的某个标记"已经写了还犯，改成机器检查）：
//   ① 2026-12-11 approvals.spec：等到的"可见"是说明文字，接口还没提交就查库；
//   ② 2026-12-21 PR #114 e2e：portal-accounts 的 headerFits 只等了时区标记（/api/ping），顶栏导航要等 /api/portal/auth/me 才渲染，量早了收到 3 个（PR #116 修）。
// 用 TypeScript 编译器 API 解析（和 check-e2e-text 同一个 typescript，钉在 scripts/package.json），扫的文件也和它一样（e2e/ 全部 + playwright*.config 的 testDir）。
//
// 什么叫"量"：
//   一 调用名是 evaluate / evaluateAll / evaluateHandle / $eval / $$eval（含 x['evaluate'] 写法），传进去的函数（写在调用里的箭头函数或 function）
//     读了 LAYOUT 里的任一个（getBoundingClientRect、offsetWidth、scrollWidth……，含 el['…'] 写法）；evaluateHandle 里有 querySelector(All) 也算。
//     传的不是写在调用里的函数（变量、别处定义的函数、字符串）→ 报"看不出量不量排版"；这几个名字不直接调用（取成员当别名、解构、bind）→ 也报。
//   二 拿一批元素再逐个量：locator.all()（不带参数）、page.$$ / page.$、locator.elementHandles()（#117 审查 ①：没等就拿，可能一个都没拿到，后面的检查等于没跑）。
// 量的是哪些元素（S）和是不是"一批"：
//   a $eval / $：第一个参数的选择器（一个）；$$eval / $$：选择器（一批）；
//   b 函数里有 querySelector / querySelectorAll(字面量)：这些选择器按顶层逗号拆成几段（有 querySelectorAll 就算一批）；参数不是字面量 → 报"看不出量的是哪些元素"；
//   c 都没有、函数只读 document / window（整页横滑之类）：整页，不在范围；
//   d evaluate 收到元素（locator / handle 上调用，Playwright 自己会等这一个元素出现）：不在范围；
//   e evaluateAll、all()、elementHandles()：调用者那个 locator（变量就顺着 const 找到它的初值），一批。
// 什么叫"等过"：**同一个函数里、在量之前**（不算嵌在里面的回调、不算别的函数里的），有带 await 的
//   expect(L).toBeVisible()（不带 visible: 非 true）/ toBeAttached()（不带 attached: 非 true）/ toHaveCount(n)（n 不是字面量 0）/ toHaveText([…])（非空数组）、
//   L.waitFor()（state 不写或 visible、attached）、page.waitForSelector('…')（等到一个就返回，只算"其中一个"）。
//   对得上的规则（#117 审查 🔴1 起：**被量的每一段都要有一个等盖住**，只等早出来的那一段不算——这正是 #114 的形状）：
//   按选择器（a b）：有用的等是 X.locator('选择器')（可以带 :visible）或 waitForSelector，它的每一段都在 S 里；S 的每一段都要被某个有用的等包含；
//   按 locator（e）：等的就是同一个 locator（顺着 const 展开后比源码），或两边都是 X.locator('…') 时按选择器逐段盖住。
//   量一批时，只等了 first() / last() / nth(…) / waitForSelector 的不算（#117 审查 ③）。
//   等和量要在同一个对象上（链最左边的 page / dialog……，顺着 const 找到底；看不出来就不比）（#117 审查 ②）。
//   等了别的元素（例如只等了时区标记 getByTestId('server-tz')）不算。
// 放行：
//   扫描型（找到问题才报，没渲染完只会漏报不会误报；调用方自己先等页面内容）：SWEEP 里列的两个函数；
//   量写在 expect.poll(…) / expect(…).toPass() 的函数里（一直重试，本身就是等）；
//   同一个函数里、量之前同一个对象 await 过 setContent（静态页，setContent 等加载完才返回）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：只等了别的元素、只等了被量元素里早出来的一段（#114 原写法和 4 种等价改写）、等在别的函数里（包括调用前的辅助函数、嵌在回调里）、
//     等写在量之后、等了没 await、expect(…).not.toBeVisible() / toHaveCount(0) / toBeVisible({ visible: false }) / waitFor({ state: 'hidden' })、
//     量的函数传变量或字符串、evaluate 取成员当别名或解构、querySelectorAll 的选择器是变量或带 ${…} 的模板、$$eval / $eval、方括号取 evaluate、
//     el['getBoundingClientRect']、all() / $$ / $ / elementHandles / evaluateHandle 拿元素前没等、量一批只等了 first() / nth() / waitForSelector、
//     等在 dialog 上量在 page 上、setContent 的是别的 page。
//   拦不了（只能靠审查，测试里写成"拦不了"用例）：
//     try / catch 吞掉的等照样算等过；toHaveCount(n) 里 n 是值为 0 的变量；动态拼出来的成员名（el['get' + 'BoundingClientRect']、page['evaluate' + 'All']）；
//     整页测量（c）前没等内容；getComputedStyle（颜色、字号）不算排版；boundingBox()；条件分支里的等（if (x) await expect(…)）照样算等过；
//     等和量的对象看不出来时（参数传进来的 locator）不比是不是同一个；setContent 之后页面又动态加了内容再量；
//     等过之后页面又变了（重新 goto、切主题）再量——只看前面有没有等，不看中间有没有让它失效（循环里每次 goto 后要重新等，靠审查）。
//   待修（#117 审查列的，这次不改）：getElementById 之类当整页处理（④）；等父元素不算等子元素（⑤）；SWEEP 的 37 个调用处；各 spec 里的 inside() 辅助函数（先 count() 再 boundingBox）。
// 用法：node scripts/check-e2e-measure.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { EXTS, configTestDir } from './check-e2e-text.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const READS = new Set(['evaluate', 'evaluateAll', 'evaluateHandle', '$eval', '$$eval']);
/** 拿到一批元素再逐个量的写法：locator.all()、page.$$ / $、locator.elementHandles() */
export const SETS = new Set(['all', '$$', '$', 'elementHandles']);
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
  let all = false;
  const v = (n) => {
    if (ts.isCallExpression(n)) {
      const m = memberName(unparen(n.expression));
      if (m === 'querySelector' || m === 'querySelectorAll') {
        any = true;
        if (m === 'querySelectorAll') all = true;
        const t = literalText(n.arguments[0]);
        if (t === null) bad = bad ?? n;
        else for (const p of selectorParts(t)) parts.add(p);
      }
    }
    if (ts.isIdentifier(n) && (n.text === 'document' || n.text === 'window')) doc = true;
    ts.forEachChild(n, v);
  };
  v(fn.body ?? fn);
  return { parts, bad, any, doc, all };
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

const SINGLE = new Set(['first', 'last', 'nth']);

/** 链最左边的对象（page、dialog……），顺着 const 找到底；看不出 → null */
function rootOf(e, depth = 0) {
  e = unparen(e);
  while (e) {
    if (ts.isAwaitExpression(e)) e = unparen(e.expression);
    else if (ts.isCallExpression(e)) e = unparen(e.expression);
    else if (ts.isPropertyAccessExpression(e) || ts.isElementAccessExpression(e)) e = unparen(e.expression);
    else break;
  }
  if (!e || !ts.isIdentifier(e)) return null;
  const init = depth < 5 ? declInit(e.text, e) : null;
  return init ? rootOf(init, depth + 1) : e.text;
}

/** locator 表达式的描述：{ text（顺着 const 展开、去掉末尾 first/last/nth 和 await）, parts（X.locator('…') 时的选择器段）, single（末尾有 first/last/nth：只是其中一个）, root } */
function describe(expr, sf, depth = 0) {
  let e = unparen(expr);
  let single = false;
  for (;;) {
    if (e && ts.isAwaitExpression(e)) { e = unparen(e.expression); continue; }
    if (e && ts.isCallExpression(e) && SINGLE.has(memberName(unparen(e.expression)) ?? '')) { single = true; e = unparen(e.expression.expression); continue; }
    break;
  }
  if (e && ts.isIdentifier(e) && depth < 5) {
    const init = declInit(e.text, e);
    if (init) { const d = describe(init, sf, depth + 1); return { ...d, single: d.single || single }; }
  }
  const text = e ? [...e.getText(sf)].filter((c) => c.trim() !== '').join('') : '';
  let parts = null;
  if (e && ts.isCallExpression(e) && memberName(unparen(e.expression)) === 'locator') {
    const t = literalText(e.arguments[0]);
    if (t !== null && e.arguments.length === 1) parts = new Set(selectorParts(t));
  }
  return { text, parts, single, root: e ? rootOf(e) : null };
}

const awaited = (n) => { let p = n.parent; while (p && ts.isParenthesizedExpression(p)) p = p.parent; return !!p && ts.isAwaitExpression(p); };
/** expect(X) 的 X；不是 expect(…) → null */
function expectArg(ex) {
  ex = unparen(ex);
  if (!ex || !ts.isCallExpression(ex)) return null;
  const c = unparen(ex.expression);
  return ts.isIdentifier(c) && c.text === 'expect' && ex.arguments[0] ? ex.arguments[0] : null;
}
/** 选项对象里 key 的值必须是 true（没写也行）；有展开、写了别的值 → false */
function optTrue(arg, key) {
  if (!arg) return true;
  const o = unparen(arg);
  if (!ts.isObjectLiteralExpression(o)) return false;
  for (const p of o.properties) {
    if (ts.isSpreadAssignment(p)) return false;
    if (p.name && propName(p.name) === key && !(ts.isPropertyAssignment(p) && p.initializer.kind === ts.SyntaxKind.TrueKeyword)) return false;
  }
  return true;
}

/** 函数 f 里、位置在 before 之前、带 await 的"等过"：[{ text, parts, single, root }]；另外返回 setContent 过的对象 */
function waitsIn(f, before, sf) {
  const out = [];
  const setContent = new Set();
  const v = (n) => {
    if (n !== f && isFn(n)) return;
    if (n.pos >= before) return;
    if (ts.isCallExpression(n) && n.end <= before && awaited(n)) {
      const callee = unparen(n.expression);
      const m = memberName(callee);
      const target = ts.isPropertyAccessExpression(callee) || ts.isElementAccessExpression(callee) ? expectArg(callee.expression) : null;
      if (target) {
        let ok = false;
        if (m === 'toBeVisible') ok = optTrue(n.arguments[0], 'visible');
        if (m === 'toBeAttached') ok = optTrue(n.arguments[0], 'attached');
        if (m === 'toHaveCount') { const a = unparen(n.arguments[0]); ok = !!a && !(ts.isNumericLiteral(a) && a.text === '0'); }
        if (m === 'toHaveText') { const a = unparen(n.arguments[0]); ok = !!a && ts.isArrayLiteralExpression(a) && a.elements.length > 0; }
        if (ok) out.push(describe(target, sf));
      }
      if (m === 'waitFor' && (ts.isPropertyAccessExpression(callee) || ts.isElementAccessExpression(callee))) {
        const o = n.arguments[0] && unparen(n.arguments[0]);
        let ok = !o;
        if (o && ts.isObjectLiteralExpression(o)) {
          const st = o.properties.find((p) => p.name && propName(p.name) === 'state');
          ok = !o.properties.some((p) => ts.isSpreadAssignment(p)) && (!st || (ts.isPropertyAssignment(st) && ['visible', 'attached'].includes(literalText(st.initializer))));
        }
        if (ok) out.push(describe(callee.expression, sf));
      }
      // page.waitForSelector('…')：等到第一个就返回，只算"其中一个"
      if (m === 'waitForSelector') {
        const t = literalText(n.arguments[0]);
        if (t !== null) out.push({ text: `waitForSelector(${t})`, parts: new Set(selectorParts(t)), single: true, root: rootOf(callee.expression) });
      }
      if (m === 'setContent') { const r = rootOf(callee.expression); if (r) setContent.add(r); }
    }
    ts.forEachChild(n, v);
  };
  v(f.body ?? f);
  return { waits: out, setContent };
}

/** 被量的每一段都要有一个"等过"盖住：等的那几段都在被量的里面、同一个对象（page / dialog……）、量的是一批时等的不能只是其中一个（first / nth / waitForSelector） */
function uncovered(parts, waits, root, setMeasure) {
  const usable = waits.filter((w) => w.parts && [...w.parts].every((x) => parts.has(x)) && (!root || !w.root || w.root === root) && !(setMeasure && w.single));
  return [...parts].filter((p) => !usable.some((w) => w.parts.has(p)));
}

/** 量的函数是不是写在 expect.poll(…) / expect(…).toPass() 里（会一直重试，本身就是等） */
function inRetry(f) {
  if (!f || !isFn(f)) return false;
  let p = f.parent;
  while (p && ts.isParenthesizedExpression(p)) p = p.parent;
  if (!p || !ts.isCallExpression(p) || !p.arguments.includes(f)) return false;
  const c = unparen(p.expression);
  if (ts.isPropertyAccessExpression(c) && ts.isIdentifier(unparen(c.expression)) && unparen(c.expression).text === 'expect' && c.name.text === 'poll') return true;
  const pa = p.parent;
  return !!expectArg(p) && pa && ts.isPropertyAccessExpression(pa) && pa.name.text === 'toPass';
}

/** 一个文件的问题：['文件:行：说明'] */
export function checkSource(name, src) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, scriptKind(name));
  const diags = sf.parseDiagnostics ?? [];
  if (diags.length) return [`${name}：解析不了（${ts.flattenDiagnosticMessageText(diags[0].messageText, ' ')}），这里不按容错树猜`];
  const problems = [];
  const line = (n) => sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
  const say = (n, why) => problems.push(`${name}:${line(n)}：${why}`);
  const HOW = '同一个函数里、量之前先 await expect(同一批元素).toHaveCount(n) / toBeVisible() / toBeAttached() / toHaveText([…])（或 await 它.waitFor()），被量的每一段都要等到；只等其中早出来的那部分不算（#114：只等了时区标记，导航还没渲染）';

  const visit = (node) => {
    if (ts.isBindingElement(node)) {
      const k = node.propertyName ? (ts.isIdentifier(node.propertyName) || ts.isStringLiteral(node.propertyName) ? node.propertyName.text : null) : ts.isIdentifier(node.name) ? node.name.text : null;
      if (k && (READS.has(k) || SETS.has(k))) say(node, `${k} 被解构，看不出量的是谁、量之前等没等；直接写 locator.${k}(…)`);
    }
    const m = memberName(node);
    if (m && (READS.has(m) || SETS.has(m))) {
      const call = node.parent;
      if (!call || !ts.isCallExpression(call) || call.expression !== node) {
        if (READS.has(m) || m !== 'all') say(node, `${m} 没有直接调用（取成员、当别名用），看不出量的是谁`);
      } else if (SETS.has(m)) {
        if (m !== 'all' || call.arguments.length === 0) checkSet(call, m);
      } else {
        const fnArg = unparen(call.arguments[m === '$eval' || m === '$$eval' ? 1 : 0]);
        if (!fnArg || !(ts.isArrowFunction(fnArg) || ts.isFunctionExpression(fnArg))) {
          say(node, `${m} 传的不是写在调用里的函数，看不出量不量排版；把函数直接写在 ${m}(…) 里`);
        } else if (readsLayout(fnArg) || (m === 'evaluateHandle' && browserSelectors(fnArg).any)) {
          checkMeasure(call, m, fnArg);
        }
      }
    }
    ts.forEachChild(node, visit);
  };

  /** 量的地方所在的函数和它前面的等；放行的返回 null */
  function context(call) {
    let f = call.parent;
    while (f && !isFn(f) && !ts.isSourceFile(f)) f = f.parent;
    if (f && isFn(f) && SWEEP.some(([file, fn]) => file === name && fnName(f) === fn)) return null;
    if (inRetry(f)) return null;
    const ctx = waitsIn(f, call.getStart(sf), sf);
    const root = rootOf(unparen(call.expression).expression);
    if (root && ctx.setContent.has(root)) return null;
    return { ...ctx, root };
  }

  /** 按选择器量：每一段都要等到 */
  function bySelector(call, ctx, parts, setMeasure, what) {
    const miss = uncovered(parts, ctx.waits, ctx.root, setMeasure);
    if (miss.length) say(call, `${what} 量的是 ${[...parts].join(', ')}，其中 ${miss.join(', ')} 之前没等到；${HOW}`);
  }

  /** 按 locator 量：同一个 locator（量一批时不能只等其中一个），或按选择器每一段都等到 */
  function byLocator(call, ctx, target, setMeasure, what) {
    if (ctx.waits.some((w) => w.text === target.text && !(setMeasure && w.single && !target.single))) return;
    if (target.parts && !uncovered(target.parts, ctx.waits, target.root, setMeasure && !target.single).length) return;
    say(call, `${what} 之前没等它${setMeasure ? '（量一批时只等 first() / nth() / waitForSelector 不算）' : ''}；${HOW}`);
  }

  /** .all() / $$ / $ / elementHandles：拿到的就是被量的元素，没等就拿可能一个都没有，后面的检查等于没跑 */
  function checkSet(call, m) {
    const ctx = context(call);
    if (!ctx) return;
    const callee = unparen(call.expression);
    const what = `${callee.getText(sf)}(…)`;
    if (m === '$$' || m === '$') {
      const t = literalText(call.arguments[0]);
      if (t === null) return say(call, `${m} 的选择器不是字面量，看不出拿的是哪些元素；${HOW}`);
      return bySelector(call, ctx, new Set(selectorParts(t)), m === '$$', what);
    }
    byLocator(call, ctx, describe(callee.expression, sf), true, what);
  }

  function checkMeasure(call, m, fnArg) {
    const ctx = context(call);
    if (!ctx) return;
    const callee = unparen(call.expression);
    if (m === '$eval' || m === '$$eval') {
      const t = literalText(call.arguments[0]);
      if (t === null) return say(call, `${m} 的选择器不是字面量，看不出量的是哪些元素；${HOW}`);
      return bySelector(call, ctx, new Set(selectorParts(t)), m === '$$eval', `${m}('${t}')`);
    }
    const bs = browserSelectors(fnArg);
    if (bs.bad) return say(bs.bad, `量排版的函数里 querySelector 的选择器不是字面量，看不出量的是哪些元素；${HOW}`);
    if (bs.any) return bySelector(call, ctx, bs.parts, bs.all, m);
    // evaluate 收到元素（locator / handle 上调用）：Playwright 自己会等这一个元素出现再跑，不在范围内
    if (m !== 'evaluateAll' && fnArg.parameters.length >= 1 && (call.arguments.length === 1 || fnArg.parameters.length >= 2)) return;
    // 整页（document / window，没有选择器）：没有"被量的元素"可等，不在范围内（见文件头"拦不了"）
    if (m !== 'evaluateAll') return;
    byLocator(call, ctx, describe(callee.expression, sf), true, `${callee.expression.getText(sf)}.${m}`);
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
