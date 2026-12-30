/**
 * 中英切换框架（照 Trading web/admin/src/i18n 复制改写）：默认中文，界面文字都从翻译文件取；选的语言记在浏览器里。
 */
import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import zhCN from './zh-CN.json';
import en from './en.json';
import { portalName } from '../config/names';

export type Lang = 'zh-CN' | 'en';
const LANG_KEY = 'crm-portal-lang';

function storedLang(): Lang {
  try {
    const v = globalThis.localStorage?.getItem(LANG_KEY);
    if (v === 'en' || v === 'zh-CN') return v;
  } catch {
    /* 隐私模式下读不到，用默认 */
  }
  return 'zh-CN';
}

void i18n.use(initReactI18next).init({
  resources: { 'zh-CN': { translation: zhCN }, en: { translation: en } },
  lng: storedLang(),
  fallbackLng: 'zh-CN',
  interpolation: { escapeValue: false },
  returnNull: false,
});

// 浏览器标签标题、<html lang> 跟着语言走（crm-regression-fix-b#1，后台早就这样做：PR #10 产品复审 🟢2）：index.html 里写死的是中文品牌
function syncDocument(lang: string): void {
  if (typeof document === 'undefined') return;
  document.title = portalName(lang);
  document.documentElement.lang = lang;
}
i18n.on('languageChanged', syncDocument);
syncDocument(i18n.language);

export function setLanguage(lang: Lang): void {
  void i18n.changeLanguage(lang);
  try {
    globalThis.localStorage?.setItem(LANG_KEY, lang);
  } catch {
    /* 忽略 */
  }
  document.documentElement.lang = lang;
}

export default i18n;
