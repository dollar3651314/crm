#!/usr/bin/env node
// 遗留总表（crm-leftover-board#1，Amos 2026-12-31 同意；第 5 点主会话选"乙 + 每日刷新"）。
// 遗留照旧一个派工一个文件（项目索引/遗留/<模块>/<任务号>.md），这个脚本把所有文件里的条目汇总成一张总表 项目索引/遗留总表.md。
//
// 每条怎么写：正文那一格（表格行）或那一项（顶格的 "- " / "* " / "1. " 列表项）开头加一个标记 【档位 状态】：
//   档位 A 上线前必须做 / B 近期修 / C 排期 / D 测试设施；状态 未修 / 已修 / 不改（接受现状）。档位和状态之间一个半角空格。
//   例：| 3 | 【B 未修】再提醒按满 24 小时算，不是固定时刻 | 一小时一轮扫…… |
//       - 【C 不改】消息列表不分页，一次最多 200 条（已定：不改，#225）
//   标题 = 标记后面到第一个"。"或"："为止，最多 40 个字。改成已修 / 不改时在同一格末尾写一句依据，例如"（已修：#271）"。
//
// 用法（在仓库根目录，不依赖 CI，本机直接跑）：
//   node scripts/check-leftover-board.mjs --check          每条都有标记、标记写对了；有问题逐条列出（文件:行），退出码 1。CI basic 跑这个。
//   node scripts/check-leftover-board.mjs --check --base-ref origin/staging
//                                                          迁移期间 CI 用这个：只查和目标分支比新加或改过的条目（整行在目标分支同一个文件里没有一模一样的），
//                                                          旧条目等迁移 PR 一次补齐标记后，CI 改成不带 --base-ref 的全量检查。
//                                                          发版 PR（目标 main、环境变量 HEAD_REF 正好是 staging）跳过并打印理由：条目在合进 staging 时已经查过。
//   node scripts/check-leftover-board.mjs --list [--out 文件]   导出所有条目的 CSV（迁移时给人工分档用；--out 写文件，带 BOM 方便 Excel 打开）。
//   node scripts/check-leftover-board.mjs --print [--ref origin/staging] [--name 显示名] [--now 时间]
//                                                          直接读 ref 里的遗留文件（不看工作区）生成总表、打印到屏幕；有条目缺标记就不打、退出码 1。
//                                                          主会话要看总表就跑这个（任何分支上都行，先 git fetch）。推到 staging 时 CI basic 用它写进 Job Summary。
//   node scripts/check-leftover-board.mjs --write [--ref origin/staging] [--now 时间]
//                                                          读工作区生成总表写进 项目索引/遗留总表.md，本机看；这个文件在 .gitignore 里，不进仓库。
//   node scripts/check-leftover-board.mjs --migrate 分档.csv [分档2.csv …]
//                                                          一次性迁移（crm-leftover-board#3）：按 CSV 的"指纹"列给还没标的条目写上【档位 状态】（CSV 要有 指纹、档位、状态 三列，带不带 BOM 都行）。
//                                                          不猜：没标的条目在 CSV 里找不到、CSV 里的指纹在仓库里找不到、档位或状态写错、同一指纹两个 CSV 给的不一样——
//                                                          全部列出来、退出码 1、一个文件都不改。写之前自证：每个文件去掉标记后和迁移前逐行一样（行数、每行内容），不一样也不写。
//   总表开头写"生成于 staging <ref 的版本号>，<UTC 时间>"；工作区里的遗留文件和 ref 不一样时加一句"工作区和它有差别"。
//   总表不进仓库（crm-leftover-board-gen#1，主会话 01-01 选做法 1）：以前每个 PR 都带着改总表，每合一个 PR，其余开着的 PR 就都要在它上面同步一次。
//   --check 先查 项目索引/遗留总表.md 有没有被 git 跟踪，有就红（不许再提交）；合并时遇到"一边删、一边改"，一律 git rm 掉它。
//
// 什么算一条：遗留文件里的表格行（表头行、分隔行除外）、顶格的列表项。HTML 注释、``` 代码块里的不算。
//
// **这个检查能被怎么骗**：
//   拦了（反例在 .test.mjs）：没写标记；标记写错（小写档位、E 档、全角空格、"未修复"、少了括号）；标记不在格子开头（写在句子中间）；
//     一行两个标记；条目写成列表项而不是表格行；新加的文件；行首有空格的表格行；
//     标记写在序号格或建议格、正文格没标（#281 审查 🟡1 / 🟢3）；省掉行首竖线的表格行（表头分隔行之后、空行之前有竖线的行）、
//     "+ " 列表项、"1) " 编号项、扩展名大写的 .MD 文件（#281 审查 🟡2）；
//     总表 项目索引/遗留总表.md 又被提交（git add 了就算，crm-leftover-board-gen#1）。
//   拦不了（只能靠审查）：条目写成普通段落、缩进的列表项（含列表项下的续行）、写进 HTML 注释或代码块；
//     没有表头分隔行、也没有行首竖线的"表格"（Markdown 本身也不认它是表格）；扩展名不是 .md 的文件（.markdown、.txt）；
//     档位定错（脚本不知道该是几档）；状态改成已修但其实没修；标题写得看不懂；
//     把生成的总表换个文件名或路径提交（只认 项目索引/遗留总表.md 这一个路径）。
import { readFileSync, readdirSync, writeFileSync, existsSync, statSync } from 'node:fs';
import { join, relative, sep } from 'node:path';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { isRelease, MAIN_SKIP } from './split-index.mjs';

export const LEFT_DIR = '项目索引/遗留';
export const BOARD = '项目索引/遗留总表.md';
export const GRADES = [
  ['A', '上线前必须做'],
  ['B', '近期修'],
  ['C', '排期'],
  ['D', '测试设施'],
];
export const STATES = ['未修', '已修', '不改'];
const TITLE_MAX = 40;

/** 去掉首尾空白（含全角空格） */
function clean(s) {
  return s.trim();
}

/** 读标记：s 以合法标记开头返回 { grade, state, rest }；以"【"开头但不合法返回 { bad: true }；不以"【"开头返回 null */
export function readMarker(s) {
  const t = clean(s);
  if (!t.startsWith('【')) return null;
  const close = t.indexOf('】');
  if (close < 0) return { bad: true };
  const inner = t.slice(1, close);
  const grade = inner.slice(0, 1);
  const okGrade = GRADES.some(([g]) => g === grade);
  const okSpace = inner.slice(1, 2) === ' ';
  const state = inner.slice(2);
  if (!okGrade || !okSpace || !STATES.includes(state)) return { bad: true };
  return { grade, state, rest: clean(t.slice(close + 1)) };
}

/** 合法标记有没有出现在 s 的中间（不在开头） */
function markerInside(s) {
  const t = clean(s);
  let from = 1;
  for (;;) {
    const k = t.indexOf('【', from);
    if (k < 0) return false;
    const m = readMarker(t.slice(k));
    if (m && !m.bad) return true;
    from = k + 1;
  }
}

/** 表格行按没转义的竖线拆格（去掉行首、行尾那一格） */
export function cells(line) {
  const out = [];
  let cur = '';
  const t = clean(line);
  for (let i = 0; i < t.length; i++) {
    const c = t[i];
    if (c === '\\' && t[i + 1] === '|') { cur += '\\|'; i++; continue; }
    if (c === '|') { out.push(cur); cur = ''; continue; }
    cur += c;
  }
  out.push(cur);
  if (t.startsWith('|')) out.shift();
  if (t.endsWith('|') && !t.endsWith('\\|')) out.pop();
  return out;
}

/** 行里有没有没转义的竖线 */
function hasPipe(line) {
  for (let i = 0; i < line.length; i++) {
    if (line[i] === '\\' && line[i + 1] === '|') { i++; continue; }
    if (line[i] === '|') return true;
  }
  return false;
}

/** 表格行：行首是竖线；或者在表格里（表头分隔行之后、空行之前）、行里有没转义的竖线（GFM 允许省掉行首竖线，#281 审查 🟡2） */
function isTableRow(line, inTable = false) {
  return clean(line).startsWith('|') || (inTable && hasPipe(line));
}

/** 分隔行：|---|:--:| 这种；行首竖线可以省（---|---） */
function isSeparator(line) {
  if (!hasPipe(line)) return false;
  const cs = cells(line);
  return cs.length > 0 && cs.every((c) => {
    const t = clean(c);
    return t.length > 0 && [...t].every((ch) => ch === '-' || ch === ':' || ch === ' ') && t.includes('-');
  });
}

/** 顶格列表项（"- " "* " "+ " "1. " "1) "，#281 审查 🟡2 补了 + 和 1)）：返回 { key, text }（key 是编号，没有就是空），不是返回 null */
export function listItem(line) {
  if (line.startsWith('- ') || line.startsWith('* ') || line.startsWith('+ ')) return { key: '', text: line.slice(2) };
  let k = 0;
  while (k < line.length && line[k] >= '0' && line[k] <= '9') k++;
  if (k > 0 && (line.slice(k, k + 2) === '. ' || line.slice(k, k + 2) === ') ')) return { key: line.slice(0, k), text: line.slice(k + 2) };
  return null;
}

/** 标题：标记后面到第一个"。"或"："为止，去掉加粗、删除线，最多 TITLE_MAX 个字 */
export function titleOf(rest) {
  let t = rest.split('**').join('').split('~~').join('');
  let cut = t.length;
  for (const p of ['。', '：']) {
    const k = t.indexOf(p);
    if (k >= 0 && k < cut) cut = k;
  }
  t = clean(t.slice(0, cut));
  const chars = [...t];
  if (chars.length > TITLE_MAX) t = chars.slice(0, TITLE_MAX).join('') + '…';
  return t || '（没写标题）';
}

/**
 * 读一个遗留文件：返回 { items, problems }。
 * item：{ line, key（表格第一格或列表编号）, text（整行）, body（去掉第一格的正文）, grade, state, title }（没标记的 grade / state 为空）；problem：{ line, why }
 */
export function parseFile(text) {
  const items = [];
  const problems = [];
  const lines = text.split('\n');
  let inComment = false;
  let inFence = false;
  let inTable = false;
  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i].endsWith('\r') ? lines[i].slice(0, -1) : lines[i];
    const no = i + 1;
    if (inFence) { if (clean(raw).startsWith('```')) inFence = false; continue; }
    if (clean(raw).startsWith('```')) { inFence = true; inTable = false; continue; }
    if (inComment) { if (raw.includes('-->')) inComment = false; continue; }
    if (clean(raw).startsWith('<!--')) { if (!raw.includes('-->')) inComment = true; continue; }
    if (clean(raw) === '') { inTable = false; continue; }
    let parts;
    let key = '';
    const next = i + 1 < lines.length ? (lines[i + 1].endsWith('\r') ? lines[i + 1].slice(0, -1) : lines[i + 1]) : '';
    if (isSeparator(raw)) { inTable = true; continue; }
    if (hasPipe(raw) && isSeparator(next)) continue; // 表头（行首竖线可以省）
    // 顶格列表项优先于"省掉行首竖线的表格行"（紧跟表格的 "- …a|b" 算列表项）
    if (isTableRow(raw, inTable && !listItem(raw))) {
      parts = cells(raw);
    } else {
      inTable = false;
      const li = listItem(raw);
      if (!li) continue;
      parts = [li.text];
      key = li.key;
    }
    // 正文那一格：有序号格（两格以上）时是第 2 格，否则第 1 格。标记只认这一格开头（#281 审查 🟡1 / 🟢3：写在建议格、序号格不算）
    const at = parts.length > 1 ? 1 : 0;
    const good = [];
    let bad = false;
    let inside = false;
    let elsewhere = false;
    parts.forEach((c, k) => {
      const m = readMarker(c);
      if (m && m.bad) bad = true;
      else if (m && k === at) good.push({ k, m });
      else if (m) elsewhere = true;
      else if (markerInside(c)) inside = true;
    });
    const text = clean(raw);
    const keyCell = parts.length > 1;
    if (keyCell) key = clean(parts[0]);
    const body = clean((keyCell ? parts.slice(1) : parts).map(clean).join(' | '));
    if (good.length !== 1 || elsewhere) {
      if (good.length + (elsewhere ? 1 : 0) > 1) problems.push({ line: no, why: '一条只能有一个标记' });
      else if (elsewhere) problems.push({ line: no, why: '标记要写在正文那一格开头（有序号格时是第 2 格，否则第 1 格），不能写在序号格、建议格' });
      else if (bad) problems.push({ line: no, why: '标记写错了（要写成【A 未修】这样：档位 A/B/C/D、一个半角空格、状态 未修/已修/不改）' });
      else if (inside) problems.push({ line: no, why: '标记要写在正文那一格（或列表项）的开头，不能写在中间' });
      else problems.push({ line: no, why: '没有档位和状态标记（正文那一格开头写【A 未修】这样的标记）' });
      items.push({ line: no, key, text, body, grade: '', state: '', title: '' });
      continue;
    }
    const { m } = good[0];
    items.push({ line: no, key, text, body, grade: m.grade, state: m.state, title: titleOf(m.rest) });
  }
  return { items, problems };
}

/** 遗留目录下所有 .md（相对仓库根，/ 分隔，按路径排序） */
export function leftoverFiles(root) {
  const base = join(root, LEFT_DIR);
  if (!existsSync(base)) return [];
  const out = [];
  const walk = (d) => {
    for (const n of readdirSync(d)) {
      const p = join(d, n);
      if (statSync(p).isDirectory()) walk(p);
      else if (n.toLowerCase().endsWith('.md')) out.push(relative(root, p).split(sep).join('/'));
    }
  };
  walk(base);
  return out.sort();
}

/**
 * 直接读某个 git 版本（ref）里的遗留文件，不看工作区（crm-leftover-board-gen#1：总表不再进仓库，`--print --ref origin/staging` 在任何分支上都能拿到
 * staging 上最新的总表）。文件挑法同 {@link leftoverFiles}：遗留目录下所有扩展名是 .md（不分大小写）的文件，按路径排序。
 */
export function filesAt(root, ref) {
  const git = (...a) => execFileSync('git', a, { cwd: root, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });
  const files = git('ls-tree', '-r', '--name-only', '-z', ref, '--', LEFT_DIR).split('\0')
    .filter((f) => f && f.toLowerCase().endsWith('.md')).sort();
  return { files, read: (f) => git('show', `${ref}:${f}`) };
}

/** 总表文件有没有被 git 跟踪（crm-leftover-board-gen#1 起不许再提交：每个 PR 都带着改，其余开着的 PR 就都要同步一次） */
export function boardTracked(root) {
  try {
    execFileSync('git', ['ls-files', '--error-unmatch', '--', BOARD], { cwd: root, stdio: 'ignore' });
    return true;
  } catch {
    return false;
  }
}

/** 模块名 = 遗留目录下第一层文件夹；直接放在遗留目录下的算"其他" */
export function moduleOf(file) {
  const rest = file.slice(LEFT_DIR.length + 1).split('/');
  return rest.length > 1 ? rest[0] : '其他';
}

/** 只留新加或改过的条目的问题：整行在 base 同一个文件里没有一模一样的（多重集合，一行旧的只抵一行；加了标记、哪怕写错了，也算改过） */
export function newOnly(problems, items, baseText) {
  const left = new Map();
  const byFile = new Map();
  for (const p of problems) {
    if (!byFile.has(p.file)) {
      const pool = new Map();
      for (const l of (baseText(p.file) || '').split('\n')) {
        const k = clean(l.endsWith('\r') ? l.slice(0, -1) : l);
        pool.set(k, (pool.get(k) || 0) + 1);
      }
      byFile.set(p.file, pool);
    }
  }
  for (const it of items) {
    const pool = byFile.get(it.file);
    if (!pool) continue;
    const k = it.text;
    const n = pool.get(k) || 0;
    if (n > 0) { pool.set(k, n - 1); left.set(`${it.file}:${it.line}`, true); }
  }
  return problems.filter((p) => !left.has(`${p.file}:${p.line}`));
}

/** 读整个遗留目录：返回 { items（带 file、module、fp）, problems（带 file） } */
export function collect(root, at = null) {
  const items = [];
  const problems = [];
  const files = at ? at.files : leftoverFiles(root);
  for (const file of files) {
    const r = parseFile(at ? at.read(file) : readFileSync(join(root, file), 'utf8'));
    const seen = new Map();
    for (const it of r.items) {
      const body = it.text;
      const h = createHash('sha1').update(file + '\n' + stripMarker(body)).digest('hex').slice(0, 12);
      const n = seen.get(h) || 0;
      seen.set(h, n + 1);
      items.push({ ...it, file, module: moduleOf(file), fp: n ? `${h}-${n}` : h });
    }
    for (const p of r.problems) problems.push({ ...p, file });
  }
  return { items, problems };
}

/** 去掉一行里所有合法标记（指纹按去掉标记后的原文算，迁移前后对得上） */
export function stripMarker(line) {
  let out = '';
  let i = 0;
  while (i < line.length) {
    if (line[i] === '【') {
      const m = readMarker(line.slice(i));
      if (m && !m.bad) {
        const close = line.indexOf('】', i);
        i = close + 1;
        while (line[i] === ' ') i++;
        continue;
      }
    }
    out += line[i];
    i++;
  }
  return out;
}

function csvField(s) {
  return '"' + String(s).split('"').join('""') + '"';
}

/** CSV：指纹、模块、文件、行号、序号或来源、正文前 60 字、档位、状态（已有标记的填上） */
export function toCsv(items) {
  const head = ['指纹', '模块', '文件', '行号', '序号或来源', '正文前60字', '档位', '状态'];
  const rows = items.map((it) => [it.fp, it.module, it.file, it.line, it.key, [...stripMarker(it.body)].slice(0, 60).join(''), it.grade, it.state]);
  return [head, ...rows].map((r) => r.map(csvField).join(',')).join('\n') + '\n';
}

function esc(s) {
  let out = '';
  for (let i = 0; i < s.length; i++) {
    if (s[i] === '\\' && s[i + 1] === '|') { out += '\\|'; i++; continue; }
    out += s[i] === '|' ? '\\|' : s[i];
  }
  return out;
}

function source(it) {
  const name = it.file.slice(LEFT_DIR.length + 1);
  const link = it.file.slice('项目索引/'.length);
  return `[${esc(name)}](${encodeURI(link)}) 第 ${it.line} 行${it.key ? `（${esc(it.key)}）` : ''}`;
}

/** 总表 Markdown；items 必须都有标记 */
export function board(items, { ref, sha, now, dirty }) {
  const out = [];
  const count = (g, s) => items.filter((it) => (!g || it.grade === g) && (!s || it.state === s)).length;
  out.push('# 遗留总表');
  out.push('<!-- 脚本生成，不进仓库：node scripts/check-leftover-board.mjs --print --ref origin/staging。条目改 项目索引/遗留/ 下的文件。 -->');
  out.push('');
  out.push(`生成于 ${ref} \`${sha}\`，${now} UTC${dirty ? '（工作区里的遗留文件和它有差别）' : ''}。共 ${items.length} 条：未修 ${count('', '未修')}、已修 ${count('', '已修')}、不改 ${count('', '不改')}。`);
  out.push('');
  out.push('| 档位 | 未修 | 已修 | 不改 |');
  out.push('|---|---|---|---|');
  for (const [g, name] of GRADES) out.push(`| ${g} ${name} | ${count(g, '未修')} | ${count(g, '已修')} | ${count(g, '不改')} |`);
  out.push(`| 合计 | ${count('', '未修')} | ${count('', '已修')} | ${count('', '不改')} |`);
  for (const [g, name] of GRADES) {
    const open = items.filter((it) => it.grade === g && it.state === '未修');
    out.push('');
    out.push(`## ${g} ${name}（未修 ${open.length}）`);
    const mods = [...new Set(open.map((it) => it.module))].sort();
    if (!mods.length) { out.push(''); out.push('没有。'); }
    for (const m of mods) {
      const rows = open.filter((it) => it.module === m);
      out.push('');
      out.push(`### ${m}（${rows.length}）`);
      out.push('| # | 标题 | 出处 |');
      out.push('|---|---|---|');
      rows.forEach((it, k) => out.push(`| ${k + 1} | ${esc(it.title)} | ${source(it)} |`));
    }
  }
  for (const s of ['已修', '不改']) {
    const rows = items.filter((it) => it.state === s);
    out.push('');
    out.push(`## ${s}（${rows.length}）`);
    out.push('<details><summary>展开</summary>');
    out.push('');
    out.push('| 档位 | 模块 | 标题 | 出处 |');
    out.push('|---|---|---|---|');
    for (const it of rows) out.push(`| ${it.grade} | ${esc(it.module)} | ${esc(it.title)} | ${source(it)} |`);
    out.push('');
    out.push('</details>');
  }
  return out.join('\n') + '\n';
}

/** 解析 CSV（RFC 4180：双引号包、两个双引号转义、字段里可以有逗号和换行）；去掉 BOM */
export function parseCsv(text) {
  const t = text.startsWith('\uFEFF') ? text.slice(1) : text;
  const rows = [];
  let row = [];
  let cur = '';
  let q = false;
  for (let i = 0; i < t.length; i++) {
    const c = t[i];
    if (q) {
      if (c === '"' && t[i + 1] === '"') { cur += '"'; i++; } else if (c === '"') q = false; else cur += c;
      continue;
    }
    if (c === '"') q = true;
    else if (c === ',') { row.push(cur); cur = ''; } else if (c === '\n' || c === '\r') {
      if (c === '\r' && t[i + 1] === '\n') i++;
      row.push(cur); rows.push(row); row = []; cur = '';
    } else cur += c;
  }
  if (cur !== '' || row.length) { row.push(cur); rows.push(row); }
  const head = rows.shift() || [];
  return rows.filter((r) => r.some((x) => x !== '')).map((r) => Object.fromEntries(head.map((h, k) => [h, r[k] ?? ''])));
}

/** 给一行写上标记：表格行写进正文那一格（有序号格时是第 2 格，否则第 1 格）开头的空白之后；列表项写在"- "、"1. "之后 */
export function addMarker(raw, mark) {
  if (isTableRow(raw) || (hasPipe(raw) && !listItem(raw))) {
    const n = cells(raw).length;
    const target = n > 1 ? 1 : 0;
    // 找到第 target 格的起点（跳过行首空白和行首竖线，按没转义的竖线数格子）
    let i = 0;
    while (raw[i] === ' ' || raw[i] === '\t') i++;
    if (raw[i] === '|') i++;
    for (let k = 0; k < target; i++) {
      if (raw[i] === '\\' && raw[i + 1] === '|') { i++; continue; }
      if (raw[i] === '|') k++;
    }
    while (raw[i] === ' ' || raw[i] === '\t') i++;
    return raw.slice(0, i) + mark + raw.slice(i);
  }
  const li = listItem(raw);
  const at = raw.length - li.text.length;
  let i = at;
  while (raw[i] === ' ') i++;
  return raw.slice(0, i) + mark + raw.slice(i);
}

/** --migrate 的核心（测试直接调；markWith 只给测试换成写错位置的版本，验自证）：返回 { problems: [文字], files: Map<相对路径, 新内容>, count } */
export function migrate(root, csvTexts, markWith = addMarker) {
  const problems = [];
  const want = new Map();
  for (const [name, text] of csvTexts) {
    for (const r of parseCsv(text)) {
      const fp = r['指纹'];
      if (!fp) { problems.push(`${name}：有一行没有指纹`); continue; }
      const mark = `【${r['档位']} ${r['状态']}】`;
      const m = readMarker(mark);
      if (!m || m.bad) { problems.push(`${name}：指纹 ${fp} 的档位 / 状态写错了（"${r['档位']}" / "${r['状态']}"）`); continue; }
      if (want.has(fp) && want.get(fp) !== mark) problems.push(`指纹 ${fp}：两处给的不一样（${want.get(fp)} / ${mark}）`);
      want.set(fp, mark);
    }
  }
  const { items } = collect(root);
  const used = new Set();
  const byFile = new Map();
  for (const it of items) {
    if (it.grade) { used.add(it.fp); continue; } // 已经标好的不动
    const mark = want.get(it.fp);
    if (!mark) { problems.push(`${it.file}:${it.line}：CSV 里没有这条（指纹 ${it.fp}）：${[...stripMarker(it.body)].slice(0, 40).join('')}`); continue; }
    used.add(it.fp);
    if (!byFile.has(it.file)) byFile.set(it.file, []);
    byFile.get(it.file).push({ line: it.line, mark });
  }
  for (const fp of want.keys()) if (!used.has(fp)) problems.push(`CSV 里的指纹 ${fp} 在仓库里找不到（条目改过字或删了）`);
  const files = new Map();
  let count = 0;
  for (const [file, marks] of byFile) {
    const before = readFileSync(join(root, file), 'utf8');
    const lines = before.split('\n');
    for (const { line, mark } of marks) {
      const raw = lines[line - 1];
      const cr = raw.endsWith('\r');
      const body = cr ? raw.slice(0, -1) : raw;
      lines[line - 1] = markWith(body, mark) + (cr ? '\r' : '');
      count++;
    }
    const after = lines.join('\n');
    // 自证：去掉标记后逐行和迁移前一样
    const a = after.split('\n').map(stripMarker);
    const b = before.split('\n');
    if (a.length !== b.length || a.some((l, k) => l !== b[k])) { problems.push(`${file}：去掉标记后和迁移前不一样，不写`); continue; }
    const re = parseFile(after);
    const marked = new Set(marks.map((x) => x.line));
    for (const p of re.problems) if (marked.has(p.line)) problems.push(`${file}:${p.line}：写上标记后还是不对：${p.why}`);
    files.set(file, after);
  }
  return { problems, files, count };
}

function report(problems) {
  for (const p of problems) console.error(`${p.file}:${p.line}：${p.why}`);
}

function arg(argv, name) {
  const k = argv.indexOf(name);
  return k >= 0 ? argv[k + 1] : undefined;
}

/** 命令行入口；返回退出码（测试直接调） */
export function main(argv, root = process.cwd(), log = console.log) {
  if (argv.includes('--migrate')) {
    const k = argv.indexOf('--migrate');
    const names = argv.slice(k + 1).filter((a) => !a.startsWith('--'));
    if (!names.length) { console.error('--migrate 后面要给分档 CSV'); return 2; }
    const r = migrate(root, names.map((n) => [n, readFileSync(n, 'utf8')]));
    if (r.problems.length) {
      for (const p of r.problems) console.error(p);
      console.error(`迁移没做：${r.problems.length} 处对不上（一个文件都没改）`);
      return 1;
    }
    for (const [file, text] of r.files) writeFileSync(join(root, file), text);
    log(`迁移完：${r.files.size} 个文件、${r.count} 条写上了标记；每个文件去掉标记后和迁移前逐行一样`);
    return 0;
  }
  const printing = argv.includes('--print');
  const printRef = arg(argv, '--ref') || 'origin/staging';
  const { items, problems } = collect(root, printing ? filesAt(root, printRef) : null);
  if (argv.includes('--list')) {
    const csv = toCsv(items);
    const out = arg(argv, '--out');
    if (out) { writeFileSync(out, '\uFEFF' + csv); log(`导出 ${items.length} 条到 ${out}`); }
    else process.stdout.write(csv);
    return 0;
  }
  if (argv.includes('--check')) {
    if (boardTracked(root)) {
      console.error(`${BOARD} 不许再提交（crm-leftover-board-gen#1）：总表改成随时生成——node scripts/check-leftover-board.mjs --print --ref origin/staging；`
        + '推到 staging 时 CI 把它写进这次运行的 Job Summary。合并时遇到"一边删、一边改"，一律 git rm 掉这个文件。');
      return 1;
    }
    const baseRef = arg(argv, '--base-ref');
    let found = problems;
    if (baseRef) {
      if (isRelease(baseRef, process.env.HEAD_REF)) { log(`遗留标记检查：${MAIN_SKIP}（--base-ref ${baseRef}，HEAD_REF=staging）`); return 0; }
      const show = (f) => {
        try { return execFileSync('git', ['show', `${baseRef}:${f}`], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }); } catch { return ''; }
      };
      execFileSync('git', ['rev-parse', '--verify', '--quiet', `${baseRef}^{commit}`], { cwd: root, stdio: 'ignore' });
      found = newOnly(problems, items, show);
      if (found.length < problems.length) log(`和 ${baseRef} 比没变的旧条目 ${problems.length - found.length} 处还没标，等迁移 PR 一次补齐`);
    }
    if (found.length) {
      report(found);
      console.error(`遗留标记检查没通过：${found.length} 处（共 ${items.length} 条）。写法见 scripts/check-leftover-board.mjs 文件头。`);
      return 1;
    }
    log(baseRef ? `遗留标记检查通过：和 ${baseRef} 比新加、改过的条目都有档位和状态（共 ${items.length} 条）` : `遗留标记检查通过：${items.length} 条，都有档位和状态`);
    return 0;
  }
  if (argv.includes('--write') || argv.includes('--print')) {
    if (problems.length) {
      report(problems);
      console.error(`有 ${problems.length} 处缺标记或写错，先改好再生成总表`);
      return 1;
    }
    const ref = printRef;
    const git = (...a) => execFileSync('git', a, { cwd: root, encoding: 'utf8' }).trim();
    const sha = git('rev-parse', '--short=8', ref);
    // --print 读的就是 ref 里的文件，不会有差别；--write 读工作区（本机看，文件不进仓库，.gitignore 里有）
    let dirty = false;
    if (!printing) {
      try { git('diff', '--quiet', ref, '--', LEFT_DIR); } catch { dirty = true; }
      if (!dirty && git('ls-files', '--others', '--exclude-standard', '--', LEFT_DIR)) dirty = true;
    }
    const now = arg(argv, '--now') || new Date().toISOString().slice(0, 16).replace('T', ' ');
    const name = arg(argv, '--name') || (ref.startsWith('origin/') ? ref.slice('origin/'.length) : ref);
    const md = board(items, { ref: name, sha, now, dirty });
    if (printing) process.stdout.write(md);
    else { writeFileSync(join(root, BOARD), md); log(`写好了 ${BOARD}（本机看，不进仓库）：${items.length} 条`); }
    return 0;
  }
  console.error('用法：--check | --list [--out 文件] | --print [--ref origin/staging] [--name 显示名] [--now 时间] | --write [--ref …] | --migrate 分档.csv …');
  return 2;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) process.exitCode = main(process.argv.slice(2));
