import { buildAntdTheme } from './theme';

// PR #28 复审：暗色主按钮的底是亮的品牌色 #2dd4bf，白字只有约 2.5:1；和后台一样用原型的深色字 #04201c（危险按钮同理）
test('暗色主题：主按钮、危险按钮用深色字 #04201c；亮色主题不改按钮字色', () => {
  const dark = buildAntdTheme('dark');
  expect(dark.token?.colorPrimary).toBe('#2dd4bf');
  expect(dark.components?.Button).toEqual({ primaryColor: '#04201c', dangerColor: '#04201c' });
  expect(buildAntdTheme('light').components?.Button).toBeUndefined();
});
