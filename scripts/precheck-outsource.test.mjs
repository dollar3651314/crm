// scripts/precheck-outsource.mjs 的测试（node --test scripts/）：每项检查在临时 git 仓库里造"staging + 外包分支"，正例、反例各至少一个。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, readFileSync, chmodSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  PASS, FAIL, MANUAL, SKIP, context, checkBaseline, checkExisting, checkMigrationNumbers, checkImages, checkForbidden, checkCompletion,
  checkAuditFilters, checkLoosened, checkSecrets, checkCommits, matchForbidden, parseCompletion, auditProblem, statements, javaTests, jsTests,
  runAll, exitCode,
} from './precheck-outsource.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const made = [];
test.after(() => made.forEach((d) => rmSync(d, { recursive: true, force: true })));

const D1 = 'a'.repeat(64);
const D2 = 'b'.repeat(64);
const MIG = 'crm-app/src/main/resources/db/migration';
const T = 'crm-app/src/test/java/app/crm/x';
const BASE_FILES = {
  'scripts/precheck-outsource.forbidden': readFileSync(join(HERE, 'precheck-outsource.forbidden'), 'utf8'),
  // 代替真检查：flag.txt 写 bad 就失败
  'scripts/check-flag.mjs': "import { readFileSync } from 'node:fs';\nif (readFileSync('flag.txt', 'utf8').trim() === 'bad') { console.log('flag 是 bad'); process.exit(1); }\nconsole.log('ok');\n",
  'flag.txt': 'ok\n',
  [`${MIG}/V1__a.sql`]: 'CREATE TABLE a (id INT);\n',
  [`${MIG}/V2__b.sql`]: 'CREATE TABLE b (id INT);\n',
  'deploy/compose.yml': `services:\n  mysql:\n    image: mysql:8.4.13@sha256:${D1}\n  web:\n    image: \${CRM_WEB_IMAGE:-crm-web:local}\n`,
  '.github/workflows/ci.yml': `jobs:\n  b:\n    services:\n      mysql:\n        image: mysql:8.4.13@sha256:${D1}\n      redis:\n        image: redis:7.4.7-alpine@sha256:${D2}\n`,
  [`${T}/OldTest.java`]: 'class OldTest {\n  @Test\n  void keep() {\n    long n = count("SELECT COUNT(*) FROM audit_log WHERE action = \'x\'");\n  }\n  @Test\n  void second() {}\n}\n',
  'e2e/tests/a.spec.ts': "import { test } from '../support/fixtures';\ntest('原有用例', async () => {});\n",
  'crm-app/src/main/java/app/crm/A.java': 'class A {}\n',
};

const sh = (dir, args, env = {}) => execFileSync('git', args, { cwd: dir, encoding: 'utf8', env: { ...process.env, GIT_CONFIG_NOSYSTEM: '1', ...env }, stdio: ['ignore', 'pipe', 'pipe'] });
function write(dir, files) {
  for (const [f, c] of Object.entries(files)) {
    if (c === null) { rmSync(join(dir, f), { force: true }); continue; }
    mkdirSync(dirname(join(dir, f)), { recursive: true });
    writeFileSync(join(dir, f), c);
  }
}
function commit(dir, msg, email = 'outsource@example.invalid') {
  sh(dir, ['add', '-A']);
  sh(dir, ['-c', 'user.name=t', '-c', `user.email=${email}`, '-c', 'commit.gpgsign=false', 'commit', '-q', '--allow-empty', '-m', msg]);
}
/**
 * 造仓库：staging 上是 BASE_FILES + base；从它开 feat 分支改 head（null 删文件；{ mv: [旧, 新] } 改名）；
 * staging 再往前走 behind 个提交（each 是要写的文件）。返回 ctx。
 */
function fixture({ base = {}, head = {}, mv = [], behind = [], email } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'precheck-t-'));
  made.push(dir);
  sh(dir, ['init', '-q', '-b', 'staging']);
  write(dir, { ...BASE_FILES, ...base });
  commit(dir, 'base', 'noreply@anthropic.com');
  sh(dir, ['checkout', '-q', '-b', 'feat']);
  for (const [a, b] of mv) { mkdirSync(dirname(join(dir, b)), { recursive: true }); sh(dir, ['mv', a, b]); }
  write(dir, head);
  commit(dir, 'feat', email);
  if (behind.length) {
    sh(dir, ['checkout', '-q', 'staging']);
    behind.forEach((files, i) => { write(dir, files); commit(dir, `staging ${i}`, 'noreply@anthropic.com'); });
    sh(dir, ['checkout', '-q', 'feat']);
  }
  return context(dir, 'staging', 'feat');
}
const text = (r) => [r.reason, ...r.details].join('\n');

// ---------- 1 基线 ----------
test('基线：从 staging 最新开的分支通过', () => {
  assert.equal(checkBaseline(fixture()).status, PASS);
});
test('基线：staging 又往前走了 2 个提交 → 不通过，提示先 rebase 并给出落后数', () => {
  const r = checkBaseline(fixture({ behind: [{ 'x.txt': '1' }, { 'x.txt': '2' }] }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /基于旧 staging，先 rebase/);
  assert.match(text(r), /落后 2 个提交/);
});

// ---------- 2 已有检查全部重跑 ----------
test('已有检查：base 上的 check-*.mjs 在 head 上都过 → 通过，并列出调用的脚本', () => {
  const r = checkExisting(fixture());
  assert.equal(r.status, PASS, text(r));
  assert.match(text(r), /调用的脚本（1 个.*check-flag\.mjs/);
});
test('已有检查：head 让检查失败 → 不通过，带上脚本输出', () => {
  const r = checkExisting(fixture({ head: { 'flag.txt': 'bad\n' } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /不通过：node scripts\/check-flag\.mjs → 退出码 1/);
  assert.match(text(r), /flag 是 bad/);
});
test('已有检查：外包把检查脚本改成永远通过 → 仍按 base 上的版本跑，照样不通过', () => {
  const r = checkExisting(fixture({ head: { 'flag.txt': 'bad\n', 'scripts/check-flag.mjs': "console.log('ok');\n" } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /head 改了 scripts\/check-flag\.mjs，按 staging 上的版本跑/);
});
test('已有检查：base 上新加的检查 head 上还没有 → 不通过（基线落后）', () => {
  const r = checkExisting(fixture({ behind: [{ 'scripts/check-new.mjs': 'process.exit(0);\n' }] }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /check-new\.mjs → head 上还没有这个检查/);
});

// ---------- 3 迁移编号 ----------
test('迁移：新加 V3、V4 紧接 base 的 V2 → 通过', () => {
  const r = checkMigrationNumbers(fixture({ head: { [`${MIG}/V3__c.sql`]: 'x', [`${MIG}/V4__d.sql`]: 'y' } }));
  assert.equal(r.status, PASS, text(r));
});
test('迁移：跳号（V2 后面直接 V4）→ 不通过', () => {
  const r = checkMigrationNumbers(fixture({ head: { [`${MIG}/V4__d.sql`]: 'x' } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /跳号，应该是 V3/);
});
test('迁移：重号（新文件又用 V2；两个新文件都用 V3）→ 不通过', () => {
  assert.match(text(checkMigrationNumbers(fixture({ head: { [`${MIG}/V2__again.sql`]: 'x' } }))), /重号或倒退/);
  const r = checkMigrationNumbers(fixture({ head: { [`${MIG}/V3__c.sql`]: 'x', [`${MIG}/V3__d.sql`]: 'y' } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /重号，V3 已经有/);
});
test('迁移：staging 上别人先占了 V3，外包也交 V3 → 重号', () => {
  const r = checkMigrationNumbers(fixture({ head: { [`${MIG}/V3__mine.sql`]: 'x' }, behind: [{ [`${MIG}/V3__theirs.sql`]: 'y' }] }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /V3__mine\.sql：重号或倒退/);
  assert.match(text(r), /V3__theirs\.sql：staging 上新合入的迁移，head 上还没有/);
});
test('迁移：小数版本号、子目录里跳号也拦', () => {
  assert.match(text(checkMigrationNumbers(fixture({ head: { [`${MIG}/V3_1__c.sql`]: 'x' } }))), /只许整数版本号/);
  assert.match(text(checkMigrationNumbers(fixture({ head: { [`${MIG}/sub/V5__c.sql`]: 'x' } }))), /跳号/);
});
test('迁移：改了已发布的 V1、删了 V2 → 不通过（复用 check-migrations 的 checkImmutable）', () => {
  const r = checkMigrationNumbers(fixture({ head: { [`${MIG}/V1__a.sql`]: 'CREATE TABLE a (id BIGINT);\n', [`${MIG}/V2__b.sql`]: null } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /V1__a\.sql：staging 上已有的迁移被改了/);
  assert.match(text(r), /V2__b\.sql：staging 上已有的迁移被删了/);
});

// ---------- 4 镜像钉死 ----------
test('镜像：没动 → 通过；改了别的配置不算', () => {
  const r = checkImages(fixture({ head: { 'deploy/compose.yml': BASE_FILES['deploy/compose.yml'] + '    restart: always\n' } }));
  assert.equal(r.status, PASS, text(r));
});
test('镜像：MySQL 8.4.13 改成 8.4.5（外包真犯过）→ 不通过，提示单独提出', () => {
  const r = checkImages(fixture({ head: { 'deploy/compose.yml': BASE_FILES['deploy/compose.yml'].replace('8.4.13', '8.4.5') } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /deploy\/compose\.yml：去掉 mysql:8\.4\.13@sha256:a+；加了 mysql:8\.4\.5@sha256:a+/);
  assert.match(text(r), /镜像版本变更必须单独提出/);
});
test('镜像：只改 sha、只改 Redis、新 Dockerfile 加了第三方镜像 → 都不通过', () => {
  assert.equal(checkImages(fixture({ head: { '.github/workflows/ci.yml': BASE_FILES['.github/workflows/ci.yml'].replace(`redis:7.4.7-alpine@sha256:${D2}`, `redis:7.4.7-alpine@sha256:${D1}`) } })).status, FAIL);
  assert.match(text(checkImages(fixture({ head: { 'crm-app/Dockerfile': `FROM eclipse-temurin:25-jre@sha256:${D1}\n` } }))), /crm-app\/Dockerfile：加了 eclipse-temurin/);
});

// ---------- 5 不许碰的路径 ----------
test('不许碰：只改后端业务代码和自己的测试 → 通过', () => {
  const r = checkForbidden(fixture({ head: { 'crm-app/src/main/java/app/crm/A.java': 'class A { int x; }\n', [`${T}/NewTest.java`]: 'class NewTest {}\n' } }));
  assert.equal(r.status, PASS, text(r));
});
test('不许碰：前端、检查脚本、e2e/support、LockOrderTest、M 检查、.github、deploy 都报出文件', () => {
  const r = checkForbidden(fixture({
    head: {
      'web/admin/src/App.tsx': 'x', 'scripts/check-flag.mjs': '//', 'e2e/support/fixtures.ts': 'x', 'crm-app/src/test/java/app/crm/arch/LockOrderTest.java': 'x',
      'crm-app/src/test/java/app/crm/arch/DataScopeEndpointsTest.java': 'x', '.github/workflows/ci.yml': 'x', 'deploy/compose.yml': 'x', '.gitleaks.toml': 'x',
    },
  }));
  assert.equal(r.status, FAIL);
  for (const f of ['web/admin/src/App.tsx', 'scripts/check-flag.mjs', 'e2e/support/fixtures.ts', 'LockOrderTest.java', 'DataScopeEndpointsTest.java', '.github/workflows/ci.yml', 'deploy/compose.yml', '.gitleaks.toml']) assert.ok(text(r).includes(f), f);
});
test('不许碰：外包在分支里清空清单不算数（读 staging 上的那份）；改名挪出去也按原路径报', () => {
  const r = checkForbidden(fixture({ head: { 'scripts/precheck-outsource.forbidden': '# 空\n', 'web/x.ts': 'x' } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /web\/x\.ts/);
  const r2 = checkForbidden(fixture({ base: { 'e2e/support/layout.ts': 'x\n' }, mv: [['e2e/support/layout.ts', 'crm-app/layout.ts']] }));
  assert.match(text(r2), /R e2e\/support\/layout\.ts → crm-app\/layout\.ts（清单：e2e\/support\/）/);
});
test('不许碰：清单写法（目录、*、**、精确）', () => {
  assert.ok(matchForbidden('web/', 'web/a/b.ts'));
  assert.ok(!matchForbidden('web/', 'webx/a.ts'));
  assert.ok(matchForbidden('scripts/check-*', 'scripts/check-a.mjs'));
  assert.ok(!matchForbidden('scripts/check-*', 'scripts/check-x/evil.mjs'));
  assert.ok(matchForbidden('a/**/b.java', 'a/x/y/b.java'));
  assert.ok(!matchForbidden('.gitleaks.toml', 'x.gitleaks.toml'));
});

// ---------- 6 完成表 ----------
const GOOD_JAVA = `package app.crm.x;\nimport org.junit.jupiter.api.Test;\n@org.junit.jupiter.api.Tag("x")\nclass ProofTest {\n  @Test\n  @org.junit.jupiter.api.DisplayName("a")\n  void proves() { assertThat(1).isEqualTo(1); }\n  @Test @Disabled("later")\n  void disabledOne() {}\n  @ParameterizedTest\n  @ValueSource(ints = {1, 2})\n  void param(int x) {}\n  @Test\n  void assumed() { assumeTrue(false); }\n  void helper() {}\n}\n`;
const GOOD_TS = "import { test } from '../support/fixtures';\ntest('证明 A', async ({ page }) => {});\ntest.skip('跳过的', async () => {});\ntest('带选项', { skip: true }, async () => {});\ntest('里面跳过', async () => { test.skip(true, 'x'); });\n";
function withTable(ctx, rows) {
  const p = join(ctx.repo, '完成表.md');
  writeFileSync(p, `# 完成表\n\n| 要求 | 文件:行 | 证明测试 |\n|---|---|---|\n${rows.map((r) => `| 要求 | a.java:1 | ${r} |`).join('\n')}\n`);
  return p;
}
test('完成表：Java 类名#方法名、全路径、包名、参数化、JS 文件::用例名都找得到 → 通过', () => {
  const ctx = fixture({ head: { [`${T}/ProofTest.java`]: GOOD_JAVA, 'e2e/tests/proof.spec.ts': GOOD_TS } });
  const r = checkCompletion(ctx, withTable(ctx, ['`ProofTest#proves`', `\`${T}/ProofTest.java#param\``, '`app.crm.x.ProofTest#proves`、`e2e/tests/proof.spec.ts::证明 A`']));
  assert.equal(r.status, PASS, text(r));
  assert.match(text(r), /3 行、4 个引用/);
});
test('完成表：方法不存在、@Disabled、方法体 assume、没有 @Test 的方法、类不存在 → 每个都报', () => {
  const ctx = fixture({ head: { [`${T}/ProofTest.java`]: GOOD_JAVA } });
  const r = checkCompletion(ctx, withTable(ctx, ['`ProofTest#nope`', '`ProofTest#disabledOne`', '`ProofTest#assumed`', '`ProofTest#helper`', '`GhostTest#x`']));
  assert.equal(r.status, FAIL);
  const t = text(r);
  assert.match(t, /ProofTest#nope`：.*找不到带 @Test 一类注解的方法 nope/);
  assert.match(t, /disabledOne 有 @Disabled/);
  assert.match(t, /assumed 方法体里有 assume/);
  assert.match(t, /找不到带 @Test 一类注解的方法 helper/);
  assert.match(t, /找不到类 GhostTest/);
});
test('完成表：类上 @Disabled、JS 的 .skip / skip 选项 / 用例体里 test.skip / describe.only、空格子 → 不通过', () => {
  const ctx = fixture({ head: { [`${T}/OffTest.java`]: '@Disabled\nclass OffTest {\n  @Test void a() {}\n}\n', 'e2e/tests/proof.spec.ts': GOOD_TS, 'e2e/tests/only.spec.ts': "test.describe.only('g', () => { test('x', () => {}); });\n" } });
  const r = checkCompletion(ctx, withTable(ctx, ['`OffTest#a`', '`e2e/tests/proof.spec.ts::跳过的`', '`e2e/tests/proof.spec.ts::带选项`', '`e2e/tests/proof.spec.ts::里面跳过`', '`e2e/tests/only.spec.ts::x`', '无', '`e2e/tests/none.spec.ts::x`']));
  const t = text(r);
  assert.equal(r.status, FAIL);
  assert.match(t, /类上有 @Disabled/);
  assert.match(t, /跳过的 是 \.skip/);
  assert.match(t, /带选项 带了 skip/);
  assert.match(t, /用例体里有 test\.skip/);
  assert.match(t, /describe\.only/);
  assert.match(t, /没有证明测试（没用例算没做）/);
  assert.match(t, /head 上没有文件 e2e\/tests\/none\.spec\.ts/);
});
test('完成表：没传 → 不通过（外包交付必须附完成表）；--no-completion → 跳过并写"已明确跳过"；传了但没有"证明测试"列 → 不通过', () => {
  const ctx = fixture();
  const r = checkCompletion(ctx, null);
  assert.equal(r.status, FAIL);
  assert.match(r.reason, /外包交付必须附完成表/);
  const s = checkCompletion(ctx, null, { noCompletion: true });
  assert.equal(s.status, SKIP);
  assert.match(s.reason, /已明确跳过/);
  const p = join(ctx.repo, 'x.md');
  writeFileSync(p, '| a | b |\n|---|---|\n| 1 | 2 |\n');
  assert.equal(checkCompletion(ctx, p).status, FAIL);
  assert.deepEqual(parseCompletion('| 要求 | `证明测试` |\n|--|--|\n| x | `A#b`, `c::d` |\n').map((r) => r.refs), [['A#b', 'c::d']]);
});

// ---------- 7 审计断言要带对象 ----------
const st = (src) => statements(src).map(auditProblem).filter(Boolean);
test('审计：同时按 object_type、object_id 过滤（含多行拼接、e2e 模板字符串）→ 通过', () => {
  const ctx = fixture({
    head: {
      [`${T}/AuditOkTest.java`]: 'class AuditOkTest {\n  @Test void a() {\n    long n = count("SELECT COUNT(*) FROM audit_log"\n        + " WHERE object_type = \'staff\' AND object_id = ? AND action = \'禁用\'", id);\n    jdbc.update("INSERT INTO audit_log (action) VALUES (\'x\')");\n  }\n}\n',
      'e2e/tests/a.spec.ts': "test('a', () => {\n  expect(sql(`SELECT action FROM audit_log WHERE object_type = 'role' AND object_id = '${id}';`)).toBe('x');\n});\n",
    },
  });
  const r = checkAuditFilters(ctx);
  assert.equal(r.status, PASS, text(r));
});
test('审计：只按 action 查、整表计数、只按 object_type → 不通过并报位置', () => {
  const ctx = fixture({ head: { [`${T}/AuditBadTest.java`]: 'class AuditBadTest {\n  @Test void a() {\n    long n = count("SELECT COUNT(*) FROM audit_log WHERE action = \'重置 2FA\'");\n    long all = count("SELECT COUNT(*) FROM audit_log");\n    long t = count("SELECT COUNT(*) FROM audit_log WHERE object_type = \'x\'");\n  }\n}\n' } });
  const r = checkAuditFilters(ctx);
  assert.equal(r.status, FAIL);
  const t = text(r);
  assert.match(t, /AuditBadTest\.java:3：只按 action 查 audit_log/);
  assert.match(t, /AuditBadTest\.java:4：查 audit_log 没有 WHERE/);
  assert.match(t, /AuditBadTest\.java:5：查 audit_log 没按 object_id 过滤/);
});
test('审计：只看改动行——base 上原有的只按 action 查不算这次的；改到那一行就算', () => {
  assert.equal(checkAuditFilters(fixture({ head: { [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace('void second() {}', 'void second() { int y = 1; }') } })).status, PASS);
  const r = checkAuditFilters(fixture({ head: { [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace("action = 'x'", "action = 'y'") } }));
  assert.equal(r.status, FAIL);
});
test('审计：AuditQuery.Filter 对象参数是 null、/api/admin/audit 没带 objectId、反引号表名和库名前缀、JOIN 进来 → 都报', () => {
  assert.match(st('var p = auditQuery.list(v, new AuditQuery.Filter(null, null, null, null, "禁用", null, null, null, null), page);').join(), /Filter 的 objectType/);
  assert.deepEqual(st('var p = auditQuery.list(v, new AuditQuery.Filter(null, null, "t", tag, null, null, null, null, null), page);'), []);
  assert.match(st('JsonNode au = get("/api/admin/audit?objectType=template&action=x", sa);').join(), /没同时带 objectType 和 objectId/);
  assert.deepEqual(st('JsonNode au = get("/api/admin/audit?objectType=template&objectId=STAFF_CODE", sa);'), []);
  assert.match(st('n = q("SELECT 1 FROM `audit_log` WHERE action = 1");').join(), /只按 action/);
  assert.match(st('n = q("SELECT 1 FROM audit_log WHERE object_id = ?", id);').join(), /没按 object_type 过滤/);
  assert.match(st('n = q("SELECT 1 FROM crm.audit_log WHERE action = 1");').join(), /只按 action/);
  assert.match(st('n = q("SELECT 1 FROM staff s JOIN audit_log a ON a.actor_id = s.id WHERE a.action = 1");').join(), /只按 action/);
  // 注释里的不算
  assert.deepEqual(st('// SELECT * FROM audit_log WHERE action = 1\nint x = 1;'), []);
});

// ---------- 8 没有放宽测试 ----------
test('放宽：只加新用例、改名挪动用例 → 通过', () => {
  const r = checkLoosened(fixture({
    head: { [`${T}/NewTest.java`]: 'class NewTest {\n  @Test void a() {}\n}\n', 'e2e/tests/a.spec.ts': BASE_FILES['e2e/tests/a.spec.ts'] + "test('新用例', async () => {});\n" },
    mv: [[`${T}/OldTest.java`, `${T}/sub/OldTest.java`]],
  }));
  assert.equal(r.status, PASS, text(r));
});
test('放宽：新增 @Disabled、@Ignore、assumeTrue、.skip、.only、test.fixme、skip 选项 → 不通过逐条列出', () => {
  const r = checkLoosened(fixture({
    head: {
      [`${T}/NewTest.java`]: 'class NewTest {\n  @Disabled\n  @Test void a() {}\n  @Ignore @Test void b() {}\n  @Test void c() { assumeTrue(env); }\n}\n',
      'e2e/tests/b.spec.ts': "test.skip('a', () => {});\ntest.only('b', () => {});\ntest.fixme('c', () => {});\ntest('d', { skip: 'x' }, () => {});\n",
    },
  }));
  assert.equal(r.status, FAIL);
  const t = text(r);
  for (const w of ['NewTest.java:2 新增 @Disabled', 'NewTest.java:4 新增 @Ignore', 'NewTest.java:5 新增 assume', 'b.spec.ts:1 新增 .skip', 'b.spec.ts:2 新增 .only', 'b.spec.ts:3 新增 .fixme', 'b.spec.ts:4 新增 skip / only / todo 选项']) assert.ok(t.includes(w), w);
});
test('放宽：删掉 @Test 方法、删掉 test( 用例、删整个测试文件 → 不通过', () => {
  const r = checkLoosened(fixture({ head: { [`${T}/OldTest.java`]: 'class OldTest {\n  @Test\n  void keep() {}\n}\n', 'e2e/tests/a.spec.ts': null } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /删掉了测试 OldTest#second/);
  assert.match(text(r), /删掉了测试 e2e\/tests\/a\.spec\.ts::原有用例/);
});
test('放宽：调大超时 → 需人工确认（不算通过）；业务代码里的 timeout 不算', () => {
  const r = checkLoosened(fixture({ head: { 'e2e/tests/a.spec.ts': BASE_FILES['e2e/tests/a.spec.ts'] + "test.setTimeout(120_000);\n", [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace('void second() {}', 'void second() { await().atMost(Duration.ofSeconds(60)); }') } }));
  assert.equal(r.status, MANUAL);
  assert.match(text(r), /a\.spec\.ts:3 超时/);
  assert.match(text(r), /OldTest\.java:7 超时/);
  assert.equal(checkLoosened(fixture({ head: { 'crm-app/src/main/java/app/crm/A.java': 'class A { int timeoutSeconds = 30; }\n' } })).status, PASS);
  assert.equal(checkLoosened(fixture({ head: { [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace('void second() {}', 'void second() { clock.set(T0.plus(Duration.ofMinutes(16))); }') } })).status, PASS);
});

// ---------- 9 密钥 ----------
function fakeGitleaks(code) {
  const bin = mkdtempSync(join(tmpdir(), 'precheck-bin-'));
  made.push(bin);
  writeFileSync(join(bin, 'gitleaks'), `#!/bin/sh\nif [ "$1" = version ]; then echo 8.0.0-fake; exit 0; fi\necho "args: $*"\nexit ${code}\n`);
  chmodSync(join(bin, 'gitleaks'), 0o755);
  return bin;
}
function withPath(path, f) {
  const old = process.env.PATH;
  process.env.PATH = path;
  try { return f(); } finally { process.env.PATH = old; }
}
test('密钥：有 gitleaks 且没发现 → 通过（对分叉点..head 跑，不带 --config）', () => {
  const ctx = fixture();
  const r = withPath(`${fakeGitleaks(0)}:${process.env.PATH}`, () => checkSecrets(ctx));
  assert.equal(r.status, PASS, text(r));
  assert.match(text(r), new RegExp(`--log-opts=${ctx.mb}\\.\\.${ctx.headSha}`));
});
test('密钥：gitleaks 发现 → 不通过；本机没有 gitleaks → 跳过并写原因', () => {
  const ctx = fixture();
  const r = withPath(`${fakeGitleaks(1)}:${process.env.PATH}`, () => checkSecrets(ctx));
  assert.equal(r.status, FAIL);
  assert.doesNotMatch(text(r), /--config/);
  const s = withPath(dirname(process.execPath), () => checkSecrets(ctx));
  assert.equal(s.status, SKIP);
  assert.match(s.reason, /本机没有 gitleaks/);
  assert.match(s.reason, /以 CI 的 gitleaks 为准/);
});

// ---------- 10 提交作者 ----------
test('提交作者：占位邮箱、GitHub noreply、noreply@anthropic.com → 通过', () => {
  for (const e of ['outsource@example.invalid', '123+someone@users.noreply.github.com', 'noreply@anthropic.com']) assert.equal(checkCommits(fixture({ email: e })).status, PASS, e);
});
test('提交作者：别的邮箱 → 需人工确认（不算通过）', () => {
  const r = checkCommits(fixture({ email: 'someone@example.com' }));
  assert.equal(r.status, MANUAL);
  assert.match(text(r), /someone@example\.com/);
});

// ---------- 解析器和汇总 ----------
test('Java 测试方法：注解带括号和花括号、全限定注解名、注释里的 @Test 不算', () => {
  const { tests } = javaTests('class A {\n  // @Test void fake() {}\n  @org.junit.jupiter.api.Test\n  @ValueSource(ints = {1})\n  public void real() {}\n  @RepeatedTest(3) void rep() {}\n}\n');
  assert.deepEqual(tests.map((t) => t.name), ['real', 'rep']);
  assert.deepEqual(jsTests("test.describe('g', () => {});\nit('x', () => {});\nregex.test('y');\n").tests.map((t) => t.title), ['x']);
});
test('汇总：干净的分支 --no-completion、没有 gitleaks 只跳过 → 退出码 0；不传完成表 → 1；有一项不通过就是 1；CLI --json', () => {
  const ctx = fixture({ head: { [`${MIG}/V3__c.sql`]: 'CREATE TABLE c (id INT);\n', [`${T}/NewTest.java`]: 'class NewTest {\n  @Test void a() {}\n}\n' } });
  const results = withPath(dirname(process.execPath) + ':/usr/bin:/bin', () => runAll(ctx, { noCompletion: true }));
  assert.deepEqual(results.map((r) => r.status), [PASS, PASS, PASS, PASS, PASS, SKIP, PASS, PASS, SKIP, PASS], results.map(text).join('\n'));
  assert.equal(exitCode(results), 0);
  const noTable = withPath(dirname(process.execPath) + ':/usr/bin:/bin', () => runAll(ctx));
  assert.equal(noTable[5].status, FAIL);
  assert.equal(exitCode(noTable), 1);
  assert.equal(exitCode([...results, { status: MANUAL }]), 1);
  const bad = fixture({ head: { 'web/x.ts': 'x' } });
  const r = spawnSync(process.execPath, [join(HERE, 'precheck-outsource.mjs'), '--base', 'staging', '--head', 'feat', '--json'], { cwd: bad.repo, encoding: 'utf8' });
  assert.equal(r.status, 1, r.stderr);
  const j = JSON.parse(r.stdout);
  assert.equal(j.ok, false);
  assert.equal(j.results.find((x) => x.id === 5).status, FAIL);
  const usage = spawnSync(process.execPath, [join(HERE, 'precheck-outsource.mjs'), '--base', 'staging'], { cwd: bad.repo, encoding: 'utf8' });
  assert.equal(usage.status, 2);
  const both = spawnSync(process.execPath, [join(HERE, 'precheck-outsource.mjs'), '--base', 'staging', '--head', 'feat', '--completion', 'x.md', '--no-completion'], { cwd: bad.repo, encoding: 'utf8' });
  assert.equal(both.status, 2);
  assert.match(both.stderr, /只能二选一/);
  const skipped = spawnSync(process.execPath, [join(HERE, 'precheck-outsource.mjs'), '--base', 'staging', '--head', 'feat', '--no-completion'], { cwd: bad.repo, encoding: 'utf8' });
  assert.match(skipped.stdout, /\[6\] 完成表的证明测试真实存在：跳过（已明确跳过/);
  const text2 = spawnSync(process.execPath, [join(HERE, 'precheck-outsource.mjs'), '--base', 'staging', '--head', 'feat'], { cwd: bad.repo, encoding: 'utf8' });
  assert.match(text2.stdout, /\[5\] 不许碰的路径：不通过/);
  assert.match(text2.stdout, /退出码 1/);
});
