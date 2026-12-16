// scripts/check-admin-entries.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { problems, shrinkOnly, shapeMatches, checkRepo } from './check-admin-entries.mjs';

const EPS = ['GET /api/admin/a', 'GET /api/admin/a/{id}', 'POST /api/admin/a/{id}/revoke', 'DELETE /api/admin/a/{id}/tags/{tagId}', 'ALL /api/admin/any'];
/** 只看"哪个接口没人调"（去掉说明） */
const missing = (files, exempt = {}, eps = EPS) => problems(eps, exempt, files).map((b) => b.split('：')[0]).sort();

const GOOD = `
  declare const id: number, tagId: number, f: { q: string };
  const URL = '/api/admin/a';
  const url = (q: string) => \`\${URL}?q=\${q}\`;
  export function List() { return <DataList url={url} />; }
  const act = async (path: string, body: object = {}) => api(\`\${URL}/\${id}/\${path}\`, body);
  void act('revoke', { reason: 'x' });
  void api(\`/api/admin/a/\${id}\`);
  void api(\`/api/admin/a/\${id}/tags/\${tagId}\`, undefined, 'DELETE');
  void fetch('/api/admin/any', { method: 'PATCH' });
`;

test('正例：常量拼网址、DataList 的 url 函数（GET 字面量）、函数参数顺着调用取实参、DELETE / fetch 的方法、ALL 任何方法都算', () => {
  assert.deepEqual(missing({ 'p.tsx': GOOD }), []);
});

test('PR #43 的原样：撤销认证接口后端有、页面没人调，报出来并提示怎么办', () => {
  const b = problems(['POST /api/admin/kyc/customers/{customerId}/revoke'], {}, { 'p.tsx': "api('/api/admin/customers/1');" });
  assert.equal(b.length, 1);
  assert.match(b[0], /^POST \/api\/admin\/kyc\/customers\/\{customerId\}\/revoke：后台前端没有页面调这个接口/);
});

test('绕过：只在注释、类型、测试文件、testsupport 外的字符串里提到非 GET 接口，都不算调了', () => {
  const src = `
    // api(\`/api/admin/a/\${id}/revoke\`, {});
    type T = '/api/admin/a/1/revoke';
    const help = '/api/admin/a/1/revoke';
  `;
  assert.deepEqual(missing({ 'p.tsx': src }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
});

test('绕过：用错方法——POST 接口只被 GET 调、DELETE 接口用 POST 调、fetch 不写 method，都不算', () => {
  assert.deepEqual(missing({ 'p.tsx': "api('/api/admin/a/1/revoke');" }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
  assert.deepEqual(missing({ 'p.tsx': "api('/api/admin/a/1/tags/2', {});" }, {}, ['DELETE /api/admin/a/{id}/tags/{tagId}']), ['DELETE /api/admin/a/{id}/tags/{tagId}']);
  assert.deepEqual(missing({ 'p.tsx': "fetch('/api/admin/a/1/revoke');" }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
});

test('绕过：路径只是前缀、前面多一段、同名的另一个变量、调用写在别的函数名下，都不算', () => {
  assert.deepEqual(missing({ 'p.tsx': "api('/api/admin/a', {});" }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
  assert.deepEqual(missing({ 'p.tsx': "api('/x/api/admin/a/1/revoke', {});" }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
  const shadow = "const P = '/api/admin/a/1/revoke'; function f() { const P = '/api/admin/b'; return api(P, {}); }";
  assert.deepEqual(missing({ 'p.tsx': shadow }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
  assert.deepEqual(missing({ 'p.tsx': "post('/api/admin/a/1/revoke', {});" }, {}, ['POST /api/admin/a/{id}/revoke']), ['POST /api/admin/a/{id}/revoke']);
});

test('绕过：豁免——理由太短、豁免不存在的接口、豁免已经调了的接口，都报；登记了理由的不再报', () => {
  const b = problems(['POST /api/admin/a/{id}/revoke', 'GET /api/admin/a'], { 'POST /api/admin/a/{id}/revoke': '以后做', 'GET /api/admin/a': '页面已经调了还豁免没有用处', 'GET /api/admin/none': '这个接口根本不存在不该豁免' }, { 'p.tsx': "api('/api/admin/a');" });
  assert.deepEqual(b.sort(), ['豁免里的 GET /api/admin/a 页面已经调了，删掉这条豁免', '豁免里的 GET /api/admin/none 不在接口清单里（删掉这条）', '豁免里的 POST /api/admin/a/{id}/revoke 理由不到 10 个字'].sort());
  assert.deepEqual(problems(['POST /api/admin/a/{id}/revoke'], { 'POST /api/admin/a/{id}/revoke': 'B2-7 页面还没做，接口先上，页面做出来时删掉' }, {}), []);
});

test('绕过：豁免只许删不许加——加一条、改一条的键都报；删一条不报；base 上没有文件当第一次引入', () => {
  const base = { 'GET /api/admin/a': 'x', 'GET /api/admin/b': 'y' };
  assert.deepEqual(shrinkOnly({ 'GET /api/admin/a': 'x', 'GET /api/admin/c': 'z' }, base), ['豁免多了一条 GET /api/admin/c（和 base 比只许删不许加；要加先报 Amos）']);
  assert.equal(shrinkOnly({ 'GET /api/admin/A': 'x' }, base).length, 1);
  assert.deepEqual(shrinkOnly({ 'GET /api/admin/a': 'x' }, base), []);
  assert.deepEqual(shrinkOnly({ 'GET /api/admin/c': 'x' }, null), []);
});

test('绕过：清单为空或不是数组直接报；没给 --base-ref 直接报', () => {
  assert.match(problems([], {}, {}).join(), /一条接口都没有/);
  assert.match(problems(undefined, {}, {}).join(), /一条接口都没有/);
  assert.match(checkRepo(null).join(), /要给 --base-ref/);
});

test('路径比对：{变量} 对上一个洞或一段字，后面只能是结尾、? 或一个洞', () => {
  assert.equal(shapeMatches('/api/admin/a/{id}', '/api/admin/a/\0'), true);
  assert.equal(shapeMatches('/api/admin/a/{id}', '/api/admin/a/12?x=1'), true);
  assert.equal(shapeMatches('/api/admin/a', '/api/admin/a\0'), true);
  assert.equal(shapeMatches('/api/admin/a', '/api/admin/ab'), false);
  assert.equal(shapeMatches('/api/admin/a/{id}', '/api/admin/a/'), false);
  assert.equal(shapeMatches('/api/admin/a/{id}', '/api/admin/a/1/2'), false);
});

test('仓库里现在的接口全部有入口或已豁免', () => {
  assert.deepEqual(checkRepo('HEAD'), []);
});
