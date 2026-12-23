#!/usr/bin/env node
// 统一的变异脚本（B319；"变异还原后没重编"同类第 3 次，C165 ③ 改成机器保证）。
//
// 用法：
//   node scripts/mutate.mjs 变异清单.json        逐个变异：改源文件 → 跑指定测试 → 不管成功失败都还原 → 报告抓到 / 没抓到
//   node scripts/mutate.mjs --restore           上一次被 kill -9 / 机器重启打断时，按日志把源文件还原（同样刷新时间、删 class）
//
// 变异清单（JSON）：
//   {
//     "cmd": "可选：跑测试的命令，{test} 换成每条变异的 test；不写就用下面的 Maven 默认命令（数据库等环境变量照常从外面带进来）",
//     "reports": "可选：测试报告目录（JUnit XML），默认 crm-app/target/surefire-reports；写 null 不核对报告",
//     "reset": "可选：清测试库残留的命令（在仓库根目录跑）。每次跑测试之前一次（基线每个 test 前、每条变异改源码前），基线和变异看到同样干净的库；退出码不是 0 就停下（先打已判好的结果）",
//     "mutations": [
//       { "name": "退回去掉锁后再查", "file": "crm-app/src/main/java/.../X.java", "from": "原文（必须恰好出现一次）", "to": "变异后", "test": "TopUpPayoutReconTest" }
//     ]
//   }
//
// 机器保证（都不靠人记得）：
//   ① 还原：每条变异跑完（成功、失败、命令起不来、Ctrl-C、SIGTERM、SIGHUP）都写回原文；改之前先把原文记进根目录 .mutate-journal.json，
//      kill -9 之类来不及还原的，下次运行会拒绝开工、提示先 --restore。
//   ② 重编：还原后把源文件时间刷成现在，并删掉它编出来的 class（同名 .class 和内部类 X$*.class）。
//      以前用 mv / shutil.move 还原，备份带着改之前的旧时间，Maven 增量编译看源文件比 class 旧就不重编，变异体的 class 留在 target 里（项目索引问题索引 D4-1 那行，第 3 次）。
//   ③ 真跑到用例：跑之前清掉报告目录，跑完数报告里的用例数；0 条算"无效"（例如 -Dtest 里写中文方法名匹配不到，Maven 照样退出 0）。
//   ④ 一条一条来：清单里 from 不是恰好一次的，整份清单一条都不改、直接报错。
//   ⑤ 先跑基线（#121 审查 🔴1）：每个不同的 test 先在原代码上跑一遍，必须退出 0、真跑到用例、没有红的，才开始变异；
//      判"抓到"要报告里真有红的用例（基线里跑过且通过的那些），只有准备阶段 / 类级失败（例如 Spring 上下文起不来）、命令起不来、进程崩了报告却全过，都算"无效"；
//      不给报告目录（reports: null）不跑；全部跳过算"无效"。
//      类级守卫（SharedRowsGuard、LeftoverRowsGuard 这类在类结束时才红的）：变异条写 "expectClassFailure": "期望的失败信息片段"，
//      红的不是基线用例、但出错信息里有这段文字（且退出非 0）就算"抓到"（项目索引待办 #130 ①，PR #145）；不写照旧判"无效"。
//   ⑥ 子进程整组停（#121 审查 🔴2）：测试命令放进自己的进程组，还原前把整组杀掉并等它们都退出（复合命令里 bash 不 exec，mvn 是孙进程）；
//      日志里记进程组号，--restore 先确认上一轮的进程都退出了；还原后再扫一遍，比源文件新的对应 class 删掉。
//   ⑦ 只动仓库里的东西（#121 审查 🟡1、🟡5）：file 必须在仓库里；报告目录必须在仓库里某个 target 目录下面（清目录前核）。
//      test 只许字母、数字和 _ . , * # + -（🟡4：不让它被 bash 展开或注入）。
//   ⑧ 测试库残留（crm-B8-8 #171 跑变异时发现：变异体"核对时补样本"往测试库写了一条样本，源码还原了、库里的行还在，之后原代码的用例在本机误红）：
//      本工具只还原源码，不还原测试库。清单写了 reset，就在每次跑测试之前跑一次（基线每个 test 前、每条变异改源码前；#173 审查 🟡2：
//      基线和变异看到同样干净的库）；失败就停：先打已判好的结果，再打停下的原因，退出码 2，不出最终结论（🟡3）；
//      没写 reset 的，跑完在结果后面打一行提醒（resetHint）。
import { readFileSync, writeFileSync, existsSync, rmSync, readdirSync, statSync, utimesSync, mkdirSync } from 'node:fs';
import { join, dirname, basename, resolve, relative, sep } from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const JOURNAL = '.mutate-journal.json';
export const DEFAULT_REPORTS = 'crm-app/target/surefire-reports';
export const DEFAULT_CMD = 'mvn -B -ntp -q -f crm-app/pom.xml -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest={test} test';
/** 准备阶段的失败（不是被测代码的断言）：出现在出错信息里就不算"抓到" */
export const SETUP_ERRORS = ['Failed to load ApplicationContext', 'ApplicationContext failure threshold'];
const TEST_CHARS = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.,*#+-';

/** p 在 root 里面（不是 root 本身）。返回相对路径（/ 分隔），不在里面返回 null */
export function insideRoot(root, p) {
  const rel = relative(resolve(root), resolve(root, p));
  if (rel === '' || rel === '..' || rel.startsWith('..' + sep) || resolve(rel) === rel) return null;
  return rel.split(sep).join('/');
}

/** 报告目录只许在仓库里某个 target 目录下面（例如 crm-app/target/surefire-reports），否则清目录可能删掉整个仓库 */
export function checkReportsDir(root, reports) {
  const rel = insideRoot(root, reports);
  const parts = rel ? rel.split('/') : [];
  const t = parts.indexOf('target');
  if (!rel || t < 0 || t === parts.length - 1) throw new Error(`报告目录 ${reports} 不行：必须在仓库里某个 target 目录下面（例如 ${DEFAULT_REPORTS}）`);
  return resolve(root, reports);
}

/** 源文件对应的编译产物：.../src/main/java/a/B.java → .../target/classes/a/B.class 和 B$*.class（test 同理到 test-classes）。不是 Java 返回空 */
export function classFilesOf(root, file) {
  const rel = relative(root, resolve(root, file)).split(sep).join('/');
  if (!rel.endsWith('.java')) return [];
  for (const [kind, out] of [['main', 'classes'], ['test', 'test-classes']]) {
    const mark = `src/${kind}/java/`;
    const at = rel.indexOf(mark);
    if (at < 0) continue;
    const cls = rel.slice(at + mark.length, -'.java'.length);
    const dir = join(root, rel.slice(0, at), 'target', out, dirname(cls));
    const name = basename(cls);
    if (!existsSync(dir)) return [];
    return readdirSync(dir).filter((f) => f === `${name}.class` || (f.startsWith(`${name}$`) && f.endsWith('.class'))).map((f) => join(dir, f));
  }
  return [];
}

/** 写回原文 → 时间刷成现在 → 删掉编出来的 class。返回删掉的 class 数 */
export function restoreFile(root, file, original) {
  if (!insideRoot(root, file)) throw new Error(`不在仓库里，不动：${file}`);
  const abs = resolve(root, file);
  writeFileSync(abs, original);
  const now = new Date();
  utimesSync(abs, now, now);
  const stale = classFilesOf(root, file);
  for (const c of stale) rmSync(c, { force: true });
  return stale.length;
}

/** 还原后再扫一遍：对应的 class 比源文件新（还原后又被写回来的变异体）就删。返回删掉的个数 */
export function sweepNewerClasses(root, file) {
  const src = statSync(resolve(root, file)).mtimeMs;
  let n = 0;
  for (const c of classFilesOf(root, file)) {
    if (statSync(c).mtimeMs >= src) {
      rmSync(c, { force: true });
      n++;
    }
  }
  return n;
}

/** 这个进程组（负数 pid）或进程还在不在 */
export function alive(pid) {
  if (!pid) return false;
  try {
    process.kill(pid, 0);
    return true;
  } catch (e) {
    return e.code === 'EPERM';
  }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

/** 停掉整个进程组：先 SIGTERM，等 graceMs 还在就 SIGKILL，直到组里一个都不剩 */
export async function stopGroup(pgid, graceMs = 5000) {
  if (!pgid || !alive(-pgid)) return;
  try { process.kill(-pgid, 'SIGTERM'); } catch { /* 已经没了 */ }
  for (let waited = 0; alive(-pgid); waited += 50) {
    if (waited === graceMs) try { process.kill(-pgid, 'SIGKILL'); } catch { /* 已经没了 */ }
    await sleep(50);
  }
}

function readJournal(root) {
  const p = join(root, JOURNAL);
  return existsSync(p) ? JSON.parse(readFileSync(p, 'utf8')) : null;
}

function writeJournal(root, j) {
  writeFileSync(join(root, JOURNAL), JSON.stringify(j));
}

/**
 * 按日志还原（--restore，以及信号处理里用）。返回还原的文件列表。
 * checkAlive：上一轮的变异进程或它的测试命令进程组还活着就拒绝（--restore 用；信号处理里是自己停完了再调，不查）。
 */
export function restoreFromJournal(root, { checkAlive = false } = {}) {
  const j = readJournal(root);
  if (!j) return [];
  if (checkAlive) {
    if (j.runner && j.runner !== process.pid && alive(j.runner)) throw new Error(`上一轮变异脚本（进程 ${j.runner}）还在跑，先停掉它（它收到 Ctrl-C / kill 会自己还原）`);
    if (j.pgid && alive(-j.pgid)) throw new Error(`上一轮的测试命令（进程组 ${j.pgid}）还在跑，会在还原后把变异体的 class 写回来；先 kill -- -${j.pgid} 再 --restore`);
  }
  const done = [];
  for (const e of j.files) {
    restoreFile(root, e.file, Buffer.from(e.original, 'base64'));
    sweepNewerClasses(root, e.file);
    done.push(e.file);
  }
  rmSync(join(root, JOURNAL), { force: true });
  return done;
}

function okTest(t) {
  for (const ch of t) if (!TEST_CHARS.includes(ch)) return false;
  return t.length > 0;
}

/** 清单检查：每条都有 name / file / from / to / test，file 在仓库里，from 在文件里恰好一次，test 字符合规；报告目录合规。有问题抛错，什么都不改 */
export function validate(root, spec) {
  if (!spec || !Array.isArray(spec.mutations) || spec.mutations.length === 0) throw new Error('清单里没有 mutations');
  const problems = [];
  if (spec.reset !== undefined && (typeof spec.reset !== 'string' || spec.reset.trim() === '')) problems.push('reset 要是一条非空的命令（字符串）；不清库就别写这一项');
  if (spec.reports === null) problems.push('reports 不能是 null：没有报告就判断不了是不是真有用例红了（#121 审查 🔴1）');
  else {
    try {
      checkReportsDir(root, spec.reports === undefined ? DEFAULT_REPORTS : spec.reports);
    } catch (e) {
      problems.push(e.message);
    }
  }
  spec.mutations.forEach((m, i) => {
    const tag = `第 ${i + 1} 条（${m?.name ?? '没写 name'}）`;
    for (const k of ['name', 'file', 'from', 'test']) if (typeof m?.[k] !== 'string' || m[k] === '') problems.push(`${tag}：缺 ${k}`);
    if (typeof m?.to !== 'string') problems.push(`${tag}：缺 to（删掉一段写空字符串）`);
    if (typeof m?.test === 'string' && m.test !== '' && !okTest(m.test)) problems.push(`${tag}：test 只许字母、数字和 _ . , * # + -（内部类用外层类名跑）：${m.test}`);
    if (typeof m?.file !== 'string' || typeof m?.from !== 'string') return;
    if (!insideRoot(root, m.file)) return problems.push(`${tag}：文件不在仓库里 ${m.file}`);
    const abs = resolve(root, m.file);
    if (!existsSync(abs)) return problems.push(`${tag}：文件不存在 ${m.file}`);
    const n = readFileSync(abs, 'utf8').split(m.from).length - 1;
    if (n !== 1) problems.push(`${tag}：from 在 ${m.file} 里出现 ${n} 次（要恰好 1 次）`);
    if (m.from === m.to) problems.push(`${tag}：from 和 to 一样，不是变异`);
    if (m.expectClassFailure !== undefined && (typeof m.expectClassFailure !== 'string' || m.expectClassFailure.trim() === '')) {
      problems.push(`${tag}：expectClassFailure 要写一段非空的期望失败信息`);
    }
  });
  if (problems.length) throw new Error('清单有问题，一条都没改：\n  ' + problems.join('\n  '));
}

/** XML 开始标签里某个属性的值（报告是 surefire / node 写的 JUnit XML，属性都用双引号；不读源码，不用正则） */
function attr(tag, name) {
  const key = ` ${name}="`;
  const i = tag.indexOf(key);
  if (i < 0) return undefined;
  const j = tag.indexOf('"', i + key.length);
  return j < 0 ? undefined : unescapeXml(tag.slice(i + key.length, j));
}

/** 用例名里的 XML 转义还原成原字（中文用例名常带引号：&quot;已付款&quot; → "已付款"）；&amp; 放最后，免得 &amp;quot; 被还原两次 */
function unescapeXml(v) {
  return v.split('&quot;').join('"').split('&apos;').join("'").split('&lt;').join('<').split('&gt;').join('>').split('&amp;').join('&');
}

/**
 * 读报告目录里的用例（JUnit XML，surefire / vitest / node 都是这个格式）：
 * tests = 真跑了的（不算跳过的）、skipped = 跳过的、passed = 通过的用例名、failed = 红的用例名、setupFailed = 只是准备阶段红的（出错信息是 {@link SETUP_ERRORS}）。
 * 用例名 = 类名.方法名（没有类名就只有方法名）。
 */
export function readReports(dir) {
  const out = { tests: 0, skipped: 0, passed: [], failed: [], setupFailed: [], failedText: {} };
  if (!dir || !existsSync(dir)) return out;
  for (const f of readdirSync(dir)) {
    if (!f.endsWith('.xml')) continue;
    const xml = readFileSync(join(dir, f), 'utf8');
    for (const part of xml.split('<testcase').slice(1)) {
      if (part[0] !== ' ' && part[0] !== '>' && part[0] !== '/') continue; // <testcases> 之类不算
      const end = part.indexOf('>');
      const head = part.slice(0, end);
      const name = attr(head, 'name') ?? '?';
      const cls = attr(head, 'classname');
      const id = cls ? `${cls}.${name}` : name;
      const close = part.indexOf('</testcase>');
      const body = head.endsWith('/') ? '' : part.slice(end + 1, close < 0 ? undefined : close);
      if (body.includes('<skipped')) {
        out.skipped++;
        continue;
      }
      out.tests++;
      if (!body.includes('<failure') && !body.includes('<error')) {
        out.passed.push(id);
        continue;
      }
      if (SETUP_ERRORS.some((e) => body.includes(e))) out.setupFailed.push(id);
      else {
        out.failed.push(id);
        out.failedText[id] = (out.failedText[id] ?? '') + unescapeXml(body);
      }
    }
  }
  return out;
}

/** 跑一条命令：放进自己的进程组（detached），onChild 拿到进程组号；结束后把整组停干净再返回退出码 */
function runCmd(cmd, root, log, onGroup) {
  return new Promise((res) => {
    let child;
    try {
      child = spawn('bash', ['-c', cmd], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'], detached: true });
    } catch {
      return res(127);
    }
    onGroup(child.pid);
    child.stdout.on('data', (d) => log(d.toString()));
    child.stderr.on('data', (d) => log(d.toString()));
    child.on('error', () => res(127));
    child.on('close', (code, signal) => res(code ?? (signal ? 128 : 1)));
  });
}

/** {test} 换成 test（不用 replaceAll 的替换串，免得 $& 之类被当成特殊写法） */
const fill = (tpl, test) => tpl.split('{test}').join(test);

/**
 * 判一条变异：抓到 = 退出码非 0 且至少有一条"基线里通过、这次红了"的用例（不算准备阶段的红）；
 * 没抓到 = 退出 0、真跑到了用例、一条都没红；别的（0 条、全跳过、只有准备阶段红、命令起不来、退出非 0 但报告全过、退出 0 但报告有红）都是无效。
 * {@code expectClassFailure}（变异条里写的期望失败信息）：没有基线用例红、但有不在基线里的红（类级失败）且出错信息含这段文字、退出非 0 → 抓到。
 */
export function judge(exit, rep, baselinePassed, expectClassFailure) {
  const real = rep.failed.filter((id) => baselinePassed.has(id));
  if (rep.tests === 0) return { result: 'INVALID', why: rep.skipped > 0 ? '全部跳过' : '没跑到用例', real };
  if (exit !== 0 && real.length > 0) return { result: 'KILLED', why: '', real };
  if (exit !== 0 && expectClassFailure) {
    const hits = rep.failed.filter((id) => !baselinePassed.has(id) && (rep.failedText?.[id] ?? '').includes(expectClassFailure));
    if (hits.length > 0) return { result: 'KILLED', why: `类级失败，信息对得上：${expectClassFailure}`, real: hits };
  }
  if (exit === 0 && rep.failed.length === 0 && rep.setupFailed.length === 0) return { result: 'SURVIVED', why: '', real };
  if (rep.setupFailed.length > 0 && real.length === 0) return { result: 'INVALID', why: '只有准备阶段红（例如上下文起不来）', real };
  if (exit !== 0 && rep.failed.length === 0) return { result: 'INVALID', why: `退出码 ${exit} 但报告里没有红的用例（命令起不来 / 进程崩了 / 编译失败）`, real };
  return { result: 'INVALID', why: '红的用例基线里没有（类级失败或新冒出来的用例）', real };
}

/**
 * 跑整份清单。返回 [{ name, result: 'KILLED' | 'SURVIVED' | 'INVALID', why, exit, tests, failed }]。
 * 先跑基线（每个不同的 test 一遍，原代码上必须全绿），任何情况下返回前都已停掉测试命令的进程组、还原并删掉日志；被信号打断时还原后以 130 退出。
 */
export async function runSpec(spec, { root = process.cwd(), log = () => {}, installSignals = true, graceMs = 5000 } = {}) {
  root = resolve(root);
  if (readJournal(root)) throw new Error(`${JOURNAL} 还在：上一次变异没还原完（被 kill -9 或机器重启打断）。先跑 node scripts/mutate.mjs --restore`);
  validate(root, spec);
  const reportsDir = checkReportsDir(root, spec.reports === undefined ? DEFAULT_REPORTS : spec.reports);
  const cmdTpl = spec.cmd || DEFAULT_CMD;
  let pgid = null;
  let stopping = false;
  // 收到信号后主循环不再往下走（不开下一条变异），等信号处理停组、还原、退出
  const halt = () => new Promise(() => {});
  const onSignal = async (sig) => {
    if (stopping) return;
    stopping = true;
    await stopGroup(pgid, graceMs);
    const files = restoreFromJournal(root);
    process.stderr.write(`\n收到 ${sig}，测试命令已停，已还原：${files.join('、') || '（没有正在改的文件）'}\n`);
    process.exit(130);
  };
  const onExit = () => {
    // 兜底：异常退出时同步杀组、还原（exit 里不能等，SIGKILL 直接打掉）
    if (pgid && alive(-pgid)) try { process.kill(-pgid, 'SIGKILL'); } catch { /* 已经没了 */ }
    restoreFromJournal(root);
  };
  if (installSignals) {
    for (const s of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.on(s, onSignal);
    process.on('exit', onExit);
  }
  const run = async (test) => {
    rmSync(reportsDir, { recursive: true, force: true });
    if (stopping) await halt();
    const exit = await runCmd(fill(cmdTpl, test), root, log, (g) => {
      pgid = g;
      const j = readJournal(root);
      if (j) writeJournal(root, { ...j, pgid: g });
    });
    if (stopping) await halt();
    await stopGroup(pgid, graceMs); // bash 退了，孙进程（mvn 等）也要停干净再往下走
    pgid = null;
    return { exit, rep: readReports(reportsDir) };
  };
  // ⑧ 清测试库残留：每次跑测试之前、源码是原文时跑；失败就停（库里可能还有上一次写的数据，后面基线 / 变异的结果都不可信）
  const reset = async (when) => {
    if (!spec.reset) return;
    if (stopping) await halt();
    log(`\n=== 清理（reset）：${when}\n`);
    const exit = await runCmd(spec.reset, root, log, (g) => { pgid = g; });
    if (stopping) await halt();
    await stopGroup(pgid, graceMs);
    pgid = null;
    if (exit !== 0) {
      const e = new Error(`清理命令（reset）退出码 ${exit}（${when}）：测试库里可能还留着上一次写的数据，后面的结果不可信，停下。源码已还原`);
      e.results = results; // 已判好的（🟡3：先打出来再说停下的原因）
      throw e;
    }
  };
  const results = [];
  try {
    // 基线：原代码上每个不同的 test 跑一遍，必须全绿
    const baseline = new Map();
    for (const test of [...new Set(spec.mutations.map((m) => m.test))]) {
      await reset(`基线 ${test} 之前`);
      log(`\n=== 基线 ${test}\n`);
      const { exit, rep } = await run(test);
      const bad = exit !== 0 ? `退出码 ${exit}` : rep.tests === 0 ? '没跑到用例' : rep.failed.length + rep.setupFailed.length > 0 ? `有红的：${[...rep.failed, ...rep.setupFailed].join('、')}` : '';
      if (bad) throw new Error(`基线没通过（原代码上跑 ${test}：${bad}），一条变异都没做。先把环境和用例弄绿（数据库连得上？-Dtest 写对了？）`);
      baseline.set(test, new Set(rep.passed));
    }
    for (const m of spec.mutations) {
      if (stopping) await halt();
      await reset(`变异"${m.name}"之前`);
      const abs = resolve(root, m.file);
      const original = readFileSync(abs);
      writeJournal(root, { runner: process.pid, pgid: null, files: [{ file: m.file, original: original.toString('base64') }] });
      let exit;
      let rep = { tests: 0, skipped: 0, passed: [], failed: [], setupFailed: [], failedText: {} };
      try {
        writeFileSync(abs, original.toString('utf8').replace(m.from, () => m.to));
        log(`\n=== 变异 ${m.name}：${m.file}，跑 ${m.test}\n`);
        ({ exit, rep } = await run(m.test));
      } finally {
        await stopGroup(pgid, graceMs);
        restoreFile(root, m.file, original);
        sweepNewerClasses(root, m.file);
        rmSync(join(root, JOURNAL), { force: true });
      }
      const j = judge(exit, rep, baseline.get(m.test), m.expectClassFailure);
      results.push({ name: m.name, result: j.result, why: j.why, exit, tests: rep.tests, failed: j.real.length ? j.real : [...rep.failed, ...rep.setupFailed] });
    }
  } finally {
    if (installSignals) {
      for (const s of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.off(s, onSignal);
      process.off('exit', onExit);
    }
  }
  return results;
}

/** ⑧ 没写 reset 时打在结果后面的提醒；写了返回空串 */
export function resetHint(spec) {
  if (spec?.reset) return '';
  return '提醒：本工具只还原源码，不还原测试库。变异体写进测试库的数据（新行、新样本、改过的状态）还留着，会让之后原代码的用例误红；' +
    '跑完先清残留（或在清单里写 "reset": "<清库命令>"，每次跑测试之前自动清）。';
}

/** 每条变异一行；reset 中途失败时只打这些、不打最终结论 */
export function formatLines(results) {
  const word = { KILLED: '抓到', SURVIVED: '没抓到', INVALID: '无效' };
  return results.map((r) => `${word[r.result]}  ${r.name}  （${r.why ? r.why + '；' : ''}退出码 ${r.exit}，用例 ${r.tests} 条${r.failed.length ? '，红的：' + r.failed.join('、') : ''}）`);
}

export function format(results) {
  const lines = formatLines(results);
  const k = results.filter((r) => r.result === 'KILLED').length;
  lines.push(`共 ${results.length} 个变异：抓到 ${k}，没抓到 ${results.filter((r) => r.result === 'SURVIVED').length}，无效 ${results.filter((r) => r.result === 'INVALID').length}`);
  return lines.join('\n');
}

async function main(argv) {
  const root = process.cwd();
  if (argv[0] === '--restore') {
    const files = restoreFromJournal(root, { checkAlive: true });
    console.log(files.length ? `已还原并删掉对应 class：${files.join('、')}` : `没有 ${JOURNAL}，不用还原`);
    return 0;
  }
  if (!argv[0]) {
    console.error('用法：node scripts/mutate.mjs 变异清单.json  |  node scripts/mutate.mjs --restore');
    return 2;
  }
  const spec = JSON.parse(readFileSync(argv[0], 'utf8'));
  const logFile = argv[1] || join(root, 'mutate.log');
  mkdirSync(dirname(logFile), { recursive: true });
  writeFileSync(logFile, '');
  let results;
  try {
    results = await runSpec(spec, { root, log: (s) => writeFileSync(logFile, s, { flag: 'a' }) });
  } catch (e) {
    // 🟡3：reset 中途失败——先打已判好的结果（没有最终结论），再打停下的原因，退出码 2
    if (e.results) {
      console.log(e.results.length ? `已判好的 ${e.results.length} 条（没跑完，不出结论）：\n${formatLines(e.results).join('\n')}` : '已判好的：0 条（没跑完，不出结论）');
      console.log(`命令输出在 ${relative(root, logFile) || logFile}`);
    }
    throw e;
  }
  console.log(format(results));
  console.log(`命令输出在 ${relative(root, logFile) || logFile}`);
  const hint = resetHint(spec);
  if (hint) console.log(hint);
  // 有没抓到或无效的退出 1，全部抓到退出 0
  return results.every((r) => r.result === 'KILLED') ? 0 : 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).then((code) => process.exit(code), (e) => { console.error(e.message); process.exit(2); });
}

// 给测试用：文件时间
export const mtimeMs = (p) => statSync(p).mtimeMs;
