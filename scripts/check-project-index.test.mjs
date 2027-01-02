// scripts/check-project-index.mjs 的测试（node --test scripts/）：在临时 git 仓库里起子进程跑脚本。
// 以前没有测试（D1 收尾加固起 scripts/check-checks.mjs 要求每个检查脚本都有测试和绕过组用例）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
const made = [];
test.after(() => made.forEach((d) => rmSync(d, { recursive: true, force: true })));

/** 临时仓库：入口、地图、索引、配置齐全，src/a.mjs 写进了索引；over 覆盖或加文件（值为 null 表示不建） */
function repo(over = {}, { add = true } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'pidx-'));
  made.push(dir);
  const files = {
    'CLAUDE.md': '读《项目地图.md》',
    'AGENTS.md': '读《项目地图.md》',
    '项目地图.md': '文件在《项目索引.md》',
    '项目索引.md': '| `src/a.mjs` | 示例 |\n',
    '项目索引.config.json': JSON.stringify({ files: { include: ['src/**', 'docs/**'] } }),
    'src/a.mjs': 'export {};\n',
    ...over,
  };
  for (const [f, c] of Object.entries(files)) {
    if (c === null) continue;
    mkdirSync(dirname(join(dir, f)), { recursive: true });
    writeFileSync(join(dir, f), c);
  }
  execFileSync('git', ['init', '-q'], { cwd: dir });
  if (add) execFileSync('git', ['add', '-A'], { cwd: dir });
  return dir;
}

/** 跑脚本：{ code, out }；env 覆盖环境变量（HEAD_REF 默认清空，和 push 时的 CI 一样） */
function run(dir, env = {}) {
  const r = spawnSync(process.execPath, [join(HERE, 'check-project-index.mjs')], { cwd: dir, encoding: 'utf8', env: { ...process.env, HEAD_REF: '', ...env } });
  return { code: r.status, out: `${r.stdout}${r.stderr}` };
}

test('都写了：通过', () => {
  const r = run(repo());
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /项目索引检查通过：1 个文件/);
});

test('绕过：只写了前缀、没用反引号、写在别的文件里——都不算写进索引', () => {
  for (const index of ['| `src/a` | 只写前缀 |\n', '| src/a.mjs | 没用反引号 |\n', '| `src/a.mjs ` | 末尾多空格 |\n']) {
    const r = run(repo({ '项目索引.md': index }));
    assert.equal(r.code, 1, index);
    assert.match(r.out, /没有写进索引的文件：src\/a\.mjs/, index);
  }
  const r = run(repo({ '项目索引.md': '空\n', '项目地图.md': '文件在《项目索引.md》\n`src/a.mjs`' }));
  assert.match(r.out, /没有写进索引的文件：src\/a\.mjs/);
});

test('绕过：新建还没 git add 的文件也要写进索引；禁放名字藏在子文件夹或文件名里也拦', () => {
  const dir = repo();
  writeFileSync(join(dir, 'src/b.mjs'), 'export {};\n');
  assert.match(run(dir).out, /没有写进索引的文件：src\/b\.mjs/);
  const r = run(repo({ 'docs/x/测试报告/r.md': 'x', 'src/开发记录.md': 'x', '项目索引.md': '| `src/a.mjs` | | `docs/x/测试报告/r.md` | `src/开发记录.md` |\n' }));
  assert.equal(r.code, 1);
  assert.match(r.out, /禁放文件：docs\/x\/测试报告\/r\.md/);
  assert.match(r.out, /禁放文件：src\/开发记录\.md/);
});

test('绕过：索引里写着已经删掉的文件、入口文件不指向地图——都拦', () => {
  const r = run(repo({ '项目索引.md': '| `src/a.mjs` | |\n| `src/gone.mjs` | 已删 |\n' }));
  assert.equal(r.code, 1);
  assert.match(r.out, /索引里写到的路径不存在：src\/gone\.mjs/);
  const r2 = run(repo({ 'AGENTS.md': '没有指向' }));
  assert.equal(r2.code, 1);
  assert.match(r2.out, /AGENTS\.md 没有指向 项目地图\.md/);
});

// ⑦ 版本行冻结（crm #185）
const FIXED = '- 只写当前状态。版本行冻结：看 PR 正文。';
const frozen = (map) => ({
  '项目地图.md': map,
  '项目索引.config.json': JSON.stringify({ files: { include: ['src/**', 'docs/**'] }, mapFixedLine: { line: 2, text: FIXED, forbid: '版本：v0\\.\\d+\\.\\d+' }, mapNumberedMax: [{ section: '## 4. 约定', max: 2 }] }),
});
test('版本行冻结：第 2 行是固定那句、别处没有版本说明 → 通过', () => {
  const r = run(repo(frozen(`# 地图\n${FIXED}\n文件在《项目索引.md》\nCI 用 Node 版本：v22，MySQL 版本：v8.4\n## 4. 约定\n1. 甲\n2. 乙\n    - （#185）新约定写在条目下面\n## 5. 别的\n3. 别的节的编号不管\n`)));
  assert.equal(r.code, 0, r.out);
});
test('绕过：改了冻结的版本行、在下一行接着写版本、把固定那句挪到别的行——都拦', () => {
  const changed = run(repo(frozen(`# 地图\n- 只写当前状态。版本：v0.9.118（新改动）上一版 …\n文件在《项目索引.md》\n`)));
  assert.equal(changed.code, 1, changed.out);
  assert.match(changed.out, /第 2 行不是固定的那句/);
  const below = run(repo(frozen(`# 地图\n${FIXED}\n- 版本：v0.9.118（新改动）\n文件在《项目索引.md》\n`)));
  assert.equal(below.code, 1, below.out);
  assert.match(below.out, /第 3 行又写了版本说明/);
  const moved = run(repo(frozen(`# 地图\n文件在《项目索引.md》\n${FIXED}\n`)));
  assert.equal(moved.code, 1, moved.out);
  assert.match(moved.out, /第 2 行不是固定的那句/);
});
test('绕过：第 4 节末尾接着追加编号条目（包括写在小节标题下面）——拦', () => {
  const tail = run(repo(frozen(`# 地图\n${FIXED}\n文件在《项目索引.md》\n## 4. 约定\n1. 甲\n2. 乙\n3. 新加的\n`)));
  assert.equal(tail.code, 1, tail.out);
  assert.match(tail.out, /第 7 行新加了编号条目 3/);
  const sub = run(repo(frozen(`# 地图\n${FIXED}\n文件在《项目索引.md》\n## 4. 约定\n1. 甲\n2. 乙\n### 其他\n10. 藏在小节里\n`)));
  assert.equal(sub.code, 1, sub.out);
  assert.match(sub.out, /编号条目 10/);
  const gone = run(repo(frozen(`# 地图\n${FIXED}\n文件在《项目索引.md》\n## 四、约定\n1. 甲\n`)));
  assert.equal(gone.code, 1, gone.out);
  assert.match(gone.out, /找不到"## 4\. 约定"这一节/);
});

// ---- ⑧ fragments、⑨ fileRows（crm-doc-split#2）
function runArgs(dir, args, head) {
  const env = { ...process.env };
  delete env.HEAD_REF;
  if (head !== undefined) env.HEAD_REF = head;
  const r = spawnSync(process.execPath, [join(HERE, 'check-project-index.mjs'), ...args], { cwd: dir, encoding: 'utf8', env });
  return { code: r.status, out: `${r.stdout}${r.stderr}` };
}
const FRAG_CFG = JSON.stringify({
  files: { include: ['src/**', '项目索引/**'] },
  fragments: [{ dir: '项目索引/问题/', section: '7. 问题索引', head: '| 症状 | 原因 | 现在的做法 |' }, { dir: '项目索引/遗留/', section: '9. 待办' }],
  fileRows: { section: '## 1. 文件', maxDesc: 20 },
});
const fragIndex = (s7 = '', s9 = '', s1 = '| `src/a.mjs` | 示例 |') => `## 1. 文件\n${s1}\n## 7. 问题索引\n| 文件 | 管什么 |\n|---|---|\n| \`项目索引/问题/资金.md\` | 资金 |\n${s7}## 9. 待办\n| 目录 | 管什么 |\n|---|---|\n| \`项目索引/遗留/资金\` | 资金 |\n${s9}## 10. 别的\n`;
const fragFiles = (over = {}) => ({
  '项目索引.config.json': FRAG_CFG,
  '项目索引.md': fragIndex(),
  '项目索引/问题/资金.md': '# 问题索引：资金\n| 症状 | 原因 | 现在的做法 |\n|---|---|---|\n| 出金卡住，见 `src/a.mjs` | 锁 | 先锁 |\n',
  '项目索引/遗留/资金/crm-x-1.md': '### crm-x#1 留下的\n- 一条\n',
  ...over,
});

test('拆出去的小文件：写了目录就算进索引、里面的路径照样核存在；两节只留指向表 → 通过', () => {
  const r = runArgs(repo(fragFiles()), []);
  assert.equal(r.code, 0, r.out);
  const gone = runArgs(repo(fragFiles({ '项目索引/问题/资金.md': '| 症状 | 原因 | 现在的做法 |\n| 见 `src/没有.mjs` | | |\n' })), []);
  assert.equal(gone.code, 1, gone.out);
  assert.match(gone.out, /路径不存在：src\/没有\.mjs/);
});

test('绕过：拆完又往第 7 节写问题行、往第 9 节写小节或零散行、小文件放在没写进索引的目录、问题文件丢了表头——都拦', () => {
  const row = runArgs(repo(fragFiles({ '项目索引.md': fragIndex('| 又一个问题 | 原因 | 做法 |\n') })), []);
  assert.equal(row.code, 1, row.out);
  assert.match(row.out, /7\. 问题索引"节已拆到 项目索引\/问题\//);
  const sub = runArgs(repo(fragFiles({ '项目索引.md': fragIndex('', '### crm-y#1 留下的\n- 一条\n') })), []);
  assert.equal(sub.code, 1, sub.out);
  assert.match(sub.out, /不再写小节/);
  const loose = runArgs(repo(fragFiles({ '项目索引.md': fragIndex('', '| #9 审查 | 内容 | 待补 |\n') })), []);
  assert.equal(loose.code, 1, loose.out);
  assert.match(loose.out, /只留指向表/);
  const stray = runArgs(repo(fragFiles({ '项目索引/遗留/新模块/crm-z-1.md': '- 一条\n' })), []);
  assert.equal(stray.code, 1, stray.out);
  assert.match(stray.out, /没有写进索引的文件：项目索引\/遗留\/新模块\/crm-z-1\.md/);
  const nohead = runArgs(repo(fragFiles({ '项目索引/问题/资金.md': '| 出金卡住 | 锁 | 先锁 |\n' })), []);
  assert.equal(nohead.code, 1, nohead.out);
  assert.match(nohead.out, /缺表头/);
});

/** 先把 base 版本提交成分支 base，再改成 head 版本（不提交） */
function based(baseIndex, headIndex) {
  const d = repo(fragFiles({ '项目索引.md': baseIndex }));
  execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-qm', 'base'], { cwd: d });
  execFileSync('git', ['branch', 'base'], { cwd: d });
  writeFileSync(join(d, '项目索引.md'), headIndex);
  return d;
}

test('文件行只写干什么：新行短、旧行删短 → 通过；不给 --base-ref 跳过并提示', () => {
  const base = fragIndex('', '', '| `src/a.mjs` | 示例（#12）很长很长很长很长很长很长很长的历史 |');
  const head = fragIndex('', '', '| `src/a.mjs` | 示例（#12）很长很长的历史 |\n| `src/b.mjs` | 新文件干什么的 |');
  const d = based(base, head);
  writeFileSync(join(d, 'src/b.mjs'), '');
  const r = runArgs(d, ['--base-ref', 'base']);
  assert.equal(r.code, 0, r.out);
  const skip = runArgs(d, []);
  assert.equal(skip.code, 0, skip.out);
  assert.match(skip.out, /没给 --base-ref，跳过/);
});

test('绕过：新行带（#PR）或（#PR号）、新行太长、旧行往后追加（#PR）、旧行变长、给不存在的 base——都拦', () => {
  const base = fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史 |');
  const cases = [
    ['新行带 #数字', '| `src/a.mjs` | 示例（#12）历史 |\n| `src/b.mjs` | 新（#99）的 |', /新加的文件行不写"（#PR）…"历史/],
    ['新行带 #PR号', '| `src/a.mjs` | 示例（#12）历史 |\n| `src/b.mjs` | 新（#PR号）的 |', /新加的文件行不写/],
    ['新行太长', '| `src/a.mjs` | 示例（#12）历史 |\n| `src/b.mjs` | 一二三四五六七八九十一二三四五六七八九十一 |', /超过 20/],
    ['旧行追加', '| `src/a.mjs` | 示例（#12）历史；（#13）又一段 |', /不再往后追加/],
    ['旧行变长', '| `src/a.mjs` | 示例（#12）历史，一二三四五六七八九十一二三四五六七八九十 |', /已有的文件行变长了/],
  ];
  for (const [name, s1, re] of cases) {
    const d = based(base, fragIndex('', '', s1));
    writeFileSync(join(d, 'src/b.mjs'), '');
    const r = runArgs(d, ['--base-ref', 'base']);
    assert.equal(r.code, 1, `${name}\n${r.out}`);
    assert.match(r.out, re, name);
  }
  const d = based(base, base);
  const nob = runArgs(d, ['--base-ref', 'nosuch']);
  assert.equal(nob.code, 1, nob.out);
  assert.match(nob.out, /取不到 nosuch/);
});

test('发版 PR（目标 main、来源 staging）：第 1 节文件行检查跳过并打印理由；热修 PR 和进 staging 的 PR 照查', () => {
  const base = fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史 |');
  const d = based(base, fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史；（#13）又一段 |'));
  execFileSync('git', ['branch', 'main', 'base'], { cwd: d });
  execFileSync('git', ['branch', 'staging', 'base'], { cwd: d });
  const release = runArgs(d, ['--base-ref', 'main'], 'staging');
  assert.equal(release.code, 0, release.out);
  assert.match(release.out, /目标是 main、来源是 staging（发版 PR）：内容在合进 staging 时已经查过/);
  const hotfix = runArgs(d, ['--base-ref', 'main'], 'claude/hotfix-x');
  assert.equal(hotfix.code, 1, hotfix.out);
  assert.match(hotfix.out, /不再往后追加/);
  const st = runArgs(d, ['--base-ref', 'staging'], 'claude/dev-x');
  assert.equal(st.code, 1, st.out);
  assert.match(st.out, /不再往后追加/);
});

test('绕过：目标是 main 但没给来源、来源只是像 staging（staging-x、origin/staging）——照查', () => {
  const base = fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史 |');
  const d = based(base, fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史；（#13）又一段 |'));
  execFileSync('git', ['branch', 'main', 'base'], { cwd: d });
  for (const head of [undefined, '', 'staging-x', 'origin/staging']) {
    const r = runArgs(d, ['--base-ref', 'main'], head);
    assert.equal(r.code, 1, `${head}\n${r.out}`);
    assert.match(r.out, /不再往后追加/, String(head));
  }
});

test('绕过：base 名字只是带 main（mainline、x/main-1）——照查', () => {
  const base = fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史 |');
  const d = based(base, fragIndex('', '', '| `src/a.mjs` | 示例（#12）历史；（#13）又一段 |'));
  for (const b of ['mainline', 'main-1']) execFileSync('git', ['branch', b, 'base'], { cwd: d });
  for (const ref of ['mainline', 'main-1']) {
    const r = runArgs(d, ['--base-ref', ref], 'staging');
    assert.equal(r.code, 1, `${ref}\n${r.out}`);
    assert.match(r.out, /不再往后追加/, ref);
  }
});

test('PR 号占位符（crm-leftover#1，#359 审查 crm-review#97 🟢3）：push / 本机直接跑报错；PR 阶段（HEAD_REF 非空）只提醒、照样通过', () => {
  const ph = '#' + 'PRNO';
  const dir = repo({ '项目地图.md': `文件在《项目索引.md》\n- （${ph}）新约定` });
  let r = run(dir);
  assert.equal(r.code, 1, r.out);
  assert.match(r.out, /PR 号占位符还没换成真号（项目地图\.md:2）/);
  r = run(dir, { HEAD_REF: 'claude/x' });
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /提醒：PR 号占位符还没换成真号（项目地图\.md:2）——PR 阶段允许，合并前换掉/);
  // 换成真号就过
  assert.equal(run(repo({ '项目地图.md': '文件在《项目索引.md》\n- （#359）新约定' })).code, 0);
});

test('绕过：占位符换大小写、写在索引的小文件 / 别的 .md / 还没 git add 的 .md 里，都报；.md 以外（脚本里的说明）不管', () => {
  for (const [f, c] of [['项目索引.md', '| `src/a.mjs` | 示例（#prno）|\n'], ['docs/x.md', '（#PrNo）'], ['项目索引/问题/y.md', '见 #PRNO']]) {
    const over = { [f]: f === '项目索引.md' ? c : c };
    if (f !== '项目索引.md') over['项目索引.md'] = `| \`src/a.mjs\` | 示例 |\n| \`${f}\` | 说明 |\n`;
    const r = run(repo(over));
    assert.equal(r.code, 1, `${f}：${r.out}`);
    assert.match(r.out, new RegExp(`PR 号占位符还没换成真号（${f.replace(/\./g, '\\.')}:`), f);
  }
  const dir = repo({}, { add: false });
  writeFileSync(join(dir, 'docs-new.md'), '#' + 'PRNO');
  assert.match(run(dir).out, /PR 号占位符还没换成真号（docs-new\.md:1）/);
  assert.equal(run(repo({ 'src/a.mjs': "export const X = '#PRNO';\n" })).code, 0, '.md 以外不管');
});
