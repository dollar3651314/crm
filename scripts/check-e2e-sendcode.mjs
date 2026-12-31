#!/usr/bin/env node
// e2e 点了"发送验证码"，先断言码真的发出去了，再去假邮箱取码（crm-e2e-sendcode#1；《e2e 动作没生效就去等下游结果》第 2 次，C165 ③ 升成机器检查。
//   第 1 次 crm-simmail-click#1：点了加载中的按钮、点击被吞，用例去等审计；第 2 次 #295 合并时 portal-accounts AC-03-03：偶发红在 codeFor 等不到码，看不出是 fill 还是点击没生效）。CI basic 跑：
//   node scripts/check-e2e-sendcode.mjs
// 范围：e2e/ 下的 .ts（跳过 node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 规则：同一个语句块里，点了"发送验证码"（getByRole('button', { name: '发送验证码' } 或正则 /发送验证码/).click()、getByText('发送验证码').click()，
//   或先把这个 locator 存进变量再 变量.click()）之后，到下一次调 codeFor(…) 之前，要有一句断言"码已发出"：
//   expect(…) 里用到 getByTestId('code-sent')，或文字含"正在发往" / "已发送"，并且整句不带 .not。门户注册页统一用 e2e/support/fixtures.ts 的 sendRegisterCode。
//   这样点击没生效（邮箱没进框、按钮在忙）时红在"码没发出去"这一步，不是在 codeFor 里等满 15 秒。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：点完直接 codeFor；中间只断言了别的（邮箱框的值、按钮置灰）；断言带 .not；locator 先存变量再点；name 写成正则；getByText 点；codeFor 嵌在 fill(await codeFor(…)) 里。
//   拦不了（只能靠审查）：取码不叫 codeFor（例如直接 expect.poll(mailsTo…)，后台 2FA 那一处就是，它轮询的是邮件本身、点没生效会红在轮询上）；点击和 codeFor 在不同的函数里（把点击包进自己的辅助函数）；
//     断言写了 code-sent 但断的是空文字；按钮文字改了名（不叫"发送验证码"）。
// 用法：node scripts/check-e2e-sendcode.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const LABEL = '发送验证码';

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

/** 这个表达式是不是"发送验证码"按钮的 locator */
function isSendLocator(e) {
  if (!e || !ts.isCallExpression(e)) return false;
  const n = callName(e);
  const [a0, a1] = e.arguments;
  const hasLabel = (x) => x && ((ts.isStringLiteralLike(x) && x.text.includes(LABEL)) || (ts.isRegularExpressionLiteral(x) && x.text.includes(LABEL)));
  if (n === 'getByText') return hasLabel(a0);
  if (n === 'getByRole' && a0 && ts.isStringLiteralLike(a0) && a0.text === 'button' && a1 && ts.isObjectLiteralExpression(a1))
    return a1.properties.some((p) => ts.isPropertyAssignment(p) && p.name.getText() === 'name' && hasLabel(p.initializer));
  return false;
}

/** 语句里有没有点"发送验证码"（vars：存了这个 locator 的变量名） */
function clicksSend(node, vars) {
  let hit = false;
  const visit = (n) => {
    if (hit) return;
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && n.expression.name.text === 'click') {
      const t = n.expression.expression;
      if (isSendLocator(t) || (ts.isIdentifier(t) && vars.has(t.text))) hit = true;
    }
    ts.forEachChild(n, visit);
  };
  visit(node);
  return hit;
}

function callsCodeFor(node) {
  let hit = false;
  const visit = (n) => {
    if (hit) return;
    if (ts.isCallExpression(n) && ts.isIdentifier(n.expression) && n.expression.text === 'codeFor') hit = true;
    ts.forEachChild(n, visit);
  };
  visit(node);
  return hit;
}

/** 断言"码已发出"：expect(…) 一句，用到 getByTestId('code-sent') 或文字含"正在发往" / "已发送"，不带 .not */
function assertsSent(node) {
  let expectCall = false, marker = false, negated = false;
  const visit = (n) => {
    if (ts.isCallExpression(n) && ts.isIdentifier(n.expression) && n.expression.text === 'expect') expectCall = true;
    if (ts.isPropertyAccessExpression(n) && n.name.text === 'not') negated = true;
    if (ts.isCallExpression(n) && callName(n) === 'getByTestId' && n.arguments[0] && ts.isStringLiteralLike(n.arguments[0]) && n.arguments[0].text === 'code-sent') marker = true;
    if ((ts.isStringLiteralLike(n) || ts.isTemplateHead(n) || ts.isTemplateMiddle(n) || ts.isTemplateTail(n)) && ['正在发往', '已发送'].some((w) => n.text.includes(w))) marker = true;
    ts.forEachChild(n, visit);
  };
  visit(node);
  return expectCall && marker && !negated;
}

export function fileProblems(src, file = 'x.ts') {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
  const out = [];
  const block = (stmts) => {
    const vars = new Set();
    let pending = null;
    for (const s of stmts) {
      if (ts.isVariableStatement(s))
        for (const d of s.declarationList.declarations) if (ts.isIdentifier(d.name) && isSendLocator(d.initializer)) vars.add(d.name.text);
      if (pending !== null && callsCodeFor(s)) {
        out.push({ line: sf.getLineAndCharacterOfPosition(s.getStart()).line + 1, text: `第 ${pending} 行点了"发送验证码"，取码之前没断言码已发出——改用 sendRegisterCode，或先 expect(getByTestId('code-sent')).toContainText('验证码正在发往 …')` });
        pending = null;
      }
      if (clicksSend(s, vars)) pending = sf.getLineAndCharacterOfPosition(s.getStart()).line + 1;
      else if (pending !== null && assertsSent(s)) pending = null;
    }
  };
  const visit = (n) => {
    if (ts.isBlock(n) || ts.isSourceFile(n)) block(n.statements);
    ts.forEachChild(n, visit);
  };
  visit(sf);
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
    console.error(`\n${ps.length} 处点了发送验证码没断言码已发出就去取码。见 scripts/check-e2e-sendcode.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('e2e 点了发送验证码都先断言码已发出再取码');
}
