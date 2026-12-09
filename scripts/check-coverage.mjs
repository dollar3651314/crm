#!/usr/bin/env node
// 验收对照表检查（技术方案 12.2，说明书 39 章 AC-39-02；开发计划 05 第 3 节）。不依赖任何库。CI basic（静态）和 coverage-run（按测试报告）跑。
// 用法：node scripts/check-coverage.mjs [对照表路径] [--base 基准对照表路径 | --no-base] [--reports 测试报告目录 | --static]
//   --base：origin/staging 上的同一张表（CI 用 git show 取出来），读不到或不是合法 JSON 就失败；
//   --no-base：调用方已确认 staging 上没有这张表（CI 先用 git ls-tree 查），不查"只能往前走"。
//   --reports：各 job 的 JUnit XML 测试报告（目录下按 job 分子目录：basic、mt5-sim、gateway、backend、web-portal、web-admin、e2e）。
//      给了才核对"AC 用例真的跑过并通过"（测试复审：条件跳过 @DisabledIf / assume / t.skip() / describe.configure 等静态看不出来，
//      报告里是 skipped 就不算）；同目录下的 inferred-hits*.txt（运行时碰到 X-Mt5-Sim-Inferred 的用例名，一行一个）用来核对 dependsOnInferred。
//   --static：只做静态检查（CI basic 用，测试还没跑）。已交付名单里有第 1 批及以后时，"真的跑过"由 coverage-run job 带 --reports 再查一遍。
// 做什么：
//   ① 格式：AC 编号唯一、格式 AC-NN-xx；batch 是 0～8 或 null（null 必须写 void 原因）；路径编号唯一、类型是 主路径 / 分支 / 出错、指向存在的 AC。
//      总数钉死：449 条 AC（446 条归批 + 3 条作废）、145 条路径（主路径 17 / 分支 34 / 出错 94）、17 条主路径的编号、5 条替代路径的 AC。
//   ② 用例存在：tests 里的每个文件都在测试目录（路径含 /src/test/、文件名含 .test.、或在 e2e/tests/ 下），
//      而且 AC 编号出现在用例名里（Java 的 @DisplayName / @Tag，JS 的 test() / it() / describe() 标题），不然不算"存在的自动化用例"。
//      静态扫：用例文件里出现"推断实现"的命令（见 INFERRED_COMMANDS），对应的 AC 必须标 dependsOnInferred。
//   ③ 统计分三栏：无条件（有用例、不依赖推断）/ 有条件（有用例、依赖推断）/ 没覆盖。主数字（已自动化 x / 145、AC 覆盖）只算无条件。
//   ④ 门禁①：delivered 里的批次，主路径和替代路径对应的 AC 都要有存在的自动化用例（有条件的也算，但单独列出来），不能标人工。
//   ⑤ 门禁②：readyForAcceptance 必须是 delivered 的子集；这些批次每条 AC 都要有归属（自动化用例或"人工：原因"）；
//      依赖推断的列成"Q6 之前只算有条件通过"清单。
//   ⑥ 只能往前走（和 --base 比）：delivered、readyForAcceptance 不能少；已交付批次里的 AC 不能换批。
// 退出码：有问题 1，没有 0。
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname, resolve, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const TYPES = ['主路径', '分支', '出错'];

/** 钉死的总数（开发计划 05 第 1、2 节；agents main f24e7f0）。改需求才会变，变了要同时改这里和测试。 */
export const PINNED = {
  acs: 449,
  live: 446,
  void: 3,
  paths: 145,
  byType: { 主路径: 17, 分支: 34, 出错: 94 },
  mainPaths: ['W①-1', 'W②-1', 'W③-1', 'W④-1', 'W⑤-1', 'W⑥-1', 'W⑦-1', 'W⑧-1', 'W⑨-1', 'W⑩-1', 'W⑪-1', 'W⑫-1', 'W⑬-1', 'W⑭-1', 'W⑮-1', 'W⑯-1', 'W⑰-1'],
  altPathAcs: ['AC-04-51', 'AC-06-02', 'AC-06-04', 'AC-06-05', 'AC-08-02'],
};

/** mt5-sim 里"推断实现"的命令（和 mt5-sim MarkerFilter.INFERRED 一致，测试会对一遍；group/get 带 group 参数时也是推断，静态扫不出参数，整条算）。 */
export const INFERRED_COMMANDS = [
  'group/total', 'group/next', 'symbol/total', 'symbol/next', 'symbol/get_group',
  'user/logins', 'user/get_batch', 'user/account/get_batch', 'deal/get_batch', 'group/get',
];

/** 文件在测试目录里吗 */
export function isTestFile(p) {
  return /(^|\/)src\/test\//.test(p) || /\.test\.[^/]+$/.test(p) || /^e2e\/tests\//.test(p);
}

const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

// 去掉 // 和 /* */ 注释（认字符串：引号和反引号里的不算注释；去掉的字换成空格，长度不变）。Java 和 JS / TS 通用。
export function stripComments(text) {
  let out = '';
  let i = 0;
  const n = text.length;
  while (i < n) {
    const c = text[i];
    const c2 = text.slice(i, i + 2);
    if (c2 === '//') {
      while (i < n && text[i] !== '\n') { out += ' '; i++; }
      continue;
    }
    if (c2 === '/*') {
      const end = text.indexOf('*/', i + 2);
      const chunk = end < 0 ? text.slice(i) : text.slice(i, end + 2);
      out += chunk.replace(/[^\n]/g, ' ');
      i = end < 0 ? n : end + 2;
      continue;
    }
    if (c === '"' || c === "'" || c === '`') {
      let j = i + 1;
      while (j < n && text[j] !== c) {
        if (text[j] === '\\') j++;
        else if (c !== '`' && text[j] === '\n') break;
        j++;
      }
      out += text.slice(i, j + 1);
      i = j + 1;
      continue;
    }
    out += c;
    i++;
  }
  return out;
}

/** 字符串里的字换成 \0（引号和换行保留，长度不变）：找括号、找跳过标记时不会被字符串里的字骗到 */
function maskStrings(text) {
  let out = '';
  for (let i = 0; i < text.length; i++) {
    const c = text[i];
    if (c === '"' || c === "'" || c === '`') {
      let j = i + 1;
      while (j < text.length && text[j] !== c && !(c !== '`' && text[j] === '\n')) j += text[j] === '\\' ? 2 : 1;
      out += c + text.slice(i + 1, Math.min(j, text.length)).replace(/[^\n]/g, '\0') + (j < text.length ? text[j] : '');
      i = j;
      continue;
    }
    out += c;
  }
  return out.slice(0, text.length);
}

/** 在已经 maskStrings 过的文本里，从 open（指向 ( 或 {）找配对的结束位置，找不到返回末尾 */
function matchClose(mask, open) {
  const pair = { '(': ')', '{': '}' }[mask[open]];
  let depth = 0;
  for (let i = open; i < mask.length; i++) {
    if (mask[i] === mask[open]) depth++;
    else if (mask[i] === pair && --depth === 0) return i;
  }
  return mask.length - 1;
}

/** JS / TS 里被跳过的用例调用：test.skip / it.skip / describe.skip / *.fixme / *.todo、xit / xtest / xdescribe */
const JS_SKIPPED = /\b(?:(?:test|it|describe)(?:\.\w+)*\.(?:skip|fixme|todo)|xit|xtest|xdescribe)\s*\(/g;
/** 用例体里有条件地跳过（Playwright 的 test.skip() / test.fixme() 写在用例里） */
const JS_INNER_SKIP = /\b(?:test|it)(?:\.\w+)*\.(?:skip|fixme)\s*\(/;
/** Java：一串注解后面跟着声明和 {，注解里有 @Disabled 就整段（方法或类）不算 */
const JAVA_ANNOTATED = /((?:@[\w.]+(?:\s*\([^)]*\))?\s*)+)([^;{}@]*?)\{/g;

/** 把 [from, to] 换成空格（两份文本一起换，保持对齐） */
const blank = (x, from, to) => x.slice(0, from) + x.slice(from, to + 1).replace(/[^\n]/g, ' ') + x.slice(to + 1);

/** 去掉注释、被跳过的 JS 用例、@Disabled 的 Java 方法或类之后剩下的"真会跑"的文本；返回 { text, mask }，长度和原文一样 */
export function activeText(source) {
  let text = stripComments(source);
  let mask = maskStrings(text);
  for (;;) {
    JS_SKIPPED.lastIndex = 0;
    const m = JS_SKIPPED.exec(mask);
    if (!m) break;
    const close = matchClose(mask, m.index + m[0].length - 1);
    text = blank(text, m.index, close);
    mask = blank(mask, m.index, close);
  }
  for (;;) {
    JAVA_ANNOTATED.lastIndex = 0;
    let hit = null;
    let m;
    while ((m = JAVA_ANNOTATED.exec(mask))) {
      if (/@(?:org\.junit\.jupiter\.api\.)?Disabled\b/.test(m[1])) { hit = m; break; }
    }
    if (!hit) break;
    const close = matchClose(mask, hit.index + hit[0].length - 1);
    text = blank(text, hit.index, close);
    mask = blank(mask, hit.index, close);
  }
  return { text, mask };
}

/**
 * AC 编号是否出现在"真会跑"的用例名里（测试复审 🔴）：注释掉的、test.skip / fixme / todo、xit、describe.skip 里的、
 * @Disabled 的方法或类都不算；JS 用例体里写了 test.skip() / test.fixme() 的也不算。
 * 是否真的跑过并通过（看 CI 的测试报告）第 1 批再接。
 */
export function inTestName(source, id) {
  const rawMask = maskStrings(stripComments(source)); // 和 activeText 逐字对齐
  const { text: t, mask } = activeText(source);
  const inCode = (i) => mask[i] !== '\0'; // 不是字符串里的字
  const q = `["'\`]`;
  const java = [new RegExp(`@DisplayName\\(\\s*"[^"\\n]*${esc(id)}`, 'g'), new RegExp(`@Tag\\(\\s*"${esc(id)}"`, 'g')];
  for (const re of java) {
    let m;
    while ((m = re.exec(t))) if (inCode(m.index)) return true;
  }
  const js = new RegExp(`\\b(?:test|it|describe)(?:\\.(?:only|serial|describe|parallel|fail|slow))*\\(\\s*${q}[^"'\`\\n]*${esc(id)}`, 'g');
  let m;
  while ((m = js.exec(t))) {
    if (!inCode(m.index)) continue;
    const open = mask.indexOf('(', m.index);
    const body = rawMask.slice(open, matchClose(rawMask, open) + 1);
    if (!JS_INNER_SKIP.test(body)) return true;
  }
  return false;
}

/** 用例文件归哪个 CI job 跑（--reports 下的子目录名以它开头） */
export function jobOf(testFile) {
  const rules = [['mt5-sim/', 'mt5-sim'], ['mt-gateway/', 'gateway'], ['crm-app/', 'backend'], ['web/', 'web'], ['e2e/', 'e2e'], ['deploy/', 'e2e'], ['scripts/', 'basic']];
  for (const [prefix, job] of rules) if (testFile.startsWith(prefix)) return job;
  return null;
}

const decode = (x) => x.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n)).replace(/&amp;/g, '&');

/** 解析一份 JUnit XML：[{ name, status: passed | failed | skipped }]；name 带上 classname（Playwright、Vitest 把上级标题放在那里） */
export function parseJUnit(xml) {
  const out = [];
  const re = /<testcase\b([^>]*?)(?:\/>|>([\s\S]*?)<\/testcase>)/g;
  let m;
  while ((m = re.exec(xml))) {
    const attr = (k) => {
      const a = new RegExp(`\\b${k}="([^"]*)"`).exec(m[1]);
      return a ? decode(a[1]) : '';
    };
    const body = m[2] || '';
    const status = /<(failure|error)\b/.test(body) ? 'failed' : /<skipped\b/.test(body) ? 'skipped' : 'passed';
    out.push({ name: `${attr('classname')} ${attr('name')}`.trim(), status });
  }
  return out;
}

/** 读测试报告目录：{ cases: [{ name, status, job }], jobsRan: Set, inferred: Set<用例名> } */
export function readReports(dir) {
  const cases = [];
  const jobsRan = new Set();
  const inferred = new Set();
  const walk = (d, job) => {
    for (const f of readdirSync(d)) {
      const p = join(d, f);
      if (statSync(p).isDirectory()) walk(p, job);
      else if (f.endsWith('.xml')) for (const c of parseJUnit(readFileSync(p, 'utf8'))) cases.push({ ...c, job });
      else if (/^inferred-hits.*\.txt$/.test(f)) for (const l of readFileSync(p, 'utf8').split('\n')) if (l.trim()) inferred.add(l.trim());
    }
  };
  for (const sub of readdirSync(dir)) {
    if (!statSync(join(dir, sub)).isDirectory()) continue;
    const job = sub.replace(/^test-reports-/, '').replace(/^web-.*/, 'web');
    jobsRan.add(job);
    walk(join(dir, sub), job);
  }
  return { cases, jobsRan, inferred };
}

/**
 * 检查一份对照表。
 * opts.readFile(path) 返回文件内容或 null（测试可以替换）；opts.base = 基准表（origin/staging）；opts.pinned = false 时不查钉死的总数（测试用小表）。
 * opts.runs = readReports() 的结果：给了就核对"真的跑过并通过"和运行时的推断标记；opts.staticOnly = true：只做静态检查（CI basic）。
 * 返回 { problems, report }
 */
export function check(table, opts = {}) {
  const readFile = opts.readFile || ((p) => (existsSync(join(ROOT, p)) ? readFileSync(join(ROOT, p), 'utf8') : null));
  const pinned = opts.pinned !== false;
  const problems = [];
  const report = [];
  const acs = new Map();
  for (const a of table.acs || []) {
    if (!/^AC-\d{2}-\d{2}$/.test(a.id)) problems.push(`AC 编号格式不对：${a.id}`);
    if (acs.has(a.id)) problems.push(`AC 编号重复：${a.id}`);
    acs.set(a.id, a);
    if (a.batch === null) {
      if (!a.void) problems.push(`${a.id} 没有归批，也没写作废原因`);
    } else if (!Number.isInteger(a.batch) || a.batch < 0 || a.batch > 8) problems.push(`${a.id} 的 batch 不对：${a.batch}`);
    if (!['P0', 'P1', 'P2'].includes(a.priority) && !a.void) problems.push(`${a.id} 的优先级不对：${a.priority}`);
    if (!Array.isArray(a.tests)) problems.push(`${a.id} 的 tests 要是数组`);
    a._auto = false;
    for (const t of a.tests || []) {
      if (!isTestFile(t)) {
        problems.push(`${a.id} 指向的不是测试目录里的文件：${t}`);
        continue;
      }
      const text = readFile(t);
      if (text === null) problems.push(`${a.id} 指向的用例文件不存在：${t}`);
      else if (!inTestName(text, a.id)) problems.push(`${a.id} 指向的用例文件里没有以这个编号命名的用例：${t}`);
      else {
        a._auto = true;
        const used = INFERRED_COMMANDS.filter((c) => text.includes(c));
        if (used.length && !a.dependsOnInferred) problems.push(`${a.id} 的用例文件 ${t} 用到推断实现的命令（${used.join('、')}），AC 要标 dependsOnInferred`);
      }
    }
  }
  const paths = new Map();
  for (const p of table.paths || []) {
    if (paths.has(p.id)) problems.push(`路径编号重复：${p.id}`);
    paths.set(p.id, p);
    if (!TYPES.includes(p.type)) problems.push(`${p.id} 的类型不对：${p.type}`);
    if (!acs.has(p.ac)) problems.push(`${p.id} 指向的 AC 不存在：${p.ac}`);
  }
  // 按测试报告核对"真的跑过并通过"（测试复审 6258699044）
  const carried = [];
  if (opts.runs) {
    const { cases, jobsRan, inferred } = opts.runs;
    for (const a of acs.values()) {
      if (!a._auto) continue;
      const jobs = [...new Set((a.tests || []).map(jobOf))];
      if (!jobs.some((j) => jobsRan.has(j))) {
        carried.push(a.id); // 这些 job 这次按改动路径跳过：用例和对照表都没改，沿用 staging 上一次的结果
        continue;
      }
      const idRe = new RegExp(`(^|[^\\w-])${esc(a.id)}(?![\\w-])`);
      const mine = cases.filter((c) => idRe.test(c.name));
      const passed = mine.filter((c) => c.status === 'passed');
      const bad = mine.filter((c) => c.status !== 'passed');
      if (!passed.length || bad.length) {
        a._auto = false;
        const why = !mine.length ? '测试报告里没有这个编号的用例' : bad.map((c) => `${c.status === 'skipped' ? '跳过' : '失败'}：${c.name}`).join('；');
        problems.push(`${a.id} 的用例没有真的跑过并通过（${why}）`);
        continue;
      }
      const hit = passed.filter((c) => inferred.has(c.name) || [...inferred].some((n) => c.name.endsWith(n) || n.endsWith(c.name)));
      if (hit.length && !a.dependsOnInferred) problems.push(`${a.id} 的用例运行时调到了推断实现的接口（响应头 X-Mt5-Sim-Inferred）：${hit.map((c) => c.name).join('；')}，AC 要标 dependsOnInferred`);
    }
  }
  const live = [...acs.values()].filter((a) => a.batch !== null);
  // 钉死的总数
  if (pinned) {
    const want = (name, got, exp) => got !== exp && problems.push(`总数不对：${name} 应为 ${exp}，现在是 ${got}`);
    want('AC', acs.size, PINNED.acs);
    want('归批的 AC', live.length, PINNED.live);
    want('作废的 AC', acs.size - live.length, PINNED.void);
    want('路径', paths.size, PINNED.paths);
    for (const [t, n] of Object.entries(PINNED.byType)) want(`${t}`, [...paths.values()].filter((p) => p.type === t).length, n);
    const mains = [...paths.values()].filter((p) => p.type === '主路径').map((p) => p.id).sort();
    if (mains.join() !== [...PINNED.mainPaths].sort().join()) problems.push(`主路径编号和钉死的 17 条不一致：${mains.join('、')}`);
    const alts = live.filter((a) => a.altPath).map((a) => a.id).sort();
    if (alts.join() !== [...PINNED.altPathAcs].sort().join()) problems.push(`替代路径和钉死的 5 条不一致：${alts.join('、') || '无'}`);
  }
  // 统计（三栏）
  const col = (a) => (!a._auto ? 'none' : a.dependsOnInferred ? 'cond' : 'auto');
  const count = (list, c) => list.filter((a) => col(a) === c).length;
  const pathAcs = [...paths.values()].map((p) => acs.get(p.ac)).filter(Boolean);
  report.push(`已自动化 ${count(pathAcs, 'auto')} / ${paths.size}（走查路径，只算无条件）；另有有条件 ${count(pathAcs, 'cond')} 条、没覆盖 ${count(pathAcs, 'none')} 条`);
  const p0 = live.filter((a) => a.priority === 'P0');
  report.push(`AC 覆盖（只算无条件）：${count(live, 'auto')} / ${live.length}（另有作废 ${acs.size - live.length} 条）；P0 ${count(p0, 'auto')} / ${p0.length}`);
  report.push(`三栏：无条件 ${count(live, 'auto')} / 有条件（依赖推断实现）${count(live, 'cond')} / 没覆盖 ${count(live, 'none')}`);
  const delivered = new Set(table.delivered || []);
  for (let b = 0; b <= 8; b++) {
    const inB = live.filter((a) => a.batch === b);
    if (!inB.length) continue;
    const miss = inB.filter((a) => a.priority === 'P0' && col(a) !== 'auto').map((a) => a.id);
    const tag = delivered.has(b) ? '已交付' : '未交付';
    report.push(`第 ${b} 批（${tag}）：无条件 ${count(inB, 'auto')} / 有条件 ${count(inB, 'cond')} / 没覆盖 ${count(inB, 'none')}（共 ${inB.length}）；P0 没有无条件用例 ${miss.length} 条` + (delivered.has(b) && miss.length ? `：${miss.join('、')}` : ''));
  }
  const inferred = live.filter((a) => a.dependsOnInferred).map((a) => a.id);
  report.push(`依赖"推断实现"的 AC（初标 ${inferred.length} 条，有用例也只算有条件）`);
  // 门禁①：主路径 + 替代路径
  const keyAcs = new Map();
  for (const p of paths.values()) if (p.type === '主路径' && acs.has(p.ac)) keyAcs.set(p.ac, p.id);
  for (const a of live) if (a.altPath && !keyAcs.has(a.id)) keyAcs.set(a.id, '替代路径');
  for (const a of live) if (a.altPath && keyAcs.get(a.id) !== '替代路径') keyAcs.set(a.id, keyAcs.get(a.id) + '（替代路径）');
  const gate1Cond = [];
  for (const [id, label] of keyAcs) {
    const a = acs.get(id);
    if (a.manual) problems.push(`主路径和替代路径不能标人工：${label} ${id}`);
    if (!delivered.has(a.batch)) continue;
    if (!a._auto) problems.push(`门禁①：第 ${a.batch} 批已交付，${label} ${id} 没有存在的自动化用例`);
    else if (a.dependsOnInferred) gate1Cond.push(id);
  }
  if (gate1Cond.length) report.push(`门禁①里依赖推断实现、只算有条件的：${gate1Cond.join('、')}`);
  if (opts.runs) {
    report.push(`按测试报告核对：${opts.runs.cases.length} 个用例结果（跑了的 job：${[...opts.runs.jobsRan].sort().join('、') || '无'}）` + (carried.length ? `；这次按改动路径没跑、沿用上一次的：${carried.join('、')}` : ''));
  } else if (opts.staticOnly) {
    if ([...delivered].some((b) => b >= 1)) report.push('只做了静态检查；已交付批次的用例"真的跑过并通过"由 coverage-run job 按测试报告再查');
  } else if ([...delivered].some((b) => b >= 1)) {
    problems.push('门禁①：已交付名单里有第 1 批及以后，必须给 --reports 按测试报告核对用例真的跑过并通过（只做静态检查要显式写 --static）');
  }
  // 门禁②
  for (const b of table.readyForAcceptance || []) {
    if (!delivered.has(b)) problems.push(`门禁②：第 ${b} 批要交验收，但还没标已交付（readyForAcceptance 必须在 delivered 里）`);
    const inB = live.filter((x) => x.batch === b);
    for (const a of inB) {
      const manual = typeof a.manual === 'string' && /^人工：.+/.test(a.manual);
      if (!a._auto && !manual) problems.push(`门禁②：第 ${b} 批要交验收，${a.id} 没有归属（自动化用例或"人工：原因"）`);
    }
    const cond = inB.filter((a) => col(a) === 'cond').map((a) => a.id);
    report.push(`门禁②第 ${b} 批：Q6 之前只算有条件通过 ${cond.length} 条${cond.length ? '：' + cond.join('、') : ''}`);
  }
  // 只能往前走
  if (opts.base) {
    const base = opts.base;
    for (const b of base.delivered || []) if (!delivered.has(b)) problems.push(`只能往前走：第 ${b} 批在 staging 上已标已交付，这里去掉了`);
    const ready = new Set(table.readyForAcceptance || []);
    for (const b of base.readyForAcceptance || []) if (!ready.has(b)) problems.push(`只能往前走：第 ${b} 批在 staging 上已标交验收，这里去掉了`);
    const baseDelivered = new Set(base.delivered || []);
    for (const ba of base.acs || []) {
      const a = acs.get(ba.id);
      if (baseDelivered.has(ba.batch) && a && a.batch !== ba.batch) problems.push(`只能往前走：${ba.id} 在已交付的第 ${ba.batch} 批，不能改到第 ${a.batch} 批`);
    }
  } else if (opts.base === undefined) {
    report.push('（没给 --base，没查"只能往前走"）');
  }
  return { problems, report };
}

if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  const args = process.argv.slice(2);
  const bi = args.indexOf('--base');
  const ni = args.indexOf('--no-base');
  let base;
  if (bi >= 0) {
    // 给了 --base 就必须读得到、是合法 JSON，不然失败（测试复审 🟡2：不能把出错当成"staging 上没有"）
    const bf = args[bi + 1];
    args.splice(bi, 2);
    if (!bf || !existsSync(bf)) {
      console.log(`基准表 ${bf} 不存在`);
      process.exit(1);
    }
    base = JSON.parse(readFileSync(bf, 'utf8'));
  } else if (ni >= 0) {
    args.splice(ni, 1);
    base = null; // 调用方已经确认 staging 上没有这张表
    console.log('staging 上还没有这张表，这次不查"只能往前走"');
  }
  const si = args.indexOf('--static');
  const staticOnly = si >= 0;
  if (staticOnly) args.splice(si, 1);
  const ri = args.indexOf('--reports');
  let runs;
  if (ri >= 0) {
    const rd = args[ri + 1];
    args.splice(ri, 2);
    if (!rd || !existsSync(rd)) {
      console.log(`测试报告目录 ${rd} 不存在`);
      process.exit(1);
    }
    runs = readReports(rd);
  }
  const file = args[0] || join(ROOT, '验收对照', '对照表.json');
  const { problems, report } = check(JSON.parse(readFileSync(file, 'utf8')), { base, runs, staticOnly });
  for (const r of report) console.log(r);
  if (problems.length) {
    console.log(`\n验收对照表检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log('\n验收对照表检查通过');
}
