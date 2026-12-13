/**
 * 测试环境提速（PR #27 第 4 轮）：jsdom 的选择器引擎 nwsapi 2.2.28 把编译好的选择器放在上限 1000 条的 LRU 缓存里。
 * antd 的样式表加起来 1200 多条规则，getComputedStyle 每次按同样的顺序把所有规则过一遍：
 * 缓存刚好被挤空，每条规则每次都重新编译，一次 getComputedStyle 要 20～40 毫秒。
 * *ByRole 查询要逐个元素判断可见性（getComputedStyle），一次查询就要 0.5～1 秒，长用例贴着 20 秒上限。
 *
 * 这里把 jsdom 两个 nwsapi 实例的 4 个缓存换成不设上限的 Map。缓存里主要放"选择器文字 → 编译好的匹配函数"；
 * selectResolvers 会留着上一次的结果（.results），但不复用——nwsapi 每次查询都按当前文档重新算，所以匹配结果和原来完全一样，只是不再重复编译（D4-3，PR #27 复审 🟢4）。一个测试文件一个 jsdom 文档，缓存跟着文档走。
 * 返回换掉了几个缓存（正常是 8 个）；setupTests 不是 8 就报错，jsdom 或 nwsapi 升级改了内部结构时马上知道。
 */
type Cache = { get(k: string): unknown; has(k: string): boolean; set(k: string, v: unknown): unknown; clear(): void; size(): number };

const CACHE_NAMES = ['matchLambdas', 'selectLambdas', 'matchResolvers', 'selectResolvers'] as const;
const INSTANCES = ['_nwsapiDontThrow', '_nwsapi'] as const;

function unbounded(): Cache {
  const m = new Map<string, unknown>();
  return {
    get: (k) => m.get(k),
    has: (k) => m.has(k),
    set: (k, v) => {
      m.set(k, v);
      return v;
    },
    clear: () => m.clear(),
    size: () => m.size,
  };
}

/** jsdom 文档内部对象上的 nwsapi 实例（getComputedStyle 用 _nwsapiDontThrow，querySelector / matches 用 _nwsapi） */
export function nwsapiInstances(doc: Document): Record<string, Record<string, Cache> | undefined> {
  const implSymbol = Object.getOwnPropertySymbols(doc).find((s) => s.description === 'impl');
  const impl = (implSymbol ? (doc as unknown as Record<symbol, Record<string, unknown>>)[implSymbol] : undefined) ?? {};
  return Object.fromEntries(INSTANCES.map((k) => [k, impl[k] as Record<string, Cache> | undefined]));
}

export function unboundNwsapiCaches(doc: Document): number {
  // 两个实例都是第一次用到时才建：先各用一次
  doc.defaultView?.getComputedStyle(doc.documentElement);
  doc.querySelector('html');
  let n = 0;
  for (const nw of Object.values(nwsapiInstances(doc))) {
    for (const name of CACHE_NAMES) {
      const c = nw?.[name];
      if (c && typeof c.get === 'function') {
        // nwsapi 内部拿的是同一个对象，换掉它的方法就生效
        Object.assign(c, unbounded());
        n++;
      }
    }
  }
  return n;
}
