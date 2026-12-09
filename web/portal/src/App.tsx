// 外部门户：外壳（顶栏：品牌、语言切换）+ 占位页。名字只在 web/names.json 写一次。
// 门户业务页按开发计划分批照原型 v6 做；顶栏的通知、用户菜单那时接。
import { Button, Result } from 'antd';
import { useTranslation } from 'react-i18next';
import names from '../../names.json';
import { setLanguage } from './i18n';

export function App() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  return (
    <>
      <header className="ptop">
        <div className="brand">
          <span className="lg">CRM</span>
          <span>{names.portal}</span>
        </div>
        <Button size="small" aria-label={t('shell.switchToLabel')} onClick={() => setLanguage(zh ? 'en' : 'zh-CN')}>
          {t('shell.switchTo')}
        </Button>
      </header>
      <main className="pmain">
        <h1>{names.portal}</h1>
        <Result status="info" title={t('placeholder.title')} subTitle={t('placeholder.desc')} data-testid="skeleton" />
      </main>
    </>
  );
}
