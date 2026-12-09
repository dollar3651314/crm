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

test('浮动标签、只有版本、只有 digest 都拦', () => {
  for (const r of ['mysql:8.4', 'mysql', `mysql@sha256:${D1}`, 'mysql:latest']) {
    assert.match(checkRefs(imageRefs('ci.yml', `        image: ${r}`)).join(), /没有钉到/, r);
  }
  assert.match(checkRefs(imageRefs('Dockerfile', 'FROM eclipse-temurin:25-jre')).join(), /没有钉到/);
});

test('同一版本两处 digest 不一样就拦', () => {
  const refs = [...imageRefs('a/Dockerfile', `FROM mysql:8.4.13@sha256:${D1}`), ...imageRefs('ci.yml', `    image: mysql:8.4.13@sha256:${D2}`)];
  assert.match(checkRefs(refs).join(), /digest 和 a\/Dockerfile:1 不一样/);
});
