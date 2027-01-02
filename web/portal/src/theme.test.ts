import { theme } from 'antd';
import adminThemeSrc from '../../admin/src/theme.ts?raw';
import portalThemeSrc from './theme.ts?raw';
import portalShellCss from './styles/shell.css?raw';
import { buildAntdTheme } from './theme';

// PR #28 复审：暗色主按钮的底是亮的品牌色，白字不够；和后台一样用深色字（危险按钮同理）。
// crm-ui-refresh#3（B 风格，Amos 2027-01-02）：品牌色 #6E95FF、深色字 #0A1633；亮色主题只加阴影和字重，不改按钮字色
test('暗色主题：主按钮、危险按钮用深色字 #0A1633；亮色主题不改按钮字色', () => {
  const dark = buildAntdTheme('dark');
  expect(dark.token?.colorPrimary).toBe('#6E95FF');
  expect(dark.components?.Button).toMatchObject({ primaryColor: '#0A1633', dangerColor: '#0A1633' });
  const lightButton = buildAntdTheme('light').components?.Button ?? {};
  expect(lightButton).not.toHaveProperty('primaryColor');
  expect(lightButton).not.toHaveProperty('dangerColor');
});

// 第 2 批交易账号页：门户也有状态标签，标签字色和后台同一组（e2e 对比度检查 ≥ 4.5:1）
// 按源码文字读后台的 theme.ts（?raw），不 import 它：门户的 CI 只装门户的依赖，import 后台文件会找不到后台的 antd

function adminTag(name: 'lightTag' | 'darkTag'): Record<string, string> {
  const m = adminThemeSrc.match(new RegExp(`const ${name} = \\{([^}]*)\\}`));
  if (!m) throw new Error(`后台 theme.ts 里找不到 ${name}`);
  return Object.fromEntries([...m[1].matchAll(/(\w+):\s*'([^']*)'/g)].map((x) => [x[1], x[2]]));
}

test('标签字色和后台 web/admin/src/theme.ts 一致（亮、暗）', () => {
  const light = adminTag('lightTag');
  const dark = adminTag('darkTag');
  expect(Object.keys(light).length).toBeGreaterThan(5);
  expect(buildAntdTheme('light').components?.Tag).toEqual(light);
  expect(buildAntdTheme('dark').components?.Tag).toEqual(dark);
});

// crm-fixes-c#1：亮色主按钮悬停色配白字要 ≥ 4.5:1（antd 自动算的 #348c7f 只有 4.04），和后台同一个值；暗色不指定（深色字，悬停变亮更清楚）
const ratioOnWhite = (hex: string) => {
  const f = (v: number) => (v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
  const [r, g, b] = [1, 3, 5].map((i) => f(parseInt(hex.slice(i, i + 2), 16) / 255));
  return 1.05 / (0.2126 * r + 0.7152 * g + 0.0722 * b + 0.05);
};

test('亮色主按钮悬停色：白字 ≥ 4.5:1，和后台 theme.ts 同一个值；暗色不指定', () => {
  const hover = buildAntdTheme('light').token?.colorPrimaryHover as string;
  expect(hover).toMatch(/^#[0-9a-f]{6}$/);
  expect(ratioOnWhite(hover)).toBeGreaterThanOrEqual(4.5);
  expect(ratioOnWhite('#348c7f')).toBeLessThan(4.5);
  // B 风格起后台写成 primaryHover: '<值>' 再赋给 colorPrimaryHover（两端同一份 theme.ts）
  expect(adminThemeSrc).toContain(`primaryHover: '${hover}'`);
  expect(adminThemeSrc).toContain('colorPrimaryHover: light.primaryHover');
  expect(buildAntdTheme('dark').token?.colorPrimaryHover).toBeUndefined();
});

// crm-ui-refresh#3：浅色成功提示条（门户首页"已认证"）的底要是浅底，antd 从 #067A55 自动推出的 #a8bab1 发灰；两端同一个值
test('浅色成功提示底是浅绿 #E7F6EF（不用 antd 推出的灰绿），和后台 theme.ts 一致', () => {
  const light = theme.getDesignToken(buildAntdTheme('light'));
  expect(light.colorSuccessBg.toLowerCase()).toBe('#e7f6ef');
  // #362 审查 🟢3：提示条边框也核对（以前改成别的值测试照样过）
  expect(light.colorSuccessBorder.toLowerCase()).toBe('#a6dcc4');
  expect(adminThemeSrc).toContain('colorSuccessBg: lightTag.colorSuccessBg');
  expect(theme.getDesignToken(buildAntdTheme('dark')).colorSuccessBg.toLowerCase()).not.toBe('#e7f6ef');
});

// crm-ui-refresh#3：浅色危险主按钮悬停色配白字也要 ≥ 4.5:1（antd 自动算的 #e65568 只有 3.58）；暗色是深色字，不指定
test('浅色危险按钮悬停色：白字 ≥ 4.5:1，和后台 theme.ts 同一个值；暗色不指定', () => {
  const hover = buildAntdTheme('light').token?.colorErrorHover as string;
  expect(hover).toMatch(/^#[0-9A-Fa-f]{6}$/);
  expect(ratioOnWhite(hover)).toBeGreaterThanOrEqual(4.5);
  expect(ratioOnWhite('#e65568')).toBeLessThan(4.5);
  expect(adminThemeSrc).toContain(`colorErrorHover: '${hover}'`);
  expect(buildAntdTheme('dark').token?.colorErrorHover).toBeUndefined();
});

// #362 审查 🟢5：两端 theme.ts 是同一份（产品的 theme-B.ts + 研发补的 3 处），整份文件逐字相同，改一端忘了另一端就红
test('门户 theme.ts 和后台 web/admin/src/theme.ts 整份文件相同', () => {
  expect(portalThemeSrc.length).toBeGreaterThan(1000);
  expect(portalThemeSrc).toBe(adminThemeSrc);
});

// #362 审查 🟢4：门户角标（铃铛、底部导航）用 --badge-bg，不写死颜色
test('门户角标底色用 --badge-bg', () => {
  const rule = portalShellCss.match(/\.bell-badge,\.tabbar a \.tab-badge\{[^}]*\}/)?.[0] ?? '';
  expect(rule).toContain('background:var(--badge-bg)');
});
