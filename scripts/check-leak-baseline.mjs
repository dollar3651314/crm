#!/usr/bin/env node
// 编号泄露契约测试的"已知问题"只许删、不许加（PR #31 审查 🟡5；项目地图约定第 38 条）。CI basic 跑：
//   node scripts/check-leak-baseline.mjs --base-ref origin/staging
// 读 crm-app/src/test/java/app/crm/portal/ExternalIdLeakContractTest.java 里的两张表：
//   BASELINE = Set.of("…", …)：写死的基线；PENDING = Map.of("键", "在哪个 PR 修", …)：还没修的已知问题。
// 规则：
//   ① 两张表各声明一次，参数只许是字符串字面量（常量、拼接、方法调用一律报——看不出内容就不知道有没有变多）；基线里不许重复；
//   ② PENDING 的键和 BASELINE 完全一样（B1 核对 🟡3：修好的两边一起删；只删 PENDING 不删基线，以后就能从 PENDING 加回来；Java 测试运行时也查一遍）；
//   ③ 和 --base-ref 上同一个文件的 BASELINE 比：只能变少，多一行（含改字，等于删一行加一行）就报。要加须按底线 6 报 Amos。
//      base 上还没有这个文件（第一次引入）就只查 ①②，并打印出来；base 上有文件却读不出 BASELINE / PENDING 直接报（crm-a-batch#3#5）。--base-ref 必须给、取不到这个 ref 直接失败。
// 怎么读 Java：手写词法（node 里没有可用的 Java 解析器）：认得 // 和 /* */ 注释、字符串、文本块、字符字面量，注释和字符串里的字不当代码；
//   只看 "BASELINE = Set.of(" 和 "PENDING = Map.of(" 这两串词。不用正则。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：往基线加一行、改一行的字、PENDING 加一行不在基线里的键、PENDING 删了基线没删、基线写成常量 / 拼接 / 方法调用、
//     把表改名或删掉（"找不到"）、写在注释或字符串里冒充、声明两次、基线里重复。
//   拦不了（靠审查）：先在一个 PR 里删掉整个测试文件合进 staging、下一个 PR 再加回更长的基线（base 上没有就当第一次引入）；
//     改契约测试的扫描逻辑让问题不再被认出来（扫描逻辑的反例在 LeakScanTest）；Java 里的 Unicode 转义（"）拼出的字符串。
import { readFileSync, existsSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const FILE = 'crm-app/src/test/java/app/crm/portal/ExternalIdLeakContractTest.java';
const ROOT = resolve(fileURLToPath(import.meta.url), '../..');

const isIdStart = (c) => (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c === '_' || c === '$' || c > '\u007f';
const isIdPart = (c) => isIdStart(c) || (c >= '0' && c <= '9');

function unescape(s) {
  let out = '';
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (c !== '\\') {
      out += c;
      continue;
    }
    const d = s[++i];
    const map = { n: '\n', t: '\t', r: '\r', b: '\b', f: '\f', s: ' ', '"': '"', "'": "'", '\\': '\\' };
    if (d in map) out += map[d];
    else if (d === 'u') {
      while (s[i + 1] === 'u') i++;
      out += String.fromCharCode(parseInt(s.slice(i + 1, i + 5), 16));
      i += 4;
    } else out += d;
  }
  return out;
}

/** Java 源码 → 词：{ t: 'id' | 'str' | 'num' | 'op', v } */
export function lex(src) {
  const toks = [];
  let i = 0;
  const n = src.length;
  while (i < n) {
    const c = src[i];
    if (c === ' ' || c === '\t' || c === '\n' || c === '\r' || c === '\f') i++;
    else if (c === '/' && src[i + 1] === '/') {
      while (i < n && src[i] !== '\n') i++;
    } else if (c === '/' && src[i + 1] === '*') {
      const e = src.indexOf('*/', i + 2);
      i = e < 0 ? n : e + 2;
    } else if (src.startsWith('"""', i)) {
      const e = src.indexOf('"""', i + 3);
      const end = e < 0 ? n : e;
      toks.push({ t: 'str', v: unescape(src.slice(i + 3, end)), block: true });
      i = end + 3;
    } else if (c === '"' || c === "'") {
      let j = i + 1;
      while (j < n && src[j] !== c && src[j] !== '\n') j += src[j] === '\\' ? 2 : 1;
      toks.push({ t: c === '"' ? 'str' : 'chr', v: unescape(src.slice(i + 1, j)) });
      i = j + 1;
    } else if (isIdStart(c)) {
      let j = i + 1;
      while (j < n && isIdPart(src[j])) j++;
      toks.push({ t: 'id', v: src.slice(i, j) });
      i = j;
    } else if (c >= '0' && c <= '9') {
      let j = i + 1;
      while (j < n && (isIdPart(src[j]) || src[j] === '.')) j++;
      toks.push({ t: 'num', v: src.slice(i, j) });
      i = j;
    } else {
      toks.push({ t: 'op', v: c });
      i++;
    }
  }
  return toks;
}

/**
 * 找 NAME = Kind.of( "…", … ) 的参数。返回 { found: 次数, args: 字符串数组 | null, error }。
 * 参数里出现字符串字面量和逗号以外的任何东西都算 error。
 */
export function literalArgs(toks, name, kind) {
  let found = 0;
  let args = null;
  let error = null;
  for (let k = 0; k + 5 < toks.length; k++) {
    const w = toks.slice(k, k + 6).map((x) => `${x.t}:${x.v}`);
    if (w.join(' ') !== `id:${name} op:= id:${kind} op:. id:of op:(`) continue;
    found++;
    const out = [];
    let j = k + 6;
    let expectStr = true;
    for (; j < toks.length; j++) {
      const x = toks[j];
      if (x.t === 'op' && x.v === ')' && !(expectStr && out.length > 0)) break;
      if (expectStr && x.t === 'str') out.push(x.v);
      else if (!expectStr && x.t === 'op' && x.v === ',') {
        /* 下一个该是字符串 */
      } else {
        error = `${name} 的参数只许是字符串字面量（看到了 ${x.v}）`;
        break;
      }
      expectStr = !expectStr;
    }
    if (!error && (j >= toks.length || toks[j + 1]?.v !== ';')) error = `${name} = ${kind}.of(…) 后面要直接是分号`;
    args = out;
  }
  return { found, args, error };
}

/** 读一份源码里的两张表；problems 里放读不出来的原因 */
export function readTables(src, where) {
  const toks = lex(src);
  const problems = [];
  const b = literalArgs(toks, 'BASELINE', 'Set');
  const p = literalArgs(toks, 'PENDING', 'Map');
  for (const [r, name] of [[b, 'BASELINE'], [p, 'PENDING']]) {
    if (r.found === 0) problems.push(`${where}：找不到 ${name} = ${name === 'BASELINE' ? 'Set' : 'Map'}.of(…)`);
    else if (r.found > 1) problems.push(`${where}：${name} 声明了 ${r.found} 次，只许一次`);
    if (r.error) problems.push(`${where}：${r.error}`);
  }
  if (p.args && p.args.length % 2 !== 0) problems.push(`${where}：PENDING 的参数要成对（键, 在哪个 PR 修）`);
  const baseline = b.args ?? [];
  const pending = (p.args ?? []).filter((_, i) => i % 2 === 0);
  return { baseline, pending, problems };
}

/** headSrc：当前的测试源码；baseSrc：base 上的（没有就 null）。返回 { problems, notes } */
export function checkBaseline(headSrc, baseSrc) {
  const notes = [];
  if (headSrc == null) return { problems: [`找不到 ${FILE}`], notes };
  const head = readTables(headSrc, '当前');
  const problems = [...head.problems];
  const seen = new Set();
  for (const x of head.baseline) {
    if (seen.has(x)) problems.push(`BASELINE 里重复：${x}`);
    seen.add(x);
  }
  for (const k of head.pending) if (!seen.has(k)) problems.push(`PENDING 加了基线里没有的一行（只许删不许加；要加须按底线 6 报 Amos）：${k}`);
  // B1 核对 🟡3：两者完全一样——修好的从两边一起删；基线里留着、PENDING 删了的，以后就能从 PENDING 加回来（基线没变少，上面一条拦不住）
  const pend = new Set(head.pending);
  for (const x of seen) if (!pend.has(x)) problems.push(`BASELINE 有、PENDING 没有（修好了就两边一起删）：${x}`);
  if (baseSrc == null) {
    notes.push('base 上还没有这个文件：第一次引入，只查当前文件');
    return { problems, notes };
  }
  const base = readTables(baseSrc, 'base');
  // crm-a-batch#3#5（#291 复审 🟡2 同类）：base 上有这个文件却找不到 BASELINE（被改名、删掉、换了写法）不再当第一次引入，直接报——
  // 否则先一个 PR 把 BASELINE 改掉合进去，下一个 PR 就能加回更长的。BASELINE 早就在 staging 上了，"base 上还没有 BASELINE"的过渡情形已经不存在
  problems.push(...base.problems);
  const before = new Set(base.baseline);
  for (const x of head.baseline) if (!before.has(x)) problems.push(`BASELINE 比 base 多了一行（只许删不许加；要加须按底线 6 报 Amos）：${x}`);
  notes.push(`BASELINE：base ${before.size} 行 → 当前 ${head.baseline.length} 行`);
  return { problems, notes };
}

function baseSource(ref, root) {
  const git = (...a) => execFileSync('git', a, { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  try {
    git('rev-parse', '--verify', '-q', `${ref}^{commit}`);
  } catch {
    throw new Error(`取不到 ${ref}`);
  }
  if (!git('ls-tree', '--name-only', ref, '--', FILE).trim()) return null;
  return git('show', `${ref}:${FILE}`);
}

export function main(args, root = ROOT) {
  const bi = args.indexOf('--base-ref');
  if (bi < 0 || !args[bi + 1]) return { problems: ['用法：node scripts/check-leak-baseline.mjs --base-ref origin/staging（必须给 base）'], notes: [] };
  const headPath = join(root, FILE);
  const headSrc = existsSync(headPath) ? readFileSync(headPath, 'utf8') : null;
  return checkBaseline(headSrc, baseSource(args[bi + 1], root));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const { problems, notes } = main(process.argv.slice(2));
  for (const x of notes) console.log(x);
  if (problems.length) {
    console.error(`编号泄露的已知问题只许删不许加，${problems.length} 处：\n  ${problems.join('\n  ')}`);
    process.exit(1);
  }
  console.log('编号泄露的已知问题没有变多（PENDING 的键 = BASELINE ⊆ base 上的 BASELINE）');
}
