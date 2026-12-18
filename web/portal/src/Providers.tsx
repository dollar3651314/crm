import { useEffect, useMemo, useState, type ReactNode } from 'react';
import { App as AntApp, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import enUS from 'antd/locale/en_US';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import { useTranslation } from 'react-i18next';
import { buildAntdTheme, type ThemeName } from './theme';
import { THEME_KEY, ThemeModeContext, type ThemeChoice } from './themeMode';

function storedChoice(): ThemeChoice {
  try {
    const v = globalThis.localStorage?.getItem(THEME_KEY);
    if (v === 'light' || v === 'dark') return v;
  } catch {
    /* 隐私模式下读不到 */
  }
  return 'system';
}

function systemTheme(): ThemeName {
  return globalThis.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

/** 外部门户的全局 Provider（照后台 web/admin/src/Providers.tsx）：主题 跟系统 / 浅色 / 深色（我的页选，方案 3.6），Ant Design 语言包跟着界面语言 */
export function Providers({ children }: { children: ReactNode }) {
  const { i18n } = useTranslation();
  const [choice, setChoiceState] = useState<ThemeChoice>(storedChoice);
  const theme: ThemeName = choice === 'system' ? systemTheme() : choice;
  useEffect(() => {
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
