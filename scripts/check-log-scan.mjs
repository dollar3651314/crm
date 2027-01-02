#!/usr/bin/env node
// 整套日志扫描之前不许重建容器（crm-tools#2，#353 审查 crm-review#87 🔴1；问题索引 部署运维与恢复"#214 审查 🔴3"那一行第 2 次，已有做法还犯 → C165 ③ 改机器检查）。
// crm-tools#3（#353 复审 crm-review#88 🟡1🟢1🟢2）：存日志要真被扫描读到、不能被 > 冲掉；docker 全局参数、prune；只认 compose 的第一个子命令；存的日志要管到被重建的容器。
// 背景：e2e、e2e-demo 最后"整套日志里没有密钥……"按容器取 `docker logs` 扫。重建容器（docker compose up 换了配置、--force-recreate、down、rm）
//   = 删掉旧容器再建新的，旧容器的日志跟着没了，扫描只扫到重建之后那一段——灌数、主冒烟那段最可能带密钥的日志恰好没扫到。
// 规则（ci.yml 用 YAML 解析器读，步骤里的 shell 按分隔符切成一条条命令、再按空白切成词，不用正则）：
//   ① e2e、e2e-demo 两个 job 都要有扫描那一步（步骤名含"整套日志里没有"）；
//   ② 扫描之前、第一次起整套（第一条 docker compose … up）之后的步骤里，出现下面的命令就报：
//      docker compose … up（带 --no-recreate 的除外）/ down / rm / create、docker-compose 同上、docker rm、docker container rm、
//      docker container prune、docker system prune。docker、compose 前面的全局参数（--context、-H、-p、-f、--env-file…）先跳过，
//      只认跳过参数以后的第一个词是哪个子命令（docker compose exec crm-app rm x 不算；认不出的参数"带值""不带值"两种都试）；
//   ③ 例外：重建之前已经用 `docker logs <容器> >> <文件>`（或 docker compose logs [服务] >> <文件>）把日志追加存下来，并且
//      - 存的容器管得到被重建的容器（同名，或 compose 的"项目-服务-序号"；整套重建 / down / prune / 目标是变量，要存"所有容器"：
//        docker compose logs 不写服务，或 for c in $(docker ps -a …) 里 docker logs "$c" >> 文件）；
//      - 之后没被清空（> / >| 重写、tee 不带 -a、rm、truncate 都算清空）；
//      - 扫描那一步真的读它（作为命令的参数或 < 输入，读的时候还没被清空；光是 run 里出现这个路径、或只是 > 的目标不算）。
// **这个检查自己能被怎么骗**：
//   拦了（反例在 .test.mjs）：换行续行（\ 换行）、&&、;、|、( ) 里的命令；docker-compose 老写法；`docker container rm`；步骤名改掉（e2e / e2e-demo 缺扫描那一步直接报）；
//     存了日志但扫描不扫那个文件；扫描用 > 重写了存日志的文件；存了之后被 > / tee / rm 清掉；docker stop 之后 container prune / system prune；
//     docker --context / -H 全局参数、compose -p / -f / --env-file 后面的子命令；只存了别的容器的日志再重建 crm-app。
//   拦不了（靠审查）：重建写在步骤调用的脚本里（scripts/*.sh、deploy/crm、Playwright 用例里起子进程）；eval、变量拼出来的命令（"$DC" up）、别名、sh -c '…'；
//     文件换个写法（$RUNNER_TEMP/a.log 和 ${RUNNER_TEMP}/a.log、相对路径）当成不同文件——只会多报不会漏报，除非清空时换了写法（> ${RUNNER_TEMP}/a.log）；
//     for c in $(docker ps -a --filter name=mysql) 只存了一部分也当"所有容器"；存完日志到重建之间新打的日志（存了以后还跑了别的）丢了不报；
//     文件名出现在命令参数里但命令不读它（test -f、ls、wc -l 只数行）也当读了（echo / printf 除外）；
//     容器名按"-服务名-"认，服务名恰好是别的容器名中间一段（存了 crm-app-1 的日志、重建服务 app）会误放；
//     docker restart / stop 不删容器、日志还在，不算；别的 job 里的重建（每个 job 一台新机器，互不影响）。
// 用法：node scripts/check-log-scan.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';

export const JOBS = ['e2e', 'e2e-demo'];
export const SCAN_MARK = '整套日志里没有';
const SEPARATORS = [';', '|', '&', '(', ')', '`', '\n'];

/** 一段 shell → 一条条命令（每条是词的数组）。先接上"\ 换行"续行；`>|`（强制重写）换成 `>`、`>&`（2>&1）换成 `>@`，免得 | 和 & 把重定向切断；再按分隔符切、按空白切词；词两边的引号去掉 */
export function commands(run) {
  let text = String(run ?? '').split('\\\n').join(' ').split('>|').join('>').split('>&').join('>@');
  for (const s of SEPARATORS) text = text.split(s).join('\n');
  return text
    .split('\n')
    .map((line) => {
      const words = line.split(' ').join('\t').split('\t').filter(Boolean);
      const hash = words.findIndex((w) => w.startsWith('#')); // 行尾注释：# 开头的词以后都不算
      return (hash < 0 ? words : words.slice(0, hash)).map((w) => w.split('"').join('').split("'").join(''));
    })
    .filter((words) => words.length > 0);
}

// docker、docker compose 的全局参数（子命令前面的）：带值的、不带值的。认不出的参数两种都试（见 subcommands）
const DOCKER_VALUE = ['--context', '-c', '-H', '--host', '--config', '-l', '--log-level', '--tlscacert', '--tlscert', '--tlskey'];
const DOCKER_FLAG = ['-D', '--debug', '--tls', '--tlsverify'];
const COMPOSE_VALUE = ['-f', '--file', '-p', '--project-name', '--project-directory', '--env-file', '--profile', '--ansi', '--parallel', '--progress'];
const COMPOSE_FLAG = ['--compatibility', '--dry-run', '--all-resources', '--verbose'];
// 子命令自己的带值参数（取"后面跟的是哪些服务 / 容器"时跳过值）；不在表里的参数当不带值——多算一个目标只会更严
const SUB_VALUE = ['-t', '--timeout', '--scale', '--exit-code-from', '--attach', '--no-attach', '--pull', '--wait-timeout', '--since', '--until', '-n', '--tail', '--index', '--filter'];

/** 从 i 起跳过全局参数，返回子命令可能的位置（通常一个；参数认不出、又没写 =值 时，"不带值""带一个值"两种都算） */
function subcommands(words, i, valueOpts, flagOpts) {
  const w = words[i];
  if (w === undefined) return [];
  if (!w.startsWith('-')) return [i];
  if (w.includes('=') || flagOpts.includes(w)) return subcommands(words, i + 1, valueOpts, flagOpts);
  if (valueOpts.includes(w)) return subcommands(words, i + 2, valueOpts, flagOpts);
  return [...subcommands(words, i + 1, valueOpts, flagOpts), ...subcommands(words, i + 2, valueOpts, flagOpts)];
}

/** 子命令后面的目标（服务名 / 容器名），跳过参数和参数值；遇到重定向就停 */
function targets(words, from) {
  const out = [];
  for (let i = from; i < words.length; i++) {
    const w = words[i];
    if (w.startsWith('>') || w.startsWith('<') || (w.length > 1 && w[0] >= '0' && w[0] <= '9' && w.includes('>'))) break;
    if (w.startsWith('-')) {
      if (!w.includes('=') && SUB_VALUE.includes(w)) i++;
      continue;
    }
    out.push(w);
  }
  return out;
}

/** 这条命令里的 docker / docker compose 调用：[{ kind: 'compose' | 'docker', sub, args }]，sub 是认出来的子命令（docker container X 算 X） */
function dockerCalls(words) {
  const out = [];
  for (let i = 0; i < words.length; i++) {
    if (words[i] === 'docker-compose') {
      for (const k of subcommands(words, i + 1, COMPOSE_VALUE, COMPOSE_FLAG)) out.push({ kind: 'compose', sub: words[k], at: k + 1, words });
    } else if (words[i] === 'docker') {
      for (const k of subcommands(words, i + 1, DOCKER_VALUE, DOCKER_FLAG)) {
        if (words[k] === 'compose') {
          for (const c of subcommands(words, k + 1, COMPOSE_VALUE, COMPOSE_FLAG)) out.push({ kind: 'compose', sub: words[c], at: c + 1, words });
        } else if (words[k] === 'container' || words[k] === 'system') {
          out.push({ kind: 'docker', group: words[k], sub: words[k + 1], at: k + 2, words });
        } else {
          out.push({ kind: 'docker', group: '', sub: words[k], at: k + 1, words });
        }
      }
    }
  }
  return out;
}

const ALL = (list) => list.length === 0 || list.some((t) => t.startsWith('$'));

/** 这条命令删掉 / 重建哪些容器：null = 不删不重建；{ all: true } = 整套（或目标是变量，认不出）；否则 { all: false, names } */
export function recreateTargets(words) {
  for (const c of dockerCalls(words)) {
    const rest = words.slice(c.at);
    const t = targets(words, c.at);
    if (c.kind === 'compose') {
      if (c.sub === 'down') return { all: true, names: [] };
      if (c.sub === 'rm' || c.sub === 'create' || (c.sub === 'up' && !rest.includes('--no-recreate'))) return ALL(t) ? { all: true, names: [] } : { all: false, names: t };
    } else {
      if (c.sub === 'prune' && (c.group === 'container' || c.group === 'system')) return { all: true, names: [] };
      if (c.sub === 'rm' && c.group !== 'system') return ALL(t) ? { all: true, names: [] } : { all: false, names: t };
    }
  }
  return null;
}

/** 这条命令会不会删掉 / 重建容器 */
export function recreates(words) {
  return recreateTargets(words) !== null;
}

const isComposeUp = (words) => dockerCalls(words).some((c) => c.kind === 'compose' && c.sub === 'up');
const isDockerPsAll = (words) => dockerCalls(words).some((c) => c.kind === 'docker' && c.sub === 'ps' &&
  words.slice(c.at).some((w) => w === '--all' || (w.startsWith('-') && !w.startsWith('--') && w.includes('a'))));

/** 重定向：[{ path, append }]；`>` `>|` `1>` 是清空重写，`>>` 是追加（`2>@1` 这种指向 @ 的不算文件） */
export function redirects(words) {
  const out = [];
  for (let i = 0; i < words.length; i++) {
    let w = words[i];
    while (w.length > 0 && w[0] >= '0' && w[0] <= '9') w = w.slice(1);
    if (!w.startsWith('>')) continue;
    const append = w.startsWith('>>');
    let rest = w.slice(append ? 2 : 1);
    if (rest.startsWith('|')) rest = rest.slice(1);
    const path = rest || words[i + 1];
    if (path && !path.startsWith('@')) out.push({ path, append, word: rest ? i : i + 1 });
  }
  return out;
}

/** 这条命令清空 / 删掉了哪些文件：`>` 重写、tee 不带 -a、rm、truncate */
function clears(words) {
  const out = redirects(words).filter((r) => !r.append).map((r) => r.path);
  const cmd = words[0];
  if (cmd === 'tee' && !words.includes('-a') && !words.includes('--append')) out.push(...words.slice(1).filter((w) => !w.startsWith('-')));
  if (cmd === 'rm' || cmd === 'truncate') out.push(...words.slice(1).filter((w) => !w.startsWith('-')));
  return out;
}

/** 这条命令有没有读这个文件：文件名作为参数（不是重定向目标）、`< 文件`、`--x=文件`；echo / printf 只是把路径打出来，不算读 */
const NOT_READERS = ['echo', 'printf', 'true', ':'];
function reads(words, path) {
  if (NOT_READERS.includes(words[0])) return false;
  const targetsAt = new Set(redirects(words).map((r) => r.word));
  return words.some((w, i) => !targetsAt.has(i) && (w === path || w === `<${path}` || w.endsWith(`=${path}`)) && i > 0);
}

/** 这条命令把哪些容器的日志追加存进哪个文件：{ path, all, names } 或 null。docker logs X >> 文件、docker compose logs [服务…] >> 文件 */
export function savedLog(words, stepHasPsAll) {
  const app = redirects(words).find((r) => r.append);
  if (!app) return null;
  for (const c of dockerCalls(words)) {
    if (c.sub !== 'logs' || (c.kind === 'docker' && c.group === 'system')) continue;
    const t = targets(words, c.at);
    if (c.kind === 'compose') return { path: app.path, all: t.length === 0, names: t };
    // docker logs 只认一个容器；是变量（for c in $(docker ps -a …)）时，同一步里有 docker ps -a 才当"所有容器"
    const name = t[0] ?? '';
    return { path: app.path, all: name.startsWith('$') && stepHasPsAll, names: name.startsWith('$') ? [] : [name] };
  }
  return null;
}

/** 存下来的日志管不管这个容器：容器名和服务名相同，或是 compose 起的"项目-服务-序号" */
const covers = (entry, name) => entry.all || entry.names.some((n) => n === name || n.includes(`-${name}-`) || name.includes(`-${n}-`));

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
    let started = false;
    const saved = []; // { path, all, names, ok }：ok = 之后没被清空
    const events = []; // { where, words, rec, before: 当时已存的 saved 条目 }
    for (let i = 0; i <= scan; i++) {
      const name = String(steps[i]?.name ?? steps[i]?.uses ?? `第 ${i + 1} 步`);
      const cmds = commands(steps[i]?.run);
      const psAll = cmds.some(isDockerPsAll);
      for (const words of cmds) {
        // 按顺序：先清空（shell 先处理 > 再跑命令），再看读；扫描那一步里读到时还没被清空的才算读过
        for (const p of clears(words)) for (const s of saved) if (s.path === p) s.ok = false;
        if (i === scan) for (const s of saved) if (s.ok && reads(words, s.path)) s.read = true;
        if (i === scan) continue;
        const sv = savedLog(words, psAll);
        if (sv) saved.push({ ...sv, ok: true, read: false });
        if (!started) {
          if (isComposeUp(words)) started = true;
          continue;
        }
        const rec = recreateTargets(words);
        if (rec) events.push({ where: `第 ${i + 1} 步"${name}"`, words, rec, before: saved.slice(0, saved.length - (sv ? 1 : 0)) });
      }
    }
    for (const e of events) {
      const good = e.before.filter((s) => s.ok && s.read);
      const ok = e.rec.all ? good.some((s) => s.all) : e.rec.names.every((n) => good.some((s) => covers(s, n)));
      if (!ok) {
        out.push(`${job}：${e.where}在日志扫描之前重建 / 删除容器（${e.words.join(' ').slice(0, 80)}）：旧容器的日志会丢、扫描扫不到。` +
          `不要重建；非要重建，先 docker logs … >> <文件> 把要重建的容器（整套重建就是所有容器）的日志追加存下来，扫描那一步真的读这个文件，而且别用 > 把它清空重写`);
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
