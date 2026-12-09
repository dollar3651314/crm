import type { ReactNode } from 'react';
import { App as AntApp, ConfigProvider } from 'antd';
import zhCN from 'antd/locale/zh_CN';
import enUS from 'antd/locale/en_US';
import dayjs from 'dayjs';
import 'dayjs/locale/zh-cn';
import { useTranslation } from 'react-i18next';
import { buildAntdTheme } from './theme';

function systemDark(): boolean {
  return Boolean(globalThis.matchMedia?.('(prefers-color-scheme: dark)').matches);
}

/** 外部门户的全局 Provider（照 Trading web/admin/src/Providers.tsx）：跟随系统浅色 / 深色，Ant Design 语言包跟着界面语言 */
export function Providers({ children }: { children: ReactNode }) {
  const { i18n } = useTranslation();
  const zh = i18n.language.startsWith('zh');
  dayjs.locale(zh ? 'zh-cn' : 'en');
  return (
    <ConfigProvider theme={buildAntdTheme(systemDark() ? 'dark' : 'light')} button={{ autoInsertSpace: false }} locale={zh ? zhCN : enUS}>
      <AntApp>{children}</AntApp>
    </ConfigProvider>
  );
}
