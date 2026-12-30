#!/usr/bin/env node
// 页头、二级菜单只能经公共组件（crm-sticky-tabs#1；C165 ③：《二级菜单滚动时没留在顶部》第 2 次——产品做法 02 界面设计原则第 5 条早就写了
//   "二级菜单滚动时留在顶部"，后台"佣金与日结"等页还是跟着内容滚走，Amos 2026-12-30 指出。升成机器检查）。CI basic 跑：
//   node scripts/check-page-head.mjs
// 范围：web/admin/src、web/portal/src 下的 .tsx（跳过 *.test.*、testsupport/、node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 规则（固定样式在 components/PageHead.tsx + styles/shell.css 的 .page-head / .sub-nav，页面不自己写）：
//   ① 页面标题 <h1> 外面（同一段 JSX 里）要有一层 PageHead（从本项目的 components/PageHead 引进来的那个名字；PageHead 里面再套 div 排版可以）；
//   ② antd 的 Tabs（按 import 认，改名 import { Tabs as X } 也算）必须带 renderTabBar={subNavTabBar}（subNavTabBar 同样从 components/PageHead 引）；
//   ③ antd 的 Segmented、写了 role="tablist" 的元素，外面必须有一层 SubNav（同上）。
//   不是页面级二级菜单的（表单里的选项、弹窗 / 卡片里的小标签、登录这类没有顶栏的页面）登记进下面 ALLOW：文件 → { h1 | Tabs | Segmented | tablist: 理由 }，
//   理由至少 10 个字；登记了但文件里已经没有这种写法（或已经合规）的也报（名单只留真例外）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：h1 直接放在页面里、包在别的元素里（不是 PageHead）、PageHead 是自己文件里另定义的同名组件、h1 写在 PageHead 的属性里传出去的另一个组件；Tabs 没写 renderTabBar、
//     renderTabBar 写成别的函数、antd 的 Tabs 改名引进来；Segmented / tablist 没包 SubNav、SubNav 是自己定义的；ALLOW 理由太短、登记了用不上。
//   拦不了（只能靠审查）：React.createElement('h1') 或 <Heading level={1}> 这类不写 h1 标签的标题；不用 antd、也不写 role="tablist" 的自制标签条；
//     动态组件（const T = cond ? Tabs : X; <T/>）；PageHead / SubNav 组件本身的样式被改掉（e2e "页头和二级菜单贴顶"管）；ALLOW 的理由写得不实。
// 用法：node scripts/check-page-head.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC_DIRS = ['web/admin/src', 'web/portal/src'];
export const REASON_MIN = 10;

/** 不是页面级页头 / 二级菜单的例外：文件 → 种类 → 理由 */
export const ALLOW = {
  'web/admin/src/pages/LoginPage.tsx': { h1: '登录页没有顶栏和侧栏（不在 AppLayout 里），标题在居中的登录卡片里，不需要固定' },
  'web/admin/src/pages/InvitePage.tsx': { h1: '员工接受邀请、设密码的页面，没登录、没有顶栏，标题在居中的卡片里' },
  'web/portal/src/pages/LoginPage.tsx': { h1: '门户登录页，标题在居中的登录卡片（.auth-card）里，表单很短不会滚' },
  'web/portal/src/pages/RegisterPage.tsx': { h1: '门户注册页，标题在居中的卡片（.auth-card）里，没登录、只有顶栏没有页内导航' },
  'web/portal/src/pages/ForgotPage.tsx': { h1: '门户找回密码页，标题在居中的卡片（.auth-card）里，表单很短不会滚' },
  'web/portal/src/pages/DepositPage.tsx': { Segmented: '入金表单里选链（TRC20 / ERC20）的选项，是表单输入不是页面二级菜单' },
  'web/portal/src/pages/TransferPage.tsx': { Segmented: '转账表单里选方向（钱包转 MT5 / MT5 转钱包）的选项，是表单输入不是页面二级菜单' },
  'web/admin/src/pages/examples/ListExamplePage.tsx': { Segmented: '列表组件示例页里的状态筛选，属于筛选区的输入，不切换页面内容分区' },
  'web/admin/src/pages/TemplatePage.tsx': { tablist: '模板编辑表单里切中文 / 英文正文的小标签，在编辑卡片里，页面级二级菜单（SettingsTabs）已经包了 SubNav' },
};
const KINDS = ['h1', 'Tabs', 'Segmented', 'tablist'];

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

/** 从 xxx/components/PageHead（或同目录 ./PageHead）引进来的名字：导出名 → 本地名 */
function imports(sf) {
  const ours = {};
  const antd = {};
  for (const st of sf.statements) {
    if (!ts.isImportDeclaration(st) || !ts.isStringLiteral(st.moduleSpecifier)) continue;
    const from = st.moduleSpecifier.text;
    const named = st.importClause?.namedBindings;
    if (!named || !ts.isNamedImports(named)) continue;
    const isOurs = from === './PageHead' || from.endsWith('/components/PageHead');
    for (const el of named.elements) {
      const orig = (el.propertyName ?? el.name).text;
      if (isOurs) ours[orig] = el.name.text;
      if (from === 'antd') antd[orig] = el.name.text;
    }
  }
  return { ours, antd };
}

function tagName(node) {
  const t = ts.isJsxElement(node) ? node.openingElement.tagName : node.tagName;
  return t.getText();
}

function attr(node, name) {
  const attrs = (ts.isJsxElement(node) ? node.openingElement : node).attributes.properties;
  return attrs.find((a) => ts.isJsxAttribute(a) && a.name.getText() === name);
}

/** 外面最近的一层 JSX 元素：片段 <></> 不算一层；写在某个元素的属性里（<PageHead x={<h1/>}>）不算在它里面；跨过函数边界就停（别处渲染的不算） */
function parentElement(node) {
  let prev = node;
  for (let p = node.parent; p; prev = p, p = p.parent) {
    if (ts.isFunctionLike(p)) return null;
    if (ts.isJsxElement(p) && p !== node && prev !== p.openingElement) return p;
  }
  return null;
}
function hasAncestor(node, name) {
  for (let p = parentElement(node); p; p = parentElement(p)) if (tagName(p) === name) return true;
  return false;
}

/** 一个文件的问题：[{ kind, line, text }] */
export function fileProblems(src, file = 'x.tsx') {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const { ours, antd } = imports(sf);
  const out = [];
  const line = (n) => sf.getLineAndCharacterOfPosition(n.getStart()).line + 1;
  const visit = (n) => {
    if (ts.isJsxElement(n) || ts.isJsxSelfClosingElement(n)) {
      const name = tagName(n);
      if (name === 'h1') {
        if (!(ours.PageHead && hasAncestor(n, ours.PageHead))) out.push({ kind: 'h1', line: line(n), text: '<h1> 要放在 PageHead 里（components/PageHead）' });
      }
      if (antd.Tabs && name === antd.Tabs) {
        const a = attr(n, 'renderTabBar');
        const v = a?.initializer && ts.isJsxExpression(a.initializer) ? a.initializer.expression : null;
        if (!ours.subNavTabBar || !v || !ts.isIdentifier(v) || v.text !== ours.subNavTabBar)
          out.push({ kind: 'Tabs', line: line(n), text: 'antd Tabs 当页面二级菜单要写 renderTabBar={subNavTabBar}（components/PageHead）' });
      }
      if (antd.Segmented && name === antd.Segmented && !(ours.SubNav && hasAncestor(n, ours.SubNav)))
        out.push({ kind: 'Segmented', line: line(n), text: 'antd Segmented 当页面二级菜单要包在 SubNav 里（components/PageHead）' });
      const role = attr(n, 'role');
      if (role?.initializer && ts.isStringLiteral(role.initializer) && role.initializer.text === 'tablist' && !(ours.SubNav && hasAncestor(n, ours.SubNav)))
        out.push({ kind: 'tablist', line: line(n), text: 'role="tablist" 的标签条要包在 SubNav 里（components/PageHead）' });
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return out;
}

/** files：{ 相对路径: 源码 }；allow：同 ALLOW */
export function problems(files, allow = ALLOW) {
  const out = [];
  for (const [f, rules] of Object.entries(allow)) {
    for (const [k, why] of Object.entries(rules)) {
      if (!KINDS.includes(k)) out.push(`${f}：ALLOW 里的种类 ${k} 不认识（只有 ${KINDS.join(' / ')}）`);
      if ([...String(why)].length < REASON_MIN) out.push(`${f}：ALLOW 的 ${k} 理由至少 ${REASON_MIN} 个字`);
    }
    if (!(f in files)) out.push(`${f}：登记在 ALLOW 里，但文件不在（删掉这一行）`);
  }
  for (const [f, src] of Object.entries(files)) {
    const ps = fileProblems(src, f);
    const allowed = allow[f] ?? {};
    for (const p of ps) if (!(p.kind in allowed)) out.push(`${f}:${p.line}：${p.text}`);
    for (const k of Object.keys(allowed)) if (!ps.some((p) => p.kind === k)) out.push(`${f}：ALLOW 登记了 ${k}，但文件里已经没有不合规的 ${k}（删掉这一条）`);
  }
  return out;
}

export function checkRepo(root = ROOT) {
  const files = {};
  for (const d of SRC_DIRS) for (const p of walk(join(root, d), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (Object.keys(files).length === 0) return ['一个 .tsx 都没读到（目录不对？）'];
  return problems(files);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处页头 / 二级菜单没走公共组件（web/*/src/components/PageHead.tsx）。见 scripts/check-page-head.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('页头、二级菜单都走公共组件');
}
