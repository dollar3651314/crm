/**
 * Ant Design 主题（照 Trading web/admin/src/theme.ts，和内部后台同一份 的做法）：颜色取自原型 v6 的设计 token（web/shell/tokens.css），
 * 浅色、深色两套；改一边要同时改 tokens.css。
 */
import { theme as antdThemes, type ThemeConfig } from 'antd';

export type ThemeName = 'light' | 'dark';

const sans = '"Inter","PingFang SC","Hiragino Sans GB","Noto Sans SC","Microsoft YaHei",sans-serif';

const light = { bg: '#f4f2ec', s1: '#fffdf8', text: '#111a2b', primary: '#1b7f73', danger: '#be123c', border: 'rgba(18,26,43,.2)' };
const dark = { bg: '#070b14', s1: '#0d1422', text: '#e8eef8', primary: '#2dd4bf', danger: '#fb7185', border: 'rgba(148,170,210,.24)' };
// 暗色主按钮：底是品牌色 #2dd4bf（亮），白字只有约 2.5:1；和后台（web/admin/src/theme.ts）一样用原型的深色字（tokens.css 的 --on-primary:#04201c）。
// 危险按钮的底 #fb7185 也亮，白字同样不够，一起用深色字（PR #28 复审）
const darkButton = { primaryColor: '#04201c', dangerColor: '#04201c' };

export function buildAntdTheme(name: ThemeName): ThemeConfig {
  const t = name === 'dark' ? dark : light;
  return {
    components: name === 'dark' ? { Button: darkButton } : undefined,
    algorithm: name === 'dark' ? antdThemes.darkAlgorithm : antdThemes.defaultAlgorithm,
    token: {
      colorPrimary: t.primary,
      colorInfo: t.primary,
      colorError: t.danger,
      colorBgLayout: t.bg,
      colorBgContainer: t.s1,
      colorText: t.text,
      colorBorder: t.border,
      borderRadius: 8,
      fontFamily: sans,
      fontSize: 14,
    },
  };
}
