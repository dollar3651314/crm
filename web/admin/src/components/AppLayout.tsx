import { useEffect, useState } from 'react';
import { NavLink, Outlet, useLocation } from 'react-router-dom';
import { Badge, Button, Select } from 'antd';
import { BellOutlined, MenuOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import names from '../../../names.json';
import { MENU, MENU_ITEMS } from '../config/menu';
import { setLanguage, type Lang } from '../i18n';
import { MenuIcon } from './MenuIcon';
import { ServerTimeTag } from './ServerTimeTag';
import { useThemeMode, type ThemeChoice } from '../hooks';

const NARROW = '(max-width: 860px)';

/** 手机宽度（≤ 860px，和 shell.css 的断点一致）：语言、主题挪进侧栏底部，顶栏留给页名（PR #6 产品复审：390 宽时页名被挤没） */
function useNarrow() {
  const query = () => globalThis.matchMedia?.(NARROW).matches ?? false;
  const [narrow, setNarrow] = useState(query);
  useEffect(() => {
    const mq = globalThis.matchMedia?.(NARROW);
    if (!mq) return;
    const on = () => setNarrow(mq.matches);
    mq.addEventListener('change', on);
    return () => mq.removeEventListener('change', on);
  }, []);
  return narrow;
}

/**
 * 后台外壳（照 Trading web/admin 的 AppLayout 结构，外观照原型 v6）：左侧深色菜单（分组、当前页高亮、角标），
 * 顶栏（手机上的菜单按钮、当前页名、服务器时区标记、通知铃铛和未读数、语言、主题；手机宽度下语言、主题在侧栏底部），右边是页面。
 * 未读数、角标、"我是谁"第 1 批 B/E（登录、通知）接上，现在是 0。
 */
export function AppLayout() {
  const { t, i18n } = useTranslation();
  const { choice, setChoice } = useThemeMode();
  const [open, setOpen] = useState(false);
  const { pathname } = useLocation();
  const current = MENU_ITEMS.find((m) => pathname === `/${m.key}` || pathname.startsWith(`/${m.key}/`));
  const unread = 0;
  const narrow = useNarrow();
  const prefs = (
    <>
      <Select<Lang>
        size="small"
        aria-label={t('shell.language')}
        value={i18n.language.startsWith('zh') ? 'zh-CN' : 'en'}
        onChange={setLanguage}
        options={[
          { value: 'zh-CN', label: '中文' },
          { value: 'en', label: 'English' },
        ]}
        style={{ width: 96 }}
      />
      <Select<ThemeChoice>
        size="small"
        aria-label={t('shell.theme')}
        value={choice}
        onChange={setChoice}
        options={[
          { value: 'system', label: t('shell.themeSystem') },
          { value: 'light', label: t('shell.themeLight') },
          { value: 'dark', label: t('shell.themeDark') },
        ]}
        style={{ width: 104 }}
      />
    </>
  );
  return (
    <div className={`app${open ? ' side-open' : ''}`}>
      <nav className="side" aria-label={t('shell.mainMenu')}>
        <div className="brand">
          <span className="lg">CRM</span>
          {names.admin}
        </div>
        {MENU.map((g) => (
          <div key={g.key}>
            <div className="grp">{t(`menu.group.${g.key}`)}</div>
            {g.items.map((m) => (
              <NavLink key={m.key} to={`/${m.key}`} className={({ isActive }) => `mi${isActive ? ' on' : ''}`} onClick={() => setOpen(false)}>
                <MenuIcon menuKey={m.key} />
                {t(`menu.${m.key}`)}
              </NavLink>
            ))}
          </div>
        ))}
        {narrow && <div className="side-prefs">{prefs}</div>}
      </nav>
      <div style={{ minWidth: 0 }}>
        <header className="topbar">
          <Button className="menu-btn" size="small" icon={<MenuOutlined />} aria-label={t('shell.openMenu')} onClick={() => setOpen(!open)} />
          <div className="crumb">{current ? t(`menu.${current.key}`) : ''}</div>
          <ServerTimeTag />
          <a className="bell" href="#notices" aria-label={t('shell.notices', { n: unread })}>
            <Badge count={unread} size="small">
              <BellOutlined style={{ fontSize: 18 }} />
            </Badge>
          </a>
          {!narrow && prefs}
        </header>
        <main className="main" id="main" tabIndex={-1}>
          <Outlet />
        </main>
      </div>
    </div>
  );
}
