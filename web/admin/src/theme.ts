/**
 * Ant Design 主题（照 Trading web/admin/src/theme.ts 的做法）：颜色取自原型 v6 的设计 token（web/shell/tokens.css），
 * 浅色、深色两套；改一边要同时改 tokens.css。
 */
import { theme as antdThemes, type ThemeConfig } from 'antd';

export type ThemeName = 'light' | 'dark';

const sans = '"Inter","PingFang SC","Hiragino Sans GB","Noto Sans SC","Microsoft YaHei",sans-serif';

const light = { bg: '#f4f2ec', s1: '#fffdf8', text: '#111a2b', primary: '#1b7f73', danger: '#be123c', border: 'rgba(18,26,43,.2)' };
const dark = { bg: '#070b14', s1: '#0d1422', text: '#e8eef8', primary: '#2dd4bf', danger: '#fb7185', border: 'rgba(148,170,210,.24)' };

// 文字对比度（D4-3 第 2 轮 🟡2、🟢1；e2e/support/contrast.ts 对页面上的 .ant-tag、主按钮逐个算，< 4.5:1 就报错，亮色暗色都跑）：
// antd 默认的标签字色在浅色底上不够（绿 3.4、橙 3.3、金 2.8、success 2.2、processing 2.6），这里换成同色系更深的一档；
// 状态标签（success / processing / warning）的字色、processing 的底色也指定。只改 Tag 组件，不动全局的 colorSuccess 等。
const lightTag = {
  green7: '#237804',
  orange7: '#ad4e00',
  gold7: '#874d00',
  volcano7: '#ad2102',
  cyan7: '#006d75',
  lime7: '#3f6600',
  yellow7: '#876800',
  colorSuccess: '#237804',
  colorInfo: '#135f56',
  colorInfoBg: '#e6f4f1',
  colorWarning: '#874d00',
};
// 暗色：antd 的暗色标签字色里紫 3.4、极客蓝 4.2 不够，红 4.54 贴着线，换成同色系更亮的一档
const darkTag = { purple7: '#ab7ae0', geekblue7: '#7f9ef3', red7: '#f37370' };
// 暗色主按钮：底是品牌色（亮），白字只有约 2.5:1；原型的暗色主按钮用深色字（tokens.css 的 --on-primary:#04201c）。存量问题，D4-3 第 2 轮 🟢1 一起改
const darkButton = { primaryColor: '#04201c', dangerColor: '#04201c' };

export function buildAntdTheme(name: ThemeName): ThemeConfig {
  const t = name === 'dark' ? dark : light;
  return {
    components: name === 'dark' ? { Button: darkButton, Tag: darkTag } : { Tag: lightTag },
    algorithm: name === 'dark' ? antdThemes.darkAlgorithm : antdThemes.defaultAlgorithm,
    token: {
      colorPrimary: t.primary,
      // 亮色主按钮悬停色（crm-fixes-c#1）：antd 从品牌色自动算出的悬停色 #348c7f 配白字只有 4.04:1（< 4.5）；改成品牌色同色相、同饱和度、亮度低一档的 #187065（白字 5.92:1；品牌色静止态 4.85:1）。
      // 暗色不指定（暗色主按钮是深色字，悬停变亮对比度更高）。e2e/support/contrast.ts 量悬停态
      ...(name === 'light' ? { colorPrimaryHover: '#187065' } : {}),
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
