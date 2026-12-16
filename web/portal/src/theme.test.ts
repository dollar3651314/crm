import { buildAntdTheme } from './theme';

// PR #28 复审：暗色主按钮的底是亮的品牌色 #2dd4bf，白字只有约 2.5:1；和后台一样用原型的深色字 #04201c（危险按钮同理）
test('暗色主题：主按钮、危险按钮用深色字 #04201c；亮色主题不改按钮字色', () => {
  const dark = buildAntdTheme('dark');
  expect(dark.token?.colorPrimary).toBe('#2dd4bf');
  expect(dark.components?.Button).toEqual({ primaryColor: '#04201c', dangerColor: '#04201c' });
  expect(buildAntdTheme('light').components?.Button).toBeUndefined();
});

// 第 2 批交易账号页：门户也有状态标签，标签字色和后台同一组（e2e 对比度检查 ≥ 4.5:1）
test('标签字色和后台 web/admin/src/theme.ts 一致（亮、暗）', async () => {
  const admin = await import('../../admin/src/theme');
  for (const n of ['light', 'dark'] as const) expect(buildAntdTheme(n).components?.Tag).toEqual(admin.buildAntdTheme(n).components?.Tag);
});
