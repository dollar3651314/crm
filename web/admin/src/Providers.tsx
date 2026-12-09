import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { App as AntApp, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import enUS from 'antd/locale/en_US';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import { useTranslation } from 'react-i18next';
import { buildAntdTheme, type ThemeName } from './theme';
import { ThemeModeContext, type ThemeChoice } from './hooks';

const THEME_KEY = 'crm-admin-theme';

function storedChoice(): ThemeChoice {
  try {
    const v = globalThis.localStorage?.getItem(THEME_KEY);
    if (v === 'light' || v === 'dark') return v;
  } catch {
    /* 忽略 */
  }
  return 'system';
}

function systemTheme(): ThemeName {
  return globalThis.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

/** 全局 Provider（照 Trading web/admin/src/Providers.tsx）：浅色 / 深色 / 跟随系统、Ant Design 语言包跟着界面语言切换 */
export function Providers({ children }: { children: ReactNode }) {
  const { i18n } = useTranslation();
  const [choice, setChoiceState] = useState<ThemeChoice>(storedChoice);
  const theme: ThemeName = choice === 'system' ? systemTheme() : choice;
  useEffect(() => {
    // tokens.css 按 data-theme 换色；跟随系统时去掉，让 prefers-color-scheme 生效
    if (choice === 'system') document.documentElement.removeAttribute('data-theme');
    else document.documentElement.setAttribute('data-theme', choice);
  }, [choice]);
  const mode = useMemo(
    () => ({
      choice,
      theme,
      setChoice: (c: ThemeChoice) => {
        setChoiceState(c);
        try {
          globalThis.localStorage?.setItem(THEME_KEY, c);
        } catch {
          /* 忽略 */
        }
      },
    }),
    [choice, theme],
  );
  const zh = i18n.language.startsWith('zh');
  dayjs.locale(zh ? 'zh-cn' : 'en');
  return (
    <ThemeModeContext.Provider value={mode}>
      <ConfigProvider theme={buildAntdTheme(theme)} button={{ autoInsertSpace: false }} locale={zh ? zhCN : enUS}>
        <AntApp>{children}</AntApp>
      </ConfigProvider>
    </ThemeModeContext.Provider>
  );
}
