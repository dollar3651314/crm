// scripts/check-revert-proof.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, mkdirSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { execFileSync, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { changedLines, check, checkBody, hasMethod, negated, triggers } from './check-revert-proof.mjs';

const SCRIPT = fileURLToPath(new URL('./check-revert-proof.mjs', import.meta.url));
const F = 'crm-app/src/main/java/app/crm/funds/XRepo.java';

/** 造一段 git diff：old、new 是整个文件的行 */
function diffOf(file, oldLines, newLines) {
  const d = mkdtempSync(join(tmpdir(), 'rp-diff-'));
  try {
    writeFileSync(join(d, 'a'), oldLines.join('\n') + '\n');
    writeFileSync(join(d, 'b'), newLines.join('\n') + '\n');
    const r = spawnSync('git', ['diff', '--no-index', '--no-color', '-U10', 'a', 'b'], { cwd: d, encoding: 'utf8' });
    return r.stdout.replaceAll('a/a', `a/${file}`).replaceAll('b/b', `b/${file}`);
  } finally {
    rmSync(d, { recursive: true, force: true });
  }
}
const BASE = ['class XRepo {', '  void a() {', '    jdbc.update("UPDATE fund_tx SET note = ? WHERE id = ?", n, id);', '  }', '}'];
const LOCKED = ['class XRepo {', '  void a() {', '    jdbc.queryForObject("SELECT id FROM fund_tx WHERE id = ? FOR UPDATE", Long.class, id);', '    jdbc.update("UPDATE fund_tx SET note = ? WHERE id = ?", n, id);', '  }', '}'];
const LOCK_DIFF = diffOf(F, BASE, LOCKED);
const GOOD = '## 做了什么\n加锁\n\n## 回退验证\n- 回退 XRepo.java 的 FOR UPDATE → XConcurrencyTest.两个人同时提交只成功一个 红\n\n## 别的\nx';
/** 假的用例索引：类名 → 文件内容 */
const TESTS = { XConcurrencyTest: 'class XConcurrencyTest { @Test void 两个人同时提交只成功一个() {} }', XTest: 'class XTest { @Test void a() {} }' };
// 同名类在两个包里（复审 🟡1：LockIndexPlanDbTest 在 6 个包里都有）：路径 → 内容
const FILES = {
  'crm-app/src/test/java/app/crm/kyc/LockIndexPlanDbTest.java': 'class LockIndexPlanDbTest { @Test void approved() {} }',
  'crm-app/src/test/java/app/crm/recon/LockIndexPlanDbTest.java': 'class LockIndexPlanDbTest { @Test void reconRun() {} }',
  'crm-app/src/test/java/app/crm/wallet/WalletMaskTest.java': 'class WalletMaskTest { @Test void apply() {} }',
};
const tests = (c, pkg) => {
  const flat = TESTS[c] != null ? [TESTS[c]] : [];
  const byPath = Object.entries(FILES).filter(([f]) => f.endsWith(`/${c}.java`) && (!pkg || f.endsWith(`/${pkg}/${c}.java`))).map(([, v]) => v);
  return pkg ? byPath : [...flat, ...byPath];
};
const run = (diff, body, event = 'pull_request') => check({ diff, body, event, tests }).problems;

test('主流程：碰到 FOR UPDATE 的 PR 没写"## 回退验证" → 红，列出位置和要写什么；补上一行"回退 … → … 红" → 绿', () => {
  const p = run(LOCK_DIFF, '## 做了什么\n加锁');
  assert.ok(p.length > 0);
  assert.match(p[0], /碰到了并发 \/ 状态代码（1 处），正文里没有"## 回退验证"一节/);
  assert.match(p.join('\n'), /crm-app\/src\/main\/java\/app\/crm\/funds\/XRepo\.java:3（新加）：加锁读/);
  assert.match(p.join('\n'), /## 回退验证\n\s+- 回退 .*→ .* 红/);
  assert.deepEqual(run(LOCK_DIFF, GOOD), []);
});

test('不适用：写了原因 → 绿；括号空、只写"原因"、没括号 → 红', () => {
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证：不适用（只改了注释里的 FOR UPDATE 字样）'), []);
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证: 不适用(只是把常量挪了位置，SQL 没变)'), []);
  for (const b of ['## 回退验证：不适用（）', '## 回退验证：不适用（ ）', '## 回退验证：不适用（原因）', '## 回退验证 不适用']) {
    const p = run(LOCK_DIFF, b);
    assert.ok(p.length > 0, b);
    assert.match(p[0], /不适用/, b);
  }
});

test('不触发 → 绿：只改测试代码、只改普通 UPDATE、正文空也不报', () => {
  const plain = diffOf(F, BASE, [...BASE.slice(0, 3), '    log.info("x");', ...BASE.slice(3)]);
  assert.deepEqual(run(plain, ''), []);
  const inTest = diffOf('crm-app/src/test/java/app/crm/XTest.java', BASE, LOCKED);
  assert.deepEqual(run(inTest, ''), []);
  assert.equal(triggers(changedLines(inTest)).length, 0);
});

test('不是 PR（push / 手动运行）没有正文：不报；本机（没有事件名）照样要', () => {
  assert.deepEqual(run(LOCK_DIFF, '', 'push'), []);
  assert.deepEqual(run(LOCK_DIFF, '', 'workflow_dispatch'), []);
  assert.ok(run(LOCK_DIFF, '', '').length > 0);
});

test('触发条件：带状态条件的更新（status 和 UPDATE 不在同一行）、删掉的锁、LockOrder 调用、*Locks 类都算', () => {
  const st = diffOf(F, BASE, [...BASE.slice(0, 2), '    jdbc.update("UPDATE fund_tx SET status = \'PAYING\'"', '        + " WHERE id = ? AND status = \'APPROVED\'", id);', ...BASE.slice(3)]);
  assert.match(triggers(changedLines(st)).map((h) => h.why).join(), /带状态条件的更新/);
  const removed = diffOf(F, LOCKED, BASE);
  const h = triggers(changedLines(removed));
  assert.equal(h.length, 1);
  assert.match(h[0].where, /XRepo\.java:3（删掉）/);
  const lo = diffOf('crm-app/src/main/java/app/crm/x/XService.java', ['class X {', '}'], ['class X {', '  void a() { LockOrder.customerThenAccount(c, a); }', '}']);
  assert.match(triggers(changedLines(lo)).map((x) => x.why).join(), /锁顺序/);
  const locks = diffOf('crm-app/src/main/java/app/crm/customer/api/CustomerLocks.java', ['class CustomerLocks {', '}'], ['class CustomerLocks {', '  int x;', '}']);
  assert.equal(triggers(changedLines(locks)).length, 1);
  // SET status = 但前后没有 UPDATE（比如 Java 里的 status = x）不算
  const noUpd = diffOf(F, ['class X {', '}'], ['class X {', '  void a() { status = next(); }', '}']);
  assert.equal(triggers(changedLines(noUpd)).length, 0);
});

test('绕过：一节写在代码块里、只写标题、照抄模板、没有箭头或没有"红"、写成三级标题都不算', () => {
  const bad = [
    '```\n## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红\n```',
    '## 回退验证\n\n## 下一节\n- 回退 XRepo.java 的锁 → XTest.a 红',
    '## 回退验证\n- 回退 <文件:位置或描述> → <用例名> 红',
    '## 回退验证\n- 回退 XRepo.java 的锁，XTest.a 红',
    '## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 变绿',
    '### 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红',
  ];
  for (const b of bad) {
    assert.equal(checkBody(b).ok, false, b);
    assert.ok(run(LOCK_DIFF, b).length > 0, b);
  }
  assert.equal(checkBody(GOOD).ok, true);
  // 小节里的三级标题不打断这一节
  assert.equal(checkBody('## 回退验证\n### 锁\n- 回退 XRepo.java 的锁 -> XTest.a 红').ok, true);
});

test('绕过：小写的 for update、FOR SHARE、LOCK IN SHARE MODE、mt-gateway / mt5-sim 的正式代码都触发', () => {
  for (const sqlText of ['select id from t where id = ? for update', 'SELECT id FROM t WHERE id = ? FOR SHARE', 'SELECT id FROM t WHERE id = ? LOCK IN SHARE MODE']) {
    for (const file of [F, 'mt-gateway/src/main/java/app/crm/gateway/G.java', 'mt5-sim/src/main/java/app/crm/mt5sim/S.java']) {
      const d = diffOf(file, ['class X {', '}'], ['class X {', `  String q = "${sqlText}";`, '}']);
      assert.equal(triggers(changedLines(d)).length, 1, `${file} ${sqlText}`);
      assert.ok(run(d, '').length > 0);
    }
  }
});

test('绕过：脚本整体跑（git 仓库里真 diff、PR_BODY 环境变量）：没写退出 1，写了退出 0，push 事件退出 0', () => {
  const d = mkdtempSync(join(tmpdir(), 'rp-repo-'));
  try {
    const g = (...a) => execFileSync('git', a, { cwd: d, encoding: 'utf8' });
    g('init', '-q', '-b', 'staging');
    g('config', 'user.email', 't@example.invalid');
    g('config', 'user.name', 't');
    mkdirSync(join(d, 'crm-app/src/main/java/app/crm/funds'), { recursive: true });
    writeFileSync(join(d, F), BASE.join('\n') + '\n');
    // crm-revert-check#2：用例要在 src/test 里真有
    mkdirSync(join(d, 'crm-app/src/test/java/app/crm/funds'), { recursive: true });
    writeFileSync(join(d, 'crm-app/src/test/java/app/crm/funds/XConcurrencyTest.java'), TESTS.XConcurrencyTest);
    g('add', '.');
    g('commit', '-qm', 'base');
    g('checkout', '-qb', 'feature');
    writeFileSync(join(d, F), LOCKED.join('\n') + '\n');
    g('commit', '-qam', 'lock');
    mkdirSync(join(d, 'scripts'));
    writeFileSync(join(d, 'scripts/check-revert-proof.mjs'), execFileSync('cat', [SCRIPT], { encoding: 'utf8' }));
    const env = (body, event) => ({ ...process.env, PR_BODY: body, GITHUB_EVENT_NAME: event });
    const go = (body, event) => spawnSync('node', ['scripts/check-revert-proof.mjs', '--base-ref', 'staging'], { cwd: d, env: env(body, event), encoding: 'utf8' });
    const r1 = go('', 'pull_request');
    assert.equal(r1.status, 1, r1.stdout + r1.stderr);
    assert.match(r1.stdout, /XRepo\.java:3（新加）/);
    const r2 = go(GOOD, 'pull_request');
    assert.equal(r2.status, 0, r2.stdout + r2.stderr);
    assert.match(r2.stdout, /回退验证检查通过：碰到 1 处并发 \/ 状态代码/);
    assert.equal(go('', 'push').status, 0);
    const r3 = go(GOOD.replace('XConcurrencyTest', 'YConcurrencyTest'), 'pull_request');
    assert.equal(r3.status, 1, '用例名在仓库里找不到');
    assert.match(r3.stdout, /YConcurrencyTest 在 src\/test 里找不到/);
  } finally {
    rmSync(d, { recursive: true, force: true });
  }
});

test('crm-revert-check#2（#295 审查 🟡1）绕过：否定写法——"→ XTest 没红 / 不红 / 未红 / 没有红 / 没变红 / 仍绿 / 还是绿"都不合格；同一节里有一行没红，别的行写红也不行', () => {
  for (const tail of ['没红', '不红', '未红', '没有红', '没变红', '不会红', '仍绿', '仍然绿', '还是绿', '依然是绿', '照样全绿', '没红（意外）']) {
    const b = `## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a ${tail}`;
    const p = run(LOCK_DIFF, b);
    assert.ok(p.length > 0, b);
    assert.match(p[0], /写的是没红/, b);
  }
  const mixed = '## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红\n- 回退 XRepo.java 的 status 条件 → XTest.a 没红';
  assert.match(run(LOCK_DIFF, mixed)[0], /写的是没红/);
  // 左边出现"不"字（比如"改回不加锁"）不算否定
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的 FOR UPDATE（改回不加锁）→ XConcurrencyTest.两个人同时提交只成功一个 红'), []);
});

test('crm-revert-check#2（#295 审查 🟡2）绕过：用例名不存在、方法不存在、没写用例名、左边没提触发的文件、整节写在 HTML 注释里，都不合格', () => {
  const cases = [
    ['## 回退验证\n- 回退 XRepo.java 的锁 → NoSuchTest 红', /NoSuchTest 在 src\/test 里找不到/],
    ['## 回退验证\n- 回退 XRepo.java 的锁 → XTest.不存在的方法 红', /XTest 里没有 不存在的方法/],
    ['## 回退验证\n- 回退 XRepo.java 的锁 → 并发用例 红', /箭头右边没写用例名/],
    ['## 回退验证\n- 回退 别的Service.java 的锁 → XTest.a 红', /没有一行的箭头左边提到这次触发检查的文件（XRepo 之一）/],
    ['## 回退验证\n- 回退 XRepository.java 的锁 → XTest.a 红', /没有一行的箭头左边提到/],
    ['<!--\n## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红\n-->', /没有"## 回退验证"一节/],
    ['## 回退验证\n<!-- - 回退 XRepo.java 的锁 → XTest.a 红 -->', /没有一行/],
    ['## 回退验证\n<!-- 没闭合的注释\n- 回退 XRepo.java 的锁 → XTest.a 红', /没有一行/],
  ];
  for (const [b, want] of cases) {
    const p = run(LOCK_DIFF, b);
    assert.ok(p.length > 0, b);
    assert.match(p[0], want, b);
  }
  // 合格的写法：文件名带不带 .java、带路径都行；只写类名（不写方法）也行；注释外面写的照算
  for (const b of [
    '## 回退验证\n- 回退 XRepo 第 3 行的锁 → XTest 红',
    '## 回退验证\n- 回退 crm-app/src/main/java/app/crm/funds/XRepo.java:3 → XTest.a 红',
    '<!-- 草稿 -->\n## 回退验证\n- 回退 XRepo.java 的锁 -> XConcurrencyTest.两个人同时提交只成功一个 红',
  ]) assert.deepEqual(run(LOCK_DIFF, b), [], b);
  // 只调 checkBody、不给上下文：不核文件和用例（给 #1 的单元用例用）
  assert.equal(checkBody('## 回退验证\n- 回退 Y.java → NoSuchTest 红').ok, true);
});

test('crm-revert-check#3（#295 复审 🟡1）同名类：任何一个包里有这个方法就算有；写了包路径（点或斜杠）按路径精确查', () => {
  const ok = (r) => `## 回退验证\n- 回退 XRepo.java 的锁 → ${r} 红`;
  for (const r of ['LockIndexPlanDbTest.approved', 'LockIndexPlanDbTest.reconRun', 'LockIndexPlanDbTest', 'app.crm.kyc.LockIndexPlanDbTest.approved', 'kyc/LockIndexPlanDbTest.approved', 'app/crm/recon/LockIndexPlanDbTest.reconRun'])
    assert.deepEqual(run(LOCK_DIFF, ok(r)), [], r);
  for (const [r, want] of [
    ['LockIndexPlanDbTest.nope', /LockIndexPlanDbTest 里没有 nope/],
    ['app.crm.recon.LockIndexPlanDbTest.approved', /LockIndexPlanDbTest 里没有 approved/],
    ['app.crm.funds.LockIndexPlanDbTest', /app\/crm\/funds\/LockIndexPlanDbTest 在 src\/test 里找不到/],
  ]) assert.match(run(LOCK_DIFF, ok(r))[0], want, r);
});

test('crm-revert-check#3（#295 复审 🟡2）多行时至少一行提到触发的文件就行（别的行可以写连带回退的其他文件）；一行都没提才拦', () => {
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红\n- 回退 Mt5ReconService 的对账 → XConcurrencyTest 红'), []);
  assert.match(run(LOCK_DIFF, '## 回退验证\n- 回退 Mt5ReconService 的对账 → XTest.a 红\n- 回退 别的Service 的锁 → XTest 红')[0], /没有一行的箭头左边提到这次触发检查的文件（XRepo 之一）/);
});

test('crm-revert-check#3（#295 复审 🟡3）否定写法只看箭头右边第一个"红"之前：漏拦的补上，"红；恢复后不再红"不误拦', () => {
  for (const r of ['XTest.a 不会再红', 'XTest.a 不会再变红', 'XTest.a 没能变红', 'XTest.a 红不了', 'XTest.a 红不起来', 'XTest.a 绿（本该红）', 'XTest.a 绿(本该红)', 'XTest.a 没红', 'XTest.a 仍绿', 'XTest.a 全绿']) {
    assert.equal(negated(r), true, r);
    assert.match(run(LOCK_DIFF, `## 回退验证\n- 回退 XRepo.java 的锁 → ${r}`)[0], /写的是没红/, r);
  }
  for (const r of ['XTest.a 红；恢复后不再红', 'XTest.a 红（恢复后转绿）', 'XTest.a 红，其余仍绿', 'XTest（原来绿）红', 'XTest.a 变红'])
    assert.equal(negated(r), false, r);
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红；恢复后不再红'), []);
});

test('crm-revert-check#3（#295 复审 🟢1 🟢2）方法名贴着"红"也认；方法名整词匹配（a 不撞 apply）；没闭合的 <!-- 在前面时提示', () => {
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a红'), []);
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → XConcurrencyTest.两个人同时提交只成功一个红'), []);
  assert.match(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → WalletMaskTest.a 红')[0], /WalletMaskTest 里没有 a/);
  assert.deepEqual(run(LOCK_DIFF, '## 回退验证\n- 回退 XRepo.java 的锁 → WalletMaskTest.apply 红'), []);
  assert.equal(hasMethod('void apply() {}', 'a'), false);
  assert.equal(hasMethod('void 两个人同时提交只成功一个() {}', '两个人同时提交只成功一个'), true);
  assert.equal(hasMethod('void a$b() {}', 'a'), false);
  const p = run(LOCK_DIFF, '说明 <!-- 草稿\n## 回退验证\n- 回退 XRepo.java 的锁 → XTest.a 红');
  assert.match(p[0], /没闭合的 <!--/);
  assert.doesNotMatch(run(LOCK_DIFF, '<!-- x -->\n## 做了什么')[0], /没闭合/);
});

