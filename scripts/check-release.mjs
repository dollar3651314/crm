#!/usr/bin/env node
// 生产发布流水线的静态检查（第 8 批 B8-3；技术方案 13.2；C157：打 production 标签必须经过 Amos 在 GitHub 环境 production 上批准）。CI basic 跑。
// 扫 .github/workflows/ 下全部 .yml / .yaml（YAML 解析器读，带引号的键、流式写法都按真正的键算）：
//   ① 工作流级 permissions 里不许有任何 write（含 write-all）；
//   ② 有写镜像仓库权限（packages: write，或 permissions: write-all）的 job 只许两个，都在 ci.yml：
//      image（只在合并到 staging 后跑：if 里有 push 和 refs/heads/staging）、
//      promote-production（environment 是 production、if 里有 push 和 refs/heads/main、needs 里有 prod-image）；
//   ③ 提到 :production 标签的 job（步骤的 run 里写了 ":production"，或 uses 调了别的工作流）只许 promote-production；
//   ④ prod-image（打生产镜像的 job）要在，只在合并到 main 后跑，没有写权限（②）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：别的 job 加 packages: write / write-all；工作流级给写权限；promote 去掉 environment、环境名写成别的或表达式、
//     environment 写成对象但名字不对；promote 的 if 不限 main / 不限 push、needs 不等 prod-image；image 的 if 不限 staging；
//     在别的 job（含 prod-image、别的工作流文件）里写 :production；带引号的键（"packages"）。
//   拦不了（靠审查）：标签名用变量拼出来（"prod""uction"、${{ env.T }}）；在 promote 以外用 GitHub API / gh 直接改包标签（要写权限，②会拦权限）；
//     GitHub 上环境 production 实际没设审批人（保护规则由 Amos 在 GitHub 上设，仓库里看不到）。
// 用法：node scripts/check-release.mjs（在仓库根目录）；有问题退出码 1。
import { readdirSync, readFileSync, existsSync } from 'node:fs';
import { join, resolve, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '..');

/** 权限对象里有没有写权限：all = 任何 write；否则只看 packages */
function writes(perms, all) {
  if (perms === 'write-all') return true;
  if (!perms || typeof perms !== 'object') return false;
  return Object.entries(perms).some(([k, v]) => v === 'write' && (all || k === 'packages'));
}

const envName = (e) => (typeof e === 'string' ? e : e && typeof e === 'object' ? e.name : undefined);
const cond = (job) => String(job.if ?? '');
// if 是 GitHub 表达式（不是 YAML），按 ci.yml 里的固定写法找子串
const onPush = (c, branch) => c.includes("github.event_name == 'push'") && c.includes(`github.ref == 'refs/heads/${branch}'`);
// 生产两段（prod-image、promote-production）的 if 必须一字不差是这一句（#170 复审 🟡5）：按子串找的话，
// 后面接 "|| github.event_name == 'workflow_dispatch'" 这类条件也能过，手动触发就绕开了"只在合并到 main 后"
const MAIN_ONLY = "github.event_name == 'push' && github.ref == 'refs/heads/main'";
const mainOnly = (c) => c.trim() === MAIN_ONLY;
const needs = (job) => (Array.isArray(job.needs) ? job.needs : job.needs ? [job.needs] : []);
const mentionsProduction = (job) => typeof job.uses === 'string' || (job.steps || []).some((s) => s && typeof s.run === 'string' && s.run.includes(':production'));

/** 检查一组工作流（文件名 → 文本），返回问题清单 */
export function problems(files) {
  const out = [];
  let prodImage = false;
  for (const [file, text] of Object.entries(files)) {
    let wf;
    try {
      wf = parse(text);
    } catch (e) {
      out.push(`${file}：YAML 解析不了（${e.message.split('\n')[0]}）`);
      continue;
    }
    if (writes(wf?.permissions, true)) out.push(`${file}：工作流级 permissions 给了写权限（只许在 job 上按需给）`);
    const ci = file === 'ci.yml';
    for (const [id, job] of Object.entries(wf?.jobs || {})) {
      const where = `${file} 的 job ${id}`;
      const c = cond(job);
      if (writes(job.permissions, false)) {
        if (ci && id === 'image') {
          if (!onPush(c, 'staging')) out.push(`${where}：有写镜像仓库权限，if 要限定合并到 staging（push + refs/heads/staging）`);
        } else if (ci && id === 'promote-production') {
          if (envName(job.environment) !== 'production') out.push(`${where}：有写镜像仓库权限，必须 environment: production（Amos 在 GitHub 批准后才跑）`);
          if (!mainOnly(c)) out.push(`${where}：if 必须正好是 \`${MAIN_ONLY}\`（只在合并到 main 后；不许再接别的条件）`);
          if (!needs(job).includes('prod-image')) out.push(`${where}：needs 里要有 prod-image（推的是它打的、核对过的镜像）`);
        } else {
          out.push(`${where}：有写镜像仓库权限（packages: write / write-all）；只许 ci.yml 的 image（staging）和 promote-production（environment: production）`);
        }
      }
      if (mentionsProduction(job) && !(ci && id === 'promote-production')) {
        out.push(`${where}：提到 :production 标签（或调了别的工作流）；移动 production 标签只许在 promote-production（要 Amos 批准）`);
      }
      if (ci && id === 'prod-image') {
        prodImage = true;
        if (!mainOnly(c)) out.push(`${where}：if 必须正好是 \`${MAIN_ONLY}\`（只在合并到 main 后；不许再接别的条件）`);
      }
    }
  }
  if (!prodImage) out.push('ci.yml 里没有 prod-image（合并到 main 后打生产镜像的 job）');
  return out;
}

function main() {
  const dir = join(ROOT, '.github', 'workflows');
  const files = {};
  if (existsSync(dir)) for (const f of readdirSync(dir)) if (f.endsWith('.yml') || f.endsWith('.yaml')) files[f] = readFileSync(join(dir, f), 'utf8');
  const p = problems(files);
  if (p.length) {
    console.log(`生产发布流水线检查没有通过（${p.length} 处）：`);
    for (const x of p) console.log('- ' + x);
    process.exitCode = 1;
  } else {
    console.log(`生产发布流水线检查通过：${Object.keys(files).length} 个工作流，写镜像仓库的权限只在 image（staging）和 promote-production（environment: production）`);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
