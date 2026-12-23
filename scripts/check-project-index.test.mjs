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

/** 跑脚本：{ code, out } */
function run(dir) {
  const r = spawnSync(process.execPath, [join(HERE, 'check-project-index.mjs')], { cwd: dir, encoding: 'utf8' });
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
