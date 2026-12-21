// scripts/check-scan-registry.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { shape, shrinkOnly, checkRepo } from './check-scan-registry.mjs';

const WHY = '这一类单子不带交易账号和地址';
const BASE = { unscanned: { 'GET /api/admin/a/{id}': WHY }, allow: { 'op KH-05 GET /api/admin/c': WHY } };

test('正例：原样、删一行都通过', () => {
  assert.deepEqual(shape(BASE), []);
  assert.deepEqual(shrinkOnly(BASE, BASE), []);
  assert.deepEqual(shrinkOnly({ unscanned: {}, allow: BASE.allow }, BASE), []);
  assert.deepEqual(shrinkOnly({ unscanned: { x: WHY } }, null), [], 'base 上没有当第一次引入');
});

test('绕过：unscanned 加一行、allow 加一行、改一个字（等于删一加一），都报', () => {
  assert.equal(shrinkOnly({ unscanned: { ...BASE.unscanned, 'GET /api/admin/b': WHY }, allow: BASE.allow }, BASE).length, 1);
  assert.equal(shrinkOnly({ unscanned: BASE.unscanned, allow: { ...BASE.allow, 'sl KH-06 GET /api/admin/w': WHY } }, BASE).length, 1);
  assert.match(shrinkOnly({ unscanned: { 'GET /api/admin/a/{ID}': WHY }, allow: BASE.allow }, BASE)[0], /unscanned 多了一条/);
});

test('绕过：理由太短、表写成数组或缺了，都报', () => {
  assert.equal(shape({ unscanned: { a: '短' }, allow: {} }).length, 1);
  assert.equal(shape({ unscanned: ['GET /api/admin/a'], allow: {} }).length, 1);
  assert.equal(shape({ unscanned: {} }).length, 1);
});

test('不给 --base-ref、ref 取不到，直接失败', () => {
  assert.equal(checkRepo(null).length, 1);
  assert.ok(checkRepo('no-such-ref-zzz').some((x) => x.includes('取不到')));
});
