// scripts/check-migration-order.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, renameSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { execFileSync } from 'node:child_process';
import { checkOrder, checkReservedAdds, stripHtmlComments, compareVersion, main, MAX_DIGITS, MIGRATION_DIR, RESERVED_FILE, versionOf } from './check-migration-order.mjs';

const BASE = ['V1__init.sql', 'V2__a.sql', 'V3__b.sql'];
/** 本 PR 在 BASE 上新加 files → 问题列表 */
const add = (files, opts = {}) => checkOrder({ base: opts.base ?? BASE, now: [...(opts.base ?? BASE), ...files], reserved: opts.reserved ?? {}, target: 'staging' });

test('正例：新加 V4、V5（最大号 + 1 起连续）通过；什么都不加也通过', () => {
  assert.deepEqual(add(['V4__c.sql']), []);
  assert.deepEqual(add(['V4__c.sql', 'V5__d.sql']), []);
  assert.deepEqual(add([]), []);
});

test('版本号按 Flyway 算：前导 0、末尾的 0 段去掉，小版本号比整数大', () => {
  assert.equal(versionOf('V067__a.sql'), '67');
  assert.equal(versionOf('V68_0__a.sql'), '68');
  assert.equal(versionOf('V68.0.0__a.sql'), '68');
  assert.equal(versionOf('V68_1__a.sql'), '68.1');
  assert.equal(versionOf('R__a.sql'), null);
  assert.equal(compareVersion('68.1', '68'), 1);
  assert.equal(compareVersion('9', '10'), -1);
});

test('反例：新加的号和目标分支上已有的号重复 → 报重复，并提示先合最新 staging、改名为 V4', () => {
  const p = add(['V3__mine.sql']);
  assert.ok(p.some((x) => /V3 重复：V3__b\.sql、V3__mine\.sql/.test(x) && /先合最新 staging，把迁移改名为 V4/.test(x)), p.join('\n'));
  assert.ok(p.some((x) => /V3__mine\.sql：V3 不大于 staging 上的最大号 V3；先合最新 staging，把迁移改名为 V4/.test(x)), p.join('\n'));
});

test('反例：分支没合最新 staging——staging 上后来合进了 V4、V5，本 PR 的 V4 撞号、提示改名为 V6', () => {
  const base = [...BASE, 'V4__other.sql', 'V5__other2.sql'];
  // 本 PR 的树里没有 staging 后来加的 V4__other、V5__other2（分支旧），有自己的 V4__mine
  const p = checkOrder({ base, now: [...BASE, 'V4__mine.sql'], target: 'staging' });
  assert.ok(p.some((x) => /V4__mine\.sql：V4 不大于 staging 上的最大号 V5；先合最新 staging，把迁移改名为 V6/.test(x)), p.join('\n'));
  assert.ok(p.some((x) => /V4__other\.sql：staging 上已有的迁移被删了或改了名/.test(x)), p.join('\n'));
});

test('反例：新加的号比最大号小（插在中间）也报', () => {
  const p = checkOrder({ base: ['V1__a.sql', 'V3__c.sql'], now: ['V1__a.sql', 'V3__c.sql', 'V2__mine.sql'] });
  assert.ok(p.some((x) => /V2__mine\.sql：V2 不大于 staging 上的最大号 V3/.test(x)), p.join('\n'));
});

test('反例：同一个 PR 里缺号（V4、V6）、重复号（两个 V4）', () => {
  const gap = add(['V4__c.sql', 'V6__e.sql']);
  assert.ok(gap.some((x) => /缺号：staging 上最大 V3，本 PR 新加的 V6 前面缺 V5/.test(x)), gap.join('\n'));
  const first = add(['V5__c.sql']);
  assert.ok(first.some((x) => /V5 前面缺 V4/.test(x)), first.join('\n'));
  const dup = add(['V4__c.sql', 'V4__d.sql']);
  assert.ok(dup.some((x) => /V4 重复：V4__c\.sql、V4__d\.sql/.test(x)), dup.join('\n'));
});

test('预留号：还没合进来的预留号可以跳过；已经合进来的、本 PR 自己用的不算跳过', () => {
  assert.deepEqual(add(['V5__c.sql'], { reserved: { 4: '外包 B9-1' } }), []);
  const p = add(['V6__c.sql'], { reserved: { 4: '外包 B9-1' } });
  assert.ok(p.some((x) => /V6 前面缺 V5/.test(x)) && !p.some((x) => /缺 V4/.test(x)), p.join('\n'));
  // 已合进来的预留号不能当空号跳
  const merged = checkOrder({ base: [...BASE, 'V4__b9.sql'], now: [...BASE, 'V4__b9.sql', 'V6__c.sql'], reserved: { 4: '外包 B9-1' } });
  assert.ok(merged.some((x) => /V6 前面缺 V5/.test(x)), merged.join('\n'));
});

test('目标分支上自己（push 事件，base = now）：没有新加的也查整棵树的重复号——两个并行 PR 先后合进来就在这里红', () => {
  const tree = [...BASE, 'V4__pr1.sql', 'V4__pr2.sql'];
  const p = checkOrder({ base: tree, now: tree });
  assert.deepEqual(p, ['V4 重复：V4__pr1.sql、V4__pr2.sql（Flyway 同一个版本只许一个文件）']);
  assert.deepEqual(checkOrder({ base: BASE, now: BASE }), []);
});

test('绕过：前导 0（V003）、.0 / _0 结尾（V3_0）都算和 V3 同号', () => {
  for (const f of ['V003__x.sql', 'V3_0__x.sql', 'V3.0__x.sql']) {
    const p = add([f]);
    assert.ok(p.some((x) => x.startsWith('V3 重复：')), `${f}\n${p.join('\n')}`);
  }
});

test('绕过：小版本号（V3_1 看着比 V3 大）、子目录里的迁移、R__ / U__ / 小写 v 都报', () => {
  assert.ok(add(['V3_1__x.sql']).some((x) => /新迁移只用整数号（V3\.1 是小版本号）/.test(x)));
  assert.ok(add(['V4_1__x.sql']).some((x) => /新迁移只用整数号/.test(x)));
  const sub = add(['more/V4__x.sql']);
  assert.ok(sub.some((x) => /more\/V4__x\.sql：迁移放在子目录里/.test(x)), sub.join('\n'));
  const subDup = add(['V4__c.sql', 'more/V4__x.sql']);
  assert.ok(subDup.some((x) => /V4 重复：V4__c\.sql、more\/V4__x\.sql/.test(x)), subDup.join('\n'));
  for (const f of ['R__x.sql', 'U4__x.sql', 'v4__x.sql', 'V4_x.sql']) {
    assert.ok(add([f]).some((x) => x.startsWith(`${f}：认不出版本号`)), f);
  }
});

test('绕过：把已合进去的旧迁移改名成新号（删一个加一个）报"被删了或改了名"', () => {
  const p = checkOrder({ base: BASE, now: ['V1__init.sql', 'V2__a.sql', 'V4__b.sql'] });
  assert.ok(p.some((x) => /V3__b\.sql：staging 上已有的迁移被删了或改了名/.test(x)), p.join('\n'));
});

test('绕过：拿一个随手写的大号（V99）跳过去，或用不是预留号的空号跳，都报缺号', () => {
  assert.ok(add(['V99__x.sql']).some((x) => /V99 前面缺 V4、V5/.test(x)));
  assert.ok(add(['V5__x.sql'], { reserved: { 7: '外包' } }).some((x) => /V5 前面缺 V4/.test(x)));
});

/** 临时 git 仓库：staging 上有 files，然后在工作区改成 work（不提交） */
function repo(files, work, reserved) {
  const root = mkdtempSync(join(tmpdir(), 'mig-order-'));
  const run = (...a) => execFileSync('git', a, { cwd: root, stdio: 'ignore' });
  run('init', '-q', '-b', 'staging');
  run('config', 'user.email', 't@example.test');
  run('config', 'user.name', 't');
  const dir = join(root, MIGRATION_DIR);
  mkdirSync(dir, { recursive: true });
  for (const f of files) writeFileSync(join(dir, f), 'SELECT 1;');
  if (reserved) writeFileSync(join(root, RESERVED_FILE), JSON.stringify({ reserved }));
  run('add', '-A');
  run('commit', '-q', '-m', 'base');
  work(dir);
  return root;
}

test('命令行：和 --base-ref 比；工作区新加 V3 撞号报红、提示改名为 V4；改成 V3 → V4 通过', () => {
  const root = repo(['V1__a.sql', 'V2__b.sql'], (dir) => {
    writeFileSync(join(dir, 'V2__mine.sql'), 'SELECT 1;');
  });
  try {
    const bad = main(['--base-ref', 'staging'], root);
    assert.ok(bad.problems.some((x) => /V2__mine\.sql：V2 不大于 staging 上的最大号 V2；先合最新 staging，把迁移改名为 V3/.test(x)), bad.problems.join('\n'));
    renameSync(join(root, MIGRATION_DIR, 'V2__mine.sql'), join(root, MIGRATION_DIR, 'V3__mine.sql'));
    assert.deepEqual(main(['--base-ref', 'staging'], root).problems, []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('绕过：不给 --base-ref、给了取不到的 ref，都不算通过；子目录里的迁移命令行也扫得到；预留表读目标分支上的那份', () => {
  const root = repo(['V1__a.sql'], (dir) => {
    mkdirSync(join(dir, 'sub'));
    writeFileSync(join(dir, 'sub', 'V1__dup.sql'), 'SELECT 1;');
    // 工作区改预留表想让 V2 变成"可跳过"——不算，读的是目标分支上那份（没有 V2）
    writeFileSync(join(dir, 'V3__c.sql'), 'SELECT 1;');
  }, {});
  try {
    writeFileSync(join(root, RESERVED_FILE), JSON.stringify({ reserved: { 2: '想跳过' } }));
    assert.equal(main([], root).problems.length, 1);
    assert.throws(() => main(['--base-ref', 'origin/nope'], root), /找不到 origin\/nope/);
    const p = main(['--base-ref', 'staging'], root).problems;
    assert.ok(p.some((x) => /V1 重复：V1__a\.sql、sub\/V1__dup\.sql/.test(x)), p.join('\n'));
    assert.ok(p.some((x) => /V3 前面缺 V2/.test(x)), p.join('\n'));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('绕过：超大号（V99999999999）不崩、直接报号不对（#236 审查 🟡1）；6 位以内照常按缺号报', () => {
  assert.equal(MAX_DIGITS, 6);
  const p = add(['V99999999999__x.sql']);
  assert.ok(p.some((x) => /V99999999999__x\.sql：V99999999999 号不对（超过 6 位）；先合最新 staging，把迁移改名为 V4/.test(x)), p.join('\n'));
  assert.ok(!p.some((x) => /缺号/.test(x)), p.join('\n'));
  // 边界：7 位报号不对，6 位不报号不对（照常报缺号）
  assert.ok(add(['V1000000__x.sql']).some((x) => /V1000000 号不对（超过 6 位）/.test(x)));
  assert.ok(!add(['V999999__x.sql']).some((x) => /号不对/.test(x)));
  // 前导 0 凑出来的长名字按 Flyway 版本算（V0000004 = V4），不算超长
  assert.deepEqual(add(['V0000004__x.sql']), []);
  assert.ok(add(['V100003__x.sql']).some((x) => /V100003 前面缺 V4、V5、.*V13 等 99999 个（/.test(x)));
});

test('提示列出该改成的几个号（#236 审查 🟡2）：两个 V4 提示 V4、V5；多于 5 个写首尾', () => {
  const dup = add(['V4__c.sql', 'V4__d.sql']);
  assert.ok(dup.some((x) => /V4 重复：V4__c\.sql、V4__d\.sql.*依次改名为 V4、V5（/.test(x)), dup.join('\n'));
  const many = add(['V3__a1.sql', 'V3__a2.sql', 'V3__a3.sql', 'V3__a4.sql', 'V3__a5.sql', 'V3__a6.sql']);
  assert.ok(many.some((x) => /6 个迁移依次改名为 V4～V9/.test(x)), many.join('\n'));
  assert.ok(add(['V3__one.sql']).some((x) => /把迁移改名为 V4$/.test(x)));
});

test('预留表加号要在 PR 正文写原因（#236 审查 🟡3）', () => {
  const baseRes = { 22: '外包 B3-1' };
  assert.deepEqual(checkReservedAdds({ baseRes, nowRes: baseRes, body: '' }), []);
  // 删号、改说明不管（只管加号）
  assert.deepEqual(checkReservedAdds({ baseRes, nowRes: {}, body: undefined }), []);
  assert.deepEqual(checkReservedAdds({ baseRes, nowRes: { 22: '改了说明' }, body: undefined }), []);
  const nowRes = { 22: '外包 B3-1', 90: '外包 B9-1', 91: '外包 B9-2' };
  const none = checkReservedAdds({ baseRes, nowRes, body: undefined });
  assert.equal(none.length, 2);
  assert.ok(/新加了预留号 90，PR 正文里要写一行"预留迁移号 V90：/.test(none[0]), none.join('\n'));
  const ok = '## 预留号\n- 预留迁移号 V90：外包第 9 批 B9-1 用，任务书已发\n预留迁移号 V091:B9-2';
  assert.deepEqual(checkReservedAdds({ baseRes, nowRes, body: ok }), []);
});

test('绕过：预留号原因空着、号写错、不在行首、写成小写 v，都不算写明', () => {
  const baseRes = {};
  const nowRes = { 90: 'x' };
  for (const body of ['预留迁移号 V90：', '预留迁移号 V90：   ', '预留迁移号 V9：原因', '说明：预留迁移号 V90：原因', '预留迁移号 v90：原因', '预留迁移号 V90 原因']) {
    assert.equal(checkReservedAdds({ baseRes, nowRes, body }).length, 1, body);
  }
});

test('绕过：写在 HTML 注释里的"预留迁移号"行不算（页面上看不到，#248 审查 🟡4）；注释外的照常算', () => {
  const nowRes = { 90: 'x' };
  for (const body of [
    '<!-- 预留迁移号 V90：外包 B9-1 -->',
    '<!--\n预留迁移号 V90：外包 B9-1\n-->',
    '说明 <!-- 没收尾\n预留迁移号 V90：外包 B9-1',
    '<!-- a --> 正文 <!--\n- 预留迁移号 V90：外包 B9-1\n-->',
  ]) assert.equal(checkReservedAdds({ baseRes: {}, nowRes, body }).length, 1, body);
  assert.deepEqual(checkReservedAdds({ baseRes: {}, nowRes, body: '<!-- 模板说明 -->\n预留迁移号 V90：外包 B9-1' }), []);
  assert.deepEqual(checkReservedAdds({ baseRes: {}, nowRes, body: '<!--\nx\n-->\n- 预留迁移号 V90：外包 B9-1' }), []);
  assert.equal(stripHtmlComments('a<!--b-->c<!--d-->e'), 'ace');
  assert.equal(stripHtmlComments('a<!--b'), 'a');
  assert.equal(stripHtmlComments('a-->b'), 'a-->b');
  // <!--> 、<!---> 本身就是完整的空注释（HTML 规定），后面的字页面上看得到
  assert.equal(stripHtmlComments('a<!-->b'), 'ab');
  assert.equal(stripHtmlComments('a<!--->b'), 'ab');
  assert.equal(stripHtmlComments('a<!---->b'), 'ab');
});

test('命令行：预留表加号读工作区那份和目标分支比，正文从参数（CI 里是环境变量 PR_BODY）来', () => {
  const root = repo(['V1__a.sql'], () => {}, { 5: '外包' });
  try {
    writeFileSync(join(root, RESERVED_FILE), JSON.stringify({ reserved: { 5: '外包', 6: '外包新批' } }));
    assert.ok(main(['--base-ref', 'staging'], root, '').problems.some((x) => /新加了预留号 6/.test(x)));
    assert.deepEqual(main(['--base-ref', 'staging'], root, '预留迁移号 V6：外包新批 B9-3').problems, []);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test('现在的仓库：和自己比（push 到 staging 的情形）通过', () => {
  const r = main(['--base-ref', 'HEAD']);
  assert.deepEqual(r.problems, []);
  assert.ok(r.count > 60);
});
