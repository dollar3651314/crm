#!/usr/bin/env node
// 列表回应只认最后一次请求（crm-latest-request#1；问题索引《返佣与IB》"列表回应不分先后，旧的盖掉新的"第 2 次——后台 #270、门户 #322，C165 ③ 升机器检查）。CI basic 跑：
//   node scripts/check-latest-request.mjs
// 范围：web/admin/src、web/portal/src 下的 .tsx（跳过 *.test.*、testsupport/、node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 规则：useCallback(async …) 的函数体里，await 之后调了 setXxx(…)（React 状态的 setter：set 后面紧跟大写字母），就是"请求回来写状态"的加载函数，
//   它必须用共用的"只认最后一次请求"：函数体里调了 X.begin() 或 X.join()，X 是本文件里 const X = useLatestRequest() 拿到的（写法见 web/shell/latestRequest.ts）。
//   否则报错，除非在下面的 EXEMPT 里登记了（键"文件#变量名"，值写为什么不会出现后发先至）；EXEMPT 只许删不许加（check-shrink-only.mjs 登记成 jsKeys）。
//   只数"调了 begin / join"，不核每个 set 前面有没有 if (!live()) return——那一步靠每页的"后发先至"用例和审查。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没用 hook 直接 set、自己写 useRef 序号（老写法也要换成共用的）、begin 调在别的对象上（不是 useLatestRequest 拿到的）、
//     useCallback 里 async function 写法、await 在 try 里 set 在 catch / finally 里、改名 import { useCallback as uc }。
//   拦不了（只能靠审查）：不用 useCallback 的加载函数（组件里直接 const load = async () => …、useEffect 里写 async IIFE、"加载更多"这类按钮回调）；
//     setter 不叫 setXxx（useReducer 的 dispatch、别名）；调了 begin 但不核 live()；React.useCallback 写法（只认命名导入的 useCallback）。
// 用法：node scripts/check-latest-request.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC_DIRS = ['web/admin/src', 'web/portal/src'];

/** 现存不用 hook 的加载函数：键"文件#变量名"，值写理由（只许删不许加，check-shrink-only 管） */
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

function walk(dir, out) {
  if (!existsSync(dir)) return out;
  for (const n of readdirSync(dir)) {
    if (n === 'node_modules' || n === 'testsupport') continue;
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walk(p, out);
    else if (p.endsWith('.tsx') && !n.includes('.test.')) out.push(p);
  }
  return out;
}

const isSetter = (name) => name.length > 3 && name.startsWith('set') && name[3] >= 'A' && name[3] <= 'Z';

/** 本文件 import 进来的 useCallback 的名字（含改名） */
function useCallbackNames(sf) {
  const names = new Set();
  for (const st of sf.statements) {
    if (!ts.isImportDeclaration(st) || !ts.isStringLiteral(st.moduleSpecifier) || st.moduleSpecifier.text !== 'react') continue;
    const named = st.importClause?.namedBindings;
    if (named && ts.isNamedImports(named)) for (const el of named.elements) if ((el.propertyName ?? el.name).text === 'useCallback') names.add(el.name.text);
  }
  return names;
}

/** 本文件里 const X = useLatestRequest() 的 X */
function latestNames(sf) {
  const names = new Set();
  const visit = (n) => {
    if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.initializer && ts.isCallExpression(n.initializer)
      && ts.isIdentifier(n.initializer.expression) && n.initializer.expression.text === 'useLatestRequest') names.add(n.name.text);
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return names;
}

/** 函数体：有没有 await 之后的 setXxx(…)；有没有 X.begin() / X.join()（X 在 latest 里） */
function scan(body, latest) {
  let firstAwait = Infinity;
  let setAfter = false;
  let uses = false;
  const visit = (n) => {
    if (ts.isAwaitExpression(n)) firstAwait = Math.min(firstAwait, n.getStart());
    if (ts.isCallExpression(n)) {
      const c = n.expression;
      if (ts.isIdentifier(c) && isSetter(c.text) && n.getStart() > firstAwait) setAfter = true;
      if (ts.isPropertyAccessExpression(c) && ts.isIdentifier(c.expression) && latest.has(c.expression.text)
        && (c.name.text === 'begin' || c.name.text === 'join')) uses = true;
    }
    ts.forEachChild(n, visit);
  };
  visit(body);
  return { setAfter, uses };
}

/** 一个文件的问题：[{ line, key, text }]（key = 文件#变量名，已登记豁免的不报） */
export function fileProblems(src, file = 'x.tsx', exempt = EXEMPT) {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const UC = useCallbackNames(sf);
  if (UC.size === 0) return [];
  const latest = latestNames(sf);
  const out = [];
  const visit = (n) => {
    if (ts.isCallExpression(n) && ts.isIdentifier(n.expression) && UC.has(n.expression.text) && n.arguments.length > 0) {
      const fn = n.arguments[0];
      const isAsync = (ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) && fn.modifiers?.some((m) => m.kind === ts.SyntaxKind.AsyncKeyword);
      if (isAsync) {
        const { setAfter, uses } = scan(fn.body, latest);
        if (setAfter && !uses) {
          const decl = n.parent && ts.isVariableDeclaration(n.parent) && ts.isIdentifier(n.parent.name) ? n.parent.name.text : '(匿名)';
          const key = `${file}#${decl}`;
          const line = sf.getLineAndCharacterOfPosition(n.getStart()).line + 1;
          if (!Object.prototype.hasOwnProperty.call(exempt, key))
            out.push({ line, key, text: `${decl}：useCallback(async) 里请求回来直接写状态，没用 useLatestRequest（先发的后回来会盖掉新的）——const latest = useLatestRequest(); const live = latest.begin(); 回来后 if (!live()) return` });
        }
      }
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}

export function problems(files, exempt = EXEMPT) {
  const out = [];
  for (const [f, src] of Object.entries(files)) for (const p of fileProblems(src, f, exempt)) out.push(`${f}:${p.line}：${p.text}`);
  return out;
}

/** 豁免里登记了、但仓库里已经找不到（文件没了、变量改名、已经换成 hook）的：要删掉 */
export function staleExempt(files, exempt = EXEMPT) {
  const hit = new Set();
  for (const [f, src] of Object.entries(files)) for (const p of fileProblems(src, f, {})) hit.add(p.key);
  return Object.keys(exempt).filter((k) => !hit.has(k)).map((k) => `EXEMPT 里的 ${k} 已经不需要豁免（文件 / 变量没了或已用 useLatestRequest）——删掉这一条`);
}

export function checkRepo(root = ROOT) {
  const files = {};
  for (const d of SRC_DIRS) for (const p of walk(join(root, d), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (Object.keys(files).length === 0) return ['一个 .tsx 都没读到（目录不对？）'];
  return [...problems(files), ...staleExempt(files)];
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处列表加载没有只认最后一次请求。见 scripts/check-latest-request.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('请求回来写状态的 useCallback(async) 都用了 useLatestRequest（或已登记豁免）');
}
