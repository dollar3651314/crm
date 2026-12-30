import { Result } from 'antd';
import { useTranslation } from 'react-i18next';
import { useMe } from '../auth/me';
import { canSee, MENU_ITEMS } from '../config/menu';
import { NoPermission } from './StaffPage';
import { PageHead } from '../components/PageHead';

/** 还没做的页：页名 + "按开发计划第 N 批做"。做到那一批时换成真页面。没有这一页的权限点：显示"无权限"（直接输网址也一样，R-31-01） */
export function PlaceholderPage({ menuKey, batch }: { menuKey: string; batch: number }) {
  const { t } = useTranslation();
  const me = useMe();
  const item = MENU_ITEMS.find((m) => m.key === menuKey);
  if (item && !canSee(me, item)) return <NoPermission />;
  return (
    <>
      <PageHead className="ph">
        <h1>{t(`menu.${menuKey}`)}</h1>
      </PageHead>
      <Result status="info" title={t('placeholder.title')} subTitle={t('placeholder.desc', { batch })} />
    </>
  );
}

export function NotFoundPage() {
  const { t } = useTranslation();
  return <Result status="404" title={t('shell.notFound')} />;
}
