#!/usr/bin/env node
// 列表回应只认最后一次请求（crm-latest-request#1 起；问题索引《返佣与IB》"列表回应不分先后，旧的盖掉新的"——后台 #270、门户 #322 两次后 C165 ③ 升机器检查；
// crm-latest-request#2 第 3 次（审查 #44 🟡1/🟡3：只扫 useCallback(async)，.then 写法漏网）扩成下面的规则）。CI basic 跑：
//   node scripts/check-latest-request.mjs
// 范围：web/admin/src、web/portal/src 下的 .tsx 和 .ts（.ts 是 crm-latest-request#3 审查 #45 🟡B① 补的，以前漏了 kyc.ts、accounts.ts 这类放 hook 的文件；跳过 *.d.ts、 *.test.*、testsupport/、node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 查哪些函数（"加载函数"）：
//   ① useCallback 的函数（命名导入、改名导入、React.useCallback 都算；async 不 async 都算）；
//   ② useEffect / useLayoutEffect 的函数（含里面的 async IIFE、.then 回调、里面定义的函数）；
//   ③ 组件里具名的函数（const load = async () => … / function load() …），只要在某个 useEffect 里被按名字调用。
//   不查：依赖数组为空的 useEffect（只在挂载时跑一次）；依赖数组里只有 t、i18n、errText、setter、useLatestRequest 拿到的 useEffect
//   （每次取的是同一份数据，不会"旧筛选盖掉新筛选"）。useCallback 不管依赖是什么都查（#1 起就查，不放宽）。
// 什么算"回应回来写状态"：await 之后调 setter；.then / .catch / .finally 回调里调 setter；setter 直接当 .then / .catch 的参数（.then(setRows)）。
//   setter = useState / useReducer 解构出来的第二个名字（改名也认，如 const [rows, putRows] = useState()），以及名字是 setXxx 的。
// 规则：有"回应回来写状态"的加载函数必须
//   (a) 在函数体**顶层**、发请求之前无条件写 const live = X.begin()（翻页 X.join()，或 a ? X.join() : X.begin()），X 来自本文件 const X = useLatestRequest()；
//       写在 if / 循环 / 嵌套函数里（可能走不到）、写在请求之后、结果不放变量，都报；
//   (b) 每一处回来后的写之前核 live()：同一个函数里、最后一次 await 之后有 if (!live()) return（|| 别的条件也行），或写在 if (live()) / live() && 里；
//       setter 直接当 .then 参数的一律报（没法核）。
//   useEffect 另认一种正确写法：let live = true; … return () => { live = false }（清理时作废），回来后按这个变量判断（同样核每一处写）。
//   标志的方向按清理函数里赋的字面量判：赋 false 的，if (!live) return / if (live) 才算核过；赋 true 的（cancelled）反过来；赋别的不认（审查 #45 🟡B②）。
//   否则报错，除非在 EXEMPT 里登记（键"文件#名字"：useCallback / 具名函数用变量名，useEffect 用 effect(里面第一个接口地址，${…} 写成 *)；值写理由）；
//   EXEMPT 只许删不许加（check-shrink-only.mjs 登记成 jsKeys），过期的也报。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs，审查 #44 🟡3 的 8 种各一条）：async useCallback 里用 .then 链；不带 async 的 useCallback(() => api().then(setX))；
//     普通 const load = async（在 useEffect 里调）；useEffect 里 async IIFE；React.useCallback；setter 改名；调了 begin 但不核 live()；
//     begin / join 只写在走不到的分支。以及 #1 就有的：自己写 useRef 序号、begin 调在别的对象上、set 写在 catch / finally 里、改名 import。
//   拦不了（靠每页的"后发先至"用例和审查）：
//     - 不在 useCallback / useEffect 里、也不被 useEffect 调的函数（按钮的 onClick 直接发请求、"加载更多"回调自己发请求）——这类由用户点一次发一次，
//       按钮在途置灰是兜底，审查看；
//     - 依赖数组里只有 t 等稳定值的 useEffect（见上"不查"）：重跑只在语言切换时，取的是同一份数据；
//     - setter 经 props / context 传进来、又不叫 setXxx 的；写状态经别的自定义函数（.then(apply)，apply 里再 set）——只看得到一层；
//     - live 变量被重新赋值、if (!live()) return 之后又 await 再写（会报，但 guard 只认"最后一次 await 之后"，不认分支间的等价）；
//     - 清理标志只认"在返回的清理函数里赋了字面量 true / false"，不核这个赋值一定执行到（比如写在 if 里）；
//     以下是审查 #45 🟡B③～⑦，拦不了（靠用例和审查）：
//     - ③ useCallback 里调一个普通 helper，由 helper 去 .then(setRows)：只看本函数体，helper 里的写看不到（同"只看得到一层"）；
//     - ④ useEffect(load, [q]) 直接传函数引用、load 又不是 useCallback：只认 useEffect 里"按名字调用"，不认传引用；
//     - ⑤ 经对象调用 useEffect(() => { h.load() }, [q])：只认裸名字调用，h.load 里是什么看不到；
//     - ⑥ 依赖数组里只有 setter、筛选值从闭包里读（还得配 eslint-disable 关掉 exhaustive-deps 才写得出来）：按"只有 setter"当稳定依赖不查；
//       兜底是 eslint 的 react-hooks/exhaustive-deps，关掉它的 disable 注释审查看；
//     - ⑦ 在内层块里重新声明一个 live 遮住外面的（{ const live = () => true; if (!live()) return; … }）：按名字认，不做作用域分析。
//     - 不用 await / .then 的回应（回调、订阅、setTimeout 里的写）。
// 用法：node scripts/check-latest-request.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC_DIRS = ['web/admin/src', 'web/portal/src'];

/** 现存不用 hook 的加载函数：键"文件#名字"，值写理由（只许删不许加，check-shrink-only 管） */
export const EXEMPT = {
  'web/admin/src/pages/CustomerBlocks.tsx#load': '客户档案里的小列表，依赖只有 t，没有筛选；只在进页拉第一页、点"加载更多"接下一页（加载中按钮置灰），不会两次同时在途',
  'web/admin/src/pages/PlansPage.tsx#load': '返佣方案列表（第一个 load，依赖只有 t），没有筛选；进页拉第一页、"加载更多"加载中置灰。同文件里按方案查 IB 的那个 load 已换成 hook',
  'web/admin/src/pages/ReconDiffPage.tsx#loadBatches': '对账批次下拉的数据，依赖 t、canView，没有筛选；进页拉一次、"更多"接下一页。同文件的差异列表 load 已换成 hook',
  'web/admin/src/pages/RestoreCheckPage.tsx#load': '恢复核对页，依赖 canView、errText，没有筛选；只在进页拉一次',
  'web/admin/src/pages/RestoreOrphanCard.tsx#load': '孤儿记录卡片，依赖只有 t；只在进页拉一次',
  'web/admin/src/pages/SettingsMore.tsx#load': '设置页（不是列表），没有筛选；进页、出错后点重试、保存成功后各拉一次，重试按钮只在上一次出错回来后才出现，保存按钮提交中置灰',
  'web/admin/src/pages/SimConsolePage.tsx#run': '模拟操作台的按钮执行器（不是列表加载）：任一操作在途时所有按钮置灰（busy），同时只有一个在途',
  'web/admin/src/pages/SimMailboxPage.tsx#load': '已经只认最后一次：AbortController 取消上一次、回来后核是不是当前这一次（crm-simmail-click#1），还会真取消在途请求',
  'web/admin/src/pages/SystemParamsPage.tsx#load': '系统参数页（不是列表），没有筛选；进页、重试（只在出错后出现）、保存成功后各拉一次，保存按钮提交中置灰',
  'web/portal/src/pages/CommissionPage.tsx#load': '门户佣金页上面的汇总卡片，依赖为空，没有筛选；进页一次、提佣成功后刷新一次（提佣按钮提交中置灰）。同文件的明细 loadItems 已换成 hook',
  'web/portal/src/pages/CommissionWithdraw.tsx#load': '提佣记录卡片，依赖 errText，没有筛选；进页一次、提交 / 撤回成功后各刷新一次（按钮提交中置灰）',
  'web/portal/src/pages/IbRatesPage.tsx#load': 'IB 返佣比例页，依赖为空；进页一次，重试只在出错后出现',
  'web/portal/src/pages/InvitePage.tsx#load': '邀请页，依赖为空；进页一次，重试只在出错后出现',
  'web/portal/src/pages/MessagesPage.tsx#load': '站内信页，依赖为空；进页一次，重试只在出错后出现',
  'web/portal/src/session.tsx#refresh': '登录状态（不是列表）：进页那次 /me 回来之前 Guard / AnonOnly 只显示加载中，登录、注册表单出不来，refresh（signin） 只会在它之后',
};


const isFn = (n) => ts.isArrowFunction(n) || ts.isFunctionExpression(n) || ts.isFunctionDeclaration(n) || ts.isMethodDeclaration(n);
const isSetterName = (name) => name.length > 3 && name.startsWith('set') && name[3] >= 'A' && name[3] <= 'Z';

/** 调用的是不是 react 的某个 hook：命名导入（含改名）或默认 / 命名空间导入的 X.xxx */
function hookNames(sf) {
  // 只认从 'react' 导入的（命名导入含改名；默认导入 / 命名空间导入后 X.useCallback）
  const m = { useCallback: new Set(), useEffect: new Set(), useState: new Set() };
  const ns = new Set();
  for (const st of sf.statements) {
    if (!ts.isImportDeclaration(st) || !ts.isStringLiteral(st.moduleSpecifier) || st.moduleSpecifier.text !== 'react') continue;
    const c = st.importClause;
    if (c?.name) ns.add(c.name.text);
    const nb = c?.namedBindings;
    if (nb && ts.isNamespaceImport(nb)) ns.add(nb.name.text);
    if (nb && ts.isNamedImports(nb)) for (const el of nb.elements) {
      const orig = (el.propertyName ?? el.name).text;
      if (orig === 'useCallback') m.useCallback.add(el.name.text);
      if (orig === 'useEffect' || orig === 'useLayoutEffect') m.useEffect.add(el.name.text);
      if (orig === 'useState' || orig === 'useReducer') m.useState.add(el.name.text);
    }
  }
  const is = (call, kind) => {
    const e = call.expression;
    if (ts.isIdentifier(e)) return m[kind].has(e.text);
    if (ts.isPropertyAccessExpression(e) && ts.isIdentifier(e.expression) && ns.has(e.expression.text)) {
      const p = e.name.text;
      return kind === 'useCallback' ? p === 'useCallback' : kind === 'useEffect' ? p === 'useEffect' || p === 'useLayoutEffect' : p === 'useState' || p === 'useReducer';
    }
    return false;
  };
  return is;
}

const unwrapCond = (e) => {
  while (e && (ts.isParenthesizedExpression(e) || ts.isAsExpression(e) || ts.isNonNullExpression(e))) e = e.expression;
  return e;
};

function analyze(src, file) {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, file.endsWith('.ts') ? ts.ScriptKind.TS : ts.ScriptKind.TSX);
  const isHook = hookNames(sf);
  const setters = new Set();
  const latest = new Set();
  const topFns = new Map(); // 组件里具名函数：名字 → 函数节点（const x = () => / function x）
  const visit = (n) => {
    if (ts.isVariableDeclaration(n) && n.initializer) {
      const init = unwrapCond(n.initializer);
      if (ts.isArrayBindingPattern(n.name) && ts.isCallExpression(init) && isHook(init, 'useState')) {
        const el = n.name.elements[1];
        if (el && ts.isBindingElement(el) && ts.isIdentifier(el.name)) setters.add(el.name.text);
      }
      if (ts.isIdentifier(n.name) && ts.isCallExpression(init) && ts.isIdentifier(init.expression) && init.expression.text === 'useLatestRequest') latest.add(n.name.text);
      if (ts.isIdentifier(n.name) && isFn(init)) topFns.set(n.name.text, init);
    }
    if (ts.isFunctionDeclaration(n) && n.name) topFns.set(n.name.text, n);
    ts.forEachChild(n, visit);
  };
  visit(sf);
  const isSetter = (id) => ts.isIdentifier(id) && (setters.has(id.text) || isSetterName(id.text));
  const isLatestCall = (e) => {
    e = unwrapCond(e);
    if (!e) return false;
    if (ts.isConditionalExpression(e)) return isLatestCall(e.whenTrue) && isLatestCall(e.whenFalse);
    return ts.isCallExpression(e) && ts.isPropertyAccessExpression(e.expression) && ts.isIdentifier(e.expression.expression)
      && latest.has(e.expression.expression.text) && (e.expression.name.text === 'begin' || e.expression.name.text === 'join');
  };

  // 候选：useCallback 的函数、useEffect 的函数、在 useEffect 里按名字调用的组件内函数
  const cands = []; // { fn, name, kind }
  const effectCalls = new Set();
  const v2 = (n) => {
    if (ts.isCallExpression(n) && n.arguments.length > 0 && isFn(n.arguments[0])) {
      if (isHook(n, 'useCallback')) {
        const name = n.parent && ts.isVariableDeclaration(n.parent) && ts.isIdentifier(n.parent.name) ? n.parent.name.text : '(匿名)';
        cands.push({ fn: n.arguments[0], name, kind: 'useCallback', call: n });
      } else if (isHook(n, 'useEffect')) {
        const fn = n.arguments[0];
        const deps = n.arguments[1];
        // 依赖为空的 useEffect 只在挂载时跑一次，不会连着发两次（严格模式的重挂两次请求一样）——不查
        if (deps && ts.isArrayLiteralExpression(deps) && deps.elements.length === 0) { ts.forEachChild(n, v2); return; }
        cands.push({ fn, name: null, kind: 'useEffect', call: n });
        const v3 = (m) => { if (ts.isCallExpression(m) && ts.isIdentifier(m.expression)) effectCalls.add(m.expression.text); ts.forEachChild(m, v3); };
        v3(fn.body);
      }
    }
    ts.forEachChild(n, v2);
  };
  v2(sf);
  // useEffect 的依赖数组里只有"不随筛选变"的东西（t、i18n、errText、setter、useLatestRequest 拿到的）：每次取的是同一份数据——不查。
  //   useCallback 不放过（它可能被"操作后刷新"反复调；#1 起就查，不放宽）
  const STABLE = new Set(['t', 'i18n', 'errText']);
  const stableDeps = (call) => {
    const deps = call.arguments[1];
    if (!deps || !ts.isArrayLiteralExpression(deps)) return false;
    return deps.elements.every((e) => ts.isIdentifier(e) && (STABLE.has(e.text) || setters.has(e.text) || latest.has(e.text)));
  };
  for (const c of cands) if (c.kind === 'useEffect' && stableDeps(c.call)) c.skip = true;
  const cbFns = new Set(cands.map((c) => c.fn));
  for (const name of effectCalls) {
    const fn = topFns.get(name);
    const insideCand = (x) => { for (let p = x.parent; p; p = p.parent) if (cbFns.has(p)) return true; return false; };
    if (fn && !cbFns.has(fn) && !insideCand(fn) && !(fn.parent && ts.isCallExpression(fn.parent))) cands.push({ fn, name, kind: 'function' });
  }
  // useEffect 的名字：它里面调的第一个具名函数，没有就"第 N 个 useEffect"（按文件里出现顺序）
  // useEffect 没有变量名：用它里面第一个接口地址当名字（模板里的 ${…} 写成 *），如 effect(/api/admin/rebate/plans/*)；没有接口地址就"effect#第几个"
  const apiOf = (fn) => {
    let hit = null;
    const va = (m) => {
      if (hit) return;
      if (ts.isStringLiteral(m) || ts.isNoSubstitutionTemplateLiteral(m)) { if (m.text.startsWith('/api/')) hit = m.text; }
      else if (ts.isTemplateExpression(m)) {
        const txt = m.head.text + m.templateSpans.map((sp) => '*' + sp.literal.text).join('');
        if (txt.startsWith('/api/')) hit = txt;
      }
      ts.forEachChild(m, va);
    };
    va(fn);
    return hit;
  };
  let ei = 0;
  for (const c of cands) if (c.kind === 'useEffect') { ei += 1; const a = apiOf(c.fn); c.name = a ? `effect(${a})` : `effect#${ei}`; }

  const nearestFn = (n) => { let p = n.parent; while (p && !isFn(p)) p = p.parent; return p; };
  const isThenCb = (fn) => {
    const p = fn.parent;
    return p && ts.isCallExpression(p) && ts.isPropertyAccessExpression(p.expression) && ['then', 'catch', 'finally'].includes(p.expression.name.text) && p.arguments.includes(fn);
  };
  const out = [];
  for (const c of cands) {
    if (c.skip) continue;
    // 找"回应回来以后写状态"：await 之后的 setter 调用、.then/.catch/.finally 回调里的 setter 调用、setter 直接当 .then 的参数
    const writes = []; // { node, how }
    const awaitsIn = new Map(); // 函数节点 → await 位置列表
    const walk = (n) => {
      if (ts.isAwaitExpression(n)) { const f = nearestFn(n); if (!awaitsIn.has(f)) awaitsIn.set(f, []); awaitsIn.get(f).push(n.getEnd()); }
      if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && ['then', 'catch', 'finally'].includes(n.expression.name.text))
        for (const a of n.arguments) if (isSetter(a)) writes.push({ node: a, how: 'direct' });
      ts.forEachChild(n, walk);
    };
    walk(c.fn);
    const walkSet = (n) => {
      if (ts.isCallExpression(n) && isSetter(n.expression)) {
        const f = nearestFn(n);
        const aw = (awaitsIn.get(f) ?? []).filter((p) => p <= n.getStart());
        let inThen = false;
        for (let g = f; g && g !== c.fn.parent; g = nearestFn(g)) { if (isThenCb(g)) { inThen = true; break; } if (g === c.fn) break; }
        if (aw.length || inThen) writes.push({ node: n, how: aw.length ? 'await' : 'then', lastAwait: aw.length ? Math.max(...aw) : -1, fn: f });
      }
      ts.forEachChild(n, walkSet);
    };
    walkSet(c.fn);
    if (writes.length === 0) continue;
    const line = sf.getLineAndCharacterOfPosition(c.fn.getStart()).line + 1;
    const key = `${file}#${c.name}`;
    const problems = [];
    // 1) 必须在函数体顶层、第一次请求之前无条件调 X.begin() / X.join()，结果放进一个变量
    const body = c.fn.body;
    const liveNames = new Set();
    let beginAt = -1;
    if (body && ts.isBlock(body)) for (const st of body.statements) {
      if (ts.isVariableStatement(st)) for (const d of st.declarationList.declarations)
        if (ts.isIdentifier(d.name) && d.initializer && isLatestCall(d.initializer)) { liveNames.add(d.name.text); if (beginAt < 0) beginAt = st.getStart(); }
    }
    // useEffect 的另一种正确写法：let live = true; … return () => { live = false }（清理时作废），回来后按这个变量判断
    // flags：名字 → true（清理时赋 false，变量为真 = 还是当前这次）/ false（清理时赋 true，变量为真 = 已作废，如 cancelled）
    const flagMap = new Map();
    if (c.kind === 'useEffect' && body && ts.isBlock(body)) {
      const lets = new Set();
      for (const st of body.statements) if (ts.isVariableStatement(st) && (st.declarationList.flags & ts.NodeFlags.Let))
        for (const d of st.declarationList.declarations) if (ts.isIdentifier(d.name)) lets.add(d.name.text);
      for (const st of body.statements) if (ts.isReturnStatement(st) && st.expression && isFn(st.expression)) {
        const va = (m) => {
          if (ts.isBinaryExpression(m) && m.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(m.left) && lets.has(m.left.text)) {
            // 只认赋字面量 false / true（crm-latest-request#3 审查 #45 🟡B②：方向要对）
            if (m.right.kind === ts.SyntaxKind.FalseKeyword) flagMap.set(m.left.text, true);
            else if (m.right.kind === ts.SyntaxKind.TrueKeyword) flagMap.set(m.left.text, false);
          }
          ts.forEachChild(m, va);
        };
        va(st.expression);
      }
    }
    const flags = new Set(flagMap.keys());
    // 函数体任何位置出现的 begin/join（含走不到的分支）
    let anyBegin = false;
    const vb = (n) => { if (ts.isCallExpression(n) && isLatestCall(n)) anyBegin = true; ts.forEachChild(n, vb); };
    vb(c.fn);
    const firstAsync = Math.min(...writes.map((w) => w.node.getStart()), ...[...awaitsIn.values()].flat().map((x) => x - 1));
    if (liveNames.size === 0 && flags.size === 0) problems.push(anyBegin
      ? '调了 begin()/join() 但不在函数体顶层（写在 if / 循环 / 嵌套函数里，可能走不到），或结果没放进变量'
      : '回应回来写状态，没用 useLatestRequest（先发的后回来会盖掉新的）');
    else if (beginAt > firstAsync) problems.push('begin()/join() 写在请求之后，要放在发请求之前');
    // 2) 每处回来后的写都要先核 live()
    // 方向（审查 #45 🟡B②）：live 型标志（清理赋 false）"是当前"= live、"不是当前"= !live；cancelled 型（清理赋 true）反过来。
    // 以前两个方向都放行，if (live) return; setRows(x) 也能过
    const flagIs = (e, alive) => { e = unwrapCond(e); return !!e && ts.isIdentifier(e) && flagMap.has(e.text) && flagMap.get(e.text) === alive; };
    const isLiveCall = (e) => {
      e = unwrapCond(e);
      if (!e) return false;
      if (ts.isCallExpression(e) && ts.isIdentifier(e.expression) && liveNames.has(e.expression.text)) return true;
      if (flagIs(e, true)) return true;
      return ts.isPrefixUnaryExpression(e) && e.operator === ts.SyntaxKind.ExclamationToken && flagIs(e.operand, false);
    };
    const isNotLive = (e) => {
      e = unwrapCond(e);
      if (!e) return false;
      if (ts.isPrefixUnaryExpression(e) && e.operator === ts.SyntaxKind.ExclamationToken && isLiveCall(e.operand)) return true;
      if (flagIs(e, false)) return true;
      // if (!live() || 别的条件) return：只要有一边是"不是最新"就会 return
      return ts.isBinaryExpression(e) && e.operatorToken.kind === ts.SyntaxKind.BarBarToken && (isNotLive(e.left) || isNotLive(e.right));
    };
    if (liveNames.size || flags.size) for (const w of writes) {
      if (w.how === 'direct') { problems.push(`第 ${sf.getLineAndCharacterOfPosition(w.node.getStart()).line + 1} 行：setter 直接当 .then/.catch 的参数，回来不核 live()`); continue; }
      let ok = false;
      // 在 if (live()) 里、live() && 里
      for (let p = w.node.parent, ch = w.node; p && p !== w.fn; ch = p, p = p.parent) {
        if (ts.isIfStatement(p) && p.thenStatement === ch && isLiveCall(p.expression)) { ok = true; break; }
        if (ts.isBinaryExpression(p) && p.operatorToken.kind === ts.SyntaxKind.AmpersandAmpersandToken && p.right === ch && isLiveCall(p.left)) { ok = true; break; }
      }
      // 同一个函数里、最后一次 await 之后、这次写之前有 if (!live()) return
      if (!ok) {
        const from = w.how === 'await' ? w.lastAwait : w.fn.getStart();
        const vg = (n) => {
          if (ok || (n !== w.fn && isFn(n))) return;
          if (ts.isIfStatement(n) && isNotLive(n.expression) && n.getStart() >= from && n.getEnd() <= w.node.getStart()) {
            const t = n.thenStatement;
            const ret = ts.isReturnStatement(t) || (ts.isBlock(t) && t.statements.some((s) => ts.isReturnStatement(s)));
            if (ret) {
              // guard 必须和这次写在同一条"路径"上：guard 所在块是这次写的祖先
              let a = w.node; while (a && a !== n.parent) a = a.parent;
              if (a) ok = true;
            }
          }
          ts.forEachChild(n, vg);
        };
        vg(w.fn);
      }
      if (!ok) problems.push(`第 ${sf.getLineAndCharacterOfPosition(w.node.getStart()).line + 1} 行：回应回来写状态前没核 live()（if (!live()) return 或 if (live())）`);
    }
    if (problems.length) out.push({ line, key, name: c.name, kind: c.kind, problems });
  }
  return out;
}

function walk(dir, out) {
  if (!existsSync(dir)) return out;
  for (const n of readdirSync(dir)) {
    if (n === 'node_modules' || n === 'testsupport') continue;
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walk(p, out);
    else if ((p.endsWith('.tsx') || (p.endsWith('.ts') && !p.endsWith('.d.ts'))) && !n.includes('.test.')) out.push(p);
  }
  return out;
}

/** 一个文件的问题：[{ line, key, text }]（key = 文件#名字，已登记豁免的不报） */
export function fileProblems(src, file = 'x.tsx', exempt = EXEMPT) {
  const out = [];
  for (const r of analyze(src, file)) {
    if (Object.prototype.hasOwnProperty.call(exempt, r.key)) continue;
    out.push({ line: r.line, key: r.key, text: `${r.name}（${r.kind}）：${r.problems.join('；')}——写法：const latest = useLatestRequest(); const live = latest.begin(); 回来后 if (!live()) return（见 web/shell/latestRequest.ts）` });
  }
  return out;
}

export function problems(files, exempt = EXEMPT) {
  const out = [];
  for (const [f, src] of Object.entries(files)) for (const p of fileProblems(src, f, exempt)) out.push(`${f}:${p.line}：${p.text}`);
  return out;
}

/** 豁免里登记了、但仓库里已经找不到（文件没了、名字改了、已经换成 hook、已经不在检查范围）的：要删掉 */
export function staleExempt(files, exempt = EXEMPT) {
  const hit = new Set();
  for (const [f, src] of Object.entries(files)) for (const p of fileProblems(src, f, {})) hit.add(p.key);
  return Object.keys(exempt).filter((k) => !hit.has(k)).map((k) => `EXEMPT 里的 ${k} 已经不需要豁免（文件 / 名字没了或已用 useLatestRequest）——删掉这一条`);
}

export function checkRepo(root = ROOT) {
  const files = {};
  for (const d of SRC_DIRS) for (const p of walk(join(root, d), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (Object.keys(files).length === 0) return ['一个 .tsx / .ts 都没读到（目录不对？）'];
  return [...problems(files), ...staleExempt(files)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处加载没有只认最后一次请求。见 scripts/check-latest-request.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('回应回来写状态的加载函数都只认最后一次请求（useLatestRequest / 清理时作废，或已登记豁免）');
}
