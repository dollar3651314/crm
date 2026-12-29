import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { Button, Result, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { api, ApiError, errorText, PERM_CHANGED_EVENT, UNAUTHORIZED_EVENT } from '../api';
import { MeContext, PermNoticeContext, type Me } from './me';
import { PrefsBar } from '../components/Prefs';

/**
 * 登录门禁：进后台任何一页先问 /api/admin/me；没登录、会话过期（12 小时）、空闲 30 分钟 → 带着原页地址去登录页，登录后回原页（AC-14-56、62）。
 * 每次换页都再问一次（会话在服务器上，到点就失效）；页面里别的接口回 401 也一样去登录页。
 * 白名单外（403 IP_DENIED，带 ip）、取不到真实 IP（503 CLIENT_IP_UNKNOWN）：显示后端说的原因，不显示"连不上服务器"、不给重试（PR #8 产品 🔴1）；
 * 这一页也能切语言、主题（PR #8 产品复审 🟡1）。
 * 权限变了（任何接口回 X-Perm-Changed 或 403 PERM_CHANGED，R-14-08）：马上重新拉 /me（菜单、按钮跟着变），外壳顶部提示"权限已变更"。
 */
/** 不是"连不上"，而是服务器明确拒绝：显示原因 */
const DENIED = new Set(['IP_DENIED', 'CLIENT_IP_UNKNOWN']);

export function RequireAuth({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const { pathname, search } = useLocation();
  const navigate = useNavigate();
  const [me, setMe] = useState<Me | null>(null);
  const [down, setDown] = useState(false);
  const [denied, setDenied] = useState<ApiError | null>(null);
  const [permChanged, setPermChanged] = useState(false);
  const [reload, setReload] = useState(0);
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
        if (e instanceof ApiError && e.status === 401) {
          if (!e.afterSignOut) toLogin(e.code); // 退出途中的 /me 回 401：退出自己会去登录页，不当成过期（crm-portal-logout-race#1）
        }
        else if (e instanceof ApiError && DENIED.has(e.code)) setDenied(e);
        else setDown(true);
      });
    return () => {
      alive = false;
    };
  }, [toLogin, reload]);
  useEffect(() => {
    const on = () => {
      setPermChanged(true);
      setReload((n) => n + 1);
    };
    window.addEventListener(PERM_CHANGED_EVENT, on);
    return () => window.removeEventListener(PERM_CHANGED_EVENT, on);
  }, []);
  useEffect(() => {
    const on = (e: Event) => toLogin((e as CustomEvent<string>).detail);
    window.addEventListener(UNAUTHORIZED_EVENT, on);
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, on);
  }, [toLogin]);
  if (denied && !me)
    return (
      <div className="login-wrap">
        <PrefsBar />
        <Result status="error" title={errorText(t, denied)} />
      </div>
    );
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
  return (
    <MeContext.Provider value={me}>
      <PermNoticeContext.Provider value={{ changed: permChanged, dismiss: () => setPermChanged(false) }}>{children}</PermNoticeContext.Provider>
    </MeContext.Provider>
  );
}
