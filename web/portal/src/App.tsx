// 外部门户：外壳（顶栏：经纪商品牌、服务器时区标记、语言切换）+ 占位页。客户看到的是经纪商品牌（names.portalBrand，先用占位），
// 不显示内部叫法"外部门户"（PR #6 产品 🟡4）。名字只在 web/names.json 写一次。
// 门户业务页按开发计划分批照原型 v6 做；顶栏的通知、用户菜单那时接。
import { Button, Result } from 'antd';
import { useTranslation } from 'react-i18next';
import names from '../../names.json';
import { setLanguage } from './i18n';
import { ServerTimeTag } from './ServerTimeTag';

export function App() {
  const { t, i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  return (
    <>
      <header className="ptop">
        <div className="brand">
          <span className="lg">LOGO</span>
          <span>{names.portalBrand}</span>
        </div>
        <ServerTimeTag />
        <Button size="small" aria-label={t('shell.switchToLabel')} onClick={() => setLanguage(zh ? 'en' : 'zh-CN')}>
          {t('shell.switchTo')}
        </Button>
      </header>
      <main className="pmain">
        <h1>{names.portalBrand}</h1>
        <Result status="info" title={t('placeholder.title')} subTitle={t('placeholder.desc')} data-testid="skeleton" />
      </main>
    </>
  );
}
