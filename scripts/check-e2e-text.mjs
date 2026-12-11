#!/usr/bin/env node
// e2e 按文字找元素必须精确匹配（C165 ③：Playwright 默认按子串匹配，同一类问题第 3 次——
//   ① 第 1 批 D1、② 第 1 批 D3a：`getByRole('link', { name })` 子串匹配点到了别人；
//   ③ 2026-12-11 审批挂起用例：`box.getByText('入金冲正')` 匹配到测试用区说明文字"（风控限制、入金冲正……）"，等待立刻通过，接口还没提交就查库，CI 偶发"期望 2 实际 1"。
//   前两次升成了做法"按名字找元素尽量 exact: true"，第 3 次改成这个机器检查）。CI basic 跑。
// 用 TypeScript 编译器 API 解析（typescript 钉在 scripts/package.json；PR #21 审查 🟡1：第一版手写词法扫描能被注释、嵌套对象、{}/2 之类骗过）。
//
// 规则：e2e/ 下（不含 node_modules）的 .ts 文件里，调用的属性名是 getByText / getByPlaceholder / getByAltText / getByTitle 时
//   （含 x['getByText'](…) 写法），必须满足其一：
//   ① 第一个参数本身是正则字面量（/…/；以正则开头的表达式如 /a/.source ? x : y 不算）；
//   ② 第二个参数本身是对象字面量，且它**直接**含 exact: true（属性值就是 true 这个字面量；嵌套对象、第三个参数、函数调用、模板字符串里的都不算）。
//   这几个名字不当被调用者出现（const g = page.getByText、const { getByText } = page、page.getByText.bind(…)）一律报，免得借别名躲开。
//   这四个方法 Playwright 默认都按子串匹配；getByRole / getByLabel 不在里面（见下面"拦不了"）。
//
// 否定断言（expect(…).not.toBeVisible()、toHaveCount(0)）：要的是"子串也不许出现"，精确匹配反而变弱
//   （"风控限制出金（已解除）"也能让 exact 版通过）。这类写正则（/风控限制出金/），规则 ① 照样放行；
//   检查不区分肯定、否定——否定断言里写 exact: true 它也放行，这一条只能靠审查（项目索引问题索引"否定断言不要跟着改精确匹配"）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没写 exact、exact: false、exact 写在注释 / 字符串 / 嵌套对象 / 第三个参数 / 函数调用 / 模板字符串里、
//     首参以注释开头的非正则、以正则开头的表达式、{}/2 这类词法歧义、取成员当别名、解构、方括号取成员、模板字符串 ${…} 里的调用。
//   拦不了（只能靠审查）：getByRole 的 name、getByLabel、filter({ hasText })、toContainText 的子串匹配（getByRole 的 name 有八十多处，没一起改）；
//     正则写得太宽（/入金冲正/ 一样是子串）；否定断言里写了 exact: true；locator('text=…')、:has-text(…) 之类选择器；
//     动态拼出来的成员名（page['get' + 'ByText']）；第二个参数是变量（const o = { exact: true }; getByText(x, o)）也报——宁可多报。
// 用法：node scripts/check-e2e-text.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const NAMES = new Set(['getByText', 'getByPlaceholder', 'getByAltText', 'getByTitle']);

/** 成员访问里的名字：a.getByText → getByText；a['getByText'] → getByText；别的 → null */
function memberName(node) {
  if (ts.isPropertyAccessExpression(node)) return node.name.text;
  if (ts.isElementAccessExpression(node) && (ts.isStringLiteral(node.argumentExpression) || ts.isNoSubstitutionTemplateLiteral(node.argumentExpression))) {
    return node.argumentExpression.text;
  }
  return null;
}

/** 对象字面量直接含 exact: true */
function hasExactTrue(obj) {
  return obj.properties.some((p) => {
    if (!ts.isPropertyAssignment(p)) return false;
    const key = ts.isIdentifier(p.name) || ts.isStringLiteral(p.name) ? p.name.text : null;
    return key === 'exact' && p.initializer.kind === ts.SyntaxKind.TrueKeyword;
  });
}

/** 一个文件的问题：['文件:行：说明'] */
export function checkSource(name, src) {
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, ts.ScriptKind.TS);
  const problems = [];
  const line = (n) => sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1;
  const visit = (node) => {
    const m = memberName(node);
    if (m && NAMES.has(m)) {
      const call = node.parent;
      if (!call || !ts.isCallExpression(call) || call.expression !== node) {
        problems.push(`${name}:${line(node)}：${m} 没有直接调用（取成员、当别名用），这里看不出有没有 exact: true，直接写 ${m}(…, { exact: true })`);
      } else {
        const [a0, a1] = call.arguments;
        const ok = (a0 && a0.kind === ts.SyntaxKind.RegularExpressionLiteral) || (a1 && ts.isObjectLiteralExpression(a1) && hasExactTrue(a1));
        if (!ok) problems.push(`${name}:${line(node)}：${m} 默认按子串匹配（页面上别处的文字含它就算找到），第二个参数写 { exact: true }，或第一个参数直接写正则`);
      }
    }
    if (ts.isBindingElement(node)) {
      const key = node.propertyName ?? node.name;
      if ((ts.isIdentifier(key) || ts.isStringLiteral(key)) && NAMES.has(key.text)) {
        problems.push(`${name}:${line(node)}：解构出 ${key.text}，这里看不出有没有 exact: true，直接写 页面.${key.text}(…, { exact: true })`);
      }
    }
    ts.forEachChild(node, visit);
  };
  visit(sf);
  return problems;
}

function walk(dir, acc) {
  for (const e of readdirSync(dir)) {
    if (e === 'node_modules' || e.startsWith('.')) continue;
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, acc);
    else if (p.endsWith('.ts')) acc.push(p);
  }
  return acc;
}

export function checkRepo(root = ROOT) {
  const dir = join(root, 'e2e');
  if (!existsSync(dir)) return ['找不到 e2e/ 目录'];
  return walk(dir, []).flatMap((f) => checkSource(relative(root, f), readFileSync(f, 'utf8')));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const problems = checkRepo();
  if (problems.length) {
    console.error(`e2e 按文字找元素要精确匹配，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('e2e 的 getByText / getByPlaceholder / getByAltText / getByTitle 都是精确匹配或正则');
}
