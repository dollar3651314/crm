// scripts/check-release.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { problems } from './check-release.mjs';

const OK = `
name: ci
on: { push: { branches: [staging, main] } }
permissions:
  contents: read
jobs:
  ci-ok:
    runs-on: ubuntu-24.04
    steps: [{ run: echo ok }]
  image:
    needs: [ci-ok]
    if: github.event_name == 'push' && github.ref == 'refs/heads/staging'
    permissions:
      contents: read
      packages: write
    steps:
      - run: docker push x:staging
  prod-image:
    needs: [ci-ok]
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    permissions:
      contents: read
    steps:
      - run: docker build -t x:prod-1 .
  promote-production:
    needs: [prod-image]
    if: github.event_name == 'push' && github.ref == 'refs/heads/main'
    environment: production
    permissions:
      contents: read
      packages: write
    steps:
      - run: docker tag x:prod-1 x:production && docker push x:production
`;

/** 在 OK 上做一处替换，确认替换真的发生了 */
function mutate(from, to) {
  assert.ok(OK.includes(from), from);
  return OK.replace(from, to);
}

test('现在的写法通过；仓库里真实的 ci.yml 也通过', () => {
  assert.deepEqual(problems({ 'ci.yml': OK }), []);
  const real = readFileSync(new URL('../.github/workflows/ci.yml', import.meta.url), 'utf8');
  assert.deepEqual(problems({ 'ci.yml': real }), []);
});

test('绕过：promote-production 去掉 environment、换成别的环境名、表达式、对象写法名字不对 → 报', () => {
  for (const to of ['', '    environment: staging\n', "    environment: ${{ 'production' }}\n", '    environment:\n      name: prod\n']) {
    const p = problems({ 'ci.yml': mutate('    environment: production\n', to) });
    assert.match(p.join('\n'), /必须 environment: production/, JSON.stringify(to));
  }
  // 对象写法、名字对：通过
  assert.deepEqual(problems({ 'ci.yml': mutate('    environment: production\n', '    environment:\n      name: production\n      url: https://x\n') }), []);
});

test('绕过：别的 job 加写权限（packages: write、带引号的键、write-all）、工作流级给写权限、别的工作流文件给写权限 → 报', () => {
  const p1 = problems({ 'ci.yml': mutate("    permissions:\n      contents: read\n    steps:\n      - run: docker build", "    permissions:\n      contents: read\n      'packages': write\n    steps:\n      - run: docker build") });
  assert.match(p1.join('\n'), /job prod-image：有写镜像仓库权限/);
  const p2 = problems({ 'ci.yml': mutate("  ci-ok:\n    runs-on: ubuntu-24.04\n", '  ci-ok:\n    permissions: write-all\n    runs-on: ubuntu-24.04\n') });
  assert.match(p2.join('\n'), /job ci-ok：有写镜像仓库权限/);
  const p3 = problems({ 'ci.yml': mutate('permissions:\n  contents: read\njobs:', 'permissions:\n  contents: read\n  packages: write\njobs:') });
  assert.match(p3.join('\n'), /工作流级 permissions 给了写权限/);
  const p4 = problems({ 'ci.yml': OK, 'other.yml': 'jobs:\n  x:\n    environment: production\n    permissions: { packages: write }\n    steps: [{ run: echo }]\n' });
  assert.match(p4.join('\n'), /other\.yml 的 job x：有写镜像仓库权限/);
});

test('绕过：promote 的 if 不限 main / 不限 push、needs 不等 prod-image；image 的 if 不限 staging；prod-image 不限 main 或不在 → 报', () => {
  const promoteIf = "    needs: [prod-image]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n";
  assert.match(problems({ 'ci.yml': mutate(promoteIf, "    needs: [prod-image]\n    if: github.event_name == 'push'\n") }).join(), /promote-production：if 必须正好是/);
  assert.match(problems({ 'ci.yml': mutate(promoteIf, "    needs: [prod-image]\n    if: github.ref == 'refs/heads/main'\n") }).join(), /promote-production：if 必须正好是/);
  assert.match(problems({ 'ci.yml': mutate(promoteIf, "    needs: [ci-ok]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n") }).join(), /needs 里要有 prod-image/);
  assert.match(problems({ 'ci.yml': mutate("github.ref == 'refs/heads/staging'", "github.ref != ''") }).join(), /job image：.*staging/);
  const prodIf = "    needs: [ci-ok]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n    permissions:\n      contents: read\n    steps:";
  assert.match(problems({ 'ci.yml': mutate(prodIf, "    needs: [ci-ok]\n    permissions:\n      contents: read\n    steps:") }).join(), /prod-image：if 必须正好是/);
  assert.match(problems({ 'ci.yml': mutate('  prod-image:', '  build-prod:') }).join(), /没有 prod-image/);
});

test('绕过（#170 复审 🟡5）：promote-production / prod-image 的 if 在"合并到 main"后面再接条件（手动触发、别的分支、always()）→ 报；子串都在也不行', () => {
  const promoteIf = "    needs: [prod-image]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n";
  for (const extra of [" || github.event_name == 'workflow_dispatch'", " || github.ref == 'refs/heads/staging'", ' || always()', " || (github.event_name == 'push' && github.ref == 'refs/heads/main')"]) {
    const bad = mutate(promoteIf, `    needs: [prod-image]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'${extra}\n`);
    assert.match(problems({ 'ci.yml': bad }).join(), /job promote-production：if 必须正好是/, extra);
    const prodIf = "    needs: [ci-ok]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n    permissions:\n      contents: read\n    steps:";
    const bad2 = mutate(prodIf, `    needs: [ci-ok]\n    if: github.event_name == 'push' && github.ref == 'refs/heads/main'${extra}\n    permissions:\n      contents: read\n    steps:`);
    assert.match(problems({ 'ci.yml': bad2 }).join(), /job prod-image：if 必须正好是/, extra);
  }
  // 包一层 \${{ }} 也不认（ci.yml 里就是裸写的这一句）
  assert.match(problems({ 'ci.yml': mutate(promoteIf, "    needs: [prod-image]\n    if: ${{ github.event_name == 'push' && github.ref == 'refs/heads/main' }}\n") }).join(), /promote-production：if 必须正好是/);
});

test('绕过：在 promote-production 以外移动 production 标签（prod-image、image、别的工作流文件）、job 调别的工作流 → 报', () => {
  assert.match(problems({ 'ci.yml': mutate('docker build -t x:prod-1 .', 'docker build -t x:production .') }).join(), /job prod-image：提到 :production/);
  assert.match(problems({ 'ci.yml': mutate('docker push x:staging', 'docker push x:production') }).join(), /job image：提到 :production/);
  assert.match(problems({ 'ci.yml': OK, 'manual.yml': 'jobs:\n  m:\n    steps:\n      - run: docker push x:production\n' }).join(), /manual\.yml 的 job m：提到 :production/);
  assert.match(problems({ 'ci.yml': OK, 'reuse.yml': 'jobs:\n  r:\n    uses: ./.github/workflows/other.yml\n' }).join(), /reuse\.yml 的 job r：提到 :production 标签（或调了别的工作流）/);
});

test('YAML 解析不了 → 报', () => {
  assert.match(problems({ 'ci.yml': 'jobs: [\n' }).join(), /YAML 解析不了/);
});
