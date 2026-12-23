#!/usr/bin/env node
// 验收对照表检查（技术方案 12.2，说明书 39 章 AC-39-02；开发计划 05 第 3 节）。不依赖任何库。CI basic（静态）和 coverage-run（按测试报告）跑。
// 用法：node scripts/check-coverage.mjs [对照表路径] [--base 基准对照表路径 | --no-base] [--reports 测试报告目录 --expect job,… [--full] | --static]
//   --base：origin/staging 上的同一张表（CI 用 git show 取出来），读不到或不是合法 JSON 就失败；
//   --no-base：调用方已确认 staging 上没有这张表（CI 先用 git ls-tree 查），不查"只能往前走"。
//   --reports：各 job 的 JUnit XML 测试报告（目录下按 job 分子目录 test-reports-<job>：basic、mt5-sim、gateway、backend、web-portal、web-admin、e2e）。
//      给了才核对"AC 用例真的跑过并通过"（测试复审：条件跳过 @DisabledIf / assume / t.skip() / test.describe.skip 等静态看不出来，
//      报告里是 skipped 就不算；Playwright 的 test.fail（期望失败）报告里没有 <failure>，按 <property name="fail"> 认出来，也不算）。
//      只认 AC 自己的用例文件在它所属 job 的报告里的用例（按 classname / 文件对上，不许别处同编号的用例顶替，测试审查 🔴3）；
//      同目录下的 inferred-hits*.txt（运行时碰到 X-Mt5-Sim-Inferred 的用例，一行一个"classname<TAB>用例名"）用来核对 dependsOnInferred；
//      job-inferred-hits*.txt（e2e 收尾写的"后台任务调到推断接口"，一行"接口<TAB>次数"）不算到用例头上，报告里单列一行显示（#94 审查第 1 条）；
//      expected-status*.txt（e2e 夹具记下的"期望结果不是通过"的用例，同样格式）里的用例一律算没覆盖——直接改 testInfo.expectedStatus 时
//      JUnit 报告里没有标记（PR #6 测试复审 🟡1），静态扫也拦 expectedStatus 这个写法。
//   --expect：这次该跑的 job（CI 按 changes 的输出给）。该跑却没有报告 → 失败（测试审查 🔴2）；没列的 job 才算"按改动路径没跑、沿用上一次"。
//   --full：这次全部都跑（对照表、覆盖检查、CI 改了，或 push）：不许出现"沿用上一次"。
//   --static：只做静态检查（CI basic 用，测试还没跑）。已交付名单里有第 1 批及以后时，"真的跑过"由 coverage-run job 带 --reports 再查一遍。
// 做什么：
//   ① 格式：AC 编号唯一、格式 AC-NN-xx；batch 是 0～8 或 null（null 必须写 void 原因）；路径编号唯一、类型是 主路径 / 分支 / 出错、指向存在的 AC。
//      总数钉死：449 条 AC（446 条归批 + 3 条作废）、145 条路径（主路径 17 / 分支 34 / 出错 94）、17 条主路径的编号、5 条替代路径的 AC。
//   ② 用例存在：tests 里的每个文件都在测试目录（路径含 /src/test/、文件名含 .test.、或在 e2e/tests/ 下），
//      而且 AC 编号出现在用例名里（Java 的 @DisplayName / @Tag，JS 的 test() / it() / describe() 标题），不然不算"存在的自动化用例"。
//      静态扫：用例文件里出现"推断实现"的命令（见 INFERRED_COMMANDS），对应的 AC 必须标 dependsOnInferred。
//   ③ 统计分三栏：无条件（有用例、不依赖推断）/ 有条件（有用例、依赖推断）/ 没覆盖。主数字（已自动化 x / 145、AC 覆盖）只算无条件。
//      标了 partial（只覆盖一半）的 AC 不算进前两栏，单独计"只覆盖一半"（PR #8 产品复审 🟡4）。
//      标了 staging（测试服上还没验证的部分，写清原因）的单独列一行"staging 未验证"，不改三栏统计（本地用例照算；PR #10 测试复审 🟡1）。
//   ④ 门禁①：delivered 里的批次，主路径和替代路径对应的 AC 都要有存在的自动化用例（有条件的也算，但单独列出来），不能标人工。
//   ⑤ 门禁②：readyForAcceptance 必须是 delivered 的子集；这些批次每条 AC 都要有归属（自动化用例或"人工：原因"）；
//      依赖推断的列成"Q6 之前只算有条件通过"清单；还标着 partial 的 AC 直接不通过（另一半没补不能交验收）。
//   ⑥ 只能往前走（和 --base 比）：delivered、readyForAcceptance 不能少；已交付批次里的 AC 不能换批。
// 退出码：有问题 1，没有 0。
import { existsSync, readFileSync, readdirSync, statSync } from 'node:fs';
import { join, dirname, resolve, relative, sep } from 'node:path';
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
/** e2e 自动夹具的名字（e2e/support/fixtures.ts）：用例文件里出现就算绕过 */
export const INFERRED_FIXTURE = /\binferredHits\b/;
/** 目录下所有文件（递归；目录不存在给空） */
function listFiles(dir) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { withFileTypes: true }).flatMap((e) => (e.isDirectory() ? listFiles(join(dir, e.name)) : [join(dir, e.name)]));
}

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
const JS_SKIPPED = /\b(?:(?:test|it|describe)(?:\.\w+)*\.(?:skip|fixme|todo|fail|fails)|xit|xtest|xdescribe)\s*\(/g;
/** 用例体里有条件地跳过或标期望失败（Playwright 的 test.skip() / test.fixme() / test.fail() 写在用例里） */
const JS_INNER_SKIP = /\b(?:test|it)(?:\.\w+)*\.(?:skip|fixme|fail)\s*\(/;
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
  const js = new RegExp(`\\b(?:test|it|describe)(?:\\.(?:only|serial|describe|parallel|slow))*\\(\\s*${q}[^"'\`\\n]*${esc(id)}`, 'g');
  let m;
  while ((m = js.exec(t))) {
    if (!inCode(m.index)) continue;
    const open = mask.indexOf('(', m.index);
    const body = rawMask.slice(open, matchClose(rawMask, open) + 1);
    if (!JS_INNER_SKIP.test(body)) return true;
  }
  return false;
}

/** CI 里出测试报告的 job（web 是矩阵，门户、后台各一份报告） */
export const JOBS = ['basic', 'mt5-sim', 'gateway', 'backend', 'web-portal', 'web-admin', 'e2e'];

/** 用例文件归哪个 CI job 跑（--reports 下的子目录 test-reports-<job>）；认不出来返回 null（检查会报错，不会静默"沿用"） */
export function jobOf(testFile) {
  const rules = [['mt5-sim/', 'mt5-sim'], ['mt-gateway/', 'gateway'], ['crm-app/', 'backend'], ['web/portal/', 'web-portal'], ['web/admin/', 'web-admin'], ['e2e/', 'e2e'], ['deploy/', 'e2e'], ['scripts/', 'basic']];
  for (const [prefix, job] of rules) if (testFile.startsWith(prefix)) return job;
  return null;
}

/** Java 用例的源码根目录（surefire 报告的 classname 是全限定类名） */
const JAVA_ROOT = { 'mt5-sim': 'mt5-sim/src/test/java/', gateway: 'mt-gateway/src/test/java/', backend: 'crm-app/src/test/java/' };
/** node --test 的 JUnit 报告没有文件名（classname 都是 "test"）：CI 每个文件单独出一份，文件名是 node~<encodeURIComponent(路径)>.xml */
const NODE_REPORT = /^node~(.+)\.xml$/;

const decode = (x) => x.replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&lt;/g, '<').replace(/&gt;/g, '>')
  .replace(/&#x([0-9a-fA-F]+);/g, (_, n) => String.fromCodePoint(parseInt(n, 16))).replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(+n)).replace(/&amp;/g, '&');

/**
 * 解析一份 JUnit XML（测试审查 🟡1：不用正则切 <testcase>，用例输出里有 "</testcase>" 也不会截断）：
 * 按 XML 的词法走一遍——注释、CDATA、处理指令、DOCTYPE 整段跳过，属性值里的 > 不算标签结束。
 * 返回 [{ classname, name, file, status: passed | failed | skipped }]。
 * 用例里有 <failure> / <error> → failed；<skipped> → skipped；Playwright 的 test.fail（期望失败，报告里不出 <failure>，只多一个
 * <property name="fail">）→ failed（测试审查 🔴1：期望失败的用例一律不算通过）。
 */
export function parseJUnit(xml) {
  const out = [];
  let cur = null;
  let depth = 0; // 在当前 testcase 里的层数
  let i = 0;
  const n = xml.length;
  const skipTo = (end, from) => {
    const k = xml.indexOf(end, from);
    if (k < 0) throw new Error(`JUnit 报告不完整：缺 ${end}`);
    return k + end.length;
  };
  while (i < n) {
    const lt = xml.indexOf('<', i);
    if (lt < 0) break;
    if (xml.startsWith('<!--', lt)) { i = skipTo('-->', lt + 4); continue; }
    if (xml.startsWith('<![CDATA[', lt)) { i = skipTo(']]>', lt + 9); continue; }
    if (xml.startsWith('<?', lt)) { i = skipTo('?>', lt + 2); continue; }
    if (xml.startsWith('<!', lt)) { i = skipTo('>', lt + 2); continue; }
    // 标签：读到不在引号里的 >
    let j = lt + 1;
    let q = null;
    while (j < n && (q || xml[j] !== '>')) {
      if (q) { if (xml[j] === q) q = null; } else if (xml[j] === '"' || xml[j] === "'") q = xml[j];
      j++;
    }
    if (j >= n) throw new Error('JUnit 报告不完整：标签没有闭合');
    const raw = xml.slice(lt + 1, j);
    i = j + 1;
    const closing = raw.startsWith('/');
    const selfClose = !closing && raw.endsWith('/');
    const body = closing ? raw.slice(1) : selfClose ? raw.slice(0, -1) : raw;
    const nm = /^\s*([\w:.-]+)/.exec(body);
    if (!nm) continue;
    const tag = nm[1];
    const attrs = {};
    const ar = /([\w:.-]+)\s*=\s*("([^"]*)"|'([^']*)')/g;
    let a;
    while ((a = ar.exec(body.slice(nm[0].length)))) attrs[a[1]] = decode(a[3] ?? a[4]);
    if (closing) {
      if (cur && tag === 'testcase' && depth === 0) { out.push(cur); cur = null; }
      else if (cur) depth--;
      continue;
    }
    if (tag === 'testcase' && !cur) {
      cur = { classname: attrs.classname || '', name: attrs.name || '', file: attrs.file || '', status: 'passed' };
      depth = 0;
      if (selfClose) { out.push(cur); cur = null; }
      continue;
    }
    if (!cur) continue;
    if (!selfClose) depth++;
    if (tag === 'failure' || tag === 'error') cur.status = 'failed';
    else if (tag === 'skipped' && cur.status !== 'failed') cur.status = 'skipped';
    else if (tag === 'property' && attrs.name === 'fail') cur.status = 'failed';
  }
  if (cur) throw new Error('JUnit 报告不完整：testcase 没有闭合');
  return out;
}

/** 报告里的用例对应仓库里哪个文件（对不上返回 null） */
export function caseFile(c, job) {
  if (c.file) return c.file;
  if (JAVA_ROOT[job]) return c.classname ? JAVA_ROOT[job] + c.classname.split('$')[0].replace(/\./g, '/') + '.java' : null;
  if (job === 'e2e') return c.classname ? 'e2e/tests/' + c.classname : null; // Playwright：classname 是相对 e2e/tests 的文件路径
  if (job === 'web-admin' || job === 'web-portal') return c.classname ? `web/${job.slice(4)}/` + c.classname : null; // Vitest：相对前端根目录
  return null;
}

/** 用例的唯一键（和 inferred-hits 文件里的一行一致）：classname + TAB + 用例名 */
export const caseKey = (c) => `${c.classname}\t${c.name}`;

/** 读测试报告目录：{ cases: [{ classname, name, file, status, job }], jobsRan: Set, inferred: Set<caseKey>, notPassing: Set<caseKey> } */
/** 测试报告目录名：test-reports-<job>，可带 --a<第几次运行> */
export const REPORT_DIR = /^test-reports-(.+?)(?:--a(\d+))?$/;

export function readReports(dir) {
  const cases = [];
  const jobsRan = new Set();
  const inferred = new Set();
  const notPassing = new Set();
  /** 后台任务（crm-app 定时任务，带 X-Crm-Origin: job）调到推断接口的次数，按接口合计（e2e 收尾写的 job-inferred-hits*.txt；#94 审查第 1 条） */
  const jobInferred = new Map();
  const lines = (p, set) => {
    for (const l of readFileSync(p, 'utf8').split('\n')) if (l.trim()) set.add(l.replace(/\r$/, ''));
  };
  const walk = (d, job) => {
    for (const f of readdirSync(d)) {
      const p = join(d, f);
      if (statSync(p).isDirectory()) walk(p, job);
      else if (f.endsWith('.xml')) {
        const nodeFile = NODE_REPORT.exec(f);
        for (const c of parseJUnit(readFileSync(p, 'utf8'))) cases.push({ ...c, file: nodeFile ? decodeURIComponent(nodeFile[1]) : c.file, job });
      } else if (/^inferred-hits.*\.txt$/.test(f)) lines(p, inferred);
      else if (/^job-inferred-hits.*\.txt$/.test(f)) {
        for (const l of readFileSync(p, 'utf8').split('\n')) {
          const [cmd, n] = l.replace(/\r$/, '').split('\t');
          if (cmd && /^\d+$/.test(n ?? '')) jobInferred.set(cmd, (jobInferred.get(cmd) ?? 0) + Number(n));
        }
      }
      else if (/^expected-status.*\.txt$/.test(f)) lines(p, notPassing);
    }
  };
  // 子目录名 test-reports-<job>--a<第几次运行>（CI 的 github.run_attempt）。只重跑失败的 job 时，同一个 run 里同一个 job 有新旧两份报告，
  // download-artifact 按名字模式全下下来；每个 job 只认次数最大的那份，旧的（失败那次）不读。没有后缀的当第 0 次（本机、旧格式）。
  const latest = new Map();
  for (const sub of readdirSync(dir)) {
    if (!statSync(join(dir, sub)).isDirectory()) continue;
    const m = REPORT_DIR.exec(sub);
    if (!m) continue;
    const attempt = m[2] === undefined ? 0 : Number(m[2]);
    const prev = latest.get(m[1]);
    if (!prev || attempt > prev.attempt) latest.set(m[1], { sub, attempt });
  }
  for (const [job, { sub }] of latest) {
    jobsRan.add(job);
    walk(join(dir, sub), job);
  }
  return { cases, jobsRan, inferred, notPassing, jobInferred };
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
  const KNOWN_AC_KEYS = new Set(['id', 'batch', 'priority', 'tests', 'manual', 'partial', 'dependsOnInferred', 'altPath', 'staging', 'void', 'realEnv']);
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
    for (const k of Object.keys(a)) {
      if (k.startsWith('_')) continue;
      if (!KNOWN_AC_KEYS.has(k)) problems.push(`${a.id} 有不认识的键：${k}（只认 ${[...KNOWN_AC_KEYS].join('、')}）`);
    }
    if ('partial' in a && (typeof a.partial !== 'string' || !a.partial.trim())) problems.push(`${a.id} 的 partial 要写清还差哪一半、在哪一批补`);
    if ('staging' in a && (typeof a.staging !== 'string' || !/^未验证：\S/.test(a.staging))) problems.push(`${a.id} 的 staging 要写成"未验证：原因"`);
    // 真实环境回归（第 8 批 B8-0，开发计划 05 第 3 节）：true = 和真实 MT5、TopUP、邮件、生产机相关，第 8 批在真实环境回归；
    // 真实对照表（钉死总数时）每条都要填 true / false，缺一条就红；小表（测试）不填可以，填了也要是布尔值
    if ('realEnv' in a ? typeof a.realEnv !== 'boolean' : pinned || opts.requireRealEnv) problems.push(`${a.id} 的 realEnv（真实环境回归：是 / 否）要填 true 或 false`);
    a._auto = false;
    for (const t of a.tests || []) {
      if (!isTestFile(t)) {
        problems.push(`${a.id} 指向的不是测试目录里的文件：${t}`);
        continue;
      }
      if (!jobOf(t)) {
        problems.push(`${a.id} 的用例文件 ${t} 不归任何 CI job（认不出在哪个 job 跑，按报告核对不了）`);
        continue;
      }
      const text = readFile(t);
      if (text === null) problems.push(`${a.id} 指向的用例文件不存在：${t}`);
      else if (!inTestName(text, a.id)) problems.push(`${a.id} 指向的用例文件里没有以这个编号命名的用例：${t}`);
      else if (jobOf(t) === 'e2e' && /\bexpectedStatus\b/.test(text)) problems.push(`${a.id} 的用例文件 ${t} 改了 expectedStatus（等于声明"期望失败"），不算覆盖`);
      else if (jobOf(t) === 'e2e' && INFERRED_FIXTURE.test(text)) problems.push(`${a.id} 的用例文件 ${t} 出现 inferredHits（可能覆盖了自动夹具），不算覆盖`);
      else {
        a._auto = true;
        const used = INFERRED_COMMANDS.filter((c) => text.includes(c));
        if (used.length && !a.dependsOnInferred) problems.push(`${a.id} 的用例文件 ${t} 用到推断实现的命令（${used.join('、')}），AC 要标 dependsOnInferred`);
      }
    }
  }
  // e2e 用例里一律不许出现 inferredHits（PR #6 测试 🟡②）：用 test.extend 覆盖同名自动夹具，就绕过了 expected-status 和推断计数的记录。
  // 不管有没有被对照表引用，e2e/tests 下每个文件都查
  const listE2e = opts.listE2e || (() => listFiles(join(ROOT, 'e2e/tests')).map((p) => relative(ROOT, p).split(sep).join('/')));
  for (const f of listE2e()) {
    const text = readFile(f);
    if (text !== null && INFERRED_FIXTURE.test(text)) problems.push(`${f} 里出现 inferredHits：e2e 用例不能覆盖或引用这个自动夹具（会绕过 expected-status 和推断计数，PR #6 测试 🟡）`);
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
    const notPassing = opts.runs.notPassing || new Set();
    const expected = new Set(opts.expected || []);
    for (const j of expected) {
      if (!JOBS.includes(j)) problems.push(`--expect 里有不认识的 job：${j}`);
      else if (!jobsRan.has(j)) problems.push(`job ${j} 这次该跑，却没有测试报告（test-reports-${j}）：报告目录或上传路径不对，不能当成"没跑、沿用上一次"`);
    }
    for (const a of acs.values()) {
      if (!a._auto) continue;
      const idRe = new RegExp(`(^|[^\\w-])${esc(a.id)}(?![\\w-])`);
      const why = [];
      let carry = false;
      for (const t of a.tests || []) {
        const job = jobOf(t);
        if (!job || !isTestFile(t)) continue; // 上面已报
        if (!jobsRan.has(job)) {
          if (expected.has(job)) why.push(`${t}：job ${job} 没有报告`);
          else if (opts.full) why.push(`${t}：这次全部都跑，job ${job} 却没有报告`);
          else carry = true; // 这个 job 这次按改动路径跳过：用例和对照表都没改，沿用 staging 上一次的结果
          continue;
        }
        // 只认这个文件、这个 job 的报告里、名字带编号的用例（测试审查 🔴3）
        const mine = cases.filter((c) => c.job === job && caseFile(c, job) === t && idRe.test(`${c.classname} ${c.name}`));
        const bad = mine.filter((c) => c.status !== 'passed' || notPassing.has(caseKey(c)));
        if (!mine.length) why.push(`${t}：报告里没有这个文件里带编号的用例`);
        else if (bad.length) why.push(bad.map((c) => `${c.status === 'skipped' ? '跳过' : '失败或期望失败'}：${c.name}`).join('；'));
        else {
          const hit = mine.filter((c) => inferred.has(caseKey(c)));
          if (hit.length && !a.dependsOnInferred) problems.push(`${a.id} 的用例运行时调到了推断实现的接口（响应头 X-Mt5-Sim-Inferred）：${hit.map((c) => c.name).join('；')}，AC 要标 dependsOnInferred`);
        }
      }
      if (why.length) {
        a._auto = false;
        problems.push(`${a.id} 的用例没有真的跑过并通过（${why.join('；')}）`);
      } else if (carry) carried.push(a.id);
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
  const col = (a) => (!a._auto ? 'none' : a.partial ? 'part' : a.dependsOnInferred ? 'cond' : 'auto');
  const count = (list, c) => list.filter((a) => col(a) === c).length;
  const pathAcs = [...paths.values()].map((p) => acs.get(p.ac)).filter(Boolean);
  report.push(`已自动化 ${count(pathAcs, 'auto')} / ${paths.size}（走查路径，只算无条件）；另有有条件 ${count(pathAcs, 'cond')} 条、只覆盖一半 ${count(pathAcs, 'part')} 条、没覆盖 ${count(pathAcs, 'none')} 条`);
  const p0 = live.filter((a) => a.priority === 'P0');
  report.push(`AC 覆盖（只算无条件）：${count(live, 'auto')} / ${live.length}（另有作废 ${acs.size - live.length} 条）；P0 ${count(p0, 'auto')} / ${p0.length}`);
  // 后台任务调到推断接口（单列：不算到任何用例头上，也不改三栏；照样显示出来，#94 审查第 1 条）
  if (opts.runs?.jobInferred?.size) {
    report.push(`后台任务调到推断实现的接口（crm-app 定时任务发起，不算到正在跑的用例头上）：${[...opts.runs.jobInferred].map(([c, n]) => `${c} ${n} 次`).join('、')}`);
  }
  report.push(`三栏：无条件 ${count(live, 'auto')} / 有条件（依赖推断实现）${count(live, 'cond')} / 没覆盖 ${count(live, 'none')}；另有只覆盖一半 ${count(live, 'part')}（不算进主数字）`);
  const delivered = new Set(table.delivered || []);
  for (let b = 0; b <= 8; b++) {
    const inB = live.filter((a) => a.batch === b);
    if (!inB.length) continue;
    const miss = inB.filter((a) => a.priority === 'P0' && col(a) !== 'auto').map((a) => a.id);
    const tag = delivered.has(b) ? '已交付' : '未交付';
    report.push(`第 ${b} 批（${tag}）：无条件 ${count(inB, 'auto')} / 有条件 ${count(inB, 'cond')} / 没覆盖 ${count(inB, 'none')}（共 ${inB.length}${count(inB, 'part') ? `，其中只覆盖一半 ${count(inB, 'part')}` : ''}）；P0 没有无条件用例 ${miss.length} 条` + (delivered.has(b) && miss.length ? `：${miss.join('、')}` : ''));
  }
  const partial = live.filter((a) => a.partial);
  if (partial.length) report.push(`只覆盖了一半（有用例也不能当完成，另一半在后面的批次补）：${partial.map((a) => `${a.id}（${a.partial}）`).join('；')}`);
  const onStaging = live.filter((a) => typeof a.staging === 'string' && a.staging);
  if (onStaging.length) report.push(`staging 未验证（本地用例照算，测试服上还没验证的部分）：${onStaging.map((a) => `${a.id}（${a.staging.replace(/^未验证：/, '')}）`).join('；')}`);
  const inferred = live.filter((a) => a.dependsOnInferred).map((a) => a.id);
  const realEnv = live.filter((a) => a.realEnv === true);
  if (realEnv.length) report.push(`真实环境回归（第 8 批在真实 MT5、TopUP、邮件、生产机上回归）：${realEnv.length} 条`);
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
    report.push(`按测试报告核对：${opts.runs.cases.length} 个用例结果（有报告的 job：${[...opts.runs.jobsRan].sort().join('、') || '无'}；该跑的：${[...(opts.expected || [])].sort().join('、') || '无'}${opts.full ? '；全部都跑' : ''}）` + (carried.length ? `；这次按改动路径没跑、沿用上一次的：${carried.join('、')}` : ''));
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
      else if (a.partial) problems.push(`门禁②：第 ${b} 批要交验收，${a.id} 还只覆盖了一半（${a.partial}），补上另一半、去掉 partial 才能交`);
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
  const ei = args.indexOf('--expect');
  let expected;
  if (ei >= 0) {
    expected = (args[ei + 1] || '').split(',').map((x) => x.trim()).filter(Boolean);
    args.splice(ei, 2);
  }
  const fi = args.indexOf('--full');
  const full = fi >= 0;
  if (full) args.splice(fi, 1);
  if (runs && !expected) {
    console.log('给了 --reports 就要给 --expect（这次该跑的 job），不然分不清"没跑"和"报告丢了"');
    process.exit(1);
  }
  if (full) expected = [...JOBS];
  const file = args[0] || join(ROOT, '验收对照', '对照表.json');
  const { problems, report } = check(JSON.parse(readFileSync(file, 'utf8')), { base, runs, staticOnly, expected, full });
  for (const r of report) console.log(r);
  if (problems.length) {
    console.log(`\n验收对照表检查没有通过（${problems.length} 处）：`);
    for (const p of problems) console.log('- ' + p);
    process.exit(1);
  }
  console.log('\n验收对照表检查通过');
}
