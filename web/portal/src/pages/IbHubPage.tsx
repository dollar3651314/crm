import { Alert, Button } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { useSession } from '../session';
import { PageHead } from '../components/PageHead';
import { IbOverviewCards } from './IbOverview';

/** IB 入口页里的几项（照原型 外部门户.html 宽屏导航的 IB 组，只放已经做了的页；IB 业绩、下级 IB、提佣单独的页还没有，不放） */
export const IB_ENTRIES = [
  { to: '/commission', key: 'commission' },
  { to: '/invite', key: 'invite' },
  { to: '/ib/clients', key: 'ibClients' },
  { to: '/ib/rates', key: 'ibRates' },
] as const;

/** 手机底部"IB"标签在这些页面高亮（原型 tabbar 的 ibPages） */
export const IB_PATHS = ['/ib', ...IB_ENTRIES.map((e) => e.to)];

/**
 * 门户 › IB（crm-proto-gap#1 第 5 项）：手机宽度底部标签栏第 4 格对 IB 显示"IB"（原型 tabbar：IB 显示 IB、别人显示消息），点进来是这页，
 * 上面是 IB 概览（界面改版 PR2，IbOverview.tsx），下面列佣金、推广链接、名下客户、我每手拿多少四个入口。宽屏顶栏本来就有这几项，这页主要给手机用；宽屏打开也能用。
 * 不是 IB 的直接打开网址：原型 ibgate"这个页面只对 IB 开放"+ 回总览，不列入口。
 */
export function IbHubPage() {
  const { t } = useTranslation();
  const { state } = useSession();
  if (state.kind !== 'in') return null;
  if (state.me.isIb !== true) {
    return (
      <div className="ib-hub">
        <PageHead><h1>{t('ibHub.title')}</h1></PageHead>
        <Alert type="info" showIcon message={t('ibPortal.notIb')} data-testid="ib-hub-not-ib"
          action={<Link to="/"><Button size="small">{t('ibHub.backHome')}</Button></Link>} />
      </div>
    );
  }
  return (
    <div className="ib-hub">
      <PageHead><h1>{t('ibHub.title')}</h1></PageHead>
      <IbOverviewCards />
      <div className="money-grid">
        {IB_ENTRIES.map((e) => (
          <Link key={e.key} to={e.to} className="money-entry" data-testid={`ib-hub-${e.key}`}>
            <b>{t(`nav.${e.key}`)}</b>
            <span className="muted">{t(`ibHub.${e.key}Hint`)}</span>
          </Link>
        ))}
      </div>
    </div>
  );
}
