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
//   --with-npm：也跑 npm ci / npm audit（要联网，默认跳过：本机 scripts/node_modules 已装好时不用重装）
//   --list：只列要跑的步骤，不跑
// 先在本机准备好：git fetch origin <base>；scripts/node_modules 装好（npm ci --prefix scripts --ignore-scripts）。
// 退出码：全部通过 0；有步骤失败 1（失败的照样跑完后面的，最后列出）；参数错 2。
import { readFileSync, existsSync } from 'node:fs';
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
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--base' && argv[i + 1]) base = argv[++i];
    else if (a === '--with-npm') withNpm = true;
    else if (a === '--list') list = true;
    else if (a === '--sync-vitest') sync = true;
    else if (a === '--merge' && argv[i + 1]) merge = argv[++i];
    else if (a === '--body' && argv[i + 1]) body = readFileSync(argv[++i], 'utf8');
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
  if (list) return 0;
  if (failed.length) {
    console.log(`\n${failed.length} 步没过：\n${failed.map((n) => `  - ${n}`).join('\n')}`);
    return 1;
  }
  console.log('\nbasic 全部通过（uses: 步骤和 gitleaks 以 CI 为准）');
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exit(main(process.argv.slice(2)));
