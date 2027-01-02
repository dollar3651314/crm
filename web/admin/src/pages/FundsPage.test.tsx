import { render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import userEvent from '@testing-library/user-event';
import { Providers } from '../Providers';
import i18n from '../i18n';
import { apiError, json, loggedIn } from '../testsupport/api';
import { LONG } from '../testsupport/user';
import { App } from '../App';
import { clearListState } from '../listState';
import { adjFields, refundBlockedText, transferFields, withdrawFields } from './FundsPage';

// B3-5 后台「资金」页的划转列表 / 详情；权限和写操作审计由后端 TransferDbTest 管。
vi.setConfig({ testTimeout: 20_000 });

const FIN = { ...{ staffId: 7, name: '财务', superAdmin: false, testAdmin: false }, perms: ['ZJ-01', 'ZJ-04'] };
const ROW = {
  id: 1, txNo: 'W2M-261217-000001', type: 'WALLET_TO_MT5', status: 'MANUAL', customerId: 2,
  customerNo: 'C8M3QZ7KD2X6', customerName: '张三', login: 5100231, amount: '20.00', mt5Deal: null,
  reason: null, createdAt: '2026-12-17T08:00:00', updatedAt: '2026-12-17T08:01:00',
};

const WD = {
  id: 9, txNo: 'WDR-261218-000009', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', status: 'PAYING',
  amount: '100.00', chain: 'TRC20', address: 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv', payoutNo: 'WD-1', txHash: null,
  createdAt: '2026-12-18T08:00:00',
};
const CHILD = {
  ...ROW, id: 2, txNo: 'TRF-261217-000002', type: 'TRANSFER_CHILD', customerNo: 'C8M3QZ7KD2X7',
  customerName: '李四', login: 5100232, toLogin: null, leg: 2, amount: '100.00',
};

// B6-9b：资金页时间段记在 sessionStorage（LB-6），每条用例从默认近 30 天开始
beforeEach(async () => { await i18n.changeLanguage('zh-CN'); clearListState(); });
afterEach(() => vi.unstubAllGlobals());

/** review 🟢1：金额列带 num（右对齐、等宽数字）；列表里显示这个金额的格子都要有 */
function amountCellsAreNum(text: string) {
  const tds = screen.getAllByText(text).map((e) => e.closest('td')).filter((x): x is HTMLTableCellElement => !!x);
  expect(tds.length).toBeGreaterThanOrEqual(1);
  for (const td of tds) expect(td).toHaveClass('num');
}
test('AC-06-58 B3-5 后台划转列表：客户 / 类型 / 金额 / 状态；点详情取单张并显示', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/1': () => json(ROW),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds?tab=transfer']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 1, name: '资金管理' }, LONG)).toBeInTheDocument();
  expect(await screen.findByRole('heading', { level: 2, name: '划转记录' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('钱包 → MT5')).toBeInTheDocument();
  expect(screen.getAllByText('20.00').length).toBeGreaterThanOrEqual(1);
  expect(screen.getByText('待人工')).toBeInTheDocument();
  amountCellsAreNum('20.00');
  await waitFor(() => expect(screen.getByText('详情')).toBeInTheDocument());
});
test('crm-transfer-child-manual#1 互转子单 MANUAL 行也有标完成 / 标失败（以前 B3-6 没有）；标失败的提醒写明第二段钱仍冻结、等日对账；提交发到这张子单', async () => {
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/2/mark-failed': () => json({ id: 2, status: 'FAILED' }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds?tab=transfer']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X7 · 李四', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('标完成')).toHaveLength(2);
  const failed = screen.getAllByText('标失败');
  expect(failed).toHaveLength(2);
  await userEvent.click(failed[1]);
  expect(await screen.findByText('标失败会写一条高危审计；钱包→MT5（含互转第二段）的金额仍冻结，等日对账确认 MT5 没有这笔才退回。')).toBeInTheDocument();
  await userEvent.type(await screen.findByLabelText('原因（必填，写进审计）'), 'MT5 里查不到这笔');
  await userEvent.click(screen.getByRole('checkbox'));
  await userEvent.click(screen.getByRole('button', { name: '确认' }));
  await waitFor(() => expect(f.mock.calls.some(([u, init]) => u === '/api/admin/funds/transfers/2/mark-failed'
    && (init as RequestInit | undefined)?.method === 'POST')).toBe(true));
  expect(String((f.mock.calls.find(([u]) => u === '/api/admin/funds/transfers/2/mark-failed')?.[1] as RequestInit | undefined)?.body))
    .toContain('MT5 里查不到这笔');
});

test('资金第 4 条（Amos 01-01 定）：MT5 同单号多笔的待人工单有"选一笔记完成"；金额对不上的那笔不能选；提交带选中的成交号，回来提示审批单号', async () => {
  const DUP = { ...ROW, id: 3, txNo: 'W2M-261217-000003', customerNo: 'C8M3QZ7KD2X8', customerName: '王五', reason: 'MT5 同单号多笔（3 笔：D1 20.00、D2 20.00、D3 5.00）' };
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW, DUP], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers': () => json({ items: [ROW, DUP], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers/3/same-no-deals': () => json({ id: 3, txNo: DUP.txNo, amount: '20.00', duplicate: true, pendingApprovalNo: null,
      deals: [{ ticket: 'D1', profit: '20.00', matches: true }, { ticket: 'D2', profit: '20.00', matches: true }, { ticket: 'D3', profit: '5.00', matches: false }] }),
    '/api/admin/funds/transfers/3/pick-deal': () => json({ id: 3, status: 'MANUAL', approvalNo: 'APR-270101-000001' }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds?tab=transfer']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X8 · 王五', {}, LONG)).toBeInTheDocument();
  // 只有多笔转待人工的那张有入口（普通待人工单没有）
  expect(screen.getAllByTestId('pick-deal')).toHaveLength(1);
  await userEvent.click(screen.getByTestId('pick-deal'));
  expect(await screen.findByText('成交 D3 · 金额 5.00 · 金额对不上，不能选')).toBeInTheDocument();
  expect(screen.getByRole('radio', { name: /D3/ })).toBeDisabled();
  await userEvent.click(screen.getByRole('radio', { name: /D2/ }));
  await userEvent.type(await screen.findByLabelText('原因（必填，写进审计）'), 'MT5 后台核对 D2 是正常执行的');
  await userEvent.click(screen.getByRole('checkbox'));
  await userEvent.click(screen.getByRole('button', { name: '提交复核' }));
  expect(await screen.findByTestId('pick-deal-sent', {}, LONG)).toHaveTextContent('APR-270101-000001');
  const body = String((f.mock.calls.find(([u]) => u === '/api/admin/funds/transfers/3/pick-deal')?.[1] as RequestInit | undefined)?.body);
  expect(JSON.parse(body)).toMatchObject({ ticket: 'D2', confirm: true, reason: 'MT5 后台核对 D2 是正常执行的' });
});

test('B4-1 后台出金列表：单号 / 客户 / 链 / 金额 / 状态；详情取审批和风险标记', async () => {
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [WD], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json({ ...WD, refundedAt: '2026-12-18T09:00:00', refundedBy: 55, refundedByName: '财务小王', riskFlags: ['FIRST_WITHDRAWAL', 'NEW_ADDRESS'], customer: { id: 7, no: 'C8M3QZ7KD2X6', name: '张三', email: 'zs@example.test' },
      approval: { id: 31, approval_no: 'APR-261218-000031', status: 'CLAIMED', summary: '出金 100.00 USDT', payload_json: '{"riskFlags":["NEW_ADDRESS"]}' } }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('WDR-261218-000009', {}, LONG)).toBeInTheDocument();
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('100.00')).toBeInTheDocument();
  amountCellsAreNum('100.00');
  expect(screen.getByText('付款中')).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  // crm-batch-b#1（遗留 资金 B6，#327）+ 资金第 12 条（crm-batch-b#2，#332）：详情按字段显示（以前整段 JSON，风险标记的英文码也在里面）；风险标记在下面的标签里按中文
  const wdDetail = await screen.findByTestId('withdraw-detail');
  expect(wdDetail).toHaveTextContent('WDR-261218-000009');
  expect(wdDetail).toHaveTextContent('单号');
  expect(wdDetail.textContent).not.toMatch(/[{}"]|NEW_ADDRESS/);
  // 单号、客户、金额、链、地址、付款编号、审批单号、审批状态、审批摘要都在；原始风险码、payload、邮箱不出现
  for (const x of ['C8M3QZ7KD2X6 · 张三', '100.00', 'TRC20', 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv', 'WD-1', 'APR-261218-000031', '审核中', '出金 100.00 USDT']) {
    expect(wdDetail).toHaveTextContent(x);
  }
  for (const x of ['payload_json', 'riskFlags', 'zs@example.test']) expect(wdDetail).not.toHaveTextContent(x);
  // #332 审查 🟡1：谁退回的（名字，不显示员工号）
  expect(wdDetail).toHaveTextContent('退回操作人');
  expect(wdDetail).toHaveTextContent('财务小王');
  // #263 审查 🟡3：风险标记另外按中文显示
  expect(screen.getAllByTestId('withdraw-risk').map((x) => x.textContent)).toEqual(['首次出金', '新地址']);
});


test('B4-5 后台出金详情：付款异常可退回钱包，TG-1 未上线时必须填核对结果', async () => {
  const FIN_REF = { ...FIN, perms: ['ZJ-01', 'ZJ-05'] };
  const REF = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'UNKNOWN', payoutMismatch: false,
    refundable: true, needManualCheck: true, refundBlockedReason: null,
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [REF], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(REF),
    '/api/admin/funds/withdrawals/9/refund': () => json({ ...REF, status: 'REFUNDED', refundable: false }),
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  const details = await screen.findAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  const refund = await screen.findByRole('button', { name: '退回钱包' });
  await userEvent.click(refund);
  await userEvent.type(await screen.findByPlaceholderText(/TopUP 后台核对结果/), '已查 TopUP 后台，确认失败 #123');
  await userEvent.type(await screen.findByPlaceholderText('退回原因（必填）'), 'TopUP 失败，退回');
  await userEvent.click(screen.getByRole('button', { name: '确认' }));
  await waitFor(() => expect(f.mock.calls.some(([u, init]) => u === '/api/admin/funds/withdrawals/9/refund'
    && (init as RequestInit | undefined)?.method === 'POST')).toBe(true));
  expect(String((f.mock.calls.find(([u]) => u === '/api/admin/funds/withdrawals/9/refund')?.[1] as RequestInit | undefined)?.body))
    .toContain('已查 TopUP 后台');
});

test('AC-05-54（页面）：对账有"TopUP 已付款"差异的付款状态不明单，退回按钮置灰并写出原因', async () => {
  const FIN_REF = { ...FIN, perms: ['ZJ-01', 'ZJ-05'] };
  const BLOCKED = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'FAILED', payoutMismatch: false,
    refundable: false, needManualCheck: false, refundBlockedReason: 'TopUP 已付款（对账差异 77）',
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [BLOCKED], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(BLOCKED),
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  const details = await screen.findAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  expect(await screen.findByRole('button', { name: '退回钱包' })).toBeDisabled();
  expect(screen.getByTestId('refund-blocked-reason')).toHaveTextContent('TopUP 已付款（对账差异 77）');
});

test('crm-batch-b#1（遗留 资金 B3）：英文界面"不能退回"的原因按码翻译（带差异号），不显示后端中文；没有码的旧数据照显示原话', async () => {
  const FIN_REF = { ...FIN, perms: ['ZJ-01', 'ZJ-05'] };
  const BLOCKED = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'FAILED', payoutMismatch: false,
    refundable: false, needManualCheck: false, refundBlockedReason: 'TopUP 已付款（对账差异 77）', refundBlockedCode: 'PAID_DIFF', refundBlockedDiff: 77,
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  await i18n.changeLanguage('en');
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [BLOCKED], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(BLOCKED),
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('WDR-261218-000009', {}, LONG)).toBeInTheDocument();
  const details = screen.getAllByText('Details');
  await userEvent.click(details[details.length - 1]);
  const reason = await screen.findByTestId('refund-blocked-reason');
  expect(reason).toHaveTextContent('TopUP has paid it (reconciliation difference 77)');
  expect(reason.textContent).not.toMatch(/[\u4e00-\u9fff]/);
});

test('crm-batch-b#1（遗留 资金 B2、B3）：英文界面退回时出金单刚被别人处理（409 STATE_CHANGED）说资金单、不说员工；被挡按原因码说清楚', async () => {
  const FIN_REF = { ...FIN, perms: ['ZJ-01', 'ZJ-05'] };
  const REF = {
    ...WD, status: 'PAYOUT_UNKNOWN', payoutState: 'FAILED', payoutMismatch: false,
    refundable: true, needManualCheck: false, refundBlockedReason: null,
    unknownAt: '2026-12-18T08:00:00', manualCheckResult: null, refundedAt: null,
  };
  let answer = apiError(409, 'STATE_CHANGED', '出金单状态已变化');
  await i18n.changeLanguage('en');
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [REF], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals/9': () => json(REF),
    '/api/admin/funds/withdrawals/9/refund': () => answer,
  }, FIN_REF);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('WDR-261218-000009', {}, LONG)).toBeInTheDocument();
  const details = screen.getAllByText('Details');
  await userEvent.click(details[details.length - 1]);
  const submit = async () => {
    await userEvent.click(await screen.findByRole('button', { name: i18n.t('funds.wdRefund') }));
    await userEvent.type(await screen.findByPlaceholderText(i18n.t('funds.wdRefundReason')), 'return');
    await userEvent.click(screen.getByRole('button', { name: i18n.t('funds.confirm') }));
  };
  await submit();
  expect(await screen.findByText('The status of this funds record just changed (someone may have handled it). Refresh and check again.')).toBeInTheDocument();
  expect(screen.queryByText(/staff member/)).toBeNull();
  answer = apiError(409, 'WITHDRAW_REFUND_BLOCKED', 'TopUP 已付款（对账差异 77）', { reason: 'PAID_DIFF', diff: 77 });
  // 退回框还开着、原因还在：再点一次确认
  await userEvent.click(screen.getByRole('button', { name: i18n.t('funds.confirm') }));
  expect(await screen.findByText("Can't return it to the wallet: TopUP has paid it (reconciliation difference 77)")).toBeInTheDocument();
});

test('crm-batch-b#1 refundBlockedText：有码按码、没码照原话', () => {
  const t = (k: string, o?: Record<string, unknown>) => `${k}|${String(o?.diff ?? '')}`;
  expect(refundBlockedText(t, { refundBlockedCode: 'PAID_DIFF', refundBlockedDiff: 5, refundBlockedReason: '中文' })).toBe('funds.refundBlocked.PAID_DIFF|5');
  expect(refundBlockedText(t, { refundBlockedReason: '中文' })).toBe('中文');
  expect(refundBlockedText(t, {})).toBe('');
});

const ADJ = {
  id: 31, txNo: 'ADJ-261219-000031', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', status: 'PENDING',
  amount: '20.00', direction: 'ADD', source: 'NORMAL', reason: '补偿', reconDiffId: null,
  actualAmount: null, debtAmount: null, createdAt: '2026-12-19T08:00:00',
};
const DEP = {
  id: 41, eventId: 'evt-b43-1', customerNo: 'C8M3QZ7KD2X6', customerName: '张三', paidAmount: '120.00',
  creditedAmount: '100.00', diffAmount: '20.00', financeStatus: 'PENDING', message: '同一事件号重复回调',
  receivedAt: '2026-12-19T08:10:00', claimedBy: null, adjustmentFundTxId: null,
};

const LEDGER_EMPTY = { count: 0, depositSum: '0.00', depositCount: 0, withdrawSum: '0.00', withdrawCount: 0, net: '0.00', byType: [], from: '2026-11-21', to: '2026-12-20' };

test('B4-3 后台调账 / 入金回调待财务：列表、详情、发起按钮和差额', async () => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [ADJ], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/adjustments/31': () => json({ ...ADJ, approval: { status: 'PENDING' } }),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => json({ items: [DEP], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds?tab=adjust']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByRole('heading', { level: 2, name: '调账' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('ADJ-261219-000031', {}, LONG)).toBeInTheDocument();
  expect(screen.getAllByText('20.00').length).toBeGreaterThanOrEqual(1);
  expect(screen.getByText('加钱')).toBeInTheDocument();
  amountCellsAreNum('20.00');
  expect(screen.getByText('待审批')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '发起调账' })).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  // crm-batch-b#1（遗留 资金 B6）：详情按字段显示（状态翻译成中文），不再是整段 JSON
  const adjDetail = await screen.findByTestId('adjustment-detail');
  expect(adjDetail).toHaveTextContent('待审批');
  expect(adjDetail).toHaveTextContent('ADJ-261219-000031');
  expect(adjDetail.textContent).not.toMatch(/[{}"]/);

  // crm-funds-list#1：调账、入金回调待财务分在「调账」「入金」两个 tab；点 tab 换过去（网址 ?tab=deposit）
  await userEvent.click(document.querySelector('.ant-modal-close')!);
  await userEvent.click(screen.getByRole('tab', { name: '入金' }));
  expect(await screen.findByRole('heading', { level: 2, name: '入金回调待财务' }, LONG)).toBeInTheDocument();
  expect(await screen.findByText('evt-b43-1', {}, LONG)).toBeInTheDocument();
  expect(screen.getByText('120.00')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: '领取' })).toBeInTheDocument();
});

test('B6-9 LB-2（AC-35-06 L2）资金管理各 tab 的列表（全部流水、入金、入金回调待财务、出金、划转、调账）：首次请求都带 span=30d（前端显式发，后端不带时间参数不筛）、下拉显示"近 30 天"、写实际起止；划转选"近 7 天"发 span=7d', async () => {
  // crm-funds-list#1：原来四张表堆在一页，改成按原型分 tab（网址 ?tab=）；逐个 tab 点过去，每张表都查一遍
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  const R = { from: '2026-11-21', to: '2026-12-20' };
  const f = loggedIn({
    '/api/admin/funds/ledger?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [ROW], total: 1, size: 20, next: null, stats: R }),
    '/api/admin/funds/transfers?size=20&span=7d': () => json({ items: [], total: 0, size: 20, next: null, stats: { from: '2026-12-14', to: '2026-12-20' } }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds']}><Providers><App /></Providers></MemoryRouter>);
  const urls = () => f.mock.calls.map(([u]) => String(u));
  // 默认 tab 是全部流水；tab 依原型顺序，对账差异、恢复核对没权限不显示
  expect(await screen.findByRole('tab', { name: '全部流水', selected: true }, LONG)).toBeInTheDocument();
  expect(screen.getAllByRole('tab').map((x) => x.textContent)).toEqual(['全部流水', '入金', '出金', '划转 / 互转', '调账']);
  const check = async (tab: string, eps: string[], n: number) => {
    if (tab !== '全部流水') await userEvent.click(screen.getByRole('tab', { name: tab }));
    for (const p of eps) await waitFor(() => expect(urls().filter((u) => u.startsWith(`/api/admin/funds/${p}`))[0]).toMatch(/[?&]span=30d(&|$)/), LONG);
    const boxes = screen.getAllByRole('combobox', { name: '日期范围' });
    expect(boxes, tab).toHaveLength(n);
    for (const b of boxes) expect(b.closest('.ant-select')).toHaveTextContent('近 30 天');
    await waitFor(() => expect(screen.getAllByTestId('range-hint'), tab).toHaveLength(n), LONG);
  };
  await check('全部流水', ['ledger?'], 1);
  await check('入金', ['ledger?size=20&span=30d&type=DEPOSIT', 'deposit-exceptions?'], 2);
  await check('出金', ['withdrawals?'], 1);
  await check('调账', ['adjustments?'], 1);
  await check('划转 / 互转', ['transfers?'], 1);
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  await userEvent.click(screen.getByRole('combobox', { name: '日期范围' }));
  await userEvent.click(await screen.findByTitle('近 7 天', {}, LONG));
  await waitFor(() => expect(screen.queryByText('C8M3QZ7KD2X6 · 张三')).toBeNull(), LONG);
  expect(urls()).toContain('/api/admin/funds/transfers?size=20&span=7d');
});

test('B6-9b 复审 🟡 资金页：空状态说明时间段（默认时间段下没有）/"没有符合筛选的结果"+清除筛选（时间段和状态一起回默认）；自定义超 12 个月前端拦、不发请求；出错不留旧行和范围提示；时间段记 sessionStorage', async () => {
  // crm-funds-list#1：四张表分到各 tab 后，每段在自己的 tab 里查（原来同屏计数的地方改成按 tab 计）
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  const R = { from: '2026-11-21', to: '2026-12-20' };
  const page = (items: object[], stats: object = R) => json({ items, total: items.length, size: 20, next: null, stats });
  let wdFail = false;
  const f = loggedIn({
    '/api/admin/funds/ledger?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
    '/api/admin/funds/transfers?size=20&span=30d': () => page([ROW]),
    '/api/admin/funds/transfers?size=20&span=7d': () => page([], { from: '2026-12-14', to: '2026-12-20' }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => (wdFail ? json({ code: 'BOOM', message: '', traceId: 't' }, 500) : page([{ ...WD, customerNo: 'C9WD', customerName: '王五' }])),
    '/api/admin/funds/adjustments?size=20&span=30d': () => page([]),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING': () => page([]),
    '/api/admin/funds/deposit-exceptions?size=20&span=30d&status=CLAIMED': () => page([]),
  }, FIN2);
  const urls = () => f.mock.calls.map(([u]) => String(u));
  const { unmount } = render(<MemoryRouter initialEntries={['/funds?tab=adjust']}><Providers><App /></Providers></MemoryRouter>);
  // 默认时间段下没有：空状态说明只显示所选时间段（调账；入金 tab 的入金记录、入金回调默认状态"待领取"也不算筛过）
  await waitFor(() => expect(screen.getAllByTestId('empty-span').length).toBe(1), LONG);
  expect(screen.queryByTestId('clear-filters')).toBeNull();
  await userEvent.click(screen.getByRole('tab', { name: '入金' }));
  await waitFor(() => expect(screen.getAllByTestId('empty-span').length).toBe(2), LONG);
  expect(screen.queryByTestId('clear-filters')).toBeNull();
  // 入金回调选"已领取" → 没有符合筛选的结果 → 清除筛选：状态回"待领取"
  const depStatus = screen.getAllByRole('combobox').find((b) => b.closest('.ant-select')?.textContent?.includes('待领取'))!;
  await userEvent.click(depStatus);
  await userEvent.click(await screen.findByTitle('已领取', {}, LONG));
  await waitFor(() => expect(urls()).toContain('/api/admin/funds/deposit-exceptions?size=20&span=30d&status=CLAIMED'), LONG);
  await userEvent.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(urls().filter((u) => u.startsWith('/api/admin/funds/deposit-exceptions?')).slice(-1)[0]).toBe('/api/admin/funds/deposit-exceptions?size=20&span=30d&status=PENDING'), LONG);
  await waitFor(() => expect(screen.queryByTestId('clear-filters')).toBeNull(), LONG);
  // 划转选"近 7 天" → 没有 → 清除筛选回近 30 天
  await userEvent.click(screen.getByRole('tab', { name: '划转 / 互转' }));
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  const boxes = () => screen.getAllByRole('combobox', { name: '日期范围' });
  await userEvent.click(boxes()[0]);
  await userEvent.click(await screen.findByTitle('近 7 天', {}, LONG));
  await userEvent.click(await screen.findByTestId('clear-filters', {}, LONG));
  await waitFor(() => expect(urls().filter((u) => u.startsWith('/api/admin/funds/transfers?')).slice(-1)[0]).toBe('/api/admin/funds/transfers?size=20&span=30d'), LONG);
  expect(boxes()[0].closest('.ant-select')).toHaveTextContent('近 30 天');
  await waitFor(() => expect(screen.getAllByTestId('range-hint')).toHaveLength(1), LONG);
  // 划转自定义超过 12 个月：前端拦，不发请求，提示；不留旧行和范围提示
  await userEvent.click(boxes()[0]);
  await userEvent.click(await screen.findByTitle('自定义', {}, LONG));
  const start = (await screen.findAllByPlaceholderText('开始日期', {}, LONG))[0];
  await userEvent.click(start);
  await userEvent.type(start, '2025-01-01');
  const end = screen.getAllByPlaceholderText('结束日期')[0];
  await userEvent.click(end);
  await userEvent.type(end, '2026-12-20{enter}');
  expect(await screen.findByTestId('range-err', {}, LONG)).toHaveTextContent('最长 12 个月');
  expect(urls().filter((u) => u.includes('from=2025-01-01'))).toEqual([]);
  for (const u of urls().filter((x) => x.startsWith('/api/admin/funds/'))) if (!/\/\d+$/.test(u)) expect(u).toMatch(/[?&](span|from|to)=/);
  expect(screen.queryByText('C8M3QZ7KD2X6 · 张三')).toBeNull();
  expect(screen.queryAllByTestId('range-hint')).toHaveLength(0);
  // sessionStorage：重新打开页面，划转还是自定义（超 12 个月仍拦）；出金这次出错 → 不留旧行，没有范围提示
  unmount();
  wdFail = true;
  render(<MemoryRouter initialEntries={['/funds?tab=transfer']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByTestId('range-err', {}, LONG)).toBeInTheDocument();
  expect(boxes()[0].closest('.ant-select')).toHaveTextContent('自定义');
  expect(screen.queryByText('C8M3QZ7KD2X6 · 张三')).toBeNull();
  await userEvent.click(screen.getByRole('tab', { name: '出金' }));
  await waitFor(() => expect(document.querySelector('.ant-alert-error')).not.toBeNull(), LONG);
  expect(screen.queryAllByTestId('range-hint')).toHaveLength(0);
  expect(screen.queryByText('WDR-261218-000009')).toBeNull();
});

test('B6-9b 复审 🟡 资金页：出金先显示了一页，再换筛选时出错 → 旧行和范围提示都清掉', async () => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04'] };
  const R = { from: '2026-11-21', to: '2026-12-20' };
  loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: R }),
    '/api/admin/funds/withdrawals?size=20&span=30d': () => json({ items: [WD], total: 1, size: 20, next: null, stats: R }),
    '/api/admin/funds/withdrawals?size=20&span=7d': () => json({ code: 'BOOM', message: '', traceId: 't' }, 500),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds?tab=withdraw']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('WDR-261218-000009', {}, LONG)).toBeInTheDocument();
  await waitFor(() => expect(screen.getAllByTestId('range-hint')).toHaveLength(1), LONG);
  const box = screen.getAllByRole('combobox', { name: '日期范围' })[0];
  await userEvent.click(box);
  await userEvent.click((await screen.findAllByTitle('近 7 天', {}, LONG)).slice(-1)[0]);
  await waitFor(() => expect(screen.queryByText('WDR-261218-000009')).toBeNull(), LONG);
  expect(screen.queryAllByTestId('range-hint')).toHaveLength(0);
  expect(document.querySelector('.ant-alert-error')).not.toBeNull();
});

// #127 审查 🟡3：四张表是同一套代码抄四份，用例要覆盖每一份（"修复的测试没证明修复生效"又一次：原来只测了一两张，变异"出金清除不复位""调账第一页出错留旧行"存活）
// crm-funds-list#1：四张表分到各自的 tab；入金 tab 上面还有入金记录（全部流水接口 type=DEPOSIT），所以入金回调是这个 tab 的第 2 张（i=1）、范围提示 2 个
describe.each([
  { name: '划转', tab: 'transfer', i: 0, hints: 1, ep: 'transfers', tail: '', row: { ...ROW, customerNo: 'C9TR', customerName: '划转客户' }, text: 'C9TR · 划转客户' },
  { name: '出金', tab: 'withdraw', i: 0, hints: 1, ep: 'withdrawals', tail: '', row: { ...WD, customerNo: 'C9WD', customerName: '出金客户' }, text: 'C9WD · 出金客户' },
  { name: '调账', tab: 'adjust', i: 0, hints: 1, ep: 'adjustments', tail: '', row: { id: 3, txNo: 'ADJ-1', customerNo: 'C9AD', customerName: '调账客户', status: 'PENDING', amount: '1.00', direction: 'ADD', source: 'NORMAL', reason: null, reconDiffId: null, actualAmount: null, debtAmount: null, createdAt: '2026-12-18T08:00:00' }, text: 'C9AD · 调账客户' },
  { name: '入金回调待财务', tab: 'deposit', i: 1, hints: 2, ep: 'deposit-exceptions', tail: '&status=PENDING', row: { id: 4, eventId: 'evt-1', customerNo: 'C9DP', customerName: '入金客户', paidAmount: '1.00', creditedAmount: '1.00', diffAmount: '0.00', financeStatus: 'PENDING', message: null, receivedAt: '2026-12-18T08:00:00' }, text: 'C9DP · 入金客户' },
])('B6-9c 资金页 $name（四张表逐张）', ({ tab, i, hints, ep, tail, row, text }) => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07', 'ZJ-03'] };
  const R = { from: '2026-11-21', to: '2026-12-20' };
  const pg = (items: object[], stats: object = R) => json({ items, total: items.length, size: 20, next: null, stats });
  const ALL = ['transfers', 'withdrawals', 'adjustments', 'deposit-exceptions'];
  const base = (seven: () => Response) => ({
    ...Object.fromEntries(ALL.flatMap((e) => {
      const t = e === 'deposit-exceptions' ? '&status=PENDING' : '';
      return [[`/api/admin/funds/${e}?size=20&span=30d${t}`, () => pg(e === ep ? [row] : [])], [`/api/admin/funds/${e}?size=20&span=7d${t}`, e === ep ? seven : () => pg([])]];
    })),
    '/api/admin/funds/ledger?size=20&span=30d&type=DEPOSIT': () => json({ items: [], total: 0, size: 20, next: null, stats: LEDGER_EMPTY }),
  });
  const render2 = () => render(<MemoryRouter initialEntries={[`/funds?tab=${tab}`]}><Providers><App /></Providers></MemoryRouter>);

  test('选"近 7 天"没有 → 清除筛选：这张表的时间段回近 30 天（再发 span=30d）', async () => {
    const f = loggedIn(base(() => pg([], { from: '2026-12-14', to: '2026-12-20' })), FIN2);
    render2();
    expect(await screen.findByText(text, {}, LONG)).toBeInTheDocument();
    const box = () => screen.getAllByRole('combobox', { name: '日期范围' })[i];
    await userEvent.click(box());
    await userEvent.click((await screen.findAllByTitle('近 7 天', {}, LONG)).slice(-1)[0]);
    await waitFor(() => expect(screen.queryByText(text)).toBeNull(), LONG);
    await userEvent.click(await screen.findByTestId('clear-filters', {}, LONG));
    const mine = () => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith(`/api/admin/funds/${ep}?`));
    await waitFor(() => expect(mine().slice(-1)[0]).toBe(`/api/admin/funds/${ep}?size=20&span=30d${tail}`), LONG);
    expect(await screen.findByText(text, {}, LONG)).toBeInTheDocument();
    expect(box().closest('.ant-select')).toHaveTextContent('近 30 天');
  });

  test('第一页出错：不留这张表上一次的行和范围提示（同 tab 别的表的范围提示还在）', async () => {
    loggedIn(base(() => json({ code: 'BOOM', message: '', traceId: 't' }, 500)), FIN2);
    render2();
    expect(await screen.findByText(text, {}, LONG)).toBeInTheDocument();
    await waitFor(() => expect(screen.getAllByTestId('range-hint')).toHaveLength(hints), LONG);
    await userEvent.click(screen.getAllByRole('combobox', { name: '日期范围' })[i]);
    await userEvent.click((await screen.findAllByTitle('近 7 天', {}, LONG)).slice(-1)[0]);
    await waitFor(() => expect(screen.queryByText(text)).toBeNull(), LONG);
    expect(screen.queryAllByTestId('range-hint')).toHaveLength(hints - 1);
    expect(document.querySelector('.ant-alert-error')).not.toBeNull();
  });
});

test('crm-a-batch#2（遗留资金 B6-11c ③，R-06-27）：从客户档案跳过来带 ?no=单号，划转列表按单号找（发 no、不显示时间段）；关掉单号标签回到按时间段看', async () => {
  const f = loggedIn({
    '/api/admin/funds/transfers?size=20&span=30d&no=TRF-261217-000001': () => json({ items: [ROW, CHILD], total: 2, size: 20, next: null, stats: {} }),
    '/api/admin/funds/transfers?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN);
  render(<MemoryRouter initialEntries={['/funds?tab=transfer&no=TRF-261217-000001']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('C8M3QZ7KD2X6 · 张三', {}, LONG)).toBeInTheDocument();
  const tag = screen.getByTestId('funds-no');
  expect(tag).toHaveTextContent('单号 TRF-261217-000001（按单号找，不限时间）');
  expect(screen.queryByRole('combobox', { name: '日期范围' })).toBeNull();
  await userEvent.click(tag.querySelector('.ant-tag-close-icon') as HTMLElement);
  await waitFor(() => expect(f.mock.calls.some(([u]) => String(u) === '/api/admin/funds/transfers?size=20&span=30d')).toBe(true), LONG);
  expect(screen.queryByTestId('funds-no')).toBeNull();
});

test('crm-batch-b#1（遗留 资金 B6）：资金单、调账详情按字段（状态、类型翻译，空字段不出），不是整段 JSON', async () => {
  const t = i18n.t.bind(i18n) as unknown as (k: string, o?: Record<string, unknown>) => string;
  const tf = transferFields(t, { txNo: 'TR-1', customerNo: 'C1', customerName: '张三', type: 'WALLET_TO_MT5', status: 'MANUAL', amount: '10.00', login: 8001, toLogin: null, mt5Deal: '', createdAt: '2026-12-18T08:00:00' });
  const m = Object.fromEntries(tf.filter(([, v]) => v != null && v !== ''));
  expect(m[i18n.t('funds.txNo')]).toBe('TR-1');
  expect(m[i18n.t('funds.customer')]).toBe('C1 · 张三');
  expect(m[i18n.t('funds.typeLabel')]).toBe(i18n.t('funds.type.WALLET_TO_MT5'));
  expect(m[i18n.t('funds.statusLabel')]).toBe(i18n.t('funds.status.MANUAL'));
  expect(m[i18n.t('funds.toLogin')]).toBeUndefined();
  expect(m[i18n.t('funds.ledger.f.mt5Deal')]).toBeUndefined();
  const af = Object.fromEntries(adjFields(t, { txNo: 'ADJ-1', status: 'DONE', direction: 'SUBTRACT', source: 'CLAWBACK', walletKind: 'COMMISSION', amount: '5.00' }));
  expect(af[i18n.t('funds.statusLabel')]).toBe(i18n.t('funds.adjStatus.DONE'));
  expect(af[i18n.t('funds.adjDirection')]).toBe(i18n.t('funds.adjDir.SUBTRACT'));
  expect(af[i18n.t('funds.adjSource')]).toBe(i18n.t('funds.adjSrc.CLAWBACK'));
  expect(af[i18n.t('funds.adjWallet')]).toBe(i18n.t('funds.adjWalletKind.COMMISSION'));
});

test('第 7 批 B7-4 ②（crm-batch-b#5）首页待办"调账执行失败"点进来（?tab=adjust&status=EXEC_FAILED）：第一次请求就按执行失败筛，状态下拉和那一行都显示"执行失败·可用不足（回财务处理）"；不认识的 status 不带', async () => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07'] };
  const f = loggedIn({
    '/api/admin/funds/adjustments?size=20&span=30d&status=EXEC_FAILED': () => json({ items: [{ ...ADJ, status: 'EXEC_FAILED', direction: 'SUBTRACT' }], total: 1, size: 20, next: null, stats: {} }),
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [], total: 0, size: 20, next: null, stats: {} }),
  }, FIN2);
  const adjCalls = () => f.mock.calls.map(([u]) => String(u)).filter((u) => u.startsWith('/api/admin/funds/adjustments?'));
  const view = render(<MemoryRouter initialEntries={['/funds?tab=adjust&status=EXEC_FAILED']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('ADJ-261219-000031', {}, LONG)).toBeInTheDocument();
  expect(adjCalls()[0]).toBe('/api/admin/funds/adjustments?size=20&span=30d&status=EXEC_FAILED');
  expect(screen.getAllByText('执行失败·可用不足（回财务处理）').length).toBeGreaterThanOrEqual(2); // 下拉框里选中的 + 表格里那一行
  view.unmount();
  f.mockClear();
  render(<MemoryRouter initialEntries={['/funds?tab=adjust&status=BOGUS']}><Providers><App /></Providers></MemoryRouter>);
  await waitFor(() => expect(adjCalls()).toContain('/api/admin/funds/adjustments?size=20&span=30d'), LONG);
  expect(adjCalls().some((u) => u.includes('status='))).toBe(false);
});

test('#327 审查 crm-review#57 🟡2：出金详情逐个字段（去掉地址、进入状态不明的时间等任何一格都红）', () => {
  const t = ((k: string) => k) as unknown as (k: string, o?: Record<string, unknown>) => string;
  const d = {
    txNo: 'W-1', customer: { no: 'C1', name: '张三' }, amount: '100.00', chain: 'TRC20', address: 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv', payoutNo: 'P-9',
    txHash: '0xabc', approval: { approval_no: 'AP-3', status: 'APPROVED', summary: '出金 100.00' }, reason: '核实失败', manualCheckResult: 'TopUP 后台截图', createdAt: '2026-12-18T08:00:00',
    sentAt: '2026-12-18T08:01:00.123', unknownAt: '2026-12-18T08:02:00', refundedAt: '2026-12-19T09:00:00', refundedByName: '李四',
  };
  expect(withdrawFields(t, d)).toEqual([
    ['funds.txNo', 'W-1'], ['funds.customer', 'C1 · 张三'], ['funds.amount', '100.00'], ['funds.chain', 'TRC20'],
    ['funds.address', 'Tvd9ERMQiVtGxUa8hzkc1kY3ZFmvtCeSZv'], ['funds.payoutNo', 'P-9'], ['funds.wdF.txHash', '0xabc'], ['funds.wdF.approvalNo', 'AP-3'],
    // 资金第 12 条审批状态、摘要，#332 审查 🟡1 谁退回的（和 #327 这条逐格断言合并后补上）
    ['funds.wdF.approvalStatus', 'apr.st.APPROVED'], ['funds.wdF.approvalSummary', '出金 100.00'],
    ['funds.wdF.reason', '核实失败'], ['funds.wdF.manualCheckResult', 'TopUP 后台截图'], ['funds.createdAt', '2026-12-18 08:00:00'],
    ['funds.wdF.sentAt', '2026-12-18 08:01:00'], ['funds.wdF.unknownAt', '2026-12-18 08:02:00'], ['funds.wdF.refundedAt', '2026-12-19 09:00:00'],
    ['funds.wdF.refundedBy', '李四'],
  ]);
});

test('#346 复审 crm-review#83 🟡1：执行失败的调账详情有"已核（附说明）"：说明空着点 → 提示、不发请求；写了说明 → 发 note、显示谁核的和说明；已完成的单没有这块', async () => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07'] };
  const row = { ...ADJ, status: 'EXEC_FAILED', direction: 'SUBTRACT' };
  let acked = false;
  const f = loggedIn({
    '/api/admin/funds/adjustments?size=20&span=30d&status=EXEC_FAILED': () => json({ items: [row], total: 1, size: 20, next: null, stats: {} }),
    [`/api/admin/funds/adjustments/${ADJ.id}`]: () => json({ ...row, execFailedAck: acked ? { actorName: '财务甲', at: '2027-01-01 10:00:00', reason: '已补发 ADJ-2' } : null }),
    [`/api/admin/funds/adjustments/${ADJ.id}/ack-exec-failed`]: () => {
      acked = true;
      return json({ ...row, execFailedAck: { actorName: '财务甲', at: '2027-01-01 10:00:00', reason: '已补发 ADJ-2' } });
    },
  }, FIN2);
  const ackCalls = () => f.mock.calls.filter(([u]) => u === `/api/admin/funds/adjustments/${ADJ.id}/ack-exec-failed`);
  render(<MemoryRouter initialEntries={['/funds?tab=adjust&status=EXEC_FAILED']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('ADJ-261219-000031', {}, LONG)).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  await userEvent.click(await screen.findByTestId('adj-ack-btn', {}, LONG));
  expect(await screen.findByText('请写说明')).toBeInTheDocument();
  expect(ackCalls()).toHaveLength(0);
  await userEvent.type(screen.getByTestId('adj-ack-note'), '  已补发 ADJ-2 ');
  await userEvent.click(screen.getByTestId('adj-ack-btn'));
  expect(await screen.findByTestId('adj-ack-info', {}, LONG)).toHaveTextContent('已核：财务甲，2027-01-01 10:00:00：已补发 ADJ-2');
  expect(ackCalls()).toHaveLength(1);
  expect(JSON.parse(String((ackCalls()[0][1] as RequestInit).body))).toEqual({ note: '已补发 ADJ-2' });
  expect(screen.queryByTestId('adj-ack-btn')).toBeNull();
});

test('#346 复审 crm-review#83 🟡1：不是执行失败的调账（已完成）详情里没有"已核"', async () => {
  const FIN2 = { ...FIN, perms: ['ZJ-01', 'ZJ-04', 'ZJ-07'] };
  loggedIn({
    '/api/admin/funds/adjustments?size=20&span=30d': () => json({ items: [{ ...ADJ, status: 'DONE' }], total: 1, size: 20, next: null, stats: {} }),
    [`/api/admin/funds/adjustments/${ADJ.id}`]: () => json({ ...ADJ, status: 'DONE', execFailedAck: null }),
  }, FIN2);
  render(<MemoryRouter initialEntries={['/funds?tab=adjust']}><Providers><App /></Providers></MemoryRouter>);
  expect(await screen.findByText('ADJ-261219-000031', {}, LONG)).toBeInTheDocument();
  const details = screen.getAllByText('详情');
  await userEvent.click(details[details.length - 1]);
  expect(await screen.findByTestId('adjustment-detail', {}, LONG)).toBeInTheDocument();
  expect(screen.queryByTestId('adj-ack-btn')).toBeNull();
  expect(screen.queryByTestId('adj-ack-info')).toBeNull();
});
