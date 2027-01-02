#!/usr/bin/env node
// 项目地图和项目索引的检查。不依赖任何库，Node 18 以上即可。
// 用法：在项目根目录执行  node scripts/check-project-index.mjs  （配置文件默认是根目录的 项目索引.config.json）
// 这是本公开仓库使用的版本，说明里只写它做哪些检查；npm test 和 CI 都会运行。
//
// 检查的内容：
//   ① 入口文件（CLAUDE.md、AGENTS.md）存在，并指向项目地图；项目地图指向项目索引
//   ② files.include 范围内的每个文件（git 跟踪的 + 新建还没提交的）都在索引里写过（用反引号包起来的完整路径）
//   ③ 索引里写到的路径都真实存在（含 * 或 < 的通配写法除外）
//   ④ lists：按配置从代码里提取名单（环境变量、数据库表、接口动作……），检查索引的对应章节都写了；
//      twoWay 为 true 时，章节第一列里写到的名字也必须还在代码里出现（防止写了已经删除的）
//   ⑤ external：文档放在别的仓库时，索引里写成 `<前缀>/路径`，
//      这些路径不在本仓库检查是否存在；项目地图和项目索引都必须提到这个仓库（前缀或 repo 名），保证新来的人知道去哪里找
//   ⑥ 禁放文件：内部资料不放进代码仓库，仓库里（git 跟踪的 + 新建还没提交的）文件路径命中 FORBIDDEN 就报错；
//      不带 / 的名字在路径里出现就算，带 / 的名字要是一整段文件夹；代码确实要用的，在配置 forbidden.allow 里写路径（可用 * 和 **）。
//      只看文件名，拦不住写在文件里的内容
//   ⑦ mapFixedLine（可选）：项目地图第 line 行必须逐字等于 text，地图里任何一行都不许匹配 forbid（正则）；
//      用来冻结版本行（crm #185：每个 PR 都往同一行累加版本说明，并行 PR 必然冲突），也防止把版本说明挪到别的行接着累加；
//      mapNumberedMax（可选）：[{ section: "## 标题", max }]，这一节顶格编号条目不许超过 max（不再在末尾追加编号）
//   ⑧ fragments（可选，crm-doc-split#2）：[{ dir, section, head }]——索引的某一节拆成了 dir 下按功能分开的小文件（scripts/split-index.mjs 搬的）：
//      小文件算索引的一部分（里面反引号写的路径照样算"写进了索引"、照样核"路径存在"）；小文件本身只要索引里写了它或它所在的目录就算写进索引；
//      索引里那一节只许留指向 dir 的表（别的表格行、### 小节都报：新内容写进小文件）；给了 head 的，每个小文件都要有这一行表头
//   ⑨ fileRows（可选，crm-doc-split#2，主会话定 A）：{ section, maxDesc }——"文件"那一节每行只写"这个文件是干什么的"，不再往行尾追加"（#PR）…"历史。
//      要 --base-ref（和目标分支比；不给就跳过这一条并提示）：新加的行说明不超过 maxDesc 个字、不许出现"（#数字）"或"（#PR号）"；
//      发版 PR（--base-ref 是 main、环境变量 HEAD_REF 是 staging）跳过这一条并打印理由（crm-doc-split-review#1 🔴1：内容在合进 staging 时已经查过）；
//      热修 PR（目标 main、来源不是 staging，Amos 2026-12-22 允许）照查、以 main 为基准（crm-doc-split#4）；HEAD_REF 在 CI 里是 github.head_ref，经 env 传；
//      目标分支已有的行（按第一格认）不许变长（超过 max(原长, maxDesc) 报），"（#数字）"的个数不许变多——旧内容保留，可以删短
//   ⑩ PR 号占位符："#" 紧跟 "PRNO" 出现在 .md 里：PR 阶段（环境变量 HEAD_REF 非空）只提醒，push 到 staging / main 的 CI 和本机直接跑算问题（crm-leftover#1）
import { readFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';

const ROOT = process.cwd();
const argv = process.argv.slice(2);
const baseAt = argv.indexOf('--base-ref');
const baseRef = baseAt >= 0 ? argv[baseAt + 1] : null;
const cfgPath = argv.find((a, i) => !a.startsWith('--') && i !== baseAt + 1) || '项目索引.config.json';
if (!existsSync(join(ROOT, cfgPath))) { console.error(`找不到配置文件 ${cfgPath}`); process.exit(2); }
const cfg = JSON.parse(readFileSync(join(ROOT, cfgPath), 'utf8'));
const MAP = cfg.map || '项目地图.md';
const INDEX = cfg.index || '项目索引.md';
const problems = [];
const external = (cfg.external || []).map((e) => (typeof e === 'string' ? { prefix: e } : e)).filter((e) => e.prefix);
const isExternal = (t) => external.some((e) => t.startsWith(e.prefix));
let scope = [];
const read = (f) => readFileSync(join(ROOT, f), 'utf8');
// ⑥ 禁放的名字
const FORBIDDEN = ['待办', '计划', '进度', '交接记录', '状态卡', '开发记录', '决定记录', '需求文档/', '市场/', '交付记录/', '测试报告/'];

// ① 入口
for (const f of [MAP, INDEX, ...(cfg.entry || ['CLAUDE.md', 'AGENTS.md'])]) if (!existsSync(join(ROOT, f))) problems.push(`缺少文件：${f}`);
if (problems.length) finish();
for (const f of cfg.entry || ['CLAUDE.md', 'AGENTS.md']) if (!read(f).includes(MAP)) problems.push(`${f} 没有指向 ${MAP}`);
if (!read(MAP).includes(INDEX)) problems.push(`${MAP} 没有指向 ${INDEX}`);
// ⑦ 冻结的地图行
if (cfg.mapFixedLine) {
  const { line, text, forbid } = cfg.mapFixedLine;
  const lines = read(MAP).split('\n');
  if (lines[line - 1] !== text) problems.push(`${MAP} 第 ${line} 行不是固定的那句（项目索引配置 mapFixedLine）：版本行已冻结，改了什么写在 PR 正文里，不改这一行`);
  if (forbid) {
    const re = new RegExp(forbid);
    lines.forEach((l, i) => { if (i !== line - 1 && re.test(l)) problems.push(`${MAP} 第 ${i + 1} 行又写了版本说明（匹配 ${forbid}）：版本行已冻结，不在地图里累加版本；要写第三方软件的版本就写成"Node 22""MySQL 8.4"，不用"版本：v…"`); });
  }
}
// ⑦ 编号条目封顶：某一节（到下一个"## "为止）顶格的"N. "编号条目最大号固定，新约定按主题写进已有条目下面，不再往后追加编号
for (const { section, max } of cfg.mapNumberedMax || []) {
  const lines = read(MAP).split('\n');
  const start = lines.indexOf(section);
  if (start < 0) { problems.push(`${MAP} 里找不到"${section}"这一节（项目索引配置 mapNumberedMax）`); continue; }
  for (let i = start + 1; i < lines.length && !lines[i].startsWith('## '); i++) {
    const m = /^(\d+)\. /.exec(lines[i]);
    if (m && Number(m[1]) > max) problems.push(`${MAP} 第 ${i + 1} 行新加了编号条目 ${m[1]}（"${section}"编号封顶 ${max}）：新约定写进所属主题的条目或小节下面，开头标"（#PR号）"，不再追加编号`);
  }
}
// ⑤ 外部仓库：地图和索引都要提到
for (const e of external) for (const f of [MAP, INDEX]) {
  const text = read(f);
  if (!text.includes(e.prefix.replace(/\/$/, '')) && !(e.repo && text.includes(e.repo))) problems.push(`${f} 没有提到存放内部文档的仓库 ${e.repo || e.prefix}（external）`);
}

const index = read(INDEX);
const ticks = (text) => [...text.matchAll(/`([^`\n]+)`/g)].map((m) => m[1]);

let files;
try {
  files = execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard'], { cwd: ROOT, encoding: 'utf8' }).split('\0').filter((f) => f && existsSync(join(ROOT, f)));
} catch { console.error('需要在 git 仓库里运行'); process.exit(2); }

// ⑧ 拆出去的小文件算索引的一部分
const fragments = (cfg.fragments || []).map((x) => ({ ...x, dir: x.dir.replace(/\/$/, '') }));
const fragFiles = files.filter((f) => f.endsWith('.md') && fragments.some((x) => f.startsWith(`${x.dir}/`)));
const indexTicks = ticks(index);
const written = new Set([...indexTicks, ...fragFiles.flatMap((f) => ticks(read(f)))]);
const fragCovered = (f) => indexTicks.some((t) => t === f || f.startsWith(`${t.replace(/\/$/, '')}/`) && fragments.some((x) => t.startsWith(x.dir)));
{
  const lines = index.split('\n');
  for (const x of fragments) {
    const start = lines.findIndex((l) => l.startsWith('## ') && l.includes(x.section));
    if (start < 0) { problems.push(`索引里找不到"${x.section}"这一节（项目索引配置 fragments）`); continue; }
    for (let i = start + 1; i < lines.length && !lines[i].startsWith('## '); i++) {
      const l = lines[i];
      if (/^#{3,} /.test(l)) problems.push(`${INDEX} 第 ${i + 1} 行：第"${x.section}"节已拆到 ${x.dir}/，这里不再写小节（${l.slice(0, 40)}）——写进 ${x.dir}/ 下对应的文件，或跑 node scripts/split-index.mjs 搬过去`);
      else if (/^\|/.test(l) && !/^\|(\s*:?-+:?\s*\|)+\s*$/.test(l) && !/^\|\s*(文件|目录)\s*\|/.test(l) && !new RegExp('^\\|\\s*`' + x.dir.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '/').test(l))
        problems.push(`${INDEX} 第 ${i + 1} 行：第"${x.section}"节已拆到 ${x.dir}/，这里只留指向表（${l.slice(0, 40)}）——写进 ${x.dir}/ 下对应的文件，或跑 node scripts/split-index.mjs 搬过去`);
    }
    if (x.head) for (const f of fragFiles.filter((f) => f.startsWith(`${x.dir}/`))) {
      if (!read(f).split('\n').includes(x.head)) problems.push(`${f} 缺表头"${x.head}"（${x.section}的小文件格式不变）`);
    }
  }
}

// ② 文件都写进了索引
const glob = (p) => new RegExp('^' + p.replace(/[.+^${}()|[\]\\]/g, '\\$&').replace(/\*\*\//g, '\u0001').replace(/\*\*/g, '\u0002').replace(/\*/g, '[^/]*').replace(/\u0001/g, '(.*/)?').replace(/\u0002/g, '.*') + '$');
const inc = (cfg.files?.include || []).map(glob), exc = (cfg.files?.exclude || []).map(glob);
scope = files.filter((f) => inc.some((r) => r.test(f)) && !exc.some((r) => r.test(f)));
for (const f of scope) if (!written.has(f) && !(fragFiles.includes(f) && fragCovered(f))) problems.push(`没有写进索引的文件：${f}`);

// ⑨ "文件"那一节每行只写这个文件是干什么的（和目标分支比）
if (cfg.fileRows) {
  const { section: fsec, maxDesc } = cfg.fileRows;
  const rowsOf = (text) => {
    const ls = text.split('\n');
    const st = ls.indexOf(fsec);
    const out = new Map();
    if (st < 0) return null;
    for (let i = st + 1; i < ls.length && !ls[i].startsWith('## '); i++) {
      const m = /^\|([^|]*[^|\s][^|]*)\|(.*?)\s*\|?\s*$/.exec(ls[i]);
      if (m && /`/.test(m[1]) && !out.has(m[1].trim())) out.set(m[1].trim(), { desc: m[2].trim(), line: i + 1 });
    }
    return out;
  };
  const PRTAG = /（#(\d+|PR号)）/g;
  const head = rowsOf(index);
  if (!head) problems.push(`索引里找不到"${fsec}"这一节（项目索引配置 fileRows）`);
  else if (!baseRef) console.log(`（没给 --base-ref，跳过"文件行只写干什么、不追加（#PR）历史"这一条；CI 会查）`);
  else if ((baseRef === 'main' || /^[^/]+\/main$/.test(baseRef)) && process.env.HEAD_REF === 'staging') console.log(`文件行检查：目标是 main、来源是 staging（发版 PR）：内容在合进 staging 时已经查过，跳过（--base-ref ${baseRef}，HEAD_REF=staging）`);
  else {
    let baseText = null;
    try { baseText = execFileSync('git', ['show', `${baseRef}:${INDEX}`], { cwd: ROOT, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 * 1024 * 1024 }); }
    catch { problems.push(`取不到 ${baseRef}:${INDEX}（先 git fetch）`); }
    const base = baseText === null ? null : rowsOf(baseText) || new Map();
    if (base) for (const [key, { desc, line }] of head) {
      const tags = (desc.match(PRTAG) || []).length;
      const b = base.get(key);
      if (!b) {
        if (tags) problems.push(`${INDEX} 第 ${line} 行（${key}）：新加的文件行不写"（#PR）…"历史，只写这个文件是干什么的；改了什么看 PR 正文和 git log`);
        if (desc.length > maxDesc) problems.push(`${INDEX} 第 ${line} 行（${key}）：新加的文件行说明 ${desc.length} 字，超过 ${maxDesc}：只写这个文件是干什么的，细节写进代码注释或 PR 正文`);
      } else {
        const bt = (b.desc.match(PRTAG) || []).length;
        if (tags > bt) problems.push(`${INDEX} 第 ${line} 行（${key}）：已有的文件行不再往后追加"（#PR）…"（${bt} → ${tags} 处）；旧内容保留，新的改动看 PR 正文和 git log`);
        if (desc.length > Math.max(b.desc.length, maxDesc)) problems.push(`${INDEX} 第 ${line} 行（${key}）：已有的文件行变长了（${b.desc.length} → ${desc.length} 字）；旧内容保留、可以删短，要改写成"干什么的"就别超过 ${maxDesc} 字`);
      }
    }
  }
}

// ⑥ 禁放文件
const allow = (cfg.forbidden?.allow || []).map(glob);
for (const f of files) {
  if (allow.some((r) => r.test(f))) continue;
  const hit = FORBIDDEN.find((n) => (n.endsWith('/') ? `/${f}`.includes(`/${n}`) : f.includes(n)));
  if (hit) problems.push(`禁放文件：${f} 命中"${hit}"（内部资料不放进代码仓库；确实是代码要用的，写进配置 forbidden.allow）`);
}

// ⑩ PR 号占位符（crm-leftover#1，#359 审查 crm-review#97 🟢3：项目地图里"（#PRNO）"合进 staging 了没人拦）：
//    .md 文件里出现 "#" 紧跟 "PRNO"（大小写不分）——PR 阶段（HEAD_REF 非空：CI 的 pull_request、pre-push-basic）只打印提醒，开了 PR 再换成真号；
//    HEAD_REF 为空（push 到 staging / main 的 CI、直接在本机跑）算问题。push 时已经合进去了，这一条只能事后拦、让下一次 staging CI 红；
//    合并前拦要靠合并队列（agents 仓库的 merge-queue，记在遗留 crm-leftover-1）
const PR_PLACEHOLDER = /#PRNO/i;
const placeholders = [];
for (const f of files) {
  if (!f.endsWith('.md')) continue;
  read(f).split('\n').forEach((l, i) => { if (PR_PLACEHOLDER.test(l)) placeholders.push(`${f}:${i + 1}`); });
}
if (placeholders.length) {
  const what = `PR 号占位符还没换成真号（${placeholders.join('、')}）`;
  if (process.env.HEAD_REF) console.log(`提醒：${what}——PR 阶段允许，合并前换掉（合进 staging 后 push 的 CI 会红）`);
  else problems.push(`${what}：换成 #<PR 号>`);
}

// ③ 写到的路径都存在
const dirs = new Set(files.map((f) => f.split('/')[0]).filter((d) => files.some((f) => f.startsWith(`${d}/`))));
for (const t of written) {
  if (/[*<\s]/.test(t) || isExternal(t)) continue;
  const looksLikePath = dirs.has(t.split('/')[0]) && t.includes('/') || (/^[^/]+\.[A-Za-z]+$/.test(t) && files.includes(t)) || /^[^/]+\.(md|json|ya?ml|toml)$/.test(t);
  if (looksLikePath && !existsSync(join(ROOT, t))) problems.push(`索引里写到的路径不存在：${t}${external.length ? `（在别的仓库里的，写成 \`${external[0].prefix}${t}\`）` : ''}`);
}

// ④ 名单
/** 取某一节：标题包含 title 的那一行，到下一个同级或更高级的标题 */
function section(title) {
  const lines = index.split('\n');
  const start = lines.findIndex((l) => /^#{2,4} /.test(l) && l.includes(title));
  if (start < 0) return null;
  const level = lines[start].match(/^#+/)[0].length;
  const end = lines.findIndex((l, i) => i > start && new RegExp(`^#{1,${level}} `).test(l));
  return lines.slice(start + 1, end < 0 ? undefined : end).join('\n');
}
const firstCol = (text) => text.split('\n').filter((l) => /^\|\s*`/.test(l)).flatMap((l) => ticks(l.split('|')[1]));
const sourceText = (sources) => files.filter((f) => sources.some((s) => glob(s).test(f) || f.startsWith(s.endsWith('/') ? s : `${s}/`) || f === s)).map(read).join('\n');
for (const l of cfg.lists || []) {
  const sec = section(l.section);
  if (sec === null) { problems.push(`索引里找不到"${l.section}"这一节（${l.name}）`); continue; }
  let text = sourceText(l.sources);
  if (l.within) text = [...text.matchAll(new RegExp(l.within, 'g'))].map((m) => m[1]).join('\n');
  const found = new Set(l.patterns.flatMap((p) => [...text.matchAll(new RegExp(p, 'g'))].map((m) => m[1])).filter((x) => !(l.ignore || []).includes(x)));
  const have = new Set(l.match === 'firstColumn' ? firstCol(sec) : ticks(sec));
  for (const x of found) if (!have.has(x)) problems.push(`${l.name}：代码里有 ${x}，索引的"${l.section}"没有写`);
  if (l.twoWay) {
    const tokenRe = l.token ? new RegExp(l.token) : null;
    for (const x of firstCol(sec)) {
      if (tokenRe && !tokenRe.test(x)) continue;
      const still = l.twoWay === 'word' ? new RegExp(`\\b${x.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(text) : found.has(x);
      if (!still) problems.push(`${l.name}：索引的"${l.section}"写了 ${x}，代码里已经没有了`);
    }
  }
}
finish();

function finish() {
  if (problems.length) {
    console.error(`项目索引检查没有通过（${problems.length} 处）。按下面的提示更新《${INDEX}》《${MAP}》：\n- ${problems.join('\n- ')}`);
    process.exit(1);
  }
  console.log(`项目索引检查通过：${scope.length} 个文件，${(cfg.lists || []).length} 类名单`);
  process.exit(0);
}
