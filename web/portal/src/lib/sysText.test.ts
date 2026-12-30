import { sysText } from './sysText';

test('crm-regression-fix-b#1 第 3 项：资金单系统说明英文界面翻成英文，员工写的原因原样；中文界面原样', () => {
  expect(sysText('调账审批通过', 'en')).toBe('Adjustment approved');
  expect(sysText('日结 2026-12-29 佣金入账', 'en')).toBe('Commission for daily settlement 2026-12-29');
  expect(sysText('出金审批驳回：地址不对', 'en')).toBe('Withdrawal rejected: 地址不对');
  expect(sysText('客户自己写的说明', 'en')).toBe('客户自己写的说明');
  expect(sysText('调账审批通过', 'zh-CN')).toBe('调账审批通过');
  expect(sysText(null, 'en')).toBe('');
});
