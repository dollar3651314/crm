import adminThemeSrc from '../../admin/src/theme.ts?raw';
import { buildAntdTheme } from './theme';

// PR #28 复审：暗色主按钮的底是亮的品牌色 #2dd4bf，白字只有约 2.5:1；和后台一样用原型的深色字 #04201c（危险按钮同理）
test('暗色主题：主按钮、危险按钮用深色字 #04201c；亮色主题不改按钮字色', () => {
  const dark = buildAntdTheme('dark');
  expect(dark.token?.colorPrimary).toBe('#2dd4bf');
  expect(dark.components?.Button).toEqual({ primaryColor: '#04201c', dangerColor: '#04201c' });
  expect(buildAntdTheme('light').components?.Button).toBeUndefined();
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
  expect(adminThemeSrc).toContain(`colorPrimaryHover: '${hover}'`);
  expect(buildAntdTheme('dark').token?.colorPrimaryHover).toBeUndefined();
});
