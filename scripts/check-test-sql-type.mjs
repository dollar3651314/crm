#!/usr/bin/env node
// 测试里按"多态 id 列"找行要带类型列（C165 ③：《计数断言范围过宽 / 撞号》同类第 3 次——
//   ① B1 ApprovalCenterTest 按 approval.initiator_id 数风控员工发起的单，没带 initiator_type，客户发起的 KYC 单 initiator_id 是客户 id，撞上员工 id；
//   ② 同上第 2 次升了研发交付前清单"按 id 列计数先看有没有配套的类型列"；
//   ③ 第 2 批后台客户页面 StaffPageTest 按 audit_log.actor_id 数财务员工的审计，没带 actor_type，客户发起的改杠杆审计撞号（单独跑绿、全量跑红）。
//   第 3 次改成这个机器检查）。CI basic 跑。
//
// 规则（PR #45 审查 🔴1 后改成"按出现处"查，不再只看带 WHERE 的那一段）：
//   多态 id 列和它的类型列：actor_id → actor_type（audit_log）、initiator_id → initiator_type（approval）、updated_by → updated_by_type（customer）。
//   任何字符串字面量（连上 + 拼接、同文件 final String / const 常量、String.format / formatted 的 %s、e2e 的模板字面量和 [...].join(…) 之后）里，
//   id 列前后紧挨着比较（= < > <> != <=> IN NOT IS LIKE BETWEEN REGEXP）就算"按它找行"（UPDATE … SET actor_id = ? 赋值不算）：
//   ① 这段是完整的 SQL（有 SELECT / UPDATE / DELETE，或在括号里的子查询）：同一层（同一个 SELECT，子查询单独算一层）必须有类型列的比较；
//   ② 这段只是片段（" AND actor_id = ?"、帮手参数 "actor_id = 5"、q += …、append(…)）：同一个方法体（e2e 是同一个函数；类成员 / 顶层常量算整个文件）里
//      必须有类型列的比较，否则报。SELECT 列表里读出 actor_id、单独一个 "actor_id" 字面量（rs.getLong("actor_id")）不算按它找行。
// 扫哪些文件：crm-app/src/test/ 下的 .java（Java 测试）、e2e/ 下的 .ts / .tsx / .mts / .cts / .js / .mjs / .cjs（e2e 用 sql(`…`) 直接查库），跳过 node_modules。
// 怎么认"一条 SQL"：
//   Java：用 check-leak-baseline.mjs 的手写词法 lex（node 里没有 Java 解析器；同一个词法只写一处，认得注释、字符串、文本块、\u 转义），
//     字符串字面量和紧跟的 + 操作数连成一条；同文件 final String 常量（常量里再引用常量也展开；同名定义不止一种就不展开）代进去，别的变量、方法调用当成一个占位 ?；
//     String.format("…%s…", 参数) 和 "…".formatted(参数) 把能算出来的参数代进 %s。方法体按大括号算（类、接口、枚举、record、匿名类的大括号不算方法体）。
//   e2e：用 TypeScript 编译器 API 读字符串和模板字面量（${…} 能算出来就代进去，算不出来当占位 ?），+ 拼接、同文件 const 常量、[…].join(分隔符) 连成一条。
//   SQL 文本本身：去掉 SQL 注释（-- / # / /* */）和引号里的字面量（'actor_type' 写在字符串里不算带了类型列），按词比较（不分大小写，a.actor_id、`actor_id` 都认），
//     括号里第一个词是 SELECT 的算一层子查询。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：没带类型列、类型列只在 SELECT 列表 / SQL 注释 / 引号字符串 / Java 注释里、大写和反引号、表别名、JOIN … ON 里、子查询里、
//     子查询按 id 找而外层带类型列、拆成几段字面量拼接、中间夹着常量或方法调用、同文件常量、文本块、\u 转义拼出的列名、帮手方法传条件片段、
//     q += 片段、StringBuilder.append 片段、String.format 的 %s、e2e 模板字符串、e2e 的 + 拼接（中间夹变量）、e2e 的 [...].join(' ')。
//   拦不了（只能靠审查）：列名本身是变量或别的文件的常量拼出来的（"actor" + SUFFIX）；单独一个 "actor_id" 字面量被当列名传给自己写的拼 SQL 的帮手
//     （String.format 以外）；片段在一个方法、类型列比较在同一个方法的另一条 SQL 里（按方法体算，会放过）；不经过字符串的查法（jOOQ / Criteria，仓库里没有）；
//     类型列写了但值不对（actor_type = 'CUSTOMER' 数员工）；元组写法 (actor_type, actor_id) IN (…)（会多报）；新加的多态列没登记进 PAIRS；main 代码里的查询（这里只扫测试）。
//   误报（换个写法，不许开豁免）：完整 SQL 里类型列放在另一个字符串变量里再拼进来——把它们写进同一个字面量或同文件常量。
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
const COMPARE_WORDS = new Set(['in', 'is', 'not', 'like', 'between', 'regexp', 'rlike']);
const COMPARE_OPS = new Set(['=', '<', '>', '!']);
const COMPLETE = new Set(['select', 'update', 'delete']);

const isWord = (c) => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c === '_' || c === '$' || c > '\u007f';

/** SQL 文本 → 记号：{ w: 小写的词 } 或 { op: 一个符号字符 }（去掉注释和引号里的字面量；引号字面量留一个 { lit: true }；反引号里的当标识符） */
export function sqlTokens(sql) {
  const toks = [];
  let i = 0;
  let cur = '';
  const flush = () => {
    if (cur) toks.push({ w: cur.toLowerCase() });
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
      toks.push({ lit: true });
      i = j + 1;
    } else if (c === '`') {
      flush();
      const e = sql.indexOf('`', i + 1);
      const end = e < 0 ? sql.length : e;
      toks.push({ w: sql.slice(i + 1, end).toLowerCase() });
      i = end + 1;
    } else if (isWord(c)) {
      cur += c;
      i++;
    } else {
      flush();
      if (c.trim()) toks.push({ op: c });
      i++;
    }
  }
  flush();
  return toks;
}

/** 只要词（老接口，测试用） */
export function sqlWords(sql) {
  return sqlTokens(sql).filter((t) => t.w !== undefined).map((t) => t.w);
}

/**
 * 分析一段 SQL：
 *   uses：[{ col, scope, complete }]——按 id 列找行的出现处（scope 是第几层 SELECT，complete 表示这一层是完整 SQL）；
 *   types：Map<scope, Set<类型列>>——每一层里做了比较的类型列；anyTypes：整段里做了比较的类型列。
 */
export function analyzeSql(sql) {
  const toks = sqlTokens(sql);
  const scopeOf = [];
  const stack = [0];
  let next = 1;
  for (let k = 0; k < toks.length; k++) {
    const t = toks[k];
    if (t.op === '(') {
      scopeOf.push(stack[stack.length - 1]);
      const nx = toks[k + 1];
      stack.push(nx && nx.w === 'select' ? next++ : stack[stack.length - 1]);
    } else if (t.op === ')') {
      if (stack.length > 1) stack.pop();
      scopeOf.push(stack[stack.length - 1]);
    } else scopeOf.push(stack[stack.length - 1]);
  }
  // 每一层当前在哪个子句：set 里的 = 是赋值
  const clause = new Map();
  const inSet = [];
  for (let k = 0; k < toks.length; k++) {
    const t = toks[k];
    const sc = scopeOf[k];
    if (t.w === 'set') clause.set(sc, 'set');
    else if (t.w === 'update' && k > 0 && toks[k - 1].w === 'key') clause.set(sc, 'set');
    else if (t.w && ['where', 'on', 'having', 'select', 'from', 'values', 'join', 'group', 'order', 'limit', 'into'].includes(t.w)) clause.set(sc, t.w);
    inSet.push(clause.get(sc) === 'set');
  }
  const compared = (k) => {
    const nx = toks[k + 1];
    const pv = toks[k - 1];
    if (nx && (COMPARE_OPS.has(nx.op) || COMPARE_WORDS.has(nx.w))) return true;
    if (pv && COMPARE_OPS.has(pv.op)) return true;
    return false;
  };
  const completeScopes = new Set();
  for (let k = 0; k < toks.length; k++) if (COMPLETE.has(toks[k].w)) completeScopes.add(scopeOf[k]);
  const uses = [];
  const types = new Map();
  const anyTypes = new Set();
  for (let k = 0; k < toks.length; k++) {
    const t = toks[k];
    if (t.w === undefined || inSet[k] || !compared(k)) continue;
    for (const [id, type] of PAIRS) {
      if (t.w === id) uses.push({ col: id, scope: scopeOf[k], complete: scopeOf[k] > 0 || completeScopes.has(scopeOf[k]) });
      if (t.w === type) {
        if (!types.has(scopeOf[k])) types.set(scopeOf[k], new Set());
        types.get(scopeOf[k]).add(type);
        anyTypes.add(type);
      }
    }
  }
  return { uses, types, anyTypes };
}

const typeOf = (id) => PAIRS.find((p) => p[0] === id)[1];
const whyComplete = (id) => `按 ${id} 找行没带 ${typeOf(id)}（${id} 里有客户 id 也有员工 id，两套自增会撞号），同一层条件里加上 ${typeOf(id)} = '…'`;
const whyFragment = (id) => `SQL 片段按 ${id} 找行，同一个方法里没有 ${typeOf(id)} 的条件（${id} 里有客户 id 也有员工 id，两套自增会撞号），把 ${typeOf(id)} = '…' 写进同一条 SQL`;

/** 一条 SQL 单独看的问题（片段也要求自己带类型列）：[说明] */
export function sqlProblems(sql) {
  const a = analyzeSql(sql);
  const out = new Set();
  for (const u of a.uses) {
    const ok = u.complete ? a.types.get(u.scope)?.has(typeOf(u.col)) : a.anyTypes.has(typeOf(u.col));
    if (!ok) out.add(u.complete ? whyComplete(u.col) : whyFragment(u.col));
  }
  return [...out];
}

/** 一组 { line, unit, sql } → 问题：完整 SQL 按同一层查，片段按同一个 unit 里有没有类型列比较查 */
function unitProblems(name, items) {
  const unitTypes = new Map();
  const analyzed = items.map((s) => ({ ...s, a: analyzeSql(s.sql) }));
  for (const s of analyzed) {
    if (!unitTypes.has(s.unit)) unitTypes.set(s.unit, new Set());
    for (const t of s.a.anyTypes) unitTypes.get(s.unit).add(t);
  }
  const problems = [];
  for (const s of analyzed) {
    const seen = new Set();
    for (const u of s.a.uses) {
      const type = typeOf(u.col);
      const ok = u.complete ? s.a.types.get(u.scope)?.has(type) : s.a.anyTypes.has(type) || unitTypes.get(s.unit).has(type);
      const why = u.complete ? whyComplete(u.col) : whyFragment(u.col);
      if (!ok && !seen.has(why)) {
        seen.add(why);
        problems.push(`${name}:${s.line}：${why}`);
      }
    }
  }
  return problems;
}

/** Java 的 %s / %1$s / %-10s / %d …：依次（或按 n$ 指定）代入参数；%% → %，%n → 换行（手写，不用正则：check-checks 要求） */
function applyFormat(fmt, args) {
  let out = '';
  let n = 0;
  for (let i = 0; i < fmt.length; i++) {
    if (fmt[i] !== '%') {
      out += fmt[i];
      continue;
    }
    let j = i + 1;
    let digits = '';
    while (fmt[j] >= '0' && fmt[j] <= '9') digits += fmt[j++];
    let pos = null;
    if (fmt[j] === '$' && digits) {
      pos = Number(digits) - 1;
      j++;
    }
    while ('-#+ 0,(.'.includes(fmt[j]) || (fmt[j] >= '0' && fmt[j] <= '9')) {
      if (fmt[j] === undefined) break;
      j++;
    }
    const conv = fmt[j];
    if (conv === undefined) {
      out += fmt.slice(i);
      break;
    }
    if (conv === '%') out += '%';
    else if (conv === 'n') out += '\n';
    else out += args[pos ?? n++] ?? ' ? ';
    i = j;
  }
  return out;
}

/** Java：每个 token 属于哪个"方法体"（unit）；类成员那一层算整个文件 'F' */
function javaUnits(toks) {
  const units = new Array(toks.length).fill('F');
  const stack = []; // 'class' | 'code'
  let unit = 'F';
  let next = 0;
  for (let k = 0; k < toks.length; k++) {
    const t = toks[k];
    if (t.t === 'op' && t.v === '{') {
      let kind = 'code';
      let b = k - 1;
      for (; b >= 0; b--) {
        const x = toks[b];
        if (x.t === 'op' && (x.v === ';' || x.v === '{' || x.v === '}')) break;
        if (x.t === 'id' && ['class', 'interface', 'enum', 'record'].includes(x.v)) kind = 'class';
      }
      if (kind === 'code' && toks[k - 1]?.v === ')') {
        // 匿名类：new X(…) {
        let d = 0;
        let m = k - 1;
        for (; m >= 0; m--) {
          if (toks[m].v === ')') d++;
          else if (toks[m].v === '(' && --d === 0) break;
        }
        let q = m - 1;
        while (q >= 1 && toks[q].t === 'id' && toks[q - 1].v === '.') q -= 2;
        if (q >= 1 && toks[q].t === 'id' && toks[q - 1].t === 'id' && toks[q - 1].v === 'new') kind = 'class';
      }
      const inCode = stack.includes('code') && stack[stack.length - 1] !== 'class';
      if (kind === 'code' && !inCode) unit = `M${next++}`;
      stack.push(kind);
      units[k] = unit;
      continue;
    }
    if (t.t === 'op' && t.v === '}') {
      const kind = stack.pop();
      units[k] = unit;
      const inCode = stack.length > 0 && stack[stack.length - 1] === 'code';
      if (kind === 'code' && !inCode) unit = 'F';
      if (kind === 'class') {
        // 回到外层：外层是方法体就接着用它
        unit = 'F';
        for (let b = k - 1, d = 0; b >= 0; b--) {
          /* 找外层 code 块开头的 unit */
          if (toks[b].v === '}') d++;
          else if (toks[b].v === '{') {
            if (d === 0) {
              if (stack[stack.length - 1] === 'code') unit = units[b];
              break;
            }
            d--;
          }
        }
      }
      continue;
    }
    units[k] = unit;
  }
  return units;
}

/** 同文件 final String 常量：名字 → 文本（同名不止一种文本就不要） */
function javaConstants(toks) {
  const defs = new Map();
  const bad = new Set();
  for (let pass = 0; pass < 4; pass++) {
    for (let k = 0; k + 3 < toks.length; k++) {
      if (!(toks[k].t === 'id' && toks[k].v === 'final')) continue;
      let j = k + 1;
      while (j < toks.length && toks[j].t === 'id' && ['static', 'private', 'public', 'protected'].includes(toks[j].v)) j++;
      if (!(toks[j]?.t === 'id' && toks[j].v === 'String' && toks[j + 1]?.t === 'id' && toks[j + 2]?.v === '=')) continue;
      const name = toks[j + 1].v;
      const r = javaExpr(toks, j + 3, defs);
      if (r.text === null || toks[r.end]?.v !== ';') continue;
      if (pass === 3 && defs.has(name) && defs.get(name) !== r.text) bad.add(name);
      defs.set(name, r.text);
    }
  }
  for (const b of bad) defs.delete(b);
  return defs;
}

/** 从 k 起读一个 + 连起来的字符串表达式：{ text（没有字符串也没有常量就是 null）, end（下一个 token）, strs（用到的字符串 token 下标） } */
function javaExpr(toks, k, consts) {
  let text = '';
  let any = false;
  const strs = [];
  let j = k;
  for (;;) {
    const x = toks[j];
    if (!x) break;
    if (x.t === 'str') {
      text += x.v;
      any = true;
      strs.push(j);
      j++;
    } else if (x.t === 'id' || x.t === 'num' || x.t === 'chr') {
      let last = x.v;
      j++;
      while (j + 1 < toks.length && toks[j].t === 'op' && toks[j].v === '.' && toks[j + 1].t === 'id') {
        last = toks[j + 1].v;
        j += 2;
      }
      let call = false;
      if (j < toks.length && toks[j].t === 'op' && toks[j].v === '(') {
        call = true;
        let depth = 0;
        for (; j < toks.length; j++) {
          if (toks[j].t === 'op' && toks[j].v === '(') depth++;
          else if (toks[j].t === 'op' && toks[j].v === ')' && --depth === 0) break;
        }
        j++;
      }
      if (!call && x.t === 'id' && consts && consts.has(last)) {
        text += consts.get(last);
        any = true;
      } else text += ' ? ';
    } else break;
    if (toks[j]?.t === 'op' && toks[j].v === '+' && toks[j + 1]?.v !== '=' && toks[j + 1]?.v !== '+') j++;
    else break;
  }
  return { text: any ? text : null, end: j, strs };
}

/** Java 源码 → [{ line, unit, sql }]：字符串字面量和 + 连起来的操作数连成一条；常量代入；format 的 %s 代入 */
export function javaStatements(src) {
  const toks = lex(src);
  const lines = stringLines(src);
  const strLine = new Map();
  let si = 0;
  for (let k = 0; k < toks.length; k++) if (toks[k].t === 'str') strLine.set(k, lines[si++] ?? 0);
  const units = javaUnits(toks);
  const consts = javaConstants(toks);
  const used = new Set();
  const out = [];
  for (let k = 0; k < toks.length; k++) {
    if (toks[k].t !== 'str' || used.has(k)) continue;
    // 前面紧挨着 常量 + 的，从常量开始读
    let from = k;
    while (from >= 2 && toks[from - 1].v === '+' && toks[from - 2].t === 'id' && consts.has(toks[from - 2].v) && toks[from - 3]?.v !== '.') from -= 2;
    const r = javaExpr(toks, from, consts);
    for (const s of r.strs) used.add(s);
    let text = r.text;
    // String.format("…", 参数…) / "…".formatted(参数…)
    let argsAt = -1;
    if (toks[from - 1]?.v === '(' && toks[from - 2]?.t === 'id' && toks[from - 2].v === 'format' && toks[r.end]?.v === ',') argsAt = r.end + 1;
    else if (toks[r.end]?.v === '.' && toks[r.end + 1]?.v === 'formatted' && toks[r.end + 2]?.v === '(') argsAt = r.end + 3;
    if (argsAt >= 0) {
      const args = [];
      let j = argsAt;
      while (j < toks.length) {
        // 一个参数：到同层的逗号或右括号为止；整段正好是字符串表达式才代进去
        let e = j;
        for (let d = 0; e < toks.length; e++) {
          const v = toks[e].t === 'op' ? toks[e].v : '';
          if (v === '(') d++;
          else if (v === ')' && d-- === 0) break;
          else if (v === ',' && d === 0) break;
        }
        const a = javaExpr(toks, j, consts);
        args.push(a.end === e && a.text !== null ? a.text : ' ? ');
        j = e;
        if (toks[j]?.v === ',') j++;
        else break;
      }
      text = applyFormat(text, args);
    }
    out.push({ line: strLine.get(k) ?? 0, unit: units[k], sql: text });
  }
  return out;
}

/**
 * 只由同文件常量拼起来的表达式（一个字符串字面量都没有，例如 V_COLS + BY_PLAN + marks(n) + ACTIVE + LOCK）→ [{ line, sql }]。
 * javaStatements 从字符串字面量起读，读不到这种；check-lock-index.mjs 用。line 是表达式前面最近一个字符串字面量的行（没有就是 0），只作提示。
 */
export function javaConstantExprs(src) {
  const toks = lex(src);
  const lines = stringLines(src);
  const consts = javaConstants(toks);
  const out = [];
  let si = 0;
  let line = 0;
  for (let k = 0; k < toks.length; k++) {
    if (toks[k].t === 'str') line = lines[si++] ?? line;
    const x = toks[k];
    if (x.t !== 'id' || !consts.has(x.v) || toks[k - 1]?.v === '.' || toks[k - 1]?.v === '+' || toks[k + 1]?.v !== '+') continue;
    const r = javaExpr(toks, k, consts);
    if (r.text !== null) out.push({ line, sql: r.text });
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

/** TS / JS 源码 → [{ line, unit, sql }]：字符串、模板字面量、+ 拼接、同文件 const 常量、[…].join(…) 连成一条 */
export function tsStatements(name, src) {
  const kind = name.endsWith('.tsx') ? ts.ScriptKind.TSX : name.endsWith('.jsx') ? ts.ScriptKind.JSX : ['.js', '.mjs', '.cjs'].some((x) => name.endsWith(x)) ? ts.ScriptKind.JS : ts.ScriptKind.TS;
  const sf = ts.createSourceFile(name, src, ts.ScriptTarget.Latest, true, kind);
  if ((sf.parseDiagnostics ?? []).length) return { error: `${name}：解析不了，这里不按容错树猜` };
  // 同文件 const 常量（同名不止一个就不展开）
  const decls = new Map();
  const dup = new Set();
  const collect = (n) => {
    if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.initializer && ts.isVariableDeclarationList(n.parent) && n.parent.flags & ts.NodeFlags.Const) {
      if (decls.has(n.name.text)) dup.add(n.name.text);
      decls.set(n.name.text, n.initializer);
    }
    ts.forEachChild(n, collect);
  };
  collect(sf);
  for (const d of dup) decls.delete(d);
  const consumed = new Set();
  const text = (n, depth = 0, mark = null) => {
    if (depth > 8) return null;
    const sub = (x) => text(x, depth + 1, mark);
    if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) {
      mark?.add(n);
      return n.text;
    }
    if (ts.isTemplateExpression(n)) {
      mark?.add(n);
      return n.head.text + n.templateSpans.map((s) => (sub(s.expression) ?? ' ? ') + s.literal.text).join('');
    }
    if (ts.isParenthesizedExpression(n) || ts.isAsExpression(n) || ts.isNonNullExpression(n)) return sub(n.expression);
    if (ts.isIdentifier(n)) {
      const init = decls.get(n.text);
      return init ? text(init, depth + 1, null) : null;
    }
    if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.PlusToken) {
      const l = sub(n.left);
      const r = sub(n.right);
      if (l === null && r === null) return null;
      return (l ?? ' ? ') + (r ?? ' ? ');
    }
    if (ts.isCallExpression(n) && ts.isPropertyAccessExpression(n.expression) && n.expression.name.text === 'join' && ts.isArrayLiteralExpression(n.expression.expression)) {
      const parts = n.expression.expression.elements.map((e) => sub(e));
      if (parts.every((x) => x === null)) return null;
      const sep = n.arguments.length ? sub(n.arguments[0]) ?? ' ' : ',';
      return parts.map((x) => x ?? ' ? ').join(sep);
    }
    return null;
  };
  const unitOf = (n) => {
    for (let p = n.parent; p; p = p.parent) {
      if (ts.isFunctionLike(p) && 'body' in p && p.body) return `F${p.pos}`;
    }
    return 'file';
  };
  const out = [];
  const visit = (n) => {
    if (!consumed.has(n) && (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n) || ts.isTemplateExpression(n) || ts.isBinaryExpression(n) || ts.isCallExpression(n))) {
      const mark = new Set();
      const t = text(n, 0, mark);
      if (t !== null && [...mark].some((m) => !consumed.has(m))) {
        for (const m of mark) consumed.add(m);
        out.push({ line: sf.getLineAndCharacterOfPosition(n.getStart(sf)).line + 1, unit: unitOf(n), sql: t });
      }
    }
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
  if (name.endsWith('.java')) return unitProblems(name, javaStatements(src));
  const r = tsStatements(name, src);
  if (r.error) return [r.error];
  return unitProblems(name, r.items);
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
