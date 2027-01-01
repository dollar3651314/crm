import { ApiError, errorText } from './api';
import i18n from './i18n';

// crm-async-dispatch#3（#276 复审 🟡1）：出金退回这几个码以前没有 err 键，英文界面落回后端中文
afterEach(async () => { await i18n.changeLanguage('zh-CN'); });

const CASES: [string, string, string][] = [
  ['WITHDRAW_SENDING', '这笔出金正在发给 TopUP，稍后刷新再看', 'This withdrawal is being sent to TopUP. Refresh again in a moment.'],
  ['MANUAL_CHECK_REQUIRED', '请先填写 TopUP 后台核对结果', 'Enter the result of your check in the TopUP back office first.'],
  ['REFUND_REASON_REQUIRED', '请填写退回原因', 'Enter a reason for the return.'],
  ['WITHDRAWAL_NOT_FOUND', '出金单不存在', 'Withdrawal not found.'],
];

test.each(CASES)('%s：中文照后端说法，英文界面是英文', async (code, zh, en) => {
  const e = new ApiError(409, code, zh);
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e)).toBe(zh);
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), e)).toBe(en);
});

test('WITHDRAW_REFUND_BLOCKED 原因每次不同：中文照显示后端原话（serverText），英文界面给通用英文、不夹中文', async () => {
  const e = new ApiError(409, 'WITHDRAW_REFUND_BLOCKED', 'TopUP 已付款（对账差异 77）');
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('TopUP 已付款（对账差异 77）');
  await i18n.changeLanguage('en');
  const text = errorText(i18n.t.bind(i18n), e);
  expect(text).toBe("This withdrawal can't be returned to the wallet now. Refresh and check the reason in its details.");
  expect(text).not.toMatch(/[\u4e00-\u9fff]/);
});

test('IMPORT_OUT_OF_SCOPE（核对时 staging 新加的码）：中文照显示后端原话（带行号），英文界面给通用英文', async () => {
  const e = new ApiError(403, 'IMPORT_OUT_OF_SCOPE', '第 3、5 行的客户不在你的数据范围里，整份没有导入；请让能看全部客户的同事导入');
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('第 3、5 行的客户不在你的数据范围里，整份没有导入；请让能看全部客户的同事导入');
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), e)).not.toMatch(/[\u4e00-\u9fff]/);
});

test('WITHDRAWAL_NOT_FOUND 后端几处说法不同（#284 审查 🟡4）：中文照显示后端原话，不统一成"出金单不存在"', async () => {
  const e = new ApiError(404, 'WITHDRAWAL_NOT_FOUND', '审批单对应的出金单不存在');
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('审批单对应的出金单不存在');
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), e)).toBe('Withdrawal not found.');
});

test('crm-batch-b#1（遗留 资金 B2）：资金页传 scope=funds，STATE_CHANGED 说资金单、不说员工；不传 scope 的页面照旧说员工', async () => {
  const e = new ApiError(409, 'STATE_CHANGED', '资金单状态已变化，请刷新');
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), e, 'funds')).toBe('The status of this funds record just changed (someone may have handled it). Refresh and check again.');
  expect(errorText(i18n.t.bind(i18n), e, 'funds')).not.toMatch(/staff/i);
  expect(errorText(i18n.t.bind(i18n), e)).toBe('Someone else just changed this staff member. Refresh and try again.');
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e, 'funds')).toBe('这张资金单的状态刚变了（可能被别人处理过），请刷新后再看');
  // scope 里没有的码落回全局
  expect(errorText(i18n.t.bind(i18n), new ApiError(404, 'WITHDRAWAL_NOT_FOUND', 'x'), 'funds')).toBe('x');
});

test('crm-batch-b#1（遗留 资金 B3）：WITHDRAW_REFUND_BLOCKED 带原因码时英文界面说清具体原因（带对账差异号），不夹中文', async () => {
  const e = new ApiError(409, 'WITHDRAW_REFUND_BLOCKED', 'TopUP 已付款（对账差异 77）', { reason: 'PAID_DIFF', diff: 77 });
  await i18n.changeLanguage('en');
  const text = errorText(i18n.t.bind(i18n), e, 'funds');
  expect(text).toBe("Can't return it to the wallet: TopUP has paid it (reconciliation difference 77)");
  expect(text).not.toMatch(/[\u4e00-\u9fff]/);
  await i18n.changeLanguage('zh-CN');
  expect(errorText(i18n.t.bind(i18n), e, 'funds')).toBe('不能退回：TopUP 已付款（对账差异 77）');
  const u = new ApiError(409, 'WITHDRAW_REFUND_BLOCKED', '付款状态不明未满 24 小时', { reason: 'UNDER_24H' });
  await i18n.changeLanguage('en');
  expect(errorText(i18n.t.bind(i18n), u)).toBe("Can't return it to the wallet: Payment status has been unknown for less than 24 hours");
});
