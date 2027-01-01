/**
 * 只认最后一次请求（crm-latest-request#1；问题索引《返佣与IB》"列表回应不分先后，旧的盖掉新的"第 2 次，C165 ③ 升做法 + 机器检查
 * scripts/check-latest-request.mjs）。后台、门户共用，不依赖 React；两边各有一个 useLatestRequest 包一层（卸载时作废）。
 *
 * 用法（列表页按筛选加载）：
 *   const latest = useLatestRequest();
 *   const load = useCallback(async () => {
 *     const live = latest.begin();            // 新的一次：之前发出、还没回来的全部作废
 *     setLoading(true);
 *     try { const p = await api(...); if (!live()) return; setRows(p.items); }
 *     catch (e) { if (!live()) return; setError(e); }
 *     finally { if (live()) setLoading(false); }
 *   }, [filter]);
 *   // "加载更多"接在当前结果后面：latest.join()——不作废当前这一轮，但这一轮之后有新的 begin() 就作废
 *   // 不发请求就清空（例如时间段超过 12 个月）：也先 begin()，让在途的旧回应回来时不再写
 *
 * 作废的请求照样会回来，只是 live() 返回 false，调用方不再写状态（成功、出错、loading 都一样）；卸载后一律 false。
 */
export class LatestRequest {
  private gen = 0;
  private alive = true;

  /** 开始新的一次：之前所有票作废；返回这次的票（还是最新、页面没卸载时为 true） */
  begin(): () => boolean {
    const mine = ++this.gen;
    return () => this.alive && mine === this.gen;
  }

  /** 接在当前这一轮后面（翻页）：不作废当前这一轮；之后有新的 begin() 就作废 */
  join(): () => boolean {
    const mine = this.gen;
    return () => this.alive && mine === this.gen;
  }

  /** 页面卸载：所有票作废 */
  dispose(): void {
    this.alive = false;
    this.gen++;
  }

  /** 重新挂载（React 严格模式开发期会先卸一次再挂）：之前的票仍作废，之后 begin() 的正常 */
  revive(): void {
    this.alive = true;
  }
}
