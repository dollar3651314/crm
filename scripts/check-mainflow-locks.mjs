#!/usr/bin/env node
// 主流程脚本里拿锁的 crm 子命令只许经带重试的封装调用（crm-mainflow-locks-check#1；C165 ③：项目索引问题索引"定时器和主流程抢锁"第 2 次改成机器检查）。
// 来历：① #195 备份定时器在主流程中途自己做了全量；② #196 每分钟的自动更新（crm update）拿着部署锁，backup-mainflow 第二次 crm restore 被拒。
//   部署锁 / 备份锁的设计是"拿不到就拒、提示稍后再执行"，所以主流程里这类命令都要经 scripts/mainflow-lock.sh 的 lock_retry（被锁挡住隔 30 秒重试）。
// 规则：
//   ① 从 deploy/crm 自动取"拿锁的子命令"：函数体里（去掉整行注释）调了 deploy_lock / backup_lock 的函数，再沿函数调用往上传，
//      main 的 case 里分派到这些函数的子命令名就是（今天是 backup、restore、rollback、update；以后新加拿锁的子命令自动进来）。
//   ② 扫 scripts/ 下所有 .sh（含子目录、不含 node_modules）：认"调 crm 的写法"——
//      路径以 /crm 结尾的词（deploy/crm、/opt/crm/crm、$HOME_DIR/crm）；命令开头的 crm；赋值成这类路径的变量（CRM="sudo $HOME_DIR/crm" → $CRM）；
//      本脚本里定义、函数体里有 main "$@"（source 装好的 crm 再调 main，例如 as_operator、crm_tty）或"调 crm 的写法 + "$@""的函数。
//      同一条命令里（到 ; | & ( ) 换行为止）它后面任一个词是拿锁的子命令，就是一次"拿锁调用"；它前面紧挨着的词必须是 lock_retry，否则报。
//      bash -c / sh -c 后面的那段引号命令也按同样规则再扫一遍（别的引号字符串是说明文字，不扫）；heredoc 的内容不扫（crm_tty 的 python）；
//      名字以 DIR / HOME 结尾的变量是目录（HOME_DIR=/opt/crm），不算调 crm。
//   ③ 用了 lock_retry 的脚本要在第一次用之前顶格 source "$(dirname "$0")/mainflow-lock.sh"（#198 第一版把封装定义在调用之后，CI 报 command not found）。
//   ④ mainflow-lock.sh 定义了 lock_retry，LOCK_BUSY_PATTERNS 的每一条都要在 deploy/crm 里出现（拒绝文字改了、重试认不出来就报）。
// 拦不了（靠审查）：经 systemctl start crm-backup.service 这类间接拿锁（不是直接调 crm）；子命令名是拼出来的（"res""tore"、变量）；
//   eval、别的语言里调 crm；函数套函数、子命令写死在两层以外的函数里；lock_retry 本身被改坏（它的行为由 CI 主流程守着）；
//   命令开头之外的光秃 crm（sudo -E crm …、timeout 60 crm …、env X=1 crm …、nohup crm …——带路径的 /opt/crm/crm 照样认）；
//   xargs / find -exec 这类把 crm 当参数再执行的（#199 审查 🟡A）。
// 误报（宁可多报）：参数里恰好有一个词叫 update / restore 之类；自己再包一层的封装（g() { lock_retry "$@"; }）—— 直接用 lock_retry。
// 用法：node scripts/check-mainflow-locks.mjs（在仓库根目录）；有问题退出码 1。
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

export const LOCK_FUNCS = ['deploy_lock', 'backup_lock'];
export const WRAPPER = 'lock_retry';
export const LIB = 'scripts/mainflow-lock.sh';

const IDENT = /[A-Za-z_][A-Za-z0-9_]*/g;

/** shell 源码里的函数：名字 → 函数体文字（name() { 起到顶格 } 为止；同一行写完的一行函数也认） */
export function shellFunctions(src) {
  const lines = src.split('\n');
  const fns = new Map();
  for (let i = 0; i < lines.length; i++) {
    const m = /^\s*([A-Za-z_][A-Za-z0-9_]*)\(\)\s*\{(.*)$/.exec(lines[i]);
    if (!m) continue;
    if (/\S/.test(m[2]) && /\}\s*$/.test(m[2])) { fns.set(m[1], m[2]); continue; }
    const body = [];
    let j = i + 1;
    for (; j < lines.length && !/^\}\s*$/.test(lines[j]); j++) body.push(lines[j]);
    fns.set(m[1], body.join('\n'));
    i = j;
  }
  return fns;
}

const noComments = (s) => s.split('\n').filter((l) => !/^\s*#/.test(l)).join('\n');

/** deploy/crm 里拿锁的子命令（排好序） */
export function lockingSubcommands(crmSrc) {
  const fns = shellFunctions(crmSrc);
  const calls = new Map([...fns].map(([n, b]) => [n, new Set((noComments(b).match(IDENT) ?? []).filter((w) => fns.has(w) && w !== n))]));
  const locking = new Set(LOCK_FUNCS);
  for (let changed = true; changed;) {
    changed = false;
    for (const [n, cs] of calls) if (!locking.has(n) && [...cs].some((c) => locking.has(c))) { locking.add(n); changed = true; }
  }
  const main = fns.get('main');
  if (!main) throw new Error('deploy/crm 里没找到 main 函数');
  const subs = new Set();
  // case 分支：一行写完的（restore) shift; cmd_restore "$@" ;;）和分成多行、到 ;; 为止的都认（#199 审查 🟡A）
  let names = null, body = '';
  const close = () => {
    if (names && (body.match(IDENT) ?? []).some((w) => locking.has(w))) for (const n of names) subs.add(n);
    names = null; body = '';
  };
  for (const line of noComments(main).split('\n')) {
    const m = names ? null : /^\s*([a-z][a-z0-9-]*(?:\s*\|\s*[a-z-]+)*)\)(.*)$/.exec(line);
    if (m) { names = m[1].split('|').map((x) => x.trim()); body = m[2]; } else if (names) body += '\n' + line;
    if (names && /;;\s*$/.test(body)) close();
  }
  close();
  return [...subs].sort();
}

/**
 * 简单的 shell 分词：返回词（{ w: 去掉引号后的文字, raw: 是否带引号, line }）和分隔符（{ sep }）。
 * 认单引号、双引号、$'…'、反斜杠、注释、heredoc（内容跳过）；; | & ( ) ` 换行和 $( 是分隔符，双引号里的 $( 也是。
 */
export function tokenize(src) {
  const out = [];
  let i = 0, line = 1, word = null, quoted = false, inDq = false;
  const heredocs = [];
  const stack = []; // $( 进去时记下外面是不是在双引号里
  const flush = () => { if (word !== null) out.push({ w: word, raw: quoted, line }); word = null; quoted = false; };
  const add = (c) => { word = (word ?? '') + c; };
  while (i < src.length) {
    const c = src[i];
    if (c === '\n' && !inDq) {
      flush(); out.push({ sep: '\n' }); i++; line++;
      while (heredocs.length) { // 跳过 heredoc 内容
        const end = heredocs.shift();
        for (;;) {
          const nl = src.indexOf('\n', i);
          const l = src.slice(i, nl < 0 ? src.length : nl);
          i = nl < 0 ? src.length : nl + 1; line++;
          if (l.replace(/^\t+/, '') === end || nl < 0) break;
        }
      }
      continue;
    }
    if (inDq) {
      if (c === '\n') line++;
      if (c === '\\') { add(src[i + 1] ?? ''); i += 2; continue; }
      if (c === '"') { inDq = false; i++; continue; }
      if (c === '$' && src[i + 1] === '(') { flush(); out.push({ sep: '$(' }); stack.push(true); inDq = false; i += 2; continue; }
      add(c); quoted = true; i++; continue;
    }
    if (c === '#' && word === null) { while (i < src.length && src[i] !== '\n') i++; continue; }
    if (c === ' ' || c === '\t') { flush(); i++; continue; }
    if (c === '\\') { if (src[i + 1] === '\n') { i += 2; line++; continue; } add(src[i + 1] ?? ''); i += 2; continue; }
    if (c === "'") { const e = src.indexOf("'", i + 1); const s = src.slice(i + 1, e < 0 ? src.length : e); line += s.split('\n').length - 1; add(s); quoted = true; i = e < 0 ? src.length : e + 1; continue; }
    if (c === '$' && src[i + 1] === "'") { let j = i + 2, s = ''; while (j < src.length && src[j] !== "'") { if (src[j] === '\\') { s += { n: '\n', t: '\t' }[src[j + 1]] ?? src[j + 1]; j += 2; } else s += src[j++]; } add(s); quoted = true; i = j + 1; continue; }
    if (c === '"') { inDq = true; quoted = true; if (word === null) word = ''; i++; continue; }
    if (c === '$' && src[i + 1] === '(') { flush(); out.push({ sep: '$(' }); stack.push(false); i += 2; continue; }
    if (c === '<' && src[i + 1] === '<' && src[i + 2] !== '<') {
      flush();
      const m = /^<<-?\s*(['"]?)([A-Za-z_][A-Za-z0-9_]*)\1/.exec(src.slice(i));
      if (m) { heredocs.push(m[2]); i += m[0].length; continue; }
    }
    if (';|&()`'.includes(c)) {
      flush();
      if (c === ')' && stack.length) { out.push({ sep: ')' }); if (stack.pop()) { inDq = true; quoted = true; word = ''; } i++; continue; }
      out.push({ sep: c }); i++; continue;
    }
    add(c); i++;
  }
  flush();
  return out;
}

const isPathCrm = (w) => w.includes('/') && /(^|\/)crm$/.test(w);
const CMD_START = new Set(['if', 'then', 'else', 'elif', 'do', 'while', 'until', '!', '{', 'sudo', 'time', 'exec', 'command']);

/** 脚本里"调 crm"的变量名、函数名 */
export function invokers(src) {
  const vars = new Set();
  // 赋值：前面可以带 export / local / readonly / declare / typeset 和它们的选项（declare -r X=…）；数组（X=(sudo /opt/crm/crm)）也认（#199 审查 🟡A）
  for (const m of src.matchAll(/^\s*(?:(?:export|local|readonly|declare|typeset)(?:\s+-[A-Za-z]+)*\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$/gm)) {
    const val = m[2].replace(/^\(|\)\s*$/g, '').replace(/["']/g, '');
    if (/(DIR|HOME)$/.test(m[1])) continue; // HOME_DIR=/opt/crm 是目录不是命令
    if (val.split(/\s+/).some(isPathCrm)) vars.add(m[1]);
  }
  const fns = shellFunctions(src);
  const funcs = new Set();
  const usesVar = (b) => [...vars].some((v) => b.includes(`$${v}`) || b.includes(`\${${v}}`));
  for (let changed = true; changed;) {
    changed = false;
    for (const [n, b] of fns) {
      if (funcs.has(n) || n === WRAPPER) continue;
      const body = noComments(b);
      // 转发参数："$@"、"${@}"、$@、$*、"$*"、${*} 都算（#199 审查 🟡A）
      const fwd = /\$(\{[@*]\}|[@*])/.test(body);
      const viaMain = fwd && /(^|[\s;'"])main\s+"?\$(\{[@*]\}|[@*])/.test(body);
      const words = body.split(/[\s;'"()]+/);
      const viaCrm = fwd && (usesVar(body) || words.some(isPathCrm) || words.some((w) => funcs.has(w)));
      if (viaMain || viaCrm) { funcs.add(n); changed = true; }
    }
  }
  return { vars, funcs };
}

function isInvoker(w, inv, atStart) {
  for (const v of inv.vars) if ([`$${v}`, `\${${v}}`, `\${${v}[@]}`, `\${${v}[*]}`].includes(w)) return true;
  return inv.funcs.has(w) || isPathCrm(w) || (atStart && w === 'crm');
}

/** 一段 shell 里不经 lock_retry 的拿锁调用：[{ line, sub, via }] */
export function directCalls(src, subs, inv = invokers(src), lineBase = 0) {
  const toks = tokenize(src);
  const found = [];
  let atStart = true;
  for (let i = 0; i < toks.length; i++) {
    const t = toks[i];
    if (t.sep !== undefined) { atStart = true; continue; }
    if (t.raw && /\s/.test(t.w)) { // 带空白的引号字符串：只有 bash -c / sh -c 的那段命令才再扫（step "…sudo crm rollback…" 这类说明文字不扫）
      if (toks[i - 1]?.w === '-c') found.push(...directCalls(t.w, subs, inv, t.line + lineBase - 1));
      atStart = false; continue;
    }
    if (isInvoker(t.w, inv, atStart)) {
      let sub = null;
      for (let j = i + 1; j < toks.length && toks[j].sep === undefined; j++) if (subs.includes(toks[j].w)) { sub = toks[j].w; break; }
      // sudo 当透明前缀：lock_retry sudo /opt/crm/crm …、lock_retry sudo -E $CRM … 都算经过封装（#199 审查 🟡B）
      let k = i - 1;
      while (k >= 0 && toks[k].sep === undefined && !toks[k].raw && (toks[k].w === 'sudo' || (toks[k].w.startsWith('-') && toks.slice(0, k).some((x) => x.w === 'sudo')))) k--;
      const prev = toks[k];
      if (sub && !(prev && prev.sep === undefined && prev.w === WRAPPER && !prev.raw)) found.push({ line: t.line + lineBase, sub, via: t.w });
    }
    atStart = CMD_START.has(t.w) || /^[A-Za-z_][A-Za-z0-9_]*=/.test(t.w) && atStart;
  }
  return found;
}

/** 用了 lock_retry 却没在第一次用之前顶格 source mainflow-lock.sh：返回问题文字（null = 没问题） */
export function sourceOrder(src) {
  const first = tokenize(src).find((t) => t.sep === undefined && t.w === WRAPPER && !t.raw);
  if (!first) return null;
  const at = src.split('\n').findIndex((l) => /^(source|\.) "\$\(dirname "\$0"\)\/mainflow-lock\.sh"\s*$/.test(l));
  if (at < 0) return `用了 ${WRAPPER}，但没有顶格 source "$(dirname "$0")/mainflow-lock.sh"`;
  if (at + 1 > first.line) return `第 ${first.line} 行用了 ${WRAPPER}，source mainflow-lock.sh 在第 ${at + 1} 行（要在前面）`;
  return null;
}

/** mainflow-lock.sh 本身：定义了 lock_retry，LOCK_BUSY_PATTERNS 每一条都在 deploy/crm 里 */
export function libProblems(libSrc, crmSrc) {
  const out = [];
  if (!shellFunctions(libSrc).has(WRAPPER)) out.push(`${LIB} 里没有定义 ${WRAPPER}`);
  const m = /^LOCK_BUSY_PATTERNS=\((.*)\)\s*$/m.exec(libSrc);
  if (!m) { out.push(`${LIB} 里没有 LOCK_BUSY_PATTERNS=(…)`); return out; }
  const pats = tokenize(m[1]).filter((t) => t.sep === undefined).map((t) => t.w);
  if (!pats.length) out.push(`${LIB} 的 LOCK_BUSY_PATTERNS 是空的`);
  for (const p of pats) if (!crmSrc.includes(p)) out.push(`${LIB} 的 LOCK_BUSY_PATTERNS "${p}" 在 deploy/crm 里找不到（拒绝文字改了，重试认不出来）`);
  return out;
}

function shFiles(dir) {
  const out = [];
  for (const n of readdirSync(dir).sort()) {
    if (n === 'node_modules' || n === 'target') continue;
    const p = join(dir, n);
    if (statSync(p).isDirectory()) out.push(...shFiles(p));
    else if (n.endsWith('.sh')) out.push(p);
  }
  return out;
}

/** 整个仓库：拿锁的子命令和问题列表 */
export function checkRepo(root) {
  const crm = readFileSync(join(root, 'deploy/crm'), 'utf8');
  const subs = lockingSubcommands(crm);
  const problems = [];
  if (!subs.length) problems.push('deploy/crm 里一个拿锁的子命令都没认出来（检查自己坏了）');
  problems.push(...libProblems(readFileSync(join(root, LIB), 'utf8'), crm));
  for (const f of shFiles(join(root, 'scripts'))) {
    const rel = relative(root, f);
    const src = readFileSync(f, 'utf8');
    for (const c of directCalls(src, subs)) problems.push(`${rel}:${c.line}：${c.via} ${c.sub} 会拿部署锁 / 备份锁，要写成 ${WRAPPER} ${c.via} ${c.sub} …（先 source ${LIB}）`);
    const o = rel === LIB ? null : sourceOrder(src);
    if (o) problems.push(`${rel}：${o}`);
  }
  return { subs, problems };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const { subs, problems } = checkRepo(process.cwd());
  if (problems.length) {
    console.log(`主流程拿锁检查没有通过（${problems.length} 处；拿锁的子命令：${subs.join('、')}）：`);
    for (const p of problems) console.log(`- ${p}`);
    process.exit(1);
  }
  console.log(`主流程拿锁检查通过：拿锁的子命令 ${subs.join('、')}，都经 ${WRAPPER}`);
}
