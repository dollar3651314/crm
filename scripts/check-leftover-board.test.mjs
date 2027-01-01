// scripts/check-leftover-board.mjs 的测试（node --test scripts/）：解析单个文件直接调函数，--check / --list / --write 在临时 git 仓库里调 main。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, readFileSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { parseFile, titleOf, collect, toCsv, board, main, readMarker, stripMarker, BOARD, migrate, addMarker, parseCsv } from './check-leftover-board.mjs';

const made = [];
test.after(() => made.forEach((d) => rmSync(d, { recursive: true, force: true })));

const HEAD = '| # | 事项 | 说明 |\n|---|---|---|\n';

/** 临时仓库：files 是 { 遗留目录下的相对路径: 内容 }，提交一次 */
function repo(files) {
  const dir = mkdtempSync(join(tmpdir(), 'lboard-'));
  made.push(dir);
  for (const [f, c] of Object.entries(files)) {
    const p = join(dir, '项目索引/遗留', f);
    mkdirSync(dirname(p), { recursive: true });
    writeFileSync(p, c);
  }
  const git = (...a) => execFileSync('git', a, { cwd: dir, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] });
  git('init', '-q', '-b', 'staging');
  git('-c', 'user.name=t', '-c', 'user.email=t@example.test', 'add', '-A');
  git('-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-q', '-m', 'init');
  return dir;
}

/** 跑 --check，返回 { code, out } */
function check(dir) {
  const lines = [];
  const err = console.error;
  console.error = (s) => lines.push(String(s));
  try {
    const code = main(['--check'], dir, (s) => lines.push(String(s)));
    return { code, out: lines.join('\n') };
  } finally {
    console.error = err;
  }
}

/** 一个文件内容里的问题（行号、原因） */
function problemsOf(text) {
  return parseFile(text).problems;
}

test('表格行和顶格列表项都算一条：认出档位、状态、标题、序号；表头、分隔行、注释、代码块不算', () => {
  const text = [
    '<!-- 说明 -->',
    '<!-- 多行',
    '| 9 | 注释里的不算 | x |',
    '-->',
    HEAD.trimEnd(),
    '| 1 | 【A 未修】上线前要补的检查。后面是说明 | 细节 |',
    '| 2 | 【C 不改】不分页：一次最多 200 条 | 已定不改 |',
    '```',
    '- 代码块里的不算',
    '```',
    '- 【D 已修】测试设施的一条（已修：#271）',
    '3. 【B 未修】**加粗**的标题',
    '  - 缩进的子项不算',
    '普通段落不算',
  ].join('\n');
  const r = parseFile(text);
  assert.deepEqual(r.problems, []);
  assert.deepEqual(r.items.map((it) => [it.line, it.key, it.grade, it.state, it.title]), [
    [7, '1', 'A', '未修', '上线前要补的检查'],
    [8, '2', 'C', '不改', '不分页'],
    [12, '', 'D', '已修', '测试设施的一条（已修'],
    [13, '3', 'B', '未修', '加粗的标题'],
  ]);
});

test('标题最多 40 个字，超了加省略号；没有正文写"没写标题"', () => {
  const long = '字'.repeat(45);
  assert.equal(titleOf(long), '字'.repeat(40) + '…');
  assert.equal(titleOf(''), '（没写标题）');
  assert.deepEqual(readMarker('【B 已修】x'), { grade: 'B', state: '已修', rest: 'x' });
});

test('绕过：没写标记、标记写错（小写、E 档、全角空格、"未修复"、少右括号、档位状态之间没空格）都报', () => {
  const bad = ['没写标记', '【a 未修】小写', '【E 未修】E 档', '【A\u3000未修】全角空格', '【A 未修复】多一个字', '【A 未修 少右括号', '【A未修】没空格'];
  for (const b of bad) {
    const ps = problemsOf(`${HEAD}| 1 | ${b} | x |\n`);
    assert.equal(ps.length, 1, b);
    assert.equal(ps[0].line, 3, b);
    if (b !== '没写标记') assert.match(ps[0].why, /写错/, b);
  }
  assert.match(problemsOf(`${HEAD}| 1 | 【a 未修】x | y |\n`)[0].why, /写错/);
  assert.match(problemsOf(`${HEAD}| 1 | 没写 | y |\n`)[0].why, /没有档位/);
});

test('绕过：标记写在句子中间、一行两个标记、只在说明那格写了错的——都报', () => {
  const middle = problemsOf(`${HEAD}| 1 | 这条【A 未修】写在中间 | x |\n`);
  assert.equal(middle.length, 1);
  assert.match(middle[0].why, /不能写在中间/);
  const two = problemsOf(`${HEAD}| 1 | 【A 未修】一 | 【B 未修】二 |\n`);
  assert.equal(two.length, 1);
  assert.match(two[0].why, /一个标记/);
  const listMiddle = problemsOf('- 说明【C 未修】\n');
  assert.equal(listMiddle.length, 1);
});

test('绕过：条目写成列表项（- / * / 1.）不写标记、表格行行首有空格——照样算一条、照样报', () => {
  const ps = problemsOf(['- 一', '* 二', '12. 三', `  ${HEAD.split('\n')[0]}`, '  |---|---|---|', '  | 4 | 四 | x |'].join('\n'));
  assert.deepEqual(ps.map((p) => p.line), [1, 2, 3, 6]);
});

test('绕过：新加一个遗留文件、里面有一行没标——--check 退出码 1，报出文件和行号；都标好了通过', () => {
  const dir = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 【A 未修】好的 | x |\n`, '其他/crm-new-1.md': `${HEAD}| 1 | 【B 未修】好的 | x |\n| 2 | 漏标 | x |\n` });
  const r = check(dir);
  assert.equal(r.code, 1);
  assert.match(r.out, /项目索引\/遗留\/其他\/crm-new-1\.md:4/);
  writeFileSync(join(dir, '项目索引/遗留/其他/crm-new-1.md'), `${HEAD}| 1 | 【B 未修】好的 | x |\n| 2 | 【C 不改】补上 | x |\n`);
  const ok = check(dir);
  assert.equal(ok.code, 0);
  assert.match(ok.out, /3 条/);
});

test('--list：指纹按去掉标记后的原文算，迁移前后对得上；同一文件两行一样的，第二行指纹加 -1', () => {
  const before = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 一样 | x |\n| 1 | 一样 | x |\n| 2 | 二 | y |\n` });
  const after = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 【A 未修】一样 | x |\n| 1 | 【A 未修】 一样 | x |\n| 2 | 【B 已修】二 | y |\n` });
  const a = collect(before).items.map((it) => it.fp);
  const b = collect(after).items.map((it) => it.fp);
  assert.deepEqual(a, b);
  assert.equal(new Set(a).size, 3);
  assert.ok(a[1].endsWith('-1'));
  const csv = toCsv(collect(after).items).split('\n');
  assert.equal(csv[0], '"指纹","模块","文件","行号","序号或来源","正文前60字","档位","状态"');
  assert.equal(csv[3], `"${b[2]}","资金","项目索引/遗留/资金/crm-a-1.md","5","2","二 | y","B","已修"`);
  assert.equal(stripMarker('| 1 | 【A 未修】一样 |'), '| 1 | 一样 |');
});

test('--write：有没标的就不写总表；都标好了按档位、模块分组，开头有版本号、时间和各档条数，出处指到文件和行', () => {
  const dir = repo({
    '资金/crm-a-1.md': `${HEAD}| 1 | 【A 未修】资金甲。说明 | x |\n| 2 | 【A 已修】资金乙 | x |\n`,
    '通知与提醒/crm-b-1.md': `${HEAD}| 1 | 【A 未修】通知甲 | x |\n- 【C 不改】通知乙 a|b\n`,
    '其他/零散.md': `| 来源 | 内容 | 现在 |\n|---|---|---|\n| #1 审查 | 漏标 | x |\n`,
  });
  const err = console.error;
  console.error = () => {};
  try {
    assert.equal(main(['--write', '--ref', 'staging', '--now', '2026-12-31 08:00'], dir, () => {}), 1);
  } finally {
    console.error = err;
  }
  assert.equal(existsSync(join(dir, BOARD)), false);
  writeFileSync(join(dir, '项目索引/遗留/其他/零散.md'), `| 来源 | 内容 | 现在 |\n|---|---|---|\n| #1 审查 | 【D 未修】测试设施一条 | x |\n`);
  assert.equal(main(['--write', '--ref', 'staging', '--now', '2026-12-31 08:00'], dir, () => {}), 0);
  const md = readFileSync(join(dir, BOARD), 'utf8');
  const sha = execFileSync('git', ['rev-parse', '--short=8', 'staging'], { cwd: dir, encoding: 'utf8' }).trim();
  assert.ok(md.includes(`生成于 staging \`${sha}\`，2026-12-31 08:00 UTC（工作区里的遗留文件和它有差别）。共 5 条：未修 3、已修 1、不改 1。`), md);
  assert.ok(md.includes('| A 上线前必须做 | 2 | 1 | 0 |'));
  assert.ok(md.includes('| 合计 | 3 | 1 | 1 |'));
  const a = md.slice(md.indexOf('## A 上线前必须做（未修 2）'), md.indexOf('## B 近期修'));
  assert.ok(a.indexOf('### 资金（1）') >= 0 && a.indexOf('### 资金（1）') < a.indexOf('### 通知与提醒（1）'), a);
  assert.ok(a.includes('| 1 | 资金甲 | [资金/crm-a-1.md](%E9%81%97%E7%95%99/%E8%B5%84%E9%87%91/crm-a-1.md) 第 3 行（1） |'), a);
  assert.ok(md.includes('## B 近期修（未修 0）\n\n没有。'));
  const d = md.slice(md.indexOf('## D 测试设施（未修 1）'), md.indexOf('## 已修'));
  assert.ok(d.includes('### 其他（1）') && d.includes('| 1 | 测试设施一条 | [其他/零散.md]') && d.includes('第 3 行（#1 审查）'), d);
  assert.ok(!md.slice(md.indexOf('## 已修')).includes('测试设施一条'));
  assert.ok(md.includes('| C | 通知与提醒 | 通知乙 a\\|b |'), md);
  // 工作区和 ref 一样时不加"有差别"
  execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-qam', 'fix'], { cwd: dir });
  assert.equal(main(['--write', '--ref', 'staging', '--now', '2026-12-31 09:00'], dir, () => {}), 0);
  assert.ok(!readFileSync(join(dir, BOARD), 'utf8').includes('有差别'));
});

test('总表里没有的状态、档位也列出 0；board 直接调：未修只进对应档位', () => {
  const md = board([{ file: '项目索引/遗留/资金/x.md', module: '资金', line: 3, key: '', grade: 'B', state: '未修', title: 't' }], { ref: 'staging', sha: 'abc', now: 'n', dirty: false });
  assert.ok(md.includes('| B 近期修 | 1 | 0 | 0 |'));
  assert.ok(md.includes('## B 近期修（未修 1）\n\n### 资金（1）'));
  assert.ok(md.includes('## 已修（0）'));
});

/** 带 --base-ref 跑 --check（headRef 是环境变量 HEAD_REF），返回 { code, out } */
function checkAgainst(dir, baseRef, headRef) {
  const lines = [];
  const err = console.error;
  const saved = process.env.HEAD_REF;
  console.error = (s) => lines.push(String(s));
  if (headRef === undefined) delete process.env.HEAD_REF; else process.env.HEAD_REF = headRef;
  try {
    const code = main(['--check', '--base-ref', baseRef], dir, (s) => lines.push(String(s)));
    return { code, out: lines.join('\n') };
  } finally {
    console.error = err;
    if (saved === undefined) delete process.env.HEAD_REF; else process.env.HEAD_REF = saved;
  }
}

/** 旧仓库（两行没标的旧条目）上开一个分支，按 edit 改文件后返回目录 */
function branchWith(edit) {
  const dir = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 旧一 | x |\n| 2 | 旧二 | x |\n`, '其他/crm-c-1.md': `${HEAD}| 1 | 旧三 | x |\n` });
  edit(dir);
  return dir;
}

test('--base-ref：和目标分支比没变的旧条目不报（迁移前），新加的标好了通过', () => {
  const dir = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 旧一 | x |\n| 2 | 旧二 | x |\n| 3 | 【B 未修】新的 | x |\n`));
  const r = checkAgainst(dir, 'staging');
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /旧条目 3 处还没标/);
});

test('绕过：--base-ref 下改了旧条目的字、把旧条目挪到新文件、把旧条目复制一份——都算新条目，没标就报', () => {
  const edited = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 旧一改了 | x |\n| 2 | 旧二 | x |\n`));
  const e = checkAgainst(edited, 'staging');
  assert.equal(e.code, 1);
  assert.match(e.out, /crm-a-1\.md:3/);
  const moved = branchWith((d) => {
    writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 2 | 旧二 | x |\n`);
    mkdirSync(join(d, '项目索引/遗留/其他'), { recursive: true });
    writeFileSync(join(d, '项目索引/遗留/其他/crm-b-1.md'), `${HEAD}| 1 | 旧一 | x |\n`);
  });
  const m = checkAgainst(moved, 'staging');
  assert.equal(m.code, 1);
  assert.match(m.out, /其他\/crm-b-1\.md:3/);
  const copied = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 旧一 | x |\n| 2 | 旧二 | x |\n| 1 | 旧一 | x |\n`));
  const c = checkAgainst(copied, 'staging');
  assert.equal(c.code, 1);
  assert.match(c.out, /crm-a-1\.md:5/);
  const twoMarks = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 【A 未修】旧一 | 【B 未修】x |\n| 2 | 旧二 | x |\n`));
  const t = checkAgainst(twoMarks, 'staging');
  assert.equal(t.code, 1);
  assert.match(t.out, /crm-a-1\.md:3：一条只能有一个标记/);
  const inside = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 旧一 | x 【A 未修】|\n| 2 | 旧二 | x |\n`));
  const i = checkAgainst(inside, 'staging');
  assert.equal(i.code, 1);
  assert.match(i.out, /crm-a-1\.md:3：标记要写在/);
});

test('发版 PR（目标 main、来源正好 staging）跳过并打印理由', () => {
  const dir = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 9 | 新的没标 | x |\n`));
  execFileSync('git', ['branch', 'main', 'staging'], { cwd: dir });
  const r = checkAgainst(dir, 'main', 'staging');
  assert.equal(r.code, 0);
  assert.match(r.out, /发版 PR/);
});

test('绕过：来源只是像 staging、目标只是名字带 main、没给来源——都不跳过，照查', () => {
  const dir = branchWith((d) => writeFileSync(join(d, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 9 | 新的没标 | x |\n`));
  execFileSync('git', ['branch', 'main', 'staging'], { cwd: dir });
  execFileSync('git', ['branch', 'mainline', 'staging'], { cwd: dir });
  for (const [base, head] of [['main', 'staging-x'], ['main', 'Staging'], ['main', undefined], ['mainline', 'staging']]) {
    const r = checkAgainst(dir, base, head);
    assert.equal(r.code, 1, `${base} ${head}`);
  }
});

// ---------------------------------------------------------------- --migrate（crm-leftover-board#3）

/** 迁移前的一组遗留文件：表格（有转义竖线、CRLF 行）、列表项、两行一样的 */
const RAW = {
  '资金/crm-a-1.md': `${HEAD}| 1 | 一样 | x |\n| 1 | 一样 | x |\n| a\\|b | 带竖线 | y |\r\n`,
  '其他/零散.md': '说明段落不算\n\n- 列表一\n12. 列表二：带编号\n',
};

/** 按当前仓库导出 CSV，再按 grades（按顺序）填档位、状态；带 BOM */
function csvFor(dir, grades) {
  const rows = parseCsv(toCsv(collect(dir).items));
  rows.forEach((r, k) => { [r['档位'], r['状态']] = grades[k]; });
  const f = (x) => '"' + String(x).split('"').join('""') + '"';
  const head = Object.keys(rows[0]);
  return '\uFEFF' + [head, ...rows.map((r) => head.map((h) => r[h]))].map((r) => r.map(f).join(',')).join('\r\n') + '\r\n';
}

function run(dir, argv) {
  const lines = [];
  const err = console.error;
  console.error = (s) => lines.push(String(s));
  try {
    const code = main(argv, dir, (s) => lines.push(String(s)));
    return { code, out: lines.join('\n') };
  } finally {
    console.error = err;
  }
}

/** 遗留目录下所有文件的内容快照 */
function snap(dir) {
  return Object.fromEntries(Object.keys(RAW).map((f) => [f, readFileSync(join(dir, '项目索引/遗留', f), 'utf8')]));
}

const G5 = [['A', '未修'], ['B', '已修'], ['C', '不改'], ['D', '未修'], ['C', '未修']];

test('--migrate：按指纹写上标记（正文那一格 / 列表项开头），去掉标记后每个文件逐行和迁移前一样；之后 --check 通过；已标的再跑一遍不动', () => {
  const dir = repo(RAW);
  const csv = join(dir, '分档.csv');
  writeFileSync(csv, csvFor(dir, G5));
  const r = run(dir, ['--migrate', csv]);
  assert.equal(r.code, 0, r.out);
  assert.match(r.out, /2 个文件、5 条写上了标记/);
  const after = snap(dir);
  // 文件按路径排序：其他/ 在 资金/ 前面
  assert.equal(after['其他/零散.md'], '说明段落不算\n\n- 【A 未修】列表一\n12. 【B 已修】列表二：带编号\n');
  assert.equal(after['资金/crm-a-1.md'], `${HEAD}| 1 | 【C 不改】一样 | x |\n| 1 | 【D 未修】一样 | x |\n| a\\|b | 【C 未修】带竖线 | y |\r\n`);
  for (const f of Object.keys(RAW)) assert.deepEqual(after[f].split('\n').map(stripMarker), RAW[f].split('\n'), f);
  assert.equal(check(dir).code, 0);
  const again = run(dir, ['--migrate', csv]);
  assert.equal(again.code, 0, again.out);
  assert.deepEqual(snap(dir), after);
  assert.equal(addMarker('|  只有一格  |', '【A 未修】'), '|  【A 未修】只有一格  |');
  // CSV：两个双引号是一个双引号，字段里可以有逗号、换行（Excel 存出来的样子）
  assert.deepEqual(parseCsv('\uFEFF"指纹","正文"\r\n"ab","x,""y""\n第二行"\r\n\r\n'), [{ 指纹: 'ab', 正文: 'x,"y"\n第二行' }]);
});

test('绕过：CSV 少一条、CSV 多一条找不到的指纹、档位写成 E、状态写成"未修复"、两个 CSV 给同一条不同档位——都列出来、退出码 1、一个文件都不改', () => {
  const dir = repo(RAW);
  const good = csvFor(dir, G5);
  const lines = good.split('\r\n');
  const cases = {
    少一条: [lines.filter((_, k) => k !== 2).join('\r\n')],
    多一条: [good + '"deadbeef0000","资金","x","1","","","A","未修"\r\n'],
    E档: [good.replace('"A","未修"', '"E","未修"')],
    未修复: [good.replace('"D","未修"', '"D","未修复"')],
    两处不一样: [good, good.replace('"A","未修"', '"B","未修"')],
  };
  const want = { 少一条: /CSV 里没有这条/, 多一条: /deadbeef0000 在仓库里找不到/, E档: /档位 \/ 状态写错了/, 未修复: /档位 \/ 状态写错了/, 两处不一样: /两处给的不一样/ };
  const before = snap(dir);
  for (const [name, texts] of Object.entries(cases)) {
    const files = texts.map((t, k) => { const p = join(dir, `${name}-${k}.csv`); writeFileSync(p, t); return p; });
    const r = run(dir, ['--migrate', ...files]);
    assert.equal(r.code, 1, name);
    assert.match(r.out, want[name], name);
    assert.match(r.out, /一个文件都没改/, name);
    assert.deepEqual(snap(dir), before, name);
  }
  assert.equal(run(dir, ['--migrate']).code, 2);
});

test('migrate 自证：写标记的位置算错（标记吃掉了原文）时不写、报"去掉标记后和迁移前不一样"', () => {
  const dir = repo(RAW);
  const csv = csvFor(dir, G5);
  const r = migrate(dir, [['x', csv]], (raw, mark) => raw.replace('一样', mark));
  assert.ok(r.problems.some((p) => p.includes('去掉标记后和迁移前不一样')), r.problems.join('\n'));
  assert.ok(!r.files.has('项目索引/遗留/资金/crm-a-1.md'));
});

test('#281 审查 🟡1 / 🟢3：标记只认正文那一格（有序号格时第 2 格，否则第 1 格）；写在建议格、序号格，正文格没标——报出来，总表标题不会取成建议格', () => {
  // 正例：正文格有标记，建议格里另外写着【…】样子的文字以外的内容
  assert.deepEqual(problemsOf(`${HEAD}| 1 | 【B 未修】正文。原文 | 建议照做 |\n`), []);
  assert.match(problemsOf('| 只有一格 |\n')[0].why, /没有档位和状态标记/);
  assert.equal(parseFile('| 【C 未修】只有一格的正文 |\n').items[0].title, '只有一格的正文');
  // 反例：建议格
  const p1 = problemsOf(`${HEAD}| 1 | 正文没标 | 【B 未修】建议格的标题 |\n`);
  assert.equal(p1.length, 1);
  assert.match(p1[0].why, /正文那一格开头.*不能写在序号格、建议格/);
  // 反例：序号格
  const p2 = problemsOf(`${HEAD}| 【A 未修】1 | 正文没标 | x |\n`);
  assert.equal(p2.length, 1);
  assert.match(p2[0].why, /不能写在序号格、建议格/);
  // 反例：正文格和建议格都标了
  const p3 = problemsOf(`${HEAD}| 1 | 【B 未修】正文 | 【A 未修】建议 |\n`);
  assert.equal(p3.length, 1);
  assert.match(p3[0].why, /只能有一个标记/);
  // 整体走一遍 --check：退出码 1，报到行
  const dir = repo({ '资金/crm-x-1.md': `${HEAD}| 1 | 正文没标 | 【B 未修】建议格 |\n` });
  const r = check(dir);
  assert.equal(r.code, 1);
  assert.match(r.out, /资金\/crm-x-1\.md:3/);
});

test('#281 审查 🟡2：省掉行首竖线的表格行、"+ " 列表项、"1) " 编号项、大写 .MD 文件——都认成条目，没标就报', () => {
  // 省掉行首竖线的表格（GFM 认的写法）：表头 + 分隔行都没有行首竖线
  const noPipe = '# | 事项 | 说明\n---|---|---\n1 | 没标的一条 | x\n2 | 【C 未修】标了的一条 | x\n';
  const r1 = parseFile(noPipe);
  assert.equal(r1.items.length, 2);
  assert.deepEqual(r1.problems.map((p) => p.line), [3]);
  assert.equal(r1.items[1].grade, 'C');
  assert.equal(r1.items[1].key, '2');
  // 行首有竖线的表头后面跟一行省掉竖线的
  const mixed = `${HEAD}1 | 没标的省竖线行 | x\n| 2 | 【A 未修】有竖线 | x |\n`;
  assert.deepEqual(problemsOf(mixed).map((p) => p.line), [3]);
  // 空行以后的竖线段落不算表格（不误报）
  assert.deepEqual(parseFile(`${HEAD}| 1 | 【A 未修】x | y |\n\n这句话里有 a|b 竖线\n`).problems, []);
  // 紧跟表格的列表项仍是列表项
  const li = parseFile(`${HEAD}| 1 | 【A 未修】x | y |\n- 【C 不改】列表 a|b\n`);
  assert.deepEqual(li.problems, []);
  assert.equal(li.items[1].grade, 'C');
  // + 和 1)
  assert.deepEqual(problemsOf('+ 没标的加号项\n+ 【D 未修】标了\n').map((p) => p.line), [1]);
  const paren = parseFile('1) 没标的编号项\n2) 【B 已修】标了\n');
  assert.deepEqual(paren.problems.map((p) => p.line), [1]);
  assert.equal(paren.items[1].key, '2');
  // 迁移的写标记也认这几种写法
  assert.equal(addMarker('+ 加号项', '【C 未修】'), '+ 【C 未修】加号项');
  assert.equal(addMarker('3) 编号项', '【C 未修】'), '3) 【C 未修】编号项');
  assert.equal(addMarker('1 | 省竖线 | x', '【C 未修】'), '1 | 【C 未修】省竖线 | x');
  // 大写 .MD：照样扫到
  const dir = repo({ '资金/crm-y-1.MD': `${HEAD}| 1 | 没标 | x |\n` });
  const r = check(dir);
  assert.equal(r.code, 1);
  assert.match(r.out, /资金\/crm-y-1\.MD:3/);
});

test('绕过：总表又被提交进仓库（git add 了 项目索引/遗留总表.md）——--check 退出码 1；只在本机 --write 生成、没提交的不算（crm-leftover-board-gen#1）', () => {
  const dir = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 【A 未修】资金甲。说明 | x |\n` });
  const err = console.error;
  const said = [];
  console.error = (m) => said.push(String(m));
  try {
    assert.equal(main(['--write', '--ref', 'staging', '--now', '2026-12-31 08:00'], dir, () => {}), 0);
    assert.equal(main(['--check'], dir, () => {}), 0, '本机生成、没提交的不拦');
    execFileSync('git', ['add', '--', BOARD], { cwd: dir });
    assert.equal(main(['--check'], dir, () => {}), 1, '只 git add 没提交也拦');
    execFileSync('git', ['-c', 'user.name=t', '-c', 'user.email=t@example.test', 'commit', '-q', '-m', 'board'], { cwd: dir });
    assert.equal(main(['--check'], dir, () => {}), 1, '提交了拦');
    assert.ok(said.some((m) => m.includes('不许再提交') && m.includes('git rm')), said.join('\n'));
    execFileSync('git', ['rm', '-q', '--cached', '--', BOARD], { cwd: dir });
    assert.equal(main(['--check'], dir, () => {}), 0, 'git rm 之后通过');
  } finally {
    console.error = err;
  }
});

test('--print --ref：读 ref 里的遗留文件，不看工作区（工作区改了、新加了文件都不影响），不写总表文件；--name 改显示名', () => {
  const dir = repo({ '资金/crm-a-1.md': `${HEAD}| 1 | 【A 未修】资金甲。说明 | x |\n` });
  const sha = execFileSync('git', ['rev-parse', '--short=8', 'staging'], { cwd: dir, encoding: 'utf8' }).trim();
  writeFileSync(join(dir, '项目索引/遗留/资金/crm-a-1.md'), `${HEAD}| 1 | 【B 未修】工作区改的 | x |\n`);
  writeFileSync(join(dir, '项目索引/遗留/资金/crm-new.md'), `${HEAD}| 1 | 没标 | x |\n`);
  const out = [];
  const w = process.stdout.write;
  process.stdout.write = (s) => { out.push(String(s)); return true; };
  try {
    assert.equal(main(['--print', '--ref', 'staging', '--name', 'staging 最新', '--now', '2026-12-31 08:00'], dir, () => {}), 0);
  } finally {
    process.stdout.write = w;
  }
  const md = out.join('');
  assert.ok(md.includes(`生成于 staging 最新 \`${sha}\`，2026-12-31 08:00 UTC。共 1 条：未修 1、已修 0、不改 0。`), md);
  assert.ok(md.includes('资金甲') && !md.includes('工作区改的'), md);
  assert.equal(existsSync(join(dir, BOARD)), false);
});
