#!/usr/bin/env node
// 金额单位全站只写 USDT（crm-regression-fix-a#1 第 4 项；C165 ③："USD / USDT 混用"第 2 次——#240 入金站内信写 USDT、邮件写 USD，
//   这次测试经理回归又看到出金邮件、佣金页、后台看板写 USD）。CI basic 跑：node scripts/check-usdt.mjs
// 范围：web/admin/src、web/portal/src 下的 .ts / .tsx（跳过 *.test.*、test/、testsupport/、node_modules）和两边的 i18n/*.json。
//   后端（编译后的字符串常量、通知模板种子）由 crm-app 的 arch/CurrencyUnitTest 管。
// 规则：给人看的文字里不许有单独的 "USD"——前一个字不是英文字母、后一个字不是英文字母 / 数字 / 下划线（USDT、EURUSD、XAUUSD 这类交易品种名不算）。
//   给人看的文字 = 字符串字面量、模板字符串里的固定段、JSX 文字、JSX 属性里的字符串；i18n 文件里每个值。用 TypeScript 编译器 API 读语法树，注释不算。
//   不是金额单位的（例如 MT5 用户组的币种字段原样显示）登记进 ALLOW：文件 → 理由（至少 10 个字）；登记了但文件里已经没有的也报。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：普通字符串、模板字符串固定段、JSX 文字、JSX 属性、i18n 嵌套的值、数字紧跟 USD（100.00USD）、全角括号里的（USD）；ALLOW 理由太短、登记了用不上。
//   拦不了（只能靠审查）：把 "US" 和 "D" 分两段拼（'US' + 'D'、`US${'D'}`）；文字从接口拿（后端那半由 CurrencyUnitTest 管）；String.fromCharCode 这类；ALLOW 的理由写得不实。
// 用法：node scripts/check-usdt.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const SRC_DIRS = ['web/admin/src', 'web/portal/src'];
export const REASON_MIN = 10;
const WORD = 'USD';

/** 不是金额单位的例外：文件 → 理由 */
export const ALLOW = {};

const letter = (c) => (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
const wordChar = (c) => letter(c) || (c >= '0' && c <= '9') || c === '_';

/** 文字里有没有单独的 USD（逐字比） */
export function hasBareUsd(s) {
  for (let i = s.indexOf(WORD); i >= 0; i = s.indexOf(WORD, i + 1)) {
    const before = i > 0 && letter(s[i - 1]);
    const j = i + WORD.length;
    const after = j < s.length && wordChar(s[j]);
    if (!before && !after) return true;
  }
  return false;
}

/** 一个 .ts / .tsx 源文件里写了单独 USD 的地方：[{ line, text }] */
export function sourceProblems(src, file = 'x.tsx') {
  const sf = ts.createSourceFile(file, src, ts.ScriptTarget.Latest, true, file.endsWith('.tsx') ? ts.ScriptKind.TSX : ts.ScriptKind.TS);
  const out = [];
  const visit = (node) => {
    let text = null;
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) text = node.text;
    else if (ts.isTemplateHead(node) || ts.isTemplateMiddle(node) || ts.isTemplateTail(node)) text = node.text;
    else if (ts.isJsxText(node)) text = node.text;
    if (text !== null && hasBareUsd(text)) {
      out.push({ line: sf.getLineAndCharacterOfPosition(node.getStart(sf)).line + 1, text: text.trim().slice(0, 80) });
    }
    ts.forEachChild(node, visit);
  };
  visit(sf);
  return out;
}

/** i18n JSON 里写了单独 USD 的键：[键路径] */
export function jsonProblems(src) {
  const out = [];
  const walk = (v, path) => {
    if (typeof v === 'string') {
      if (hasBareUsd(v)) out.push(path);
    } else if (v && typeof v === 'object') {
      for (const [k, x] of Object.entries(v)) walk(x, path ? `${path}.${k}` : k);
    }
  };
  walk(JSON.parse(src), '');
  return out;
}

export function problems(files, allow = ALLOW) {
  const out = [];
  for (const [f, why] of Object.entries(allow)) {
    if (typeof why !== 'string' || why.trim().length < REASON_MIN) out.push(`${f}：ALLOW 理由至少 ${REASON_MIN} 个字`);
  }
  for (const [f, src] of Object.entries(files)) {
    const ps = f.endsWith('.json') ? jsonProblems(src).map((k) => ({ line: k, text: '' })) : sourceProblems(src, f);
    if (f in allow) {
      if (ps.length === 0) out.push(`${f}：ALLOW 登记了，但文件里已经没有单独的 USD（删掉这一条）`);
      continue;
    }
    for (const p of ps) out.push(`${f}:${p.line}：金额单位写 USDT，不写 USD${p.text ? `（${p.text}）` : ''}`);
  }
  for (const f of Object.keys(allow)) if (!(f in files)) out.push(`${f}：ALLOW 登记的文件不在了（删掉这一条）`);
  return out;
}

function walkDir(dir, out) {
  if (!existsSync(dir)) return out;
  for (const n of readdirSync(dir)) {
    if (n === 'node_modules' || n === 'testsupport' || n === 'test') continue;
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walkDir(p, out);
    else if ((p.endsWith('.ts') || p.endsWith('.tsx')) && !n.includes('.test.') && !n.endsWith('.d.ts')) out.push(p);
    else if (p.endsWith('.json') && dirname(p).endsWith('i18n')) out.push(p);
  }
  return out;
}

export function checkRepo(root = ROOT) {
  const files = {};
  for (const d of SRC_DIRS) for (const p of walkDir(join(root, d), [])) files[relative(root, p).split('\\').join('/')] = readFileSync(p, 'utf8');
  if (!Object.keys(files).some((f) => f.endsWith('.json'))) return ['一个 i18n 文件都没读到（目录不对？）'];
  return problems(files);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处金额单位写成了 USD。全站统一写 USDT（见 scripts/check-usdt.mjs 开头）。`);
    process.exitCode = 1;
  } else console.log('金额单位都写 USDT');
}
