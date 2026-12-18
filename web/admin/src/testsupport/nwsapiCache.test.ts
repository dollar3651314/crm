import { nwsapiInstances, unboundNwsapiCaches } from './nwsapiCache';

// PR #27 第 4 轮：测试提速靠的是 jsdom 选择器缓存不设上限（setupTests 里换掉）。这里核对换掉了、而且确实不再丢缓存；
// 反例：没换的文档缓存停在 1000 条（说明这条检查不是空转，也说明原来为什么慢）。

/** vitest 的 jsdom 环境把当前的 JSDOM 实例放在全局 jsdom 上；用它的构造函数另建一个没换过缓存的文档（不另装 @types/jsdom） */
type JsdomCtor = new (html: string) => { window: Window };
const newDocument = () => new ((globalThis as unknown as { jsdom: { constructor: JsdomCtor } }).jsdom.constructor)('<!doctype html><html><head></head><body></body></html>').window.document;

/** 往文档里放 n 条不同选择器的规则，再做一次 getComputedStyle 和 n 次 matches，返回两个实例 matchResolvers 的条数 */
function fill(doc: Document, n: number) {
  const style = doc.createElement('style');
  style.textContent = Array.from({ length: n }, (_, i) => `.r${i}{color:red}`).join('\n');
  doc.head.appendChild(style);
  doc.defaultView!.getComputedStyle(doc.body);
  for (let i = 0; i < n; i++) doc.body.matches(`.m${i}`);
  const inst = nwsapiInstances(doc);
  const out = { dontThrow: inst._nwsapiDontThrow!.matchResolvers.size(), plain: inst._nwsapi!.matchResolvers.size() };
  style.remove();
  return out;
}

test('setupTests 已把本测试文档的 nwsapi 缓存换成不设上限：1200 条不同的选择器都留在缓存里', () => {
  const r = fill(document, 1200);
  expect(r.dontThrow).toBeGreaterThanOrEqual(1200);
  expect(r.plain).toBeGreaterThanOrEqual(1200);
});

test('反例：没换的 jsdom 文档缓存停在 1000 条（nwsapi 2.2.28 的上限）；换了之后不再停在 1000', () => {
  const plain = newDocument();
  const r = fill(plain, 1200);
  expect(r.dontThrow).toBe(1000);
  expect(r.plain).toBe(1000);
  const patched = newDocument();
  expect(unboundNwsapiCaches(patched)).toBe(8);
  expect(fill(patched, 1200).dontThrow).toBeGreaterThanOrEqual(1200);
});
