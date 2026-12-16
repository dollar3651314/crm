import { test } from 'node:test';
import assert from 'node:assert/strict';
import { acStats, adminPages, allowKeys, problems } from './progress-report.mjs';

const files = {
  'web/admin/src/a.test.ts': "test('AC-02-01 开户', () => {}); test('AC-02-02 一半', () => {}); test('AC-02-06 推断', () => {});",
  'web/admin/src/noname.test.ts': "test('没写编号', () => {});",
};
const opts = { readFile: (p) => files[p] ?? null, listE2e: () => [] };
const ac = (id, extra) => ({ id, batch: 2, priority: 'P0', tests: [], ...extra });
const table = (ready) => ({
  readyForAcceptance: ready,
  acs: [
    ac('AC-02-01', { tests: ['web/admin/src/a.test.ts'] }),
    ac('AC-02-02', { tests: ['web/admin/src/a.test.ts'], partial: '还差页面' }),
    ac('AC-02-03', { tests: ['web/admin/src/gone.test.ts'] }),
    ac('AC-02-04', { manual: '人工：要真机' }),
    ac('AC-02-05', { tests: ['web/admin/src/noname.test.ts'] }),
    ac('AC-02-06', { tests: ['web/admin/src/a.test.ts'], dependsOnInferred: true }),
    ac('AC-02-07', { partial: '一个用例都没有' }),
    { id: 'AC-02-08', batch: null, priority: 'P0', tests: [], void: '作废' },
  ],
});
const menu = "export const MENU = [{ key: 'work', items: [{ key: 'home', batch: 1 }, { key: 'customers', batch: 2, perms: ['KH-01'] }] }, { key: 'f', items: [{ key: 'funds', batch: 3 }] }];\n// 注释里的 { key: 'fake', batch: 1 } 不算";
const app = (done, routes) => `import { P } from './pages/P';\nimport { PlaceholderPage } from './pages/PlaceholderPage';\nconst DONE = new Set([${done.map((d) => `'${d}'`).join(', ')}]);\nconst x = <>${routes.map((r) => `<Route path="/${r}" element={<P />} />`).join('')}</>;`;
const allow = "const ALLOW: Record<string, string> = {\n  '/api/admin/x q': B27,\n  '/api/admin/x size': B27,\n};";

test('AC 统计和 check-coverage 同一口径：完整 / 有条件 / 人工 / 一半 / 没覆盖（文件不存在、用例名没编号、partial 没用例都算没覆盖）/ 作废不算', () => {
  const s = acStats(table([]), opts).get(2);
  assert.deepEqual(
    { total: s.total, done: s.done, conditional: s.conditional, manual: s.manual, partial: s.partial, none: s.none, missing: s.missing },
    { total: 7, done: 1, conditional: 1, manual: 1, partial: 1, none: 3, missing: ['AC-02-03', 'AC-02-05', 'AC-02-07'] },
  );
});

test('后台页：按 DONE 判真页面还是占位页；ALLOW 读出条目', () => {
  const pages = adminPages(menu, app(['home'], ['home']));
  assert.deepEqual([...pages], [
    { key: 'home', batch: 1, done: true },
    { key: 'customers', batch: 2, done: false },
    { key: 'funds', batch: 3, done: false },
  ]);
  assert.deepEqual(pages.errors, []);
  assert.deepEqual(allowKeys(allow), ['/api/admin/x q', '/api/admin/x size']);
});

test('绕过：只把 key 写进 DONE、没有 path="/key" 的路由 → 报错（PR #39 审查 🟡1）', () => {
  const pages = adminPages(menu, app(['home', 'customers'], ['home']));
  assert.match(pages.errors.join('\n'), /DONE 里的 customers 没有 path="\/customers" 的真页面路由/);
  const t = table([]);
  assert.ok(problems(t, acStats(t, opts), pages, []).some((x) => x.includes('customers')));
});

test('绕过：DONE 的路由指向占位页、跳转、非 ./pages/ 组件，或 DONE 有不在菜单里的 key → 报错（PR #41 审查 🟡1）', () => {
  const base = app(['home', 'customers'], ['home']);
  for (const el of ['<PlaceholderPage menuKey="customers" batch={2} />', '<Navigate to="/home" />', '<Q />']) {
    const errs = adminPages(menu, `${base}\nconst y = <Route path="/customers" element={${el}} />;`).errors.join('\n');
    assert.match(errs, /DONE 里的 customers 没有 path="\/customers" 的真页面路由/, el);
  }
  assert.match(adminPages(menu, `${base}\nconst y = <div path="/customers" />;`).errors.join('\n'), /customers 没有/);
  assert.deepEqual(adminPages(menu, `${base}\nconst y = <Route path={'/customers'} element={<P />} />;`).errors, []);
  assert.match(adminPages(menu, app(['home', 'ghost'], ['home', 'ghost'])).errors.join('\n'), /DONE 里的 ghost 不在菜单里/);
});

test('绕过：MENU 里写简写、展开，ALLOW 里写展开、计算键 → 报错，不静默丢页（PR #41 审查 🟡2、🟡3）', () => {
  assert.match(adminPages("export const MENU = [{ key: 'w', items: [{ key: 'customers', batch }] }];", app([], [])).errors.join('\n'), /简写、展开或计算键/);
  assert.match(adminPages("export const MENU = [{ key: 'w', items: [{ ...base, key: 'customers' }] }];", app([], [])).errors.join('\n'), /简写、展开或计算键/);
  assert.match(adminPages("export const MENU = [{ key: 'w', items: [{ key: 'customers' }] }];", app([], [])).errors.join('\n'), /batch 不是数字字面量/);
  assert.throws(() => allowKeys('const ALLOW = { ...OTHER };'), /展开或计算键/);
  assert.throws(() => allowKeys("const ALLOW = { [K]: 'x' };"), /展开或计算键/);
});

test('绕过：batch 写成变量、MENU / DONE / ALLOW 改名 → 报错，不当成"全通过"', () => {
  assert.match(adminPages("export const MENU = [{ key: 'w', items: [{ key: 'home', batch: B }] }];", app([], [])).errors.join('\n'), /batch 不是数字字面量/);
  assert.match(adminPages("export const MENU2 = [{ key: 'home', batch: 1 }];", app([], [])).errors.join('\n'), /读不到任何页面/);
  assert.match(adminPages(menu, "const DONE2 = new Set(['home']);").errors.join('\n'), /找不到 const DONE/);
  assert.throws(() => allowKeys("const ALLOW2 = { 'a b': 'x' };"), /找不到 const ALLOW/);
});

test('门禁：没有批次要交验收时不拦', () => {
  const t = table([]);
  assert.deepEqual(problems(t, acStats(t, opts), adminPages(menu, app(['home'], ['home'])), allowKeys(allow)), []);
});

test('门禁：要交验收的批次有没覆盖、只覆盖一半、占位页、ALLOW 非空，各报一条；后面批次的占位页不算', () => {
  const t = table([2]);
  const bad = problems(t, acStats(t, opts), adminPages(menu, app(['home'], ['home'])), allowKeys(allow));
  assert.equal(bad.length, 4);
  assert.match(bad[0], /3 条 AC 没覆盖：AC-02-03、AC-02-05、AC-02-07/);
  assert.match(bad[1], /1 条 AC 只覆盖一半/);
  assert.match(bad[2], /占位页：customers$/);
  assert.match(bad[3], /ALLOW 里还有 2 条/);
});

test('门禁：全做完的批次通过', () => {
  const t = { readyForAcceptance: [2], acs: [ac('AC-02-01', { tests: ['web/admin/src/a.test.ts'] })] };
  assert.deepEqual(problems(t, acStats(t, opts), adminPages(menu, app(['home', 'customers'], ['home', 'customers'])), []), []);
});
