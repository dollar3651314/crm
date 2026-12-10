#!/usr/bin/env node
// 机器检查 M8：审计日志的动作都有中英对照（PR #18 产品审查 🔴1：英文界面照样显示"重置 2FA / 驳回 / 释放"，对象显示 staff · 12）。
// 后台审计页按 web/admin/src/config/auditLabels.json 把库里的动作原文、对象类型翻成当前语言；新加一种动作忘了登记，页面就退回原文 + 灰字"原始值"。
// 这个检查不让它发生：扫 crm-app/src/main/java 里每一处 new Audit.Entry(…)，取第 5 个参数（动作）和第 3 个参数（对象类型），
// 静态算出所有可能的值，每个都要在对照表里有非空的 zh、en。
//
// 认得出的写法（算得出值）：字符串字面量；本文件或别的类的 static final String 常量（Cls.NAME 按类名找文件）；
//   本文件里的变量，只要它每一处赋值都算得出（例如 if/else 里分别 action = "…"）；三目运算 a ? "x" : "y"（两边都算）；对象类型可以是 null。
// 算不出就报（宁可多报）：字符串拼接（"释放" + x）、调方法（name(x)）、方法参数、别处传进来的变量、找不到的常量、同名类不止一个。
// 只看"是审计的 Entry"：文件 import 了 app.crm.common.audit.Audit.Entry 或 Audit.*，或者写成 Audit.Entry / 全限定名，或者文件就在 app.crm.common.audit 包里；
//   别的叫 Entry 的类（Map.Entry 之类）不管。注释先去掉（注释里的 new Entry( 不算），字符串原样留着。
// 另外核对：对照表 sensitive 和 Audit.java 的 SENSITIVE 一致（页面按它把敏感字段的改前写"—"、改后写"已改"）。
//
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：拼接、别的类的常量没登记、新动作没登记、只登记了 zh、调方法、变量有一处赋值算不出、三目有一边没登记、
//     全限定名 new app.crm.common.audit.Audit.Entry(、通配 import、注释里藏 / 字符串里的括号逗号搅乱参数切分、对象类型没登记、sensitive 不一致。
//   拦不了（只能靠审查）：用反射或别的类间接造 Entry（例如在别的模块写一个工厂方法，参数传动作——工厂方法里的 new Entry( 会因为"方法参数算不出"被报，
//     但如果工厂方法放在 crm-app/src/main/java 以外就看不到）；Audit.write 以外的方式往 audit_log 写（AuditAppendOnlyTest 管只增，AuditScopeTest 管只在 AuditQuery 里读）；
//     对照表里的英文写得对不对、中文是不是人话。
// 用法：node scripts/check-audit-labels.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, basename } from 'node:path';
import { fileURLToPath } from 'node:url';

export const JAVA_ROOT = 'crm-app/src/main/java';
export const LABELS = 'web/admin/src/config/auditLabels.json';
export const AUDIT_JAVA = 'crm-app/src/main/java/app/crm/common/audit/Audit.java';

/** 去掉注释，字符串、字符字面量原样留着（文本块 """ 也认） */
export function stripComments(src) {
  let out = '';
  let i = 0;
  while (i < src.length) {
    const c = src[i];
    const n = src[i + 1];
    if (c === '/' && n === '/') {
      while (i < src.length && src[i] !== '\n') i++;
    } else if (c === '/' && n === '*') {
      const e = src.indexOf('*/', i + 2);
      const end = e < 0 ? src.length : e + 2;
      out += src.slice(i, end).replace(/[^\n]/g, ' ');
      i = end;
    } else if (src.startsWith('"""', i)) {
      const e = src.indexOf('"""', i + 3);
      const end = e < 0 ? src.length : e + 3;
      out += src.slice(i, end);
      i = end;
    } else if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < src.length && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      out += src.slice(i, j + 1);
      i = j + 1;
    } else {
      out += c;
      i++;
    }
  }
  return out;
}

/** 从 open（指向左括号）开始，按括号配对切出顶层参数；字符串里的括号、逗号不算 */
export function splitArgs(src, open) {
  const args = [];
  let depth = 0;
  let cur = '';
  for (let i = open; i < src.length; i++) {
    const c = src[i];
    if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < src.length && src[j] !== c) j += src[j] === '\\' ? 2 : 1;
      cur += src.slice(i, j + 1);
      i = j;
      continue;
    }
    if (c === '(' || c === '[' || c === '{') {
      depth++;
      if (depth === 1) continue;
    } else if (c === ')' || c === ']' || c === '}') {
      depth--;
      if (depth === 0) {
        args.push(cur.trim());
        return args;
      }
    } else if (c === ',' && depth === 1) {
      args.push(cur.trim());
      cur = '';
      continue;
    }
    cur += c;
  }
  return null;
}

/** 顶层（括号、字符串外）按某个字符切 */
function topLevel(expr, ch) {
  const parts = [];
  let depth = 0;
  let cur = '';
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < expr.length && expr[j] !== c) j += expr[j] === '\\' ? 2 : 1;
      cur += expr.slice(i, j + 1);
      i = j;
      continue;
    }
    if ('([{'.includes(c)) depth++;
    if (')]}'.includes(c)) depth--;
    if (c === ch && depth === 0) {
      parts.push(cur);
      cur = '';
      continue;
    }
    cur += c;
  }
  parts.push(cur);
  return parts;
}

function unquote(lit) {
  return JSON.parse(lit.replace(/\\'/g, "'"));
}

/**
 * 算出表达式所有可能的字符串值：{ values: [...], error: '…' | null }。files 是 路径 → 去了注释的源码；file 是当前文件。
 */
export function resolve(expr, file, files, seen = new Set(), allowNull = false) {
  const e = expr.trim().replace(/^\((.*)\)$/s, '$1').trim();
  if (e === 'null') return allowNull ? { values: [], error: null } : { values: [], error: '动作不能是 null' };
  if (/^"(?:[^"\\]|\\.)*"$/.test(e)) return { values: [unquote(e)], error: null };
  if (topLevel(e, '+').length > 1) return { values: [], error: `拼接出来的值算不出：${e}` };
  const q = topLevel(e, '?');
  if (q.length === 2) {
    const ab = topLevel(q[1], ':');
    if (ab.length !== 2) return { values: [], error: `三目算不出：${e}` };
    const a = resolve(ab[0], file, files, seen, allowNull);
    const b = resolve(ab[1], file, files, seen, allowNull);
    return { values: [...a.values, ...b.values], error: a.error ?? b.error };
  }
  if (q.length > 2) return { values: [], error: `嵌套三目算不出：${e}` };
  const key = `${file}#${e}`;
  if (seen.has(key)) return { values: [], error: `循环引用：${e}` };
  seen.add(key);
  let m = /^([A-Z]\w*)\.([A-Z_][A-Z0-9_]*)$/.exec(e);
  if (m) {
    const hits = Object.keys(files).filter((f) => basename(f) === `${m[1]}.java`);
    if (hits.length !== 1) return { values: [], error: `找不到唯一的 ${m[1]}.java（${hits.length} 个）：${e}` };
    return constant(m[2], hits[0], files, seen, allowNull, e);
  }
  m = /^([A-Za-z_]\w*)$/.exec(e);
  if (m) {
    const name = m[1];
    const src = files[file];
    const c = new RegExp(`\\bstatic\\s+final\\s+String\\s+${name}\\s*=`).exec(src);
    if (c) return constant(name, file, files, seen, allowNull, e);
    // 局部变量：每一处赋值都要算得出（声明里的、单独的赋值）；方法参数、字段等没有赋值的算不出
    const re = new RegExp(`(?:\\bString\\s+|[;{}\\s])${name}\\s*=(?!=)\\s*([^;]+);`, 'g');
    const vals = [];
    let any = false;
    let a;
    while ((a = re.exec(src))) {
      any = true;
      const r = resolve(a[1], file, files, seen, allowNull);
      if (r.error) return { values: [], error: `变量 ${name} 有一处赋值算不出（${r.error}）` };
      vals.push(...r.values);
    }
    if (!any) return { values: [], error: `变量 ${name} 找不到赋值（方法参数、别处传进来的算不出）` };
    return { values: vals, error: null };
  }
  return { values: [], error: `算不出（调方法、表达式）：${e}` };
}

function constant(name, file, files, seen, allowNull, e) {
  const m = new RegExp(`\\bstatic\\s+final\\s+String\\s+${name}\\s*=\\s*([^;]+);`).exec(files[file]);
  if (!m) return { values: [], error: `${basename(file)} 里没有常量 ${name}：${e}` };
  return resolve(m[1], file, files, seen, allowNull);
}

/** 这个文件里的 new Entry( 是不是审计的 Entry */
function auditEntryCalls(path, src) {
  const out = [];
  const importsEntry = /import\s+app\.crm\.common\.audit\.Audit\.(?:Entry|\*)\s*;/.test(src) || /^\s*package\s+app\.crm\.common\.audit\s*;/m.test(src);
  const re = /new\s+((?:[\w$]+\.)*)Entry\s*\(/g;
  let m;
  while ((m = re.exec(src))) {
    const q = m[1];
    const isAudit = q === '' ? importsEntry : /(?:^|\.)Audit\.$/.test(q) && (q === 'Audit.' || q === 'app.crm.common.audit.Audit.');
    if (!isAudit) continue;
    out.push({ index: m.index, open: m.index + m[0].length - 1 });
  }
  return out;
}

function line(src, idx) {
  return src.slice(0, idx).split('\n').length;
}

/** files：路径 → 原始源码；labels：对照表；auditJava：Audit.java 源码（核对 sensitive）。返回问题列表和找到的动作 */
export function check(files, labels, auditJava) {
  const clean = {};
  for (const [p, s] of Object.entries(files)) clean[p] = stripComments(s);
  const problems = [];
  const actions = new Set();
  let calls = 0;
  const has = (o, k) => o && Object.hasOwn(o, k) && typeof o[k]?.zh === 'string' && o[k].zh.trim() && typeof o[k]?.en === 'string' && o[k].en.trim();
  for (const [p, src] of Object.entries(clean)) {
    for (const c of auditEntryCalls(p, src)) {
      calls++;
      const where = `${p}:${line(src, c.index)}`;
      const args = splitArgs(src, c.open);
      if (!args || args.length !== 11) {
        problems.push(`${where}：new Entry( 的参数切不出 11 个（${args ? args.length : '括号不配对'}）`);
        continue;
      }
      const a = resolve(args[4], p, clean);
      if (a.error) problems.push(`${where}：动作 ${a.error}——动作要写成字符串字面量或常量，好让对照表核得上`);
      for (const v of a.values) {
        actions.add(v);
        if (!has(labels.actions, v)) problems.push(`${where}：动作「${v}」在 ${LABELS} 的 actions 里没有 zh、en`);
      }
      const t = resolve(args[2], p, clean, new Set(), true);
      if (t.error) problems.push(`${where}：对象类型 ${t.error}`);
      for (const v of t.values) if (!has(labels.objectTypes, v)) problems.push(`${where}：对象类型「${v}」在 ${LABELS} 的 objectTypes 里没有 zh、en`);
    }
  }
  if (calls === 0) problems.push(`在 ${JAVA_ROOT} 里一处 new Audit.Entry( 都没找到（路径写错了？）`);
  const s = /SENSITIVE\s*=\s*Set\.of\(([^)]*)\)/.exec(stripComments(auditJava ?? ''));
  if (!s) problems.push('Audit.java 里找不到 SENSITIVE = Set.of(…)');
  else {
    const java = [...s[1].matchAll(/"([^"]*)"/g)].map((x) => x[1]).sort();
    const json = [...(labels.sensitive ?? [])].sort();
    if (JSON.stringify(java) !== JSON.stringify(json)) problems.push(`对照表 sensitive ${JSON.stringify(json)} 和 Audit.SENSITIVE ${JSON.stringify(java)} 不一致`);
  }
  return { problems, actions: [...actions].sort(), calls };
}

function walk(dir, out = {}) {
  for (const n of readdirSync(dir)) {
    const p = join(dir, n);
    if (statSync(p).isDirectory()) walk(p, out);
    else if (n.endsWith('.java')) out[p] = readFileSync(p, 'utf8');
  }
  return out;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const r = check(walk(JAVA_ROOT), JSON.parse(readFileSync(LABELS, 'utf8')), readFileSync(AUDIT_JAVA, 'utf8'));
  if (r.problems.length) {
    console.error(`审计动作中英对照检查：${r.problems.length} 个问题`);
    for (const p of r.problems) console.error(`  - ${p}`);
    process.exitCode = 1;
  } else {
    console.log(`审计动作中英对照检查通过：${r.calls} 处 new Audit.Entry(，${r.actions.length} 种动作都有 zh、en`);
  }
}
