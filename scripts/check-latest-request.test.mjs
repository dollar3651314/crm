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

// crm-latest-request#2（审查 #44 🟡3）：9 个样例里原来只抓到基准，漏 8 种——下面每种一条必拦
const EFF = "import { useCallback, useEffect, useState } from 'react';\nimport { useLatestRequest } from '../useLatestRequest';\n";
const m = (src, imp = EFF) => fileProblems(imp + src, 'web/admin/src/pages/X.tsx', {});

test('必拦 ①：async useCallback 里用 .then 链写状态（没有 await）', () => {
  assert.equal(m('function P() { const load = useCallback(async () => { api("/x?q=" + q).then((p) => { setRows(p); }); }, [q]); }').length, 1);
});
test('必拦 ②：不带 async 的 useCallback(() => api().then(setX))', () => {
  assert.equal(m('function P() { const load = useCallback(() => { api("/x?q=" + q).then(setRows).catch((e) => setError(e)); }, [q]); }').length, 1);
});
test('必拦 ③：普通 const load = async（不用 useCallback，在 useEffect 里调）', () => {
  assert.equal(m('function P() { const load = async () => { const p = await api("/x?q=" + q); setRows(p); }; useEffect(() => { void load(); }, [q]); }').length, 1);
});
test('必拦 ④：useEffect 里 async IIFE', () => {
  assert.equal(m('function P() { useEffect(() => { (async () => { const p = await api("/x?q=" + q); setRows(p); })(); }, [q]); }').length, 1);
});
test('必拦 ⑤：React.useCallback（默认导入 / 命名空间导入）', () => {
  assert.equal(m('function P() { const load = React.useCallback(() => { api("/x").then(setRows); }, [q]); }', "import React from 'react';\n").length, 1);
  assert.equal(m('function P() { const load = R.useCallback(async () => { const p = await api("/x"); setRows(p); }, [q]); }', "import * as R from 'react';\n").length, 1);
});
test('必拦 ⑥：setter 改名（不叫 setXxx，认 useState 解构出来的第二个名字）', () => {
  assert.equal(m('function P() { const [rows, putRows] = useState([]); const load = useCallback(async () => { const p = await api("/x"); putRows(p); }, [q]); }').length, 1);
  assert.equal(m('function P() { const [rows, putRows] = useState([]); const load = useCallback(() => { api("/x").then(putRows); }, [q]); }').length, 1);
});
test('必拦 ⑦：调了 begin 但不核 live()', () => {
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async () => { const live = latest.begin(); const p = await api("/x"); setRows(p); }, [q, latest]); }').length, 1);
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(() => { latest.begin(); api("/x").then((p) => setRows(p)); }, [q, latest]); }').length, 1);
  // 核了一处、漏了另一处（catch 里）
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(() => { const live = latest.begin(); api("/x").then((p) => { if (!live()) return; setRows(p); }).catch((e) => setError(e)); }, [q, latest]); }').length, 1);
  // 核在 await 之前，之后又 await 再写
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async () => { const live = latest.begin(); const a = await api("/a"); if (!live()) return; setA(a); const b = await api("/b"); setB(b); }, [q, latest]); }').length, 1);
  // setter 直接当 .then 参数：没法核
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(() => { const live = latest.begin(); api("/x").then(setRows); }, [q, latest]); }').length, 1);
});
test('必拦 ⑧：begin / join 只写在走不到的分支（不在函数体顶层）或写在请求之后', () => {
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async () => { if (false) { const live = latest.begin(); } const p = await api("/x"); setRows(p); }, [q, latest]); }').length, 1);
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async (a) => { if (a) latest.join(); const p = await api("/x"); setRows(p); }, [q, latest]); }').length, 1);
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async () => { const p = await api("/x"); const live = latest.begin(); if (!live()) return; setRows(p); }, [q, latest]); }').length, 1);
});

test('正例（新规则不误报）：.then 里先核 live()、if (live())、live() &&、|| 别的条件；useEffect 清理时作废；依赖为空 / 只有 t 的 useEffect 不查', () => {
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(() => { const live = latest.begin(); api("/x").then((p) => { if (!live()) return; setRows(p); }).catch((e) => { if (live()) setError(e); }).finally(() => live() && setLoading(false)); }, [q, latest]); }').length, 0);
  assert.equal(m('function P() { const latest = useLatestRequest(); const load = useCallback(async (after) => { const live = after ? latest.join() : latest.begin(); try { const p = await api("/x"); if (!live() || !p) return; setRows(p); } finally { if (live()) setLoading(false); } }, [q, latest]); }').length, 0);
  assert.equal(m('function P() { useEffect(() => { let live = true; api("/x/" + id).then((v) => { if (live) setD(v); }).catch((e) => { if (live) setError(e); }); return () => { live = false; }; }, [id]); }').length, 0);
  assert.equal(m('function P() { useEffect(() => { api("/x").then(setD); }, []); }').length, 0);
  assert.equal(m('function P() { useEffect(() => { api("/x").then(setD); }, [t]); }').length, 0);
  // 清理时作废的变量要在返回的清理函数里被赋值，光声明不算
  assert.equal(m('function P() { useEffect(() => { let live = true; api("/x/" + id).then((v) => { if (live) setD(v); }); }, [id]); }').length, 1);
});

test('useEffect 的豁免键用里面第一个接口地址（${…} 写成 *）', () => {
  const src = 'function P() { useEffect(() => { api(`/api/admin/x/${id}/y`).then(setD); }, [id]); }';
  assert.equal(m(src)[0].key, 'web/admin/src/pages/X.tsx#effect(/api/admin/x/*/y)');
  assert.equal(fileProblems(EFF + src, 'web/admin/src/pages/X.tsx', { 'web/admin/src/pages/X.tsx#effect(/api/admin/x/*/y)': '理由写在这里' }).length, 0);
});
