// 外部门户：外壳（顶栏：经纪商品牌、导航、服务器时区标记、语言切换）+ 路由（第 2 批 F1）。客户看到的是经纪商品牌（names.portalBrand），
// 不显示内部叫法"外部门户"（PR #6 产品 🟡4）。名字只在 web/names.json 写一次。
import { useEffect, type ReactNode } from 'react';
import { Button, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { BrowserRouter, Link, Navigate, NavLink, Route, Routes, useLocation } from 'react-router-dom';
import names from '../../names.json';
import { UNAUTHORIZED_EVENT, api } from './api';
import { setLanguage } from './i18n';
import { ServerTimeTag } from './ServerTimeTag';
import { SessionProvider, useSession } from './session';
import { RegisterDone, RegisterPage } from './pages/RegisterPage';
import { PromoLanding } from './pages/PromoLanding';
import { LoginPage } from './pages/LoginPage';
import { ForgotPage } from './pages/ForgotPage';
import { HomePage } from './pages/HomePage';
import { MePage } from './pages/MePage';
import { KycPage } from './pages/KycPage';
import { AccountsPage } from './pages/AccountsPage';
import { LoadError } from './pages/common';

function Shell({ children }: { children: ReactNode }) {
  const { t, i18n } = useTranslation();
  const { state } = useSession();
  const zh = i18n.language.startsWith('zh');
  const signedIn = state.kind === 'in';
  const switchLang = () => {
    const next = zh ? 'en' : 'zh-CN';
    setLanguage(next);
    // 登录了就记进账号（G6：以后发信按它）；失败不影响界面
    if (signedIn) api('/api/portal/auth/lang', { lang: next === 'en' ? 'en' : 'zh' }).catch(() => {});
  };
  return (
    <>
      <header className="ptop">
        <Link to="/" className="brand">
          <span className="lg">LOGO</span>
          <span className="brand-name">{names.portalBrand}</span>
        </Link>
        {signedIn && (
          <nav className="pnav" aria-label={t('nav.label')}>
            <NavLink to="/" end>
              {t('nav.home')}
            </NavLink>
            <NavLink to="/kyc">{t('nav.kyc')}</NavLink>
            <NavLink to="/accounts">{t('nav.accounts')}</NavLink>
            <NavLink to="/me">{t('nav.me')}</NavLink>
          </nav>
        )}
        <ServerTimeTag />
        <Button size="small" aria-label={t('shell.switchToLabel')} onClick={switchLang}>
          {t('shell.switchTo')}
        </Button>
      </header>
      <main className="pmain">{children}</main>
    </>
  );
}

/** 要登录的页面：没登录带着原页去登录页（回来时只认站内相对路径，见 lib/safeNext） */
function Guard({ children }: { children: ReactNode }) {
  const { state, refresh } = useSession();
  const loc = useLocation();
  if (state.kind === 'loading') return <Spin className="page-spin" />;
  if (state.kind === 'error') return <LoadError error={state.error} onRetry={refresh} />;
  if (state.kind === 'anon') {
    // 主动退出回登录页不带原页；会话过期带原页并提示"登录已过期"；本来就没登录只带原页
    if (state.why === 'logout') return <Navigate to="/login" replace />;
    const next = `next=${encodeURIComponent(loc.pathname + loc.search)}`;
    return <Navigate to={state.why === 'expired' ? `/login?expired=1&${next}` : `/login?${next}`} replace />;
  }
  return <>{children}</>;
}

/** 只给没登录的人看的页面（注册、登录、找回）：已登录打开就去首页（方案 3.1"已登录打开"） */
function AnonOnly({ children }: { children: ReactNode }) {
  const { state } = useSession();
  if (state.kind === 'loading') return <Spin className="page-spin" />;
  if (state.kind === 'in' && !state.fresh) return <Navigate to="/" replace />;
  return <>{children}</>;
}

/** 已登录页面里接口回 401（会话过期）：清掉登录状态，由守卫带着原页去登录页并提示"登录已过期" */
function ExpiredWatcher() {
  const { signedOut } = useSession();
  useEffect(() => {
    const on = () => signedOut('expired');
    window.addEventListener(UNAUTHORIZED_EVENT, on);
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, on);
  }, [signedOut]);
  return null;
}

export function AppRoutes() {
  return (
    <SessionProvider>
      <ExpiredWatcher />
      <Shell>
        <Routes>
          <Route path="/r/:code" element={<PromoLanding />} />
          <Route
            path="/register"
            element={
              <AnonOnly>
                <RegisterPage />
              </AnonOnly>
            }
          />
          <Route
            path="/welcome"
            element={
              <Guard>
                <RegisterDone />
              </Guard>
            }
          />
          <Route
            path="/login"
            element={
              <AnonOnly>
                <LoginPage />
              </AnonOnly>
            }
          />
          <Route
            path="/forgot"
            element={
              <AnonOnly>
                <ForgotPage />
              </AnonOnly>
            }
          />
          <Route
            path="/"
            element={
              <Guard>
                <HomePage />
              </Guard>
            }
          />
          <Route
            path="/me"
            element={
              <Guard>
                <MePage />
              </Guard>
            }
          />
          <Route
            path="/kyc"
            element={
              <Guard>
                <KycPage />
              </Guard>
            }
          />
          <Route
            path="/accounts"
            element={
              <Guard>
                <AccountsPage />
              </Guard>
            }
          />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </Shell>
    </SessionProvider>
  );
}

export function App() {
  return (
    <BrowserRouter>
      <AppRoutes />
    </BrowserRouter>
  );
}
