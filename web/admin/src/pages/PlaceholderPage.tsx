import { Result } from 'antd';
import { useTranslation } from 'react-i18next';

/** 还没做的页：页名 + "按开发计划第 N 批做"。做到那一批时换成真页面。 */
export function PlaceholderPage({ menuKey, batch }: { menuKey: string; batch: number }) {
  const { t } = useTranslation();
  return (
    <>
      <div className="ph">
        <h1>{t(`menu.${menuKey}`)}</h1>
      </div>
      <Result status="info" title={t('placeholder.title')} subTitle={t('placeholder.desc', { batch })} />
    </>
  );
}

export function NotFoundPage() {
  const { t } = useTranslation();
  return <Result status="404" title={t('shell.notFound')} />;
}
