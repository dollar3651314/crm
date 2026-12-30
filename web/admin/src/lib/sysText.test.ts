import { sysText } from './sysText';

test('crm-regression-fix-b#1 第 3 项：资金单系统说明英文界面翻成英文，员工写的原因原样；中文界面原样', () => {
  expect(sysText('调账审批通过', 'en')).toBe('Adjustment approved');
  expect(sysText('日结 2026-12-29 佣金入账', 'en')).toBe('Commission for daily settlement 2026-12-29');
  expect(sysText('出金审批驳回：地址不对', 'en')).toBe('Withdrawal rejected: 地址不对');
  expect(sysText('客户自己写的说明', 'en')).toBe('客户自己写的说明');
  expect(sysText('调账审批通过', 'zh-CN')).toBe('调账审批通过');
  expect(sysText(null, 'en')).toBe('');
});

test('crm-regression-fix-b#1 第 17 项：审批摘要英文界面翻成英文（KYC、改杠杆、IB 换上级）；中文界面原样', async () => {
  const { summaryText } = await import('./sysText');
  expect(summaryText('KYC 认证 v1（C8M3QZ7KD2X6）', 'en')).toBe('KYC verification v1 (C8M3QZ7KD2X6)');
  expect(summaryText('改杠杆 8000017：100 → 200（LEV-261230-000001）', 'en')).toBe('Leverage 8000017: 100 → 200 (LEV-261230-000001)');
  expect(summaryText('IB C1 换上级到 C2（不连同下线）', 'en')).toBe('IB C1 moves under C2 (without downline)');
  expect(summaryText('方案 标准（一起改 3 条链） · 调整', 'en')).toBe('Plan 标准 (with 3 chains) · 调整');
  expect(summaryText('KYC 认证 v1（C8M3QZ7KD2X6）', 'zh-CN')).toBe('KYC 认证 v1（C8M3QZ7KD2X6）');
});
