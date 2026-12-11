import { useEffect, useState } from 'react';

/**
 * 列表记住筛选、排序、每页条数（说明书 35 的 LB-6、AC-35-05；Amos 12-10 定 Q8：只在这一次浏览器会话里记）：存 sessionStorage，
 * 关掉标签页就没了；退出登录时 {@link clearListState} 清掉（重新登录恢复默认）。读写都可能失败（隐私模式、存储被禁），失败就当没记。
 * 不存"常用筛选"（LB-6 不许）。
 */
const PREFIX = 'crm.list.';

export function useListState<T extends object>(key: string, defaults: T, override?: Partial<T>): [T, (patch: Partial<T>) => void] {
  const [v, setV] = useState<T>(() => {
    // 从别的页带着筛选跳过来（例如通知模板的"查看修改记录"）：用带来的筛选，不用记住的
    if (override) return { ...defaults, ...override };
    try {
      const raw = sessionStorage.getItem(PREFIX + key);
      if (raw) return { ...defaults, ...(JSON.parse(raw) as Partial<T>) };
    } catch {
      /* 读不到就用默认 */
    }
    return defaults;
  });
  useEffect(() => {
    try {
      sessionStorage.setItem(PREFIX + key, JSON.stringify(v));
    } catch {
      /* 存不了也照常用 */
    }
  }, [key, v]);
  return [v, (patch) => setV((old) => ({ ...old, ...patch }))];
}

/** 退出登录（或回到登录页）时清掉所有列表记住的东西 */
export function clearListState() {
  try {
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const k = sessionStorage.key(i);
      if (k?.startsWith(PREFIX)) sessionStorage.removeItem(k);
    }
  } catch {
    /* 没有存储就不用清 */
  }
}
