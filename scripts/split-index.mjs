#!/usr/bin/env node
// 把《项目索引》第 7 节（问题索引）和第 9 节（待办）搬进按功能分开的小文件（crm-doc-split#2，主会话 12-30 批准方案）。
// 目的：减少并行 PR 在同一处追加造成的合并冲突。
//
// 用法（在项目根目录）：
//   node scripts/split-index.mjs                      搬：第 7、9 节里现有的内容全部搬进 项目索引/问题/、项目索引/遗留/，两节只留指向表。
//                                                     可以重复跑：以后谁在合 staging 时又往这两节写了东西，再跑一次就搬走（追加到对应文件末尾）。
//   node scripts/split-index.mjs --verify --base-ref origin/staging
//                                                     自证"一条不丢"：base 上第 7、9 节还有内容（即这是搬家的那个 PR）时，
//                                                     base 两节的每一行（多重集合，不只比行数）都必须原样出现在 head 的小文件或两节里，
//                                                     head 小文件里也不许多出 base 没有的行（生成的标题、表头、说明行除外）。base 上已经搬过就跳过。
//                                                     发版 PR（目标是 main、来源是 staging）时跳过：内容在合进 staging 时已经查过（crm-doc-split-review#1 🔴1）。
//                                                     来源由环境变量 HEAD_REF 给（CI 里是 github.head_ref，经 env 传）；热修 PR（目标 main、来源不是 staging，
//                                                     Amos 2026-12-22 允许）照查、以 main 为基准（crm-doc-split#4，复审 🟡1）。没有别的开关。
//
// 分到哪个模块：按整行（第 9 节按整个 ### 小节）里的关键词打分，分高的赢，同分按 MODULES 的先后；一个都没命中进"其他"。
// 分错了不影响"不丢"，事后人工挪到对的文件即可（挪行不算改内容）。
import { readFileSync, writeFileSync, existsSync, mkdirSync, readdirSync } from 'node:fs';
import { join, dirname, resolve } from 'node:path';
import { execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

export const INDEX = '项目索引.md';
export const PROBLEM_DIR = '项目索引/问题';
export const LEFT_DIR = '项目索引/遗留';
export const S7 = '## 7. 问题索引';
export const S9 = '## 9. 待办（审查提出、这次没做）';
export const PROBLEM_HEAD = ['| 症状 | 原因 | 现在的做法 |', '|---|---|---|'];
export const LEFT_HEAD = ['| 来源 | 内容 | 现在 |', '|---|---|---|'];
/** 小文件里的这一行以后是从索引搬来的原文（之前是生成的标题和说明） */
export const MARK = '<!-- split-index：这一行以下是原文 -->';

/** 模块：文件名、管什么（指向表里的说明）、关键词（小写比较） */
export const MODULES = [
  { name: '资金', what: '钱包、入金、出金、划转、互转、提佣、资金单、对账', words: ['fund', 'wallet', 'withdraw', 'deposit', 'transfer', 'topup', '资金', '钱包', '入金', '出金', '划转', '互转', '提佣', '冻结', '解冻', '对账'] },
  { name: '返佣与IB', what: '返佣方案、算佣、日结、IB 树和申请、推广链接', words: ['rebate', 'commission', 'settle', 'ibtree', 'ib_', '返佣', '佣金', '算佣', '日结', 'ib ', 'ib 申请', '上级', '方案', '推广'] },
  { name: 'MT5同步与网关', what: 'MT5 同步、网关、模拟器、成交拉取、时钟取样', words: ['mt5', 'mtsync', 'mt_', 'gateway', 'mt-gateway', 'mt5-sim', '网关', '模拟器', '同步', '成交', 'deal', '品种', '用户组'] },
  { name: '客户与门户', what: '客户档案、注册、KYC、门户页面', words: ['portal', 'customer', 'kyc', '门户', '客户', '注册', '认证', '证件'] },
  { name: '后台登录与权限', what: '后台登录、员工、角色权限、数据范围、审批中心、审计', words: ['admin', 'staff', 'approval', 'audit', 'totp', 'datascope', '后台', '登录', '员工', '权限', '角色', '审批', '审计', '超管', '会话'] },
  { name: '通知与提醒', what: '邮件、站内信、通知模板、提醒收件人', words: ['mail', 'notify', 'alert', 'template', '邮件', '站内信', '通知', '提醒', '模板', '收件人'] },
  { name: '部署运维与恢复', what: '部署脚本、测试服、生产机、备份恢复、演示数据', words: ['deploy', 'restore', 'backup', 'demo', 'nginx', 'docker', 'crm update', 'sim-restore', '部署', '恢复', '备份', '测试服', '生产', '上线', '镜像', '演示'] },
  { name: 'CI与测试设施', what: 'CI、e2e、单元测试、arch 机器检查、锁顺序、残留行', words: ['ci ', 'ci）', 'ci，', 'e2e', 'playwright', 'vitest', 'surefire', 'arch', 'lockorder', 'leftover', 'sharedrows', 'mutate', '变异', '用例', '机器检查', '锁顺序', '规则 1', '残留', '本机'] },
];
export const OTHER = { name: '其他', what: '归不进上面任何一类的', words: [] };

/** 按小节标题指定模块（关键词分不准的几节，人工定） */
export const OVERRIDES = [
  ['规则 18 存量', 'CI与测试设施'],
  ['上线前必须处理（规则 15 存量）', 'CI与测试设施'],
  ['#188 审查留下的', 'CI与测试设施'],
  ['crm-proto-gap#1 第 3 项', '后台登录与权限'],
  ['crm-demo-env#1', '部署运维与恢复'],
  ['crm-deal-conflict', '返佣与IB'],
  ['crm-proto-gap#1 第 1 项', '客户与门户'],
  ['#183 审查留下的', '资金'],
  ['crm-portal-logout-race', '客户与门户'],
];
export function classifyBlock(head, text) {
  const h = head.replace(/^#+\s*/, '');
  const o = OVERRIDES.find(([p]) => h.startsWith(p) || h.includes(p));
  if (o) return MODULES.find((m) => m.name === o[1]);
  return classify(text);
}

export function classify(text) {
  const t = text.toLowerCase();
  let best = OTHER, score = 0;
  for (const m of MODULES) {
    let s = 0;
    for (const w of m.words) {
      let i = t.indexOf(w);
      while (i >= 0) { s++; i = t.indexOf(w, i + w.length); }
    }
    if (s > score) { best = m; score = s; }
  }
  return best;
}

/** 取一节：从标题行到下一个"## "（不含）。返回 { start, end }（行号，start 是标题行） */
export function sectionRange(lines, title) {
  const start = lines.indexOf(title);
  if (start < 0) return null;
  let end = start + 1;
  while (end < lines.length && !lines[end].startsWith('## ')) end++;
  return { start, end };
}

const isRow = (l) => l.startsWith('|');
const isPointer = (l, dir) => new RegExp('^\\|\\s*`' + dir.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '/').test(l);

/** 第 7 节里要搬的行：表格数据行（表头、分隔、指向表除外） */
export function problemRows(body) {
  return body.filter((l) => isRow(l) && l !== PROBLEM_HEAD[0] && l !== PROBLEM_HEAD[1] && !isPointer(l, PROBLEM_DIR) && !/^\|\s*文件\s*\|/.test(l) && !/^\|(-+\|)+$/.test(l));
}

/** 第 9 节拆成：开头的表格行（不在任何 ### 小节里的）、### 小节（标题 + 内容，到下一个 ### 为止） */
export function leftParts(body) {
  const loose = [], blocks = [];
  let cur = null;
  for (const l of body) {
    if (l.startsWith('### ')) { cur = { head: l, lines: [l] }; blocks.push(cur); continue; }
    if (cur) { cur.lines.push(l); continue; }
    if (isRow(l) && !isPointer(l, LEFT_DIR) && l !== LEFT_HEAD[0] && l !== LEFT_HEAD[1] && !/^\|\s*目录\s*\|/.test(l) && !/^\|(-+\|)+$/.test(l)) loose.push(l);
  }
  for (const b of blocks) while (b.lines.length && b.lines[b.lines.length - 1].trim() === '') b.lines.pop();
  return { loose, blocks };
}

const FORBIDDEN_IN_NAME = ['待办', '计划', '进度', '交接记录', '状态卡', '开发记录', '决定记录'];
/** 小节标题 → 文件名：有任务号用任务号（crm-xxx#1 → crm-xxx-1），没有就取标题前面一段；去掉禁放词和不能进文件名的字符 */
export function slug(head) {
  const h = head.replace(/^#+\s*/, '');
  const task = /crm-[a-z0-9-]+#\d+/.exec(h);
  let s;
  if (task) {
    s = task[0].replace('#', '-');
    const item = /第\s*(\d+)\s*项/.exec(h);
    if (item) s += `-第${item[1]}项`;
  } else {
    const pr = /^#(\d+)\s*审查/.exec(h);
    s = pr ? `pr${pr[1]}-审查` : h.split('（')[0].trim();
  }
  for (const w of FORBIDDEN_IN_NAME) s = s.split(w).join('');
  return s.replace(/[\\/:*?"<>|`\s#]+/g, '-').replace(/-+/g, '-').replace(/^-|-$/g, '').slice(0, 60) || '未命名';
}

function problemFile(m) { return `${PROBLEM_DIR}/${m.name}.md`; }
function problemPreamble(m) {
  return [`# 问题索引：${m.name}（${m.what}）`, '', '做类似需求前先查这里；同样的问题不要出现第二次。每行：症状 → 原因 → 现在的做法（出处）。新行插到同主题的行旁边，不往表尾追加；分不清归哪个文件就写进关系最大的那个。', '', MARK, ...PROBLEM_HEAD];
}
function leftPreamble(title) {
  return [`<!-- 遗留（项目索引第 9 节）：${title}。一个派工一个文件；审查留下的写进被审那个任务的文件 -->`, MARK];
}

function readText(root, f) { return readFileSync(join(root, f), 'utf8'); }
function write(root, f, text) { mkdirSync(dirname(join(root, f)), { recursive: true }); writeFileSync(join(root, f), text); }

export function pointer7() {
  return [
    S7,
    `已拆成按功能分开的小文件（crm-doc-split#2）：做类似需求前先到对应文件里查；新问题写进对应文件、插到同主题的行旁边。这一节只放下面这张表，不再写问题行（\`scripts/check-project-index.mjs\` 会查）。`,
    '| 文件 | 管什么 |',
    '|---|---|',
    ...[...MODULES, OTHER].map((m) => `| \`${problemFile(m)}\` | ${m.what} |`),
    '',
  ];
}
export function pointer9() {
  return [
    S9,
    `已拆成按功能分开的小文件（crm-doc-split#2）：一个派工一个文件，写在 \`${LEFT_DIR}/<模块>/<任务号>.md\`（任务号里的 # 换成 -，例如 crm-xxx-1.md），审查留下的写进被审那个任务的文件；以前不在小节里的零散条目在各模块的 零散.md。这一节只放下面这张表，不再写条目（\`scripts/check-project-index.mjs\` 会查）。`,
    '| 目录 | 管什么 |',
    '|---|---|',
    ...[...MODULES, OTHER].map((m) => `| \`${LEFT_DIR}/${m.name}\` | ${m.what} |`),
    '',
  ];
}

/** 搬：返回 { moved: { 问题: n, 遗留零散: n, 遗留小节: n }, report: [...] }。dry 为 true 时只算不写 */
export function split(root, { dry = false } = {}) {
  const text = readText(root, INDEX);
  const lines = text.split('\n');
  const r7 = sectionRange(lines, S7), r9 = sectionRange(lines, S9);
  if (!r7 || !r9) throw new Error(`${INDEX} 里找不到"${S7}"或"${S9}"`);
  const body7 = lines.slice(r7.start + 1, r7.end), body9 = lines.slice(r9.start + 1, r9.end);
  const rows = problemRows(body7);
  const { loose, blocks } = leftParts(body9);
  const report = [];
  const files = new Map(); // path → lines to append (post-MARK content)
  const preambles = new Map();
  const add = (f, pre, ls) => { if (!files.has(f)) { files.set(f, []); preambles.set(f, pre); } files.get(f).push(...ls); };
  for (const row of rows) {
    const m = classify(row);
    add(problemFile(m), problemPreamble(m), [row]);
    if (m === OTHER) report.push(`问题 → 其他：${row.slice(0, 80)}`);
  }
  for (const row of loose) {
    const m = classify(row);
    add(`${LEFT_DIR}/${m.name}/零散.md`, [...leftPreamble(`${m.name} 零散条目`), ...LEFT_HEAD], [row]);
    if (m === OTHER) report.push(`遗留零散 → 其他：${row.slice(0, 80)}`);
  }
  const used = new Set();
  for (const b of blocks) {
    const m = classifyBlock(b.head, b.lines.join('\n'));
    let base = slug(b.head), name = base, n = 2;
    while (used.has(`${m.name}/${name}`) || (!files.has(`${LEFT_DIR}/${m.name}/${name}.md`) && existsSync(join(root, LEFT_DIR, m.name, `${name}.md`)) && false)) name = `${base}-${n++}`;
    used.add(`${m.name}/${name}`);
    const f = `${LEFT_DIR}/${m.name}/${name}.md`;
    add(f, leftPreamble(b.head.replace(/^#+\s*/, '')), existsSync(join(root, f)) ? ['', ...b.lines] : b.lines);
    report.push(`遗留小节 → ${f}`);
  }
  if (!dry) {
    for (const [f, ls] of files) {
      const p = join(root, f);
      if (existsSync(p)) {
        const old = readFileSync(p, 'utf8').replace(/\n+$/, '');
        write(root, f, `${old}\n${ls.join('\n')}\n`);
      } else {
        write(root, f, `${[...preambles.get(f), ...ls].join('\n')}\n`);
      }
    }
    // 两节换成指向表（只在还没换过时换；换过就只删掉新写进来的内容）
    const out = [...lines.slice(0, r7.start), ...pointer7(), ...lines.slice(r7.end, r9.start), ...pointer9(), ...lines.slice(r9.end)];
    write(root, INDEX, out.join('\n'));
  }
  return { moved: { 问题: rows.length, 遗留零散: loose.length, 遗留小节: blocks.length }, files: [...files.keys()], report };
}

/** 取小文件里 MARK 以下的行（原文） */
export function fragmentLines(root) {
  const out = [];
  for (const dir of [PROBLEM_DIR, LEFT_DIR]) {
    const walk = (d) => {
      if (!existsSync(join(root, d))) return;
      for (const e of readdirSync(join(root, d), { withFileTypes: true })) {
        const p = `${d}/${e.name}`;
        if (e.isDirectory()) walk(p);
        else if (e.name.endsWith('.md')) {
          const ls = readFileSync(join(root, p), 'utf8').split('\n');
          const i = ls.indexOf(MARK);
          if (i >= 0) out.push(...ls.slice(i + 1));
        }
      }
    };
    walk(dir);
  }
  return out;
}

/** 两节里"内容"的行：去掉空行、标题行、生成的表头 / 分隔 / 指向表 / 说明 */
const GENERATED = new Set([PROBLEM_HEAD[0], LEFT_HEAD[0], '|---|---|', '| 文件 | 管什么 |', '| 目录 | 管什么 |']);
export function contentLines(ls) {
  return ls.filter((l) => l.trim() !== '' && !GENERATED.has(l) && !/^\|(-+\|)+$/.test(l) && !isPointer(l, PROBLEM_DIR) && !isPointer(l, LEFT_DIR) && !l.startsWith('已拆成按功能分开的小文件'));
}

function multiset(ls) { const m = new Map(); for (const l of ls) m.set(l, (m.get(l) || 0) + 1); return m; }
function diff(a, b) { const out = []; for (const [l, n] of a) { const k = n - (b.get(l) || 0); for (let i = 0; i < k; i++) out.push(l); } return out; }

/** 自证一条不丢。返回问题列表（空 = 通过）；base 上已经搬过返回 null（跳过） */
/** 目标分支是不是 main（--base-ref 写成 main 或 <远端>/main）。发版 PR 的两条和目标分支比的检查跳过 */
export function targetsMain(baseRef) {
  return baseRef === 'main' || /^[^/]+\/main$/.test(String(baseRef));
}
export const MAIN_SKIP = '目标是 main、来源是 staging（发版 PR）：内容在合进 staging 时已经查过，跳过';
/** 发版 PR：目标是 main 且来源分支正好是 staging（热修 PR 不跳过） */
export function isRelease(baseRef, headRef) {
  return targetsMain(baseRef) && headRef === 'staging';
}

const INTRO7 = '做类似需求前先查这里；同样的问题不要出现第二次。每行：症状 → 原因 → 现在的做法（出处）。';
/** 已经拆过的两节（有指向表）里，说明行和指向表以外的行。没拆过的节返回 []（由逐行比对来管） */
export function strayInSplit(lines, r7, r9) {
  const out = [];
  for (const [r, d] of [[r7, PROBLEM_DIR], [r9, LEFT_DIR]]) {
    const body = lines.slice(r.start + 1, r.end);
    if (!body.some((l) => isPointer(l, d))) continue;
    out.push(...contentLines(body).filter((l) => l !== INTRO7));
  }
  return out;
}
const strayMsg = (side, l) => `${side} 的 ${INDEX} 第 7 / 9 节已经拆过，只许放"已拆成……"说明和指向表，多了一行：${l.slice(0, 120)}——新的写法说明写进项目地图，条目写进小文件（crm-leftover-board#3#2：这种行会让以后每个 PR 的自证不再跳过、逐行比对全红）`;

export function verify(root, baseText, headText = readText(root, INDEX)) {
  const bl = baseText.split('\n');
  const b7 = sectionRange(bl, S7), b9 = sectionRange(bl, S9);
  if (!b7 || !b9) return [`base 上的 ${INDEX} 找不到第 7 / 第 9 节`];
  const hl = headText.split('\n');
  const h7 = sectionRange(hl, S7), h9 = sectionRange(hl, S9);
  if (!h7 || !h9) return [`head 上的 ${INDEX} 找不到第 7 / 第 9 节`];
  // 已拆过的两节里多出说明以外的行：直接报这一行（不然 base 带上它以后不再跳过，逐行比对报几百行"多了"）
  const stray = [...strayInSplit(bl, b7, b9).map((l) => strayMsg('base', l)), ...strayInSplit(hl, h7, h9).map((l) => strayMsg('head', l))];
  if (stray.length) return stray;
  const baseContent = contentLines([...bl.slice(b7.start + 1, b7.end), ...bl.slice(b9.start + 1, b9.end)]);
  // base 两节里只剩说明行（已搬过）：跳过
  const intro7 = INTRO7;
  if (baseContent.filter((l) => l !== intro7).length === 0) return null;
  const headContent = [...contentLines([...hl.slice(h7.start + 1, h7.end), ...hl.slice(h9.start + 1, h9.end)]), ...contentLines(fragmentLines(root))];
  const B = multiset(baseContent.filter((l) => l !== intro7)), H = multiset(headContent);
  const lost = diff(B, H), extra = diff(H, B);
  const problems = [];
  for (const l of lost) problems.push(`丢了（base 第 7 / 9 节有，head 的小文件和两节里没有）：${l.slice(0, 120)}`);
  for (const l of extra) problems.push(`多了（head 的小文件里有，base 第 7 / 9 节没有）：${l.slice(0, 120)}`);
  if (!problems.length) console.log(`一条不丢：base 第 7、9 节 ${baseContent.length - (baseContent.includes(intro7) ? 1 : 0)} 行内容，head 小文件里逐行都在（多重集合相等）`);
  return problems;
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const root = process.cwd();
  const args = process.argv.slice(2);
  if (args.includes('--verify')) {
    const i = args.indexOf('--base-ref');
    const ref = i >= 0 ? args[i + 1] : null;
    if (!ref) { console.error('要给 --base-ref'); process.exit(2); }
    if (isRelease(ref, process.env.HEAD_REF)) { console.log(`拆分自证：${MAIN_SKIP}（--base-ref ${ref}，HEAD_REF=staging）`); process.exit(0); }
    let baseText;
    try { baseText = execFileSync('git', ['show', `${ref}:${INDEX}`], { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 64 * 1024 * 1024 }); }
    catch { console.error(`取不到 ${ref}:${INDEX}（先 git fetch）`); process.exit(2); }
    const p = verify(root, baseText);
    if (p === null) { console.log(`${ref} 上第 7、9 节已经拆过，跳过`); process.exit(0); }
    if (p.length) { console.error(`拆分自证没有通过（${p.length} 处）：\n- ${p.join('\n- ')}`); process.exit(1); }
    process.exit(0);
  }
  const r = split(root, { dry: args.includes('--dry-run') });
  console.log(`搬了：问题 ${r.moved.问题} 行、遗留零散 ${r.moved.遗留零散} 行、遗留小节 ${r.moved.遗留小节} 个，写了 ${r.files.length} 个文件`);
  for (const l of r.report) console.log(`  ${l}`);
}
