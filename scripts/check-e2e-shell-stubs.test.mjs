import { test } from 'node:test';
import assert from 'node:assert/strict';
import { check, counts, SHELL } from './check-e2e-shell-stubs.mjs';

const all = (n = 1) =>
  Array.from({ length: n }, () => SHELL.map((p) => `  await page.route('**${p}', (r) => r.fulfill({ json: {} }));`).join('\n')).join('\n');

test('都接住、几处 open 就几次：不报；完全不接外壳的（门户页）不报', () => {
  assert.equal(check(all(1)), null);
  assert.equal(check(all(2)), null);
  assert.equal(check("await page.route('**/api/portal/auth/me', (r) => r.fulfill({ json: {} }));"), null);
});

test('绕过：少接一条（#143 CI 的 list-range-all-layout）、两处 open 里一处漏了（staff-layout）都报，报出漏的那条', () => {
  const one = all(1).split('\n').filter((l) => !l.includes('restore/status')).join('\n');
  assert.match(check(one), /\/api\/admin\/restore\/status 0 次/);
  assert.match(check(one), /少接的 \/api\/admin\/restore\/status/);
  const two = all(1) + '\n' + one;
  assert.match(check(two), /\/api\/admin\/restore\/status 1 次/);
});

test('注释里写的不算；解析不了直接报错', () => {
  assert.equal(counts("// page.route('**/api/admin/restore/status')\nconst x = 1;")['/api/admin/restore/status'], 0);
  assert.throws(() => counts("page.route('**/api/admin/restore/status', (r) => {"), /解析不了/);
});

test('按路径整段认：u.pathname === 写法也算；更长的路径（/api/admin/home/todos/x）不算；双引号、反引号也认', () => {
  assert.deepEqual(counts("page.route((u) => u.pathname === '/api/admin/restore/status', f)")['/api/admin/restore/status'], 1);
  assert.equal(counts("'**/api/admin/home/todos/extra'")['/api/admin/home/todos'], 0);
  assert.equal(counts('"**/api/admin/notices/badge" `**/api/admin/notices/badge`')['/api/admin/notices/badge'], 2);
});
