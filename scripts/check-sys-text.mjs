#!/usr/bin/env node
// 资金单的系统说明英文界面要有翻译（crm-regression-fix-b#1 第 3 项：英文模式资金记录 / 后台流水的说明还是"调账审批通过""日结 … 佣金入账"；
//   英文模式残留中文是测试经理回归 🟡4、🟡17 同类第 2 次，C165 ③ 升成机器检查）。CI basic 跑：
//   node scripts/check-sys-text.mjs
// 做法：从 crm-app/src/main/java 里 transition / transitionLocked / reason / toRestoreManual / recordPaidAfterRefund 调用的最后一个参数
//   取出说明（字符串字面量原样，变量写 X；"条件 ? "甲" : "乙"" 两种都算），带中文的每条都必须被 web/sysText.json 的某条规则整句匹配、
//   按规则翻出来（X 原样）不含中文。extraSamples 是经别的变量传进去、扫不到的说明：每条去掉 X 后的中文片段必须在 Java 源码里出现（防写错 / 后端改了没跟）。
//   另查：规则正则能编译、zh 以 ^ 开头 $ 结尾、en 不含中文；每条规则至少匹配一条说明（用不上的删掉）。
//   summaryRules（审批摘要）只查：正则、整句、英文不含中文、规则里的中文片段在 Java 源码里出现（摘要拼法分散，没做全量扫描）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：后端新加一句没有规则的说明；规则的英文里写了中文；规则写成不匹配整句；extraSamples 写了源码里没有的句子；用不上的规则。
//   拦不了（只能靠审查）：说明先拼进别的变量再经别的方法写进 fund_tx（不在上面 5 种调用里、也没登记 extraSamples）；员工手写的原因（本来就不翻）；
//     翻译写得不对（意思错）；前端某页没调 sysText（单测管门户资金记录、后台流水两处）。
// 用法：node scripts/check-sys-text.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
export const CALLS = ['.transition(', '.transitionLocked(', '.reason(', 'toRestoreManual(', 'recordPaidAfterRefund('];
const CJK = /[\u4e00-\u9fff]/;

function walk(d, o = []) {
  for (const n of readdirSync(d)) {
    const p = join(d, n);
    if (statSync(p).isDirectory()) walk(p, o);
    else if (p.endsWith('.java')) o.push(p);
  }
  return o;
}

/** src[i] 是左括号后第一个字符：返回顶层参数的源码 */
function args(src, i) {
  const out = [];
  let d = 0, cur = '', q = null;
  for (; i < src.length; i++) {
    const c = src[i];
    if (q) {
      cur += c;
      if (c === '\\') { cur += src[++i]; continue; }
      if (c === q) q = null;
      continue;
    }
    if (c === '"' || c === "'") { q = c; cur += c; continue; }
    if ('([{'.includes(c)) d++;
    if (')]}'.includes(c)) {
      if (d === 0) { out.push(cur.trim()); return out; }
      d--;
    }
    if (c === ',' && d === 0) { out.push(cur.trim()); cur = ''; continue; }
    cur += c;
  }
  return out;
}

function split(expr, sep) {
  const parts = [];
  let d = 0, cur = '', q = null;
  for (let i = 0; i < expr.length; i++) {
    const c = expr[i];
    if (q) {
      cur += c;
      if (c === '\\') { cur += expr[++i]; continue; }
      if (c === q) q = null;
      continue;
    }
    if (c === '"') { q = c; cur += c; continue; }
    if ('([{'.includes(c)) d++;
    if (')]}'.includes(c)) d--;
    if (c === sep && d === 0) { parts.push(cur.trim()); cur = ''; continue; }
    cur += c;
  }
  parts.push(cur.trim());
  return parts;
}

const LIT = /^"(?:[^"\\]|\\.)*"$/;
/** 一个表达式可能写出的说明：顶层按 + 拆；字面量原样，"c ? "甲" : "乙"" 两种，括号包着的递归，别的写 X */
export function samplesOf(expr) {
  let e = expr.trim();
  while (e.startsWith('(') && e.endsWith(')') && args(e, 1).length === 1 && args(e, 1)[0].length === e.length - 2) e = e.slice(1, -1).trim();
  // 三元运算比 + 优先级低：先按顶层 ? : 拆
  const tq = split(e, '?');
  if (tq.length >= 2) {
    const rest = tq.slice(1).join('?');
    const c = split(rest, ':');
    if (c.length >= 2) return [...new Set([...samplesOf(c[0]), ...samplesOf(c.slice(1).join(':'))])];
  }
  let alts = [''];
  for (const p of split(e, '+')) {
    let opts;
    if (LIT.test(p)) opts = [JSON.parse(p)];
    else if (p.startsWith('(') && p.endsWith(')')) opts = samplesOf(p.slice(1, -1));
    else opts = ['X'];
    alts = alts.flatMap((a) => opts.map((o) => a + o));
  }
  return [...new Set(alts.map((a) => a.replace(/X+/g, 'X')))];
}

export function javaSamples(sources) {
  const out = new Set();
  for (const src of sources) {
    for (const c of CALLS) {
      for (let i = src.indexOf(c); i >= 0; i = src.indexOf(c, i + c.length)) {
        const a = args(src, i + c.length);
        if (!a.length || a[a.length - 1] === '') continue;
        for (const s of samplesOf(a[a.length - 1])) if (CJK.test(s)) out.add(s);
      }
    }
  }
  return [...out].sort();
}

/** 按规则翻译（前端 lib/sysText.ts 同样的算法） */
export function translate(rules, s) {
  for (const r of rules) {
    const m = new RegExp(r.zh).exec(s);
    if (m) return r.en.replace(/\$(\d)/g, (_, n) => m[Number(n)] ?? '');
  }
  return null;
}

export function problems(table, sources) {
  const out = [];
  const rules = table.rules ?? [];
  for (const r of rules) {
    try {
      new RegExp(r.zh);
    } catch {
      out.push(`规则 ${r.zh}：正则写错了`);
      continue;
    }
    if (!r.zh.startsWith('^') || !r.zh.endsWith('$')) out.push(`规则 ${r.zh}：要整句匹配（^ 开头、$ 结尾）`);
    if (CJK.test(r.en)) out.push(`规则 ${r.zh}：英文里有中文（${r.en}）`);
  }
  const all = sources.join('\n');
  for (const x of table.extraSamples ?? []) {
    for (const frag of x.split('X').filter((f) => CJK.test(f))) if (!all.includes(frag)) out.push(`extraSamples 的"${x}"：片段"${frag}"在 Java 源码里找不到（后端改了？删掉或改成现在的写法）`);
  }
  const samples = [...new Set([...javaSamples(sources), ...(table.extraSamples ?? [])])];
  for (const s of samples) {
    const en = translate(rules, s);
    if (en === null) out.push(`资金单说明"${s}"在 web/sysText.json 里没有规则——加一条 { zh, en }`);
    else if (CJK.test(en)) out.push(`资金单说明"${s}"翻出来还有中文：${en}`);
  }
  // 审批摘要的规则：正则能编译、整句、英文不含中文、中文片段在 Java 源码里出现
  for (const r of table.summaryRules ?? []) {
    try {
      new RegExp(r.zh);
    } catch {
      out.push(`摘要规则 ${r.zh}：正则写错了`);
      continue;
    }
    if (!r.zh.startsWith('^') || !r.zh.endsWith('$')) out.push(`摘要规则 ${r.zh}：要整句匹配（^ 开头、$ 结尾）`);
    if (CJK.test(r.en)) out.push(`摘要规则 ${r.zh}：英文里有中文（${r.en}）`);
    for (const frag of r.zh.match(/[\u4e00-\u9fff]+/g) ?? []) if (!all.includes(frag)) out.push(`摘要规则 ${r.zh}：片段"${frag}"在 Java 源码里找不到（后端改了？）`);
  }
  for (const r of rules) {
    let re;
    try { re = new RegExp(r.zh); } catch { continue; }
    if (!samples.some((s) => re.test(s))) out.push(`规则 ${r.zh} 一条说明都没匹配上（用不上就删掉）`);
  }
  return out;
}

export function checkRepo(root = ROOT) {
  const table = JSON.parse(readFileSync(join(root, 'web/sysText.json'), 'utf8'));
  const sources = walk(join(root, 'crm-app/src/main/java')).map((f) => readFileSync(f, 'utf8'));
  if (sources.length === 0) return ['一个 .java 都没读到（目录不对？）'];
  return problems(table, sources);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const ps = checkRepo();
  for (const p of ps) console.error(p);
  if (ps.length) {
    console.error(`\n${ps.length} 处资金单系统说明没有英文。见 scripts/check-sys-text.mjs 开头的规则。`);
    process.exitCode = 1;
  } else console.log('资金单系统说明都有英文');
}
