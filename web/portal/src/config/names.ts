// 门户品牌按当前语言取（crm-regression-fix-b#1：英文模式顶栏、浏览器标签还是中文占位）：中文界面 names.portalBrand，英文界面 names.portalBrandEn。
// 名字只在 web/names.json 写一次（后台同样做法见 web/admin/src/config/names.ts）。
import names from '../../../names.json';

export function portalName(lang: string | undefined): string {
  return lang && lang.toLowerCase().startsWith('en') ? names.portalBrandEn : names.portalBrand;
}
