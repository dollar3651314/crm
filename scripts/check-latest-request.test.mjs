// scripts/check-latest-request.mjs 的测试（node --test scripts/）。
import test from 'node:test';
import assert from 'node:assert/strict';
import { fileProblems, checkRepo, staleExempt, EXEMPT } from './check-latest-request.mjs';

const IMP = "import { useCallback } from 'react';\nimport { useLatestRequest } from '../useLatestRequest';\n";
const n = (src, imp = IMP, exempt = {}) => fileProblems(imp + src, 'web/admin/src/pages/X.tsx', exempt).length;

const GOOD = `function P() {
  const latest = useLatestRequest();
  const load = useCallback(async (after) => {
    const live = after ? latest.join() : latest.begin();
    try { const p = await api('/x'); if (!live()) return; setRows(p.items); } catch (e) { if (!live()) return; setError(e); } finally { if (live()) setLoading(false); }
  }, [latest]);
}`;

test('正例：用了 useLatestRequest 的 begin / join；await 之前才 set、没有 await、不是 useCallback 的不查', () => {
  assert.equal(n(GOOD), 0);
  assert.equal(n('const load = useCallback(async () => { setLoading(true); await api("/x"); }, []);'), 0);
  assert.equal(n('const load = useCallback(() => { setRows([]); }, []);'), 0);
  assert.equal(n('const load = async () => { const p = await api("/x"); setRows(p); };'), 0);
  assert.equal(n('const load = useCallback(async () => { const p = await api("/x"); setRows(p); }, []);', "import { useCallback } from 'not-react';\n"), 0);
});

test('仓库现状通过（换成 hook 的页都过，其余在 EXEMPT 里登记了理由），EXEMPT 里没有过期的条目', () => {
  assert.deepEqual(checkRepo(), []);
  for (const [k, v] of Object.entries(EXEMPT)) assert.ok(v.length >= 10, `${k} 的理由太短`);
});

test('#322 之前门户佣金明细的原样（await 后直接 set，没有任何保护）报出来', () => {
  assert.equal(n(`function P() { const loadItems = useCallback(async () => {
    setLoading(true);
    try { const p = await api('/api/portal/ib/commissions'); setRows(p.items); setListStats(p.stats); } finally { setLoading(false); }
  }, [span, filter, t]); }`), 1);
});

test('绕过：自己写 useRef 序号、begin 调在别的对象上、async function 写法、set 写在 catch / finally 里、改名 import useCallback，都报', () => {
  assert.equal(n(`function P() { const seq = useRef(0); const load = useCallback(async () => {
    const mine = ++seq.current; const p = await api('/x'); if (mine !== seq.current) return; setRows(p);
  }, []); }`), 1);
  assert.equal(n(`function P() { const other = { begin() { return () => true; } }; const load = useCallback(async () => {
    const live = other.begin(); const p = await api('/x'); if (!live()) return; setRows(p);
  }, []); }`), 1);
  assert.equal(n('const load = useCallback(async function () { const p = await api("/x"); setRows(p); }, []);'), 1);
  assert.equal(n('const load = useCallback(async () => { try { await api("/x"); } catch (e) { setError(e); } }, []);'), 1);
  assert.equal(n('const load = useCallback(async () => { try { await api("/x"); } finally { setLoading(false); } }, []);'), 1);
  assert.equal(n('const load = uc(async () => { const p = await api("/x"); setRows(p); }, []);', "import { useCallback as uc } from 'react';\n"), 1);
});

test('豁免：登记了"文件#变量名"的不报；登记了但已经不需要的报过期', () => {
  const src = 'const load = useCallback(async () => { const p = await api("/x"); setRows(p); }, []);';
  assert.equal(n(src, IMP, { 'web/admin/src/pages/X.tsx#load': '理由写在这里' }), 0);
  assert.equal(n(src, IMP, { 'web/admin/src/pages/X.tsx#other': '理由写在这里' }), 1);
  assert.equal(staleExempt({ 'web/admin/src/pages/X.tsx': IMP + GOOD }, { 'web/admin/src/pages/X.tsx#load': '已换成 hook' }).length, 1);
  assert.equal(staleExempt({ 'web/admin/src/pages/X.tsx': IMP + src }, { 'web/admin/src/pages/X.tsx#load': '还没换' }).length, 0);
});
