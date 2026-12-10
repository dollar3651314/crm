import { useCallback, useState } from 'react';

/**
 * 后端 Paging.Page：一页的行、筛选后的总数、下一页的游标（没有下一页是 null）、统计卡。
 * 游标翻页（PR #18 测试审查 🟡2）：下一页把 next 原样带到 after；只能一页一页往后翻，往回翻用记住的游标。
 */
export interface Page<T, S> {
  items: T[];
  total: number;
  size: number;
  next: string | null;
  stats: S;
}

/**
 * 记住每一页的游标：cursors[k] 是取第 k + 1 页要带的 after（第 1 页是 null）。取回一页后 loaded(page, next) 记下下一页的游标；
 * 筛选、排序、每页条数变了 reset() 回第 1 页。
 */
export function useCursorPages() {
  const [cursors, setCursors] = useState<(string | null)[]>([null]);
  const [page, setPage] = useState(1);
  const after = cursors[page - 1] ?? null;
  const hasNext = cursors[page] != null;
  const reset = useCallback(() => {
    setCursors([null]);
    setPage(1);
  }, []);
  const loaded = useCallback((p: number, next: string | null) => {
    setCursors((c) => {
      const n = c.slice(0, p);
      n[p] = next;
      return n;
    });
  }, []);
  return {
    page,
    after,
    hasNext,
    reset,
    loaded,
    next: () => hasNext && setPage((p) => p + 1),
    prev: () => setPage((p) => Math.max(1, p - 1)),
  };
}
