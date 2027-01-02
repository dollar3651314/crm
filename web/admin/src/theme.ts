/**
 * crm 改版：B 浅色机构金融风（Amos 2027-01-02 选定）的 Ant Design 主题，浅色 + 深色两套。
 * 用法：原样替换 web/admin/src/theme.ts 和 web/portal/src/theme.ts 的内容（两端同一份），导出的名字、签名和现在一样（ThemeName、buildAntdTheme），
 * Providers.tsx 不用改。web/shell/tokens.css 的颜色同步改成《改版需求说明-前端》第 2 节的值（改一边要同时改另一边，现有约定）。
 * 颜色来源：界面改版/themes.js 的 B、BD（原型里实际渲染、截图过的值）。
 * 对比度：主按钮、状态标签都按 ≥ 4.5:1 选（e2e/support/contrast.ts 同一条线）；原型里实测最低：浅色 5.89、深色主按钮 4.88（产品 2027-01-02 用浏览器量的）。
 * 落地后以 e2e 的 contrast-check、home-alerts-layout（亮暗都跑）为准，不过就改这里的值，不放宽测试。
 */
import { theme as antdThemes, type ThemeConfig } from 'antd';

export type ThemeName = 'light' | 'dark';

const sans = '"Inter","PingFang SC","Hiragino Sans GB","Noto Sans SC","Microsoft YaHei",sans-serif';
const mono = '"JetBrains Mono","SF Mono","Roboto Mono",Menlo,Consolas,monospace';

const light = {
  primary: '#1F4FD1', // 皇家蓝；白字 6.78
  primaryHover: '#1a43b3', // 手动压深：antd 自动算的悬停色更亮，白字会掉到 4.5 以下（crm-fixes-c#1 同类问题）；白字 8.41
  success: '#067A55',
  warning: '#B25E09',
  danger: '#D92D4B', // 白字 4.74
  bg: '#F4F6FA',
  s1: '#FFFFFF',
  text: '#0F1B2D',
  text2: '#5B6677', // 白底 5.81
  text3: '#7A8596',
  border: '#DDE2EA',
  border2: '#EBEEF3',
};
const dark = {
  primary: '#6E95FF', // 主按钮用深色字 #0A1633（白字不够）
  success: '#2FBF8A',
  warning: '#F5A524',
  danger: '#F2677E',
  bg: '#0B1220',
  s1: '#121A2B',
  elevated: '#19233A',
  text: '#E6EAF2',
  text2: '#93A0B4', // 卡片底 6.56
  text3: '#7A879C',
  border: '#283349',
  border2: '#1F2940',
};

// 标签字色：沿用现在 theme.ts 的同一组（antd 默认的浅色标签字色不够 4.5，换深一档；暗色紫、极客蓝、红换亮一档）。
// 状态标签（成功 / 警示 / 失败 / 信息 / 灰）建议统一成下面 5 组，页面用 <Tag color="success|warning|error|processing|default">。
const lightTag = {
  green7: '#237804',
  orange7: '#ad4e00',
  gold7: '#874d00',
  volcano7: '#ad2102',
  cyan7: '#006d75',
  lime7: '#3f6600',
  yellow7: '#876800',
  colorSuccess: '#05663F', // 底 #E7F6EF，6.32
  colorSuccessBg: '#E7F6EF',
  colorWarning: '#8A4705', // 底 #FDF1E2，6.32
  colorWarningBg: '#FDF1E2',
  colorError: '#B0213B', // 底 #FDECEF，5.89
  colorErrorBg: '#FDECEF',
  colorInfo: '#1A43B3', // 底 #EEF3FF，7.57
  colorInfoBg: '#EEF3FF',
  defaultColor: '#4A5565', // 底 #F0F2F5，6.74
  defaultBg: '#F0F2F5',
};
const darkTag = {
  purple7: '#ab7ae0',
  geekblue7: '#7f9ef3',
  red7: '#f37370',
  colorSuccess: '#3DD68C',
  colorWarning: '#F7B547',
  colorError: '#FF8098',
  colorInfo: '#9DB8FF',
  defaultColor: '#B3BCCB',
};

export function buildAntdTheme(name: ThemeName): ThemeConfig {
  const isDark = name === 'dark';
  const t = isDark ? dark : light;
  return {
    algorithm: isDark ? antdThemes.darkAlgorithm : antdThemes.defaultAlgorithm,
    token: {
      colorPrimary: t.primary,
      ...(isDark ? {} : { colorPrimaryHover: light.primaryHover }),
      // crm-ui-refresh#3 研发补（theme-B.ts 原稿没有）：antd 从深绿 #067A55 推出的浅色成功底是灰绿 #a8bab1（门户首页"已认证"提示条发灰），
      // 浅色直接指定成和标签同一个底；暗色推出来的 #14221e 正常，不指定
      ...(isDark ? {} : { colorSuccessBg: lightTag.colorSuccessBg, colorSuccessBorder: '#A6DCC4' }),
      // 同上（研发补）：浅色危险主按钮悬停时 antd 自动变浅成 #e65568，白字只有 3.58（e2e 风控限制"加限制"量出来的）；手动压深，白字 6.72
      ...(isDark ? {} : { colorErrorHover: '#B0213B' }),
      colorInfo: t.primary,
      colorSuccess: t.success,
      colorWarning: t.warning,
      colorError: t.danger,
      colorBgLayout: t.bg,
      colorBgContainer: t.s1,
      ...(isDark ? { colorBgElevated: dark.elevated } : {}),
      colorText: t.text,
      colorTextSecondary: t.text2,
      colorTextTertiary: t.text3,
      colorBorder: t.border,
      colorBorderSecondary: t.border2,
      fontFamily: sans,
      fontFamilyCode: mono,
      fontSize: 14,
      borderRadius: 8,
      borderRadiusLG: 12,
      // crm-ui-refresh#3 研发改（theme-B.ts 原稿是 34）：antd 下拉的虚拟列表按全局 controlHeight 算每项高度，34 时 256px 的列表少渲染一项，
      // 后台审计页单测"对象类型 › 员工"就找不到了（真浏览器要多滚一下）；先保持 antd 默认 32，要不要 34 记进遗留交产品定
      controlHeight: 32,
      boxShadow: isDark ? 'none' : '0 1px 2px rgba(16,24,40,.05)',
      boxShadowSecondary: isDark ? '0 12px 32px rgba(0,0,0,.5)' : '0 12px 32px rgba(16,24,40,.12)',
    },
    components: {
      Button: isDark
        ? { primaryColor: '#0A1633', dangerColor: '#0A1633', primaryShadow: 'none', fontWeight: 600 }
        : { primaryShadow: '0 1px 2px rgba(31,79,209,.25)', fontWeight: 600 },
      Table: isDark
        ? { headerBg: '#0F1727', headerColor: dark.text2, rowHoverBg: '#17213A', rowSelectedBg: 'rgba(110,149,255,.14)', rowSelectedHoverBg: 'rgba(110,149,255,.2)', cellPaddingBlock: 13, cellPaddingInline: 14, borderColor: dark.border2 }
        : { headerBg: '#F7F9FC', headerColor: light.text2, rowHoverBg: '#F5F8FF', rowSelectedBg: '#EEF3FF', rowSelectedHoverBg: '#E4ECFF', cellPaddingBlock: 13, cellPaddingInline: 14, borderColor: light.border2 },
      Card: { paddingLG: 22, headerFontSize: 15 },
      Menu: isDark
        ? { darkItemBg: dark.bg, darkSubMenuItemBg: dark.bg, darkItemSelectedBg: 'rgba(110,149,255,.16)', darkItemSelectedColor: '#E3EBFF', itemHeight: 40, itemBorderRadius: 8 }
        : { itemBg: '#FFFFFF', itemSelectedBg: '#EEF3FF', itemSelectedColor: light.primary, itemColor: '#3A4656', itemHeight: 40, itemBorderRadius: 8 },
      Tabs: isDark ? { itemSelectedColor: '#9DB8FF', inkBarColor: dark.primary } : { itemSelectedColor: light.primary, inkBarColor: light.primary },
      Tag: isDark ? darkTag : lightTag,
    },
  };
}
