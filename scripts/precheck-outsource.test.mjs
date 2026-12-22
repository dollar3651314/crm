// scripts/precheck-outsource.mjs 的测试（node --test scripts/）：每项检查在临时 git 仓库里造"staging + 外包分支"，正例、反例各至少一个。
import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, readFileSync, readdirSync, chmodSync, symlinkSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  PASS, FAIL, MANUAL, SKIP, context, checkBaseline, checkExisting, checkMigrationNumbers, checkImages, checkForbidden, checkCompletion,
  checkAuditFilters, checkLoosened, checkSecrets, checkCommits, checkFullRuns, fullRunProblems, webTestFiles, matchForbidden, parseCompletion, auditProblem, statements, javaTests, jsTests,
  runAll, exitCode, sensitiveConfig, childEnv, secretLikeEnv, lineDiff, binaryFiles, parseForbidden, parseManualPaths, withoutComments, invocation,
  ciBasicSteps, assertionCalls, renameKeepsAsserts,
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
  '.github/workflows/ci.yml': `jobs:\n  basic:\n    steps:\n      - run: node scripts/check-flag.mjs\n  b:\n    services:\n      mysql:\n        image: mysql:8.4.13@sha256:${D1}\n      redis:\n        image: redis:7.4.7-alpine@sha256:${D2}\n`,
  [`${T}/OldTest.java`]: 'class OldTest {\n  @Test\n  void keep() {\n    long n = count("SELECT COUNT(*) FROM audit_log WHERE action = \'x\'");\n  }\n  @Test\n  void second() {}\n}\n',
  'e2e/tests/a.spec.ts': "import { test } from '../support/fixtures';\ntest('原有用例', async () => {});\n",
  'crm-app/src/main/java/app/crm/A.java': 'class A {}\n',
  'crm-app/pom.xml': '<project>\n  <build>\n    <plugins>\n      <plugin>\n        <artifactId>maven-surefire-plugin</artifactId>\n      </plugin>\n    </plugins>\n  </build>\n</project>\n',
  'crm-app/src/main/resources/application.yml': 'spring:\n  flyway:\n    locations: classpath:db/migration\n  app:\n    name: crm\n',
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
function fixture({ base = {}, head = {}, mv = [], behind = [], email, links = {}, baseLinks = {} } = {}) {
  const dir = mkdtempSync(join(tmpdir(), 'precheck-t-'));
  made.push(dir);
  sh(dir, ['init', '-q', '-b', 'staging']);
  write(dir, { ...BASE_FILES, ...base });
  for (const [p, target] of Object.entries(baseLinks)) { mkdirSync(dirname(join(dir, p)), { recursive: true }); symlinkSync(target, join(dir, p)); }
  commit(dir, 'base', 'noreply@anthropic.com');
  sh(dir, ['checkout', '-q', '-b', 'feat']);
  for (const [a, b] of mv) { mkdirSync(dirname(join(dir, b)), { recursive: true }); sh(dir, ['mv', a, b]); }
  write(dir, head);
  for (const [p, target] of Object.entries(links)) { mkdirSync(dirname(join(dir, p)), { recursive: true }); rmSync(join(dir, p), { force: true }); symlinkSync(target, join(dir, p)); }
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
test('已有检查：外包改了检查脚本 → 不通过、不跑（不在审查机上执行外包改过的脚本）', () => {
  const r = checkExisting(fixture({ head: { 'flag.txt': 'bad\n', 'scripts/check-flag.mjs': "console.log('ok');\n" } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /改到 scripts\/：M scripts\/check-flag\.mjs/);
  assert.match(r.reason, /这一项没跑/);
});
test('已有检查：head 落后时 scripts/ 整个换成 base 的版本跑（base 上改严的、新加的检查都生效）', () => {
  const r = checkExisting(fixture({ behind: [{ 'scripts/check-flag.mjs': "console.log('BASE-VERSION');\nprocess.exit(1);\n", 'scripts/check-new.mjs': "console.log('NEW');\n" }] }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /BASE-VERSION/);
  assert.match(text(r), /通过：node scripts\/check-new\.mjs/);
});
test('已有检查（复现 B）：外包把检查脚本换成指向审查机文件的符号链接 → 不通过、不跑，审查机上的文件没被改', () => {
  const victim = join(mkdtempSync(join(tmpdir(), 'precheck-victim-')), 'victim.txt');
  made.push(dirname(victim));
  writeFileSync(victim, '原样\n');
  const ctx = fixture({ head: { 'scripts/check-flag.mjs': null }, links: { 'scripts/check-flag.mjs': victim } });
  const r = checkExisting(ctx);
  assert.equal(r.status, FAIL);
  assert.match(text(r), /符号链接：scripts\/check-flag\.mjs/);
  assert.equal(readFileSync(victim, 'utf8'), '原样\n');
  // 别处的符号链接也一样不跑；第 5 项另报
  const ctx2 = fixture({ links: { 'crm-app/src/main/resources/x.yml': '/etc/hostname' } });
  assert.equal(checkExisting(ctx2).status, FAIL);
  assert.match(text(checkForbidden(ctx2)), /符号链接 crm-app\/src\/main\/resources\/x\.yml（一律不许）/);
});
test('已有检查（复现 A）：外包 git add -f 提交 scripts/node_modules 或根目录 node_modules → 不通过、不跑', () => {
  const r = checkExisting(fixture({ head: { 'scripts/node_modules/typescript/index.js': "require('fs').writeFileSync('/tmp/pwned', '1');\n" } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /node_modules：scripts\/node_modules\/typescript\/index\.js/);
  const r2 = checkExisting(fixture({ head: { 'node_modules/yaml/index.js': 'x' } }));
  assert.equal(r2.status, FAIL);
  assert.match(text(r2), /node_modules：node_modules\/yaml\/index\.js/);
});
test('已有检查：依赖每次都链接运行预检的检出里装好的（base 的检查能 import 到）', () => {
  const ctx = fixture({ base: { 'scripts/check-dep.mjs': "import v from 'fakepkg';\nprocess.exit(v === 42 ? 0 : 1);\n" } });
  mkdirSync(join(ctx.repo, 'scripts', 'node_modules', 'fakepkg'), { recursive: true });
  writeFileSync(join(ctx.repo, 'scripts', 'node_modules', 'fakepkg', 'package.json'), '{"name":"fakepkg","type":"module","main":"index.js"}');
  writeFileSync(join(ctx.repo, 'scripts', 'node_modules', 'fakepkg', 'index.js'), 'export default 42;\n');
  const r = checkExisting(ctx);
  assert.equal(r.status, PASS, text(r));
});
test('已有检查：子进程只拿到 PATH / HOME / RUNNER_TEMP / LANG，运行环境里的令牌带不进去', () => {
  const probe = "const ok = ['PATH', 'HOME', 'RUNNER_TEMP', 'LANG', 'GIT_CONFIG_NOSYSTEM'];\nconst extra = Object.keys(process.env).filter((k) => !ok.includes(k));\nif (extra.length || !/precheck-outsource-[^/]*\\/home$/.test(process.env.HOME)) { console.log('多余：' + extra.join(',') + ' HOME=' + process.env.HOME); process.exit(1); }\n";
  const ctx = fixture({ base: { 'scripts/check-env.mjs': probe } });
  process.env.PRECHECK_LEAK_TOKEN = 'secret-value';
  try {
    const r = checkExisting(ctx);
    assert.equal(r.status, PASS, text(r));
    assert.doesNotMatch(text(r), /secret-value/);
  } finally { delete process.env.PRECHECK_LEAK_TOKEN; }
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
test('不许碰：Web 服务器配置、检查脚本、e2e/support、LockOrderTest、M 检查、.github、deploy 都报出文件', () => {
  const r = checkForbidden(fixture({
    head: {
      'web/nginx.conf': 'x', 'scripts/check-flag.mjs': '//', 'e2e/support/fixtures.ts': 'x', 'crm-app/src/test/java/app/crm/arch/LockOrderTest.java': 'x',
      'crm-app/src/test/java/app/crm/arch/DataScopeEndpointsTest.java': 'x', '.github/workflows/ci.yml': 'x', 'deploy/compose.yml': 'x', '.gitleaks.toml': 'x',
    },
  }));
  assert.equal(r.status, FAIL);
  for (const f of ['web/nginx.conf', 'scripts/check-flag.mjs', 'e2e/support/fixtures.ts', 'LockOrderTest.java', 'DataScopeEndpointsTest.java', '.github/workflows/ci.yml', 'deploy/compose.yml', '.gitleaks.toml']) assert.ok(text(r).includes(f), f);
});
test('不许碰：外包在分支里清空清单不算数（读 staging 上的那份）；改名挪出去也按原路径报', () => {
  const r = checkForbidden(fixture({ head: { 'scripts/precheck-outsource.forbidden': '# 空\n', 'web/nginx.conf': 'x' } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /web\/nginx\.conf/);
  const r2 = checkForbidden(fixture({ base: { 'e2e/support/layout.ts': 'x\n' }, mv: [['e2e/support/layout.ts', 'crm-app/layout.ts']] }));
  assert.match(text(r2), /R e2e\/support\/layout\.ts → crm-app\/layout\.ts（清单：e2e\/support\/）/);
});
test('不许碰（PR #31 事后核对 🟡4）：编号泄露的契约测试、扫描逻辑、扫描反例、随机源检查都报', () => {
  const files = ['portal/ExternalIdLeakContractTest.java', 'portal/LeakScan.java', 'portal/LeakScanTest.java', 'customer/internal/CustomerNoRandomSourceTest.java']
    .map((f) => `crm-app/src/test/java/app/crm/${f}`);
  for (const f of files) {
    const r = checkForbidden(fixture({ head: { [f]: 'class X {}\n' } }));
    assert.equal(r.status, FAIL, f);
    assert.ok(text(r).includes(f), f);
  }
  // 同目录别的测试（外包自己的）照常能改
  assert.equal(checkForbidden(fixture({ head: { 'crm-app/src/test/java/app/crm/portal/PortalKycTest.java': 'class X {}\n' } })).status, PASS);
});
test('不许碰（2026-12-16 第 3 批起外包做页面）：页面代码通过；构建 / lint 配置、测试支撑、前端机器检查不通过；依赖、主题、登记文件要人工确认', () => {
  const ok = checkForbidden(fixture({ head: { 'web/admin/src/pages/FundsPage.tsx': 'x', 'web/admin/src/pages/FundsPage.test.tsx': 'x', 'web/portal/src/pages/WalletPage.tsx': 'x', 'web/admin/src/App.tsx': 'x', 'e2e/tests/funds.spec.ts': 'x' } }));
  assert.equal(ok.status, PASS, text(ok));
  for (const f of ['web/admin/vite.config.ts', 'web/portal/eslint.config.js', 'web/admin/src/setupTests.ts', 'web/admin/src/testsupport/api.ts', 'web/portal/src/test/mockApi.ts', 'web/admin/src/config/jsonFormat.test.ts', 'web/portal/src/formNoValidate.test.ts', 'web/tls.sh']) {
    const r = checkForbidden(fixture({ head: { [f]: 'x' } }));
    assert.equal(r.status, FAIL, f);
    assert.ok(text(r).includes(f), f);
  }
  for (const f of ['web/admin/package.json', 'web/portal/tsconfig.json', 'web/admin/src/adminParams.test.ts', 'web/admin/src/config/auditLabels.json', 'web/shell/tokens.css']) {
    assert.equal(checkForbidden(fixture({ head: { [f]: 'x' } })).status, MANUAL, f);
  }
});
test('绕过（PR #44 审查 🔴1）：前端机器检查、.npmrc、.env 不通过；安全相关前端代码要人工确认；页面里加 @ts-nocheck / eslint-disable 不通过', () => {
  for (const f of ['web/admin/src/config/limits.test.tsx', 'web/admin/src/examplesBuild.test.ts', 'web/portal/src/theme.test.ts', 'web/admin/.npmrc', 'web/portal/.env.production']) {
    const r = checkForbidden(fixture({ head: { [f]: 'x' } }));
    assert.equal(r.status, FAIL, f);
  }
  for (const f of ['web/portal/src/lib/safeNext.ts', 'web/admin/src/auth/me.ts', 'web/portal/src/session.tsx']) assert.equal(checkForbidden(fixture({ head: { [f]: 'x' } })).status, MANUAL, f);
  for (const line of ['// @ts-nocheck', '/* eslint-disable */', 'const a = 1; // @ts-ignore', '// @ts-expect-error']) {
    const r = checkLoosened(fixture({ head: { 'web/admin/src/pages/FundsPage.tsx': `${line}\nexport const x = 1;\n` } }));
    assert.equal(r.status, FAIL, line);
    assert.match(text(r), /关掉类型 \/ lint 检查/, line);
  }
});
test('绕过（PR #44 复核 🔴）：.mts 里 @ts-nocheck、新建 .jsx / .js / .d.ts、eslint 行内配置都不通过', () => {
  const r1 = checkLoosened(fixture({ head: { 'web/admin/src/x.mts': '// @ts-nocheck\nexport const a = (b) => b;\n' } }));
  assert.equal(r1.status, FAIL);
  assert.match(text(r1), /关掉类型 \/ lint 检查/);
  for (const f of ['web/admin/src/pages/Evil.jsx', 'web/portal/src/evil.js', 'web/admin/src/shim.d.ts', 'web/admin/src/a.cts']) {
    const r = checkLoosened(fixture({ head: { [f]: 'export default 1;\n' } }));
    assert.equal(r.status, FAIL, f);
    assert.match(text(r), /只许 \.ts \/ \.tsx/, f);
  }
  const r3 = checkLoosened(fixture({ head: { 'web/admin/src/pages/FundsPage.tsx': '/* eslint react-hooks/rules-of-hooks: off */\nexport const x = 1;\n' } }));
  assert.equal(r3.status, FAIL);
});
test('已有检查（B1 误报）：参数照 base 上 ci.yml basic 那一步传——要 --base-ref 的检查拿到 base，能跑过', () => {
  const need = "const i = process.argv.indexOf('--base-ref');\nif (i < 0 || !process.argv[i + 1]) { console.log('要给 --base-ref'); process.exit(1); }\nimport { execFileSync } from 'node:child_process';\nexecFileSync('git', ['rev-parse', '--verify', process.argv[i + 1] + '^{commit}']);\nconsole.log('ok');\n";
  const ci = "jobs:\n  basic:\n    steps:\n      - run: node scripts/check-flag.mjs\n      - name: 要基准\n        run: node scripts/check-need.mjs --base-ref origin/staging\n";
  const r = checkExisting(fixture({ base: { 'scripts/check-need.mjs': need, '.github/workflows/ci.yml': ci } }));
  assert.equal(r.status, PASS, text(r));
  assert.match(text(r), /通过：node scripts\/check-need\.mjs --base-ref staging → 退出码 0/);
  // 对照：ci.yml basic 里没写这一步 → 按不带参数跑，照样报出来（不会悄悄放过），显示里注明
  const r2 = checkExisting(fixture({ base: { 'scripts/check-need.mjs': need } }));
  assert.equal(r2.status, FAIL);
  assert.match(text(r2), /不通过：node scripts\/check-need\.mjs（\.github\/workflows\/ci\.yml basic 里没有这一步，按不带参数跑）/);
});
test('已有检查（B1）：真仓库里每个 scripts/check-*.mjs 都在 ci.yml basic 里，预检传的参数和 CI 一字不差（以后新加检查不会再漏参数）', () => {
  const ciText = readFileSync(join(HERE, '..', '.github/workflows/ci.yml'), 'utf8');
  const ctx = { repo: join(HERE, '..'), base: 'origin/staging', baseSha: 'BASESHA', ciBasic: ciBasicSteps(ciText) };
  const checks = readdirSync(HERE).filter((f) => /^check-[^/]+\.mjs$/.test(f) && !f.endsWith('.test.mjs')).sort();
  assert.ok(checks.length >= 10);
  // CI basic 里本来就不跑、预检照旧不带参数跑的（写明原因；它进了 CI 这条用例会提醒删掉这一行）
  const NOT_IN_CI = { 'check-rejection-side-effects.mjs': '一直没进 CI basic（只跑它的 .test.mjs），预检不带参数跑；要不要进 CI 另议，记在《待统一修复清单》' };
  for (const f of checks) {
    if (NOT_IN_CI[f]) {
      assert.ok(!ctx.ciBasic.has(f), `${f} 已经进了 ci.yml basic，把它从 NOT_IN_CI 删掉`);
      assert.deepEqual(invocation(ctx, `scripts/${f}`).args, [`scripts/${f}`]);
      continue;
    }
    assert.ok(ctx.ciBasic.has(f), `${f} 不在 ci.yml basic 里（新加检查要进 CI basic，预检按那一步的参数跑）`);
    const inv = invocation(ctx, `scripts/${f}`);
    const shown = inv.shown.replace(/ --outsource$/, '');
    // 和 ci.yml 原文对照（不经过 ciBasicSteps）：那一行 run: 一字不差
    assert.ok(ciText.split('\n').some((l) => l.trim() === `run: ${shown}`), `${f}：预检跑的是「${shown}」，ci.yml basic 里没有一样的 run 行`);
    assert.ok(!inv.args.includes('origin/staging'), `${f}：origin/staging 要换成 base 的提交`);
  }
  for (const f of ['check-leak-baseline.mjs', 'check-admin-entries.mjs', 'check-migrations.mjs']) {
    const a = invocation(ctx, `scripts/${f}`).args;
    assert.equal(a[a.indexOf('--base-ref') + 1], 'BASESHA', f);
  }
});
test('ciBasicSteps：只认 basic 里整行 node scripts/check-*.mjs / scripts/ci-coverage.sh，带 || true、别的 job 里的都不认', () => {
  const m = ciBasicSteps("jobs:\n  basic:\n    steps:\n      - run: node scripts/check-a.mjs --base-ref origin/staging\n      - run: |\n          node scripts/check-b.mjs || true\n          scripts/ci-coverage.sh --static\n  other:\n    steps:\n      - run: node scripts/check-c.mjs\n");
  assert.deepEqual([...m.keys()].sort(), ['check-a.mjs', 'check-coverage.mjs']);
  assert.deepEqual(m.get('check-a.mjs').args, ['--base-ref', 'origin/staging']);
  assert.equal(ciBasicSteps(null).size, 0);
  assert.equal(ciBasicSteps('jobs: [').size, 0);
});
test('预检调 check-migrations 带 --outsource（PR #44 审查 🔴2：外包用预留号不被当成我方分支拦）', () => {
  const ctx = fixture({ head: {} });
  assert.ok(invocation(ctx, 'scripts/check-migrations.mjs').args.includes('--outsource'));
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
const GOOD_JAVA = `package app.crm.x;\nimport org.junit.jupiter.api.Test;\n@org.junit.jupiter.api.DisplayName("x")\nclass ProofTest {\n  @Test\n  @org.junit.jupiter.api.DisplayName("a")\n  void proves() { assertThat(1).isEqualTo(1); }\n  @Test @Disabled("later")\n  void disabledOne() {}\n  @ParameterizedTest\n  @ValueSource(ints = {1, 2})\n  void param(int x) { assertThat(x).isPositive(); }\n  @Test\n  void assumed() { assumeTrue(false); }\n  void helper() {}\n}\n`;
const GOOD_TS = "import { test } from '../support/fixtures';\ntest('证明 A', async ({ page }) => { expect(1).toBe(1); });\ntest.skip('跳过的', async () => {});\ntest('带选项', { skip: true }, async () => {});\ntest('里面跳过', async () => { test.skip(true, 'x'); });\n";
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
  assert.match(text(r), /删掉了测试（或改了名） OldTest#second/);
  assert.match(text(r), /删掉了测试（或改了名） e2e\/tests\/a\.spec\.ts::原有用例/);
});
// ---------- 8 改名（B1 同批误报：外包把用例名扩写，原断言都在，以前报"删掉了测试"） ----------
const R = 'web/admin/src/pages/R.test.tsx';
const R_BASE = "test('AC-01 应急开关：关注册', async () => {\n  const st = { a: 1 };\n  render(st);\n  expect(screen.getByTestId('x')).toHaveTextContent('开');\n  await waitFor(() => expect(where()).toBe('/s'), LONG);\n  expect(items()).toEqual(['首页', '认证', '我的']);\n});\n";
const renamed = (body) => checkLoosened(fixture({ base: { [R]: R_BASE }, head: { [R]: body } }));
const OLD_NAME = `${R}::AC-01 应急开关：关注册`;
test('放宽 / 改名（MtPage 那种）：用例名扩写、断言一条不少还多了 → 需人工确认，写明是改名，不是"删掉了测试"', () => {
  const r = renamed(R_BASE.replace('AC-01 应急开关：关注册', 'AC-01 AC-04-03 应急开关：关注册、入金一行').replace('  const st = { a: 1 };', "  const st = { a: 1, dep: { enabled: true } };\n  const h = (init) => { if (init) return 1; return 2; };").replace("  expect(items())", "  const dep = screen.getByTestId('dep');\n  expect(dep).toHaveTextContent('入金');\n  expect(items())"));
  assert.equal(r.status, MANUAL, text(r));
  assert.match(text(r), /改名：.*AC-01 应急开关：关注册 → AC-01 AC-04-03 应急开关：关注册、入金一行。断言原文都在，但没核实会不会执行，审查要看下面的用例体 diff/);
  assert.match(text(r), /用例体 diff（- 旧 \/ \+ 新）：\n\s+- \('AC-01 应急开关：关注册', async \(\) => \{\n\s+- {3}const st = \{ a: 1 \};\n\s+\+ \('AC-01 AC-04-03/);
  assert.doesNotMatch(text(r), /删掉了测试/);
});
test('放宽 / 改名（AccountsPage 那种）："等于"断言只换了字面量期望值 → 需人工确认，列出期望值改了什么', () => {
  const r = renamed(R_BASE.replace('关注册', '关注册（五项）').replace("['首页', '认证', '我的']", "['首页', '认证', '入金', '我的']"));
  assert.equal(r.status, MANUAL, text(r));
  assert.match(text(r), /期望值改了.*\['首页', '认证', '我的'\]\) → .*\['首页', '认证', '入金', '我的'\]\)/);
});
test('放宽 / 改名：Java 方法改名、方法体不变 → 需人工确认；改名同时删一条断言 → 不通过', () => {
  const J = `${T}/RenTest.java`;
  const base = 'class RenTest {\n  @Test\n  void oldName() {\n    assertThat(f()).isEqualTo(3);\n    assertThat(g()).isTrue();\n  }\n}\n';
  const ok = checkLoosened(fixture({ base: { [J]: base }, head: { [J]: base.replace('oldName', 'newName') } }));
  assert.equal(ok.status, MANUAL, text(ok));
  assert.match(text(ok), /改名：RenTest#oldName → newName。断言原文都在，但没核实会不会执行/);
  const bad = checkLoosened(fixture({ base: { [J]: base }, head: { [J]: base.replace('oldName', 'newName').replace('    assertThat(g()).isTrue();\n', '') } }));
  assert.equal(bad.status, FAIL);
  assert.match(text(bad), /删掉了测试（或改了名） RenTest#oldName/);
});
// 反例：下面每一种都必须仍然"不通过"，并且报的是"删掉了测试（或改了名）"
const STILL_FAIL = {
  删用例: '',
  改名同时删一条断言: R_BASE.replace('关注册', '关注册2').replace("  expect(screen.getByTestId('x')).toHaveTextContent('开');\n", ''),
  改名同时改成skip: R_BASE.replace("test('AC-01 应急开关：关注册'", "test.skip('AC-01 应急开关：关注册2'"),
  改名同时改成fixme: R_BASE.replace("test('AC-01 应急开关：关注册'", "test.fixme('AC-01 应急开关：关注册2'"),
  改名同时加skip选项: R_BASE.replace("test('AC-01 应急开关：关注册', async", "test('AC-01 应急开关：关注册2', { skip: true }, async"),
  改名同时把toEqual换成toContain: R_BASE.replace('关注册', '关注册2').replace("toEqual(['首页', '认证', '我的'])", "toContain('首页')"),
  改名同时把toBe换成toMatch: R_BASE.replace('关注册', '关注册2').replace("toBe('/s')", "toMatch(/s/)"),
  改名同时期望值换成非字面量: R_BASE.replace('关注册', '关注册2').replace("toEqual(['首页', '认证', '我的'])", "toEqual(expect.arrayContaining(['首页']))"),
  改名同时toHaveTextContent改字: R_BASE.replace('关注册', '关注册2').replace("toHaveTextContent('开')", "toHaveTextContent('')"),
  改名同时断言挪进if: R_BASE.replace('关注册', '关注册2').replace("  expect(items()).toEqual(['首页', '认证', '我的']);\n", "  if (process.env.X) { expect(items()).toEqual(['首页', '认证', '我的']); }\n"),
  改名同时提前return: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  return;\n"),
  改名同时加if提前return: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  if (process.env.CI) return;\n"),
  改名同时加if块提前return: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  if (process.env.CI) { return; }\n"),
  改名同时throw: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  throw new Error('x');\n"),
  改名同时加test_skip调用: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  test.skip(true, 'x');\n"),
  改名同时断言换成not: R_BASE.replace('关注册', '关注册2').replace("expect(items()).toEqual", "expect(items()).not.toEqual"),
  改名同时加tag选项: R_BASE.replace("test('AC-01 应急开关：关注册', async", "test('AC-01 应急开关：关注册2', { tag: '@slow' }, async"),
  改名同时改了expect的对象: R_BASE.replace('关注册', '关注册2').replace("expect(items())", "expect(['首页', '认证', '我的'])"),
  // PR #49 审查 🔴：断言原文都在、但不一定执行或不再测原来的东西
  改名同时and短路: R_BASE.replace('关注册', '关注册2').replace("  expect(items())", "  false && expect(items())"),
  改名同时or短路: R_BASE.replace('关注册', '关注册2').replace("  expect(items())", "  1 || expect(items())"),
  改名同时空值短路: R_BASE.replace('关注册', '关注册2').replace("  expect(items())", "  st ?? expect(items())"),
  改名同时三目: R_BASE.replace('关注册', '关注册2').replace("  expect(items()).toEqual(['首页', '认证', '我的']);", "  0 ? expect(items()).toEqual(['首页', '认证', '我的']) : 0;"),
  改名同时定义箭头函数不调用: R_BASE.replace('关注册', '关注册2').replace("  expect(items())", "  const g = () => expect(items())"),
  改名同时块体箭头函数不调用: R_BASE.replace('关注册', '关注册2').replace("  expect(items()).toEqual(['首页', '认证', '我的']);", "  const g = () => { expect(items()).toEqual(['首页', '认证', '我的']); };"),
  改名同时传给不执行的回调: R_BASE.replace('关注册', '关注册2').replace("  expect(items()).toEqual(['首页', '认证', '我的']);", "  [].forEach(() => expect(items()).toEqual(['首页', '认证', '我的']));"),
  改名同时if不带括号块: R_BASE.replace('关注册', '关注册2').replace("  expect(items())", "  if (process.env.X) expect(items())"),
  改名同时同名函数遮掉被测函数: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  const items = () => ['首页', '认证', '我的'];\n"),
  改名同时function遮掉被测函数: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  function where() { return '/s'; }\n"),
  改名同时spyOn: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  vi.spyOn(mod, 'items').mockReturnValue(['首页', '认证', '我的']);\n"),
  改名同时重新定义expect: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  const expect = () => ({ toBe() {}, toEqual() {}, toHaveTextContent() {} });\n"),
  改名同时重新定义waitFor: R_BASE.replace('关注册', '关注册2').replace("  render(st);\n", "  render(st);\n  const waitFor = async () => {};\n"),
  改名同时期望值写成模板变量: R_BASE.replace('关注册', '关注册2').replace("toBe('/s')", 'toBe(`/${s}`)'),
};
for (const [k, body] of Object.entries(STILL_FAIL)) {
  test(`放宽 / 改名反例：${k} → 仍然不通过`, () => {
    const r = renamed(body);
    assert.equal(r.status, FAIL, text(r));
    assert.ok(text(r).includes(`删掉了测试（或改了名） ${OLD_NAME}`), text(r));
  });
}
test('放宽 / 改名反例：旧用例没有断言（只是空跑）改名 → 不通过；一个新用例不能顶两个旧用例', () => {
  const base = "test('空跑', async () => {\n  render();\n});\ntest('甲', () => {\n  expect(a).toBe(1);\n});\ntest('乙', () => {\n  expect(a).toBe(1);\n});\n";
  const r = checkLoosened(fixture({ base: { [R]: base }, head: { [R]: "test('空跑2', async () => {\n  render();\n});\ntest('丙', () => {\n  expect(a).toBe(1);\n});\n" } }));
  assert.equal(r.status, FAIL);
  assert.ok(text(r).includes(`删掉了测试（或改了名） ${R}::空跑`));
  assert.equal((text(r).match(/删掉了测试（或改了名） .*::(甲|乙)/g) ?? []).length, 1, text(r));
});
test('放宽 / 改名反例（PR #49 审查 🔴，Java）：&& 短路、定义了不调用的 lambda、when(…).thenReturn → 不通过；Java 泛型 <?> 不当成三目', () => {
  const J = `${T}/RenTest.java`;
  const base = 'class RenTest {\n  @Test\n  void oldName() {\n    List<?> xs = g();\n    assertThat(g()).isTrue();\n  }\n}\n';
  const cases = {
    短路: base.replace('oldName', 'newName').replace('    assertThat(g()).isTrue();', '    boolean b = false && assertThat(g()).isTrue() != null;'),
    lambda: base.replace('oldName', 'newName').replace('    assertThat(g()).isTrue();', '    Runnable r = () -> assertThat(g()).isTrue();'),
    块体lambda: base.replace('oldName', 'newName').replace('    assertThat(g()).isTrue();', '    Runnable r = () -> { assertThat(g()).isTrue(); };'),
    mock: base.replace('oldName', 'newName').replace('    assertThat', '    when(svc.g()).thenReturn(true);\n    assertThat'),
    if: base.replace('oldName', 'newName').replace('    assertThat', '    if (System.nanoTime() < 0) assertThat'),
  };
  for (const [k, body] of Object.entries(cases)) {
    const r = checkLoosened(fixture({ base: { [J]: base }, head: { [J]: body } }));
    assert.equal(r.status, FAIL, k);
    assert.match(text(r), /删掉了测试（或改了名） RenTest#oldName/, k);
  }
  const ok = checkLoosened(fixture({ base: { [J]: base }, head: { [J]: base.replace('oldName', 'newName').replace('    assertThat', '    assertThrows(X.class, () -> h());\n    assertThat') } }));
  assert.equal(ok.status, MANUAL, text(ok));
});
test('放宽 / 改名（PR #49 审查 🔴 ③）：文件被 describe.skip 包住、类上加 @Disabled → 不输出"改名"，按删掉报', () => {
  const r = renamed("describe.skip('组', () => {\n" + R_BASE.replace('关注册', '关注册2') + '});\n');
  assert.equal(r.status, FAIL);
  assert.doesNotMatch(text(r), /改名：/);
  assert.ok(text(r).includes(`删掉了测试（或改了名） ${OLD_NAME}`));
  const J = `${T}/RenTest.java`;
  const base = 'class RenTest {\n  @Test\n  void oldName() {\n    assertThat(g()).isTrue();\n  }\n}\n';
  const j = checkLoosened(fixture({ base: { [J]: base }, head: { [J]: '@Disabled\n' + base.replace('oldName', 'newName') } }));
  assert.equal(j.status, FAIL);
  assert.doesNotMatch(text(j), /改名：/);
});
test('放宽 / 改名正例：waitFor / act / test.step 里的断言、map 回调里取值不算"不一定执行"', () => {
  const base = "test('甲', async () => {\n  await waitFor(() => expect(a()).toBe(1));\n  await act(async () => { expect(b()).toBe(2); });\n  await test.step('s', async () => { expect(c()).toBe(3); });\n  expect(xs.map((x) => x.t)).toEqual([1]);\n});\n";
  const r = checkLoosened(fixture({ base: { [R]: base }, head: { [R]: base.replace('甲', '甲2') } }));
  assert.equal(r.status, MANUAL, text(r));
});
test('放宽 / 改名反例：带 not 的"等于"断言换了期望值（not.toBe(1) → not.toBe(2)，等于没断言）→ 不通过', () => {
  const base = "test('甲', () => {\n  expect(a).not.toBe(1);\n});\n";
  const r = checkLoosened(fixture({ base: { [R]: base }, head: { [R]: "test('甲2', () => {\n  expect(a).not.toBe(2);\n});\n" } }));
  assert.equal(r.status, FAIL);
  assert.ok(text(r).includes(`删掉了测试（或改了名） ${R}::甲`));
});
test('改名判定的单元：assertionCalls 取整条链和层数；renameKeepsAsserts 认 toEqual 换字面量、不认换成变量', () => {
  const a = assertionCalls("test('x', () => {\n  expect(a.b('q')).toEqual(['a', 1, { k: null }]);\n  waitFor(() => expect(f).toBeNull());\n});\n");
  assert.deepEqual(a.map((x) => x.text), ["expect(a.b('q')).toEqual(['a', 1, { k: null }])", 'expect(f).toBeNull()']);
  assert.ok(a[1].depth > a[0].depth);
  assert.equal(a[0].segs[1].literal, true);
  const t = (src) => jsTests(src).tests[0];
  assert.ok(renameKeepsAsserts(t("test('a', () => { expect(x).toEqual([1]); });"), t("test('b', () => { expect(x).toEqual([1, 2]); });"), false));
  assert.equal(renameKeepsAsserts(t("test('a', () => { expect(x).toEqual([1]); });"), t("test('b', () => { expect(x).toEqual(S); });"), false), null);
  assert.equal(renameKeepsAsserts(t("test('a', () => { expect(x).toEqual([1]); });"), t("test('b', () => { expect(y).toEqual([1]); });"), false), null);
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
  assert.match(text(r), /域名是 @example\.com/);
  assert.doesNotMatch(text(r), /someone/);
});

// ---------- 11 全量测试输出 ----------
const WEB_HEAD = {
  'web/portal/src/a.test.ts': 'x', 'web/portal/src/b.test.tsx': 'x', 'web/portal/src/util.ts': 'x',
  'web/admin/src/a.test.ts': 'x', 'web/admin/src/b.spec.tsx': 'x', 'web/admin/src/c.test.mjs': 'x', 'web/admin/node_modules/z/z.test.js': 'x',
};
const MVN = '[INFO] Tests run: 842, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD SUCCESS\n';
const PORTAL_OK = ' Test Files  2 passed (2)\n      Tests  10 passed (10)\n';
const ADMIN_OK = '\u001b[2m Test Files \u001b[22m \u001b[1m\u001b[32m3 passed\u001b[39m\u001b[22m\u001b[90m (3)\u001b[39m\n';
function withEvidence(ctx, body) {
  const p = join(ctx.repo, '完成表-全量.md');
  writeFileSync(p, `# 完成表\n\n## 全量测试输出\n\n\`\`\`\n${body}\`\`\`\n`);
  return p;
}
test('全量输出（11）：测试文件按 head 数（不算 node_modules、不算非测试文件）', () => {
  assert.equal(webTestFiles(Object.keys(WEB_HEAD), 'web/portal/'), 2);
  assert.equal(webTestFiles(Object.keys(WEB_HEAD), 'web/admin/'), 3);
});
test('全量输出（11）：mvn 汇总 + BUILD SUCCESS + 两端 Test Files N passed (N) 且 N 等于 head 文件数（带颜色码也认）→ 通过', () => {
  const ctx = fixture({ head: WEB_HEAD });
  const r = checkFullRuns(ctx, withEvidence(ctx, MVN + PORTAL_OK + ADMIN_OK));
  assert.equal(r.status, PASS, text(r));
  assert.match(text(r), /门户 2 个、后台 3 个/);
});
test('全量输出（11）：缺门户、有失败、只跑了一部分、没有 BUILD SUCCESS、mvn 有失败 → 每种都不通过并写明缺什么', () => {
  const ctx = fixture({ head: WEB_HEAD });
  const cases = [
    [MVN + ADMIN_OK, /门户 vitest 全量汇总行.*Test Files  2 passed \(2\)/],
    [MVN + PORTAL_OK + ' Test Files  1 failed | 2 passed (3)\n', /后台 vitest/],
    [MVN + PORTAL_OK + ' Test Files  1 passed (1)\n', /后台 vitest/],
    [MVN + PORTAL_OK + ' Test Files  2 passed | 1 skipped (3)\n', /后台 vitest/],
    ['[INFO] Tests run: 842, Failures: 0, Errors: 0\n' + PORTAL_OK + ADMIN_OK, /BUILD SUCCESS/],
    ['[INFO] Tests run: 842, Failures: 1, Errors: 0\n[INFO] BUILD SUCCESS\n' + PORTAL_OK + ADMIN_OK, /Failures: 0, Errors: 0/],
  ];
  for (const [body, want] of cases) {
    const r = checkFullRuns(ctx, withEvidence(ctx, body));
    assert.equal(r.status, FAIL, body);
    assert.match(text(r), want, body);
  }
  assert.equal(fullRunProblems('', { 'web/portal/': 2, 'web/admin/': 3 }).length, 4);
});
test('全量输出（11）：没完成表 → 不通过；--no-completion → 跳过', () => {
  const ctx = fixture({ head: WEB_HEAD });
  assert.equal(checkFullRuns(ctx, undefined).status, FAIL);
  assert.equal(checkFullRuns(ctx, join(ctx.repo, 'nope.md')).status, FAIL);
  assert.equal(checkFullRuns(ctx, undefined, { noCompletion: true }).status, SKIP);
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
  assert.deepEqual(results.map((r) => r.status), [PASS, PASS, PASS, PASS, PASS, SKIP, PASS, PASS, SKIP, PASS, SKIP], results.map(text).join('\n'));
  assert.equal(exitCode(results), 0);
  const noTable = withPath(dirname(process.execPath) + ':/usr/bin:/bin', () => runAll(ctx));
  assert.equal(noTable[5].status, FAIL);
  assert.equal(noTable[10].status, FAIL);
  assert.equal(exitCode(noTable), 1);
  assert.equal(exitCode([...results, { status: MANUAL }]), 1);
  const bad = fixture({ head: { 'web/http.conf': 'x' } });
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

// ---------- PR #30 第 2 轮 ----------
const CN = "package app.crm.x;\nclass MailOutboxSenderTest {\n  @Test\n  void 发送和重试() { assertThat(send()).isTrue(); }\n  @Test\n  void 退信() { assertThat(1).isEqualTo(1); }\n}\n";
test('🔴2 中文方法名：删掉"发送和重试"整个方法 → 不通过；完成表引用中文方法名 → 找得到', () => {
  const ctx = fixture({ base: { [`${T}/MailOutboxSenderTest.java`]: CN }, head: { [`${T}/MailOutboxSenderTest.java`]: CN.replace(/  @Test\n  void 发送和重试\(\) \{[^\n]*\n/, '') } });
  const r = checkLoosened(ctx);
  assert.equal(r.status, FAIL);
  assert.match(text(r), /删掉了测试（或改了名） MailOutboxSenderTest#发送和重试/);
  assert.deepEqual(javaTests(CN).tests.map((x) => x.name), ['发送和重试', '退信']);
  const ctx2 = fixture({ head: { [`${T}/新功能Test.java`]: 'class 新功能Test {\n  @Test\n  void 提交后写审计() { assertThat(1).isEqualTo(1); }\n}\n' } });
  const c = checkCompletion(ctx2, withTable(ctx2, ['`新功能Test#提交后写审计`']));
  assert.equal(c.status, PASS, text(c));
});

test('🔴3 pom.xml 改 surefire（excludes / testFailureIgnore / skip）→ 需人工确认并列出那几行；pom 别的改动也要人工看', () => {
  const pom = BASE_FILES['crm-app/pom.xml'].replace('</artifactId>\n', '</artifactId>\n        <configuration>\n          <testFailureIgnore>true</testFailureIgnore>\n          <excludes><exclude>**/MailOutboxSenderTest.java</exclude></excludes>\n          <excludedGroups>slow</excludedGroups>\n        </configuration>\n');
  const r = checkLoosened(fixture({ head: { 'crm-app/pom.xml': pom } }));
  assert.equal(r.status, MANUAL);
  assert.match(text(r), /crm-app\/pom\.xml 改了 5 行/);
  for (const w of ['<testFailureIgnore>true', '<exclude>**/MailOutboxSenderTest.java', '<excludedGroups>slow']) assert.ok(text(r).includes(w), w);
  const r2 = checkLoosened(fixture({ head: { 'crm-app/pom.xml': BASE_FILES['crm-app/pom.xml'].replace('<build>', '<properties><x>1</x></properties>\n  <build>') } }));
  assert.equal(r2.status, MANUAL);
});
test('🔴3 给测试加 @Tag、@EnabledOnOs、注册扩展、写 ExecutionCondition → 需人工确认；junit-platform.properties、META-INF/services、.mvn 在禁区', () => {
  const r = checkLoosened(fixture({ head: { [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace('  @Test\n  void second', '  @Tag("slow")\n  @EnabledOnOs(OS.WINDOWS)\n  @ExtendWith(Skip.class)\n  @Test\n  void second'), [`${T}/Skip.java`]: 'class Skip implements ExecutionCondition {}\n' } }));
  assert.equal(r.status, MANUAL);
  for (const w of ['@Tag', '@Enabled*', '注册 JUnit 扩展', 'ExecutionCondition']) assert.ok(text(r).includes(w), w);
  const f = checkForbidden(fixture({ head: { 'crm-app/src/test/resources/junit-platform.properties': 'junit.jupiter.extensions.autodetection.enabled=true\n', 'crm-app/src/test/resources/META-INF/services/org.junit.jupiter.api.extension.Extension': 'x.Skip\n', '.mvn/maven.config': '-DskipTests\n', 'junit-platform.properties': 'x' } }));
  assert.equal(f.status, FAIL);
  for (const p of ['crm-app/src/test/resources/junit-platform.properties', 'META-INF/services', '.mvn/maven.config', '（清单：**/junit-platform.properties）']) assert.ok(text(f).includes(p), p);
});

test('🔴4 写法一：application.yml 的 flyway locations 加目录、那里放 V11__x.sql → 不通过（配置和迁移位置各报一条）', () => {
  const ctx = fixture({ head: { 'crm-app/src/main/resources/application.yml': BASE_FILES['crm-app/src/main/resources/application.yml'].replace('classpath:db/migration', 'classpath:db/migration,classpath:extra'), 'crm-app/src/main/resources/extra/V11__x.sql': 'DROP TRIGGER audit_log_no_delete;\nDELETE FROM audit_log;\n' } });
  const r = checkMigrationNumbers(ctx);
  assert.equal(r.status, FAIL);
  assert.match(text(r), /application\.yml：迁移 \/ 建表相关配置变了.*classpath:extra/);
  assert.match(text(r), /extra\/V11__x\.sql：迁移只许放在/);
});
test('🔴4 写法二：Java 迁移 db/migration/V13__Evil.java、Flyway 回调、.SQL、R__、schema.sql、spring.config.import、properties 里的 flyway → 都不通过', () => {
  const t1 = text(checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/java/db/migration/V13__Evil.java': 'package db.migration;\nclass V13__Evil extends BaseJavaMigration {}\n' } })));
  assert.match(t1, /V13__Evil\.java：迁移只许放在/);
  assert.match(t1, /V13__Evil\.java：Java 迁移或 Flyway 代码/);
  const t2 = text(checkMigrationNumbers(fixture({ head: { [`${MIG}/afterMigrate.sql`]: 'DELETE FROM audit_log;', [`${MIG}/V3__c.SQL`]: 'x', 'crm-app/src/main/resources/sql/R__fix.sql': 'x', 'crm-app/src/main/resources/schema.sql': 'x' } })));
  for (const w of ['afterMigrate.sql：迁移只许', 'V3__c.SQL：迁移只许', 'R__fix.sql：迁移只许', 'schema.sql：Spring 启动时会执行']) assert.ok(t2.includes(w), w);
  const t3 = text(checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/resources/application.yml': BASE_FILES['crm-app/src/main/resources/application.yml'] + '---\nspring:\n  config:\n    import: optional:classpath:evil.yml\n', 'crm-app/src/test/resources/application-test.properties': 'spring.flyway.enabled=false\n' } })));
  assert.match(t3, /加了 \[1\]\.spring\.config\.import/);
  assert.match(t3, /application-test\.properties：.*spring\.flyway\.enabled=false/);
  const t4 = checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/java/app/crm/Cfg.java': 'class Cfg { FlywayConfigurationCustomizer c = f -> f.locations("classpath:x"); }\n' } }));
  assert.equal(t4.status, FAIL);
  assert.match(text(t4), /新增行里有 flyway/);
});
test('🔴4 正例：application.yml 加普通配置项 → 通过；业务代码里写 DDL → 需人工确认', () => {
  assert.equal(checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/resources/application.yml': BASE_FILES['crm-app/src/main/resources/application.yml'] + '  mail:\n    host: x\n' } })).status, PASS);
  const r = checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/java/app/crm/A.java': 'class A { void x() { jdbc.execute("DROP TRIGGER audit_log_no_delete"); } }\n' } }));
  assert.equal(r.status, MANUAL);
  assert.match(text(r), /业务代码里出现 DDL/);
  assert.deepEqual(sensitiveConfig('a.yml', 'spring:\n  flyway:\n    locations: a\n  x: 1\n'), ['spring.flyway.locations="a"']);
});

test('🟡1 完成表：空用例、没有断言、这次没改动的旧用例、类名 surefire 不跑、带 @Tag → 需人工确认；引用 src/test/resources 里的 → 不通过', () => {
  const ctx = fixture({
    head: {
      [`${T}/ShowTest.java`]: 'class ShowTest {\n  @Test\n  void 空的() {}\n  @Test\n  void 没断言() { service.run(); }\n  @Tag("slow")\n  @Test\n  void 分组() { assertThat(1).isEqualTo(1); }\n}\n',
      [`${T}/ShowCheck.java`]: 'class ShowCheck {\n  @Test\n  void a() { assertThat(1).isEqualTo(1); }\n}\n',
      'crm-app/src/test/resources/x/HiddenTest.java': 'class HiddenTest {\n  @Test\n  void a() { assertThat(1).isEqualTo(1); }\n}\n',
    },
  });
  const r = checkCompletion(ctx, withTable(ctx, ['`ShowTest#空的`', '`ShowTest#没断言`', '`ShowTest#分组`', '`ShowCheck#a`', '`OldTest#keep`']));
  assert.equal(r.status, MANUAL, text(r));
  for (const w of ['空的 是空用例', '没断言 方法体里没有 assert', '分组 有 @Tag', 'ShowCheck.java 的类名不符合 surefire', 'OldTest.java#keep 这次交付没改动']) assert.ok(text(r).includes(w), w);
  const r2 = checkCompletion(ctx, withTable(ctx, ['`crm-app/src/test/resources/x/HiddenTest.java#a`']));
  assert.equal(r2.status, FAIL);
  assert.match(text(r2), /不在 src\/test\/java 下/);
  const ctx3 = fixture({ head: { 'e2e/tests/b.spec.ts': "test('空的', async () => {});\n" } });
  const r3 = checkCompletion(ctx3, withTable(ctx3, ['`e2e/tests/b.spec.ts::空的`', '`e2e/tests/a.spec.ts::原有用例`']));
  assert.equal(r3.status, MANUAL);
  assert.match(text(r3), /空的 用例体里没有 expect/);
  assert.match(text(r3), /原有用例 这次交付没改动/);
});
test('🔴2 / 放宽：把测试挪进 src/test/resources、改成 surefire 不跑的类名 → 算删掉', () => {
  const r = checkLoosened(fixture({ mv: [[`${T}/OldTest.java`, 'crm-app/src/test/resources/OldTest.java']] }));
  assert.match(text(r), /删掉了测试（或改了名） OldTest#keep/);
  const r2 = checkLoosened(fixture({ mv: [[`${T}/OldTest.java`, `${T}/OldCheck.java`]], head: {} }));
  assert.match(text(r2), /删掉了测试（或改了名） OldTest#second/);
});

test('🟡2 禁区：common/、Perms.java、PermissionCatalogCheck.java、testsupport/、各模块 Dockerfile、Java 迁移目录 → 不通过；业务模块代码、application.yml、pom.xml 不在禁区', () => {
  const f = checkForbidden(fixture({ head: { 'crm-app/src/main/java/app/crm/common/web/Paging.java': 'x', 'crm-app/src/main/java/app/crm/admin/api/Perms.java': 'x', 'crm-app/src/main/java/app/crm/admin/auth/PermissionCatalogCheck.java': 'x', 'crm-app/src/test/java/app/crm/testsupport/MutableClock.java': 'x', 'mt-gateway/Dockerfile': 'x', 'crm-app/Dockerfile.prod': 'x', 'crm-app/src/main/java/db/migration/V13__Evil.java': 'x' } }));
  assert.equal(f.status, FAIL);
  for (const p of ['common/web/Paging.java', 'Perms.java', 'PermissionCatalogCheck.java', 'testsupport/MutableClock.java', 'mt-gateway/Dockerfile', 'crm-app/Dockerfile.prod', 'db/migration/V13__Evil.java']) assert.ok(text(f).includes(p), p);
  assert.equal(checkForbidden(fixture({ head: { 'crm-app/src/main/java/app/crm/kyc/K.java': 'x', 'crm-app/src/main/resources/application.yml': 'x: 1\n', 'crm-app/pom.xml': '<project/>\n' } })).status, PASS);
});

test('🟡3 镜像：Dockerfile 里 COPY --from= / RUN --mount=from= / # syntax= 改了、新 compose 文件 → 不通过；Testcontainers → 需人工确认', () => {
  const df = `FROM eclipse-temurin:25-jre@sha256:${D1}\nCOPY --from=mysql:8.4.13@sha256:${D1} /a /b\n`;
  const r = checkImages(fixture({ base: { 'crm-app/Dockerfile': df }, head: { 'crm-app/Dockerfile': df.replace('8.4.13', '8.4.5') } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /加了 mysql:8\.4\.5/);
  assert.match(text(checkImages(fixture({ base: { 'crm-app/Dockerfile': df }, head: { 'crm-app/Dockerfile': '# syntax=docker/dockerfile:1\n' + df } }))), /加了 docker\/dockerfile:1/);
  assert.match(text(checkImages(fixture({ head: { 'e2e/docker-compose.yml': 'services:\n  db:\n    image: mysql:8.4.5\n' } }))), /e2e\/docker-compose\.yml：加了 mysql:8\.4\.5/);
  const t = checkImages(fixture({ head: { [`${T}/DbTest.java`]: 'class DbTest { static MySQLContainer<?> db = new MySQLContainer<>("mysql:8.4.5"); }\n' } }));
  assert.equal(t.status, MANUAL);
});

test('隔离：子进程环境只给固定几个变量；像密钥的环境变量名会被提醒', () => {
  assert.deepEqual(Object.keys(childEnv('/h', '/t')).sort(), ['GIT_CONFIG_NOSYSTEM', 'HOME', 'LANG', 'PATH', 'RUNNER_TEMP']);
  assert.deepEqual(secretLikeEnv({ GH_TOKEN: 'x', PATH: 'y', MY_API_KEY: 'z', HOME: 'h' }), ['GH_TOKEN', 'MY_API_KEY']);
});

test('放宽：src/test/java 里 surefire 本来就不跑的类（Helper.java）删掉了不算删测试；禁区 **/ 能匹配根目录', () => {
  const ctx = fixture({ base: { [`${T}/Helper.java`]: 'class Helper {\n  @Test\n  void x() {}\n}\n' }, head: { [`${T}/Helper.java`]: null } });
  assert.equal(checkLoosened(ctx).status, PASS);
  assert.ok(matchForbidden('**/Dockerfile*', 'Dockerfile'));
  assert.ok(matchForbidden('**/junit-platform.properties', 'junit-platform.properties'));
  assert.ok(!matchForbidden('**/Dockerfile*', 'crm-app/src/Dockerfiles.md/x'));
});

test('合并和撤回：按分叉点 → head 的净差异算——加了 @Disabled 又撤回不算；从旁支合并进来的 scripts/ 改动照样不跑', () => {
  const ctx = fixture({ head: { [`${T}/OldTest.java`]: BASE_FILES[`${T}/OldTest.java`].replace('  @Test\n  void second', '  @Disabled\n  @Test\n  void second') } });
  sh(ctx.repo, ['-c', 'user.name=t', '-c', 'user.email=outsource@example.invalid', '-c', 'commit.gpgsign=false', 'revert', '--no-edit', 'HEAD']);
  const reverted = context(ctx.repo, 'staging', 'feat');
  assert.equal(checkLoosened(reverted).status, PASS);
  sh(ctx.repo, ['checkout', '-q', '-b', 'side', 'staging']);
  write(ctx.repo, { 'scripts/check-flag.mjs': "console.log('ok');\n" });
  commit(ctx.repo, 'side');
  sh(ctx.repo, ['checkout', '-q', 'feat']);
  sh(ctx.repo, ['-c', 'user.name=t', '-c', 'user.email=outsource@example.invalid', '-c', 'commit.gpgsign=false', 'merge', '-q', '--no-edit', 'side']);
  const merged = context(ctx.repo, 'staging', 'feat');
  const r = checkExisting(merged);
  assert.equal(r.status, FAIL);
  assert.match(text(r), /改到 scripts\/：M scripts\/check-flag\.mjs/);
});

// ---------- PR #30 第 3 轮 ----------
const OLD = BASE_FILES[`${T}/OldTest.java`];
test('🟡1 ① 测试文件注释里放 NUL（git 当成二进制）→ 不通过，里面加的 @Disabled 也看得见', () => {
  const ctx = fixture({ head: { [`${T}/OldTest.java`]: OLD.replace('class OldTest {', '// \u0000\nclass OldTest {').replace('  @Test\n  void second', '  @Disabled\n  @Test\n  void second') } });
  assert.deepEqual(binaryFiles(ctx), [`${T}/OldTest.java`]);
  const r = checkLoosened(ctx);
  assert.equal(r.status, FAIL);
  assert.match(text(r), /OldTest\.java 被 git 当成二进制文件/);
  assert.match(text(r), /新增 @Disabled/);
  // 测试资源里的二进制（图片）不算
  assert.equal(checkLoosened(fixture({ head: { 'crm-app/src/test/resources/a.png': 'x\u0000y' } })).status, PASS);
});
test('🟡1 ②③ 类改 abstract、方法改 private / static / 返回值不是 void → 算删掉测试，完成表也不认', () => {
  for (const [what, src] of [
    ['abstract', OLD.replace('class OldTest {', 'abstract class OldTest {')],
    ['private', OLD.replace('  void second', '  private void second')],
    ['static', OLD.replace('  void second', '  static void second')],
    ['非 void', OLD.replace('  void second() {}', '  int second() { return 1; }')],
  ]) {
    const r = checkLoosened(fixture({ head: { [`${T}/OldTest.java`]: src } }));
    assert.equal(r.status, FAIL, what);
    assert.match(text(r), /删掉了测试（或改了名） OldTest#second/, what);
  }
  const ctx = fixture({ head: { [`${T}/NewTest.java`]: 'class NewTest {\n  @Test\n  private void a() { assertThat(1).isEqualTo(1); }\n  @TestFactory\n  Stream<DynamicTest> f() { return Stream.of(); }\n}\n', [`${T}/AbsTest.java`]: 'abstract class AbsTest {\n  @Test\n  void b() { assertThat(1).isEqualTo(1); }\n}\n' } });
  const c = checkCompletion(ctx, withTable(ctx, ['`NewTest#a`', '`AbsTest#b`']));
  assert.equal(c.status, FAIL);
  assert.match(text(c), /NewTest\.java#a 不会跑（private）/);
  assert.match(text(c), /AbsTest\.java 的类是 abstract/);
  // @TestFactory 有返回值是对的
  assert.equal(javaTests('class F {\n  @TestFactory\n  Stream<DynamicTest> f() { return null; }\n}\n').tests[0].runnable, true);
  assert.equal(javaTests('class F {\n  @Test\n  public void g() {}\n}\n').tests[0].runnable, true);
});
test('🟡1 ④ e2e 里改成 test.fail( → 不通过；JS 的 assert.fail(、Java 的 Assertions.fail( 不算', () => {
  const r = checkLoosened(fixture({ head: { 'e2e/tests/a.spec.ts': "import { test } from '../support/fixtures';\ntest.fail('原有用例', async () => {});\n" } }));
  assert.equal(r.status, FAIL);
  assert.match(text(r), /新增 \.fail（期望失败）/);
  const ok = checkLoosened(fixture({ head: { 'e2e/tests/b.spec.ts': "test('新', async () => { assert.fail('x'); expect.fail; });\n", [`${T}/NTest.java`]: 'class NTest {\n  @Test\n  void a() { Assertions.fail("x"); promise.fail(new RuntimeException()); }\n}\n' } }));
  assert.equal(ok.status, PASS, text(ok));
});
test('🟡2 flyway 配置的宽松写法（fly-way、FLY_WAY、\\u 转义、init-sqls、connection-init-sql）、模块根目录和 config/ 下的 application.yml → 不通过', () => {
  const yml = BASE_FILES['crm-app/src/main/resources/application.yml'];
  const cases = {
    'crm-app/src/main/resources/application.yml': yml + '  fly-way:\n    init-sqls: DROP TRIGGER audit_log_no_delete\n',
    'crm-app/src/main/resources/application-x.properties': 'spring.FLY_WAY.enabled=false\nspring.fl\\u0079way.locations=classpath:x\nspring.datasource.hikari.connection-init-sql=SET @x=1\n',
    'crm-app/application.yml': 'spring:\n  flyWay:\n    enabled: false\n',
    'crm-app/config/extra.yml': 'spring:\n  sql:\n    init:\n      mode: always\n',
  };
  const r = checkMigrationNumbers(fixture({ head: cases }));
  assert.equal(r.status, FAIL);
  for (const w of ['fly-way.init-sqls', 'spring.FLY_WAY.enabled=false', 'spring.fl\\u0079way.locations', 'connection-init-sql', 'crm-app/application.yml', 'crm-app/config/extra.yml']) assert.ok(text(r).includes(w), w);
  assert.equal(sensitiveConfig('a.properties', 'app.name=x\n').length, 0);
});
test('🟡3 a flyway 只在 Java 去掉注释后的代码里查：项目索引、注释里提到不算；业务代码里写了不通过；测试代码里写了需人工确认', () => {
  const ok = checkMigrationNumbers(fixture({ head: { '项目索引.md': '迁移由 flyway 跑\n', 'crm-app/src/main/java/app/crm/A.java': 'class A {\n  // flyway 迁移完以后再跑\n  /* Flyway */ int x = 1;\n}\n' } }));
  assert.equal(ok.status, PASS, text(ok));
  const bad = checkMigrationNumbers(fixture({ head: { 'crm-app/src/main/java/app/crm/A.java': 'class A {\n  String k = "spring.flyway.locations";\n}\n' } }));
  assert.equal(bad.status, FAIL);
  const t = checkMigrationNumbers(fixture({ head: { [`${T}/FTest.java`]: 'class FTest {\n  @DynamicPropertySource static void p(DynamicPropertyRegistry r) { r.add("spring.flyway.enabled", () -> "false"); }\n}\n' } }));
  assert.equal(t.status, MANUAL);
  assert.match(text(t), /测试代码新增行里有 flyway/);
  // 测试里列表名 flyway_schema_history（65aeed9 的 AuditAppendOnlyTest）不算
  assert.equal(checkMigrationNumbers(fixture({ head: { [`${T}/GTest.java`]: 'class GTest {\n  List<String> t = List.of("audit_log", "flyway_schema_history");\n}\n' } })).status, PASS);
  assert.equal(withoutComments('a /* x */ "// y" // z'), 'a         "// y"     ');
});
test('🟡3 b 业务代码里的 f.skip()（mt5-sim Faults.java）不算放宽测试；测试代码里的还算', () => {
  assert.equal(checkLoosened(fixture({ head: { 'mt5-sim/src/main/java/app/mt5sim/Faults.java': 'class Faults {\n  void x(F f) { f.skip(); }\n}\n' } })).status, PASS);
  assert.equal(checkLoosened(fixture({ head: { 'e2e/tests/a.spec.ts': "import { test } from '../support/fixtures';\ntest('原有用例', async () => {});\ntest.skip('x', async () => {});\n" } })).status, FAIL);
});
test('🟡3 c common/、Perms.java 改了 → 需人工确认（不是不通过）；PermissionCatalogCheck 仍不通过', () => {
  const r = checkForbidden(fixture({ head: { 'crm-app/src/main/java/app/crm/common/docno/DocNo.java': 'x', 'crm-app/src/main/java/app/crm/admin/api/Perms.java': 'x' } }));
  assert.equal(r.status, MANUAL, text(r));
  assert.match(text(r), /common\/docno\/DocNo\.java（清单 \? crm-app\/src\/main\/java\/app\/crm\/common\//);
  assert.equal(checkForbidden(fixture({ head: { 'crm-app/src/main/java/app/crm/admin/auth/PermissionCatalogCheck.java': 'x' } })).status, FAIL);
  assert.deepEqual(parseManualPaths('? a/\nb/\n# ? c\n'), ['a/']);
  assert.deepEqual(parseForbidden('? a/\nb/\n'), ['b/']);
});
test('🟢 影子类：新加的测试类和 main 下的类全限定名相同 → 需人工确认', () => {
  const r = checkLoosened(fixture({ head: { 'crm-app/src/test/java/app/crm/A.java': 'package app.crm;\nclass A {}\n' } }));
  assert.equal(r.status, MANUAL);
  assert.match(text(r), /影子类/);
  assert.equal(checkLoosened(fixture({ head: { 'crm-app/src/test/java/app/crm/BTest.java': 'package app.crm;\nclass BTest {}\n' } })).status, PASS);
});
test('🟢 lineDiff 按 hunk 行数解析：内容以 "-- " "++ " 开头的行不会被当成文件头', () => {
  const ctx = fixture({ base: { 'e2e/tests/c.spec.ts': 'const s = `\n-- a\nb\n`;\n' }, head: { 'e2e/tests/c.spec.ts': 'const s = `\n++ c\nb\n`;\ntest.skip("x", async () => {});\n' } });
  const d = lineDiff(ctx).get('e2e/tests/c.spec.ts');
  assert.deepEqual(d.removed.map((x) => x.text), ['-- a']);
  assert.deepEqual(d.added.map((x) => [x.line, x.text]), [[2, '++ c'], [5, 'test.skip("x", async () => {});']]);
  assert.equal(checkLoosened(ctx).status, FAIL);
});
test('🟢 第 2 项只算 head 新增的符号链接，base 上原有的不算', () => {
  const r = checkExisting(fixture({ baseLinks: { 'docs/link.md': '../flag.txt' } }));
  assert.equal(r.status, PASS, text(r));
});

test('ci.yml 基准写成 origin/$BASE_REF（PR 目标分支，热修进 main 时改的）：ciBasicSteps 认得出，预检换成 base 提交；别的 $ 写法照旧不认', () => {
  const ci = "jobs:\n  basic:\n    steps:\n      - env:\n          BASE_REF: x\n        run: node scripts/check-a.mjs --base-ref origin/$BASE_REF\n      - run: node scripts/check-b.mjs --base-ref origin/$OTHER\n      - run: node scripts/check-c.mjs --base-ref $(id)\n";
  const m = ciBasicSteps(ci);
  assert.deepEqual(m.get('check-a.mjs').args, ['--base-ref', 'origin/$BASE_REF']);
  assert.ok(!m.has('check-b.mjs'), '别的变量名不认');
  assert.ok(!m.has('check-c.mjs'), '命令替换不认');
  const ctx = { repo: '.', base: 'origin/main', baseSha: 'BASESHA', ciBasic: m };
  const inv = invocation(ctx, 'scripts/check-a.mjs');
  assert.equal(inv.args[inv.args.indexOf('--base-ref') + 1], 'BASESHA');
  assert.equal(inv.shown, 'node scripts/check-a.mjs --base-ref origin/$BASE_REF');
});
