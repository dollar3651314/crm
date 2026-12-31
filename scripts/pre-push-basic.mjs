#!/usr/bin/env node
// 推 PR 前在本机把 CI basic job 的每一步跑一遍（crm-scope-fix#2；问题索引《CI与测试设施》"本机只跑了 node 检查、漏了 scripts/*.test.mjs"第 2 次的落实）。
// 步骤不在这里另抄：直接读 .github/workflows/ci.yml 的 jobs.basic.steps，按顺序跑每个 run:（bash -e），uses: 的步骤（检出、装 node、上传报告、gitleaks）跳过并列出。
// 环境变量和 CI 一样给：BASE_REF（默认 staging）、HEAD_REF（默认当前分支）、PR_BODY（默认空）。
// 用法：node scripts/pre-push-basic.mjs [--base staging] [--with-npm] [--list] [--body <PR 正文文件>]
//   --body：PR 正文（Markdown 文件）当 PR_BODY 给读正文的检查（check-shrink-only、check-revert-proof）；不给时用环境变量 PR_BODY，再没有就是空
//   --with-npm：也跑 npm ci / npm audit（要联网，默认跳过：本机 scripts/node_modules 已装好时不用重装）
//   --list：只列要跑的步骤，不跑
// 先在本机准备好：git fetch origin <base>；scripts/node_modules 装好（npm ci --prefix scripts --ignore-scripts）。
// 退出码：全部通过 0；有步骤失败 1（失败的照样跑完后面的，最后列出）；参数错 2。
import { readFileSync } from 'node:fs';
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

function main(argv) {
  let base = 'staging';
  let withNpm = false;
  let list = false;
  let body = process.env.PR_BODY ?? '';
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--base' && argv[i + 1]) base = argv[++i];
    else if (a === '--with-npm') withNpm = true;
    else if (a === '--list') list = true;
    else if (a === '--body' && argv[i + 1]) body = readFileSync(argv[++i], 'utf8');
    else {
      console.error(`不认识的参数 ${a}（用法见文件开头）`);
      return 2;
    }
  }
  const root = fileURLToPath(new URL('..', import.meta.url));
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
