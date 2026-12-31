#!/usr/bin/env node
// e2e 点了"发送验证码"，先断言码真的发出去了，再去假邮箱取码（crm-e2e-sendcode#1；《e2e 动作没生效就去等下游结果》第 2 次，C165 ③ 升成机器检查。
//   第 1 次 crm-simmail-click#1：点了加载中的按钮、点击被吞，用例去等审计；第 2 次 #295 合并时 portal-accounts AC-03-03：偶发红在 codeFor 等不到码，看不出是 fill 还是点击没生效）。CI basic 跑：
//   node scripts/check-e2e-sendcode.mjs
// 范围：e2e/ 下的 .ts（跳过 node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 规则（#307 审查 🟡1～🟡3、🟢2 后，crm-e2e-sendcode#2）：
//   发码点击：getByRole('button', { name: '发送验证码' 或 /…发送验证码…/ })、getByText('发送验证码')、getByTestId 是下面 SENDS 里的发码按钮（wd-send-code、pwd-send），
//     后面可以接 .first() / .last() / .nth(i)，点法 click / tap / dispatchEvent，或先把 locator 存进变量再点。
//   取码：调 codeFor(…) / codeAfter(…)。
//   点了发码之后、取码之前，同一作用域里要有一句（整句就是这个表达式，可带 await）：
//     expect(… .getByTestId('<这个按钮对应的提示>')).toContainText(文字) 或 .toHaveText(文字)（expect.soft 也算），
//     文字是字面量、模板字符串或同文件顶层 const 字符串，里面要有这个按钮对应的"已发出"字样（SENDS 表）；第二个参数只许 { timeout }。
//     expect 和匹配器之间不许有别的（.not、.resolves 都不算），toBeVisible / toBeHidden / toHaveCount 都不算，把 expect(…) 存进变量再断也不算。
//   作用域：每个函数体（test 回调、describe 里的回调、顶层辅助函数）单独算，函数里点了、断言了就了结，不带到外面；test.step 的回调算在调用处。
//   这样点击没生效（邮箱没进框、按钮在忙）时红在"码没发出去"这一步，不是在取码里等满 15 秒。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：点完直接取码；中间只断言了别的（邮箱框的值、toBeVisible、toBeHidden、toHaveCount(0)、带 .not、存进变量再 .not）；
//     文字里只有"已发送"或别的按钮的字样；testid 对不上（点 pwd-send 断言 code-sent）；locator 先存变量再点；.first() 再点；name 写成正则；getByText 点；
//     发码 testid 点；codeFor 嵌在 fill(await codeFor(…)) 里；test.step 里点、外面取码。
//   不误报（正例在 .test.mjs）：前一个 test 照规矩做完、后一个 test 走接口取码；顶层辅助函数里点 + 断言、外面取码；包在 describe 里；expect.soft。
//   拦不了（只能靠审查）：取码不叫 codeFor / codeAfter（后台 2FA 那一处直接 expect.poll(mailsTo…)，它轮询的是邮件本身、点没生效会红在轮询上）；
//     点击包进自己的辅助函数、断言和取码在外面（函数里的点击不带出来）；断言写进 if / try 里只在某些分支执行；
//     新加的发码按钮 testid 没登记进 SENDS、按钮文字改了名（不叫"发送验证码"）。
// 用法：node scripts/check-e2e-sendcode.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const LABEL = '发送验证码';
/** 按文字"发送验证码"认的按钮：注册页（code-sent）、找回密码页（reset-sent） */
const BY_LABEL = [
  { testid: 'code-sent', text: '正在发往' },
  { testid: 'reset-sent', text: '验证码已发出' },
];
/** 按 testid 认的发码按钮 → 点完要断言的提示 */
export const SENDS = {
  'wd-send-code': [{ testid: 'wd-notice', text: '验证码已发出' }],
  'pwd-send': [{ testid: 'pwd-sent', text: '验证码已发出' }],
};
const FETCH = new Set(['codeFor', 'codeAfter']);
const CLICKS = new Set(['click', 'tap', 'dispatchEvent']);
const PICK = new Set(['first', 'last', 'nth']);
const MATCHERS = new Set(['toContainText', 'toHaveText']);

function walk(dir, out) {
  if (!existsSync(dir)) return out;
  for (const n of readdirSync(dir)) {
    if (n === 'node_modules') continue;
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walk(p, out);
    else if (p.endsWith('.ts')) out.push(p);
  }
  return out;
}

const callName = (c) => (ts.isPropertyAccessExpression(c.expression) ? c.expression.name.text : ts.isIdentifier(c.expression) ? c.expression.text : '');
const strOf = (x) => (x && (ts.isStringLiteralLike(x) || ts.isRegularExpressionLiteral(x)) ? x.text : null);

/** 这个表达式是不是发码按钮的 locator；是就回点完要断言的提示表 */
function sendMarkers(e) {
  while (e && ts.isCallExpression(e) && ts.isPropertyAccessExpression(e.expression) && PICK.has(e.expression.name.text)) e = e.expression.expression;
  if (!e || !ts.isCallExpression(e)) return null;
  const n = callName(e);
  const [a0, a1] = e.arguments;
  const label = (x) => (strOf(x) ?? '').includes(LABEL);
  if (n === 'getByText' && label(a0)) return BY_LABEL;
  if (n === 'getByTestId' && a0 && ts.isStringLiteralLike(a0) && SENDS[a0.text]) return SENDS[a0.text];
  if (n === 'getByRole' && a0 && ts.isStringLiteralLike(a0) && a0.text === 'button' && a1 && ts.isObjectLiteralExpression(a1)
      && a1.properties.some((p) => ts.isPropertyAssignment(p) && p.name.getText() === 'name' && label(p.initializer))) return BY_LABEL;
  return null;
}

const isFn = (n) => ts.isArrowFunction(n) || ts.isFunctionExpression(n) || ts.isFunctionDeclaration(n) || ts.isMethodDeclaration(n);
/** test.step(…, 回调) 的回调算在调用处 */
const inlineFn = (n) => isFn(n) && n.parent && ts.isCallExpression(n.parent) && callName(n.parent) === 'step' && n.parent.arguments.includes(n);

/** 文字参数：字面量、模板字符串（只看字面部分）、同文件顶层 const 字符串 */
function textOf(x, consts) {
  if (!x) return null;
  if (ts.isStringLiteralLike(x)) return x.text;
  if (ts.isTemplateExpression(x)) return x.head.text + x.templateSpans.map((s) => s.literal.text).join('');
  if (ts.isIdentifier(x) && consts.has(x.text)) return consts.get(x.text);
  return null;
}

/** 这一句是不是"码已发出"的断言；是就回 [testid, 文字] */
function sentAssertion(stmt, consts) {
  if (!ts.isExpressionStatement(stmt)) return null;
  let e = stmt.expression;
  if (ts.isAwaitExpression(e)) e = e.expression;
  if (!ts.isCallExpression(e) || !ts.isPropertyAccessExpression(e.expression) || !MATCHERS.has(e.expression.name.text)) return null;
  const [arg, opts, ...rest] = e.arguments;
  if (rest.length) return null;
  if (opts && !(ts.isObjectLiteralExpression(opts) && opts.properties.every((p) => ts.isPropertyAssignment(p) && p.name.getText() === 'timeout'))) return null;
  const ex = e.expression.expression; // 必须直接是 expect(…) / expect.soft(…)
  if (!ts.isCallExpression(ex)) return null;
  const callee = ex.expression;
  const okCallee = (ts.isIdentifier(callee) && callee.text === 'expect')
    || (ts.isPropertyAccessExpression(callee) && callee.name.text === 'soft' && ts.isIdentifier(callee.expression) && callee.expression.text === 'expect');
  if (!okCallee || ex.arguments.length > 2 || (ex.arguments[1] && !ts.isStringLiteralLike(ex.arguments[1]))) return null; // 第二个参数只许是说明文字
  const subj = ex.arguments[0];
  if (!ts.isCallExpression(subj) || callName(subj) !== 'getByTestId' || !subj.arguments[0] || !ts.isStringLiteralLike(subj.arguments[0])) return null;
  const text = textOf(arg, consts);
  return text === null ? null : [subj.arguments[0].text, text];
}

export function fileProblems(src, file = 'x.ts') {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
  const out = [];
  const consts = new Map();
  for (const s of sf.statements)
    if (ts.isVariableStatement(s) && (s.declarationList.flags & ts.NodeFlags.Const))
      for (const d of s.declarationList.declarations) if (ts.isIdentifier(d.name) && d.initializer && ts.isStringLiteralLike(d.initializer)) consts.set(d.name.text, d.initializer.text);
  const lineOf = (n) => sf.getLineAndCharacterOfPosition(n.getStart()).line + 1;

  /** 一个作用域：按源码顺序看点击、断言、取码；函数体另开作用域（test.step 的回调除外） */
  const scope = (body, outerVars) => {
    const vars = new Map(outerVars);
    const st = { pending: null }; // { line, markers }
    const events = (n) => {
      if (isFn(n) && !inlineFn(n)) {
        if (n.body) scope(n.body, vars);
        return;
      }
      if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name)) {
        const m = sendMarkers(n.initializer);
        if (m) vars.set(n.name.text, m);
      }
      if (ts.isExpressionStatement(n) && st.pending) {
        const a = sentAssertion(n, consts);
        if (a && st.pending.markers.some((m) => m.testid === a[0] && a[1].includes(m.text))) {
          st.pending = null;
          return;
        }
      }
      ts.forEachChild(n, events);
      if (ts.isCallExpression(n)) {
        if (ts.isIdentifier(n.expression) && FETCH.has(n.expression.text) && st.pending) {
          out.push({ line: lineOf(n), text: `第 ${st.pending.line} 行点了发码按钮，取码之前没断言码已发出——注册页用 sendRegisterCode，其他先 expect(getByTestId('${st.pending.markers[0].testid}')).toContainText('…${st.pending.markers[0].text}…')` });
          st.pending = null;
        }
        if (ts.isPropertyAccessExpression(n.expression) && CLICKS.has(n.expression.name.text)) {
          const t = n.expression.expression;
          const m = sendMarkers(t) ?? (ts.isIdentifier(t) ? vars.get(t.text) : null);
          if (m) st.pending = { line: lineOf(n), markers: m };
        }
      }
    };
    if (ts.isBlock(body) || ts.isSourceFile(body)) for (const s of body.statements) events(s);
    else events(body);
  };
  scope(sf, new Map());
  return out;
}

export function problems(files) {
  const out = [];
  for (const [f, src] of Object.entries(files)) for (const p of fileProblems(src, f)) out.push(`${f}:${p.line}：${p.text}`);
  return out;
}

export function checkRepo(root = ROOT) {
  const files = {};
  for (const p of walk(join(root, 'e2e'), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (Object.keys(files).length === 0) return ['一个 e2e 的 .ts 都没读到（目录不对？）'];
  return problems(files);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处点了发码按钮没断言码已发出就去取码。见 scripts/check-e2e-sendcode.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('e2e 点了发码按钮都先断言码已发出再取码');
}
