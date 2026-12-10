#!/usr/bin/env node
// 机器检查的机器检查（C165 ③：《机器检查自己能被绕过》已出现 3 次——PR #12 运维安全审查 🟢1、PR #13 测试审查 🟡1🟡2、PR #14 测试审查 🟢4，
// 都是检查脚本被新写法骗过、事后才补反例；第 3 次起改成机器检查）。
//
// 约定（写进了项目地图"不能破坏的约定"）：
//   每个 scripts/check-*.mjs 都要有同名的 scripts/check-*.test.mjs，里面至少一条"绕过组"用例：
//   ① 顶格写的 test(…) / it(…)，用例名是字面量、以"绕过："（全角冒号）开头，例如 test('绕过：注释里的用例不算', () => { … })；
//   ② 用例体里调到了被测脚本：直接用从 ./check-*.mjs 引进来的名字，或者调同文件里顶格定义、本身用到这些名字的辅助函数，
//      或者写了脚本文件名（起子进程跑脚本的写法）；
//   ③ 用例体里至少一条 assert.xxx(…)，参数里有变量或调用（不能只是字面量）；或者调了同文件顶格定义、本身有这种断言的辅助函数；
//   ④ 不能跳过：不能是 test.skip / test.todo / test.only，选项里不能有 skip / todo，整个文件不能有 .only / describe.skip；
//   用例体里写的是"该被拦下的绕过写法"，断言脚本拦下了它们。
// 另外核对 CI 真的跑这些测试：ci.yml 里有 scripts/node-junit.sh … scripts/*.test.mjs 这一步、这一步不许 continue-on-error / || true；
// node-junit.sh 跑 node --test 时不带 --test-skip-pattern / --test-name-pattern / --test-only。
//
// **这个检查自己能被怎么骗（先列出来，能拦的拦了，拦不了的只能靠审查）**：
//   拦了：a 没有测试文件 / 测试文件改名放别处（CI 的 glob 跑不到）；b 标记写在注释里、写在普通字符串里、写在不是用例名的位置；
//         c 绕过组用例 skip / todo / only，或文件里别的用例 .only、describe.skip；d 绕过组用例体里没调被测脚本（测的是一份拷贝或什么都没测）；
//         e 用例体里没有断言，或断言只有字面量（assert.ok(true)）；f CI 那一步加 continue-on-error / || true，
//         或 node-junit.sh 用 --test-skip-pattern / --test-name-pattern / --test-only 把绕过组筛掉；
//         g 用例名用模板字符串拼（`${x}绕过：`）——只认开头就是"绕过："的字面量。
//   拦不了：h 断言恒真但带着被测函数（assert.ok(check(x) !== undefined)）——断言有没有意义判断不了；
//           i 绕过组里放的根本不是绕过写法（只放明显该拦的例子）——语义问题，靠审查；
//           j 用例体里 if (false) { … }、提前 return、try { } catch { } 吞掉断言失败——不做控制流分析；
//           k 不叫 scripts/check-*.mjs 的检查（deploy/crm.test.mjs 里的检查、Java 的 LockingReadTest、ci-coverage.sh）不在这条约定里；
//           l 辅助函数套两层以上才调到被测脚本——会被当成"没调"报出来（宁可多报），不是漏；
//           m 把 CI 里那一步整个删掉、改成别的 glob 又在别处加回来——只认那一行的写法。
// 用法：node scripts/check-checks.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

export const MARK = '绕过：';

/** 去掉 JS 注释（认得出字符串、模板字符串、正则字面量里的 // 和 /*），保留换行，长度不变 */
export function stripJsComments(src) {
  let out = '';
  let i = 0;
  let prev = '';
  const sig = () => {
    const m = out.match(/(\S)\s*$/);
    return m ? m[1] : '';
  };
  while (i < src.length) {
    const c = src[i];
    const n = src[i + 1];
    if (c === '/' && n === '/') {
      while (i < src.length && src[i] !== '\n') { out += ' '; i++; }
      continue;
    }
    if (c === '/' && n === '*') {
      const end = src.indexOf('*/', i + 2);
      const stop = end < 0 ? src.length : end + 2;
      for (; i < stop; i++) out += src[i] === '\n' ? '\n' : ' ';
      continue;
    }
    if (c === "'" || c === '"' || c === '`') {
      let j = i + 1;
      while (j < src.length && src[j] !== c) j += src[j] === '\\' ? 2 : 1;
      out += src.slice(i, j + 1);
      i = j + 1;
      continue;
    }
    if (c === '/') {
      const p = sig();
      const kw = /(?:return|typeof|case|in|of)$/.test(out.trimEnd());
      if (p === '' || '(,=:[!&|?{};+-*%<>~^'.includes(p) || kw) {
        let j = i + 1;
        let cls = false;
        while (j < src.length && src[j] !== '\n') {
          if (src[j] === '\\') { j += 2; continue; }
          if (src[j] === '[') cls = true;
          else if (src[j] === ']') cls = false;
          else if (src[j] === '/' && !cls) break;
          j++;
        }
        out += src.slice(i, j + 1);
        i = j + 1;
        continue;
      }
    }
    out += c;
    prev = c;
    i++;
  }
  void prev;
  return out;
}

/** 字符串、模板字符串里的内容换成空格（引号留着）：字符串里写的 test.skip(…)、describe.skip 不算 */
export function blankStrings(code) {
  let out = '';
  let i = 0;
  while (i < code.length) {
    const c = code[i];
    if (c === "'" || c === '"' || c === '`') {
      let j = i + 1;
      while (j < code.length && code[j] !== c) j += code[j] === '\\' ? 2 : 1;
      out += c + code.slice(i + 1, j).replace(/[^\n]/g, ' ') + (j < code.length ? c : '');
      i = j + 1;
      continue;
    }
    out += c;
    i++;
  }
  return out;
}

/** 文件里顶格的用例：{ name, head, body }；head 是 test( 到用例函数开头，body 到下一个顶格的 test / it / describe 或文件末尾 */
export function topLevelTests(code) {
  const re = /^(test|it|describe)((?:\.\w+)*)\(\s*/gm;
  const hits = [...code.matchAll(re)];
  return hits.map((m, k) => {
    const start = m.index;
    const end = k + 1 < hits.length ? hits[k + 1].index : code.length;
    const text = code.slice(start, end);
    const after = code.slice(m.index + m[0].length, end);
    const lit = after.match(/^(['"])((?:\\.|(?!\1).)*)\1/) || after.match(/^`([^`$]*)`/);
    const name = lit ? (lit.length === 3 ? lit[2] : lit[1]) : null;
    const fn = text.search(/=>|\bfunction\b/);
    return { kind: m[1], mods: m[2], name, head: fn < 0 ? text : text.slice(0, fn), body: fn < 0 ? '' : text.slice(fn), text };
  });
}

/** 从 './check-x.mjs' 引进来的名字 */
function importedNames(code, script) {
  const names = new Set();
  const esc = script.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  for (const m of code.matchAll(new RegExp(`\\bimport\\s+((?:(?!\\bimport\\b)[^;])*?)\\s+from\\s+['"]\\./${esc}['"]`, 'g'))) {
    const spec = m[1];
    const braces = spec.match(/\{([\s\S]*)\}/);
    if (braces) for (const part of braces[1].split(',')) {
      const nm = part.trim().split(/\s+as\s+/).pop().trim();
      if (nm) names.add(nm);
    }
    const def = spec.replace(/\{[\s\S]*\}/, '').replace(/,/g, ' ').trim();
    const star = def.match(/\*\s+as\s+(\w+)/);
    if (star) names.add(star[1]);
    else if (def && /^\w+$/.test(def)) names.add(def);
  }
  return names;
}

const word = (n) => new RegExp(`(?<![\\w$.])${n.replace(/\$/g, '\\$')}\\b`);

/** 用例体里有没有"真的"断言：assert.xxx( 的参数里有不是字面量的东西 */
export function hasRealAssert(body) {
  for (const m of body.matchAll(/\bassert\s*\.\s*\w+\s*\(/g)) {
    let depth = 1;
    let j = m.index + m[0].length;
    let args = '';
    while (j < body.length && depth > 0) {
      const ch = body[j];
      if (ch === "'" || ch === '"' || ch === '`') {
        let k = j + 1;
        while (k < body.length && body[k] !== ch) k += body[k] === '\\' ? 2 : 1;
        args += '""';
        j = k + 1;
        continue;
      }
      if (ch === '(') depth++;
      else if (ch === ')') depth--;
      if (depth > 0) args += ch;
      j++;
    }
    const idents = (args.replace(/\/(?:\\.|[^/\n])+\/[a-z]*/g, '').match(/[A-Za-z_$][\w$]*/g) || []).filter((x) => !['true', 'false', 'null', 'undefined', 'NaN', 'Infinity'].includes(x));
    if (idents.length) return true;
  }
  return false;
}

/** 一个检查脚本的测试文件有什么问题 */
export function auditTestFile(script, testCode) {
  const problems = [];
  const code = stripJsComments(testCode);
  const imports = importedNames(code, script);
  const mentionsPath = code.includes(script);
  if (!imports.size && !mentionsPath) problems.push(`没有引用 ./${script}（测的不是这个脚本）`);
  const bare = blankStrings(code);
  if (/\b(?:test|it|describe|suite)\s*\.\s*only\s*\(|\b(?:describe|suite)\s*\.\s*skip\s*\(|\bonly\s*:\s*true/.test(bare)) problems.push('文件里有 .only / describe.skip，会让别的用例不跑');
  // 顶格定义、本身用到被测脚本的辅助函数
  const helpers = new Set();
  const asserting = new Set();
  for (const m of code.matchAll(/^(?:export\s+)?(?:const|let|var|async\s+function|function)\s+([A-Za-z_$][\w$]*)([\s\S]*?)(?=^\S)/gm)) {
    const def = m[2];
    if ([...imports].some((n) => word(n).test(def)) || def.includes(script)) helpers.add(m[1]);
    if (hasRealAssert(def)) asserting.add(m[1]);
  }
  const asserts = (body) => hasRealAssert(body) || [...asserting].some((n) => word(`${n}`).test(blankStrings(body)) && new RegExp(`(?<![\\w$.])${n}\\s*\\(`).test(blankStrings(body)));
  const uses = (body) => [...imports, ...helpers].some((n) => word(n).test(blankStrings(body))) || body.includes(script);
  const marked = topLevelTests(code).filter((t) => t.kind !== 'describe' && t.name !== null && t.name.startsWith(MARK));
  if (!marked.length) {
    problems.push(`没有绕过组用例：要有顶格的 test('${MARK}…', …)，写该被拦下的绕过写法并断言被拦下`);
    return problems;
  }
  let good = 0;
  for (const t of marked) {
    const why = [];
    if (/\.(?:skip|todo|only)$/.test(t.mods) || /\.(?:skip|todo)\b/.test(t.mods)) why.push('跳过了');
    if (/\b(?:skip|todo)\s*:/.test(blankStrings(t.head))) why.push('选项里有 skip / todo');
    if (/\b\w+\s*\.\s*(?:skip|todo)\s*\(/.test(blankStrings(t.body))) why.push('用例里调了 skip / todo');
    if (!uses(t.body)) why.push('用例体里没调被测脚本');
    if (!asserts(t.body)) why.push('没有真的断言（assert.xxx 的参数只有字面量或没有断言）');
    if (why.length) problems.push(`绕过组用例「${t.name}」不算：${why.join('、')}`);
    else good++;
  }
  if (!good) problems.push('没有一条有效的绕过组用例');
  return problems;
}

/** CI 真的跑 scripts/*.test.mjs，而且不吞失败、不筛用例 */
export function auditCi(ci, runner) {
  const problems = [];
  const steps = ci.split(/\n(?=\s*- (?:name|uses|run):)/);
  const step = steps.find((s) => /scripts\/node-junit\.sh\s+\S+\s+scripts\/\*\.test\.mjs/.test(s));
  if (!step) problems.push('ci.yml 里没有 scripts/node-junit.sh … scripts/*.test.mjs 这一步（检查脚本的测试没在 CI 跑）');
  else if (/continue-on-error|\|\|\s*true|;\s*true\b|\|\|\s*:/.test(step)) problems.push('ci.yml 跑检查脚本测试的那一步吞掉了失败（continue-on-error / || true）');
  if (/--test-skip-pattern|--test-name-pattern|--test-only/.test(runner)) problems.push('scripts/node-junit.sh 用了 --test-skip-pattern / --test-name-pattern / --test-only，会筛掉用例');
  if (!/\|\|\s*fail=1/.test(runner)) problems.push('scripts/node-junit.sh 没有把 node --test 的失败记下来（|| fail=1）');
  return problems;
}

/** files：{ 路径: 内容 }（scripts/ 下的文件）；返回问题清单 */
export function auditChecks(files, ci, runner) {
  const problems = [];
  const scripts = Object.keys(files).filter((f) => /^scripts\/check-[^/]+\.mjs$/.test(f) && !f.endsWith('.test.mjs')).sort();
  for (const s of scripts) {
    const name = s.slice('scripts/'.length);
    const test = s.replace(/\.mjs$/, '.test.mjs');
    if (!(test in files)) {
      problems.push(`${s}：没有 ${test}`);
      continue;
    }
    for (const p of auditTestFile(name, files[test])) problems.push(`${test}：${p}`);
  }
  for (const p of auditCi(ci, runner)) problems.push(p);
  return problems;
}

/** 真仓库 */
export function auditRepo(root) {
  const files = {};
  for (const f of readdirSync(join(root, 'scripts'))) if (f.endsWith('.mjs')) files[`scripts/${f}`] = readFileSync(join(root, 'scripts', f), 'utf8');
  const ci = existsSync(join(root, '.github/workflows/ci.yml')) ? readFileSync(join(root, '.github/workflows/ci.yml'), 'utf8') : '';
  const runner = existsSync(join(root, 'scripts/node-junit.sh')) ? readFileSync(join(root, 'scripts/node-junit.sh'), 'utf8') : '';
  return auditChecks(files, ci, runner);
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const p = auditRepo(process.cwd());
  if (p.length) {
    console.error(`检查脚本的绕过组检查没有通过（${p.length} 处）：\n- ${p.join('\n- ')}`);
    process.exit(1);
  }
  console.log('检查脚本的绕过组检查通过：每个 scripts/check-*.mjs 都有测试和有效的绕过组用例，CI 照常跑');
}
