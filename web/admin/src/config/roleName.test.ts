import { roleLabel } from './roleName';

test('crm-regression-fix-b#1 第 17 项：预置角色名英文界面显示英文；改过名的、自建的、中文界面原样', () => {
  expect(roleLabel('sa', '超管', 'en')).toBe('Super admin');
  expect(roleLabel('slm', '销售主管', 'en')).toBe('Sales manager');
  expect(roleLabel('fn', '财务部', 'en')).toBe('财务部');
  expect(roleLabel('', '自建角色', 'en')).toBe('自建角色');
  expect(roleLabel('sa', '超管', 'zh-CN')).toBe('超管');
});
