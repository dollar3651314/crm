#!/usr/bin/env node
// 提交中的按钮要置灰（crm-regression-fix-b#1 第 1 项；测试经理回归：门户划转慢网下按钮不置灰、看不出在提交，#247 同类第 2 次，C165 ③ 升成机器检查）。CI basic 跑：
//   node scripts/check-button-busy.mjs
// 范围：web/admin/src、web/portal/src 下的 .tsx（跳过 *.test.*、testsupport/、node_modules）。用 TypeScript 编译器 API 读语法树，不用正则。
// 规则：antd 的 Button（按 import 认，改名 import { Button as B } 也算）写了 loading={X}，就必须写 disabled，且 disabled 的表达式里
//   出现和 X 一模一样的一段（去掉空白后比；常见写法 disabled={X || 原来的条件}）。loading={true}/loading 这类字面量不查。
//   弹窗的 okButtonProps={{ loading: X }} 同样要有 disabled: 含 X 的表达式（任何组件的 okButtonProps 属性都查，不只 antd Modal）。
//   这样"提交中"按钮既转圈又置灰（antd 加载中只把透明度降一点，慢网下测试经理看不出来），也不会有"loading 去掉了、disabled 忘了"的半截改法。
//   真要"转圈但能点"（例如点一下取消上一次查询）的，不要用 loading（改转圈图标 + aria-busy，见 sim-mailbox 页，问题索引 CI 与测试设施 crm-simmail-click#1）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没写 disabled、disabled 里没有同一个表达式、antd Button 改名引进来、loading 和 disabled 用不同的变量名（busy / sending）。
//   拦不了（只能靠审查）：Modal 的 confirmLoading（只转圈，不查）；okButtonProps 写成变量传进去；disabled 里写了 X 但被别的条件吃掉（disabled={X && false}）；不用 antd Button 的自制按钮；{...props} 展开传进去的 loading / disabled；
//     X 本身在提交时没置 true（e2e 慢网用例管门户划转那一处）。
// 用法：node scripts/check-button-busy.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC_DIRS = ['web/admin/src', 'web/portal/src'];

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

function antdButton(sf) {
  for (const st of sf.statements) {
    if (!ts.isImportDeclaration(st) || !ts.isStringLiteral(st.moduleSpecifier) || st.moduleSpecifier.text !== 'antd') continue;
    const named = st.importClause?.namedBindings;
    if (!named || !ts.isNamedImports(named)) continue;
    for (const el of named.elements) if ((el.propertyName ?? el.name).text === 'Button') return el.name.text;
  }
  return null;
}

const squash = (s) => [...s].filter((c) => c.trim() !== '').join('');

function attrExpr(open, name) {
  const a = open.attributes.properties.find((p) => ts.isJsxAttribute(p) && p.name.getText() === name);
  if (!a) return { has: false };
  if (!a.initializer) return { has: true, literal: true };
  if (ts.isJsxExpression(a.initializer) && a.initializer.expression) {
    const e = a.initializer.expression;
    const literal = e.kind === ts.SyntaxKind.TrueKeyword || e.kind === ts.SyntaxKind.FalseKeyword;
    return { has: true, literal, text: e.getText() };
  }
  return { has: true, literal: true };
}

/** 一个文件的问题：[{ line, text }] */
export function fileProblems(src, file = 'x.tsx') {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TSX);
  const B = antdButton(sf);
  const out = [];
  if (!B) return out;
  const visit = (n) => {
    if (ts.isJsxAttribute(n) && n.name.getText() === 'okButtonProps' && n.initializer && ts.isJsxExpression(n.initializer)
      && n.initializer.expression && ts.isObjectLiteralExpression(n.initializer.expression)) {
      const obj = n.initializer.expression;
      const prop = (k) => obj.properties.find((p) => (ts.isPropertyAssignment(p) || ts.isShorthandPropertyAssignment(p)) && p.name.getText() === k);
      const text = (p) => (ts.isShorthandPropertyAssignment(p) ? p.name.getText() : p.initializer.getText());
      const lit = (p) => ts.isPropertyAssignment(p) && (p.initializer.kind === ts.SyntaxKind.TrueKeyword || p.initializer.kind === ts.SyntaxKind.FalseKeyword);
      const l = prop('loading');
      if (l && !lit(l)) {
        const d = prop('disabled');
        const line = sf.getLineAndCharacterOfPosition(n.getStart()).line + 1;
        if (!d || !squash(text(d)).includes(squash(text(l))))
          out.push({ line, text: `okButtonProps 写了 loading: ${text(l)}，disabled 里没有同一个表达式——加 disabled: ${text(l)}` });
      }
    }
    const open = ts.isJsxElement(n) ? n.openingElement : ts.isJsxSelfClosingElement(n) ? n : null;
    if (open && open.tagName.getText() === B) {
      const l = attrExpr(open, 'loading');
      if (l.has && !l.literal) {
        const d = attrExpr(open, 'disabled');
        const line = sf.getLineAndCharacterOfPosition(open.getStart()).line + 1;
        if (!d.has) out.push({ line, text: `Button 写了 loading={${l.text}}，没写 disabled——加 disabled={${l.text}}，提交中置灰` });
        else if (d.literal || !squash(d.text).includes(squash(l.text)))
          out.push({ line, text: `Button 的 disabled 里没有 loading 的表达式 ${l.text}——写成 disabled={${l.text} || 原来的条件}` });
      }
    }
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
  for (const d of SRC_DIRS) for (const p of walk(join(root, d), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (Object.keys(files).length === 0) return ['一个 .tsx 都没读到（目录不对？）'];
  return problems(files);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处提交中的按钮不置灰。见 scripts/check-button-busy.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('带 loading 的按钮都在提交中置灰');
}
