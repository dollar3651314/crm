import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync, mkdirSync, mkdtempSync, rmSync, chmodSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { execFileSync } from 'node:child_process';
import { basicSteps, shouldRun, planSyncVitest, syncVitest, touchesArch, ARCH_INPUTS, extraMvnArgs, normalizeDefines, archMissing, archProblems, archDecision, dbHostPort, runArch, finish, ARCH_FAILED } from './pre-push-basic.mjs';
import { createServer } from 'node:net';

const SAMPLE = `
jobs:
  basic:
    steps:
      - uses: actions/checkout@abc
      - name: 依赖
        run: npm ci --prefix scripts --ignore-scripts
      - name: 项目索引
        run: node scripts/check-project-index.mjs --base-ref origin/$BASE_REF
      - name: 漏洞
        run: |
          npm audit --prefix web/portal
      - name: 脚本测试
        run: |
          scripts/node-junit.sh reports scripts/*.test.mjs
  backend:
    steps:
      - run: mvn test
`;

test('只取 basic job 的步骤，按顺序；uses: 步骤 run 为 null', () => {
  const s = basicSteps(SAMPLE);
  assert.deepEqual(s.map((x) => x.name), ['actions/checkout@abc', '依赖', '项目索引', '漏洞', '脚本测试']);
  assert.equal(s[0].run, null);
  assert.ok(!s.some((x) => x.run && x.run.includes('mvn')), '别的 job 的步骤不算');
});

test('默认跳过 uses: 和 npm ci / npm audit；--with-npm 时 npm 也跑；node 检查和脚本测试都跑', () => {
  const s = basicSteps(SAMPLE);
  assert.deepEqual(s.map((x) => shouldRun(x, false)), [false, false, true, false, true]);
  assert.deepEqual(s.map((x) => shouldRun(x, true)), [false, true, true, true, true]);
});

test('真仓库：basic 里的脚本测试（scripts/*.test.mjs）和项目索引检查都在要跑的步骤里', () => {
  const s = basicSteps(readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8')).filter((x) => shouldRun(x, false));
  assert.ok(s.some((x) => x.run.includes('scripts/*.test.mjs')), '漏了 scripts/*.test.mjs（问题索引"本机没跑 basic"第 2 次就是漏了这一步）');
  assert.ok(s.some((x) => x.run.includes('check-project-index.mjs')));
  assert.ok(s.length >= 20, `要跑的步骤太少：${s.length}`);
});

test('读不出 basic 报错，不悄悄当成"没有步骤、全部通过"', () => {
  assert.throws(() => basicSteps('jobs:\n  other:\n    steps: []\n'), /jobs.basic.steps/);
});

test('crm-revert-check#1：basic 里有回退验证检查（会跑、正文经 PR_BODY 传）；--body 读 PR 正文文件当 PR_BODY', () => {
  const steps = basicSteps(readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8'));
  const s = steps.find((x) => x.run?.includes('node scripts/check-revert-proof.mjs'));
  assert.ok(s, 'basic 里要有 check-revert-proof');
  assert.equal(shouldRun(s, false), true);
  const src = readFileSync(new URL('./pre-push-basic.mjs', import.meta.url), 'utf8');
  assert.match(src, /a === '--body' && argv\[i \+ 1\]\) body = readFileSync\(argv\[\+\+i\], 'utf8'\)/);
  assert.match(src, /PR_BODY: body \}/);
});

// ---- crm-tools#1：--sync-vitest（同步 staging 后按两边都碰过的前端文件跑 vitest） ----

test('planSyncVitest：另一边碰过这个前端时，本分支改过的前端文件跑 related；没碰前端 / 只有一边碰 → 跳过', () => {
  // #332 的样子：staging 改了出金详情组件和它的逐格断言，本分支也改了这个组件
  const p = planSyncVitest(
    ['web/admin/src/pages/Withdraw.tsx', 'backend/src/A.java'],
    ['web/admin/src/pages/Withdraw.tsx', 'web/admin/src/pages/Withdraw.test.tsx', 'web/portal/src/x.ts'],
  );
  assert.deepEqual(p, { admin: { full: false, files: ['src/pages/Withdraw.tsx'], both: ['web/admin/src/pages/Withdraw.tsx'] } });
  assert.deepEqual(planSyncVitest(['backend/A.java'], ['web/admin/src/a.tsx']), {}, '本分支没碰前端');
  assert.deepEqual(planSyncVitest(['web/admin/src/a.tsx'], ['backend/A.java']), {}, 'staging 没碰前端');
  assert.deepEqual(planSyncVitest(['web/admin/src/a.tsx'], ['web/portal/src/a.tsx']), {}, '两边碰的不是同一个前端');
  // #352 审查 🟢1：本分支改页面、staging 改它用的 api/client.ts（不同文件、有依赖）也要跑
  assert.deepEqual(planSyncVitest(['web/admin/src/pages/FundsPage.tsx'], ['web/admin/src/api/client.ts']),
    { admin: { full: false, files: ['src/pages/FundsPage.tsx'], both: [] } });
});

test('planSyncVitest：staging 碰过这个前端时，本分支改过的用例也跑（#264 文案改了、新断言还是旧字）；src 外的文件或 setupTests 两边都碰 → 整套；删掉的文件不传', () => {
  assert.deepEqual(
    planSyncVitest(['web/admin/src/Stats.test.tsx', 'web/admin/src/Stats.tsx'], ['web/admin/src/i18n/zh.json']),
    { admin: { full: false, files: ['src/Stats.test.tsx', 'src/Stats.tsx'], both: [] } },
  );
  assert.deepEqual(planSyncVitest(['web/portal/package.json'], ['web/portal/package.json']), { portal: { full: true, why: ['web/portal/package.json'] } });
  assert.deepEqual(planSyncVitest(['web/admin/src/setupTests.ts'], ['web/admin/src/setupTests.ts']).admin.full, true);
  assert.deepEqual(planSyncVitest(['web/admin/src/a/setupTests.tsx'], ['web/admin/src/a/setupTests.tsx']).admin.full, true);
  assert.deepEqual(planSyncVitest(['web/admin/src/a.tsx', 'web/admin/src/gone.tsx'], ['web/admin/src/a.tsx', 'web/admin/src/gone.tsx'], (f) => !f.includes('gone')).admin.files, ['src/a.tsx']);
  assert.deepEqual(planSyncVitest(['web/admin/node_modules/x/a.js'], ['web/admin/node_modules/x/a.js']), {}, 'node_modules 不算');
});

/** 临时 git 仓库：staging 和本分支各改一些文件，再把 staging 合进本分支；web/<app>/node_modules/.bin/vitest 是假的，把参数记进 calls.txt */
function fixture({ mine, theirs, exit = 0, apps = ['admin', 'portal'], sync = true }) {
  const dir = mkdtempSync(join(tmpdir(), 'sync-vitest-'));
  const git = (...a) => execFileSync('git', a, { cwd: dir, encoding: 'utf8', env: { ...process.env, GIT_AUTHOR_NAME: 't', GIT_AUTHOR_EMAIL: 't@t', GIT_COMMITTER_NAME: 't', GIT_COMMITTER_EMAIL: 't@t' } });
  const put = (f, c) => {
    mkdirSync(dirname(join(dir, f)), { recursive: true });
    writeFileSync(join(dir, f), c);
  };
  git('init', '-q', '-b', 'staging');
  for (const f of ['web/admin/src/a.tsx', 'web/admin/src/b.tsx', 'web/portal/src/p.tsx', 'backend/A.java', '.gitignore']) put(f, f === '.gitignore' ? 'node_modules\n' : 'v0\n');
  git('add', '-A');
  git('commit', '-q', '-m', 'base');
  git('checkout', '-q', '-b', 'feature');
  for (const f of mine) put(f, `mine ${f}\n`);
  git('add', '-A');
  git('commit', '-q', '-m', 'mine');
  git('checkout', '-q', 'staging');
  for (const f of theirs) put(f, `theirs ${f}\n`);
  git('add', '-A');
  git('commit', '-q', '-m', 'theirs');
  git('checkout', '-q', 'feature');
  if (sync) try {
    git('merge', '-q', '--no-edit', 'staging');
  } catch {
    for (const f of mine.filter((x) => theirs.includes(x))) put(f, 'resolved\n');
    git('add', '-A');
    git('commit', '-q', '--no-edit');
  }
  for (const app of apps) {
    const bin = join(dir, 'web', app, 'node_modules', '.bin', 'vitest');
    mkdirSync(dirname(bin), { recursive: true });
    writeFileSync(bin, `#!/usr/bin/env node\nrequire('fs').appendFileSync(${JSON.stringify(join(dir, 'calls.txt'))}, ${JSON.stringify(app)} + ' ' + process.argv.slice(2).join(' ') + '\\n');\nprocess.exit(${exit});\n`);
    chmodSync(bin, 0o755);
  }
  const calls = () => (existsSync(join(dir, 'calls.txt')) ? readFileSync(join(dir, 'calls.txt'), 'utf8').trim().split('\n') : []);
  return { dir, calls, done: () => rmSync(dir, { recursive: true, force: true }) };
}

test('--sync-vitest 主流程（真 git 仓库）：同步 staging 后一条命令跑到两边都碰过的前端文件对应的用例；失败时退出码 1', () => {
  const f = fixture({ mine: ['web/admin/src/a.tsx', 'web/admin/src/own.tsx', 'backend/A.java'], theirs: ['web/admin/src/a.tsx', 'web/admin/src/b.tsx', 'web/portal/src/p.tsx'] });
  try {
    const out = [];
    assert.equal(syncVitest({ cwd: f.dir, base: 'staging', log: (l) => out.push(l) }), 0, out.join('\n'));
    assert.deepEqual(f.calls(), ['admin related --run --passWithNoTests src/a.tsx src/own.tsx'], 'admin 本分支改过的都跑；portal 只有 staging 碰过、不跑');
  } finally {
    f.done();
  }
  const g = fixture({ mine: ['web/portal/src/p.tsx'], theirs: ['web/portal/src/p.tsx'], exit: 1 });
  try {
    assert.equal(syncVitest({ cwd: g.dir, base: 'staging', log: () => {} }), 1, '用例红了要退出码 1');
    assert.deepEqual(g.calls(), ['portal related --run --passWithNoTests src/p.tsx']);
  } finally {
    g.done();
  }
});

test('--sync-vitest：没碰前端、还没同步过 → 打印跳过、退出码 0、一条 vitest 都不跑；没装依赖 → 退出码 1 并提示 npm ci', () => {
  const f = fixture({ mine: ['backend/A.java'], theirs: ['web/admin/src/a.tsx'] });
  try {
    const out = [];
    assert.equal(syncVitest({ cwd: f.dir, base: 'staging', log: (l) => out.push(l) }), 0);
    assert.deepEqual(f.calls(), []);
    assert.match(out.join('\n'), /跳过：两边没有都碰过同一个前端/);
  } finally {
    f.done();
  }
  const g = fixture({ mine: ['web/admin/src/a.tsx'], theirs: ['web/admin/src/a.tsx'], apps: [] });
  try {
    const out = [];
    assert.equal(syncVitest({ cwd: g.dir, base: 'staging', log: (l) => out.push(l) }), 1);
    assert.match(out.join('\n'), /npm ci --prefix web\/admin/);
  } finally {
    g.done();
  }
  const h = fixture({ mine: ['web/admin/src/a.tsx'], theirs: ['web/admin/src/a.tsx'], sync: false });
  try {
    const out = [];
    assert.equal(syncVitest({ cwd: h.dir, base: 'staging', log: (l) => out.push(l) }), 0);
    assert.match(out.join('\n'), /找不到把 staging 合进来的合并提交/, '还没同步过');
    assert.deepEqual(h.calls(), []);
  } finally {
    h.done();
  }
});

test('planSyncVitest（#352 审查 crm-review#85 🟡1）：web/ 根目录两个前端共用的文件（sysText.json、names.json）算两个前端都碰了', () => {
  assert.deepEqual(planSyncVitest(['web/sysText.json'], ['web/sysText.json']), {
    admin: { full: true, why: ['web/sysText.json'] },
    portal: { full: true, why: ['web/sysText.json'] },
  }, '两边都改了同一个共用文件：两个前端都整套跑');
  assert.deepEqual(planSyncVitest(['web/names.json'], ['web/admin/src/a.tsx']), { admin: { full: true, why: ['web/names.json'] } }, '本分支改了共用文件、staging 碰过 admin：admin 整套；portal 另一边没碰、跳过');
  assert.deepEqual(planSyncVitest(['web/portal/src/p.tsx'], ['web/sysText.json']), { portal: { full: false, files: ['src/p.tsx'], both: [] } }, 'staging 改了共用文件：本分支改过的前端文件跑 related');
  assert.deepEqual(planSyncVitest(['web/node_modules/x.js'], ['web/node_modules/x.js']), {}, 'web/node_modules 不算');
});

test('--sync-vitest（#352 审查 🟢2、🟢3）：--merge 不是提交、--base 找不到 → 参数错退出码 2，一条 vitest 都不跑', () => {
  const f = fixture({ mine: ['web/admin/src/a.tsx'], theirs: ['web/admin/src/a.tsx'] });
  try {
    const out = [];
    assert.equal(syncVitest({ cwd: f.dir, base: 'staging', merge: 'deadbeef', log: (l) => out.push(l) }), 2);
    assert.match(out.join('\n'), /参数错：--merge deadbeef/);
    out.length = 0;
    assert.equal(syncVitest({ cwd: f.dir, base: 'nosuchbase', log: (l) => out.push(l) }), 2);
    assert.match(out.join('\n'), /参数错：找不到 origin\/nosuchbase 也找不到 nosuchbase/);
    assert.deepEqual(f.calls(), []);
  } finally {
    f.done();
  }
});

// ------------------------------------------------------------------ arch 包（crm-tools#4）

test('碰没碰 arch 包读的文件：crm-app/ 整个模块、网关源码、后台登记 JSON 和 i18n、两个排版 e2e；绕过：只改 arch 测试 / 基线 / pom.xml 也算（#358 审查 🟢2）、开头带 ./、反斜杠也认', () => {
  assert.equal(touchesArch(['crm-app/src/main/java/app/crm/X.java']), true);
  assert.equal(touchesArch(['crm-app/src/main/resources/db/migration/V1__a.sql']), true);
  assert.equal(touchesArch(['crm-app/src/test/java/app/crm/arch/LockOrderTest.java']), true, '绕过：只改 arch 测试本身');
  assert.equal(touchesArch(['crm-app/src/test/resources/sensitive-field-exits.json']), true, '绕过：只改 arch 读的登记表 / 基线');
  assert.equal(touchesArch(['crm-app/pom.xml']), true, '绕过：只改 pom.xml');
  assert.equal(touchesArch(['mt-gateway/src/main/java/app/G.java']), true);
  assert.equal(touchesArch(['web/admin/src/config/adminEndpoints.json', 'x.md']), true);
  assert.equal(touchesArch(['web/admin/src/i18n/en.json']), true);
  assert.equal(touchesArch(['e2e/tests/notices-layout.spec.ts']), true);
  assert.equal(touchesArch(['web/admin/src/pages/A.tsx', 'e2e/tests/other.spec.ts', 'mt-gateway/README.md', 'docs/x.md']), false);
  assert.equal(touchesArch(['crm-apps/x.java', 'e2e/tests/notices-layout.spec.ts.bak']), false, '名字只是前缀相同不算');
  assert.equal(touchesArch(['./crm-app/src/main/x.java']), true, '绕过：开头带 ./');
  assert.equal(touchesArch(['crm-app\\src\\main\\x.java']), true, '绕过：Windows 反斜杠');
  assert.ok(ARCH_INPUTS.includes('crm-app/'));
});

test('额外 mvn 参数不许改测试范围；绕过：-Dtest=、-DskipTests、-Dmaven.test.skip=true、失败不算失败的 -fn / -Dmaven.test.failure.ignore 都报', () => {
  assert.deepEqual(extraMvnArgs('-o  -DargLine=-Dx=1').args, ['-o', '-DargLine=-Dx=1']);
  assert.deepEqual(extraMvnArgs(undefined).args, []);
  for (const bad of ['-Dtest=Foo', '-DskipTests', '-DskipTests=true', '-Dmaven.test.skip=true', '-fn', '--fail-never', '-Dmaven.test.failure.ignore=true',
    '-Dsurefire.failIfNoSpecifiedTests=false', '-Dtest.failure.ignore=true', '-Dmaven.main.skip=true', '-D maven.test.failure.ignore=true',
    '--define maven.test.failure.ignore=true', '--define=maven.test.failure.ignore=true', '-D maven.main.skip']) {
    assert.ok(extraMvnArgs(`-o ${bad}`).error, `绕过：${bad} 要报`);
    assert.ok(extraMvnArgs(`-o\t${bad}`).error, `绕过：制表符隔开的 ${bad} 也要报`);
    assert.ok(extraMvnArgs(`-o\n${bad}`).error, `绕过：换行隔开的 ${bad} 也要报`);
    assert.ok(extraMvnArgs('-o', { MAVEN_ARGS: bad }).error, `绕过：从 MAVEN_ARGS 传 ${bad} 也要报`);
    assert.ok(extraMvnArgs('-o', { MAVEN_OPTS: `-Xmx1g ${bad}` }).error, `绕过：从 MAVEN_OPTS 传 ${bad} 也要报`);
  }
  assert.deepEqual(normalizeDefines(['-D', 'a=1', '--define', 'b', '--define=c=2', '-Dd', '-o']), ['-Da=1', '-Db', '-Dc=2', '-Dd', '-o']);
  assert.deepEqual(extraMvnArgs('-o', { MAVEN_OPTS: '-Xmx1g', MAVEN_ARGS: '-T 2' }).args, ['-o'], '无害的 MAVEN_OPTS / MAVEN_ARGS 放行');
});

const RUN = (n, c) => `[INFO] Tests run: ${n}, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 0.5 s -- in app.crm.arch.${c}\n`;
test('核对每个 arch 类都真跑了；绕过：Tests run: 0 的不算、别处提到类名的不算、别的包同名类不算', () => {
  assert.deepEqual(archMissing(['ATest', 'BTest'], RUN(2, 'ATest') + RUN(1, 'BTest')), []);
  assert.deepEqual(archMissing(['ATest', 'BTest'], RUN(2, 'ATest')), ['BTest']);
  assert.deepEqual(archMissing(['ATest'], RUN(0, 'ATest')), ['ATest'], '绕过：0 条不算跑过');
  assert.deepEqual(archMissing(['ATest'], '[INFO] Running app.crm.arch.ATest\n'), ['ATest'], '绕过：只有 Running 没有结果不算');
  assert.deepEqual(archMissing(['ATest'], RUN(3, 'ATest').replace('app.crm.arch.', 'app.crm.other.')), ['ATest'], '绕过：别的包的同名类不算');
});

// 真的 mvn 输出（实际执行，2027-01-02 本机：mvn … -Dtest=TopUpMakeupTest -D maven.test.failure.ignore=true，退出码 0、BUILD SUCCESS），
// 只把类名 app.crm.admin.auth.TopUpMakeupTest 换成 app.crm.arch.ATest、方法名里乱码的中文换成 x；#358 审查 crm-review#95 🟡1
const IGNORED_FAILURE = `[ERROR] Tests run: 14, Failures: 2, Errors: 0, Skipped: 0, Time elapsed: 17.43 s <<< FAILURE! -- in app.crm.arch.ATest
[ERROR] app.crm.arch.ATest.AC_13_03_x -- Time elapsed: 0.621 s <<< FAILURE!
org.opentest4j.AssertionFailedError: 
expected: 228
 but was: 209
	at app.crm.arch.ATest.AC_13_03_x(ATest.java:475)

[INFO] 
[INFO] Results:
[INFO] 
[ERROR] Failures: 
[ERROR]   ATest.AC_13_03_x:475 
expected: 228
 but was: 209
[INFO] 
[ERROR] Tests run: 14, Failures: 2, Errors: 0, Skipped: 0
[INFO] 
[ERROR] There are test failures.

[INFO] ------------------------------------------------------------------------
[INFO] BUILD SUCCESS
[INFO] ------------------------------------------------------------------------
`;
test('以结果为准：每个类 Failures / Errors 要是 0、输出里不能有失败标记（#358 审查 🟡1）；绕过：failure.ignore 让 mvn 退出 0 的真输出、只在汇总里有失败、同一个类后一行是好的', () => {
  assert.deepEqual(archProblems(['ATest', 'BTest'], RUN(2, 'ATest') + RUN(1, 'BTest')), []);
  const p = archProblems(['ATest', 'BTest'], IGNORED_FAILURE + RUN(1, 'BTest'));
  assert.ok(p.some((x) => x.includes('这些类有失败 / 出错：ATest')), p.join('|'));
  assert.ok(p.some((x) => x.includes('<<< FAILURE!') && x.includes('There are test failures')), p.join('|'));
  const err = RUN(2, 'ATest').replace('Errors: 0', 'Errors: 1');
  assert.ok(archProblems(['ATest'], err).some((x) => x.includes('ATest')), '出错的类');
  assert.ok(archProblems(['ATest'], RUN(2, 'ATest') + '[ERROR] There are test failures.\n').length, '只在汇总里说有失败');
  assert.ok(archProblems(['ATest'], RUN(2, 'ATest') + '[INFO] BUILD FAILURE\n').length);
  assert.ok(archProblems(['ATest'], RUN(2, 'ATest') + '[ERROR] app.crm.arch.ATest.m -- Time elapsed: 0.1 s <<< ERROR!\n').length);
  assert.ok(archProblems(['ATest'], err + RUN(2, 'ATest')).some((x) => x.includes('这些类有失败 / 出错')), '绕过：同一个类后一行是好的，不盖掉前一行');
  assert.ok(archProblems(['ATest'], '[INFO] Tests run: 2, Skipped: 0 -- in app.crm.arch.ATest\n').some((x) => x.includes('这些类有失败 / 出错')), '认不出 Failures / Errors 的不算 0');
  assert.ok(archProblems(['ATest'], '[INFO] Tests run: 2, Errors: 0, Skipped: 0 -- in app.crm.arch.ATest\n').some((x) => x.includes('这些类有失败 / 出错')), '只认不出 Failures 也不算 0');
  assert.ok(archProblems(['ATest'], RUN(0, 'ATest')).some((x) => x.includes('输出里没有这些类：ATest')), '绕过：Tests run: 0 不算跑过');
});

test('绕过（#358 审查 crm-review#96 🟢2）：testFailureIgnore、skipAfterFailureCount、groups / excludedGroups、includesFile / excludesFile、单独一个 -D / --define、从 JAVA_TOOL_OPTIONS 传，都报', () => {
  for (const bad of ['-DtestFailureIgnore=true', '-Dsurefire.skipAfterFailureCount=1', '-Dgroups=fast', '-DexcludedGroups=arch', '-Dsurefire.excludesFile=x.txt',
    '-Dsurefire.includesFile=x.txt', '-D groups=fast', '--define excludedGroups=arch', '-D', '--define', '--define=']) {
    assert.ok(extraMvnArgs(`-o ${bad}`).error, `绕过：${bad} 要报`);
    assert.ok(extraMvnArgs('-o', { MAVEN_ARGS: bad }).error, `绕过：从 MAVEN_ARGS 传 ${bad} 也要报`);
  }
  // 单独的 -D / --define 写在最后（后面没东西）
  assert.ok(extraMvnArgs('-o -D').error);
  assert.ok(extraMvnArgs('-o --define').error);
  for (const bad of ['-Dmaven.test.failure.ignore=true', '-DskipTests', '-Dgroups=fast']) {
    assert.ok(extraMvnArgs('-o', { JAVA_TOOL_OPTIONS: `-Xmx1g ${bad}` }).error, `绕过：从 JAVA_TOOL_OPTIONS 传 ${bad} 也要报`);
  }
  assert.deepEqual(extraMvnArgs('-o', { JAVA_TOOL_OPTIONS: '-Xmx1g -Dfile.encoding=UTF-8' }).args, ['-o'], '无害的 JAVA_TOOL_OPTIONS 放行');
  assert.deepEqual(extraMvnArgs('-o -Dgroupsx=1 -DargLine=-Xmx1g').args, ['-o', '-Dgroupsx=1', '-DargLine=-Xmx1g'], '名字只是前缀相同的不算');
});

test('失败标记只认 mvn 自己打的行（[ERROR] / [INFO] 开头，#358 审查 crm-review#96 🟢1）：被测代码打出来的一行带 BUILD FAILURE 之类不误判；mvn 的行照样拦', () => {
  const ok = RUN(2, 'ATest');
  for (const noise of ['BUILD FAILURE 是 mvn 的字样\n', '  expected: <<< FAILURE! in log\n', '12:00:01.123 INFO  There are test failures (from app log)\n', 'x [ERROR] BUILD FAILURE\n']) {
    assert.deepEqual(archProblems(['ATest'], noise + ok), [], JSON.stringify(noise));
  }
  // mvn 的行：照样判没过（CRLF 结尾也认）
  for (const line of ['[ERROR] There are test failures.\n', '[INFO] BUILD FAILURE\r\n', '[ERROR] app.crm.arch.ATest.m -- Time elapsed: 0.1 s <<< FAILURE!\n', '[ERROR] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 <<< ERROR! -- in app.crm.arch.CTest\n']) {
    assert.ok(archProblems(['ATest'], ok + line).some((x) => x.includes('输出里有失败标记')), JSON.stringify(line));
  }
  // failure.ignore 的真输出照样拦
  assert.ok(archProblems(['ATest', 'BTest'], IGNORED_FAILURE + RUN(1, 'BTest')).some((x) => x.includes('输出里有失败标记')));
});

test('arch 这一步的决定：没碰 main 不跑；碰了加 --skip-arch 写原因就不跑、不算失败；碰了又跑不了（没 mvn / 连不上库）算失败并说"未跑 arch 包"', () => {
  const ok = { mvn: true, db: true, dbWhere: 'h:1' };
  assert.equal(archDecision({ touched: false, skip: null, ready: ok }).action, 'none');
  const s = archDecision({ touched: true, skip: '本机没有库', ready: ok });
  assert.equal(s.action, 'skip');
  assert.match(s.text, /未跑 arch 包（--skip-arch：本机没有库）/);
  assert.equal(archDecision({ touched: true, skip: null, ready: ok }).action, 'run');
  const c1 = archDecision({ touched: true, skip: null, ready: { mvn: false, db: true, dbWhere: 'h:1' } });
  assert.equal(c1.action, 'cannot');
  assert.match(c1.text, /^未跑 arch 包：找不到 mvn/);
  const c2 = archDecision({ touched: true, skip: null, ready: { mvn: true, db: false, dbWhere: '127.0.0.1:3306' } });
  assert.equal(c2.action, 'cannot');
  assert.match(c2.text, /连不上库 127\.0\.0\.1:3306/);
});

test('库地址照测试配置：CRM_DB_URL 没设用 127.0.0.1:3306', () => {
  assert.deepEqual(dbHostPort(undefined), { host: '127.0.0.1', port: 3306 });
  assert.deepEqual(dbHostPort('jdbc:mysql://db.local:3472/crm_test?useSSL=false'), { host: 'db.local', port: 3472 });
  assert.deepEqual(dbHostPort('jdbc:mysql://db.local/crm_test'), { host: 'db.local', port: 3306 });
});

/** 临时仓库：staging 上有 arch 目录两个类；feature 分支改 files；bin 下放假 mvn（打印 out、退出 code），没给 out 就不放 mvn */
function archFixture({ files, out, code = 0 }) {
  const dir = mkdtempSync(join(tmpdir(), 'pre-push-arch-'));
  const env = { ...process.env, GIT_AUTHOR_NAME: 't', GIT_AUTHOR_EMAIL: 't@t', GIT_COMMITTER_NAME: 't', GIT_COMMITTER_EMAIL: 't@t' };
  const git = (...a) => execFileSync('git', a, { cwd: dir, encoding: 'utf8', env });
  const put = (f, c) => {
    mkdirSync(dirname(join(dir, f)), { recursive: true });
    writeFileSync(join(dir, f), c);
  };
  git('init', '-q', '-b', 'staging');
  put('crm-app/src/test/java/app/crm/arch/ATest.java', 'class ATest {}');
  put('crm-app/src/test/java/app/crm/arch/BTest.java', 'class BTest {}');
  put('crm-app/src/test/java/app/crm/arch/Helper.java', 'class Helper {}');
  put('crm-app/src/main/java/X.java', 'class X {}');
  git('add', '-A');
  git('commit', '-q', '-m', 'base');
  git('checkout', '-q', '-b', 'feature');
  for (const f of files) put(f, `// ${Math.random()}`);
  const bin = join(dir, '.bin');
  mkdirSync(bin);
  if (out != null) {
    writeFileSync(join(bin, 'mvn'), `#!/bin/sh\nif [ "$1" = "-v" ]; then exit 0; fi\necho "$@" > "${join(dir, '.mvn-args')}"\ncat <<'EOF'\n${out}EOF\nexit ${code}\n`);
    chmodSync(join(bin, 'mvn'), 0o755);
  } else {
    // 没给输出 = 模拟"没有 mvn"：放一个什么都失败的 mvn 挡在最前面（CI 机器的 /usr/bin 里有真 mvn，不能靠 PATH 里找不到）
    writeFileSync(join(bin, 'mvn'), `#!/bin/sh\necho "$@" > "${join(dir, '.mvn-args')}"\nexit 127\n`);
    chmodSync(join(bin, 'mvn'), 0o755);
  }
  const server = createServer(() => {});
  return {
    dir,
    bin,
    env: (port, extra = {}) => ({ ...process.env, PATH: `${bin}:${process.env.PATH}`, CRM_DB_URL: `jdbc:mysql://127.0.0.1:${port}/x`, ...extra }),
    listen: () => new Promise((res) => server.listen(0, '127.0.0.1', () => res(server.address().port))),
    close: () => new Promise((res) => server.close(() => res())),
    args: () => (existsSync(join(dir, '.mvn-args')) ? readFileSync(join(dir, '.mvn-args'), 'utf8').trim() : null),
    done: () => {
      if (server.listening) server.close();
      rmSync(dir, { recursive: true, force: true });
    },
  };
}

test('runArch：碰了 main、mvn 跑完两个类都在 → 通过；mvn 用整包参数', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await f.listen();
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'ok');
    assert.match(f.args(), /-Dtest=app\.crm\.arch\.\*Test/);
    assert.match(f.args(), /-Dsurefire\.failIfNoSpecifiedTests=true/);
    assert.ok(log.some((l) => l.startsWith('通过  arch 包')));
  } finally {
    f.done();
  }
});

test('runArch：没提交的改动、没跟踪的新文件也算碰了 main', async () => {
  const f = archFixture({ files: [], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await f.listen();
    writeFileSync(join(f.dir, 'crm-app/src/main/java/New.java'), 'class New {}');
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: () => {}, env: f.env(port) }), 'ok');
    assert.notEqual(f.args(), null, '跑了 mvn');
  } finally {
    f.done();
  }
});

test('runArch：绕过——mvn 退出 0 但少跑了一个类 → 没过；mvn 退出非 0 → 没过', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') });
  try {
    const port = await f.listen();
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'fail');
    assert.ok(log.some((l) => l.includes('输出里没有这些类：BTest')));
  } finally {
    f.done();
  }
  const g = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest'), code: 1 });
  try {
    const port = await g.listen();
    assert.equal(runArch({ cwd: g.dir, base: 'staging', skip: null, log: () => {}, env: g.env(port) }), 'fail');
  } finally {
    g.done();
  }
});

test('runArch：没有 mvn、连不上库 → 未跑 arch 包、算失败；加 --skip-arch 原因 → 不跑、不算失败；没碰 main → 不跑', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'] });
  try {
    const port = await f.listen();
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'fail');
    assert.ok(log.some((l) => l.startsWith('未跑 arch 包：找不到 mvn')));
    assert.equal(f.args(), '-v', '只试了 mvn -v，没有真跑');
    const log2 = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: '本机没有 JDK', log: (l) => log2.push(l), env: f.env(port) }), 'skip');
    assert.ok(log2.some((l) => l.includes('未跑 arch 包（--skip-arch：本机没有 JDK）')));
  } finally {
    f.done();
  }
  const g = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await g.listen();
    await g.close(); // 关掉监听：连不上库
    const log = [];
    assert.equal(runArch({ cwd: g.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: g.env(port) }), 'fail');
    assert.ok(log.some((l) => /^未跑 arch 包：.*连不上库/.test(l)));
    assert.equal(g.args(), null, '连不上库就不跑 mvn');
  } finally {
    g.done();
  }
  const h = archFixture({ files: ['web/admin/src/pages/A.tsx', 'docs/x.md'], out: '' });
  try {
    const port = await h.listen();
    assert.equal(runArch({ cwd: h.dir, base: 'staging', skip: null, log: () => {}, env: h.env(port) }), 'none');
    assert.equal(h.args(), null);
  } finally {
    h.done();
  }
});

test('runArch：绕过——failure.ignore 一类参数让 mvn 退出 0、BUILD SUCCESS（真输出）→ 没过（#358 审查 🟡1）', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: IGNORED_FAILURE + RUN(1, 'BTest'), code: 0 });
  try {
    const port = await f.listen();
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'fail');
    assert.ok(log.some((l) => l.startsWith('arch 包没过（mvn 退出码 0') && l.includes('ATest')), log.join('|'));
  } finally {
    f.done();
  }
});

test('runArch：只改 pom.xml / arch 测试也跑（#358 审查 🟢2）', async () => {
  for (const file of ['crm-app/pom.xml', 'crm-app/src/test/java/app/crm/arch/ATest.java']) {
    const f = archFixture({ files: [file], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
    try {
      const port = await f.listen();
      assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: () => {}, env: f.env(port) }), 'ok', file);
      assert.notEqual(f.args(), null, `${file}：跑了 mvn`);
    } finally {
      f.done();
    }
  }
});

test('runArch：算不出改了哪些文件（找不到 base 的分叉点）→ 判失败、不跑 mvn，不当"没碰"（#358 审查 🟢4）', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await f.listen();
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'no-such-base', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'fail');
    assert.ok(log.some((l) => l.startsWith('未跑 arch 包：算不出本分支改了哪些文件')));
    assert.equal(f.args(), null);
  } finally {
    f.done();
  }
});

test('runArch：git diff 出错也算"算不出"→ 判失败、不跑 mvn（#358 审查 🟢4）', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await f.listen();
    const realGit = execFileSync('sh', ['-c', 'command -v git'], { encoding: 'utf8' }).trim();
    writeFileSync(join(f.bin, 'git'), `#!/bin/sh\nif [ "$1" = "diff" ]; then exit 128; fi\nexec "${realGit}" "$@"\n`);
    chmodSync(join(f.bin, 'git'), 0o755);
    const log = [];
    assert.equal(runArch({ cwd: f.dir, base: 'staging', skip: null, log: (l) => log.push(l), env: f.env(port) }), 'fail');
    assert.ok(log.some((l) => l.startsWith('未跑 arch 包：算不出本分支改了哪些文件')));
    assert.equal(f.args(), null);
  } finally {
    f.done();
  }
});

test('runArch：PRE_PUSH_MVN_ARGS 改测试范围 → 参数错（抛出，main 回 2）', async () => {
  const f = archFixture({ files: ['crm-app/src/main/java/X.java'], out: RUN(2, 'ATest') + RUN(1, 'BTest') });
  try {
    const port = await f.listen();
    assert.throws(() => runArch({ cwd: f.dir, base: 'staging', skip: null, log: () => {}, env: f.env(port, { PRE_PUSH_MVN_ARGS: '-o -DskipTests' }) }), /不许改测试范围/);
  } finally {
    f.done();
  }
});

test('--skip-arch 不写原因 → 参数错退出码 2（不跑任何步骤）', () => {
  let code = 0;
  try {
    execFileSync(process.execPath, [fileURLToPathLocal('./pre-push-basic.mjs'), '--skip-arch'], { encoding: 'utf8', stdio: 'pipe' });
  } catch (e) {
    code = e.status;
  }
  assert.equal(code, 2);
  let code2 = 0;
  try {
    execFileSync(process.execPath, [fileURLToPathLocal('./pre-push-basic.mjs'), '--skip-arch', '--list'], { encoding: 'utf8', stdio: 'pipe' });
  } catch (e) {
    code2 = e.status;
  }
  assert.equal(code2, 2, '原因位置写成别的参数也算没写');
});

function fileURLToPathLocal(rel) {
  return new URL(rel, import.meta.url).pathname;
}

test('收尾：arch 包没跑 / 没过算一步没过、退出码 1（basic 全过也一样）；通过、--skip-arch、没碰 main 都是 0，总结里写明', () => {
  const logs = [];
  const log = (t) => logs.push(t);
  assert.equal(finish({ failed: [], arch: 'fail', log }), 1);
  assert.match(logs.at(-1), /1 步没过/);
  assert.ok(logs.at(-1).includes(ARCH_FAILED));
  assert.equal(finish({ failed: ['x'], arch: 'fail', log }), 1);
  assert.match(logs.at(-1), /2 步没过/);
  assert.equal(finish({ failed: [], arch: 'ok', log }), 0);
  assert.match(logs.at(-1), /arch 包通过/);
  assert.equal(finish({ failed: [], arch: 'skip', log }), 0);
  assert.match(logs.at(-1), /arch 包未跑（--skip-arch）/);
  assert.equal(finish({ failed: [], arch: 'none', log }), 0);
  assert.equal(finish({ failed: [], arch: 'fail', list: true, log }), 0, '--list 只列不判');
});
