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
import { readFileSync, writeFileSync, existsSync, rmSync, readdirSync, statSync, utimesSync, mkdirSync } from 'node:fs';
import { join, dirname, basename, resolve, relative, sep } from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const JOURNAL = '.mutate-journal.json';
export const DEFAULT_REPORTS = 'crm-app/target/surefire-reports';
export const DEFAULT_CMD = 'mvn -B -ntp -q -f crm-app/pom.xml -Djacoco.skip=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest={test} test';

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
  const abs = resolve(root, file);
  writeFileSync(abs, original);
  const now = new Date();
  utimesSync(abs, now, now);
  const stale = classFilesOf(root, file);
  for (const c of stale) rmSync(c, { force: true });
  return stale.length;
}

function readJournal(root) {
  const p = join(root, JOURNAL);
  return existsSync(p) ? JSON.parse(readFileSync(p, 'utf8')) : null;
}

/** 按日志还原（--restore，以及信号处理里用）。返回还原的文件列表 */
export function restoreFromJournal(root) {
  const j = readJournal(root);
  if (!j) return [];
  const done = [];
  for (const e of j.files) {
    restoreFile(root, e.file, Buffer.from(e.original, 'base64'));
    done.push(e.file);
  }
  rmSync(join(root, JOURNAL), { force: true });
  return done;
}

/** 清单检查：每条都有 name / file / from / to / test，from 在文件里恰好一次。有问题抛错，什么都不改 */
export function validate(root, spec) {
  if (!spec || !Array.isArray(spec.mutations) || spec.mutations.length === 0) throw new Error('清单里没有 mutations');
  const problems = [];
  spec.mutations.forEach((m, i) => {
    const tag = `第 ${i + 1} 条（${m?.name ?? '没写 name'}）`;
    for (const k of ['name', 'file', 'from', 'to', 'test']) if (typeof m?.[k] !== 'string' || m[k] === '') problems.push(`${tag}：缺 ${k}`);
    if (typeof m?.file !== 'string' || typeof m?.from !== 'string') return;
    const abs = resolve(root, m.file);
    if (!existsSync(abs)) return problems.push(`${tag}：文件不存在 ${m.file}`);
    const n = readFileSync(abs, 'utf8').split(m.from).length - 1;
    if (n !== 1) problems.push(`${tag}：from 在 ${m.file} 里出现 ${n} 次（要恰好 1 次）`);
    if (m.from === m.to) problems.push(`${tag}：from 和 to 一样，不是变异`);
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

/** 数报告目录里的用例：总数、失败 / 出错的用例名 */
export function readReports(dir) {
  const out = { tests: 0, failed: [] };
  if (!dir || !existsSync(dir)) return out;
  for (const f of readdirSync(dir)) {
    if (!f.endsWith('.xml')) continue;
    const xml = readFileSync(join(dir, f), 'utf8');
    for (const part of xml.split('<testsuite').slice(1)) {
      if (part[0] !== ' ' && part[0] !== '>') continue; // <testsuites> 不算
      out.tests += Number(attr(part.slice(0, part.indexOf('>')), 'tests') ?? 0);
    }
    for (const part of xml.split('<testcase').slice(1)) {
      const end = part.indexOf('>');
      const head = part.slice(0, end);
      if (head.endsWith('/')) continue; // 自闭合：通过
      const body = part.slice(end + 1, part.indexOf('</testcase>') < 0 ? undefined : part.indexOf('</testcase>'));
      if (!body.includes('<failure') && !body.includes('<error')) continue;
      const name = attr(head, 'name') ?? '?';
      const cls = attr(head, 'classname');
      out.failed.push(cls ? `${cls}.${name}` : name);
    }
  }
  return out;
}

function runCmd(cmd, root, log, onChild) {
  return new Promise((res) => {
    const child = spawn('bash', ['-c', cmd], { cwd: root, stdio: ['ignore', 'pipe', 'pipe'] });
    onChild(child);
    child.stdout.on('data', (d) => log(d.toString()));
    child.stderr.on('data', (d) => log(d.toString()));
    child.on('error', () => res(127));
    child.on('close', (code, signal) => res(code ?? (signal ? 128 : 1)));
  });
}

/**
 * 跑整份清单。返回 [{ name, result: 'KILLED' | 'SURVIVED' | 'INVALID', exit, tests, failed }]。
 * 任何情况下返回前都已还原并删掉日志；被信号打断时还原后以 130 退出。
 */
export async function runSpec(spec, { root = process.cwd(), log = () => {}, installSignals = true } = {}) {
  root = resolve(root);
  if (readJournal(root)) throw new Error(`${JOURNAL} 还在：上一次变异没还原完（被 kill -9 或机器重启打断）。先跑 node scripts/mutate.mjs --restore`);
  validate(root, spec);
  const reports = spec.reports === undefined ? DEFAULT_REPORTS : spec.reports;
  const cmdTpl = spec.cmd || DEFAULT_CMD;
  let child = null;
  const onSignal = (sig) => {
    if (child && child.exitCode === null) child.kill('SIGTERM');
    const files = restoreFromJournal(root);
    process.stderr.write(`\n收到 ${sig}，已还原：${files.join('、') || '（没有正在改的文件）'}\n`);
    process.exit(130);
  };
  const onExit = () => restoreFromJournal(root); // 兜底：异常退出时同步还原
  if (installSignals) {
    for (const s of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.on(s, onSignal);
    process.on('exit', onExit);
  }
  const results = [];
  try {
    for (const m of spec.mutations) {
      const abs = resolve(root, m.file);
      const original = readFileSync(abs);
      writeFileSync(join(root, JOURNAL), JSON.stringify({ files: [{ file: m.file, original: original.toString('base64') }] }));
      let exit;
      let rep = { tests: 0, failed: [] };
      try {
        writeFileSync(abs, original.toString('utf8').replace(m.from, () => m.to));
        if (reports) rmSync(resolve(root, reports), { recursive: true, force: true });
        log(`\n=== 变异 ${m.name}：${m.file}，跑 ${m.test}\n`);
        exit = await runCmd(cmdTpl.replaceAll('{test}', m.test), root, log, (c) => { child = c; });
        child = null;
        if (reports) rep = readReports(resolve(root, reports));
      } finally {
        restoreFile(root, m.file, original);
        rmSync(join(root, JOURNAL), { force: true });
      }
      const counted = reports ? rep.tests > 0 : true;
      const result = !counted ? 'INVALID' : exit === 0 ? 'SURVIVED' : 'KILLED';
      results.push({ name: m.name, result, exit, tests: rep.tests, failed: rep.failed });
    }
  } finally {
    if (installSignals) {
      for (const s of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.off(s, onSignal);
      process.off('exit', onExit);
    }
  }
  return results;
}

export function format(results) {
  const word = { KILLED: '抓到', SURVIVED: '没抓到', INVALID: '无效（没跑到用例）' };
  const lines = results.map((r) => `${word[r.result]}  ${r.name}  （退出码 ${r.exit}，用例 ${r.tests} 条${r.failed.length ? '，红的：' + r.failed.join('、') : ''}）`);
  const k = results.filter((r) => r.result === 'KILLED').length;
  lines.push(`共 ${results.length} 个变异：抓到 ${k}，没抓到 ${results.filter((r) => r.result === 'SURVIVED').length}，无效 ${results.filter((r) => r.result === 'INVALID').length}`);
  return lines.join('\n');
}

async function main(argv) {
  const root = process.cwd();
  if (argv[0] === '--restore') {
    const files = restoreFromJournal(root);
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
  const results = await runSpec(spec, { root, log: (s) => writeFileSync(logFile, s, { flag: 'a' }) });
  console.log(format(results));
  console.log(`命令输出在 ${relative(root, logFile) || logFile}`);
  // 有没抓到或无效的退出 1，全部抓到退出 0
  return results.every((r) => r.result === 'KILLED') ? 0 : 1;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).then((code) => process.exit(code), (e) => { console.error(e.message); process.exit(2); });
}

// 给测试用：文件时间
export const mtimeMs = (p) => statSync(p).mtimeMs;
