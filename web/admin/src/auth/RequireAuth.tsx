import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { Button, Result, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, ApiError, UNAUTHORIZED_EVENT } from '../api';
import { MeContext, type Me } from './me';

/**
 * 登录门禁：进后台任何一页先问 /api/admin/me；没登录、会话过期（12 小时）、空闲 30 分钟 → 带着原页地址去登录页，登录后回原页（AC-14-56、62）。
 * 每次换页都再问一次（会话在服务器上，到点就失效）；页面里别的接口回 401 也一样去登录页。
 */
export function RequireAuth({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const { pathname, search } = useLocation();
  const navigate = useNavigate();
  const [me, setMe] = useState<Me | null>(null);
  const [down, setDown] = useState(false);
  const toLogin = useCallback(
    (reason?: string) => {
      const q = new URLSearchParams({ back: pathname + search });
      if (reason) q.set('reason', reason);
      navigate(`/login?${q}`, { replace: true });
    },
    [navigate, pathname, search],
  );
  useEffect(() => {
    let alive = true;
    api<Me>('/api/admin/me')
      .then((m) => {
        if (!alive) return;
        setDown(false);
        setMe(m);
      })
      .catch((e: unknown) => {
        if (!alive) return;
        if (e instanceof ApiError && e.status === 401) toLogin(e.code);
        else setDown(true);
      });
    return () => {
      alive = false;
    };
  }, [toLogin]);
  useEffect(() => {
    const on = (e: Event) => toLogin((e as CustomEvent<string>).detail);
    window.addEventListener(UNAUTHORIZED_EVENT, on);
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, on);
  }, [toLogin]);
  if (down && !me)
    return (
      <Result
        status="warning"
        title={t('auth.unreachable')}
        extra={
          <Button type="primary" onClick={() => window.location.reload()}>
            {t('auth.retry')}
          </Button>
        }
      />
    );
  if (!me) return <Spin style={{ display: 'block', margin: '20vh auto' }} aria-label={t('auth.checking')} />;
  return <MeContext.Provider value={me}>{children}</MeContext.Provider>;
}
