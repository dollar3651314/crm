#!/usr/bin/env node
// e2e 按文字找元素必须精确匹配（C165 ③：Playwright 默认按子串匹配，同一类问题第 3 次——
//   ① 第 1 批 D1、② 第 1 批 D3a：`getByRole('link', { name })` 子串匹配点到了别人；
//   ③ 2026-12-11 审批挂起用例：`box.getByText('入金冲正')` 匹配到测试用区说明文字"（风控限制、入金冲正……）"，等待立刻通过，接口还没提交就查库，CI 偶发"期望 2 实际 1"。
//   前两次升成了做法"按名字找元素尽量 exact: true"，第 3 次改成这个机器检查）。CI basic 跑。
// 用 TypeScript 编译器 API 解析（typescript 钉在 scripts/package.json；PR #21 审查 🟡1：第一版手写词法扫描能被注释、嵌套对象、{}/2 之类骗过）。
//
// 扫哪些文件（PR #21 第 2 轮复审 🟡2：跟着被检工具自己的收文件规则走，不能比它窄）：
//   e2e/ 下全部 + 每个 e2e/playwright*.config.ts 里 testDir 指到的目录；后缀 .ts .tsx .mts .cts .js .jsx .mjs .cjs 都收
//   （Playwright 默认 testMatch 是 **/*.@(spec|test).?(c|m)[jt]s?(x)，被 import 的辅助文件后缀也一样）；点目录照扫，只跳 node_modules。
//   testDir 从配置里用解析器读（defineConfig({ testDir: '…' }) 的字符串字面量）；读不出来（变量、拼接）就报错，不静默缩小范围。
//   按后缀选 ScriptKind（tsx → TSX、jsx → JSX、js / mjs / cjs → JS、其余 TS）；解析出错（parseDiagnostics 非空）直接报"解析不了"，不按容错树查。
//
// 规则：调用的属性名是 getByText / getByPlaceholder / getByAltText / getByTitle 时（含 x['getByText']、x[('getByText')] 写法），必须满足其一：
//   ① 第一个参数本身是正则字面量（/…/；以正则开头的表达式如 /a/.source ? x : y 不算）；
//   ② 第二个参数本身是对象字面量，**没有展开**（...o 在任何位置都报——后面的展开能把 exact 改回 false），
//      名字是 exact 的属性**只有一个**（重复键后一个生效），且它就是 exact: true（值是 true 这个字面量）；
//      计算键（[k]: …）看不出名字，也报；嵌套对象、第三个参数、函数调用、模板字符串里的都不算。第二个参数是变量也报（宁可多报）。
//   这几个名字不当被调用者出现（const g = page.getByText、const { getByText } = page、const { ['getByText']: g } = page、
//   ({ getByText: g } = page)、page.getByText.bind(…)）一律报，免得借别名躲开。
//   这四个方法 Playwright 默认都按子串匹配；getByRole / getByLabel 不在里面（见下面"拦不了"）。
//
// 否定断言（expect(…).not.toBeVisible()、toHaveCount(0)）：要的是"子串也不许出现"，精确匹配反而变弱
//   （"风控限制出金（已解除）"也能让 exact 版通过）。这类写正则（/风控限制出金/），规则 ① 照样放行；
//   检查不区分肯定、否定——否定断言里写 exact: true 它也放行，这一条只能靠审查（项目索引问题索引"否定断言不要跟着改精确匹配"）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没写 exact、exact: false、exact 写在注释 / 字符串 / 嵌套对象 / 第三个参数 / 函数调用 / 模板字符串里、
//     对象里有展开、exact 重复、计算键、第二个参数是变量、首参以注释开头的非正则、以正则开头的表达式、{}/2 这类词法歧义、
//     取成员当别名、解构（含计算键、赋值解构）、方括号取成员（含括号包住的字符串）、模板字符串 ${…} 里的调用、
//     .js / .tsx / .mts / 点目录里的文件、解析不了的文件。
//   拦不了（只能靠审查）：getByRole 的 name（2026-12-11 数：e2e 里 getByRole 带 name 的 115 处，其中 84 处 name 是字符串、会子串匹配，带 exact 的 4 处；没一起改，记在项目索引第 9 节待办）、getByLabel、
//     filter({ hasText })、toContainText 的子串匹配；正则写得太宽（/入金冲正/ 一样是子串）；否定断言里写了 exact: true；
//     locator('text=…')、:has-text(…) 之类选择器；动态拼出来的成员名（page['get' + 'ByText']、page[k]）；
//     e2e 之外、配置之外另起的 Playwright 配置（命令行 --config 指到别处）。
//
// **第二条规则：弹窗不许直接 getByRole('dialog') 再操作或量坐标**（C165 ③：同类第 2 次——PR #21 approvals.spec 弹窗动画中点击落空、
//   PR #43 staff-roles-layout.spec 动画中量坐标"计数压到勾选框"；已升做法"点 Modal 里的按钮前用 shownDialog"还犯，第 2 次改成机器检查）：
//   getByRole 的第一个参数是 'dialog' / 'alertdialog'（含 x['getByRole']、模板字符串、括号）→ 报"用 e2e/support/fixtures.ts 的 shownDialog(页面)"，
//   只有两种放行：① e2e/support/fixtures.ts 里 shownDialog 函数自己；② 断言弹窗**不在**：getByRole('dialog') 直接是 expect(…) 的参数，
//   后面紧跟 .toBeHidden() / .toHaveCount(0) / .not.toBeVisible() / .not.toBeAttached()（关弹窗后等它消失，不点、不量）。
//   getByRole 的第一个参数不是字面量（变量、拼接、带 ${…} 的模板）也报（看不出是不是 dialog）；getByRole 不直接调用（取成员当别名、解构、bind）也报；
//   locator(…) / frameLocator(…) 的字面量参数里含 dialog 也报；**任何**字符串字面量（含模板字面量的静态部分）只要含 ant-modal 或 role=dialog / role=alertdialog
//   就报（PR #45 审查 🟡：const SEL = '.ant-modal' 再 locator(SEL)、waitForSelector、page.click('.ant-modal button')、page.$('[role=dialog]')），
//   只放行 shownDialog 函数自己和"断言弹窗不在"（expect(page.locator('.ant-modal')).toBeHidden() 之类）。
//   拦不了（只能靠审查）：shownDialog 拿到弹窗后又自己 locator('..') 往上找；getByTestId 指到弹窗外壳上的 data-testid；
//     getByLabel / getByText 找弹窗标题再往上走；动态拼出来的成员名（page['getBy' + 'Role']）；Drawer 之类不是 Modal 的弹层（shownDialog 等不到它们的动画）。
//
// **第三条规则：antd Select 下拉不许直接拿来点选项或量坐标**（C165 ③：antd 弹出层动画中操作同类第 3 次——前两次是 Modal（上面第二条），
//   2026-12-22 #153 合并后 staging e2e 红：list-range-all-layout L19 IB 列表 390 宽 en"时间下拉左边出界 -4"。下拉打开动画里点选项，Playwright 判"不稳定"重试，
//   第 3 次重试用 inline: 'start' 滚动对齐，整页能横滑时被横着滚 16 像素，之后量的坐标全偏；本机 30 次 3 次）：
//   **任何**字符串字面量（含模板字面量的静态部分）含 ant-select-dropdown 或 ant-select-item（选项、选项分组）→ 报"用 shownSelectDropdown(页面) / dropdownOption(下拉, 文字)"；
//   只放行 ① e2e/support/fixtures.ts 里 shownSelectDropdown、dropdownOption 两个函数自己；② 断言下拉不在（expect(page.locator('.ant-select-dropdown')).toBeHidden() 之类，同第二条）。
//   正则字面量不算（toHaveClass(/ant-select-item-option-disabled/) 是查类名，不拿元素）。
//   拦不了（只能靠审查）：getByRole('option') / getByRole('listbox')（antd 的这两个是读屏用的隐藏列表，点不到，现在仓库里没有）、getByTitle 直接在 page 上找选项文字、
//     动态拼出来的类名（'ant-select-' + 'dropdown'）、Cascader / TreeSelect / DatePicker 等别的弹出层（类名不同，shownSelectDropdown 也等不到它们的动画）。
//
// **第四条规则：点 Select 下拉的选项必须经 chooseOption**（crm-e2e#1：选完下拉紧接着填下一个框，字丢了，同类第 2 次——
//   第 1 次 crm-e2e-sendcode#1 注册页选完国家"邮箱没填进去"（当时没查到根因，只加了"填完断言值"），第 2 次 portal-kyc-ui 选完国籍"居住地址"空了（#178、#356）。
//   根因：rc-select 在下拉里按下鼠标时登记 0 毫秒定时器把焦点拉回选择框，CI 上它能排到下一步 fill 的聚焦和输入之间）：
//   .click() / .dblclick() / .tap() / .dispatchEvent() 的对象表达式里调用了 dropdownOption(…) / shownSelectDropdown(…)，
//   或用到了初始化表达式里调用过它们的变量（const opt = …，一层层别名都算；同名变量不分作用域，宁可多报）→ 报"改用 chooseOption(选项)"；
//   没有放行名单：chooseOption 里点的是函数参数，本来就不在检查范围。取成员不调用（const c = opt.click）也报。
//   拦不了（只能靠审查）：不经这两个函数拿的选项（page.getByTitle('财务', { exact: true }) 直接在页面上找，现在 3 处已手工改成 chooseOption）、
//     用 page.mouse 按坐标点选项（先 boundingBox 再 page.mouse.click(x, y)，对象里没有选项；#359 审查 crm-review#97 🟢2）、
//     键盘选（press('Enter')，不走鼠标、没有这个定时器，不算问题）、经函数参数传进来的选项、别的文件里造好再 import 的变量。
// 用法：node scripts/check-e2e-text.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const NAMES = new Set(['getByText', 'getByPlaceholder', 'getByAltText', 'getByTitle']);
export const EXTS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'];

function scriptKind(name) {
  if (name.endsWith('.tsx')) return ts.ScriptKind.TSX;
  if (name.endsWith('.jsx')) return ts.ScriptKind.JSX;
  if (name.endsWith('.js') || name.endsWith('.mjs') || name.endsWith('.cjs')) return ts.ScriptKind.JS;
  return ts.ScriptKind.TS;
}

function parse(name, src) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, scriptKind(name));
  const diags = sf.parseDiagnostics ?? [];
  return { sf, error: diags.length ? ts.flattenDiagnosticMessageText(diags[0].messageText, ' ') : null };
}

/** 去掉括号：('getByText') → 'getByText' */
function unparen(n) {
  while (n && ts.isParenthesizedExpression(n)) n = n.expression;
  return n;
}

/** 字面量字符串的值（'x'、`x`、('x')），别的 → null */
function literalText(n) {
  n = unparen(n);
  return n && (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) ? n.text : null;
}

/** 属性 / 解构的键名：标识符、字符串、计算键里的字面量；看不出来 → null */
function keyText(k) {
  if (!k) return null;
  if (ts.isIdentifier(k) || ts.isStringLiteral(k) || ts.isNumericLiteral(k) || ts.isPrivateIdentifier(k)) return k.text;
  if (ts.isComputedPropertyName(k)) return literalText(k.expression);
  return null;
}

/** 成员访问里的名字：a.getByText → getByText；a['getByText']、a[('getByText')] → getByText；别的 → null */
function memberName(node) {
  if (ts.isPropertyAccessExpression(node)) return node.name.text;
  if (ts.isElementAccessExpression(node)) return literalText(node.argumentExpression);
  return null;
}

/** 第二个参数（对象字面量）的问题：null = 合格；'MISSING' = 没有 exact: true；别的 = 具体说明 */
function exactProblem(obj) {
  if (obj.properties.some((p) => ts.isSpreadAssignment(p))) return '第二个参数里有展开（...），后面的展开能把 exact 改回 false';
  if (obj.properties.some((p) => p.name && ts.isComputedPropertyName(p.name) && keyText(p.name) === null)) return '第二个参数里有计算键，看不出是不是 exact';
  const ex = obj.properties.filter((p) => keyText(p.name) === 'exact');
  if (ex.length > 1) return 'exact 写了不止一次（后一个生效）';
  if (ex.length === 0 || !ts.isPropertyAssignment(ex[0]) || ex[0].initializer.kind !== ts.SyntaxKind.TrueKeyword) return 'MISSING';
  return null;
}

export const DIALOG_ROLES = new Set(['dialog', 'alertdialog']);
/** 断言"弹窗不在"的写法：expect(getByRole('dialog')) 后面紧跟的匹配器 */
const ABSENT = new Set(['toBeHidden', 'toHaveCount']);
const ABSENT_NOT = new Set(['toBeVisible', 'toBeAttached']);
/** shownDialog 自己所在的文件（只有这里的 shownDialog 函数体能直接 getByRole('dialog')） */
export const FIXTURES = 'e2e/support/fixtures.ts';

/** 这个 getByRole('dialog') 调用是不是"断言弹窗不在"：expect(它).toBeHidden() 之类 */
function isAbsentAssert(call) {
  let p = call.parent;
  while (p && ts.isParenthesizedExpression(p)) p = p.parent;
  if (!p || !ts.isCallExpression(p) || unparen(p.arguments[0]) !== call && p.arguments[0] !== call) return false;
  const callee = unparen(p.expression);
  if (!(ts.isIdentifier(callee) && callee.text === 'expect') || p.arguments.length !== 1) return false;
  const m1 = p.parent;
  if (!m1 || !ts.isPropertyAccessExpression(m1) || m1.expression !== p) return false;
  let matcher = m1;
  let negated = false;
  if (m1.name.text === 'not') {
    const m2 = m1.parent;
    if (!m2 || !ts.isPropertyAccessExpression(m2) || m2.expression !== m1) return false;
    matcher = m2;
    negated = true;
  }
  const mc = matcher.parent;
  if (!mc || !ts.isCallExpression(mc) || mc.expression !== matcher) return false;
  const name = matcher.name.text;
  if (negated) return ABSENT_NOT.has(name);
  if (!ABSENT.has(name)) return false;
  if (name === 'toHaveCount') {
    const a = unparen(mc.arguments[0]);
    return !!a && ts.isNumericLiteral(a) && a.text === '0';
  }
  return mc.arguments.length === 0 || name === 'toBeHidden';
}

/** 节点是不是在 fixtures.ts 的 shownDialog 函数里 */
function insideShownDialog(name, node) {
  if (name !== FIXTURES) return false;
  for (let p = node.parent; p; p = p.parent) {
    if (ts.isFunctionDeclaration(p) && p.name && p.name.text === 'shownDialog') return true;
  }
  return false;
}

/** 第二条规则：弹窗（见文件头） */
function dialogProblems(name, sf, node, problems, line) {
  const m = memberName(node);
  const say = (n, why) => problems.push(`${name}:${line(n)}：${why}——改用 await shownDialog(页面)（e2e/support/fixtures.ts，等打开动画放完再点、再量）；关弹窗后断言 expect(…getByRole('dialog')).toBeHidden()`);
  if (m === 'getByRole') {
    const call = node.parent;
    if (!call || !ts.isCallExpression(call) || call.expression !== node) {
      say(node, 'getByRole 没有直接调用（取成员、当别名用），看不出找的是不是弹窗');
      return;
    }
    const a0 = call.arguments[0];
    const t = a0 ? literalText(a0) : null;
    if (t === null) {
      say(node, 'getByRole 的第一个参数不是字面量，看不出找的是不是弹窗（role 直接写字符串）');
      return;
    }
    if (!DIALOG_ROLES.has(t.trim().toLowerCase())) return;
    if (insideShownDialog(name, node) || isAbsentAssert(call)) return;
    say(node, `直接 getByRole('${t}') 拿弹窗，打开动画还没放完就点或量坐标会落空`);
    return;
  }
  if (m === 'locator' || m === 'frameLocator') {
    const call = node.parent;
    if (!call || !ts.isCallExpression(call) || call.expression !== node) return;
    for (const a of call.arguments) {
      const t = literalText(a);
      if (t === null) continue;
      const low = t.toLowerCase();
      // 含 ant-modal / role=dialog 的由下面"任何字面量"那条报，这里只补 'dialog' 标签选择器之类
      if (low.includes('dialog') && !DIALOG_SELECTOR.test(low) && !isAbsentAssert(call)) say(node, `${m}('${t}') 用选择器拿弹窗`);
    }
    return;
  }
  // PR #45 审查 🟡：任何字符串字面量（含模板字面量的静态部分）含 ant-modal 或 role=dialog 都报——
  //   覆盖 const SEL = '.ant-modal' 再 locator(SEL)、waitForSelector、page.click('.ant-modal button')、page.$('[role=dialog]')
  if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node) || ts.isTemplateHead(node) || ts.isTemplateMiddle(node) || ts.isTemplateTail(node)) {
    const low = node.text.toLowerCase();
    if (!DIALOG_SELECTOR.test(low)) return;
    if (insideShownDialog(name, node)) return;
    // 断言弹窗不在：expect(page.locator('.ant-modal')).toBeHidden()
    let lit = node;
    if (!ts.isStringLiteral(lit) && !ts.isNoSubstitutionTemplateLiteral(lit)) lit = lit.parent && ts.isTemplateSpan(lit.parent) ? lit.parent.parent : lit.parent;
    let arg = lit;
    while (arg.parent && ts.isParenthesizedExpression(arg.parent)) arg = arg.parent;
    const call = arg.parent;
    if (call && ts.isCallExpression(call) && call.arguments.includes(arg) && isAbsentAssert(call)) return;
    say(node, `字符串里写了弹窗选择器（'${node.text}'），等不到打开动画`);
  }
}

/** fixtures.ts 里允许直接写下拉类名的函数 */
const SELECT_HELPERS = new Set(['shownSelectDropdown', 'dropdownOption']);
/** 选择器里拿下拉或选项：ant-select-dropdown（含 -hidden 等）、ant-select-item（含 -option、-group）；参数已经是小写 */
const SELECT_SELECTOR = { test: (low) => low.includes('ant-select-dropdown') || low.includes('ant-select-item') };

/** 节点是不是在 fixtures.ts 的 shownSelectDropdown / dropdownOption 里 */
function insideSelectHelper(name, node) {
  if (name !== FIXTURES) return false;
  for (let p = node.parent; p; p = p.parent) {
    if (ts.isFunctionDeclaration(p) && p.name && SELECT_HELPERS.has(p.name.text)) return true;
  }
  return false;
}

/** 第三条规则：antd Select 下拉（见文件头） */
function selectProblems(name, node, problems, line) {
  if (!(ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node) || ts.isTemplateHead(node) || ts.isTemplateMiddle(node) || ts.isTemplateTail(node))) return;
  if (!SELECT_SELECTOR.test(node.text.toLowerCase())) return;
  if (insideSelectHelper(name, node)) return;
  let lit = node;
  if (!ts.isStringLiteral(lit) && !ts.isNoSubstitutionTemplateLiteral(lit)) lit = lit.parent && ts.isTemplateSpan(lit.parent) ? lit.parent.parent : lit.parent;
  let arg = lit;
  while (arg.parent && ts.isParenthesizedExpression(arg.parent)) arg = arg.parent;
  const call = arg.parent;
  // 断言下拉不在：expect(page.locator('.ant-select-dropdown')).toBeHidden()
  if (call && ts.isCallExpression(call) && call.arguments.includes(arg) && isAbsentAssert(call)) return;
  problems.push(`${name}:${line(node)}：字符串里写了 antd 下拉选择器（'${node.text}'），打开动画里点选项 Playwright 会按重试换滚动对齐、把整页横着滚——改用 await shownSelectDropdown(页面)（e2e/support/fixtures.ts，等打开动画放完），选项用 dropdownOption(下拉, 文字) 或 下拉.getByTitle(…, { exact: true })`);
}

/** 第四条规则：点下拉选项必须经 chooseOption（见文件头） */
const OPTION_SOURCES = new Set(['dropdownOption', 'shownSelectDropdown']);
const CLICKS = new Set(['click', 'dblclick', 'tap', 'dispatchEvent']);

/** 子树里有没有调用 dropdownOption / shownSelectDropdown，或者用到了装着它们结果的变量 */
function touchesOption(node, tainted) {
  let hit = false;
  const v = (n) => {
    if (hit) return;
    if (ts.isCallExpression(n)) {
      const c = unparen(n.expression);
      if (ts.isIdentifier(c) && OPTION_SOURCES.has(c.text)) hit = true;
    }
    if (ts.isIdentifier(n) && tainted.has(n.text) && !(n.parent && ts.isPropertyAccessExpression(n.parent) && n.parent.name === n)) hit = true;
    ts.forEachChild(n, v);
  };
  v(node);
  return hit;
}

/** 文件里初始化表达式碰到下拉 / 选项的变量名（const opt = dropdownOption(…)、const opt = async (t) => (await shownSelectDropdown(p)).getByTitle(t)；别名一层层传） */
function optionVars(sf) {
  const tainted = new Set();
  let grew = true;
  while (grew) {
    grew = false;
    const v = (n) => {
      if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.initializer && !tainted.has(n.name.text) && touchesOption(n.initializer, tainted)) {
        tainted.add(n.name.text);
        grew = true;
      }
      ts.forEachChild(n, v);
    };
    v(sf);
  }
  return tainted;
}

function optionClickProblems(name, node, tainted, problems, line) {
  const m = memberName(node);
  if (!m || !CLICKS.has(m)) return;
  if (!touchesOption(node.expression, tainted)) return;
  problems.push(`${name}:${line(node)}：下拉选项直接 .${m}()——rc-select 点完会晚一拍把焦点拉回选择框，紧接着填的字会打进它的搜索框（crm-e2e#1）；改用 await chooseOption(选项)（e2e/support/fixtures.ts）`);
}

/** 选择器里拿弹窗的写法：.ant-modal（含 ant-modal-wrap 等）、role=dialog / role="alertdialog"（含 [role=…]、= 两边有空格）；参数已经是小写 */
const DIALOG_SELECTOR = {
  test(low) {
    if (low.includes('ant-modal')) return true;
    for (let i = low.indexOf('role'); i >= 0; i = low.indexOf('role', i + 1)) {
      let j = i + 4;
      while (low[j] === ' ') j++;
      if (low[j] !== '=') continue;
      j++;
      while (low[j] === ' ') j++;
      if (low[j] === '"' || low[j] === "'") j++;
      if (low.startsWith('dialog', j) || low.startsWith('alertdialog', j)) return true;
    }
    return false;
  },
};

/** 一个文件的问题：['文件:行：说明'] */
export function checkSource(name, src) {
  const { sf, error } = parse(name, src);
  if (error) return [`${name}：解析不了（${error}），这里不按容错树猜`];
  const problems = [];
  const line = (n) => sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
  const alias = (n, k) => problems.push(`${name}:${line(n)}：${k} 被解构或当作键用，这里看不出有没有 exact: true，直接写 页面.${k}(…, { exact: true })`);
  const tainted = optionVars(sf);
  const visit = (node) => {
    dialogProblems(name, sf, node, problems, line);
    selectProblems(name, node, problems, line);
    optionClickProblems(name, node, tainted, problems, line);
    const m = memberName(node);
    if (m && NAMES.has(m)) {
      const call = node.parent;
      if (!call || !ts.isCallExpression(call) || call.expression !== node) {
        problems.push(`${name}:${line(node)}：${m} 没有直接调用（取成员、当别名用），这里看不出有没有 exact: true，直接写 ${m}(…, { exact: true })`);
      } else {
        const [a0, a1] = call.arguments;
        if (!(a0 && a0.kind === ts.SyntaxKind.RegularExpressionLiteral)) {
          const why = a1 && ts.isObjectLiteralExpression(a1) ? exactProblem(a1) : 'MISSING';
          if (why === 'MISSING') problems.push(`${name}:${line(node)}：${m} 默认按子串匹配（页面上别处的文字含它就算找到），第二个参数写 { exact: true }，或第一个参数直接写正则`);
          else if (why) problems.push(`${name}:${line(node)}：${m} 的${why}`);
        }
      }
    }
    if (ts.isBindingElement(node)) {
      const k = keyText(node.propertyName ?? node.name);
      if (k && NAMES.has(k)) alias(node, k);
      if (k === 'getByRole') problems.push(`${name}:${line(node)}：getByRole 被解构，看不出找的是不是弹窗；直接写 页面.getByRole(…)，弹窗用 shownDialog(页面)`);
    }
    if ((ts.isPropertyAssignment(node) || ts.isShorthandPropertyAssignment(node)) && ts.isObjectLiteralExpression(node.parent)) {
      const k = keyText(node.name);
      if (k && NAMES.has(k)) alias(node, k);
      if (k === 'getByRole' && ts.isObjectLiteralExpression(node.parent) && ts.isBinaryExpression(node.parent.parent ?? node)) {
        problems.push(`${name}:${line(node)}：getByRole 被赋值解构，看不出找的是不是弹窗；直接写 页面.getByRole(…)，弹窗用 shownDialog(页面)`);
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(sf);
  return problems;
}

/** e2e/playwright*.config.* 里 testDir 的字符串字面量；读不出来 → { error } */
export function configTestDir(name, src) {
  const { sf, error } = parse(name, src);
  if (error) return { error: `${name}：解析不了（${error}）` };
  let dir;
  let bad = false;
  const visit = (n) => {
    if (ts.isPropertyAssignment(n) && keyText(n.name) === 'testDir') {
      const t = literalText(n.initializer);
      if (t === null) bad = true;
      else dir = t;
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  if (bad) return { error: `${name}：testDir 不是字符串字面量，读不出 Playwright 实际扫哪个目录；写成 testDir: '…'` };
  return { dir: dir ?? '.' };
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
    console.error(`e2e 按文字找元素要精确匹配、弹窗用 shownDialog、下拉用 shownSelectDropdown、点选项用 chooseOption，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('e2e 的 getByText / getByPlaceholder / getByAltText / getByTitle 都是精确匹配或正则；弹窗都经 shownDialog 拿；Select 下拉都经 shownSelectDropdown 拿、选项都经 chooseOption 点');
}
