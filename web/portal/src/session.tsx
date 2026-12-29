import { createContext, useCallback, useContext, useEffect, useState, type ReactNode } from 'react';
import { ApiError, api } from './api';

/** GET /api/portal/auth/me 的回应（PortalAuthController.me） */
export interface Me {
  customerNo: string;
  email: string;
  country: string;
  status: string;
  kycLocked: boolean;
  mainBalance: number | string;
  name: string | null;
  referrer: string | null;
  accountManager: { name: string; email: string } | null;
  lang: string | null;
  /** 是不是 IB（第 5 批 B5-6：只给 IB 显示"邀请下级 IB"） */
  isIb?: boolean;
}

/** 退出原因：主动退出、会话过期、改了登录密码（服务器已撤销全部会话，crm-proto-gap#1） */
export type SignOutWhy = 'logout' | 'expired' | 'passwordChanged';

export type SessionState = { kind: 'loading' } | { kind: 'anon'; why?: SignOutWhy } | { kind: 'error'; error: unknown } | { kind: 'in'; me: Me; fresh?: boolean };

interface Session {
  state: SessionState;
  /** 重新读 /me。登录、注册页传 signin：刚登录的那一刻"只给没登录的人看"的页面不自动跳首页，由页面自己换页 */
  refresh: (why?: 'signin') => Promise<void>;
  /** 退出（logout）或会话过期（expired）：守卫据此决定去登录页时带不带原页、提不提示过期 */
  signedOut: (why: SignOutWhy) => void;
}

const Ctx = createContext<Session>({ state: { kind: 'loading' }, refresh: async () => {}, signedOut: () => {} });

/** 登录状态：打开时问一次 /me（401 = 没登录）；登录、注册、退出后调 refresh / signedOut */
export function SessionProvider({ children }: { children: ReactNode }) {
  const [state, setState] = useState<SessionState>({ kind: 'loading' });
  const refresh = useCallback(async (why?: 'signin') => {
    try {
      setState({ kind: 'in', me: await api<Me>('/api/portal/auth/me'), fresh: why === 'signin' });
    } catch (e) {
      setState(e instanceof ApiError && e.status === 401 ? { kind: 'anon' } : { kind: 'error', error: e });
    }
  }, []);
  useEffect(() => {
    void refresh();
  }, [refresh]);
  const signedOut = useCallback((why: SignOutWhy) => setState({ kind: 'anon', why }), []);
  return <Ctx.Provider value={{ state, refresh, signedOut }}>{children}</Ctx.Provider>;
}

export function useSession(): Session {
  return useContext(Ctx);
}
