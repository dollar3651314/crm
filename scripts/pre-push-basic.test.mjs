import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, writeFileSync, mkdirSync, mkdtempSync, rmSync, chmodSync, existsSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { execFileSync } from 'node:child_process';
import { basicSteps, shouldRun, planSyncVitest, syncVitest } from './pre-push-basic.mjs';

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
