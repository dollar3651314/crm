import { useRef, useState } from 'react';
import { Link, NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { Alert, Badge, Button, Tag } from 'antd';
import { BellOutlined, ExperimentOutlined, LogoutOutlined, MailOutlined, MenuOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { adminName } from '../config/names';
import { useNarrow } from '../hooks';
import { MENU_ITEMS, canSee, visibleMenu } from '../config/menu';
import { CrumbProvider, TopCrumb, TopSearch } from './TopCrumb';
import { MenuIcon } from './MenuIcon';
import { ServerTimeTag } from './ServerTimeTag';
import { Prefs } from './Prefs';
import { MtSyncBanner } from './MtSyncBanner';
import { RestoreBanner } from './RestoreBanner';
import { api, beginSignOut } from '../api';
import { useMe, usePermNotice } from '../auth/me';
import { useApprovalBadge } from '../pages/HomePage';
import { TodoProvider, useTodoLoader } from '../pages/homeTodos';
import { useNoticeBadge } from '../pages/NoticePage';
import { clearListState } from '../listState';
import { useTopBarHeight } from './PageHead';


/**
 * 后台外壳（照 Trading web/admin 的 AppLayout 结构，外观照原型 v6）：左侧深色菜单（分组、当前页高亮、角标），
 * 顶栏（手机上的菜单按钮、面包屑（components/TopCrumb.tsx）、全局搜索（只搜客户，手机宽度不显示）、服务器时区标记、通知铃铛和未读数、语言、主题；手机宽度下语言、主题在侧栏底部），右边是页面。
 * 顶栏右边是登录的员工名和"退出"（第 1 批 B）。铃铛的未读数是自己的站内信未读条数（第 1 批 D3a，每分钟重取；点进通知中心）；审批中心的角标是待领取的单数（第 1 批 D2）。
 * 首页待办的角标是待办件数（原型菜单"首页待办"右边的红数字；第 1 批 D4-b）：待办在这里取一次，经 TodoProvider 给首页，角标和首页列表是同一次请求的结果，
 * 每分钟一次、打开首页时、审批或提醒邮箱改了以后一起重取（审批中心的角标也跟着同一时刻重取）。
 */
export function AppLayout() {
  const { t, i18n } = useTranslation();
  const [open, setOpen] = useState(false);
  const { pathname } = useLocation();
  const current = MENU_ITEMS.find((m) => pathname === `/${m.key}` || pathname.startsWith(`/${m.key}/`));
  const onNotices = pathname === '/notices';
  const onSimMail = pathname === '/sim-mailbox';
  const onSimConsole = pathname === '/sim-console';
  const unread = useNoticeBadge();
  const narrow = useNarrow();
  const me = useMe();
  const notice = usePermNotice();
  const navigate = useNavigate();
  const approvalsN = useApprovalBadge();
  const todos = useTodoLoader(!!me, true);
  const todoN = todos.data?.items.length;
  // 全局搜索只搜客户：看得到客户菜单的人才有（界面改版 PR1b）
  const customersItem = MENU_ITEMS.find((m) => m.key === 'customers');
  // 客户列表、分配销售、销售跟进页自己就有同一个"搜客户"框（同一个文字、同一个接口），这几页不再放全局搜索（两个同名搜索框 e2e 分不清，CI 抓到的）
  const ownSearch = ['/customers', '/assign', '/follow'].includes(pathname);
  const canSearch = !!me && !!customersItem && canSee(me, customersItem) && !ownSearch;
  // 页头、二级菜单贴在顶栏下方（crm-sticky-tabs#1）：顶栏实际高度写进 --top-h
  const topRef = useRef<HTMLElement>(null);
  useTopBarHeight(topRef);
  const logout = async () => {
    beginSignOut(); // 先于退出请求：之前发出、之后回 401 的请求不再把人带去"过期"的登录页（crm-portal-logout-race#1）
    try {
      await api('/api/admin/auth/logout', {});
    } catch {
      /* 会话本来就没了也照样回登录页 */
    }
    clearListState();
    navigate('/login', { replace: true });
  };
  const prefs = <Prefs />;
  // 登录的员工名 + 退出：宽屏在顶栏右边，手机宽度和语言、主题一起挪到侧栏底部（顶栏留给页名）
  const meBox = me && (
    <span className="me">
      <span className="avatar" aria-hidden="true">{Array.from(me.name.trim())[0] ?? ''}</span>
      <span data-testid="me-name">{me.name}</span>
      {me.testAdmin && <Tag color="orange">{t('shell.testAdmin')}</Tag>}
      {/* 超管看得到当前跑的版本（提交号前 8 位），测试经理验收时核对测试服是哪个版本（crm-regression-fix-b） */}
      {me.superAdmin && (
        <span className="me-ver" data-testid="app-version">
          {me.version ? t('shell.version', { v: me.version }) : t('shell.versionUnknown')}
        </span>
      )}
      <Button size="small" icon={<LogoutOutlined />} onClick={() => void logout()}>
        {t('shell.logout')}
      </Button>
    </span>
  );
  return (
    <TodoProvider value={todos}>
    <CrumbProvider>
    <div className={`app${open ? ' side-open' : ''}`}>
      <nav className="side" aria-label={t('shell.mainMenu')}>
        <div className="brand">
          <span className="lg">CRM</span>
          {adminName(i18n.language)}
        </div>
        {visibleMenu(me).map((g) => (
          <div key={g.key}>
            <div className="grp">{t(`menu.group.${g.key}`)}</div>
            {g.items.map((m) => (
              <NavLink key={m.key} to={`/${m.key}`} className={({ isActive }) => `mi${isActive ? ' on' : ''}`} onClick={() => setOpen(false)}>
                <MenuIcon menuKey={m.key} />
                {t(`menu.${m.key}`)}
                {m.key === 'approvals' && !!approvalsN && <Badge className="mi-badge" count={approvalsN} size="small" title={t('shell.approvalsBadge', { n: approvalsN })} />}
                {m.key === 'home' && !!todoN && <Badge className="mi-badge" count={todoN} size="small" title={t('home.badge', { n: todoN })} data-testid="home-badge" />}
              </NavLink>
            ))}
          </div>
        ))}
        {/* 模拟邮箱（仅测试环境，crm-sim-mailbox#1）：后端说可用（非生产 + 超管）才显示，单独一组放在最后，不进 MENU（不影响按权限点的菜单） */}
        {/* 测试环境页（模拟入金 / 交易，crm-sim-console#1）：同一组，同样只在后端说可用时显示 */}
        {(me?.simMailbox || me?.simConsole) && (
          <div>
            <div className="grp">{t('simMail.group')}</div>
            {me?.simMailbox && (
              <NavLink to="/sim-mailbox" className={({ isActive }) => `mi${isActive ? ' on' : ''}`} onClick={() => setOpen(false)} data-testid="menu-sim-mailbox">
                <MailOutlined />
                {t('simMail.menu')}
              </NavLink>
            )}
            {me?.simConsole && (
              <NavLink to="/sim-console" className={({ isActive }) => `mi${isActive ? ' on' : ''}`} onClick={() => setOpen(false)} data-testid="menu-sim-console">
                <ExperimentOutlined />
                {t('simCon.menu')}
              </NavLink>
            )}
          </div>
        )}
        {narrow && (
          <div className="side-prefs">
            {prefs}
            {meBox}
          </div>
        )}
      </nav>
      <div style={{ minWidth: 0 }}>
        <header className="topbar" ref={topRef}>
          <Button className="menu-btn" size="small" icon={<MenuOutlined />} aria-label={t('shell.openMenu')} onClick={() => setOpen(!open)} />
          <TopCrumb current={current} page={current ? t(`menu.${current.key}`) : onNotices ? t('notices.title') : onSimMail ? t('simMail.menu') : onSimConsole ? t('simCon.menu') : ''} />
          {!narrow && canSearch && <TopSearch />}
          <ServerTimeTag />
          <Link className={`bell${onNotices ? ' on' : ''}`} to="/notices" aria-label={t('shell.notices', { n: unread })} data-testid="bell"
            aria-current={onNotices ? 'page' : undefined}>
            <Badge count={unread} size="small">
              <BellOutlined style={{ fontSize: 18 }} />
            </Badge>
          </Link>
          {!narrow && prefs}
          {!narrow && meBox}
        </header>
        <main className="main" id="main" tabIndex={-1}>
          {notice.changed && (
            <Alert
              type="warning"
              showIcon
              data-testid="perm-changed"
              style={{ marginBottom: 12 }}
              message={t('shell.permChanged')}
              action={
                <Button size="small" onClick={notice.dismiss}>
                  {t('shell.gotIt')}
                </Button>
              }
            />
          )}
          <RestoreBanner />
          <MtSyncBanner />
          <Outlet />
        </main>
      </div>
    </div>
    </CrumbProvider>
    </TodoProvider>
  );
}
