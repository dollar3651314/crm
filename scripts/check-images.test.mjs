// scripts/check-images.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { imageRefs, checkRefs } from './check-images.mjs';

const D1 = 'a'.repeat(64);
const D2 = 'b'.repeat(64);

test('钉了版本和 digest、各处一致：通过；自己的镜像变量不查', () => {
  const refs = [
    ...imageRefs('Dockerfile', `FROM nginx:1.27.5-alpine@sha256:${D1}\nCOPY a b`),
    ...imageRefs('compose.yml', `  web:\n    image: \${CRM_WEB_IMAGE:-crm-web:local}\n  m:\n    image: nginx:1.27.5-alpine@sha256:${D1}`),
  ];
  assert.equal(refs.length, 2);
  assert.deepEqual(checkRefs(refs), []);
});

test('绕过：浮动标签、只有版本、只有 digest 都拦', () => {
  for (const r of ['mysql:8.4', 'mysql', `mysql@sha256:${D1}`, 'mysql:latest']) {
    assert.match(checkRefs(imageRefs('ci.yml', `        image: ${r}`)).join(), /没有钉到/, r);
  }
  assert.match(checkRefs(imageRefs('Dockerfile', 'FROM eclipse-temurin:25-jre')).join(), /没有钉到/);
});

test('同一版本两处 digest 不一样就拦', () => {
  const refs = [...imageRefs('a/Dockerfile', `FROM mysql:8.4.13@sha256:${D1}`), ...imageRefs('ci.yml', `    image: mysql:8.4.13@sha256:${D2}`)];
  assert.match(checkRefs(refs).join(), /digest 和 a\/Dockerfile:1 不一样/);
});

test('绕过：CI 改写成 mirror.gcr.io/library/…、docker.io/library/… 的同一个 Docker Hub 镜像，digest 也要和编排一致（crm-ci-dockerhub#1）', () => {
  for (const alias of ['mirror.gcr.io/library/mysql', 'docker.io/library/mysql', 'docker.io/mysql', 'library/mysql', 'index.docker.io/library/mysql']) {
    const bad = [...imageRefs('compose.yml', `    image: mysql:8.4.13@sha256:${D1}`), ...imageRefs('ci.yml', `        image: ${alias}:8.4.13@sha256:${D2}`)];
    assert.match(checkRefs(bad).join(), /mysql:8\.4\.13 的 digest 和 compose\.yml:1 不一样/, alias);
    const ok = [...imageRefs('compose.yml', `    image: mysql:8.4.13@sha256:${D1}`), ...imageRefs('ci.yml', `        image: ${alias}:8.4.13@sha256:${D1}`)];
    assert.deepEqual(checkRefs(ok), [], alias);
  }
  // 别的仓库的同名镜像不算同一个（ghcr.io/x/mysql 和 Docker Hub 的 mysql 各比各的）
  const other = [...imageRefs('compose.yml', `    image: mysql:8.4.13@sha256:${D1}`), ...imageRefs('ci.yml', `        image: ghcr.io/x/mysql:8.4.13@sha256:${D2}`)];
  assert.deepEqual(checkRefs(other), []);
});

test('绕过：只放过自己镜像的变量写法；第三方镜像借变量躲检查的都拦（PR #6 运维安全 🟡5）', () => {
  for (const r of ['MYSQL', 'CRM_DB'].map((v) => '${' + v + '_IMAGE:-mysql:8.4}').concat(['${' + 'CRM_WEB_IMAGE}', '$IMG'])) {
    assert.match(checkRefs(imageRefs('compose.yml', `    image: ${r}`)).join(), /用变量指定镜像/, r);
  }
  assert.match(checkRefs(imageRefs('Dockerfile', 'ARG BASE=nginx\nFROM ${BASE}')).join(), /用变量指定镜像/);
  assert.deepEqual(checkRefs(imageRefs('compose.yml', '    image: ${CRM_MT5_SIM_IMAGE:-crm-mt5-sim:local}')), []);
});

test('绕过：Dockerfile 里 # syntax=、COPY --from=、RUN --mount=…from= 写的镜像也要钉死（PR #30 第 2 轮 🟡3）', () => {
  const df = `# syntax=docker/dockerfile:1\nFROM eclipse-temurin:25-jre@sha256:${D1} AS build\nCOPY --from=mysql:8.4.5 /x /y\nRUN --mount=type=bind,from=redis:7,source=/a,target=/b true\nCOPY --from=build /app /app\nCOPY --from=0 /a /b\n`;
  const refs = imageRefs('crm-app/Dockerfile', df).map((r) => r.ref);
  assert.deepEqual(refs, ['docker/dockerfile:1', `eclipse-temurin:25-jre@sha256:${D1}`, 'mysql:8.4.5', 'redis:7']);
  const problems = checkRefs(imageRefs('crm-app/Dockerfile', df)).join('\n');
  for (const r of ['docker/dockerfile:1', 'mysql:8.4.5', 'redis:7']) assert.match(problems, new RegExp(`${r.replace(/[.]/g, '\\.')} 没有钉到`), r);
});

test('Dockerfile.prod、Containerfile 也算 Dockerfile；yml 里的 --from= 不算', () => {
  assert.equal(imageRefs('web/Dockerfile.prod', 'COPY --from=nginx:1 /a /b').length, 1);
  assert.equal(imageRefs('x/Containerfile', '# syntax=docker/dockerfile:1').length, 1);
  assert.equal(imageRefs('.github/workflows/ci.yml', '      - run: docker build --from=x .').length, 0);
});
