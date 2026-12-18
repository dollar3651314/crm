/**
 * 中英切换框架（照 Trading web/admin/src/i18n 复制改写）：默认中文，界面文字都从翻译文件取；选的语言记在浏览器里。
 */
import i18n from 'i18next';
import { initReactI18next } from 'react-i18next';
import zhCN from './zh-CN.json';
import en from './en.json';
import { adminName } from '../config/names';

export type Lang = 'zh-CN' | 'en';
const LANG_KEY = 'crm-admin-lang';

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

// 浏览器标签页标题跟着语言走（PR #10 产品复审 🟢2）：index.html 里写死的是中文名，切到英文（或上次选的是英文）时改成英文名
function syncTitle(lang: string): void {
  if (typeof document !== 'undefined') document.title = adminName(lang);
}
i18n.on('languageChanged', syncTitle);
syncTitle(i18n.language);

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
