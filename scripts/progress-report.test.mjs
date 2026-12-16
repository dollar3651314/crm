import { test } from 'node:test';
import assert from 'node:assert/strict';
import { acStats, adminPages, allowKeys, problems } from './progress-report.mjs';

const table = (ready) => ({
  readyForAcceptance: ready,
  acs: [
    { id: 'AC-1', batch: 2, tests: ['a.test.ts'] },
    { id: 'AC-2', batch: 2, tests: ['a.test.ts'], partial: '还差页面' },
    { id: 'AC-3', batch: 2, tests: ['gone.test.ts'] },
    { id: 'AC-4', batch: 2, tests: [], manual: '人工：要真机' },
    { id: 'AC-5', batch: null },
  ],
});
const exists = (f) => f === 'a.test.ts';
const menu = "export const MENU = [{ key: 'work', items: [{ key: 'home', batch: 1 }, { key: 'customers', batch: 2, perms: ['KH-01'] }] }, { key: 'f', items: [{ key: 'funds', batch: 3 }] }];\n// 注释里的 { key: 'fake', batch: 1 } 不算";
const app = "const DONE = new Set(['home']);";
const allow = "const ALLOW: Record<string, string> = {\n  '/api/admin/x q': B27,\n  '/api/admin/x size': B27,\n};";

test('AC 统计：完整 / 只覆盖一半 / 没用例（用例文件不存在也算没用例）/ 人工算完整 / 作废的不算', () => {
  const s = acStats(table([]), exists).get(2);
  assert.deepEqual({ total: s.total, done: s.done, partial: s.partial, none: s.none, missing: s.missing }, { total: 4, done: 2, partial: 1, none: 1, missing: ['AC-3'] });
});

test('后台页：按 DONE 判真页面还是占位页；ALLOW 读出条目', () => {
  assert.deepEqual(adminPages(menu, app), [
    { key: 'home', batch: 1, done: true },
    { key: 'customers', batch: 2, done: false },
    { key: 'funds', batch: 3, done: false },
  ]);
  assert.deepEqual(allowKeys(allow), ['/api/admin/x q', '/api/admin/x size']);
});

test('门禁：没有批次要交验收时不拦', () => {
  const t = table([]);
  assert.deepEqual(problems(t, acStats(t, exists), adminPages(menu, app), allowKeys(allow)), []);
});

test('门禁：要交验收的批次有没用例、只覆盖一半、占位页、ALLOW 非空，各报一条；后面批次的占位页不算', () => {
  const t = table([2]);
  const bad = problems(t, acStats(t, exists), adminPages(menu, app), allowKeys(allow));
  assert.equal(bad.length, 4);
  assert.match(bad[0], /1 条 AC 没有存在的用例：AC-3/);
  assert.match(bad[1], /1 条 AC 只覆盖一半/);
  assert.match(bad[2], /占位页：customers$/);
  assert.match(bad[3], /ALLOW 里还有 2 条/);
});

test('门禁：全做完的批次通过', () => {
  const t = { readyForAcceptance: [2], acs: [{ id: 'AC-1', batch: 2, tests: ['a.test.ts'] }] };
  assert.deepEqual(problems(t, acStats(t, exists), adminPages(menu, "const DONE = new Set(['home', 'customers']);"), []), []);
});
