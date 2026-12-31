// scripts/split-index.mjs 的测试（crm-doc-split#2）：在临时目录里造一份小的项目索引，搬、重复搬、自证。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, readFileSync, existsSync, appendFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { split, verify, classify, slug, MARK, S7, S9 } from './split-index.mjs';

const made = [];
test.after(() => made.forEach((d) => rmSync(d, { recursive: true, force: true })));

const ORIGINAL = [
  '# 项目索引',
  '## 1. 文件',
  '| `a.mjs` | 示例 |',
  '',
  S7,
  '做类似需求前先查这里；同样的问题不要出现第二次。每行：症状 → 原因 → 现在的做法（出处）。',
  '| 症状 | 原因 | 现在的做法 |',
  '|---|---|---|',
  '| 出金单卡在待审核 | 钱包锁顺序 | 先锁钱包 |',
  '| 门户注册后没回原页 | 路由丢了 state | 带上 from |',
  '| 门户注册后没回原页 | 路由丢了 state | 带上 from |',
  '| 天气不好 | 不知道 | 未查到 |',
  '',
  '## 8. 别的',
  '不动',
  '',
  S9,
  '| 来源 | 内容 | 现在 |',
  '|---|---|---|',
  '| #1 审查 | e2e 用例没变异 | 待补 |',
  '',
  '### crm-funds-list#1 留下的（门户，C166）',
  '- 资金记录页没有"正在核对"',
  '',
  '#### 已修',
  '- 划转冻结写错',
  '',
  '### #183 审查留下的（低风险）',
  '1. 后台登录页手机上挤',
  '',
  '## 10. 列表组件',
  '不动',
].join('\n');

function dir(text = ORIGINAL) {
  const d = mkdtempSync(join(tmpdir(), 'split-'));
  made.push(d);
  mkdirSync(d, { recursive: true });
  writeFileSync(join(d, '项目索引.md'), text);
  return d;
}

test('搬：问题按模块进文件、两节只留指向表；第 9 节一个小节一个文件，零散的表格行进模块的 零散.md', () => {
  const d = dir();
  const r = split(d);
  assert.deepEqual(r.moved, { 问题: 4, 遗留零散: 1, 遗留小节: 2 });
  const fund = readFileSync(join(d, '项目索引/问题/资金.md'), 'utf8');
  assert.match(fund, /出金单卡在待审核/);
  assert.ok(fund.split('\n').includes(MARK));
  const portal = readFileSync(join(d, '项目索引/问题/客户与门户.md'), 'utf8');
  assert.equal(portal.split('\n').filter((l) => l.startsWith('| 门户注册')).length, 2, '重复行也照搬两次');
  assert.match(readFileSync(join(d, '项目索引/问题/其他.md'), 'utf8'), /天气不好/);
  assert.ok(existsSync(join(d, '项目索引/遗留/资金/crm-funds-list-1.md')));
  assert.match(readFileSync(join(d, '项目索引/遗留/资金/crm-funds-list-1.md'), 'utf8'), /#### 已修\n- 划转冻结写错/);
  const idx = readFileSync(join(d, '项目索引.md'), 'utf8');
  assert.doesNotMatch(idx, /出金单卡在待审核|### crm-funds-list/);
  assert.match(idx, /## 8\. 别的\n不动/);
  assert.match(idx, /## 10\. 列表组件\n不动/);
  assert.deepEqual(verify(d, ORIGINAL), []);
});

test('重复跑：没有新内容什么都不写；合 staging 后两节又多出来的行和小节，再跑一次追加到对应文件', () => {
  const d = dir();
  split(d);
  assert.deepEqual(split(d).moved, { 问题: 0, 遗留零散: 0, 遗留小节: 0 });
  const idx = readFileSync(join(d, '项目索引.md'), 'utf8')
    .replace('| `项目索引/问题/其他.md` | 归不进上面任何一类的 |', '| `项目索引/问题/其他.md` | 归不进上面任何一类的 |\n| 钱包流水重复 | 没加唯一键 | 加唯一键 |')
    .replace('\n## 10. 列表组件', '\n### crm-funds-list#1 补充\n- 又一条\n\n## 10. 列表组件');
  writeFileSync(join(d, '项目索引.md'), idx);
  const r = split(d);
  assert.deepEqual(r.moved, { 问题: 1, 遗留零散: 0, 遗留小节: 1 });
  const fund = readFileSync(join(d, '项目索引/问题/资金.md'), 'utf8').split('\n');
  assert.ok(fund.indexOf('| 钱包流水重复 | 没加唯一键 | 加唯一键 |') > fund.indexOf('| 出金单卡在待审核 | 钱包锁顺序 | 先锁钱包 |'));
  assert.match(readFileSync(join(d, '项目索引/遗留/资金/crm-funds-list-1.md'), 'utf8'), /### crm-funds-list#1 补充\n- 又一条/);
});

test('绕过：搬完以后删掉一行、改掉一个字、多写一行、把重复行少搬一次——自证都报出来', () => {
  const cases = [
    ['删一行', '项目索引/问题/其他.md', (t) => t.replace('| 天气不好 | 不知道 | 未查到 |\n', ''), /丢了.*天气不好/],
    ['改一个字', '项目索引/问题/资金.md', (t) => t.replace('先锁钱包', '后锁钱包'), /丢了.*先锁钱包/],
    ['多一行', '项目索引/问题/资金.md', (t) => `${t}| 凭空多的 | 不在 base | 里 |\n`, /多了.*凭空多的/],
    ['重复行少一次', '项目索引/问题/客户与门户.md', (t) => t.replace('| 门户注册后没回原页 | 路由丢了 state | 带上 from |\n', ''), /丢了.*门户注册后没回原页/],
  ];
  for (const [name, f, edit, re] of cases) {
    const d = dir();
    split(d);
    writeFileSync(join(d, f), edit(readFileSync(join(d, f), 'utf8')));
    const p = verify(d, ORIGINAL);
    assert.ok(p.length > 0, name);
    assert.match(p.join('\n'), re, name);
  }
});

test('绕过：小节里的行搬丢了、或者留在索引里没搬也没有出现在小文件里——自证报"丢了"', () => {
  const d = dir();
  split(d);
  const f = join(d, '项目索引/遗留/资金/crm-funds-list-1.md');
  writeFileSync(f, readFileSync(f, 'utf8').replace('- 划转冻结写错\n', ''));
  assert.match(verify(d, ORIGINAL).join('\n'), /丢了.*划转冻结写错/);
  const d2 = dir();
  split(d2);
  appendFileSync(join(d2, '项目索引/遗留/资金/crm-funds-list-1.md'), '- 划转冻结写错\n');
  assert.match(verify(d2, ORIGINAL).join('\n'), /多了.*划转冻结写错/);
});

test('base 上已经拆过：跳过（返回 null）', () => {
  const d = dir();
  split(d);
  const migrated = readFileSync(join(d, '项目索引.md'), 'utf8');
  assert.equal(verify(d, migrated), null);
});

test('#281 审查 🔴1：已拆过的第 7 / 9 节里多出说明以外的一行——base 或 head 带上都直接报这一行（不再静默不跳过、报几百行"多了"）', () => {
  const d = dir();
  split(d);
  const migrated = readFileSync(join(d, '项目索引.md'), 'utf8');
  const extra = '每条遗留的正文开头写【档位 状态】，CI 会查';
  const withLine = (sec) => migrated.split('\n').flatMap((l) => (l === sec ? [l, extra] : [l])).join('\n');
  for (const sec of [S7, S9]) {
    const bad = withLine(sec);
    // base 带上：报 base，且只有这一条
    const pb = verify(d, bad, migrated);
    assert.equal(pb.length, 1, sec);
    assert.match(pb[0], /^base 的 .*已经拆过.*多了一行：每条遗留的正文开头写/);
    assert.match(pb[0], /写进项目地图/);
    // head 带上（本 PR 自己加这句）：报 head
    const ph = verify(d, migrated, bad);
    assert.equal(ph.length, 1, sec);
    assert.match(ph[0], /^head 的 .*多了一行：每条遗留的正文开头写/);
  }
  // 只有说明和指向表：照旧跳过；没拆过的 base（没有指向表）照旧逐行比
  assert.equal(verify(d, migrated, migrated), null);
  assert.deepEqual(verify(d, ORIGINAL, migrated), []);
});

test('分类和文件名：关键词分高的赢、没命中进其他；任务号成文件名、去掉禁放词', () => {
  assert.equal(classify('| 出金审批卡住 | 钱包 | 改 |').name, '资金');
  assert.equal(classify('| CI e2e 红 | playwright 超时 | 等待 |').name, 'CI与测试设施');
  assert.equal(classify('| 什么都不是 | | |').name, '其他');
  assert.equal(slug('### crm-proto-gap#1 第 3 项留下的（后台首页）'), 'crm-proto-gap-1-第3项');
  assert.equal(slug('### #183 审查留下的（低风险）'), 'pr183-审查');
  assert.equal(slug('### 上线前必须处理的待办（规则 15）'), '上线前必须处理的');
});

// ---- 发版 PR（目标是 main）跳过、目标是 staging 照查（crm-doc-split-review#1 🔴1）
import { spawnSync, execFileSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { targetsMain, isRelease } from './split-index.mjs';
const SCRIPT = fileURLToPath(new URL('./split-index.mjs', import.meta.url));

/** 临时 git 仓库：main、staging 两个分支都是拆之前的索引，工作区拆完后再删掉一行（自证该红） */
function gitRepo() {
  const d = dir();
  const git = (...a) => execFileSync('git', a, { cwd: d, stdio: 'pipe' });
  git('init', '-q', '-b', 'staging');
  git('add', '-A');
  git('-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-qm', 'base');
  git('branch', 'main');
  split(d);
  const f = join(d, '项目索引/问题/其他.md');
  writeFileSync(f, readFileSync(f, 'utf8').replace('| 天气不好 | 不知道 | 未查到 |\n', ''));
  return d;
}
/** 跑 --verify；head 是来源分支（HEAD_REF，undefined = 不设，例如 push 事件） */
const cli = (d, ref, head) => {
  const env = { ...process.env };
  delete env.HEAD_REF;
  if (head !== undefined) env.HEAD_REF = head;
  return spawnSync(process.execPath, [SCRIPT, '--verify', '--base-ref', ref], { cwd: d, encoding: 'utf8', env });
};

test('发版 PR（目标 main、来源 staging）：自证跳过并打印理由；热修 PR（目标 main、来源别的分支）和进 staging 的 PR：照查（删了一行就红）', () => {
  const d = gitRepo();
  const release = cli(d, 'main', 'staging');
  assert.equal(release.status, 0, release.stderr);
  assert.match(release.stdout, /目标是 main、来源是 staging（发版 PR）：内容在合进 staging 时已经查过/);
  const hotfix = cli(d, 'main', 'claude/hotfix-x');
  assert.equal(hotfix.status, 1, hotfix.stdout);
  assert.match(hotfix.stderr, /丢了.*天气不好/);
  const st = cli(d, 'staging', 'claude/dev-x');
  assert.equal(st.status, 1, st.stdout);
  assert.match(st.stderr, /丢了.*天气不好/);
  assert.equal(isRelease('origin/main', 'staging'), true);
});

test('绕过：目标是 main 但没给来源（push、本机）、来源只是像 staging（staging-x、origin/staging、Staging）——都不跳过，照查', () => {
  const d = gitRepo();
  for (const head of [undefined, '', 'staging-x', 'origin/staging', 'Staging', 'claude/staging']) {
    const r = cli(d, 'main', head);
    assert.equal(r.status, 1, `${head}\n${r.stdout}`);
    assert.match(r.stderr, /丢了/, String(head));
    assert.equal(isRelease('main', head), false, String(head));
  }
});

test('绕过：base 名字只是带 main（mainline、origin/main-x、origin/staging-main、feature/main/x）——不算目标是 main，照查', () => {
  for (const ref of ['mainline', 'origin/main-x', 'origin/staging-main', 'feature/main/x', 'origin/staging']) assert.equal(targetsMain(ref), false, ref);
  const d = gitRepo();
  execFileSync('git', ['branch', 'mainline', 'staging'], { cwd: d });
  const r = cli(d, 'mainline', 'staging');
  assert.equal(r.status, 1, r.stdout);
  assert.match(r.stderr, /丢了/);
});
