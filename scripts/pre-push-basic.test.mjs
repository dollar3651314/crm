import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { basicSteps, shouldRun } from './pre-push-basic.mjs';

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
