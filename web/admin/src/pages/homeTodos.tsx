import { createContext, useCallback, useContext, useEffect, useState } from 'react';
import { api } from '../api';
import { APPROVALS_CHANGED_EVENT } from './ApprovalPage';

/**
 * 首页待办的取数（第 1 批 D4-b，任务书"角标和待办一起刷新"）：外壳（菜单"首页待办"的角标）和首页共用同一份数据，
 * 由 AppLayout 取一次、经 Context 给首页，两边显示的数永远是同一次请求的结果。
 *
 * 什么时候重取（都是同一次请求，角标和列表一起变）：
 *   - 打开首页（HomePage 挂上时发 HOME_REFRESH_EVENT）；
 *   - 审批操作之后（APPROVALS_CHANGED_EVENT，审批中心已有）、提醒邮箱改了之后（ALERTS_CHANGED_EVENT）；
 *   - 每分钟一次（HOME_REFRESH_EVENT，菜单"审批中心"的角标也听这个事件，同一时刻一起重取）。
 * 取不到（没登录、连不上）时保留上一次的数，页面显示"取不到"和重试；没取到过时角标不显示。
 */

/** 后端 /api/admin/home/todos 的一条（时间是服务器时间到秒，overdue 由服务器判） */
export interface Todo {
  source: string;
  titleZh: string;
  titleEn: string;
  dueAt: string | null;
  overdue: boolean;
  link: string;
  actionZh?: string | null;
  actionEn?: string | null;
}

export interface Todos {
  items: Todo[];
  /** 服务器现在（服务器时间），算"还剩几小时"用，不用本机时钟 */
  now: string;
}

export interface TodoState {
  data: Todos | null;
  error: unknown;
  reload: () => void;
}

/** 首页、角标一起重取（打开首页时、每分钟） */
export const HOME_REFRESH_EVENT = 'crm:home-refresh';
/** 提醒邮箱改了（添加、删除）：首页"提醒邮箱有 N 类没填"要跟着变 */
export const ALERTS_CHANGED_EVENT = 'crm:alerts-changed';
export const refreshHome = () => window.dispatchEvent(new CustomEvent(HOME_REFRESH_EVENT));
export const HOME_REFRESH_MS = 60_000;

const TodoContext = createContext<TodoState | null>(null);
export const TodoProvider = TodoContext.Provider;

/** 外壳用：取待办、听三个事件；ticker = true 的那一份每分钟发一次 HOME_REFRESH_EVENT（只有外壳开，别处不重复计时） */
export function useTodoLoader(enabled: boolean, ticker = false): TodoState {
  const [data, setData] = useState<Todos | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [tick, setTick] = useState(0);
  const reload = useCallback(() => setTick((n) => n + 1), []);
  useEffect(() => {
    if (!enabled) return;
    let live = true;
    api<Todos>('/api/admin/home/todos')
      .then((d) => {
        if (!live) return;
        // 回应不像待办（没有 items 数组）当取不到，不把页面弄崩
        if (!d || !Array.isArray(d.items)) throw new Error('待办的回应格式不对');
        setData(d);
        setError(null);
      })
      .catch((e: unknown) => live && setError(e));
    return () => {
      live = false;
    };
  }, [enabled, tick]);
  useEffect(() => {
    if (!enabled) return;
    const evs = [HOME_REFRESH_EVENT, APPROVALS_CHANGED_EVENT, ALERTS_CHANGED_EVENT];
    evs.forEach((e) => window.addEventListener(e, reload));
    const timer = ticker ? setInterval(refreshHome, HOME_REFRESH_MS) : undefined;
    return () => {
      evs.forEach((e) => window.removeEventListener(e, reload));
      if (timer) clearInterval(timer);
    };
  }, [enabled, ticker, reload]);
  return { data, error, reload };
}

/** 首页用：外壳给的那一份；不在外壳里（单独渲染）时自己取 */
export function useTodos(): TodoState {
  const shared = useContext(TodoContext);
  const own = useTodoLoader(shared === null);
  return shared ?? own;
}

/** 服务器时间串 "yyyy-MM-dd HH:mm:ss" → 毫秒（两个都按同一个时区读，只拿来相减） */
function ms(s: string): number {
  return Date.parse(s.replace(' ', 'T') + 'Z');
}

/** 离截止还有多少小时（负数 = 已超时）；没有截止或读不出来是 null */
export function hoursLeft(dueAt: string | null, now: string): number | null {
  if (!dueAt) return null;
  const d = ms(dueAt);
  const n = ms(now);
  if (Number.isNaN(d) || Number.isNaN(n)) return null;
  return (d - n) / 3_600_000;
}

/** 去处理的链接只认站内路径（后端给的；不是 / 开头或是 // 开头的不当链接用） */
export function safeLink(link: string | null | undefined): string | null {
  return link && link.startsWith('/') && !link.startsWith('//') ? link : null;
}
