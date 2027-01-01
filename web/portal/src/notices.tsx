import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react';
import { useLocation } from 'react-router-dom';
import { api } from './api';
import { useSession } from './session';
import { useLatestRequest } from './useLatestRequest';

/** GET /api/portal/notices 的一条（PortalNoticeController：不回 id、事件码，C162） */
export interface Notice {
  titleZh: string;
  titleEn: string;
  bodyZh: string;
  bodyEn: string;
  createdAt: string;
  unread: boolean;
}

interface Unread {
  /** 未读条数；没登录或还没读到是 0 */
  count: number;
  /** 重新问一次未读数（消息页标已读之后调） */
  refresh: () => void;
  /** 直接用接口回来的数（消息页列表、标已读都带着未读数，不用再问） */
  set: (n: number) => void;
}

const Ctx = createContext<Unread>({ count: 0, refresh: () => {}, set: () => {} });

/**
 * 未读消息数（crm-proto-gap#1 第 2 项，说明书 32 TZ-1"未读有红点"）：登录后、每次换页问一次 {@code /api/portal/notices/unread}，
 * 给顶栏铃铛、手机底部"消息"、首页"去看消息"用。失败就当没有（不打断页面）。
 */
export function UnreadProvider({ children }: { children: ReactNode }) {
  const { state } = useSession();
  const loc = useLocation();
  const [count, setCount] = useState(0);
  const signedIn = state.kind === 'in';
  // crm-latest-request#2：刷新连着发时（操作后刷新、轮询）只认最后一次
  const latest = useLatestRequest();
  const refresh = useCallback(() => {
    const live = latest.begin();
    api<{ unread: number }>('/api/portal/notices/unread')
      .then((r) => { if (live()) setCount(Number(r.unread) || 0); })
      .catch(() => {});
  }, [latest]);
  useEffect(() => {
    if (signedIn) refresh();
    else setCount(0);
  }, [signedIn, loc.pathname, refresh]);
  return <Ctx.Provider value={{ count, refresh, set: setCount }}>{children}</Ctx.Provider>;
}

export function useUnread(): Unread {
  return useContext(Ctx);
}
