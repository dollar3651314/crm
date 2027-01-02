#!/usr/bin/env node
// 推 PR 前在本机把 CI basic job 的每一步跑一遍（crm-scope-fix#2；问题索引《CI与测试设施》"本机只跑了 node 检查、漏了 scripts/*.test.mjs"第 2 次的落实）。
// 步骤不在这里另抄：直接读 .github/workflows/ci.yml 的 jobs.basic.steps，按顺序跑每个 run:（bash -e），uses: 的步骤（检出、装 node、上传报告、gitleaks）跳过并列出。
// 环境变量和 CI 一样给：BASE_REF（默认 staging）、HEAD_REF（默认当前分支）、PR_BODY（默认空）。
// 用法：node scripts/pre-push-basic.mjs [--base staging] [--with-npm] [--list] [--body <PR 正文文件>]
//       node scripts/pre-push-basic.mjs --sync-vitest [--base staging] [--merge <同步合并提交>]
//   --sync-vitest（crm-tools#1；问题索引 CI与测试设施 #264 / #268 那一行第 3 次：同步 staging 后前端用例没跟上，#264、#268、#332 都是 CI 才拦住）：
//     只跑这一项、不跑 basic。找最近一次"把 <base> 合进来"的合并提交（或 --merge 指定），算出本分支这边和 <base> 那边从分叉点起各改了哪些文件，
//     <base> 那边碰过某个前端（web/admin、web/portal，或 web/ 根目录两个前端共用的文件）时，本分支改过的这个前端的文件全部用 `vitest related --run` 跑依赖它们的用例
//     （#264：staging 改了文案、本 PR 新写的断言还是旧字；#352 审查 🟢1：本分支改页面、staging 改它用的 api/client.ts）；
//     两边都碰过 src/ 以外的文件（package.json、vite.config.ts…）或 src/setupTests、本分支改了 web/ 根目录的共用文件（sysText.json、names.json，#352 审查 🟡1）时整套跑。
//     另一边没碰本分支改过的前端 → 打印"跳过"、退出码 0；--base、--merge 写错 → 参数错、退出码 2。要先装好 web/<app>/node_modules（npm ci --prefix web/<app>）。
//   --body：PR 正文（Markdown 文件）当 PR_BODY 给读正文的检查（check-shrink-only、check-revert-proof）；不给时用环境变量 PR_BODY，再没有就是空
//   arch 包（crm-tools#4；问题索引 CI与测试设施"改了 crm-app/src/main 没跑整个 app.crm.arch 包、CI 才红"第 4 次，做法已升还犯 → C165 ③ 机器检查）：
//     basic 跑完后，本分支（和 origin/<base> 的分叉点比，含没提交的改动、没跟踪的新文件）碰过 arch 包读的文件（ARCH_INPUTS：crm-app/ 整个模块、
//     网关源码、后台前端的登记 JSON 和 i18n、两个排版 e2e；#358 审查 🟢2）就跑；算不出改了哪些文件也判失败（🟢4）
//     `mvn -B -ntp -f crm-app/pom.xml test -Dtest=app.crm.arch.*Test -Dsurefire.failIfNoSpecifiedTests=true -Djacoco.skip=true`，
//     以结果为准（#358 审查 🟡1）：arch 目录下每个 *Test.java 在输出里都要有"Tests run: N>0, Failures: 0, Errors: 0 … in app.crm.arch.类名"，
//     mvn 自己打的行（[ERROR] / [INFO] 开头）里有 <<< FAILURE! / <<< ERROR! / There are test failures / BUILD FAILURE 就判没过（failure.ignore 一类参数让 mvn 退出 0 时也拦得住；
//     被测代码打出来、不以这两个开头的行不算，#358 审查 crm-review#96 🟢1）。
//     跑不了（没有 mvn / java、连不上库）或没过 → 打印"未跑 arch 包"/"arch 包没过"，退出码 1。
//     确实不能跑时显式加 --skip-arch "<原因>"：打印"未跑 arch 包（--skip-arch：原因）"，不算失败；原因不能空（空 = 参数错、退出码 2）。
//     库的连接照 crm-app 测试配置读环境变量 CRM_DB_URL（没设用 127.0.0.1:3306）；额外的 mvn 参数放环境变量 PRE_PUSH_MVN_ARGS（空格分隔，如 -o -DargLine=…），
//     不许改测试范围（-Dtest、-DskipTests、-Dmaven.test.skip、-Dmaven.main.skip、-Dsurefire.failIfNoSpecifiedTests、-Dmaven.test.failure.ignore 等，
//     -D 后带空格、--define 写法一样认，单独一个 -D / --define 也拒；MAVEN_ARGS、MAVEN_OPTS、JAVA_TOOL_OPTIONS 里也查；写了 = 参数错）。名单只是第一道，列不全的由上面的结果判定兜住。
//   --with-npm：也跑 npm ci / npm audit（要联网，默认跳过：本机 scripts/node_modules 已装好时不用重装）
//   --list：只列要跑的步骤，不跑
// 先在本机准备好：git fetch origin <base>；scripts/node_modules 装好（npm ci --prefix scripts --ignore-scripts）。
// 退出码：全部通过 0；有步骤失败 1（失败的照样跑完后面的，最后列出；arch 包没跑 / 没过也算失败）；参数错 2。
import { readFileSync, existsSync, readdirSync } from 'node:fs';
import { join } from 'node:path';
import { spawnSync, execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import YAML from 'yaml';

/** ci.yml 文本 → basic job 的步骤：{ name, run }（run 为 null 是 uses: 步骤）；读不出 basic 抛错 */
export function basicSteps(ciText) {
  const doc = YAML.parse(ciText);
  const steps = doc?.jobs?.basic?.steps;
  if (!Array.isArray(steps)) throw new Error('ci.yml 里找不到 jobs.basic.steps');
  return steps.map((s, i) => ({ name: String(s?.name ?? s?.uses ?? `第 ${i + 1} 步`), run: typeof s?.run === 'string' ? s.run : null }));
}

/** 这一步要不要跑：uses: 不跑；npm ci / npm audit 只有 --with-npm 才跑 */
export function shouldRun(step, withNpm) {
  if (step.run == null) return false;
  const npm = step.run.split('\n').some((l) => ['npm ci ', 'npm audit '].some((p) => `${l.trim()} `.startsWith(p)));
  if (!withNpm && npm) return false;
  return true;
}

export const FRONT_APPS = ['admin', 'portal'];
const JS_EXT = ['js', 'jsx', 'ts', 'tsx', 'mjs', 'cjs', 'mts', 'cts'];
/** 文件名（不含目录）按点拆开：最后一段是 JS / TS 扩展名 */
const nameParts = (p) => p.slice(p.lastIndexOf('/') + 1).split('.');
const isSetupTests = (p) => {
  const a = nameParts(p);
  return a.length === 2 && a[0] === 'setupTests' && JS_EXT.includes(a[1]);
};

/**
 * 同步后要跑哪些前端用例（crm-tools#1）。ours / theirs：本分支 / base 从分叉点起改过的文件（仓库相对路径）；exists(p)：文件在当前工作区还在不在。
 * 返回 { 应用名: { full: true, why: [...] } | { full: false, files: [应用内相对路径], both: [...] } }；没有的应用 = 跳过。
 */
export function planSyncVitest(ours, theirs, exists = () => true) {
  const plan = {};
  const notDeps = (p) => !p.split('/').includes('node_modules');
  // web/ 根目录下两个前端共用的文件（sysText.json、names.json 等，#352 审查 crm-review#85 🟡1）：改了算两个前端都改了
  const isShared = (p) => p.startsWith('web/') && !FRONT_APPS.some((a) => p.startsWith(`web/${a}/`)) && notDeps(p);
  const sharedMine = [...new Set(ours.filter(isShared))];
  const sharedOther = new Set(theirs.filter(isShared));
  for (const app of FRONT_APPS) {
    const pre = `web/${app}/`;
    const inApp = (p) => p.startsWith(pre) && notDeps(p);
    const mine = [...new Set(ours.filter(inApp))];
    const other = new Set(theirs.filter(inApp));
    const otherTouched = other.size > 0 || sharedOther.size > 0;
    if (!otherTouched || (!mine.length && !sharedMine.length)) continue;
    const both = mine.filter((p) => other.has(p)).sort();
    // 整套：两边都碰过 src 外的文件 / setupTests；本分支改了共用文件（另一边碰过这个前端）；两边都改了同一个共用文件
    const why = [
      ...both.filter((p) => !p.startsWith(`${pre}src/`) || isSetupTests(p)),
      ...sharedMine,
    ].sort();
    if (why.length) {
      plan[app] = { full: true, why };
      continue;
    }
    // 另一边碰过这个前端：本分支改过的所有前端文件都跑 related（#352 审查 🟢1：本分支改页面、staging 改它用的 api/client.ts 也能跑到）
    const files = mine.filter(exists).map((p) => p.slice(pre.length)).sort();
    if (files.length) plan[app] = { full: false, files, both };
  }
  return plan;
}

// ------------------------------------------------------------------ arch 包（crm-tools#4）

export const ARCH_DIR = 'crm-app/src/test/java/app/crm/arch/';
/**
 * arch 包读的东西（#358 审查 crm-review#95 🟢2：只改 arch 测试、基线文件、pom.xml 也要跑）：照 arch 测试里 Path.of(…) 读的路径列——
 * crm-app 整个模块（src/main、src/test 里的 arch 测试和它扫的别的测试、src/test/resources 的登记表和基线、pom.xml）、
 * 网关源码、后台前端的接口 / 审计 / 查询参数登记和 i18n、两个排版 e2e。以 / 结尾的是目录前缀，其余是整个文件名
 */
export const ARCH_INPUTS = ['crm-app/', 'mt-gateway/src/main/java/', 'web/admin/src/config/', 'web/admin/src/i18n/',
  'e2e/tests/notices-layout.spec.ts', 'e2e/tests/datalist-layout.spec.ts'];
/** 碰过 arch 包读的东西：路径先统一成 /、去掉开头的 ./（git 给的是仓库相对路径，防手工传入的写法绕过）。不用正则（check-checks HAND_SCAN） */
export function touchesArch(files) {
  return files.some((f) => {
    let p = f.split('\\').join('/');
    while (p.startsWith('./')) p = p.slice(2);
    return ARCH_INPUTS.some((x) => (x.endsWith('/') ? p.startsWith(x) : p === x));
  });
}

/** 按空白（空格、制表、换行）切开，去掉空的 */
function words(text) {
  return (text ?? '').split('\t').join(' ').split('\n').join(' ').split('\r').join(' ').split(' ').filter(Boolean);
}

/**
 * 不许出现在 PRE_PUSH_MVN_ARGS（以及 MAVEN_ARGS、MAVEN_OPTS、JAVA_TOOL_OPTIONS）里的参数（会改测试范围、跳过编译、让失败不算失败）：按等号前的名字比，大小写照 Maven 原样。
 * 这只是第一道：名单列不全（#358 审查 crm-review#95 🟡1），最后以结果为准（archProblems：每个类 Failures / Errors 为 0、没有失败标记）
 */
export const FORBIDDEN_MVN = ['-Dtest', '-DskipTests', '-Dmaven.test.skip', '-Dsurefire.failIfNoSpecifiedTests', '-Dtest.failure.ignore',
  '-Dmaven.test.failure.ignore', '-Dsurefire.skip', '-Dskip', '-Dit.test', '-Dmaven.main.skip', '-fae', '-fn', '--fail-never', '--fail-at-end',
  // #358 审查 crm-review#96 🟢2：失败不算失败、失败几次后跳过其余、按 JUnit 标签筛、按文件列出要跑 / 不跑的类
  '-DtestFailureIgnore', '-Dsurefire.skipAfterFailureCount', '-Dgroups', '-DexcludedGroups', '-Dsurefire.excludesFile', '-Dsurefire.includesFile',
  // 单独一个 -D / --define（后面没东西），看不出定义了什么，一样拒
  '-D', '--define'];
/** -D 后面带空格（-D x=1）、长写法（--define x=1、--define=x=1）都并成 -Dx=1 再比（#358 审查 crm-review#95 🟡1） */
export function normalizeDefines(args) {
  const out = [];
  for (let i = 0; i < args.length; i++) {
    const a = args[i];
    if ((a === '-D' || a === '--define') && i + 1 < args.length) out.push(`-D${args[++i]}`);
    else if (a.startsWith('--define=')) out.push(`-D${a.slice('--define='.length)}`);
    else out.push(a);
  }
  return out;
}
const forbidden = (text) => normalizeDefines(words(text))
  .filter((a) => FORBIDDEN_MVN.some((f) => a === f || a.startsWith(`${f}=`) || (f.startsWith('-D') && a.startsWith(`${f}.`))));
/** 额外 mvn 参数 → { args } 或 { error }（写了改测试范围的参数）；env 给了就连 MAVEN_ARGS、MAVEN_OPTS、JAVA_TOOL_OPTIONS 一起查（Maven / JVM 自己会读） */
export function extraMvnArgs(text, env = {}) {
  const bad = [];
  // JAVA_TOOL_OPTIONS：JVM 启动时自己读，里面的 -Dxxx 一样进系统属性（#358 审查 crm-review#96 🟢2）
  for (const [name, v] of [['PRE_PUSH_MVN_ARGS', text], ['MAVEN_ARGS', env.MAVEN_ARGS], ['MAVEN_OPTS', env.MAVEN_OPTS], ['JAVA_TOOL_OPTIONS', env.JAVA_TOOL_OPTIONS]]) {
    const b = forbidden(v);
    if (b.length) bad.push(`${name}：${b.join(' ')}`);
  }
  if (bad.length) return { error: `不许改测试范围（${bad.join('；')}）` };
  return { args: words(text) };
}

export const ARCH_MVN = ['-B', '-ntp', '-f', 'crm-app/pom.xml', 'test', '-Dtest=app.crm.arch.*Test', '-Dsurefire.failIfNoSpecifiedTests=true', '-Djacoco.skip=true'];

const ARCH_TAIL = ' in app.crm.arch.';

/** 一行里 "名字: N" 的 N 和它后面那个字符（没有返回 null）；按字符认，不用正则 */
function numberAfter(line, label) {
  const at = line.indexOf(label);
  if (at < 0) return null;
  let i = at + label.length;
  let n = '';
  while (i < line.length && line[i] >= '0' && line[i] <= '9') n += line[i++];
  return n ? { n: Number(n), next: line[i] } : null;
}
const countAfter = (line, label) => numberAfter(line, label)?.n ?? null;

/**
 * mvn 输出里每个 arch 类的结果行（一行里有 "Tests run: N,"、以 " in app.crm.arch.类名" 结尾）→ Map(类名 → { run, failures, errors })；
 * 按行、按字符认，不用正则（check-checks HAND_SCAN）。类名取最后一个" in app.crm.arch."到行尾的整段，调用方按类名精确比，
 * 后面多带字的、顺序颠倒的自然对不上。同一个类出现多行时取最差的（防后一行盖掉前一行的失败）
 */
export function archResults(output) {
  const out = new Map();
  for (const raw of output.split('\n')) {
    const line = raw.trimEnd();
    const tail = line.lastIndexOf(ARCH_TAIL);
    const tr = numberAfter(line, 'Tests run: ');
    if (tr == null || tr.next !== ',' || tail < 0) continue;
    const run = tr.n;
    const name = line.slice(tail + ARCH_TAIL.length);
    const r = { run, failures: countAfter(line, 'Failures: ') ?? -1, errors: countAfter(line, 'Errors: ') ?? -1 };
    const old = out.get(name);
    out.set(name, old ? { run: Math.min(old.run, r.run), failures: Math.max(old.failures, r.failures), errors: Math.max(old.errors, r.errors) } : r);
  }
  return out;
}

/** mvn 输出里真跑过的 arch 类（Tests run 大于 0） */
export function archClassesRan(output) {
  return new Set([...archResults(output)].filter(([, r]) => r.run > 0).map(([c]) => c));
}

/** 输出里出现就判没过的字样（failure.ignore 一类参数让 mvn 退出 0、BUILD SUCCESS 时也会打出来；#358 审查 crm-review#95 🟡1） */
export const FAILURE_MARKS = ['<<< FAILURE!', '<<< ERROR!', 'There are test failures', 'BUILD FAILURE'];
/**
 * mvn 自己打的行：以 `[ERROR] ` 或 `[INFO] ` 开头（-B 批处理模式没有颜色码）。失败标记只在这些行里认——
 * 被测代码打到输出里的一行（比如某个用例的日志、断言消息里正好带 BUILD FAILURE）不算（#358 审查 crm-review#96 🟢1）。
 */
export function mvnLines(output) {
  return output.split('\n').filter((l) => l.startsWith('[ERROR] ') || l.startsWith('[INFO] '));
}

/**
 * 以结果为准判 arch 包（不只靠 mvn 退出码和参数禁用名单）：返回问题列表，空 = 通过。
 * 要跑的类都要有结果行且 Tests run > 0、Failures: 0、Errors: 0（认不出数 = 不算 0）；输出里不能有 FAILURE_MARKS
 */
export function archProblems(expected, output) {
  const res = archResults(output);
  const problems = [];
  const missing = expected.filter((c) => !(res.get(c)?.run > 0)).sort();
  if (missing.length) problems.push(`输出里没有这些类：${missing.join('、')}`);
  const bad = expected.filter((c) => res.get(c)?.run > 0 && (res.get(c).failures !== 0 || res.get(c).errors !== 0)).sort();
  if (bad.length) problems.push(`这些类有失败 / 出错：${bad.join('、')}`);
  const marks = FAILURE_MARKS.filter((m) => mvnLines(output).some((l) => l.includes(m)));
  if (marks.length) problems.push(`输出里有失败标记：${marks.join('、')}`);
  return problems;
}

/** 要跑的类（arch 目录下每个 *Test.java 的类名）里输出没有的 */
export function archMissing(expected, output) {
  const ran = archClassesRan(output);
  return expected.filter((c) => !ran.has(c)).sort();
}

/** 库的 host:port：照 application-test.yml 的默认值，CRM_DB_URL 没设用 127.0.0.1:3306 */
export function dbHostPort(url) {
  const u = url || 'jdbc:mysql://127.0.0.1:3306/crm_test';
  const head = 'jdbc:mysql://';
  if (!u.startsWith(head)) return null;
  let rest = u.slice(head.length);
  for (const stop of ['/', '?']) if (rest.includes(stop)) rest = rest.slice(0, rest.indexOf(stop));
  const [host, port, ...more] = rest.split(':');
  if (!host || more.length) return null;
  if (port === undefined) return { host, port: 3306 };
  if (!port || ![...port].every((c) => c >= '0' && c <= '9')) return null;
  return { host, port: Number(port) };
}

/**
 * 决定 arch 包这一步（纯函数，测试用）：touched 碰没碰 main；skip 是 --skip-arch 的原因（null = 没加）；
 * ready = { mvn: bool, db: bool, dbWhere }。返回 { action: 'none' | 'skip' | 'cannot' | 'run', text }
 */
export function archDecision({ touched, skip, ready }) {
  if (!touched) return { action: 'none', text: '跳过  arch 包（本分支没碰 arch 包读的文件（crm-app/ 等））' };
  if (skip != null) return { action: 'skip', text: `未跑 arch 包（--skip-arch：${skip}）——推上去前在 PR 正文写明，CI backend 会跑` };
  const why = [];
  if (!ready.mvn) why.push('找不到 mvn 或 java（mvn -v 失败）');
  if (!ready.db) why.push(`连不上库 ${ready.dbWhere}（CRM_DB_URL）`);
  if (why.length) return { action: 'cannot', text: `未跑 arch 包：${why.join('；')}。要么准备好再跑，要么加 --skip-arch "<原因>"` };
  return { action: 'run', text: '要跑  arch 包（本分支碰了 arch 包读的文件（crm-app/ 等））' };
}

/** 本分支从分叉点起改过的文件（含没提交的、没跟踪的新文件；改名两边都算） */
export function changedFiles(cwd, base, env = process.env) {
  const git = (args) => spawnSync('git', args, { cwd, env, encoding: 'utf8' });
  const ref = git(['rev-parse', '--verify', '-q', `origin/${base}^{commit}`]).status === 0 ? `origin/${base}` : base;
  const mb = git(['merge-base', 'HEAD', ref]);
  if (mb.status !== 0) return null;
  const d = git(['diff', '--name-only', '--no-renames', mb.stdout.trim()]);
  const u = git(['ls-files', '--others', '--exclude-standard']);
  if (d.status !== 0 || u.status !== 0) return null; // 算不出就判失败，不当"没碰"（#358 审查 crm-review#95 🟢4）
  return [...new Set([...d.stdout.split('\n'), ...u.stdout.split('\n')].filter(Boolean))];
}

/** 连得上 host:port 吗（2 秒超时；另起一个 node 进程做，保持同步） */
function canConnect({ host, port }) {
  const js = `const s=require('net').connect(${port},${JSON.stringify(host)});s.setTimeout(2000);s.on('connect',()=>process.exit(0));s.on('timeout',()=>process.exit(1));s.on('error',()=>process.exit(1));`;
  return spawnSync(process.execPath, ['-e', js], { encoding: 'utf8' }).status === 0;
}

/** arch 包这一步：返回 'ok' | 'fail' | 'skip' | 'none'；参数错抛 Error */
export function runArch({ cwd, base, skip, list = false, log = console.log, env = process.env }) {
  const files = changedFiles(cwd, base, env);
  if (files == null) {
    log(`未跑 arch 包：算不出本分支改了哪些文件（找不到 origin/${base} 的分叉点，先 git fetch origin ${base}）`);
    return 'fail';
  }
  const extra = extraMvnArgs(env.PRE_PUSH_MVN_ARGS, env);
  if (extra.error) throw new Error(extra.error);
  const touched = touchesArch(files);
  if (list) {
    log(touched ? (skip != null ? `跳过  arch 包（--skip-arch：${skip}）` : '要跑  arch 包（本分支碰了 arch 包读的文件（crm-app/ 等））') : '跳过  arch 包（本分支没碰 arch 包读的文件（crm-app/ 等））');
    return 'none';
  }
  const hp = dbHostPort(env.CRM_DB_URL);
  const ready = touched && skip == null
    ? { mvn: spawnSync('mvn', ['-v'], { cwd, env, encoding: 'utf8' }).status === 0, db: hp != null && canConnect(hp), dbWhere: hp ? `${hp.host}:${hp.port}` : env.CRM_DB_URL }
    : { mvn: true, db: true, dbWhere: '' };
  const d = archDecision({ touched, skip, ready });
  log(d.text);
  if (d.action === 'none') return 'none';
  if (d.action === 'skip') return 'skip';
  if (d.action === 'cannot') return 'fail';
  const r = spawnSync('mvn', [...ARCH_MVN, ...extra.args], { cwd, env, encoding: 'utf8', maxBuffer: 256 * 1024 * 1024 });
  const output = `${r.stdout ?? ''}${r.stderr ?? ''}`;
  const expected = readdirSync(join(cwd, ARCH_DIR)).filter((f) => f.endsWith('Test.java')).map((f) => f.slice(0, -'.java'.length));
  const problems = archProblems(expected, output);
  if (r.status === 0 && !problems.length) {
    log(`通过  arch 包（${expected.length} 个类都跑了，Failures / Errors 都是 0）`);
    return 'ok';
  }
  log(`arch 包没过（mvn 退出码 ${r.status}${problems.length ? `；${problems.join('；')}` : ''}）`);
  log(output.trim().split('\n').filter((l) => l.includes('Tests run:') || l.includes('FAIL') || l.includes('ERROR]')).slice(-30).map((l) => `      ${l}`).join('\n'));
  return 'fail';
}

/** run(args) → { status, stdout }（git）。找最近一次把 baseRef 合进来的合并提交：第一父链上、第二个父提交在 baseRef 里的合并；没有返回 null */
export function findSyncMerge(run, baseRef, merge) {
  const parentsOf = (c) => run(['rev-list', '--parents', '-n', '1', c]).stdout.trim().split(' ').filter(Boolean).slice(1);
  const cands = merge ? [merge] : run(['rev-list', '--first-parent', '--merges', 'HEAD', `^${baseRef}`]).stdout.split('\n').filter(Boolean);
  for (const m of cands) {
    const p = parentsOf(m);
    if (p.length !== 2) continue;
    if (merge || run(['merge-base', '--is-ancestor', p[1], baseRef]).status === 0) return { merge: m, ours: p[0], theirs: p[1] };
  }
  return null;
}

/** --sync-vitest 的主体：返回退出码。cwd 仓库根；log 打印 */
export function syncVitest({ cwd, base = 'staging', merge = null, log = console.log }) {
  const run = (args) => {
    const r = spawnSync('git', args, { cwd, encoding: 'utf8' });
    return { status: r.status, stdout: r.stdout ?? '' };
  };
  const isCommit = (r) => run(['rev-parse', '--verify', '-q', `${r}^{commit}`]).status === 0;
  const baseRef = isCommit(`origin/${base}`) ? `origin/${base}` : isCommit(base) ? base : null;
  // #352 审查 🟢2、🟢3：--base / --merge 写错报参数错（退出 2），不当成"跳过"
  if (!baseRef) {
    log(`参数错：找不到 origin/${base} 也找不到 ${base}（--base 写错了？先 git fetch origin ${base}）`);
    return 2;
  }
  if (merge && !isCommit(merge)) {
    log(`参数错：--merge ${merge} 不是这个仓库里的提交`);
    return 2;
  }
  const m = findSyncMerge(run, baseRef, merge);
  if (!m) {
    log(`跳过：当前分支上找不到把 ${baseRef} 合进来的合并提交（还没同步过，或用了 rebase；要指定就加 --merge <提交>）`);
    return 0;
  }
  const mb = run(['merge-base', m.ours, m.theirs]).stdout.trim();
  const names = (a, b) => run(['diff', '--name-only', a, b]).stdout.split('\n').filter(Boolean);
  const ours = [...names(mb, m.ours), ...names(m.merge, 'HEAD')];
  const theirs = names(mb, m.theirs);
  const plan = planSyncVitest(ours, theirs, (p) => existsSync(join(cwd, p)));
  log(`同步合并 ${m.merge.slice(0, 8)}（本分支 ${m.ours.slice(0, 8)} + ${baseRef} ${m.theirs.slice(0, 8)}，分叉点 ${mb.slice(0, 8)}）`);
  const apps = Object.keys(plan);
  if (!apps.length) {
    log('跳过：两边没有都碰过同一个前端（web/admin、web/portal），不用跑 vitest');
    return 0;
  }
  let bad = 0;
  for (const app of apps) {
    const dir = join(cwd, 'web', app);
    const bin = join(dir, 'node_modules', '.bin', 'vitest');
    const p = plan[app];
    if (!existsSync(bin)) {
      log(`失败  web/${app}：没装依赖，先跑 npm ci --prefix web/${app}`);
      bad++;
      continue;
    }
    const args = p.full ? ['run'] : ['related', '--run', '--passWithNoTests', ...p.files];
    log(p.full ? `web/${app}：${p.why.join('、')} 要整套跑` : `web/${app}：两边都碰过 ${p.both.length ? p.both.join('、') : '（无）'}；本分支改过的前端文件 vitest related ${p.files.join(' ')}`);
    const r = spawnSync(bin, args, { cwd: dir, stdio: 'inherit' });
    if (r.status === 0) log(`通过  web/${app}`);
    else {
      log(`失败  web/${app}（退出码 ${r.status}）`);
      bad++;
    }
  }
  return bad ? 1 : 0;
}

function main(argv) {
  let base = 'staging';
  let withNpm = false;
  let list = false;
  let body = process.env.PR_BODY ?? '';
  let sync = false;
  let merge = null;
  let skipArch = null;
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--base' && argv[i + 1]) base = argv[++i];
    else if (a === '--with-npm') withNpm = true;
    else if (a === '--list') list = true;
    else if (a === '--sync-vitest') sync = true;
    else if (a === '--merge' && argv[i + 1]) merge = argv[++i];
    else if (a === '--body' && argv[i + 1]) body = readFileSync(argv[++i], 'utf8');
    else if (a === '--skip-arch') {
      const why = (argv[i + 1] ?? '').trim();
      if (!why || why.startsWith('--')) {
        console.error('--skip-arch 要写原因：--skip-arch "<为什么本机跑不了 arch 包>"');
        return 2;
      }
      skipArch = why;
      i++;
    }
    else {
      console.error(`不认识的参数 ${a}（用法见文件开头）`);
      return 2;
    }
  }
  const root = fileURLToPath(new URL('..', import.meta.url));
  if (sync) return syncVitest({ cwd: root, base, merge });
  const steps = basicSteps(readFileSync(`${root}.github/workflows/ci.yml`, 'utf8'));
  let head = '';
  try {
    head = execFileSync('git', ['rev-parse', '--abbrev-ref', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim();
  } catch {
    head = '';
  }
  const env = { ...process.env, BASE_REF: base, HEAD_REF: process.env.HEAD_REF ?? head, PR_BODY: body };
  const failed = [];
  for (const s of steps) {
    if (!shouldRun(s, withNpm)) {
      console.log(`跳过  ${s.name}`);
      continue;
    }
    if (list) {
      console.log(`要跑  ${s.name}`);
      continue;
    }
    const r = spawnSync('bash', ['-e', '-c', s.run], { cwd: root, env, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
    if (r.status === 0) {
      console.log(`通过  ${s.name}`);
    } else {
      failed.push(s.name);
      console.log(`失败  ${s.name}（退出码 ${r.status}）`);
      const out = `${r.stdout ?? ''}${r.stderr ?? ''}`.trim().split('\n');
      console.log(out.slice(-30).map((l) => `      ${l}`).join('\n'));
    }
  }
  let arch;
  try {
    arch = runArch({ cwd: root, base, skip: skipArch, list });
  } catch (e) {
    console.error(`参数错：${e.message}`);
    return 2;
  }
  return finish({ failed, arch, list });
}

export const ARCH_FAILED = 'arch 包（改了 arch 包读的文件要本机整包跑 app.crm.arch，crm-tools#4）';
/** 收尾：basic 没过的步骤 + arch 包这一步（'ok' | 'fail' | 'skip' | 'none'）→ 退出码；arch 没跑 / 没过也算一步没过 */
export function finish({ failed, arch, list = false, log = console.log }) {
  const all = arch === 'fail' ? [...failed, ARCH_FAILED] : failed;
  if (list) return 0;
  if (all.length) {
    log(`\n${all.length} 步没过：\n${all.map((n) => `  - ${n}`).join('\n')}`);
    return 1;
  }
  log(`\nbasic 全部通过（uses: 步骤和 gitleaks 以 CI 为准）${arch === 'ok' ? '；arch 包通过' : arch === 'skip' ? '；arch 包未跑（--skip-arch）' : ''}`);
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
