// 外部门户：外壳（顶栏：经纪商品牌、导航、服务器时区标记、语言切换）+ 路由（第 2 批 F1）。客户看到的是经纪商品牌（names.portalBrand，英文界面 portalBrandEn），
// 不显示内部叫法"外部门户"（PR #6 产品 🟡4）。名字只在 web/names.json 写一次。
import { useEffect, useRef, type ReactNode } from 'react';
import { Button, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { BrowserRouter, Link, Navigate, NavLink, Route, Routes, useLocation, useNavigate } from 'react-router-dom';
import { portalName } from './config/names';
import { UNAUTHORIZED_EVENT, api } from './api';
import { setLanguage } from './i18n';
import { ServerTimeTag } from './ServerTimeTag';
import { SessionProvider, useSession } from './session';
import { UnreadProvider, useUnread } from './notices';
import { RegisterDone, RegisterPage } from './pages/RegisterPage';
import { PromoLanding } from './pages/PromoLanding';
import { LoginPage } from './pages/LoginPage';
import { ForgotPage } from './pages/ForgotPage';
import { HomePage } from './pages/HomePage';
import { MePage } from './pages/MePage';
import { KycPage } from './pages/KycPage';
import { AccountsPage } from './pages/AccountsPage';
import { DepositPage } from './pages/DepositPage';
import { TransferPage } from './pages/TransferPage';
import { WithdrawPage } from './pages/WithdrawPage';
import { CommissionPage } from './pages/CommissionPage';
import { InvitePage } from './pages/InvitePage';
import { IbClientsPage } from './pages/IbClientsPage';
import { IbRatesPage } from './pages/IbRatesPage';
import { IbHubPage, IB_PATHS } from './pages/IbHubPage';
import { MoneyPage } from './pages/MoneyPage';
import { RecordsPage } from './pages/RecordsPage';
import { MessagesPage } from './pages/MessagesPage';
import { LoadError } from './pages/common';
import { useTopBarHeight } from './components/PageHead';

/** 底部标签栏的图标：照原型 外部门户.html 的 ICONS（home / shieldok / server / user），线条图标、跟文字同色 */
const TAB_ICONS: Record<string, ReactNode> = {
  home: (
    <>
      <path d="M3 10.5 12 3l9 7.5" />
      <path d="M5 9.5V21h14V9.5" />
      <path d="M10 21v-6h4v6" />
    </>
  ),
  kyc: (
    <>
      <path d="M12 3 4 6v6c0 4.5 3.4 8.2 8 9 4.6-.8 8-4.5 8-9V6z" />
      <path d="m8.5 12 2.5 2.5 4.5-5" />
    </>
  ),
  ib: (
    <path d="m12 3 2.7 5.6 6.1.9-4.4 4.3 1 6.1L12 17l-5.4 2.9 1-6.1-4.4-4.3 6.1-.9z" />
  ),
  messages: (
    <>
      <rect x="3" y="5" width="18" height="14" rx="2" />
      <path d="m3 7 9 6 9-6" />
    </>
  ),
  accounts: (
    <>
      <rect x="3" y="4" width="18" height="7" rx="2" />
      <rect x="3" y="13" width="18" height="7" rx="2" />
      <path d="M7 7.5h.01" />
      <path d="M7 16.5h.01" />
    </>
  ),
  deposit: (
    <>
      <path d="M12 3v11" />
      <path d="m8 10 4 4 4-4" />
      <path d="M5 20h14" />
    </>
  ),
  transfer: (
    <>
      <path d="M4 8h13l-3-3" />
      <path d="M20 16H7l3 3" />
    </>
  ),
  withdraw: (
    <>
      <path d="M12 21V10" />
      <path d="m8 14 4-4 4 4" />
      <path d="M5 4h14" />
    </>
  ),
  money: (
    <>
      <rect x="3" y="6" width="18" height="13" rx="2" />
      <path d="M3 10h18" />
      <path d="M16 15h2" />
    </>
  ),
  me: (
    <>
      <circle cx="12" cy="8" r="4" />
      <path d="M4 21c.9-4.2 4-6.5 8-6.5s7.1 2.3 8 6.5" />
    </>
  ),
};

/** 手机底部"资金"标签在这些页面高亮 */
const MONEY_PATHS = ['/money', '/deposit', '/transfer', '/withdraw', '/records'];

/** 导航项：宽屏在顶栏（.pnav），手机宽度（≤ 760px，照原型）换成固定在底部的标签栏（.tabbar），两处同一份。
 * wideOnly=true 的只在宽屏导航显示（按钮）；topOnly=true 的只在宽屏导航显示（链接，入金）；tabOnly=true 的只在手机底部标签栏显示。
 * crm-funds-list#1 F（原型 外部门户.html 的标签栏"资金"）：手机底部的"入金"换成"资金"（/money：入金、划转、出金、资金记录四个入口），
 * 在这几页时"资金"高亮；宽屏顶栏照旧列入金、划转、出金，并加"资金记录"。（原来给"后续批次"占位的 soon 项已经没有了，占位写法一并删掉） */
const NAV_ITEMS: { to: string; key: string; end?: boolean; wideOnly?: boolean; topOnly?: boolean; tabOnly?: boolean; ibOnly?: boolean; notIbOnly?: boolean }[] = [
  { to: '/', key: 'home', end: true },
  // crm-proto-gap#1 第 2 项：手机底部第 2 项从"认证"换成"消息"（原型标签栏 总览 / 资金 / 账户 / 消息 / 我的）；认证在宽屏顶栏照旧，手机从首页、我的进
  { to: '/kyc', key: 'kyc', topOnly: true },
  { to: '/deposit', key: 'deposit', topOnly: true },
  { to: '/money', key: 'money', tabOnly: true },
  { to: '/accounts', key: 'accounts' },
  { to: '/transfer', key: 'transfer', wideOnly: true },
  { to: '/withdraw', key: 'withdraw', wideOnly: true },
  { to: '/records', key: 'records', wideOnly: true },
  // 第 5 批 B5-3：IB 门户·佣金（不是 IB 的进去看到"你还不是 IB"；要不要只给 IB 显示已列给产品定）
  { to: '/commission', key: 'commission', wideOnly: true },
  // 第 5 批 B5-6：邀请下级 IB，只给 IB 显示（R-07-01：不是 IB 的看不到任何"邀请下级 IB"的文字）
  { to: '/invite', key: 'invite', wideOnly: true, ibOnly: true },
  // 第 5 批 B5-10：IB 门户·名下客户、我每手拿多少，只给 IB 显示
  { to: '/ib/clients', key: 'ibClients', wideOnly: true, ibOnly: true },
  { to: '/ib/rates', key: 'ibRates', wideOnly: true, ibOnly: true },
  // crm-proto-gap#1 第 5 项（原型 tabbar）：手机底部第 4 格 IB 显示"IB"（入口页：佣金、推广链接、名下客户、我每手拿多少），别人显示"消息"；IB 从顶栏铃铛进消息
  { to: '/ib', key: 'ib', tabOnly: true, ibOnly: true },
  { to: '/messages', key: 'messages', tabOnly: true, notIbOnly: true },
  { to: '/me', key: 'me' },
];

/** 顶栏铃铛（原型 ptop 的 bell）：去消息页，未读有红点数字（crm-proto-gap#1 第 2 项） */
function Bell() {
  const { t } = useTranslation();
  const { count } = useUnread();
  const label = count > 0 ? t('msg.bellUnread', { n: count }) : t('msg.title');
  return (
    <Link to="/messages" className="bell" aria-label={label} title={label} data-testid="bell">
      <svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M6 8a6 6 0 1 1 12 0c0 7 3 9 3 9H3s3-2 3-9" />
        <path d="M10.3 21a1.94 1.94 0 0 0 3.4 0" />
      </svg>
      {count > 0 && <span className="bell-badge" data-testid="bell-unread">{count > 99 ? '99+' : count}</span>}
    </Link>
  );
}

function Shell({ children }: { children: ReactNode }) {
  const { t, i18n } = useTranslation();
  const { state } = useSession();
  const loc = useLocation();
  const navigate = useNavigate();
  const zh = i18n.language.startsWith('zh');
  const signedIn = state.kind === 'in';
  const isIb = state.kind === 'in' && state.me.isIb === true;
  const navItems = NAV_ITEMS.filter((n) => (!n.ibOnly || isIb) && (!n.notIbOnly || !isIb));
  const unread = useUnread().count;
  // 页头贴在顶栏下方（crm-sticky-tabs#1）：顶栏实际高度写进 --top-h
  const topRef = useRef<HTMLElement>(null);
  useTopBarHeight(topRef);
  const switchLang = () => {
    const next = zh ? 'en' : 'zh-CN';
    setLanguage(next);
    // 登录了就记进账号（G6：以后发信按它）；失败不影响界面
    if (signedIn) api('/api/portal/auth/lang', { lang: next === 'en' ? 'en' : 'zh' }).catch(() => {});
  };
  return (
    <>
      <header className="ptop" ref={topRef}>
        <Link to="/" className="brand">
          <span className="lg">LOGO</span>
          <span className="brand-name">{portalName(i18n.language)}</span>
        </Link>
        {signedIn && (
          <nav className="pnav" aria-label={t('nav.label')}>
          {navItems.filter((n) => !n.tabOnly).map((n) =>
            n.wideOnly ? (
              <button
                key={n.key}
                type="button"
                className={loc.pathname === n.to ? 'active' : undefined}
                aria-current={loc.pathname === n.to ? 'page' : undefined}
                onClick={() => navigate(n.to)}
              >
                {t(`nav.${n.key}`)}
              </button>
            ) : (
              <NavLink key={n.key} to={n.to} end={n.end}>
                {t(`nav.${n.key}`)}
              </NavLink>
            ),
          )}
        </nav>
        )}
        {signedIn && <Bell />}
        <ServerTimeTag />
        <Button size="small" aria-label={t('shell.switchToLabel')} onClick={switchLang}>
          {t('shell.switchTo')}
        </Button>
      </header>
      <main className={signedIn ? 'pmain with-tabbar' : 'pmain'}>{children}</main>
      {signedIn && (
        <nav className="tabbar" aria-label={t('nav.tabLabel')} data-testid="tabbar">
          {navItems.filter((n) => !n.wideOnly && !n.topOnly).map((n) => (
            <NavLink key={n.key} to={n.to} end={n.end}
              className={({ isActive }) => (isActive || (n.key === 'money' && MONEY_PATHS.includes(loc.pathname)) || (n.key === 'ib' && IB_PATHS.includes(loc.pathname)) ? 'active' : undefined)}>
              <svg className="ic" width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
                {TAB_ICONS[n.key]}
              </svg>
              <span>{t(`nav.${n.key}`)}</span>
              {n.key === 'messages' && unread > 0 && <span className="tab-badge" data-testid="tab-unread">{unread > 99 ? '99+' : unread}</span>}
            </NavLink>
          ))}
        </nav>
      )}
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
    if (state.why === 'logout') return <Navigate to="/login" replace state={{ loggedOut: true }} />; // 网址不带参数，登录页提示"已退出"
    // 改了登录密码：所有会话（包括这个）都已撤销，去登录页提示用新密码登录，不带原页
    if (state.why === 'passwordChanged') return <Navigate to="/login?changed=1" replace />;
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
      <UnreadProvider>
      <Shell>
        <Routes>
          <Route path="/r/:code" element={<PromoLanding />} />
          <Route path="/ri/:code" element={<PromoLanding invite />} />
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
          <Route
            path="/transfer"
            element={
              <Guard>
                <TransferPage />
              </Guard>
            }
          />
          <Route
            path="/deposit"
            element={
              <Guard>
                <DepositPage />
              </Guard>
            }
          />
          <Route
            path="/money"
            element={
              <Guard>
                <MoneyPage />
              </Guard>
            }
          />
          <Route
            path="/records"
            element={
              <Guard>
                <RecordsPage />
              </Guard>
            }
          />
          <Route
            path="/withdraw"
            element={
              <Guard>
                <WithdrawPage />
              </Guard>
            }
          />
          <Route
            path="/commission"
            element={
              <Guard>
                <CommissionPage />
              </Guard>
            }
          />
          <Route
            path="/invite"
            element={
              <Guard>
                <InvitePage />
              </Guard>
            }
          />
          <Route
            path="/ib/clients"
            element={
              <Guard>
                <IbClientsPage />
              </Guard>
            }
          />
          <Route
            path="/ib/rates"
            element={
              <Guard>
                <IbRatesPage />
              </Guard>
            }
          />
          <Route
            path="/ib"
            element={
              <Guard>
                <IbHubPage />
              </Guard>
            }
          />
          <Route
            path="/messages"
            element={
              <Guard>
                <MessagesPage />
              </Guard>
            }
          />
          <Route path="*" element={<Navigate to="/" replace />} />
        </Routes>
      </Shell>
      </UnreadProvider>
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
