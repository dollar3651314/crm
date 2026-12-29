import { test } from 'node:test';
import assert from 'node:assert/strict';
import { check, counts, portalCounts, SHELL } from './check-e2e-shell-stubs.mjs';

const RESTORE = '/api/admin/restore/status';
const stub = (p) => `  await page.route('**${p}', (r) => r.fulfill({ json: {} }));`;
const all = (n = 1) => Array.from({ length: n }, () => SHELL.map(stub).join('\n')).join('\n');
const without = (p) => SHELL.filter((x) => x !== p).map(stub).join('\n');
const ADMIN_DATA = "  await page.route('**/api/admin/staff', (r) => r.fulfill({ json: [] }));";

test('都接住、几处 open 就几次：不报；完全不碰后台接口的（门户页）不报；(u) => u.pathname === 写法也算', () => {
  assert.equal(check(all(1) + '\n' + ADMIN_DATA), null);
  assert.equal(check(all(2)), null);
  // 门户页不套后台规则（#222 起门户登录要连未读数一起接住，见最后一条）
  assert.equal(check("await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: {} }));\nawait page.route('**/api/portal/notices/unread', (r) => r.fulfill({ json: {} }));"), null);
  const fn = without(RESTORE) + `\n  await page.route((u) => u.pathname === '${RESTORE}', async (route) => { await route.fulfill({ json: {} }); });`;
  assert.equal(check(fn), null);
  assert.equal(counts(fn)[RESTORE], 1);
});

test('绕过：少接一条（#143 CI 的 list-range-all-layout）、两处 open 里一处漏了（staff-layout）都报，报出漏的那条', () => {
  const one = without(RESTORE);
  assert.match(check(one), /\/api\/admin\/restore\/status 0 次/);
  assert.match(check(one), /少接的 \/api\/admin\/restore\/status/);
  assert.match(check(all(1) + '\n' + one), /\/api\/admin\/restore\/status 1 次/);
});

test('绕过：路径只出现在用例标题字符串里（不是 route 的第一个参数）→ 不算接住，照样报', () => {
  const src = `${without(RESTORE)}\ntest('外壳接住 ${RESTORE}', async () => {});`;
  assert.equal(counts(src)[RESTORE], 0);
  assert.match(check(src), /少接的 \/api\/admin\/restore\/status/);
  // 写在 route 的处理函数里（不在第一个参数）也不算
  const inHandler = `${without(RESTORE)}\n  await page.route('**/api/admin/me', (r) => r.fulfill({ json: { note: '${RESTORE}' } }));`;
  assert.equal(counts(inHandler)[RESTORE], 0);
  assert.match(check(inHandler), /少接的 \/api\/admin\/restore\/status/);
});

test('绕过：route 了但处理函数只 fallback / continue / abort（没 fulfill）→ 不算接住，照样报', () => {
  for (const h of ['(r) => r.fallback()', '(r) => r.continue()', "(r) => r.abort('failed')"]) {
    const src = `${without(RESTORE)}\n  await page.route('**${RESTORE}', ${h});`;
    assert.equal(counts(src)[RESTORE], 0, h);
    assert.match(check(src), /少接的 \/api\/admin\/restore\/status/, h);
  }
});

test('绕过：用 route + fulfill 固定了后台数据、三条外壳请求一条都没接 → 报', () => {
  assert.match(check(ADMIN_DATA), /一条外壳全局请求都没接住/);
  // 三条都只 fallback 也一样
  const fb = SHELL.map((p) => `  await page.route('**${p}', (r) => r.fallback());`).join('\n');
  assert.match(check(ADMIN_DATA + '\n' + fb), /一条外壳全局请求都没接住/);
});

test('注释里写的不算；更长的路径（/api/admin/home/todos/x）不算；双引号、反引号也认；解析不了直接报错', () => {
  assert.equal(counts(`// page.route('**${RESTORE}', (r) => r.fulfill({}))\nconst x = 1;`)[RESTORE], 0);
  assert.equal(counts("page.route('**/api/admin/home/todos/extra', (r) => r.fulfill({}))")['/api/admin/home/todos'], 0);
  assert.equal(counts('page.route("**/api/admin/notices/badge", (r) => r.fulfill({})); page.route(`**/api/admin/notices/badge`, (r) => r.fulfill({}));')['/api/admin/notices/badge'], 2);
  assert.throws(() => counts(`page.route('**${RESTORE}', (r) => {`), /解析不了/);
});

test('门户（#222）：固定了门户登录却没接未读数 → 报；接住了（字符串或 pathname 写法）不报；两处登录只接一处也报；不固定门户登录的不管', () => {
  const me = "  await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: {} }));";
  const unread = "  await page.route('**/api/portal/notices/unread', (r) => r.fulfill({ json: { unread: 0 } }));";
  assert.match(check(me), /\/api\/portal\/notices\/unread 0 次/);
  assert.equal(check(me + '\n' + unread), null);
  assert.equal(check(me + "\n  await page.route((u) => u.pathname === '/api/portal/notices/unread', (r) => r.fulfill({ json: { unread: 0 } }));"), null);
  assert.match(check(me + '\n' + me + '\n' + unread), /固定了门户登录 2 次/);
  assert.equal(check(unread), null);
  // 只 fallback 不算接住；路径写在标题里不算
  assert.match(check(me + "\n  await page.route('**/api/portal/notices/unread', (r) => r.fallback());"), /少接/);
  assert.equal(portalCounts(me + "\ntest('/api/portal/notices/unread', () => {});")['/api/portal/notices/unread'], 0);
});
