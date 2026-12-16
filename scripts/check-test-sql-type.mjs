#!/usr/bin/env node
// 测试里按"多态 id 列"找行要带类型列（C165 ③：《计数断言范围过宽 / 撞号》同类第 3 次——
//   ① B1 ApprovalCenterTest 按 approval.initiator_id 数风控员工发起的单，没带 initiator_type，客户发起的 KYC 单 initiator_id 是客户 id，撞上员工 id；
//   ② 同上第 2 次升了研发交付前清单"按 id 列计数先看有没有配套的类型列"；
//   ③ 第 2 批后台客户页面 StaffPageTest 按 audit_log.actor_id 数财务员工的审计，没带 actor_type，客户发起的改杠杆审计撞号（单独跑绿、全量跑红）。
//   第 3 次改成这个机器检查）。CI basic 跑。
//
// 规则：测试源码里的每一条 SQL，只要在条件部分（第一个 WHERE / ON / HAVING 之后）用到了多态 id 列，同一条 SQL 的条件部分就必须也有它的类型列：
//   actor_id → actor_type（audit_log）、initiator_id → initiator_type（approval）、updated_by → updated_by_type（customer）。
//   SELECT 列表里读出 actor_id（按别的条件找到行之后看是谁）不算；INSERT … VALUES 没有条件部分，不管。
// 扫哪些文件：crm-app/src/test/ 下的 .java（Java 测试）、e2e/ 下的 .ts / .tsx / .mts / .cts / .js / .mjs / .cjs（e2e 用 sql(`…`) 直接查库），跳过 node_modules。
// 怎么认"一条 SQL"：
//   Java：用 check-leak-baseline.mjs 的手写词法 lex（node 里没有 Java 解析器；同一个词法只写一处，认得注释、字符串、文本块、\u 转义），
//     字符串字面量和紧跟的 + 操作数连成一条（"… WHERE " + X.Y + " AND actor_id = ?" 里 X.Y、方法调用当成一个占位 ?），
//     连不起来的（先存进变量再拼）按各自那一段单独查——宁可多报。
//   e2e：用 TypeScript 编译器 API 读字符串和模板字面量（${…} 当成占位 ?），同样把 + 连起来的字面量连成一条。
//   SQL 文本本身：去掉 SQL 注释（-- / # / /* */）和引号里的字面量（'actor_type' 写在字符串里不算带了类型列），按词比较（不分大小写，a.actor_id、`actor_id` 都认）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没带类型列、类型列只在 SELECT 列表 / SQL 注释 / 引号字符串 / Java 注释里、大写和反引号、表别名、JOIN … ON 里、子查询里、
//     拆成几段字面量拼接、中间夹着常量或方法调用、文本块、\u 转义拼出的列名、e2e 模板字符串、e2e 的 + 拼接。
//   拦不了（只能靠审查）：列名本身是变量拼出来的（"actor" + SUFFIX）；先把条件存进 Java 变量、在别的语句里再拼（两段各查各的，只会多报不会漏报——
//     但"类型列在另一段"会误报）；不经过字符串的查法（jOOQ / Criteria，仓库里没有）；类型列写了但值不对（actor_type = 'CUSTOMER' 数员工）；
//     新加的多态列没登记进 PAIRS；main 代码里的查询（这里只扫测试）。
//   误报（换个写法）：类型列放在另一个字符串变量里再拼进来——把它们写进同一个字面量。
// 用法：node scripts/check-test-sql-type.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync, existsSync } from 'node:fs';
import { join, relative, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import ts from 'typescript';
import { lex } from './check-leak-baseline.mjs';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
/** 多态 id 列 → 它的类型列 */
export const PAIRS = [
  ['actor_id', 'actor_type'],
  ['initiator_id', 'initiator_type'],
  ['updated_by', 'updated_by_type'],
];
const TS_EXTS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.jsx', '.mjs', '.cjs'];
const COND = new Set(['where', 'on', 'having']);

const isWord = (c) => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c === '_' || c === '$' || c > '\u007f';

/** SQL 文本 → 小写的词（去掉注释和引号里的字面量；反引号里的当标识符） */
export function sqlWords(sql) {
  const words = [];
  let i = 0;
  let cur = '';
  const flush = () => {
    if (cur) words.push(cur.toLowerCase());
    cur = '';
  };
  while (i < sql.length) {
    const c = sql[i];
    if (c === '-' && sql[i + 1] === '-') {
      flush();
      while (i < sql.length && sql[i] !== '\n') i++;
    } else if (c === '#') {
      flush();
      while (i < sql.length && sql[i] !== '\n') i++;
    } else if (c === '/' && sql[i + 1] === '*') {
      flush();
      const e = sql.indexOf('*/', i + 2);
      i = e < 0 ? sql.length : e + 2;
    } else if (c === "'" || c === '"') {
      flush();
      let j = i + 1;
      while (j < sql.length) {
        if (sql[j] === '\\') j += 2;
        else if (sql[j] === c && sql[j + 1] === c) j += 2;
        else if (sql[j] === c) break;
        else j++;
      }
      i = j + 1;
    } else if (c === '`') {
      flush();
      const e = sql.indexOf('`', i + 1);
      const end = e < 0 ? sql.length : e;
      words.push(sql.slice(i + 1, end).toLowerCase());
      i = end + 1;
    } else if (isWord(c)) {
      cur += c;
      i++;
    } else {
      flush();
      i++;
    }
  }
  flush();
  return words;
}

/** 一条 SQL 的问题：[说明]；不是 SQL / 没有条件部分 → [] */
export function sqlProblems(sql) {
  const w = sqlWords(sql);
  const at = w.findIndex((x) => COND.has(x));
  if (at < 0) return [];
  const cond = new Set(w.slice(at + 1));
  const out = [];
  for (const [id, type] of PAIRS) {
    if (cond.has(id) && !cond.has(type)) out.push(`按 ${id} 找行没带 ${type}（${id} 里有客户 id 也有员工 id，两套自增会撞号），条件里加上 ${type} = '…'`);
  }
  return out;
}

/** Java 源码 → [{ line, sql }]：字符串字面量和 + 连起来的操作数连成一条 */
export function javaStatements(src) {
  // lex 不带行号：按 token 在源码里出现的顺序找位置太脆，这里自己再扫一遍给字符串标行号——用同一个 lex 切词，行号按"第几个字符串 token"对上
  const toks = lex(src);
  const lines = stringLines(src);
  let strIdx = 0;
  const out = [];
  for (let k = 0; k < toks.length; k++) {
    if (toks[k].t !== 'str') continue;
    const line = lines[strIdx] ?? 0;
    let text = toks[k].v;
    strIdx++;
    let j = k + 1;
    while (j < toks.length && toks[j].t === 'op' && toks[j].v === '+') {
      const x = toks[j + 1];
      if (!x) break;
      if (x.t === 'str') {
        text += x.v;
        strIdx++;
        j += 2;
      } else if (x.t === 'id' || x.t === 'num' || x.t === 'chr') {
        // 常量、变量、方法调用（a.b.c(…)）当一个占位
        j += 2;
        while (j + 1 < toks.length && toks[j].t === 'op' && toks[j].v === '.' && toks[j + 1].t === 'id') j += 2;
        if (j < toks.length && toks[j].t === 'op' && toks[j].v === '(') {
          let depth = 0;
          for (; j < toks.length; j++) {
            if (toks[j].t === 'str') strIdx++;
            if (toks[j].t === 'op' && toks[j].v === '(') depth++;
            else if (toks[j].t === 'op' && toks[j].v === ')' && --depth === 0) break;
          }
          j++;
        }
        text += ' ? ';
      } else break;
    }
    out.push({ line, sql: text });
    k = j - 1;
  }
  return out;
}

/** 每个字符串 token（含文本块）开头所在的行，顺序和 lex 出的 str token 一致（用同一套跳注释的规则） */
function stringLines(src) {
  const lines = [];
  let line = 1;
  let i = 0;
  const n = src.length;
  const adv = (to) => {
    for (; i < to && i < n; i++) if (src[i] === '\n') line++;
  };
  while (i < n) {
    const c = src[i];
    if (c === '/' && src[i + 1] === '/') {
      const e = src.indexOf('\n', i);
      adv(e < 0 ? n : e);
    } else if (c === '/' && src[i + 1] === '*') {
      const e = src.indexOf('*/', i + 2);
      adv(e < 0 ? n : e + 2);
    } else if (src.startsWith('"""', i)) {
      lines.push(line);
      const e = src.indexOf('"""', i + 3);
      adv(e < 0 ? n : e + 3);
    } else if (c === '"' || c === "'") {
      if (c === '"') lines.push(line);
      let j = i + 1;
      while (j < n && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      adv(j + 1);
    } else adv(i + 1);
  }
  return lines;
}

/** TS / JS 源码 → [{ line, sql }]：字符串、模板字面量（${…} 当占位），+ 连起来的连成一条 */
export function tsStatements(name, src) {
  const kind = name.endsWith('.tsx') ? ts.ScriptKind.TSX : name.endsWith('.jsx') ? ts.ScriptKind.JSX : ['.js', '.mjs', '.cjs'].some((x) => name.endsWith(x)) ? ts.ScriptKind.JS : ts.ScriptKind.TS;
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, kind);
  if ((sf.parseDiagnostics ?? []).length) return { error: `${name}：解析不了，这里不按容错树猜` };
  const out = [];
  const text = (n) => {
    if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) return n.text;
    if (ts.isTemplateExpression(n)) return n.head.text + n.templateSpans.map((s) => ' ? ' + s.literal.text).join('');
    if (ts.isParenthesizedExpression(n)) return text(n.expression);
    if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.PlusToken) {
      const l = text(n.left);
      const r = text(n.right);
      if (l === null && r === null) return null;
      return (l ?? ' ? ') + (r ?? ' ? ');
    }
    return null;
  };
  const visit = (n) => {
    // + 连起来的整串只在最外层查一次
    const inner = n.parent && ts.isBinaryExpression(n.parent) && n.parent.operatorToken.kind === ts.SyntaxKind.PlusToken && text(n.parent) !== null;
    const t = inner ? null : text(n);
    if (t !== null) out.push({ line: sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1, sql: t });
    ts.forEachChild(n, visit);
  };
  visit(sf);
  return { items: out };
}

function walk(dir, pred, acc = []) {
  if (!existsSync(dir)) return acc;
  for (const e of readdirSync(dir)) {
    if (e === 'node_modules') continue;
    const p = join(dir, e);
    if (statSync(p).isDirectory()) walk(p, pred, acc);
    else if (pred(p)) acc.push(p);
  }
  return acc;
}

/** 一个文件的问题 */
export function checkFile(name, src) {
  const problems = [];
  if (name.endsWith('.java')) {
    for (const s of javaStatements(src)) for (const why of sqlProblems(s.sql)) problems.push(`${name}:${s.line}：${why}`);
    return problems;
  }
  const r = tsStatements(name, src);
  if (r.error) return [r.error];
  for (const s of r.items) for (const why of sqlProblems(s.sql)) problems.push(`${name}:${s.line}：${why}`);
  return problems;
}

export function checkRepo(root = ROOT) {
  const java = join(root, 'crm-app/src/test');
  const e2e = join(root, 'e2e');
  if (!existsSync(java)) return ['找不到 crm-app/src/test/'];
  if (!existsSync(e2e)) return ['找不到 e2e/'];
  const files = [...walk(java, (p) => p.endsWith('.java')), ...walk(e2e, (p) => TS_EXTS.some((x) => p.endsWith(x)))];
  const problems = [];
  for (const f of files.sort()) problems.push(...checkFile(relative(root, f), readFileSync(f, 'utf8')));
  return problems;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const problems = checkRepo();
  if (problems.length) {
    console.error(`测试里按多态 id 列找行要带类型列，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('测试里按 actor_id / initiator_id / updated_by 找行的 SQL 都带了类型列');
}
