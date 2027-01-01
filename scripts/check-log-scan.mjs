#!/usr/bin/env node
// 整套日志扫描之前不许重建容器（crm-tools#2，#353 审查 crm-review#87 🔴1；问题索引 部署运维与恢复"#214 审查 🔴3"那一行第 2 次，已有做法还犯 → C165 ③ 改机器检查）。
// 背景：e2e、e2e-demo 最后"整套日志里没有密钥……"按容器取 `docker logs` 扫。重建容器（docker compose up 换了配置、--force-recreate、down、rm）
//   = 删掉旧容器再建新的，旧容器的日志跟着没了，扫描只扫到重建之后那一段——灌数、主冒烟那段最可能带密钥的日志恰好没扫到。
// 规则（ci.yml 用 YAML 解析器读，步骤里的 shell 按分隔符切成一条条命令、再按空白切成词，不用正则）：
//   ① e2e、e2e-demo 两个 job 都要有扫描那一步（步骤名含"整套日志里没有"）；
//   ② 扫描之前、第一次起整套（第一条 docker compose … up）之后的步骤里，出现下面的命令就报：
//      docker compose … up（带 --no-recreate 的除外）/ down / rm / create、docker-compose 同上、docker rm、docker container rm；
//   ③ 例外：重建之前（同一步里更早、或更早的步骤）已经用 `docker logs … >> <文件>` 把日志追加存下来，而且扫描那一步也扫这个文件（run 里写了同一个路径）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：换行续行（\ 换行）、&&、;、|、( ) 里的命令；docker-compose 老写法；`docker container rm`；步骤名改掉（e2e / e2e-demo 缺扫描那一步直接报）；
//     存了日志但扫描不扫那个文件。
//   拦不了（靠审查）：重建写在步骤调用的脚本里（scripts/*.sh、deploy/crm、Playwright 用例里起子进程）；eval、变量拼出来的命令（"$DC" up）；
//     docker restart / stop 不删容器、日志还在，不算；别的 job 里的重建（每个 job 一台新机器，互不影响）。
// 用法：node scripts/check-log-scan.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';

export const JOBS = ['e2e', 'e2e-demo'];
export const SCAN_MARK = '整套日志里没有';
const SEPARATORS = [';', '|', '&', '(', ')', '`', '\n'];

/** 一段 shell → 一条条命令（每条是词的数组）。先接上"\ 换行"续行，再按分隔符切、按空白切词；词两边的引号去掉 */
export function commands(run) {
  let text = String(run ?? '').split('\\\n').join(' ');
  for (const s of SEPARATORS) text = text.split(s).join('\n');
  return text
    .split('\n')
    .map((line) => line.split(' ').join('\t').split('\t').filter(Boolean).map((w) => w.split('"').join('').split("'").join('')))
    .filter((words) => words.length > 0 && words[0] !== '#' && !words[0].startsWith('#'));
}

/** 这条命令会不会删掉 / 重建容器 */
export function recreates(words) {
  const at = (i) => words[i] ?? '';
  for (let i = 0; i < words.length; i++) {
    const compose = (at(i) === 'docker' && at(i + 1) === 'compose') ? i + 2 : at(i) === 'docker-compose' ? i + 1 : -1;
    if (compose >= 0) {
      const rest = words.slice(compose);
      if (rest.includes('down') || rest.includes('rm') || rest.includes('create')) return true;
      if (rest.includes('up') && !rest.includes('--no-recreate')) return true;
    }
    if (at(i) === 'docker' && (at(i + 1) === 'rm' || (at(i + 1) === 'container' && at(i + 2) === 'rm'))) return true;
  }
  return false;
}

const isComposeUp = (words) => {
  const i = words.indexOf('compose');
  return (i > 0 && words[i - 1] === 'docker' && words.slice(i).includes('up')) || (words.includes('docker-compose') && words.includes('up'));
};

/** 这条命令把 docker logs 追加存进哪个文件（没有返回 null） */
export function savedLogFile(words) {
  if (!(words.includes('docker') && words.includes('logs'))) return null;
  for (let i = 0; i < words.length; i++) {
    if (words[i] === '>>' && words[i + 1]) return words[i + 1];
    if (words[i].startsWith('>>') && words[i].length > 2) return words[i].slice(2);
  }
  return null;
}

/** ci.yml 文本 → 问题清单 */
export function problems(ciText) {
  const out = [];
  let doc;
  try {
    doc = parse(ciText);
  } catch (e) {
    return [`ci.yml 解析不了：${e.message}`];
  }
  for (const job of JOBS) {
    const steps = doc?.jobs?.[job]?.steps;
    if (!Array.isArray(steps)) {
      out.push(`ci.yml 里没有 job ${job} 的步骤`);
      continue;
    }
    const scan = steps.findIndex((s) => String(s?.name ?? '').includes(SCAN_MARK));
    if (scan < 0) {
      out.push(`${job}：找不到"${SCAN_MARK}……"那一步（步骤名改了？扫描日志这一步不能没有）`);
      continue;
    }
    const scanRun = String(steps[scan]?.run ?? '');
    let started = false;
    const saved = [];
    for (let i = 0; i < scan; i++) {
      const name = String(steps[i]?.name ?? steps[i]?.uses ?? `第 ${i + 1} 步`);
      for (const words of commands(steps[i]?.run)) {
        const f = savedLogFile(words);
        if (f) saved.push(f);
        if (!started) {
          if (isComposeUp(words)) started = true;
          continue;
        }
        if (!recreates(words)) continue;
        const ok = saved.some((p) => scanRun.includes(p));
        if (!ok) {
          out.push(`${job}：第 ${i + 1} 步"${name}"在日志扫描之前重建 / 删除容器（${words.join(' ').slice(0, 80)}）：旧容器的日志会丢、扫描扫不到。` +
            `不要重建；非要重建，先 docker logs … >> <文件> 把日志追加存下来，扫描那一步也扫这个文件`);
        }
      }
    }
  }
  return out;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  const root = fileURLToPath(new URL('..', import.meta.url));
  const p = problems(readFileSync(join(root, '.github', 'workflows', 'ci.yml'), 'utf8'));
  if (p.length) {
    console.log(`日志扫描检查没有通过（${p.length} 处）：`);
    for (const x of p) console.log(`- ${x}`);
    process.exit(1);
  }
  console.log(`日志扫描检查通过：${JOBS.join('、')} 在扫描整套日志之前都没有重建容器`);
}
